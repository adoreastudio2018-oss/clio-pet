package com.clio.petapp

import android.animation.AnimatorSet
import android.animation.ObjectAnimator
import android.animation.PropertyValuesHolder
import android.animation.ValueAnimator
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.content.res.Configuration
import android.graphics.PixelFormat
import android.graphics.Rect
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.view.Gravity
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.WindowInsets
import android.view.WindowManager
import android.view.animation.AccelerateDecelerateInterpolator
import android.widget.ImageView
import kotlin.math.abs
import kotlin.random.Random

/**
 * 펫 오버레이 상주 서비스 (FGS specialUse).
 *
 * - 펫은 focusable=false 오버레이 창. 창 크기는 펫 크기 + 사방 [MARGIN_DP] 여백
 *   (idle 애니메이션이 창 안에서 움직이며 잘리지 않게 하기 위함, FLAG_NOT_TOUCH_MODAL)
 * - 드래그로 이동, 탭하면 대화 Activity 실행
 * - 위치는 화면 비율(0~1)로 저장, 폴더블 접힘/펼침 시 WindowMetrics로 재계산
 * - idle 애니메이션은 창 위치(LayoutParams x/y)와 분리해 안쪽 뷰의
 *   translation/rotation/scale에만 적용하므로 드래그를 방해하지 않는다.
 *   화면 꺼짐/일시정지 시 전부 멈춰 배터리를 아낀다.
 */
class PetService : Service() {

    companion object {
        const val ACTION_PAUSE = "com.clio.petapp.ACTION_PAUSE"
        const val ACTION_RESUME = "com.clio.petapp.ACTION_RESUME"
        const val ACTION_CHARACTER_CHANGED = "com.clio.petapp.ACTION_CHARACTER_CHANGED"
        private const val CHANNEL_ID = "pet_service"
        private const val NOTIF_ID = 1001

        /** 펫 주위 애니메이션 여백(dp). pet_view.xml의 padding과 일치시킬 것. */
        private const val MARGIN_DP = 18

        // idle 애니메이션 파라미터
        private const val BOB_DP = 6f          // 둥실거림 진폭
        private const val BOB_MS = 2000L       // 둥실거림 주기(왕복 절반)
        private const val SWAY_DEG = 3f        // 살랑거림 각도
        private const val SWAY_MS = 3000L      // 살랑거림 주기(왕복 절반)
        private const val JUMP_DP = 12f        // 점프 높이
        private const val JUMP_MS = 480L
        private const val TILT_DEG = 8f        // 갸웃 각도
        private const val TILT_MS = 700L
        private const val ACTION_MIN_MS = 8000L
        private const val ACTION_MAX_MS = 15000L

        @Volatile
        var isRunning: Boolean = false
            private set
    }

    private lateinit var windowManager: WindowManager
    private var petView: View? = null
    private var petBob: View? = null
    private var petJump: View? = null
    private var petImage: ImageView? = null
    private var hearts: List<View> = emptyList()
    private var heartAnims: List<ObjectAnimator> = emptyList()
    private var params: WindowManager.LayoutParams? = null
    private var paused = false
    private var screenOn = true

    private var breathing: ObjectAnimator? = null
    private var bob: ObjectAnimator? = null
    private var sway: ObjectAnimator? = null
    private var actionAnim: ObjectAnimator? = null

    // 세 번 탭 댄스
    private var tapCount = 0
    private var lastTapTime = 0L
    private var dancing = false
    private var danceSet: AnimatorSet? = null
    private var savedLp: IntArray? = null // x, y, width, height
    private val pendingTap = Runnable { openChat() }
    private val endDance = Runnable { stopDance() }

    private val handler = Handler(Looper.getMainLooper())
    private val randomAction = object : Runnable {
        override fun run() {
            if (!animationsActive()) return
            playRandomAction()
            handler.postDelayed(this, nextActionDelay())
        }
    }

