package com.clio.petapp

import android.content.Context

/**
 * 모드별 도구·권한 정책 (0.7.1, design review note 4-3).
 * LOCAL(기기 내 추론) = 전체 도구. 그 외(클라우드) = 0.5.0에서 쓰던 4개만.
 *
 * 원칙: ① 모델에 스키마를 주지 않는 것(1차 방어)과
 *       ② 실행 시점 검사(2차 방어, 프롬프트 인젝션 대비)를 둘 다 한다.
 * 매니페스트 권한은 앱 단위로만 줄 수 있으므로 "권한 자체"가 아니라
 * 권한을 쓰는 도구의 노출·실행을 모드로 가른다.
 */
object ModePolicy {

    /** 0.5.0-character-select 당시 클라우드 모델에 주던 도구 */
    val CLOUD_LEGACY = setOf("web_search", "save_note", "ask_clio", "save_to_pc")

    /** 0.7.0에서 추가된 기기 제어 도구 — 로컬 전용 */
    val LOCAL_ONLY = setOf(
        "list_files", "read_file", "move_file", "delete_file",
        "open_camera", "open_app", "make_call", "open_settings",
        // 0.7.3: 문자 읽기는 로컬 전용 (문자 내용이 폰 밖으로 나가지 않음)
        "read_sms"
    )

    val LOCAL_FULL: Set<String> = CLOUD_LEGACY + LOCAL_ONLY

    /** 네트워크가 있어야 의미가 있는 도구 */
    val NEEDS_NETWORK = setOf("web_search", "ask_clio", "save_to_pc")

    fun isLocal(ctx: Context) = ProviderConfig.providerMode(ctx) == ProviderMode.LOCAL

    fun allowedTools(ctx: Context): Set<String> =
        if (isLocal(ctx)) LOCAL_FULL else CLOUD_LEGACY

    fun allows(ctx: Context, tool: String): Boolean = tool in allowedTools(ctx)

    fun modeLabel(ctx: Context): String = when (ProviderConfig.providerMode(ctx)) {
        ProviderMode.LOCAL -> "로컬"
        ProviderMode.RAON -> "라온"
        ProviderMode.EXAONE -> "EXAONE"
        ProviderMode.NVIDIA -> "NVIDIA"
        ProviderMode.AUTO -> "자동"
    }
}
