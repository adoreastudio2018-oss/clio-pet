package com.clio.petapp

import android.app.Activity
import android.content.res.ColorStateList
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.TextUtils
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.inputmethod.EditorInfo
import android.widget.Button
import android.widget.EditText
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView

/**
 * 대화 화면 (2주차: 실제 API 스트리밍 연동).
 * 오버레이 창이 아닌 별도 반투명 Activity — 키보드·인셋·뒤로가기는 표준 Activity가 처리.
 *
 * 모드 트리거:
 * - 첫 API 시도: connecting → 첫 토큰 도착 시 working
 * - 이후 전송: working (대기+스트리밍)
 * - 긴 응답(300자 이상) 완료: milestone_level_up 잠깐 → idle
 * - 그 외 완료/오류: idle
 */
class ChatActivity : Activity() {

    companion object {
        /** 열려 있는 대화창 인스턴스 (펫 다시 탭하면 닫기 토글용) */
        @Volatile
        var instance: ChatActivity? = null

        /**
         * 도구 스키마 (OpenAI 호환 tools 형식, 이름 → 스키마).
         * 0.7.1: 모드별 권한 분리 — ModePolicy가 허용한 도구만 조립해서 모델에 준다.
         * 클라우드 모델은 기기 제어 도구 목록 자체를 볼 수 없다 (1차 방어).
         */
        private val TOOL_SCHEMAS = mapOf(
            "web_search" to """{"type":"function","function":{"name":"web_search","description":"웹에서 최신 정보를 검색한다","parameters":{"type":"object","properties":{"query":{"type":"string","description":"검색어"}},"required":["query"]}}}""",
            "save_note" to """{"type":"function","function":{"name":"save_note","description":"메모를 폰에 파일로 저장한다","parameters":{"type":"object","properties":{"title":{"type":"string","description":"메모 제목"},"content":{"type":"string","description":"메모 내용"}},"required":["title","content"]}}}""",
            "ask_clio" to """{"type":"function","function":{"name":"ask_clio","description":"어려운 문제, 긴 조사, PC 작업이 필요한 일을 메인 클리오(상위 에이전트)에게 맡긴다. 답이 오기까지 1~3분 걸릴 수 있다. 일상 대화나 간단한 질문에는 쓰지 않는다","parameters":{"type":"object","properties":{"question":{"type":"string","description":"메인 클리오에게 맡길 문제나 작업"}},"required":["question"]}}}""",
            "save_to_pc" to """{"type":"function","function":{"name":"save_to_pc","description":"글·자료를 사용자의 PC에 파일로 저장한다","parameters":{"type":"object","properties":{"filename":{"type":"string","description":"저장할 파일명 (확장자 포함)"},"content":{"type":"string","description":"파일 내용 (텍스트)"}},"required":["filename","content"]}}}""",
            "list_files" to """{"type":"function","function":{"name":"list_files","description":"폰 폴더의 파일·폴더 목록을 본다","parameters":{"type":"object","properties":{"path":{"type":"string","description":"폴더 경로 (예: Download, DCIM, /sdcard/Pictures)"}},"required":["path"]}}}""",
            "read_file" to """{"type":"function","function":{"name":"read_file","description":"폰의 텍스트 파일을 읽는다","parameters":{"type":"object","properties":{"path":{"type":"string","description":"파일 경로"}},"required":["path"]}}}""",
            "move_file" to """{"type":"function","function":{"name":"move_file","description":"폰 파일을 다른 위치로 이동한다","parameters":{"type":"object","properties":{"from":{"type":"string","description":"원본 파일 경로"},"to":{"type":"string","description":"이동할 폴더 경로 또는 새 파일 경로"}},"required":["from","to"]}}}""",
            "delete_file" to """{"type":"function","function":{"name":"delete_file","description":"폰 파일을 삭제한다 (실행 전에 사용자에게 확인을 받는다)","parameters":{"type":"object","properties":{"path":{"type":"string","description":"삭제할 파일 경로"}},"required":["path"]}}}""",
            "open_camera" to """{"type":"function","function":{"name":"open_camera","description":"카메라 앱을 연다","parameters":{"type":"object","properties":{}}}}""",
            "open_app" to """{"type":"function","function":{"name":"open_app","description":"설치된 앱을 이름으로 찾아 실행한다","parameters":{"type":"object","properties":{"name":{"type":"string","description":"앱 이름 (예: 카카오톡, 유튜브)"}},"required":["name"]}}}""",
            "make_call" to """{"type":"function","function":{"name":"make_call","description":"전화를 건다 (걸기 전에 사용자에게 확인을 받는다)","parameters":{"type":"object","properties":{"number":{"type":"string","description":"전화번호"},"name":{"type":"string","description":"상대 이름 (선택)"}},"required":["number"]}}}""",
            "open_settings" to """{"type":"function","function":{"name":"open_settings","description":"안드로이드 설정 화면을 연다","parameters":{"type":"object","properties":{"type":{"type":"string","description":"location(위치), battery(배터리), notification(알림), wifi, bluetooth, app(앱 정보) 중 하나"}},"required":["type"]}}}""",
            "read_sms" to """{"type":"function","function":{"name":"read_sms","description":"폰의 최근 문자(SMS)를 읽는다. 로컬 모드 전용 — 문자 내용은 폰 밖으로 나가지 않는다","parameters":{"type":"object","properties":{"days":{"type":"integer","description":"며칠치 문자를 볼지 (기본 7, 최대 30)"}}}}}""",
        )

        /** PC 브리지 기본 주소 (로컬/사설망) */
        private const val BRIDGE_BASE = "http://localhost:8090"

        private const val REQ_PICK_FILE = 42
        private const val REQ_CAMERA = 43
        private const val REQ_CALL = 45
        private const val REQ_MIC = 46
        private const val REQ_SMS = 47

        /** 사진 분석용 NVIDIA 비전 모델 (2026-12-01 테스트 통과) */
        private const val VISION_MODEL = "nvidia/nemotron-3-nano-omni-30b-a3b-reasoning"
    }

    private lateinit var messages: LinearLayout
    private lateinit var scroll: ScrollView
    private lateinit var input: EditText
    private lateinit var btnSend: ImageButton
    private lateinit var modeBadge: TextView
    private lateinit var statusDot: View
    private lateinit var errorChip: TextView

    private val handler = Handler(Looper.getMainLooper())
    private lateinit var db: ChatDb
    private var apiClient: ApiClient? = null
    private var streaming = false
    private var firstRequestDone = false
    private var partialText = ""
    // 헤더 상태 글씨: 스트리밍 중에는 프로바이더 상태가 모드 라벨보다 우선한다.
    private var currentProvider: String? = null
    // 스트리밍 중인 펫 말풍선의 응답자 배지 (프로바이더가 정해지면 글씨 갱신, P4)
    private var streamingBadge: TextView? = null
    private var statusOverride: String? = null
    // 대화 시트 확대 여부 (기본 260dp, 확대 시 화면 62%)
    private var sheetExpanded = false
    private var desiredScrollHeight = 0
    private val pendingQueue = ArrayDeque<String>()
    private var toolLoopCount = 0
    private val turnToolMessages = mutableListOf<ApiClient.ApiMessage>()
    // 로컬 모델 생성 중단 플래그 (대화창 닫힘 시 true)
    @Volatile
    private var localStopFlag = false
    // 음성 입력/출력 (0.7.0)
    private var speechRecognizer: android.speech.SpeechRecognizer? = null
    private var tts: android.speech.tts.TextToSpeech? = null
    private var ttsReady = false
    // TTS 초기화 전에 표시된 인사말 (초기화 완료 시 읽어줌)
    private var pendingGreeting: String? = null
    private var ttsEnabled: Boolean
        get() = getSharedPreferences("voice_settings", MODE_PRIVATE).getBoolean("tts_enabled", false)
        set(value) = getSharedPreferences("voice_settings", MODE_PRIVATE).edit()
            .putBoolean("tts_enabled", value).apply()

    /** 헤더에 상시 표시할 두뇌 이름 (0.7.1 P3 — 지금 어느 두뇌로 답하는지 항상 보이게) */
    private fun brainLabel(): String = when (ProviderConfig.providerMode(this)) {
        ProviderMode.LOCAL -> {
            val name = ProviderConfig.localModelName(this)?.removeSuffix(".gguf")
            if (name.isNullOrBlank()) "로컬" else "로컬 · $name"
        }
        ProviderMode.RAON -> "라온"
        ProviderMode.EXAONE -> "EXAONE"
        ProviderMode.NVIDIA -> "NVIDIA"
        ProviderMode.AUTO -> "자동"
    }

    /** 프로바이더 표시 이름("라온 (KRAFTON)")을 배지용 짧은 이름으로 */
    private fun shortProviderName(name: String): String =
        name.substringBefore(" (").trim().ifBlank { name }

    /** 현재 모드에서 허용된 도구만 조립한 tools JSON (0.7.1 design note 4-4) */
    private fun toolsJsonForCurrentMode(): String? {
        val allowed = ModePolicy.allowedTools(this)
        val arr = org.json.JSONArray()
        for (name in allowed) TOOL_SCHEMAS[name]?.let { arr.put(org.json.JSONObject(it)) }
        return if (arr.length() == 0) null else arr.toString()
    }

    /** 로컬 모델 출력에서 <tool_call>{...}</tool_call>를 찾아 도구 호출로 변환 (design note 4-6) */
    private fun parseToolCall(text: String): ApiClient.ToolCall? {
        val m = Regex(
            "<tool_call>\\s*(\\{.*?\\})\\s*</tool_call>",
            RegexOption.DOT_MATCHES_ALL
        ).find(text) ?: return null
        return runCatching {
            val obj = org.json.JSONObject(m.groupValues[1])
            val name = obj.optString("name")
            if (name.isBlank()) return null
            val args = obj.optJSONObject("arguments")?.toString() ?: "{}"
            ApiClient.ToolCall(id = "local", name = name, arguments = args)
        }.getOrNull()
    }

