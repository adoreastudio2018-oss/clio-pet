package com.clio.petapp

import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URL

/**
 * OpenAI 호환 chat completions 스트리밍 클라이언트 (2주차).
 * 프레임워크 HttpURLConnection + org.json만 사용 (외부 의존성 없음).
 *
 * 폴백 규칙: 토큰을 하나도 받기 전에 실패하면 다음 프로바이더로 전환한다.
 * 토큰을 받기 시작한 뒤 실패하면 중복 응답을 피하려고 전환하지 않고 에러로 끝낸다.
 */
class ApiClient {

    data class Target(
        val def: ProviderDef,
        val baseUrl: String,
        val model: String,
        val apiKey: String
    )

    /** API 전송용 메시지 (tool 역할·tool_calls 포함 가능) */
    data class ApiMessage(
        val role: String,
        val content: String?,
        val toolCallId: String? = null,
        val toolCallsJson: String? = null
    )

    data class ToolCall(val id: String, val name: String, val arguments: String)

    interface Callback {
        /** 프로바이더 시도 시작 (UI 표시용) */
        fun onProviderStart(providerName: String)
        /** 토큰 조각 도착 */
        fun onToken(text: String)
        /** 정상 완료 (전체 텍스트 + 실제 응답한 프로바이더) */
        fun onComplete(fullText: String, providerName: String)
        /** 모델이 도구 호출을 요청함 */
        fun onToolCalls(calls: List<ToolCall>, providerName: String)
        /** 모든 프로바이더 실패 또는 스트리밍 중 실패 */
        fun onError(message: String)
    }

    @Volatile
    private var cancelled = false

    @Volatile
    private var activeConnection: HttpURLConnection? = null

    /** 백그라운드 스레드에서 스트리밍을 시작한다. 반환값은 실행 스레드. */
    fun stream(
        targets: List<Target>,
        messages: List<ApiMessage>,
        toolsJson: String?,
        callback: Callback
    ): Thread {
        cancelled = false
        val thread = Thread {
            val errors = mutableListOf<String>()
            for (target in targets) {
                if (cancelled) return@Thread
                callback.onProviderStart(target.def.displayName)
                val result = runCatching { streamOne(target, messages, toolsJson, callback) }
                if (cancelled) return@Thread
                result.onSuccess { outcome ->
                    when (outcome) {
                        is Outcome.Text -> callback.onComplete(outcome.text, target.def.displayName)
                        is Outcome.Tools -> callback.onToolCalls(outcome.calls, target.def.displayName)
                    }
                    return@Thread
                }.onFailure { e ->
                    if (e is PartialStreamException) {
                        // 토큰을 이미 받은 뒤의 실패 — 폴백하지 않음
                        callback.onError(e.message ?: "스트리밍 중 오류")
                        return@Thread
                    }
                    errors.add("${target.def.displayName}: ${e.message ?: e.javaClass.simpleName}")
                }
            }
            if (!cancelled) {
                callback.onError(
                    if (errors.isEmpty()) "사용 가능한 프로바이더가 없어요"
                    else "모든 프로바이더 실패 — " + errors.joinToString(" / ")
                )
            }
        }
        thread.isDaemon = true
        thread.start()
        return thread
    }

    private sealed class Outcome {
        data class Text(val text: String) : Outcome()
        data class Tools(val calls: List<ToolCall>) : Outcome()
    }

    fun cancel() {
        cancelled = true
        runCatching { activeConnection?.disconnect() }
    }

    private class PartialStreamException(message: String) : Exception(message)

