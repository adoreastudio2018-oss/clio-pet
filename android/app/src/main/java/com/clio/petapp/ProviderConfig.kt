package com.clio.petapp

import android.content.Context

/**
 * AI 프로바이더 정의와 설정 저장 (2주차).
 * base URL·모델명·맥락 턴 수 같은 비민감 설정만 SharedPreferences에 저장한다.
 * API 키는 SecretStore(Keystore 암호화)가 담당한다 — 여기에 키를 넣지 말 것.
 *
 * 기본값은 사용자 PC의 OpenCode 설정에서 확인한 값이다 (2026-12-01).
 * 설정 화면에서 사용자가 언제든 바꿀 수 있다.
 */
enum class ProviderId { RAON, EXAONE, NVIDIA }

/** 프로바이더 선택 방식: AUTO=순서대로 폴백, LOCAL=폰 로컬 GGUF 모델, 나머지는 해당 프로바이더 고정 */
enum class ProviderMode { AUTO, RAON, EXAONE, NVIDIA, LOCAL }

data class ProviderDef(
    val id: ProviderId,
    val displayName: String,
    val defaultBaseUrl: String,
    val defaultModel: String
)

object ProviderConfig {

    /** 폴백 순서: 라온 → EXAONE → NVIDIA */
    val ORDER: List<ProviderDef> = listOf(
        ProviderDef(
            ProviderId.RAON, "라온 (KRAFTON)",
            "https://raon-api.krafton.ai/v1", "raon-1-mini"
        ),
        ProviderDef(
            ProviderId.EXAONE, "EXAONE (LG)",
            "https://api.exaone.ai/v1", "k-exaone_v2.5"
        ),
        ProviderDef(
            ProviderId.NVIDIA, "NVIDIA NIM",
            "https://integrate.api.nvidia.com/v1", "nvidia/nemotron-3-ultra-550b-a55b"
        )
    )

    private const val PREFS = "provider_settings"
    private const val KEY_TURNS = "context_turns"
    private const val KEY_MODE = "provider_mode"
    private const val KEY_LOCAL_PATH = "local_model_path"
    private const val KEY_LOCAL_NAME = "local_model_name"
    // 0.7.1: 로컬 n_ctx 2048에 맞춰 기본 맥락 턴을 6으로 (토큰 기준 트리밍이 최종 방어)
    const val DEFAULT_TURNS = 6

    private fun prefs(ctx: Context) =
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun baseUrl(ctx: Context, id: ProviderId): String {
        val def = ORDER.first { it.id == id }
        return prefs(ctx).getString("base_${id.name}", def.defaultBaseUrl)
            ?.trim()?.trimEnd('/') ?: def.defaultBaseUrl
    }

    fun model(ctx: Context, id: ProviderId): String {
        val def = ORDER.first { it.id == id }
        return prefs(ctx).getString("model_${id.name}", def.defaultModel)
            ?.trim() ?: def.defaultModel
    }

    fun setBaseUrl(ctx: Context, id: ProviderId, value: String) {
        prefs(ctx).edit().putString("base_${id.name}", value.trim().trimEnd('/')).apply()
    }

    fun setModel(ctx: Context, id: ProviderId, value: String) {
        prefs(ctx).edit().putString("model_${id.name}", value.trim()).apply()
    }

    /** 대화 맥락으로 함께 보낼 최근 턴 수 (1턴 = 사용자+펫 한 쌍) */
    fun contextTurns(ctx: Context): Int =
        prefs(ctx).getInt(KEY_TURNS, DEFAULT_TURNS).coerceIn(1, 50)

    fun setContextTurns(ctx: Context, turns: Int) {
        prefs(ctx).edit().putInt(KEY_TURNS, turns.coerceIn(1, 50)).apply()
    }

    /** 프로바이더 선택 방식 (기본 AUTO) */
    fun providerMode(ctx: Context): ProviderMode {
        val raw = prefs(ctx).getString(KEY_MODE, ProviderMode.AUTO.name)
        return runCatching { ProviderMode.valueOf(raw ?: ProviderMode.AUTO.name) }
            .getOrDefault(ProviderMode.AUTO)
    }

    fun setProviderMode(ctx: Context, mode: ProviderMode) {
        prefs(ctx).edit().putString(KEY_MODE, mode.name).apply()
    }

    /** 선택 방식에 맞는 프로바이더 ID 목록 (AUTO=전체 순서, 고정=하나만, LOCAL=클라우드 없음) */
    fun selectedIds(ctx: Context): List<ProviderId> = when (providerMode(ctx)) {
        ProviderMode.AUTO -> ORDER.map { it.id }
        ProviderMode.RAON -> listOf(ProviderId.RAON)
        ProviderMode.EXAONE -> listOf(ProviderId.EXAONE)
        ProviderMode.NVIDIA -> listOf(ProviderId.NVIDIA)
        ProviderMode.LOCAL -> emptyList()
    }

    /** 로컬 GGUF 모델 파일 경로 (앱 내부 저장소에 복사된 파일) */
    fun localModelPath(ctx: Context): String? =
        prefs(ctx).getString(KEY_LOCAL_PATH, null)?.takeIf { it.isNotBlank() }

    fun setLocalModelPath(ctx: Context, path: String?) {
        prefs(ctx).edit().apply {
            if (path.isNullOrBlank()) remove(KEY_LOCAL_PATH) else putString(KEY_LOCAL_PATH, path)
        }.apply()
    }

    /** 로컬 모델 표시 이름 (사용자가 고른 원본 파일명) */
    fun localModelName(ctx: Context): String? =
        prefs(ctx).getString(KEY_LOCAL_NAME, null)?.takeIf { it.isNotBlank() }

    fun setLocalModelName(ctx: Context, name: String?) {
        prefs(ctx).edit().apply {
            if (name.isNullOrBlank()) remove(KEY_LOCAL_NAME) else putString(KEY_LOCAL_NAME, name)
        }.apply()
    }
}