    private fun isOnline(): Boolean {
        // 0.7.2: ACCESS_NETWORK_STATE 권한이 없으면 SecurityException이 나므로 방어.
        // 조회에 실패하면 온라인으로 간주해 도구 실행을 막지 않는다.
        return try {
            val cm = getSystemService(CONNECTIVITY_SERVICE) as android.net.ConnectivityManager
            val caps = cm.getNetworkCapabilities(cm.activeNetwork) ?: return false
            caps.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
                caps.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_VALIDATED)
        } catch (t: Throwable) {
            true
        }
    }

    private fun updateBadge(state: PetModeState = PetMode.current) {
        modeBadge.text = statusOverride ?: when (state) {
            PetModeState.IDLE -> "[${brainLabel()}] 대기 중"
            PetModeState.CONNECTING -> "연결 중..."
            else -> state.label
        }
        statusDot.backgroundTintList = ColorStateList.valueOf(
            when {
                statusOverride?.startsWith("⚠") == true -> 0xFFE5484D.toInt()
                state == PetModeState.CONNECTING -> 0xFFFFB020.toInt()
                state == PetModeState.WORKING ||
                    state == PetModeState.MAKING_SOMETHING ||
                    state == PetModeState.WAITING_FOR_SUBAGENTS -> 0xFF3B82F6.toInt()
                state == PetModeState.MILESTONE_LEVEL_UP -> 0xFFF06AA8.toInt()
                else -> 0xFF34C759.toInt()
            }
        )
    }

    private val modeListener: (PetModeState) -> Unit = { state ->
        handler.post { updateBadge(state) }
    }

    private fun showOverflowMenu(anchor: View) {
        val density = resources.displayMetrics.density
        fun d(v: Int) = (v * density).toInt()

        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = getDrawable(R.drawable.menu_card_bg)
            setPadding(d(6), d(6), d(6), d(6))
            elevation = d(8).toFloat()
        }

        val popup = android.widget.PopupWindow(
            card,
            d(196),
            android.view.ViewGroup.LayoutParams.WRAP_CONTENT,
            true
        ).apply {
            isOutsideTouchable = true
            elevation = d(8).toFloat()
        }

        fun addItem(label: String, action: () -> Unit) {
            val row = TextView(this).apply {
                text = label
                textSize = 14f
                setTextColor(0xFF22222B.toInt())
                setPadding(d(12), d(11), d(12), d(11))
                background = getDrawable(android.R.drawable.list_selector_background)
                setOnClickListener {
                    popup.dismiss()
                    action()
                }
            }
            card.addView(row)
        }

        fun addDivider() {
            card.addView(View(this).apply {
                layoutParams = LinearLayout.LayoutParams(
                    android.view.ViewGroup.LayoutParams.MATCH_PARENT, d(1)
                ).apply {
                    marginStart = d(12)
                    marginEnd = d(12)
                }
                setBackgroundColor(0x14000000)
            })
        }

        addItem("대화 내보내기") { exportChat() }
        addDivider()
        addItem(if (ttsEnabled) "답 읽어주기 끄기" else "답 읽어주기 켜기") { toggleTts() }
        addDivider()
        addItem("설정") {
            val intent = android.content.Intent(this, MainActivity::class.java)
            intent.putExtra(MainActivity.EXTRA_SHOW_SETUP, true)
            startActivity(intent)
        }
        addDivider()
        addItem(if (sheetExpanded) "대화창 축소" else "대화창 확대") { toggleSheetHeight() }

        popup.showAsDropDown(anchor, -d(196) + anchor.width, d(2))
    }

    private fun toggleSheetHeight() {
        sheetExpanded = !sheetExpanded
        desiredScrollHeight = if (sheetExpanded) {
            (resources.displayMetrics.heightPixels * 0.62f).toInt()
        } else {
            dp(260)
        }
        applyScrollHeight(findViewById(R.id.chatRoot))
        scrollToBottom()
    }

    /** 에러는 말풍선 대신 1줄 칩으로. 6초 뒤 자동으로 사라지고 탭하면 즉시 닫힌다. */
    private val hideError = Runnable { hideErrorChip() }

    private fun showErrorChip(message: String) {
        errorChip.text = friendlyError(message)
        errorChip.visibility = View.VISIBLE
        handler.removeCallbacks(hideError)
        handler.postDelayed(hideError, 6000)
    }

    private fun hideErrorChip() {
        handler.removeCallbacks(hideError)
        errorChip.visibility = View.GONE
    }

    /** 긴 기술 오류를 사용자가 읽을 수 있는 한 줄로 줄인다. */
    private fun friendlyError(message: String): String = when {
        message.contains("Cleartext", true) || message.contains("HTTP traffic", true) ->
            "http 주소가 막혔어요 · 설정에서 Base URL을 https로 바꿔 주세요"
        message.contains("timeout", true) || message.contains("timed out", true) ->
            "응답이 늦어요 · 잠시 뒤 다시 보내 주세요"
        message.contains("401") || message.contains("403") ->
            "API 키가 거부됐어요 · 설정에서 키를 확인해 주세요"
        message.contains("429") -> "요청이 몰렸어요 · 1분 뒤 다시 시도해 주세요"
        message.contains("UnknownHost", true) || message.contains("Unable to resolve", true) ->
            "인터넷 연결을 확인해 주세요"
        else -> message.take(60)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        instance = this
        setContentView(R.layout.activity_chat)

        messages = findViewById(R.id.messages)
        scroll = findViewById(R.id.scrollMessages)
        input = findViewById(R.id.input)
        btnSend = findViewById(R.id.btnSend)
        modeBadge = findViewById(R.id.modeBadge)
        statusDot = findViewById(R.id.statusDot)
        errorChip = findViewById(R.id.errorChip)
        db = ChatDb(this)

        errorChip.setOnClickListener { hideErrorChip() }

        // 바깥(딤 영역) 탭하면 닫기, 시트 영역 탭은 소비
        val root = findViewById<android.view.View>(R.id.chatRoot)
        root.setOnClickListener { finish() }
        (root as? android.view.ViewGroup)?.getChildAt(0)?.setOnClickListener { /* 소비 */ }

        findViewById<ImageButton>(R.id.btnClose).setOnClickListener { finish() }
        findViewById<ImageButton>(R.id.btnMore).setOnClickListener { showOverflowMenu(it) }

        // 키보드가 올라오면(창 높이 축소) 대화 영역 높이를 보이는 영역에 맞춰 줄인다.
        // 확대 상태에서는 고정 높이가 키보드 위 공간보다 커서 입력칸이 가려지던 문제 수정.
        root.viewTreeObserver.addOnGlobalLayoutListener {
            applyScrollHeight(root)
        }

        // 시트 위쪽 손잡이/헤더를 위아래로 끌어 대화 영역 높이 조절
        var dragStartY = 0f
        var dragStartHeight = 0
        val dragListener = android.view.View.OnTouchListener { _, event ->
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    dragStartY = event.rawY
                    dragStartHeight = scroll.height
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dy = (dragStartY - event.rawY).toInt()
                    val minH = dp(180)
                    val maxH = (resources.displayMetrics.heightPixels * 0.78f).toInt()
                    desiredScrollHeight = (dragStartHeight + dy).coerceIn(minH, maxH)
                    applyScrollHeight(root)
                    sheetExpanded = desiredScrollHeight > dp(300)
                    true
                }
                else -> false
            }
        }
        findViewById<android.view.View>(R.id.dragHandle).setOnTouchListener(dragListener)
        findViewById<android.view.View>(R.id.chatHeader).setOnTouchListener(dragListener)
        btnSend.setOnClickListener { send() }
        findViewById<ImageButton>(R.id.btnAttach).setOnClickListener { pickFile() }
        findViewById<ImageButton>(R.id.btnMic).setOnClickListener { startVoiceInput() }
        initTts()
        input.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_SEND) {
                send()
                true
            } else {
                false
            }
        }

        // 모드 표시 초기화 + 구독
        updateBadge()
        PetMode.addListener(modeListener)

        // 저장된 대화 불러오기
        val history = db.loadAll()
        if (history.isEmpty()) {
            val greeting = when {
                ProviderConfig.providerMode(this) == ProviderMode.LOCAL ->
                    if (ProviderConfig.localModelPath(this)?.let { java.io.File(it).exists() } == true) {
                        "안녕! 나 클리오야. 로컬 모델로 대화할게. 오늘도 같이 일하자."
                    } else {
                        "안녕! 나 클리오야. 로컬 모델 파일이 아직 없어. 'API 설정'에서 GGUF 파일을 선택해줘."
                    }
                buildTargets().isEmpty() ->
                    "안녕! 나 클리오야. 아직 API 키가 없어서 대화는 못 해. 메인 화면 'API 설정'에서 키를 입력해줘."
                else -> "안녕! 나 클리오야. 오늘도 같이 일하자."
            }
            addBubble(greeting, fromPet = true)
            speakReply(greeting)
        } else {
            for (m in history) {
                if (m.role == "assistant") {
                    // 0.7.1 이전 기록은 provider가 없어 "알 수 없음" (P4)
                    addProviderBadge(m.provider ?: "알 수 없음")
                    addBubble(m.content, fromPet = true, compactTop = true)
                } else {
                    addBubble(m.content, fromPet = false)
                }
            }
            // 오랜만에 채팅을 열면 짧게 인사 (표시만, 기록에는 남기지 않음)
            val lastTs = history.last().ts
            if (System.currentTimeMillis() - lastTs > 10 * 60 * 1000) {
                val greeting = "안녕! 오늘도 같이 일하자."
                addBubble(greeting, fromPet = true)
                speakReply(greeting)
            }
        }
    }

    override fun onDestroy() {
        if (instance === this) instance = null
        localStopFlag = true
        LocalEngine.requestCancel() // 로컬 생성 중이면 중단 요청 (design note 3-5)
        runCatching { speechRecognizer?.destroy() }
        speechRecognizer = null
        runCatching { tts?.stop(); tts?.shutdown() }
        tts = null
        apiClient?.cancel()
        // 스트리밍 도중 닫혔으면 부분 응답이라도 저장 (앞뒤 공백 제거, 빈 응답은 저장 안 함)
        val partialClean = partialText.trim()
        if (streaming && partialClean.isNotEmpty()) {
            val who = if (ModePolicy.isLocal(this)) "로컬"
            else currentProvider?.let { shortProviderName(it) }
            runCatching { db.insert("assistant", partialClean, who) }
        }
        PetMode.removeListener(modeListener)
        runCatching { db.close() }
        super.onDestroy()
    }

    override fun onResume() {
        super.onResume()
        // 설정에서 모드를 바꾸고 돌아오면 헤더 두뇌 표시를 즉시 갱신 (P3)
        if (::modeBadge.isInitialized) updateBadge()
    }

    /**
     * 선택 방식에 맞는 프로바이더 중 키가 입력된 것만 모은다.
     * AUTO면 폴백 순서 전체, 수동 고정이면 선택한 하나만.
     */
    private fun buildTargets(): List<ApiClient.Target> {
        val targets = mutableListOf<ApiClient.Target>()
        val selected = ProviderConfig.selectedIds(this).toSet()
        for (def in ProviderConfig.ORDER) {
            if (def.id !in selected) continue
            val key = SecretStore.getKey(this, def.id)
            if (!key.isNullOrBlank()) {
                targets.add(
                    ApiClient.Target(
                        def = def,
                        baseUrl = ProviderConfig.baseUrl(this, def.id),
                        model = ProviderConfig.model(this, def.id),
                        apiKey = key
                    )
                )
            }
        }
        return targets
    }

    private fun send() {
        val text = input.text.toString().trim()
        if (text.isEmpty()) return
        input.text.clear()

        db.insert("user", text)
        addBubble(text, fromPet = false)

        if (streaming) {
            // 입력 큐: 생각하는 동안 쓴 글은 대기시켜두고 끝나면 순서대로 보낸다
            pendingQueue.addLast(text)
            updateBadge()
            return
        }
        startRequest()
    }

    private fun startRequest() {
        // 로컬 모델 모드: 클라우드 대신 폰 안 GGUF 모델로 대화 (0.7.1부터 도구 호출 지원)
        if (ProviderConfig.providerMode(this) == ProviderMode.LOCAL) {
            streaming = true
            partialText = ""
            currentProvider = "로컬 모델"
            localStopFlag = false
            addProviderBadge("로컬")
            val petBubble = addBubble("생각 중...", fromPet = true, compactTop = true)
            statusOverride = if (firstRequestDone) null else "연결 중..."
            PetMode.set(
                if (firstRequestDone) PetModeState.WORKING else PetModeState.CONNECTING
            )
            updateBadge()
            startLocalRequest(petBubble)
            return
        }

        val targets = buildTargets()
        if (targets.isEmpty()) {
            val mode = ProviderConfig.providerMode(this)
            val msg = if (mode == ProviderMode.AUTO) {
                "API 키가 아직 없어. 메인 화면 'API 설정'에서 라온·EXAONE·NVIDIA 중 하나의 키를 입력해줘."
            } else {
                val name = ProviderConfig.ORDER.first { it.id.name == mode.name }.displayName
                "${name} 고정 모드인데 그 키가 없어. 'API 설정'에서 키를 입력하거나 자동 모드로 바꿔줘."
            }
            addBubble(msg, fromPet = true)
            return
        }

        streaming = true
        toolLoopCount = 0
        turnToolMessages.clear()
        partialText = ""
        currentProvider = null
        streamingBadge = addProviderBadge(brainLabel())
        val petBubble = addBubble("생각 중...", fromPet = true, compactTop = true)

        // 첫 API 시도는 connecting, 이후는 working
        statusOverride = if (firstRequestDone) null else "연결 중..."
        PetMode.set(
            if (firstRequestDone) PetModeState.WORKING else PetModeState.CONNECTING
        )
        updateBadge()

        runStream(targets, petBubble)
    }

    /** 로컬 모드 시스템 프롬프트용 도구 안내 (2048 ctx에 맞게 압축한 목록) */
    private fun localToolBlock(): String {
        val hints = mapOf(
            "web_search" to "web_search(query): 웹 검색",
            "save_note" to "save_note(title, content): 메모 저장",
            "ask_clio" to "ask_clio(question): 메인 클리오에게 맡기기 (어려운 일)",
            "save_to_pc" to "save_to_pc(filename, content): PC에 저장",
            "list_files" to "list_files(path): 폴더 목록 보기",
            "read_file" to "read_file(path): 파일 읽기",
            "move_file" to "move_file(from, to): 파일 이동",
            "delete_file" to "delete_file(path): 파일 삭제 (확인 후 실행됨)",
            "open_camera" to "open_camera(): 카메라 열기",
            "open_app" to "open_app(name): 앱 실행",
            "make_call" to "make_call(number, name): 전화 걸기 (확인 후 실행됨)",
            "open_settings" to "open_settings(type): 설정 열기 (location/battery/notification/wifi/bluetooth/app)",
            "read_sms" to "read_sms(days): 최근 문자 읽기 (기본 7일)"
        )
        val allowed = ModePolicy.allowedTools(this)
        val list = hints.filterKeys { it in allowed }.values.joinToString("\n")
        if (list.isEmpty()) return ""
        return """
            [도구] 아래 형식으로만 출력해. 설명 없이 JSON 한 덩어리만:
            <tool_call>{"name":"open_app","arguments":{"name":"카카오톡"}}</tool_call>
            사용 가능 도구:
            $list
            [규칙] 문자·SMS를 읽어달라는 요청이면 반드시 read_sms를 호출해. "문자를 전송해 주세요" 같은 답은 금지.
            날씨·뉴스·가격 등 최신 정보가 필요하면 반드시 web_search를 호출해.
            파일·폴더를 봐달라는 요청이면 list_files나 read_file을 호출해.
            예시: <tool_call>{"name":"read_sms","arguments":{"days":7}}</tool_call>
            예시: <tool_call>{"name":"web_search","arguments":{"query":"서울 날씨"}}</tool_call>
            예시: <tool_call>{"name":"list_files","arguments":{"path":"/storage/emulated/0/Download"}}</tool_call>
            도구가 필요 없으면 그냥 답해.
        """.trimIndent()
    }

    /** 로컬 GGUF 모델로 응답 생성 (백그라운드 스레드, 0.7.1부터 도구 호출 지원) */
    private fun startLocalRequest(petBubble: TextView) {
        val modelPath = ProviderConfig.localModelPath(this)
        if (modelPath.isNullOrBlank() || !java.io.File(modelPath).exists()) {
            petBubble.text = "로컬 모델 파일이 아직 없어. 'API 설정'에서 GGUF 파일을 선택해줘."
            streaming = false
            statusOverride = null
            currentProvider = null
            PetMode.set(PetModeState.IDLE)
            updateBadge()
            processQueue()
            return
        }
        Thread {
            try {
                if (!LocalEngine.isLoaded(modelPath)) {
                    handler.post {
                        statusOverride = "로컬 모델 불러오는 중..."
                        petBubble.text = "로컬 모델 불러오는 중..."
                        updateBadge()
                    }
                }
                // 실패 시 원인별 LocalException을 던진다 (0.7.1)
                LocalEngine.ensureLoaded(modelPath)

                val turns = ProviderConfig.contextTurns(this).coerceAtMost(6)
                val toolBlock = localToolBlock()
                val sys = "너는 사용자의 개인 비서 펫 '클리오'야. 한국어로 친근하고 간결하게 대화해." +
                    if (toolBlock.isNotEmpty()) "\n$toolBlock" else ""
                val msgs = mutableListOf("system" to sys)
                for (m in db.loadRecentTurns(turns)) {
                    msgs.add(m.role to m.content)
                }
                // Qwen3 /no_think는 system이 아니라 마지막 user 턴에서 동작한다 (L1)
                val lastUserIdx = msgs.indexOfLast { it.first == "user" }
                if (lastUserIdx >= 0) {
                    msgs[lastUserIdx] = "user" to (msgs[lastUserIdx].second + " /no_think")
                }

                var answer = ""
                var hops = 0
                while (true) {
                    var hopText = ""
                    var firstTok = true
                    answer = LocalEngine.generate(
                        msgs,
                        onToken = { piece ->
                            handler.post {
                                hopText += piece
                                partialText = hopText
                                // 도구 호출 JSON이 화면에 새지 않게 잘라서 표시
                                val display = hopText.substringBefore("<tool_call>").trimStart()
                                if (firstTok) {
                                    if (display.isEmpty()) return@post
                                    firstTok = false
                                    firstRequestDone = true
                                    statusOverride = "로컬 모델 대답 쓰는 중..."
                                    PetMode.set(PetModeState.WORKING)
                                    updateBadge()
                                }
                                petBubble.text = display
                                scrollToBottom()
                            }
                        },
                        shouldStop = { localStopFlag }
                    )
                    // 도구 실행 루프 (최대 2회, 가이드 4-6)
                    val call = parseToolCall(answer)
                    if (call == null || hops >= 2) break
                    hops++
                    handler.post {
                        petBubble.text = "도구 쓰는 중... (${call.name})"
                        statusOverride = "도구 쓰는 중..."
                        PetMode.set(PetModeState.MAKING_SOMETHING)
                        updateBadge()
                        scrollToBottom()
                    }
                    val result = executeTool(call) // ModePolicy 2차 방어를 그대로 통과
                    msgs += "assistant" to answer
                    msgs += "user" to "도구 결과: ${result.take(1500)}\n이 결과로 사용자에게 답해줘. /no_think"
                }

                handler.post {
                    val clean = answer.substringBefore("<tool_call>").trim()
                    petBubble.text = clean.ifEmpty { "(빈 응답)" }
                    makeCollapsible(petBubble)
                    if (clean.isNotEmpty()) {
                        db.insert("assistant", clean, "로컬")
                        speakReply(clean)
                    }
                    streaming = false
                    statusOverride = null
                    currentProvider = null
                    if (clean.length >= 300) {
                        PetMode.showMilestoneBriefly()
                    } else {
                        PetMode.set(PetModeState.IDLE)
                    }
                    updateBadge()
                    scrollToBottom()
                    processQueue()
                }
            } catch (t: Throwable) {
                // Exception만 잡으면 OOM/UnsatisfiedLinkError에서 앱이 죽는다 (L7)
                android.util.Log.e("ClioLocal", "local request failed", t)
                handler.post {
                    val reason = when (t) {
                        is LocalEngine.BusyException ->
                            "이미 답을 만들고 있어요. 잠시만 기다려 주세요."
                        is LocalEngine.LocalException -> t.message ?: "로컬 모델 오류"
                        is OutOfMemoryError -> "메모리가 부족해 로컬 모델을 못 돌려요"
                        else -> "${t.javaClass.simpleName}: ${t.message ?: ""}"
                    }
                    val partialClean = partialText.trim()
                    if (partialClean.isNotEmpty()) {
                        val display = "$partialClean\n\n…(답이 중간에 끊겼어요)"
                        petBubble.text = display
                        makeCollapsible(petBubble)
                        db.insert("assistant", display, "로컬")
                    } else {
                        // 원인을 말풍선에 그대로 (P5) — 로컬 모드에서는 네트워크 안내 금지
                        petBubble.text = "⚠️ $reason"
                    }
                    streaming = false
                    statusOverride = null
                    currentProvider = null
                    PetMode.set(PetModeState.IDLE)
                    updateBadge()
                    scrollToBottom()
                    processQueue()
                }
            }
        }.start()
    }

    private fun runStream(targets: List<ApiClient.Target>, petBubble: TextView, forceFinal: Boolean = false) {
        val turns = ProviderConfig.contextTurns(this)
        val context = mutableListOf(
            ApiClient.ApiMessage(
                "system",
                "너는 사용자의 개인 비서 펫 '클리오'야. 한국어로 친근하고 간결하게 대화해. " +
                    "날씨·뉴스·가격처럼 최신 정보가 필요하면 반드시 web_search 도구를 써서 확인한 뒤 답해. " +
                    "메모로 남겨달라고 하면 save_note 도구를 써. " +
                    "어렵거나 긴 조사, PC 작업이 필요한 일은 ask_clio 도구로 메인 클리오에게 맡겨. " +
                    "PC에 저장해달라고 하면 save_to_pc 도구를 써. " +
                    // 0.7.1 권한 분리: 클라우드 모드에서는 기기 제어 도구가 없다 (로컬 전용)
                    "폰 파일·앱 실행·전화 같은 기기 제어는 로컬 모델 모드에서만 가능해."
            )
        )
        for (m in db.loadRecentTurns(turns)) {
            context.add(ApiClient.ApiMessage(m.role, m.content))
        }
        context.addAll(turnToolMessages)

        val client = ApiClient()
        apiClient = client
        var firstToken = true
        client.stream(targets, context, if (forceFinal) null else toolsJsonForCurrentMode(), object : ApiClient.Callback {
            override fun onProviderStart(providerName: String) {
                handler.post {
                    currentProvider = providerName
                    streamingBadge?.text = shortProviderName(providerName)
                    if (firstToken) {
                        statusOverride = "$providerName 생각 중..."
                        updateBadge()
                        petBubble.text = "생각 중... ($providerName)"
                    }
                }
            }

            override fun onToken(text: String) {
                handler.post {
                    partialText += text
                    // 선행 개행/공백 토큰만으로는 첫줄이 비어 보이므로 표시에서 제거.
                    // 중간 문단 구분 개행은 trimStart가 건드리지 않아 유지된다.
                    val display = partialText.trimStart()
                    if (firstToken) {
                        // 공백이 아닌 내용이 도착했을 때만 "생각 중..."에서 전환
                        if (display.isEmpty()) return@post
                        firstToken = false
                        firstRequestDone = true
                        statusOverride = "${currentProvider ?: "클리오"} 대답 쓰는 중..."
                        PetMode.set(PetModeState.WORKING)
                        updateBadge()
                    }
                    petBubble.text = display
                    scrollToBottom()
                }
            }

            override fun onComplete(fullText: String, providerName: String) {
                handler.post {
                    // 앞뒤 공백 제거 후 표시·저장 (내부 개행 유지), 빈 응답은 저장 안 함
                    val clean = fullText.trim()
                    petBubble.text = clean
                    makeCollapsible(petBubble)
                    streamingBadge?.text = shortProviderName(providerName)
                    if (clean.isNotEmpty()) {
                        db.insert("assistant", clean, shortProviderName(providerName))
                        speakReply(clean)
                    }
                    streaming = false
                    statusOverride = null
                    currentProvider = null
                    if (clean.length >= 300) {
                        PetMode.showMilestoneBriefly()
                    } else {
                        PetMode.set(PetModeState.IDLE)
                    }
                    updateBadge()
                    scrollToBottom()
                    processQueue()
                }
            }

            override fun onToolCalls(calls: List<ApiClient.ToolCall>, providerName: String) {
                handler.post {
                    if (toolLoopCount >= 3) {
                        // 한도 도달: 중단하지 않고 도구 없이 최종 답을 쓰게 한다
                        turnToolMessages.add(
                            ApiClient.ApiMessage(
                                "user",
                                "도구 호출 한도에 도달했어. 더 이상 검색하지 말고 지금까지 얻은 정보만으로 최종 답을 작성해줘. 정보가 부족하면 부족하다고 솔직히 말해줘."
                            )
                        )
                        partialText = ""
                        petBubble.text = "정리 중... ($providerName)"
                        statusOverride = "$providerName 대답 쓰는 중..."
                        PetMode.set(PetModeState.WORKING)
                        updateBadge()
                        runStream(targets, petBubble, forceFinal = true)
                        return@post
                    }
                    toolLoopCount++
                    petBubble.text = "도구 쓰는 중... (${calls.joinToString { it.name }})"
                    statusOverride = "도구 쓰는 중..."
                    PetMode.set(PetModeState.MAKING_SOMETHING)
                    updateBadge()
                    // assistant tool_calls 메시지를 맥락에 추가
                    val tcJson = org.json.JSONArray()
                    for (c in calls) {
                        tcJson.put(
                            org.json.JSONObject()
                                .put("id", c.id)
                                .put("type", "function")
                                .put(
                                    "function",
                                    org.json.JSONObject()
                                        .put("name", c.name)
                                        .put("arguments", c.arguments)
                                )
                        )
                    }
                    turnToolMessages.add(
                        ApiClient.ApiMessage("assistant", null, toolCallsJson = tcJson.toString())
                    )
                    Thread {
                        for (c in calls) {
                            val result = executeTool(c)
                            turnToolMessages.add(
                                ApiClient.ApiMessage("tool", result, toolCallId = c.id)
                            )
                        }
                        handler.post {
                            partialText = ""
                            petBubble.text = "생각 중... ($providerName)"
                            statusOverride = "$providerName 대답 쓰는 중..."
                            PetMode.set(PetModeState.WORKING)
                            updateBadge()
                            runStream(targets, petBubble)
                        }
                    }.start()
                }
            }

            override fun onError(message: String) {
                handler.post {
                    val partialClean = partialText.trim()
                    if (partialClean.isNotEmpty()) {
                        val display = "$partialClean\n\n…(답이 중간에 끊겼어요)"
                        petBubble.text = display
                        makeCollapsible(petBubble)
                        db.insert(
                            "assistant", display,
                            currentProvider?.let { shortProviderName(it) }
                        )
                    } else {
                        // 원인을 말풍선에 그대로 (P5)
                        petBubble.text = "⚠️ ${friendlyError(message)}"
                    }
                    showErrorChip(message)
                    streaming = false
                    statusOverride = null
                    currentProvider = null
                    PetMode.set(PetModeState.IDLE)
                    updateBadge()
                    scrollToBottom()
                    processQueue()
                }
            }
        })
    }

    /** 큐에 대기 중인 다음 메시지가 있으면 이어서 처리한다 */
    private fun processQueue() {
        if (streaming) return
        if (pendingQueue.isEmpty()) return
        pendingQueue.removeFirst()
        startRequest()
    }

    /** 도구 실행 (백그라운드 스레드에서 호출) */
    private fun executeTool(call: ApiClient.ToolCall): String {
        // 0.7.2: 검사 단계(ModePolicy/isOnline)까지 try 안에 넣고 Throwable을 잡는다.
        // 클라우드 경로는 catch 없는 Thread에서 호출되므로, 예외가 새면 앱이 종료된다.
        return try {
            // 2차 방어 (0.7.1): 스키마를 안 줬어도 실행 시점에 한 번 더 검사 (프롬프트 인젝션 대비)
            if (!ModePolicy.allows(this, call.name)) {
                return "'${call.name}' 도구는 ${ModePolicy.modeLabel(this)} 모드에서 허용되지 않아요. " +
                    "기기 제어 도구는 '로컬 모델' 모드에서만 쓸 수 있어요."
            }
            if (call.name in ModePolicy.NEEDS_NETWORK && !isOnline()) {
                return "오프라인 상태라 '${call.name}'는 지금 쓸 수 없어요."
            }
            val args = org.json.JSONObject(call.arguments.ifBlank { "{}" })
            when (call.name) {
                "web_search" -> webSearch(args.optString("query"))
                "save_note" -> saveNote(args.optString("title"), args.optString("content"))
                "ask_clio" -> askClio(args.optString("question"))
                "save_to_pc" -> saveToPc(args.optString("filename"), args.optString("content"))
                "list_files" -> listFiles(args.optString("path"))
                "read_file" -> readFile(args.optString("path"))
                "move_file" -> moveFile(args.optString("from"), args.optString("to"))
                "delete_file" -> deleteFileTool(args.optString("path"))
                "open_camera" -> openCamera()
                "open_app" -> openApp(args.optString("name"))
                "make_call" -> makeCall(args.optString("number"), args.optString("name"))
                "open_settings" -> openSettings(args.optString("type"))
                "read_sms" -> readSms(args.optInt("days", 7))
                else -> "알 수 없는 도구: ${call.name}"
            }
        } catch (t: Throwable) {
            "도구 실행 실패: ${t.message ?: t.javaClass.simpleName}"
        }
    }

    private fun httpPostJson(url: String, json: String): String {
        val conn = (java.net.URL(url).openConnection() as java.net.HttpURLConnection).apply {
            connectTimeout = 10_000
            readTimeout = 20_000
            requestMethod = "POST"
            doOutput = true
            setRequestProperty("Content-Type", "application/json; charset=utf-8")
            setRequestProperty("User-Agent", "ClioPet/0.4")
        }
        conn.outputStream.use { it.write(json.toByteArray(Charsets.UTF_8)) }
        return conn.inputStream.bufferedReader(Charsets.UTF_8).readText()
    }

    /** 메인 클리오에게 어려운 일을 맡기고 답을 기다린다 (PC 브리지 경유) */
    private fun askClio(question: String): String {
        if (question.isBlank()) return "맡길 내용이 비어 있어요."
        PetMode.set(PetModeState.WAITING_FOR_SUBAGENTS)
        return try {
            val recent = db.loadRecentTurns(5).joinToString("\n") {
                (if (it.role == "user") "사용자: " else "클리오: ") + it.content.take(300)
            }
            val body = org.json.JSONObject().apply {
                put("question", question)
                put("context", recent)
            }.toString()
            val askRes = org.json.JSONObject(httpPostJson("$BRIDGE_BASE/ask", body))
            val id = askRes.optString("id")
            if (id.isBlank()) return "브리지 요청 실패: ${askRes.optString("error", "id 없음")}"
            val deadline = System.currentTimeMillis() + 240_000
            while (System.currentTimeMillis() < deadline) {
                Thread.sleep(5_000)
                val res = org.json.JSONObject(httpGet("$BRIDGE_BASE/result/$id"))
                if (res.optString("status") == "done") {
                    return res.optString("answer").ifBlank { "(빈 답)" }
                }
            }
            "메인 클리오 답이 아직 안 왔어요. 나중에 다시 물어봐 주세요."
        } catch (e: Exception) {
            "브리지 연결 실패: ${e.message ?: e.javaClass.simpleName} (PC 브리지가 켜져 있는지 확인해 주세요)"
        } finally {
            PetMode.set(PetModeState.WORKING)
        }
    }

    /** 텍스트를 PC에 파일로 저장한다 */
    private fun saveToPc(filename: String, content: String): String {
        if (filename.isBlank()) return "파일명이 비어 있어요."
        return try {
            val body = org.json.JSONObject().apply {
                put("filename", filename)
                put(
                    "content_base64",
                    android.util.Base64.encodeToString(content.toByteArray(Charsets.UTF_8), android.util.Base64.NO_WRAP)
                )
            }.toString()
            val res = org.json.JSONObject(httpPostJson("$BRIDGE_BASE/upload", body))
            if (res.optString("status") == "saved") {
                "PC에 저장했어요: ${res.optString("path")} (${res.optLong("bytes")}바이트)"
            } else {
                "저장 실패: ${res.optString("error", "알 수 없는 오류")}"
            }
        } catch (e: Exception) {
            "PC 저장 실패: ${e.message ?: e.javaClass.simpleName} (PC 브리지가 켜져 있는지 확인해 주세요)"
        }
    }

    /** + 버튼: 카메라/사진/동영상/파일 메뉴를 띄운다. 고른 것은 PC로 바로 간다 (여러 개 선택 가능) */
    private fun pickFile() {
        val items = arrayOf("카메라", "사진", "동영상", "파일")
        android.app.AlertDialog.Builder(this)
            .setItems(items) { _, which ->
                when (which) {
                    0 -> takePhoto()
                    1 -> pickFiles("image/*")
                    2 -> pickFiles("video/*")
                    else -> pickFiles("*/*")
                }
            }
            .show()
    }

    private var cameraUri: android.net.Uri? = null

    private fun takePhoto() {
        // AndroidX 없이: API 29+는 MediaStore에 빈 항목을 만들어 그 Uri에 촬영 결과를 받는다
        cameraUri = if (android.os.Build.VERSION.SDK_INT >= 29) {
            val values = android.content.ContentValues().apply {
                put(android.provider.MediaStore.Images.Media.DISPLAY_NAME, "photo_${System.currentTimeMillis()}.jpg")
                put(android.provider.MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
                put(android.provider.MediaStore.Images.Media.RELATIVE_PATH, "Pictures/ClioPet")
            }
            contentResolver.insert(android.provider.MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
        } else {
            null // 구버전: 썸네일 반환 방식
        }
        val intent = android.content.Intent(android.provider.MediaStore.ACTION_IMAGE_CAPTURE).apply {
            cameraUri?.let {
                putExtra(android.provider.MediaStore.EXTRA_OUTPUT, it)
                addFlags(android.content.Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
            }
        }
        @Suppress("DEPRECATION")
        startActivityForResult(intent, REQ_CAMERA)
    }

    private fun pickFiles(type: String) {
        val intent = android.content.Intent(android.content.Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(android.content.Intent.CATEGORY_OPENABLE)
            this.type = type
            putExtra(android.content.Intent.EXTRA_ALLOW_MULTIPLE, true)
        }
        @Suppress("DEPRECATION")
        startActivityForResult(intent, REQ_PICK_FILE)
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: android.content.Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (resultCode != RESULT_OK) return
        if (requestCode == REQ_CAMERA) {
            val uri = cameraUri ?: run {
                // 구버전 썸네일: 비트맵을 캐시 파일로 저장해 사용
                @Suppress("DEPRECATION")
                val bmp = data?.extras?.get("data") as? android.graphics.Bitmap ?: return
                val dir = java.io.File(cacheDir, "camera").apply { mkdirs() }
                val file = java.io.File(dir, "photo_${System.currentTimeMillis()}.jpg")
                file.outputStream().use { bmp.compress(android.graphics.Bitmap.CompressFormat.JPEG, 90, it) }
                android.net.Uri.fromFile(file)
            }
            uploadAttachments(listOf(uri))
            return
        }
        if (requestCode != REQ_PICK_FILE || data == null) return
        val uris = mutableListOf<android.net.Uri>()
        data.clipData?.let { clip ->
            for (i in 0 until clip.itemCount) clip.getItemAt(i).uri?.let { uris.add(it) }
        }
        if (uris.isEmpty()) data.data?.let { uris.add(it) }
        if (uris.isNotEmpty()) uploadAttachments(uris)
    }

    private fun displayName(uri: android.net.Uri): String {
        var name = "attachment"
        runCatching {
            contentResolver.query(uri, null, null, null, null)?.use { c ->
                val idx = c.getColumnIndex(android.provider.OpenableColumns.DISPLAY_NAME)
                if (idx >= 0 && c.moveToFirst()) name = c.getString(idx) ?: name
            }
        }
        if (name == "attachment") name = uri.lastPathSegment ?: name
        return name
    }

    /** 사진을 NVIDIA 비전 모델로 분석한다 (라온·EXAONE·네모트론 울트라는 텍스트 전용이라 이 경로 사용) */
    private fun visionAnalyze(uri: android.net.Uri, question: String): String {
        val key = SecretStore.getKey(this, ProviderId.NVIDIA)
            ?: return "NVIDIA 키가 없어서 사진 분석을 못 해요. API 설정에서 NVIDIA 키를 넣어주세요."
        return try {
            val bmp = contentResolver.openInputStream(uri)?.use {
                android.graphics.BitmapFactory.decodeStream(it)
            } ?: return "사진을 읽을 수 없어요."
            val maxSide = 1024
            val scale = minOf(1f, maxSide.toFloat() / maxOf(bmp.width, bmp.height))
            val scaled = if (scale < 1f) {
                android.graphics.Bitmap.createScaledBitmap(
                    bmp, (bmp.width * scale).toInt(), (bmp.height * scale).toInt(), true
                )
            } else bmp
            val out = java.io.ByteArrayOutputStream()
            scaled.compress(android.graphics.Bitmap.CompressFormat.JPEG, 80, out)
            val b64 = android.util.Base64.encodeToString(out.toByteArray(), android.util.Base64.NO_WRAP)
            val prompt = "질문과 같은 언어로 간결하게 답해줘. (Answer in the same language as the question, concisely.)\n$question"
            val body = org.json.JSONObject().apply {
                put("model", VISION_MODEL)
                put("max_tokens", 2000)
                put("messages", org.json.JSONArray().put(org.json.JSONObject().apply {
                    put("role", "user")
                    put("content", org.json.JSONArray()
                        .put(org.json.JSONObject().apply {
                            put("type", "text"); put("text", prompt)
                        })
                        .put(org.json.JSONObject().apply {
                            put("type", "image_url")
                            put("image_url", org.json.JSONObject().apply {
                                put("url", "data:image/jpeg;base64,$b64")
                            })
                        }))
                }))
            }.toString()
            val conn = (java.net.URL("https://integrate.api.nvidia.com/v1/chat/completions")
                .openConnection() as java.net.HttpURLConnection).apply {
                requestMethod = "POST"
                doOutput = true
                connectTimeout = 15_000
                readTimeout = 120_000
                setRequestProperty("Content-Type", "application/json")
                setRequestProperty("Authorization", "Bearer $key")
            }
            conn.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
            val stream = if (conn.responseCode in 200..299) conn.inputStream else conn.errorStream
            val text = stream.bufferedReader(Charsets.UTF_8).readText()
            val json = org.json.JSONObject(text)
            if (json.has("choices")) {
                val msg = json.getJSONArray("choices").getJSONObject(0).getJSONObject("message")
                val content = msg.optString("content")
                if (content.isNotBlank() && content != "null") content
                else msg.optString("reasoning_content").ifBlank { "(빈 답)" }
            } else {
                "사진 분석 실패: ${text.take(200)}"
            }
        } catch (e: Exception) {
            "사진 분석 실패: ${e.message ?: e.javaClass.simpleName}"
        }
    }

    private fun uploadAttachments(uris: List<android.net.Uri>) {
        // 로컬 모드: 사진·파일은 기기 밖(PC 업로드·NVIDIA 비전)으로 나간다.
        // 명시 확인 없이는 차단 (0.7.1 권한 정책, design note 4-7)
        if (ModePolicy.isLocal(this)) {
            android.app.AlertDialog.Builder(this)
                .setTitle("로컬 모드에서 외부 전송")
                .setMessage(
                    "로컬 모드에서는 사진·파일을 밖으로 보내지 않아요.\n" +
                        "보내면 PC에 저장되고, 사진은 NVIDIA(클라우드)가 분석해요. 그래도 보낼까요?"
                )
                .setPositiveButton("보내기") { _, _ -> doUploadAttachments(uris) }
                .setNegativeButton("취소", null)
                .show()
            return
        }
        doUploadAttachments(uris)
    }

    private fun doUploadAttachments(uris: List<android.net.Uri>) {
        val names = uris.map { displayName(it) }
        val question = input.text.toString().trim()
        if (question.isNotEmpty()) input.text.clear()
        addBubble("📎 " + names.joinToString(", ") + if (question.isNotEmpty()) "\n$question" else "", fromPet = false)
        val status = addBubble("PC로 보내는 중... (0/${uris.size})", fromPet = true)
        PetMode.set(PetModeState.MAKING_SOMETHING)
        Thread {
            val lines = mutableListOf<String>()
            val imageUris = mutableListOf<android.net.Uri>()
            val savedPaths = mutableListOf<String>()
            uris.forEachIndexed { i, uri ->
                val name = names[i]
                val mime = contentResolver.getType(uri) ?: ""
                val line = try {
                    val bytes = contentResolver.openInputStream(uri)?.use { it.readBytes() }
                        ?: throw IllegalStateException("파일을 읽을 수 없어요")
                    if (bytes.size > 30 * 1024 * 1024) {
                        "$name: 파일이 너무 커요 (30MB 초과)"
                    } else {
                        val body = org.json.JSONObject().apply {
                            put("filename", name)
                            put(
                                "content_base64",
                                android.util.Base64.encodeToString(bytes, android.util.Base64.NO_WRAP)
                            )
                        }.toString()
                        val res = org.json.JSONObject(httpPostJson("$BRIDGE_BASE/upload", body))
                        if (res.optString("status") == "saved") {
                            val path = res.optString("path")
                            if (mime.startsWith("image/")) imageUris.add(uri) else savedPaths.add(path)
                            "$name → $path (${res.optLong("bytes")}바이트)"
                        } else {
                            "$name: 저장 실패 (${res.optString("error", "알 수 없는 오류")})"
                        }
                    }
                } catch (e: Exception) {
                    "$name: 전송 실패 (${e.message ?: e.javaClass.simpleName})"
                }
                lines.add(line)
                handler.post { status.text = "PC로 보내는 중... (${i + 1}/${uris.size})" }
            }
            val result = StringBuilder("PC 저장 결과:\n" + lines.joinToString("\n"))
            // 사진: NVIDIA 비전 모델이 바로 분석
            for (uri in imageUris) {
                handler.post { status.text = "사진 분석 중..." }
                result.append("\n\n📷 사진 분석:\n").append(
                    visionAnalyze(uri, question.ifBlank { "이 사진을 설명해줘." })
                )
            }
            // 사진 외 파일: 메인 클리오 분석은 백그라운드로 분리 — 대화 흐름을 막지 않는다
            if (savedPaths.isNotEmpty()) {
                result.append("\n\n파일 분석은 백그라운드에서 하고 있어. 끝나면 아래에 알려줄게. 대화는 계속해도 돼.")
                val q = "첨부 파일들을 보고 설명해줘: " + savedPaths.joinToString(", ") +
                    if (question.isNotEmpty()) "\n사용자 질문: $question" else ""
                Thread {
                    val answer = askClio(q)
                    handler.post {
                        addBubble("🤖 파일 분석 결과:\n$answer", fromPet = true)
                        db.insert("assistant", "파일 분석 결과: $answer", "메인 클리오")
                        scrollToBottom()
                    }
                }.start()
            }
            handler.post {
                status.text = result.toString()
                db.insert("user", "📎 " + names.joinToString(", "))
                db.insert("assistant", result.toString())
                PetMode.set(PetModeState.IDLE)
                updateBadge()
                scrollToBottom()
            }
        }.start()
    }

    private fun httpGet(url: String): String {
        val conn = (java.net.URL(url).openConnection() as java.net.HttpURLConnection).apply {
            connectTimeout = 10_000
            readTimeout = 15_000
            setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android 16) ClioPet/0.4")
        }
        return conn.inputStream.bufferedReader(Charsets.UTF_8).readText()
    }

    private fun webSearch(query: String): String {
        if (query.isBlank()) return "검색어가 비어 있어요."
        // 날씨 질문은 wttr.in이 가장 정확하다 (영어 질의도 감지)
        if (Regex("날씨|weather|기온|온도", RegexOption.IGNORE_CASE).containsMatchIn(query)) {
            runCatching { weatherSearch(query) }.getOrNull()?.let { return it }
        }
        // 주가 질문은 네이버 금융 API가 실시간 시세를 준다 (DDG·위키는 시세가 없음)
        if (Regex("주가|주식|종가|시세|코스피|코스닥|stock|share price", RegexOption.IGNORE_CASE).containsMatchIn(query)) {
            runCatching { stockSearch(query) }.getOrNull()?.let { return it }
        }
        // 1차: DuckDuckGo instant answer
        runCatching {
            val url = "https://api.duckduckgo.com/?q=" +
                java.net.URLEncoder.encode(query, "UTF-8") + "&format=json&no_html=1&skip_disambig=1"
            val json = org.json.JSONObject(httpGet(url))
            val sb = StringBuilder()
            val abstract = json.optString("AbstractText")
            if (abstract.isNotBlank()) sb.append(abstract).append("\n")
            val topics = json.optJSONArray("RelatedTopics")
            if (topics != null) {
                var count = 0
                for (i in 0 until topics.length()) {
                    if (count >= 5) break
                    val t = topics.optJSONObject(i) ?: continue
                    val text = t.optString("Text")
                    if (text.isNotBlank()) {
                        sb.append("- ").append(text).append("\n")
                        count++
                    }
                }
            }
            if (sb.isNotBlank()) return sb.toString().trim()
        }
        // 2차: 위키백과 검색
        runCatching {
            val url = "https://ko.wikipedia.org/w/api.php?action=query&list=search&srsearch=" +
                java.net.URLEncoder.encode(query, "UTF-8") + "&srlimit=3&format=json"
            val json = org.json.JSONObject(httpGet(url))
            val results = json.optJSONObject("query")?.optJSONArray("search")
            if (results != null && results.length() > 0) {
                val sb = StringBuilder()
                for (i in 0 until results.length()) {
                    val r = results.optJSONObject(i) ?: continue
                    val snippet = r.optString("snippet")
                        .replace(Regex("<[^>]+>"), "")
                    sb.append("- ").append(r.optString("title")).append(": ")
                        .append(snippet).append("\n")
                }
                if (sb.isNotBlank()) return sb.toString().trim()
            }
        }
        return "검색 결과가 없어요."
    }

    private fun weatherSearch(query: String): String? {
        // 질의에서 지역명 추출 (날씨/오늘/내일/현재 등 제거)
        val place = query.replace(
            Regex("날씨|오늘|내일|현재|지금|알려줘|어때|검색|weather|today|tomorrow|current|now|in|the", RegexOption.IGNORE_CASE),
            ""
        ).trim().ifBlank { "Seoul" }
        val url = "https://wttr.in/" + java.net.URLEncoder.encode(place, "UTF-8") + "?format=j1"
        val json = org.json.JSONObject(httpGet(url))
        val cur = json.optJSONArray("current_condition")?.optJSONObject(0) ?: return null
        val today = json.optJSONArray("weather")?.optJSONObject(0)
        val sb = StringBuilder()
        sb.append(place).append(" 현재 날씨: ")
            .append(cur.optString("temp_C")).append("°C (체감 ")
            .append(cur.optString("FeelsLikeC")).append("°C), 습도 ")
            .append(cur.optString("humidity")).append("%, 구름 ")
            .append(cur.optString("cloudcover")).append("%")
        if (today != null) {
            sb.append("\n오늘 최고 ").append(today.optString("maxtempC"))
                .append("°C / 최저 ").append(today.optString("mintempC")).append("°C")
        }
        return sb.toString()
    }

    /** 국내 주요 종목명 → 종목코드 (네이버 금융 API용) */
    private val stockCodes = mapOf(
        "삼성전자" to "005930", "SK하이닉스" to "000660", "하이닉스" to "000660",
        "현대차" to "005380", "현대자동차" to "005380", "기아" to "000270",
        "네이버" to "035420", "NAVER" to "035420", "카카오" to "035720",
        "LG에너지솔루션" to "373220", "삼성바이오로직스" to "207940",
        "셀트리온" to "068270", "POSCO홀딩스" to "005490", "포스코홀딩스" to "005490",
        "삼성SDI" to "006400", "LG화학" to "051910", "현대모비스" to "012330",
        "KB금융" to "105560", "신한지주" to "055550", "하나금융지주" to "086790",
        "삼성물산" to "028260", "LG전자" to "066570", "SK텔레콤" to "017670",
        "KT" to "030200", "크래프톤" to "259960", "엔씨소프트" to "036570",
        "넷마블" to "251270", "카카오뱅크" to "323410", "두산에너빌리티" to "034020",
        "한화에어로스페이스" to "012450", "삼성전기" to "009150", "SK이노베이션" to "096770"
    )

    private fun stockSearch(query: String): String? {
        val code = Regex("\\b\\d{6}\\b").find(query)?.value
            ?: stockCodes.entries.firstOrNull { query.contains(it.key, ignoreCase = true) }?.value
            ?: return null
        val json = org.json.JSONObject(
            httpGet("https://m.stock.naver.com/api/stock/$code/basic")
        )
        val name = json.optString("stockName").ifBlank { code }
        val close = json.optString("closePrice")
        val diff = json.optString("compareToPreviousClosePrice")
        val ratio = json.optString("fluctuationsRatio")
        val direction = json.optJSONObject("compareToPreviousPrice")?.optString("text") ?: ""
        val status = json.optString("marketStatus")
        val tradedAt = json.optString("localTradedAt")
        if (close.isBlank()) return null
        val sb = StringBuilder()
        sb.append(name).append(" (").append(code).append(") ")
            .append(if (status == "OPEN") "현재가" else "종가").append(" ")
            .append(close).append("원")
        if (diff.isNotBlank()) {
            sb.append(", 전일 대비 ").append(direction).append(" ").append(diff)
                .append("원 (").append(ratio).append("%)")
        }
        if (tradedAt.isNotBlank()) sb.append("\n기준: ").append(tradedAt)
        // 최근 5거래일 종가 추세 (Yahoo Finance)
        runCatching {
            val yj = org.json.JSONObject(
                httpGet("https://query1.finance.yahoo.com/v8/finance/chart/$code.KS?range=5d&interval=1d")
            )
            val result = yj.optJSONObject("chart")?.optJSONArray("result")?.optJSONObject(0)
            val closes = result?.optJSONObject("indicators")?.optJSONArray("quote")
                ?.optJSONObject(0)?.optJSONArray("close")
            if (closes != null && closes.length() > 0) {
                val vals = mutableListOf<String>()
                for (i in 0 until closes.length()) {
                    if (!closes.isNull(i)) vals.add(String.format("%.0f", closes.optDouble(i)))
                }
                if (vals.isNotEmpty()) sb.append("\n최근 종가 추세: ").append(vals.joinToString(" → "))
            }
        }
        return sb.toString()
    }

    private fun saveNote(title: String, content: String): String {
        val safeTitle = title.ifBlank { "메모" }.replace(Regex("[\\\\/:*?\"<>|]"), "_")
        val dir = java.io.File(filesDir, "notes").apply { mkdirs() }
        val file = java.io.File(dir, "$safeTitle.txt")
        file.writeText(content, Charsets.UTF_8)
        return "메모를 저장했어요: ${file.name}"
    }

    // ---------- 확인 플로우 (삭제·전화 등 되돌리기 어려운 동작) ----------

    /**
     * 채팅에 확인 말풍선을 띄우고 사용자가 누를 때까지 기다린다 (백그라운드 스레드에서 호출).
     * 3분 안에 응답이 없으면 취소로 처리한다.
     */
    private fun confirmAction(title: String, message: String, confirmLabel: String): Boolean {
        val latch = java.util.concurrent.CountDownLatch(1)
        val result = java.util.concurrent.atomic.AtomicBoolean(false)
        handler.post {
            val box = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setBackgroundResource(R.drawable.bubble_pet)
                setPadding(dp(12), dp(8), dp(12), dp(8))
                val lp = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                )
                lp.gravity = Gravity.START
                lp.topMargin = dp(6)
                lp.bottomMargin = dp(2)
                layoutParams = lp
            }
            val tv = TextView(this).apply {
                text = "$title\n$message"
                textSize = 15f
                setTextColor(getColor(R.color.ink))
            }
            box.addView(tv)
            val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
            val btnOk = Button(this).apply { text = confirmLabel }
            val btnCancel = Button(this).apply { text = "취소" }
            btnOk.setOnClickListener {
                result.set(true)
                tv.text = "$title\n$message\n→ 실행함"
                btnOk.isEnabled = false
                btnCancel.isEnabled = false
                latch.countDown()
            }
            btnCancel.setOnClickListener {
                result.set(false)
                tv.text = "$title\n$message\n→ 취소함"
                btnOk.isEnabled = false
                btnCancel.isEnabled = false
                latch.countDown()
            }
            row.addView(btnOk)
            row.addView(btnCancel)
            box.addView(row)
            messages.addView(box)
            scrollToBottom()
        }
        latch.await(180, java.util.concurrent.TimeUnit.SECONDS)
        return result.get()
    }

    // ---------- 파일 도구 (0.7.0) ----------

    private fun hasAllFilesAccess(): Boolean =
        android.os.Build.VERSION.SDK_INT < 30 ||
            android.os.Environment.isExternalStorageManager()

    private fun fileAccessError(): String =
        "파일 접근 권한이 없어요. 'API 설정' 화면에서 '모든 파일 접근'을 허용해 주세요."

    /** 상대 경로는 /sdcard 기준으로 해석한다 */
    private fun resolvePath(raw: String): java.io.File {
        var p = raw.trim()
        if (p.startsWith("~/")) p = "/sdcard/" + p.removePrefix("~/")
        if (p == "~") p = "/sdcard"
        if (!p.startsWith("/")) p = "/sdcard/$p"
        return java.io.File(p)
    }

    private fun humanSize(bytes: Long): String = when {
        bytes < 1024 -> "${bytes}B"
        bytes < 1024 * 1024 -> String.format("%.1fKB", bytes / 1024.0)
        bytes < 1024 * 1024 * 1024 -> String.format("%.1fMB", bytes / (1024.0 * 1024))
        else -> String.format("%.2fGB", bytes / (1024.0 * 1024 * 1024))
    }

    private fun listFiles(path: String): String {
        if (!hasAllFilesAccess()) return fileAccessError()
        val dir = resolvePath(path)
        if (!dir.exists()) return "폴더가 없어요: ${dir.absolutePath}"
        if (!dir.isDirectory) return "폴더가 아니에요: ${dir.absolutePath}"
        val entries = dir.listFiles() ?: return "목록을 읽을 수 없어요: ${dir.absolutePath}"
        val sorted = entries.sortedWith(compareBy({ !it.isDirectory }, { it.name.lowercase() }))
        val sb = StringBuilder("${dir.absolutePath} (${sorted.size}개):\n")
        for (f in sorted.take(100)) {
            if (f.isDirectory) sb.append("📁 ").append(f.name).append('\n')
            else sb.append("📄 ").append(f.name).append(" (").append(humanSize(f.length())).append(")\n")
        }
        if (sorted.size > 100) sb.append("…외 ${sorted.size - 100}개")
        return sb.toString().trim()
    }

    private fun readFile(path: String): String {
        if (!hasAllFilesAccess()) return fileAccessError()
        val file = resolvePath(path)
        if (!file.exists()) return "파일이 없어요: ${file.absolutePath}"
        if (!file.isFile) return "파일이 아니에요: ${file.absolutePath}"
        if (file.length() > 1024 * 1024) {
            return "파일이 너무 커요 (${humanSize(file.length())}). 1MB 이하 텍스트만 읽을 수 있어요."
        }
        val bytes = file.readBytes()
        if (bytes.take(8192).any { it.toInt() == 0 }) {
            return "텍스트 파일이 아니에요 (바이너리 파일): ${file.name}"
        }
        val text = String(bytes, Charsets.UTF_8)
        return if (text.length > 8000) {
            text.take(8000) + "\n…(길어서 잘렸어요, 전체 ${text.length}자)"
        } else {
            text
        }
    }

    private fun moveFile(from: String, to: String): String {
        if (!hasAllFilesAccess()) return fileAccessError()
        val src = resolvePath(from)
        if (!src.exists()) return "원본이 없어요: ${src.absolutePath}"
        var dest = resolvePath(to)
        if (dest.isDirectory) dest = java.io.File(dest, src.name)
        if (dest.exists()) return "대상에 이미 파일이 있어요: ${dest.absolutePath}"
        dest.parentFile?.mkdirs()
        val ok = src.renameTo(dest) || runCatching {
            src.inputStream().use { input -> dest.outputStream().use { input.copyTo(it) } }
            src.delete()
        }.isSuccess
        return if (ok) "이동했어요: ${src.absolutePath} → ${dest.absolutePath}"
        else "이동 실패: ${src.absolutePath}"
    }

    private fun deleteFileTool(path: String): String {
        if (!hasAllFilesAccess()) return fileAccessError()
        val file = resolvePath(path)
        if (!file.exists()) return "파일이 없어요: ${file.absolutePath}"
        if (file.isDirectory && (file.listFiles()?.isNotEmpty() == true)) {
            return "비어 있지 않은 폴더는 지울 수 없어요. 안의 파일부터 지워 주세요: ${file.absolutePath}"
        }
        val desc = if (file.isDirectory) "폴더" else "파일 (${humanSize(file.length())})"
        val approved = confirmAction("🗑️ 삭제 확인", "이 ${desc}를 삭제할까요?\n${file.absolutePath}", "삭제")
        if (!approved) return "사용자가 삭제를 취소했어요."
        return if (file.delete()) "삭제했어요: ${file.absolutePath}"
        else "삭제 실패: ${file.absolutePath}"
    }

    // ---------- 명령 도구 (0.7.0) ----------

    private fun openCamera(): String {
        var result = "카메라를 열었어요."
        handler.post {
            runCatching {
                startActivity(
                    android.content.Intent(android.provider.MediaStore.ACTION_IMAGE_CAPTURE)
                )
            }.onFailure { result = "카메라를 열 수 없어요: ${it.message}" }
        }
        return result
    }

    private fun openApp(name: String): String {
        if (name.isBlank()) return "앱 이름이 비어 있어요."
        val pm = packageManager
        val query = android.content.Intent(android.content.Intent.ACTION_MAIN)
            .addCategory(android.content.Intent.CATEGORY_LAUNCHER)
        val apps = pm.queryIntentActivities(query, 0)
        val candidates = apps.map { it.loadLabel(pm).toString() to it.activityInfo.packageName }
            .distinctBy { it.second }
        val exact = candidates.firstOrNull { it.first.equals(name, ignoreCase = true) }
        val partial = candidates.filter { it.first.contains(name, ignoreCase = true) }
        val target = exact ?: partial.singleOrNull()
        if (target == null) {
            return if (partial.isEmpty()) {
                "'$name' 앱을 찾지 못했어요."
            } else {
                "후보가 여러 개예요. 어떤 앱인가요?\n" +
                    partial.take(5).joinToString("\n") { "- ${it.first}" }
            }
        }
        val launch = pm.getLaunchIntentForPackage(target.second)
            ?: return "'${target.first}' 앱을 실행할 수 없어요."
        launch.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
        handler.post { runCatching { startActivity(launch) } }
        return "'${target.first}' 앱을 열었어요."
    }

    private fun makeCall(number: String, name: String): String {
        val clean = number.filter { it.isDigit() || it == '+' || it == '-' || it == '#' }
        if (clean.isBlank()) return "전화번호가 비어 있어요."
        val who = if (name.isNotBlank()) "$name ($clean)" else clean
        val approved = confirmAction("📞 전화 확인", "$who 에게 전화를 걸까요?", "전화 걸기")
        if (!approved) return "사용자가 전화를 취소했어요."
        val hasPerm = checkSelfPermission(android.Manifest.permission.CALL_PHONE) ==
            android.content.pm.PackageManager.PERMISSION_GRANTED
        handler.post {
            if (hasPerm) {
                runCatching {
                    startActivity(
                        android.content.Intent(
                            android.content.Intent.ACTION_CALL,
                            android.net.Uri.parse("tel:$clean")
                        )
                    )
                }
            } else {
                requestPermissions(arrayOf(android.Manifest.permission.CALL_PHONE), REQ_CALL)
                runCatching {
                    startActivity(
                        android.content.Intent(
                            android.content.Intent.ACTION_DIAL,
                            android.net.Uri.parse("tel:$clean")
                        )
                    )
                }
            }
        }
        return if (hasPerm) "$who 에게 전화를 걸었어요."
        else "전화 권한이 없어서 다이얼 화면을 열었어요. 권한을 허용하면 바로 걸 수 있어요."
    }

    private fun openSettings(type: String): String {
        val (intent, label) = when (type.lowercase()) {
            "location" -> android.content.Intent(android.provider.Settings.ACTION_LOCATION_SOURCE_SETTINGS) to "위치 설정"
            "battery" -> android.content.Intent(android.provider.Settings.ACTION_BATTERY_SAVER_SETTINGS) to "배터리 설정"
            "notification" -> android.content.Intent(android.provider.Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                .putExtra(android.provider.Settings.EXTRA_APP_PACKAGE, packageName) to "알림 설정"
            "wifi" -> android.content.Intent(android.provider.Settings.ACTION_WIFI_SETTINGS) to "Wi-Fi 설정"
            "bluetooth" -> android.content.Intent(android.provider.Settings.ACTION_BLUETOOTH_SETTINGS) to "블루투스 설정"
            "app" -> android.content.Intent(
                android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                android.net.Uri.parse("package:$packageName")
            ) to "앱 정보"
            else -> android.content.Intent(android.provider.Settings.ACTION_SETTINGS) to "설정"
        }
        var result = "$label 화면을 열었어요."
        handler.post {
            runCatching { startActivity(intent) }
                .onFailure {
                    runCatching {
                        startActivity(android.content.Intent(android.provider.Settings.ACTION_SETTINGS))
                    }.onFailure { result = "설정 화면을 열 수 없어요." }
                }
        }
        return result
    }

    // ---------- 문자 도구 (0.7.3, 로컬 전용) ----------

    /**
     * 최근 N일 문자를 읽어 텍스트로 반환한다.
     * 로컬 컨텍스트(2048 토큰)에 맞춰 최대 30건·전체 약 3000자로 자른다.
     * READ_SMS 권한이 없으면 요청 팝업을 띄우고 안내 문구를 반환한다.
     */
    private fun readSms(days: Int): String {
        val d = days.coerceIn(1, 30)
        if (checkSelfPermission(android.Manifest.permission.READ_SMS) !=
            android.content.pm.PackageManager.PERMISSION_GRANTED
        ) {
            handler.post {
                runCatching {
                    requestPermissions(arrayOf(android.Manifest.permission.READ_SMS), REQ_SMS)
                }
            }
            return "문자 읽기 권한이 아직 없어요. 방금 뜬 권한 팝업에서 '허용'을 눌러 주세요. 허용한 뒤 다시 물어보면 문자를 읽을 수 있어요."
        }
        val since = System.currentTimeMillis() - d * 24L * 60 * 60 * 1000
        val fmt = java.text.SimpleDateFormat("MM-dd HH:mm", java.util.Locale.KOREA)
        val sb = StringBuilder()
        var count = 0
        try {
            val cursor = contentResolver.query(
                android.provider.Telephony.Sms.CONTENT_URI,
                arrayOf(
                    android.provider.Telephony.Sms.ADDRESS,
                    android.provider.Telephony.Sms.DATE,
                    android.provider.Telephony.Sms.BODY,
                    android.provider.Telephony.Sms.TYPE
                ),
                "${android.provider.Telephony.Sms.DATE} >= ?",
                arrayOf(since.toString()),
                "${android.provider.Telephony.Sms.DATE} DESC"
            ) ?: return "문자 목록을 읽을 수 없어요."
            cursor.use { c ->
                val iAddr = c.getColumnIndex(android.provider.Telephony.Sms.ADDRESS)
                val iDate = c.getColumnIndex(android.provider.Telephony.Sms.DATE)
                val iBody = c.getColumnIndex(android.provider.Telephony.Sms.BODY)
                val iType = c.getColumnIndex(android.provider.Telephony.Sms.TYPE)
                while (c.moveToNext() && count < 30) {
                    val addr = if (iAddr >= 0) c.getString(iAddr) ?: "?" else "?"
                    val date = if (iDate >= 0) c.getLong(iDate) else 0L
                    val body = (if (iBody >= 0) c.getString(iBody) ?: "" else "")
                        .replace("\n", " ").trim().take(200)
                    val type = if (iType >= 0) c.getInt(iType) else 1
                    val dir = if (type == android.provider.Telephony.Sms.MESSAGE_TYPE_SENT) "→" else "←"
                    val line = "[${fmt.format(java.util.Date(date))}] $dir $addr: $body\n"
                    if (sb.length + line.length > 3000) {
                        sb.append("…(문자가 많아서 여기까지만 보여요)\n")
                        break
                    }
                    sb.append(line)
                    count++
                }
            }
        } catch (e: SecurityException) {
            return "문자 읽기 권한이 없어요. 설정 > 앱 > 클리오 펫 > 권한에서 '문자'를 허용해 주세요."
        }
        if (count == 0) return "최근 ${d}일 동안 받은/보낸 문자가 없어요."
        return "최근 ${d}일 문자 ${count}건 (최신순):\n${sb.toString().trim()}"
    }

    // ---------- 음성 입력/출력 (0.7.0) ----------

    private fun initTts() {
        tts = android.speech.tts.TextToSpeech(this) { status ->
            if (status == android.speech.tts.TextToSpeech.SUCCESS) {
                val res = tts?.setLanguage(java.util.Locale.KOREAN)
                ttsReady = res != android.speech.tts.TextToSpeech.LANG_MISSING_DATA &&
                    res != android.speech.tts.TextToSpeech.LANG_NOT_SUPPORTED
                if (ttsReady) {
                    pendingGreeting?.let { speakReply(it) }
                    pendingGreeting = null
                }
            }
        }
    }

    private fun toggleTts() {
        ttsEnabled = !ttsEnabled
        if (!ttsEnabled) runCatching { tts?.stop() }
        android.widget.Toast.makeText(
            this,
            if (ttsEnabled) "답 읽어주기 켜짐" else "답 읽어주기 꺼짐",
            android.widget.Toast.LENGTH_SHORT
        ).show()
    }

    /** 토글이 켜져 있으면 펫 답을 음성으로 읽는다 (긴 답은 앞부분만) */
    private fun speakReply(text: String) {
        if (!ttsEnabled || text.isBlank()) return
        if (!ttsReady) {
            // 인사말처럼 초기화 직후 호출된 경우: 준비되면 읽도록 보관
            pendingGreeting = text
            return
        }
        val toSpeak = if (text.length > 500) text.take(500) else text
        runCatching {
            tts?.speak(
                toSpeak,
                android.speech.tts.TextToSpeech.QUEUE_FLUSH,
                null,
                "pet_reply"
            )
        }
    }

    private fun startVoiceInput() {
        if (checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) !=
            android.content.pm.PackageManager.PERMISSION_GRANTED
        ) {
            requestPermissions(arrayOf(android.Manifest.permission.RECORD_AUDIO), REQ_MIC)
            return
        }
        if (!android.speech.SpeechRecognizer.isRecognitionAvailable(this)) {
            showErrorChip("이 기기에서는 음성 인식을 쓸 수 없어요")
            return
        }
        val sr = speechRecognizer
            ?: android.speech.SpeechRecognizer.createSpeechRecognizer(this).also {
                it.setRecognitionListener(voiceListener)
                speechRecognizer = it
            }
        val intent = android.content.Intent(
            android.speech.RecognizerIntent.ACTION_RECOGNIZE_SPEECH
        ).apply {
            putExtra(
                android.speech.RecognizerIntent.EXTRA_LANGUAGE_MODEL,
                android.speech.RecognizerIntent.LANGUAGE_MODEL_FREE_FORM
            )
            putExtra(android.speech.RecognizerIntent.EXTRA_LANGUAGE, "ko-KR")
            putExtra(android.speech.RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
        }
        runCatching { sr.startListening(intent) }
            .onFailure { showErrorChip("음성 인식을 시작할 수 없어요") }
    }

    private val voiceListener = object : android.speech.RecognitionListener {
        override fun onReadyForSpeech(params: android.os.Bundle?) {
            statusOverride = "🎤 듣는 중..."
            updateBadge()
        }

        override fun onBeginningOfSpeech() {}
        override fun onRmsChanged(rmsdB: Float) {}
        override fun onBufferReceived(buffer: ByteArray?) {}

        override fun onEndOfSpeech() {
            statusOverride = null
            updateBadge()
        }

        override fun onError(error: Int) {
            statusOverride = null
            updateBadge()
            when (error) {
                android.speech.SpeechRecognizer.ERROR_NO_MATCH,
                android.speech.SpeechRecognizer.ERROR_SPEECH_TIMEOUT ->
                    showErrorChip("잘 못 들었어요. 다시 말해 주세요")
                android.speech.SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS ->
                    showErrorChip("마이크 권한이 필요해요")
                else -> showErrorChip("음성 인식 오류 ($error)")
            }
        }

        override fun onResults(results: android.os.Bundle?) {
            statusOverride = null
            updateBadge()
            val texts = results?.getStringArrayList(
                android.speech.SpeechRecognizer.RESULTS_RECOGNITION
            )
            val text = texts?.firstOrNull()?.trim().orEmpty()
            if (text.isNotEmpty()) {
                val existing = input.text.toString()
                input.setText(if (existing.isBlank()) text else "$existing $text")
                input.setSelection(input.text.length)
            }
        }

        override fun onPartialResults(partialResults: android.os.Bundle?) {}
        override fun onEvent(eventType: Int, params: android.os.Bundle?) {}
    }

    /** 대화 전체를 텍스트로 공유(내보내기) */
    private fun exportChat() {
        val history = db.loadAll()
        if (history.isEmpty()) return
        val fmt = java.text.SimpleDateFormat("yyyy-MM-dd HH:mm", java.util.Locale.KOREA)
        val sb = StringBuilder()
        for (m in history) {
            val who = if (m.role == "assistant") "클리오" else "나"
            sb.append("[$who ${fmt.format(java.util.Date(m.ts))}]\n${m.content}\n\n")
        }
        val intent = android.content.Intent(android.content.Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(android.content.Intent.EXTRA_SUBJECT, "클리오 펫 대화 내보내기")
            putExtra(android.content.Intent.EXTRA_TEXT, sb.toString())
        }
        startActivity(android.content.Intent.createChooser(intent, "대화 내보내기"))
    }

    /** 펫 말풍선 위에 붙는 응답자(두뇌) 배지 (0.7.1 P4) */
    private fun addProviderBadge(label: String): TextView {
        val tv = TextView(this)
        tv.text = label
        tv.includeFontPadding = false
        tv.textSize = 10f
        tv.setTextColor(getColor(R.color.ink_soft))
        val lp = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        )
        lp.gravity = Gravity.START
        lp.topMargin = dp(6)
        lp.marginStart = dp(4)
        tv.layoutParams = lp
        messages.addView(tv)
        return tv
    }

    private fun addBubble(text: String, fromPet: Boolean, compactTop: Boolean = false): TextView {
        val tv = TextView(this)
        // 기존에 저장된 응답에 선행 개행이 있어도 첫줄이 비어 보이지 않게 표시 시 제거
        tv.text = if (fromPet) text.trimStart() else text
        tv.includeFontPadding = false
        tv.textSize = 15f
        tv.setTextColor(getColor(R.color.ink))
        tv.setBackgroundResource(if (fromPet) R.drawable.bubble_pet else R.drawable.bubble_me)
        val padH = dp(12)
        val padV = dp(8)
        tv.setPadding(padH, padV, padH, padV)

        val lp = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        )
        lp.gravity = if (fromPet) Gravity.START else Gravity.END
        lp.topMargin = if (compactTop) dp(1) else dp(6)
        lp.bottomMargin = dp(2)
        tv.layoutParams = lp
        tv.maxWidth = (resources.displayMetrics.widthPixels * 0.78f).toInt()
        if (fromPet) makeCollapsible(tv)

        messages.addView(tv)
        scrollToBottom()
        return tv
    }

    /**
     * 긴 펫 말풍선은 8줄로 접어 보여주고, 탭하면 펴고 다시 탭하면 접는다.
     * 400자 이하 짧은 말풍선은 건드리지 않는다.
     */
    private fun makeCollapsible(tv: TextView) {
        if (tv.text.length <= 400) return
        tv.maxLines = 8
        tv.ellipsize = TextUtils.TruncateAt.END
        tv.tag = false // false=접힘, true=펴짐
        tv.setOnClickListener {
            val expanded = tv.tag as? Boolean ?: false
            if (expanded) {
                tv.maxLines = 8
                tv.ellipsize = TextUtils.TruncateAt.END
                tv.tag = false
            } else {
                tv.maxLines = Int.MAX_VALUE
                tv.ellipsize = null
                tv.tag = true
            }
        }
    }

    private fun scrollToBottom() {
        scroll.post { scroll.fullScroll(ScrollView.FOCUS_DOWN) }
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    // 원하는 대화 영역 높이를 현재 창 높이(adjustResize로 키보드만큼 줄어든 높이)에 맞춰 적용한다.
    // 시트를 따로 들어 올리면 이중으로 적용돼 입력칸이 잘리므로, 대화 영역 높이만 제한한다.
    private fun applyScrollHeight(root: android.view.View) {
        if (desiredScrollHeight <= 0) desiredScrollHeight = dp(260)
        val sheet = (root as? android.view.ViewGroup)?.getChildAt(0) ?: return
        if (root.height <= 0 || sheet.height <= 0) return

        val othersHeight = sheet.height - scroll.height
        val maxScroll = (root.height - othersHeight - dp(4)).coerceAtLeast(dp(120))
        val target = desiredScrollHeight.coerceAtMost(maxScroll)
        val lp = scroll.layoutParams
        if (lp.height != target) {
            lp.height = target
            scroll.layoutParams = lp
        }
    }
}
