package com.clio.petapp

import android.content.Context

/**
 * 펫 위치·크기 저장소.
 * 좌표는 절대 픽셀로 저장하지 않고 화면 비율(0~1)로 저장한다 (폴더블 접힘/펼침 대응).
 */
object PetPrefs {
    private const val NAME = "pet_prefs"
    private const val KEY_RATIO_X = "ratio_x"
    private const val KEY_RATIO_Y = "ratio_y"
    private const val KEY_SIZE_DP = "size_dp"

    fun ratioX(ctx: Context): Float =
        ctx.getSharedPreferences(NAME, Context.MODE_PRIVATE).getFloat(KEY_RATIO_X, 0.85f)

    fun ratioY(ctx: Context): Float =
        ctx.getSharedPreferences(NAME, Context.MODE_PRIVATE).getFloat(KEY_RATIO_Y, 0.35f)

    fun sizeDp(ctx: Context): Int =
        ctx.getSharedPreferences(NAME, Context.MODE_PRIVATE).getInt(KEY_SIZE_DP, 84)

    /**
     * 펫 캐릭터: 0=원형 아바타(3D 큐티 캐릭터 얼굴), 1=3D 큐티 캐릭터 애니메이션.
     * 예전 2(실사 전신 댄스)는 실사 사진 에셋 제거와 함께 폐지됐으므로 1로 승격해 읽는다.
     */
    fun character(ctx: Context): Int =
        when (ctx.getSharedPreferences(NAME, Context.MODE_PRIVATE).getInt("character", 0)) {
            1 -> 1
            else -> 0
        }

    fun saveCharacter(ctx: Context, value: Int) {
        ctx.getSharedPreferences(NAME, Context.MODE_PRIVATE).edit()
            .putInt("character", value.coerceIn(0, 1))
            .apply()
    }

    fun saveRatios(ctx: Context, x: Float, y: Float) {
        ctx.getSharedPreferences(NAME, Context.MODE_PRIVATE).edit()
            .putFloat(KEY_RATIO_X, x.coerceIn(0f, 1f))
            .putFloat(KEY_RATIO_Y, y.coerceIn(0f, 1f))
            .apply()
    }
}