    // 캐릭터(0/1/2) 적용 상태 추적용 — 중복 적용 방지
    private var appliedCharacter: Int = -1

    /** 모드 변경 시 펫 이미지 교체 (WebP 모드에서는 건드리지 않는다) */
    private val modeListener: (PetModeState) -> Unit = { state ->
        handler.post {
            if (!dancing && PetAssets.spec(PetPrefs.character(this)) == null) {
                petImage?.setImageResource(currentPetRes(state))
            }
        }
    }

    /** 선택한 캐릭터에 맞는 평소 이미지 (0=원형 아바타, 1=3D 큐티 캐릭터) */
    private fun currentPetRes(state: PetModeState = PetMode.current): Int =
        when (PetPrefs.character(this)) {
            1 -> R.drawable.pet_char_3d
            else -> state.drawableRes
        }

    private val screenReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            when (intent?.action) {
                Intent.ACTION_SCREEN_OFF -> {
                    screenOn = false
                    refreshAnimationState()
                }
                Intent.ACTION_SCREEN_ON -> {
                    screenOn = true
                    refreshAnimationState()
                }
            }
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        windowManager = getSystemService(WINDOW_SERVICE) as WindowManager
        createChannel()
        startForegroundCompat(buildNotification())
        registerScreenReceiver()
        PetMode.addListener(modeListener)
        // 시작 직후 connecting → 잠시 뒤 idle (연결 완료 연출)
        PetMode.set(PetModeState.CONNECTING)
        handler.postDelayed({
            if (PetMode.current == PetModeState.CONNECTING) PetMode.set(PetModeState.IDLE)
        }, 1500)
        isRunning = true
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_PAUSE -> setPaused(true)
            ACTION_RESUME -> setPaused(false)
            ACTION_CHARACTER_CHANGED -> applyCharacter(force = true)
            else -> showPet()
        }
        return START_STICKY
    }

    override fun onDestroy() {
        handler.removeCallbacks(pendingTap)
        handler.removeCallbacks(endDance)
        danceSet?.cancel()
        danceSet = null
        dancing = false
        cancelIdleAnimations()
        PetMode.removeListener(modeListener)
        runCatching { unregisterReceiver(screenReceiver) }
        PetAssets.setRunning(petImage, false)
        removePet()
        isRunning = false
        super.onDestroy()
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        // 접힘↔펼침·회전: 캐릭터 비율 기준으로 창 크기와 위치를 한 번에 재계산
        resizeWindow()
    }

    // ---------- 펫 표시/제거 ----------

    private fun showPet() {
        if (petView != null) return // 중복 addView 방지

        val view = LayoutInflater.from(this).inflate(R.layout.pet_view, null)
        petBob = view.findViewById(R.id.petBob)
        petJump = view.findViewById(R.id.petJump)
        petImage = view.findViewById(R.id.petImage)
        hearts = listOfNotNull(
            view.findViewById<View>(R.id.heart1),
            view.findViewById<View>(R.id.heart2),
            view.findViewById<View>(R.id.heart3)
        )
        val size = windowSizePx(resources.configuration)
        val lp = WindowManager.LayoutParams(
            size,
            size,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED,
            PixelFormat.TRANSLUCENT
        )
        lp.gravity = Gravity.TOP or Gravity.START
        applyRatioPosition(lp)
        params = lp

        view.setOnTouchListener(PetTouchListener())
        windowManager.addView(view, lp)
        petView = view

        // 캐릭터(원형/3D)에 맞춰 배경·여백·창 비율·애니메이션을 한 번에 적용
        applyCharacter(force = true)

        if (paused) view.visibility = View.GONE
        refreshAnimationState()
    }

    /**
     * 캐릭터 모드에 맞춰 (a) 원형 액자 유무, (b) 여백, (c) 창 비율, (d) 애니메이션을 적용한다.
     * 0 = 원형 아바타(3D 큐티 캐릭터의 얼굴), 1 = 3D WebP 애니메이션
     */
    private fun applyCharacter(force: Boolean = false) {
        val view = petView ?: return
        val img = petImage ?: return
        val frame = petJump ?: return
        val mode = PetPrefs.character(this)
        if (!force && mode == appliedCharacter) return
        appliedCharacter = mode

        val spec = PetAssets.spec(mode)
        val margin = dp(MARGIN_DP.toFloat()).toInt()

        if (spec == null) {
            // ---- 기본: 모드별 원형 액자 유지 ----
            view.setPadding(margin, margin, margin, margin)
            frame.setBackgroundResource(R.drawable.pet_ring_bg)
            val pad3 = dp(3f).toInt()
            img.setPadding(pad3, pad3, pad3, pad3)
            img.setImageDrawable(null)
            img.setImageResource(currentPetRes())
            startIdleAnimations()          // 둥실·살랑·숨쉬기
        } else {
            // ---- WebP 모드: 액자·여백 제거, 전신이 그대로 보이게 ----
            view.setPadding(0, 0, 0, 0)
            frame.background = null
            img.setPadding(0, 0, 0, 0)
            cancelIdleAnimations()         // WebP 자체가 움직이므로 이중 움직임 금지
            img.setImageDrawable(null)
            img.setImageDrawable(PetAssets.load(this, spec)?.also { d ->
                if (d is android.graphics.drawable.AnimatedImageDrawable) d.start()
            })
        }
        resizeWindow()
        refreshAnimationState()
    }

    /** 현재 캐릭터 비율에 정확히 맞춰 오버레이 창 크기를 다시 잡는다. */
    private fun resizeWindow() {
        val view = petView ?: return
        val lp = params ?: return
        val spec = PetAssets.spec(PetPrefs.character(this))

        if (spec == null) {
            val s = windowSizePx(resources.configuration)
            lp.width = s
            lp.height = s
        } else {
            // 커버 화면(좁음)에서는 20% 축소
            val narrow = resources.configuration.screenWidthDp in 1 until 400
            val heightPx = (dp(spec.heightDp.toFloat()) * if (narrow) 0.8f else 1f).toInt()
            lp.height = heightPx
            lp.width = (heightPx * spec.aspect).toInt().coerceAtLeast(1)
        }
        applyRatioPosition(lp)
        runCatching { windowManager.updateViewLayout(view, lp) }
    }

    private fun removePet() {
        val view = petView ?: return
        runCatching { windowManager.removeView(view) }
        petView = null
        petBob = null
        petJump = null
        petImage = null
        hearts = emptyList()
        params = null
    }

    private fun setPaused(value: Boolean) {
        paused = value
        petView?.visibility = if (value) View.GONE else View.VISIBLE
        refreshAnimationState()
        val nm = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
        nm.notify(NOTIF_ID, buildNotification())
    }

    // ---------- 위치 계산 (비율 기반) ----------

    /** 인셋(상태바·내비바·컷아웃)을 제외한 사용 가능 영역 */
    private fun usableBounds(): Rect {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val metrics = windowManager.currentWindowMetrics
            val bounds = Rect(metrics.bounds)
            val insets = metrics.windowInsets.getInsetsIgnoringVisibility(
                WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout()
            )
            bounds.left += insets.left
            bounds.top += insets.top
            bounds.right -= insets.right
            bounds.bottom -= insets.bottom
            return bounds
        }
        @Suppress("DEPRECATION")
        val dm = resources.displayMetrics
        val statusBar = statusBarHeightPx()
        return Rect(0, statusBar, dm.widthPixels, dm.heightPixels)
    }

    private fun statusBarHeightPx(): Int {
        val id = resources.getIdentifier("status_bar_height", "dimen", "android")
        return if (id > 0) resources.getDimensionPixelSize(id) else 0
    }

    private fun applyRatioPosition(lp: WindowManager.LayoutParams) {
        val usable = usableBounds()
        val travelX = (usable.width() - lp.width).coerceAtLeast(0)
        val travelY = (usable.height() - lp.height).coerceAtLeast(0)
        lp.x = usable.left + (PetPrefs.ratioX(this) * travelX).toInt()
        lp.y = usable.top + (PetPrefs.ratioY(this) * travelY).toInt()
    }

    private fun saveRatioPosition(lp: WindowManager.LayoutParams) {
        val usable = usableBounds()
        val travelX = (usable.width() - lp.width).coerceAtLeast(1)
        val travelY = (usable.height() - lp.height).coerceAtLeast(1)
        val rx = (lp.x - usable.left).toFloat() / travelX
        val ry = (lp.y - usable.top).toFloat() / travelY
        PetPrefs.saveRatios(this, rx, ry)
    }

    /** 커버 화면처럼 좁으면(screenWidthDp < 400) 배율 축소 */
    private fun petSizePx(config: Configuration): Int {
        val baseDp = PetPrefs.sizeDp(this)
        val scaledDp = if (config.screenWidthDp in 1 until 400) (baseDp * 0.75f) else baseDp.toFloat()
        return (scaledDp * resources.displayMetrics.density).toInt()
    }

    /** 창 크기 = 펫 크기 + 사방 여백 (애니메이션 이동 공간) */
    private fun windowSizePx(config: Configuration): Int =
        petSizePx(config) + 2 * dp(MARGIN_DP.toFloat()).toInt()

    private fun dp(value: Float): Float = value * resources.displayMetrics.density

    // ---------- idle 애니메이션 ----------

    private fun animationsActive(): Boolean = !paused && screenOn && petView != null

    private fun startIdleAnimations() {
        val img = petImage ?: return
        val bobView = petBob ?: return
        cancelIdleAnimations()

        // 숨쉬기: scale 1.0 ↔ 1.06 (기존 유지)
        breathing = ObjectAnimator.ofPropertyValuesHolder(
            img,
            PropertyValuesHolder.ofFloat(View.SCALE_X, 1f, 1.06f),
            PropertyValuesHolder.ofFloat(View.SCALE_Y, 1f, 1.06f)
        ).apply {
            duration = 1600
            repeatCount = ValueAnimator.INFINITE
            repeatMode = ValueAnimator.REVERSE
            start()
        }

        // 둥실거림: translationY ±6dp, 약 2초 주기 (코사인 보간 = 사인파 느낌)
        val bobPx = dp(BOB_DP)
        bob = ObjectAnimator.ofFloat(bobView, View.TRANSLATION_Y, -bobPx, bobPx).apply {
            duration = BOB_MS
            repeatCount = ValueAnimator.INFINITE
            repeatMode = ValueAnimator.REVERSE
            interpolator = AccelerateDecelerateInterpolator()
            start()
        }

        // 살랑거림: rotation ±3도, 약 3초 주기 (bob과 주기를 달리해 유기적으로)
        sway = ObjectAnimator.ofFloat(bobView, View.ROTATION, -SWAY_DEG, SWAY_DEG).apply {
            duration = SWAY_MS
            repeatCount = ValueAnimator.INFINITE
            repeatMode = ValueAnimator.REVERSE
            interpolator = AccelerateDecelerateInterpolator()
            start()
        }
    }

    /** 화면 꺼짐/일시정지 상태에 맞춰 애니메이션을 멈추거나 재개한다. */
    private fun refreshAnimationState() {
        handler.removeCallbacks(randomAction)
        val active = animationsActive()
        PetAssets.setRunning(petImage, active)

        if (active) {
            if (PetAssets.spec(PetPrefs.character(this)) == null) {
                listOfNotNull(breathing, bob, sway).forEach { if (it.isPaused) it.resume() }
                actionAnim?.let { if (it.isPaused) it.resume() }
            }
            handler.postDelayed(randomAction, nextActionDelay())
        } else {
            listOfNotNull(breathing, bob, sway, actionAnim).forEach {
                if (it.isRunning && !it.isPaused) it.pause()
            }
        }
    }

    private fun cancelIdleAnimations() {
        handler.removeCallbacks(randomAction)
        listOfNotNull(breathing, bob, sway, actionAnim).forEach { it.cancel() }
        breathing = null
        bob = null
        sway = null
        actionAnim = null
        // 취소 시 변환값을 원위치로 (다음 표시 때 잔상 방지)
        petBob?.let { it.translationY = 0f; it.rotation = 0f }
        petJump?.let { it.translationY = 0f; it.rotation = 0f }
        petImage?.let { it.scaleX = 1f; it.scaleY = 1f }
    }

    private fun nextActionDelay(): Long =
        ACTION_MIN_MS + Random.nextLong(ACTION_MAX_MS - ACTION_MIN_MS + 1)

    /** 8~15초마다 랜덤으로 작은 점프 또는 갸웃 중 하나를 재생한다. */
    private fun playRandomAction() {
        if (PetAssets.spec(PetPrefs.character(this)) != null) return   // WebP 자체 동작에 맡김
        val target = petJump ?: return
        actionAnim?.cancel()
        actionAnim = if (Random.nextBoolean()) {
            // 작은 점프: 빠르게 올라갔다 내려오기
            ObjectAnimator.ofFloat(target, View.TRANSLATION_Y, 0f, -dp(JUMP_DP), 0f).apply {
                duration = JUMP_MS
                interpolator = AccelerateDecelerateInterpolator()
            }
        } else {
            // 갸웃: 한쪽으로 기울어 잠깐 멈췄다 돌아오기
            val dir = if (Random.nextBoolean()) 1f else -1f
            ObjectAnimator.ofFloat(target, View.ROTATION, 0f, dir * TILT_DEG, dir * TILT_DEG, 0f).apply {
                duration = TILT_MS
                interpolator = AccelerateDecelerateInterpolator()
            }
        }
        actionAnim?.start()
    }

    private fun registerScreenReceiver() {
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_OFF)
            addAction(Intent.ACTION_SCREEN_ON)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(screenReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            registerReceiver(screenReceiver, filter)
        }
    }

    // ---------- 터치 (드래그/탭) ----------

    private inner class PetTouchListener : View.OnTouchListener {
        private var downRawX = 0f
        private var downRawY = 0f
        private var startX = 0
        private var startY = 0
        private var downTime = 0L
        private var dragging = false
        private val slop = ViewConfiguration.get(this@PetService).scaledTouchSlop

        override fun onTouch(v: View, event: MotionEvent): Boolean {
            val lp = params ?: return false
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downRawX = event.rawX
                    downRawY = event.rawY
                    startX = lp.x
                    startY = lp.y
                    downTime = System.currentTimeMillis()
                    dragging = false
                    return true
                }
                MotionEvent.ACTION_MOVE -> {
                    if (dancing) return true
                    val dx = event.rawX - downRawX
                    val dy = event.rawY - downRawY
                    if (!dragging && (abs(dx) > slop || abs(dy) > slop)) dragging = true
                    if (dragging) {
                        lp.x = startX + dx.toInt()
                        lp.y = startY + dy.toInt()
                        runCatching { windowManager.updateViewLayout(v, lp) }
                    }
                    return true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    if (dancing) return true
                    if (dragging) {
                        saveRatioPosition(lp)
                    } else if (System.currentTimeMillis() - downTime < 350) {
                        onPetTap()
                    }
                    return true
                }
            }
            return false
        }
    }

    /**
     * 탭 판정: 450ms 안에 세 번 탭하면 댄스, 아니면 잠시 기다렸다 대화 토글.
     * (세 번 탭을 기다리는 동안 대화창이 먼저 열리지 않게 지연 실행)
     */
    private fun onPetTap() {
        val now = System.currentTimeMillis()
        tapCount = if (now - lastTapTime > 450) 1 else tapCount + 1
        lastTapTime = now
        handler.removeCallbacks(pendingTap)
        if (tapCount >= 3) {
            tapCount = 0
            startDance()
        } else {
            handler.postDelayed(pendingTap, 450)
        }
    }

    /** 하트 3개를 위로 띄운다 (댄스 공통 연출) */
    private fun startHearts() {
        heartAnims = hearts.mapIndexed { idx, heart ->
            heart.visibility = View.VISIBLE
            heart.alpha = 1f
            heart.translationY = 0f
            ObjectAnimator.ofPropertyValuesHolder(
                heart,
                PropertyValuesHolder.ofFloat(View.TRANSLATION_Y, 0f, -dp(140f)),
                PropertyValuesHolder.ofFloat(View.ALPHA, 1f, 0f),
                PropertyValuesHolder.ofFloat(View.SCALE_X, 0.6f, 1.25f),
                PropertyValuesHolder.ofFloat(View.SCALE_Y, 0.6f, 1.25f)
            ).apply {
                duration = 1600
                startDelay = idx * 450L
                repeatCount = ValueAnimator.INFINITE
                interpolator = AccelerateDecelerateInterpolator()
                start()
            }
        }
    }

    /** 세 번 탭: 화면 가운데로 커져서 5초 춤추고 원래 자리·크기로 돌아간다. */
    private fun startDance() {
        val view = petView ?: return
        val lp = params ?: return
        val jump = petJump ?: return
        val img = petImage ?: return
        if (dancing) return
        dancing = true
        handler.removeCallbacks(randomAction)
        cancelIdleAnimations()

        savedLp = intArrayOf(lp.x, lp.y, lp.width, lp.height)
        val usable = usableBounds()
        val spec = PetAssets.spec(PetPrefs.character(this))

        if (spec != null) {
            // 이미 WebP가 계속 춤추는 중 → 창만 키우고 하트를 띄운다
            var danceH = dp(240f).toInt().coerceAtMost((usable.height() * 0.55f).toInt())
            var danceW = (danceH * spec.aspect).toInt()
            if (danceW > usable.width() * 0.9f) {
                danceW = (usable.width() * 0.9f).toInt()
                danceH = (danceW / spec.aspect).toInt()
            }
            lp.width = danceW
            lp.height = danceH
            lp.x = usable.left + (usable.width() - danceW) / 2
            lp.y = usable.top + (usable.height() - danceH) / 2
            runCatching { windowManager.updateViewLayout(view, lp) }
            PetAssets.setRunning(petImage, true)
            startHearts()
            handler.postDelayed(endDance, 5000)
            return
        }

        // ---- 원형 모드: 정지 아바타를 흔들어서 한 판 춤추게 한다 ----
        val danceSize = minOf((usable.width() * 0.62f).toInt(), dp(320f).toInt())
        lp.width = danceSize
        lp.height = danceSize
        lp.x = usable.left + (usable.width() - danceSize) / 2
        lp.y = usable.top + (usable.height() - danceSize) / 2
        runCatching { windowManager.updateViewLayout(view, lp) }

        img.setImageResource(currentPetRes())

        startHearts()

        // 점프 + 좌우 흔들기 + 기울이기 + 크기 펄스 (원형 이미지라 Y축 회전은 쓰지 않음)
        val bounce = ObjectAnimator.ofFloat(jump, View.TRANSLATION_Y, 0f, -dp(36f), 0f).apply {
            duration = 450
            repeatCount = 10
            interpolator = AccelerateDecelerateInterpolator()
        }
        val swayX = ObjectAnimator.ofFloat(jump, View.TRANSLATION_X, -dp(24f), dp(24f)).apply {
            duration = 450
            repeatCount = 10
            repeatMode = ValueAnimator.REVERSE
            interpolator = AccelerateDecelerateInterpolator()
        }
        val wiggle = ObjectAnimator.ofFloat(jump, View.ROTATION, -14f, 14f).apply {
            duration = 225
            repeatCount = 21
            repeatMode = ValueAnimator.REVERSE
            interpolator = AccelerateDecelerateInterpolator()
        }
        val pulse = ObjectAnimator.ofPropertyValuesHolder(
            img,
            PropertyValuesHolder.ofFloat(View.SCALE_X, 1f, 1.15f),
            PropertyValuesHolder.ofFloat(View.SCALE_Y, 1f, 1.15f)
        ).apply {
            duration = 450
            repeatCount = 10
            repeatMode = ValueAnimator.REVERSE
        }
        danceSet = AnimatorSet().apply {
            playTogether(bounce, swayX, wiggle, pulse)
            start()
        }
        handler.postDelayed(endDance, 5000)
    }

    private fun stopDance() {
        if (!dancing) return
        dancing = false
        danceSet?.cancel()
        danceSet = null
        heartAnims.forEach { it.cancel() }
        heartAnims = emptyList()
        hearts.forEach {
            it.visibility = View.GONE
            it.alpha = 1f
            it.translationY = 0f
            it.scaleX = 1f
            it.scaleY = 1f
        }
        if (PetAssets.spec(PetPrefs.character(this)) == null) {
            petImage?.setImageResource(currentPetRes())
        } else {
            PetAssets.setRunning(petImage, true)
        }
        petJump?.let {
            it.rotationY = 0f
            it.rotation = 0f
            it.translationY = 0f
            it.translationX = 0f
        }
        petImage?.let { it.scaleX = 1f; it.scaleY = 1f }

        val view = petView
        val lp = params
        val saved = savedLp
        if (view != null && lp != null && saved != null) {
            lp.x = saved[0]
            lp.y = saved[1]
            lp.width = saved[2]
            lp.height = saved[3]
            runCatching { windowManager.updateViewLayout(view, lp) }
        }
        savedLp = null
        if (PetAssets.spec(PetPrefs.character(this)) == null) startIdleAnimations()
        resizeWindow()                 // 캐릭터 비율 기준 크기로 복귀
        refreshAnimationState()
    }

    /** 펫 탭 토글: 대화창이 열려 있으면 닫고, 없으면 연다. */
    private fun openChat() {
        val open = ChatActivity.instance
        if (open != null) {
            open.finish()
            return
        }
        if (paused) setPaused(false)
        val intent = Intent(this, ChatActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        }
        startActivity(intent)
    }

    // ---------- 알림 ----------

    private fun createChannel() {
        val nm = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
        if (nm.getNotificationChannel(CHANNEL_ID) == null) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                getString(R.string.notif_channel_name),
                NotificationManager.IMPORTANCE_LOW
            )
            nm.createNotificationChannel(channel)
        }
    }

    private fun buildNotification(): Notification {
        val chatIntent = PendingIntent.getActivity(
            this, 0,
            Intent(this, ChatActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val toggleAction = if (paused) ACTION_RESUME else ACTION_PAUSE
        val toggleLabel = if (paused) R.string.notif_resume else R.string.notif_pause
        val toggleIntent = PendingIntent.getService(
            this, 1,
            Intent(this, PetService::class.java).setAction(toggleAction),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_pet)
            .setContentTitle(getString(R.string.notif_title))
            .setContentText(getString(R.string.notif_text))
            .setContentIntent(chatIntent)
            .setOngoing(true)
            .addAction(Notification.Action.Builder(null, getString(toggleLabel), toggleIntent).build())
            .build()
    }

    private fun startForegroundCompat(notification: Notification) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(
                NOTIF_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
            )
        } else {
            startForeground(NOTIF_ID, notification)
        }
    }
}
