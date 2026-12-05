package com.clio.petapp

import android.os.Handler
import android.os.Looper

/**
 * 펫 모드 상태 (2주차: 클리오 아바타와 동일한 6모드).
 * variant 이름은 아바타 variant와 1:1로 맞춘다.
 *
 * 트리거 연결 상태:
 * - connecting: 펫 서비스 시작 시 + 대화 첫 API 시도 시 (실연결)
 * - idle: 평상시 기본값 (실연결)
 * - working: 메시지 전송 후 응답 대기·스트리밍 중 (실연결)
 * - milestone_level_up: 긴 응답 완료 시 잠깐 표시 후 idle 복귀 (실연결)
 * - making_something / waiting_for_subagents: 현재 펫 앱에 해당 작업이 없어
 *   상태값만 두고 모드 테스트 화면에서 확인 (테스트 전용)
 *
 * 상태별 이미지는 모두 같은 3D 큐티 캐릭터의 원형 아바타를 쓴다.
 * (실사 인물 사진 에셋은 저작권·초상권 문제로 저장소에서 제거했다.)
 * 원형 모드에서 상태가 바뀌면 움직임(idle 애니메이션)과 라벨로 구분된다.
 */
enum class PetModeState(
    val variant: String,
    val label: String,
    val drawableRes: Int
) {
    CONNECTING("connecting", "연결 중", R.drawable.pet_char_3d_avatar),
    IDLE("idle", "대기", R.drawable.pet_char_3d_avatar),
    MAKING_SOMETHING("making_something", "뭔가 만드는 중", R.drawable.pet_char_3d_avatar),
    MILESTONE_LEVEL_UP("milestone_level_up", "성과 달성!", R.drawable.pet_char_3d_avatar),
    WAITING_FOR_SUBAGENTS("waiting_for_subagents", "작업 기다리는 중", R.drawable.pet_char_3d_avatar),
    WORKING("working", "일하는 중", R.drawable.pet_char_3d_avatar)
}

object PetMode {

    @Volatile
    var current: PetModeState = PetModeState.IDLE
        private set

    private val listeners = mutableListOf<(PetModeState) -> Unit>()
    private val mainHandler = Handler(Looper.getMainLooper())
    private var milestoneReturn: Runnable? = null

    fun set(state: PetModeState) {
        if (current == state) return
        current = state
        val snapshot = synchronized(listeners) { listeners.toList() }
        snapshot.forEach { runCatching { it(state) } }
    }

    /** milestone을 잠깐 보여주고 idle로 복귀 (긴 응답 완료 같은 이벤트용) */
    fun showMilestoneBriefly(durationMs: Long = 2500) {
        milestoneReturn?.let { mainHandler.removeCallbacks(it) }
        set(PetModeState.MILESTONE_LEVEL_UP)
        val r = Runnable {
            if (current == PetModeState.MILESTONE_LEVEL_UP) set(PetModeState.IDLE)
        }
        milestoneReturn = r
        mainHandler.postDelayed(r, durationMs)
    }

    fun addListener(listener: (PetModeState) -> Unit) {
        synchronized(listeners) { listeners.add(listener) }
    }

    fun removeListener(listener: (PetModeState) -> Unit) {
        synchronized(listeners) { listeners.remove(listener) }
    }
}
