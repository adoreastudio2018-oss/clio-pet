package com.clio.petapp

import android.content.Context
import android.graphics.ImageDecoder
import android.graphics.drawable.AnimatedImageDrawable
import android.graphics.drawable.Drawable
import android.os.Build
import android.util.Log

/**
 * 펫 캐릭터 에셋 정의 + 로더.
 *
 * 원칙:
 *  - 투명 애니메이션 WebP를 res/raw에서 "그대로" 연다. 프레임 추출·변환 금지.
 *  - API 28+ : ImageDecoder → AnimatedImageDrawable (무한 루프, 투명 알파 유지)
 *  - API 26~27: 같은 캐릭터의 정적 PNG(pet_char_3d)로 폴백 (minSdk 26 대응)
 *
 * character 값은 PetPrefs 기존 규약(0/1)을 쓴다. 예전 2(실사 전신 댄스)는
 * 실사 사진 에셋과 함께 제거되어 1(3D 애니메이션)로 승계한다(PetPrefs.character).
 */
object PetAssets {

    const val MODE_DEFAULT = 0   // 원형 아바타(pet_char_3d_avatar) + idle 애니메이션
    const val MODE_3D = 1        // 3D 큐티 캐릭터 애니메이션 WebP — 계속 춤

    data class Spec(
        val mode: Int,
        val label: String,
        val rawRes: Int,        // 투명 애니메이션 WebP
        val staticRes: Int,     // API 26~27 폴백용 정지 이미지(이미 프로젝트에 있음)
        val srcWidth: Int,
        val srcHeight: Int,
        val heightDp: Int       // 오버레이에서 쓸 기본 높이(dp)
    ) {
        /** 폭/높이 비율 (창 크기 계산에 사용) */
        val aspect: Float get() = srcWidth.toFloat() / srcHeight.toFloat()
    }

    val specs: List<Spec> = listOf(
        Spec(
            mode = MODE_3D,
            label = "3D 큐티 댄스",
            rawRes = R.raw.clio_pet_3d,
            staticRes = R.drawable.pet_char_3d,
            srcWidth = 320, srcHeight = 480,
            heightDp = 150
        )
    )

    /** character 값에 해당하는 WebP 스펙. 기본(0)이면 null = 기존 원형 모드. */
    fun spec(mode: Int): Spec? = specs.firstOrNull { it.mode == mode }

    /**
     * 애니메이션 드로어블을 연다.
     * @param animate false면 정지 이미지(폴백)만 연다.
     */
    fun load(context: Context, spec: Spec, animate: Boolean = true): Drawable? {
        if (animate && Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            val animated = runCatching { decodeAnimated(context, spec.rawRes) }.getOrNull()
            if (animated != null) return animated
            Log.w("PetAssets", "AnimatedImageDrawable 실패 → 정지 이미지 폴백: ${spec.label}")
        }
        return context.getDrawable(spec.staticRes)
    }

    @android.annotation.TargetApi(Build.VERSION_CODES.P)
    private fun decodeAnimated(context: Context, rawRes: Int): Drawable {
        val source = ImageDecoder.createSource(context.resources, rawRes)
        val drawable = ImageDecoder.decodeDrawable(source) { decoder, _, _ ->
            // AnimatedImageDrawable은 소프트웨어 비트맵으로 디코드해야 모든 기기에서 안전하다.
            decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
        }
        if (drawable is AnimatedImageDrawable) {
            drawable.repeatCount = AnimatedImageDrawable.REPEAT_INFINITE
        }
        return drawable
    }

    /** 화면 꺼짐/일시정지 시 WebP 재생을 멈춘다(배터리). */
    fun setRunning(image: android.widget.ImageView?, run: Boolean) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) return
        val d = image?.drawable as? AnimatedImageDrawable ?: return
        if (run) {
            if (!d.isRunning) d.start()
        } else {
            if (d.isRunning) d.stop()
        }
    }

    fun isAnimated(image: android.widget.ImageView?): Boolean =
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.P &&
            image?.drawable is AnimatedImageDrawable
}
