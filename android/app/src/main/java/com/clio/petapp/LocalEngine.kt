package com.clio.petapp

import android.util.Log
import java.nio.ByteBuffer
import java.nio.CharBuffer
import java.nio.charset.CharsetDecoder

/**
 * 로컬 GGUF 모델 추론 엔진 (0.7.0 → 0.7.1 패치 A) — llama.cpp JNI 브리지.
 * 네이티브 라이브러리: libclio_llama.so (llama.cpp 정적 링크, arm64-v8a)
 *
 * 사용법: ensureLoaded(path) 후 generate()를 백그라운드 스레드에서 호출.
 * 토큰 루프는 Kotlin이 주도하므로 취소는 shouldStop 플래그로 즉시 반영된다.
 *
 * 0.7.1 (crash analysis applied):
 * - generate() 단일 실행 보장 — 두 번째 진입은 BusyException으로 차단.
 *   (공유 llama_context·배치·KV 캐시를 두 스레드가 건드리면 네이티브 크래시)
 * - 생성 중 unload()는 즉시 해제하지 않고 생성 종료 시 해제 (use-after-free 방지).
 * - n_ctx 2048 / n_batch 256 / n_ubatch 128 / 스레드 4로 메모리·발열 절감.
 * - 프롬프트는 토큰 수 기준으로 단계적 트리밍 (system 유지, 오래된 턴부터 제거).
 * - 로드 실패는 Throwable까지 잡아 원인별 LocalException으로 변환.
 * - 계측 로그 태그 "ClioLocal" (토큰 내용은 절대 찍지 않는다).
 */
object LocalEngine {

    private const val TAG = "ClioLocal"

    // review notes: 3-1 table (Qwen3-4B KV 토큰당 약 144KiB)
    private const val N_CTX = 2048
    private const val N_BATCH = 256
    private const val N_UBATCH = 128
    private const val MAX_NEW_TOKENS = 768
    private const val PROMPT_RESERVE = MAX_NEW_TOKENS + 64

    private val stateLock = Any()

    @Volatile
    private var handle: Long = 0

    @Volatile
    private var loadedPath: String? = null

    @Volatile
    private var libraryLoaded = false

    @Volatile
    private var generating = false

    @Volatile
    private var cancelRequested = false

    @Volatile
    private var unloadPending = false

    class LocalException(message: String) : Exception(message)
    class BusyException : Exception("이미 답을 만들고 있어요")

    /** 진행 중인 생성을 멈추라고 요청 (대화창 닫힘·모델 교체 시) */
    fun requestCancel() {
        cancelRequested = true
    }

    private fun loadLibrary() {
        if (!libraryLoaded) {
            System.loadLibrary("clio_llama")
            nativeBackendInit()
            libraryLoaded = true
        }
    }

    fun isLoaded(path: String): Boolean = handle != 0L && loadedPath == path

    /**
     * 모델이 로드돼 있지 않으면 로드한다. (블로킹 — 백그라운드에서 호출)
     * 실패 시 원인별 LocalException을 던진다 (false 반환 없음).
     */
    @Synchronized
    fun ensureLoaded(path: String, nCtx: Int = N_CTX, threads: Int = 4): Boolean {
        if (isLoaded(path)) return true
        synchronized(stateLock) {
            if (generating) throw BusyException() // 생성 중 교체 금지
            unloadLocked()
            try {
                loadLibrary()
                val nThreads = threads.coerceIn(1, 4)
                val h = nativeLoad(path, nCtx, N_BATCH, N_UBATCH, nThreads)
                if (h == 0L) {
                    throw LocalException("모델을 메모리에 올리지 못했어요 (모델 2.5GB + KV 캐시 필요)")
                }
                handle = h
                loadedPath = path
                Log.i(TAG, "ensureLoaded ok n_ctx=$nCtx threads=$nThreads")
                return true
            } catch (e: LocalException) {
                throw e
            } catch (t: Throwable) { // UnsatisfiedLinkError / OutOfMemoryError 포함
                Log.e(TAG, "ensureLoaded failed", t)
                throw LocalException("로컬 엔진 로드 실패 (${t.javaClass.simpleName})")
            }
        }
    }

    /** 생성 중이면 즉시 해제하지 않고 생성 종료 시 해제한다. */
    @Synchronized
    fun unload() {
        synchronized(stateLock) {
            if (generating) {
                unloadPending = true
                cancelRequested = true
                return
            }
            unloadLocked()
        }
    }

    private fun unloadLocked() {
        if (handle != 0L) {
            runCatching { nativeFree(handle) }
            handle = 0
            loadedPath = null
        }
        unloadPending = false
    }