    /** 한 프로바이더로 스트리밍. 성공 시 텍스트 또는 도구 호출 반환, 실패 시 예외. */
    private fun streamOne(
        target: Target,
        messages: List<ApiMessage>,
        toolsJson: String?,
        callback: Callback
    ): Outcome {
        val url = URL(target.baseUrl.trimEnd('/') + "/chat/completions")
        val conn = (url.openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            connectTimeout = 15_000
            readTimeout = 180_000
            doOutput = true
            setRequestProperty("Content-Type", "application/json")
            setRequestProperty("Accept", "text/event-stream")
            setRequestProperty("Authorization", "Bearer ${target.apiKey}")
        }
        activeConnection = conn
        var receivedAnyToken = false
        val full = StringBuilder()
        // 도구 호출 누적 (index -> [id, name, arguments])
        val toolAcc = sortedMapOf<Int, Array<String>>()
        try {
            val body = buildRequestBody(target.model, messages, toolsJson)
            conn.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }

            val code = conn.responseCode
            if (code !in 200..299) {
                val errBody = runCatching {
                    conn.errorStream?.bufferedReader()?.readText()?.take(300)
                }.getOrNull() ?: ""
                throw Exception("HTTP $code $errBody".trim())
            }

            BufferedReader(InputStreamReader(conn.inputStream, Charsets.UTF_8)).use { reader ->
                while (!cancelled) {
                    val line = reader.readLine() ?: break
                    if (!line.startsWith("data:")) continue
                    val data = line.removePrefix("data:").trim()
                    if (data == "[DONE]") break
                    parseToolDelta(data, toolAcc)
                    val delta = parseDelta(data) ?: continue
                    if (delta.isNotEmpty()) {
                        receivedAnyToken = true
                        full.append(delta)
                        callback.onToken(delta)
                    }
                }
            }
            if (cancelled) throw Exception("취소됨")
            if (toolAcc.isNotEmpty()) {
                val calls = toolAcc.values.map { ToolCall(it[0], it[1], it[2]) }
                return Outcome.Tools(calls)
            }
            if (!receivedAnyToken) throw Exception("빈 응답")
            return Outcome.Text(full.toString())
        } catch (e: Exception) {
            if (receivedAnyToken && !cancelled) {
                throw PartialStreamException("응답 도중 끊겼어요: ${e.message ?: ""}".trim())
            }
            throw e
        } finally {
            activeConnection = null
            runCatching { conn.disconnect() }
        }
    }

    private fun buildRequestBody(model: String, messages: List<ApiMessage>, toolsJson: String?): String {
        val arr = JSONArray()
        for (m in messages) {
            val obj = JSONObject().put("role", m.role)
            if (m.content != null) obj.put("content", m.content) else obj.put("content", JSONObject.NULL)
            if (m.toolCallId != null) obj.put("tool_call_id", m.toolCallId)
            if (m.toolCallsJson != null) obj.put("tool_calls", JSONArray(m.toolCallsJson))
            arr.put(obj)
        }
        val root = JSONObject()
            .put("model", model)
            .put("messages", arr)
            .put("stream", true)
        if (toolsJson != null) {
            root.put("tools", JSONArray(toolsJson))
            root.put("tool_choice", "auto")
        }
        return root.toString()
    }

    /** SSE data JSON에서 delta.tool_calls를 누적한다 */
    private fun parseToolDelta(data: String, acc: MutableMap<Int, Array<String>>) {
        try {
            val json = JSONObject(data)
            val choices = json.optJSONArray("choices") ?: return
            if (choices.length() == 0) return
            val delta = choices.optJSONObject(0)?.optJSONObject("delta") ?: return
            val tcs = delta.optJSONArray("tool_calls") ?: return
            for (i in 0 until tcs.length()) {
                val tc = tcs.optJSONObject(i) ?: continue
                val index = tc.optInt("index", i)
                val entry = acc.getOrPut(index) { arrayOf("", "", "") }
                if (tc.has("id") && !tc.isNull("id")) entry[0] = tc.optString("id")
                val fn = tc.optJSONObject("function")
                if (fn != null) {
                    if (fn.has("name") && !fn.isNull("name")) entry[1] = fn.optString("name")
                    if (fn.has("arguments") && !fn.isNull("arguments")) {
                        entry[2] += fn.optString("arguments")
                    }
                }
            }
        } catch (e: Exception) {
            // 무시
        }
    }

    /** SSE data JSON에서 choices[0].delta.content 추출 */
    private fun parseDelta(data: String): String? {
        return try {
            val json = JSONObject(data)
            val choices = json.optJSONArray("choices") ?: return null
            if (choices.length() == 0) return null
            val delta = choices.optJSONObject(0)?.optJSONObject("delta") ?: return null
            if (delta.has("content") && !delta.isNull("content")) delta.optString("content") else null
        } catch (e: Exception) {
            null
        }
    }
}