    /**
     * 대화 생성 (블로킹). messages는 (role, content) 목록 (system 포함).
     * 모델 내장 채팅 템플릿을 쓰고, 없으면 ChatML로 직접 만든다.
     * onToken은 토큰 조각이 완성될 때마다 호출된다 (호출 스레드에서 실행).
     * 반환값은 전체 응답 텍스트 (<think> 블록 제거됨).
     * 동시에 두 번 호출하면 두 번째는 BusyException을 던진다.
     */
    fun generate(
        messages: List<Pair<String, String>>,
        onToken: (String) -> Unit,
        shouldStop: () -> Boolean
    ): String {
        synchronized(stateLock) {
            if (generating) throw BusyException() // 구조적으로 두 번째 진입 차단
            generating = true
            cancelRequested = false
        }
        val t0 = System.currentTimeMillis()
        Log.i(TAG, "gen enter thread=${Thread.currentThread().id} msgs=${messages.size}")
        try {
            if (handle == 0L) throw LocalException("모델이 로드되지 않았어요")
            val h = handle

            fun applyTemplate(msgs: List<Pair<String, String>>): String =
                nativeApplyTemplate(
                    h,
                    msgs.map { it.first }.toTypedArray(),
                    msgs.map { it.second }.toTypedArray()
                ) ?: buildChatMl(msgs)

            // 토큰 기준 트리밍: 프롬프트 예산을 넘으면 오래된 턴부터 버린다 (첫 system 유지)
            var msgs = messages
            var prompt = applyTemplate(msgs)
            while (nativeCountTokens(h, prompt) > N_CTX - PROMPT_RESERVE && msgs.size > 3) {
                msgs = listOf(msgs.first()) + msgs.drop(2)
                prompt = applyTemplate(msgs)
            }
            val promptTokens = nativeCountTokens(h, prompt)
            Log.i(TAG, "prep tokens=$promptTokens msgs=${msgs.size} n_ctx=$N_CTX")

            when (nativePrepare(h, prompt, N_BATCH)) {
                -1 -> throw LocalException("프롬프트를 토큰화하지 못했어요")
                -2 -> throw LocalException("대화가 길어 로컬 모델에 안 들어가요 — 기록을 지우거나 턴 수를 줄여 주세요")
                -3 -> throw LocalException("모델 추론 준비에 실패했어요")
            }

            val decoder: CharsetDecoder = Charsets.UTF_8.newDecoder()
            var pending = ByteArray(0)
            val full = StringBuilder()
            // <think>...</think> 블록은 표시·저장하지 않는다 (Qwen3 사고 모드 대응)
            var thinkState = 0 // 0=미결정, 1=think 안, 2=일반 텍스트
            var emitted = 0

            fun emit(text: String) {
                if (text.isEmpty()) return
                full.append(text)
                if (thinkState == 0) {
                    val soFar = full.toString().trimStart()
                    if (soFar.startsWith("<think>")) {
                        thinkState = 1
                        return
                    }
                    if (soFar.length >= 7 || !"<think>".startsWith(soFar)) {
                        thinkState = 2
                        onToken(full.toString())
                        emitted = full.length
                        return
                    }
                    return // "<think>" 접두사일 수 있어 보류
                }
                if (thinkState == 1) {
                    val idx = full.indexOf("</think>")
                    if (idx >= 0) {
                        thinkState = 2
                        val rest = full.substring(idx + "</think>".length).trimStart('\n')
                        full.setLength(0)
                        full.append(rest)
                        if (rest.isNotEmpty()) onToken(rest)
                        emitted = full.length
                    }
                    return
                }
                onToken(text)
                emitted = full.length
            }

            var count = 0
            var stopReason = "eog"
            while (count < MAX_NEW_TOKENS) {
                if (shouldStop() || cancelRequested) {
                    stopReason = "cancel"
                    break
                }
                // EOG/컨텍스트 참 → null(정상 종료), 디코드 실패 → IllegalStateException
                val piece = try {
                    nativeNext(h)
                } catch (e: IllegalStateException) {
                    throw LocalException("모델 추론에 실패했어요 (${e.message ?: "decode"})")
                } ?: break
                count++
                if (piece.isEmpty()) continue
                val all = pending + piece
                val bb = ByteBuffer.wrap(all)
                val cb = CharBuffer.allocate(all.size + 16)
                decoder.decode(bb, cb, false)
                pending = ByteArray(bb.remaining()).also { bb.get(it) }
                cb.flip()
                emit(cb.toString())
            }
            if (count >= MAX_NEW_TOKENS) stopReason = "max_tokens"
            // 남은 바이트 플러시
            if (pending.isNotEmpty()) {
                emit(String(pending, Charsets.UTF_8))
            }
            Log.i(
                TAG,
                "gen exit tokens=$count elapsed=${System.currentTimeMillis() - t0}ms reason=$stopReason"
            )
            // think만 하다 끝난 경우: 버리지 말고 안내를 붙여 반환 (빈 응답 방지)
            if (thinkState == 1) {
                val thought = full.toString().trimStart().removePrefix("<think>").trim()
                return if (thought.isEmpty()) {
                    "답을 만들기 전에 토큰이 끝났어요. 다시 물어봐 주세요."
                } else {
                    "$thought\n\n…(생각이 길어져 답이 잘렸어요)"
                }
            }
            // 보류 중이던 접두사가 think가 아니었던 경우
            if (thinkState == 0 && full.isNotEmpty() && emitted == 0) {
                onToken(full.toString())
            }
            return full.toString()
        } finally {
            synchronized(stateLock) {
                generating = false
                if (unloadPending) unloadLocked()
            }
        }
    }

    private fun buildChatMl(messages: List<Pair<String, String>>): String {
        val sb = StringBuilder()
        for ((role, content) in messages) {
            sb.append("<|im_start|>").append(role).append('\n')
                .append(content).append("<|im_end|>\n")
        }
        sb.append("<|im_start|>assistant\n")
        return sb.toString()
    }

    private external fun nativeBackendInit()
    private external fun nativeLoad(
        path: String,
        nCtx: Int,
        nBatch: Int,
        nUbatch: Int,
        nThreads: Int
    ): Long
    private external fun nativeFree(handle: Long)
    private external fun nativeApplyTemplate(
        handle: Long,
        roles: Array<String>,
        contents: Array<String>
    ): String?
    private external fun nativeCountTokens(handle: Long, prompt: String): Int
    private external fun nativePrepare(handle: Long, prompt: String, nBatch: Int): Int
    private external fun nativeNext(handle: Long): ByteArray?
}
