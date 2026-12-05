package com.clio.petapp

import android.app.Activity
import android.app.AlertDialog
import android.os.Bundle
import android.text.InputType
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.RadioGroup
import android.widget.TextView
import android.widget.Toast

/**
 * API 설정 화면 (2주차).
 * 프로바이더별 Base URL·모델명·API 키 입력. 키는 SecretStore(Keystore 암호화)에 저장하고
 * 화면에는 마스킹된 힌트만 보여준다. 평문 키를 로그·화면에 남기지 않는다.
 */
class SettingsActivity : Activity() {

    private data class Fields(val base: EditText, val model: EditText, val key: EditText)

    private val fields = mutableMapOf<ProviderId, Fields>()
    private lateinit var editTurns: EditText
    private lateinit var radioMode: RadioGroup
    // 저장하지 않은 텍스트 변경이 있는지 (0.7.1 P2)
    private var dirty = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_settings)

        editTurns = findViewById(R.id.editTurns)
        editTurns.setText(ProviderConfig.contextTurns(this).toString())

        radioMode = findViewById(R.id.radioProviderMode)
        radioMode.check(
            when (ProviderConfig.providerMode(this)) {
                ProviderMode.AUTO -> R.id.radioAuto
                ProviderMode.RAON -> R.id.radioRaon
                ProviderMode.EXAONE -> R.id.radioExaone
                ProviderMode.NVIDIA -> R.id.radioNvidia
                ProviderMode.LOCAL -> R.id.radioLocal
            }
        )
        // 0.7.1 P1: 라디오 선택 즉시 저장 (저장 버튼을 안 눌러 생긴 오해 방지)
        radioMode.setOnCheckedChangeListener { _, checkedId ->
            val m = when (checkedId) {
                R.id.radioRaon -> ProviderMode.RAON
                R.id.radioExaone -> ProviderMode.EXAONE
                R.id.radioNvidia -> ProviderMode.NVIDIA
                R.id.radioLocal -> ProviderMode.LOCAL
                else -> ProviderMode.AUTO
            }
            ProviderConfig.setProviderMode(this, m)
            Toast.makeText(
                this, "모드 적용됨: ${ModePolicy.modeLabel(this)}", Toast.LENGTH_SHORT
            ).show()
        }
        editTurns.addTextChangedListener(dirtyWatcher)

        val container = findViewById<LinearLayout>(R.id.providerContainer)
        for (def in ProviderConfig.ORDER) {
            container.addView(buildProviderSection(def))
        }

        // 펫 캐릭터 선택 (팝업)
        val charBtn = Button(this).apply {
            text = "펫 캐릭터: ${characterName(PetPrefs.character(this@SettingsActivity))}"
            setOnClickListener {
                val names = arrayOf("원형 아바타", "3D 큐티 댄스")
                android.app.AlertDialog.Builder(this@SettingsActivity)
                    .setTitle("펫 캐릭터 선택")
                    .setSingleChoiceItems(names, PetPrefs.character(this@SettingsActivity)) { dialog, which ->
                        PetPrefs.saveCharacter(this@SettingsActivity, which)
                        text = "펫 캐릭터: ${names[which]}"
                        // 실행 중인 펫 서비스에 즉시 반영
                        startService(android.content.Intent(
                            this@SettingsActivity, PetService::class.java
                        ).setAction(PetService.ACTION_CHARACTER_CHANGED))
                        dialog.dismiss()
                    }
                    .setNegativeButton("취소", null)
                    .show()
            }
        }
        container.addView(charBtn, 0)

        // 로컬 모델 + 모든 파일 접근 섹션 (캐릭터 버튼 다음에 배치)
        container.addView(buildFileAccessSection(), 1)
        container.addView(buildLocalModelSection(), 1)

        findViewById<Button>(R.id.btnSaveSettings).setOnClickListener { save() }
        findViewById<Button>(R.id.btnDeleteHistory).setOnClickListener { confirmDeleteHistory() }
        findViewById<Button>(R.id.btnCloseSettings).setOnClickListener { confirmExit() }
        // 초기 setText들이 dirty를 세웠을 수 있으니 화면 준비 후 초기화
        dirty = false
    }

    private val dirtyWatcher = object : android.text.TextWatcher {
        override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
        override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
        override fun afterTextChanged(s: android.text.Editable?) {
            dirty = true
        }
    }

    /** 저장 안 하고 나가면 경고 (0.7.1 P2). 모드 라디오는 즉시 저장되므로 대상 아님. */
    private fun confirmExit() {
        if (!dirty) {
            finish()
            return
        }
        AlertDialog.Builder(this)
            .setMessage("저장하지 않은 변경이 있어요. 저장할까요?")
            .setPositiveButton("저장") { _, _ -> save(); finish() }
            .setNegativeButton("버리고 나가기") { _, _ -> finish() }
            .setNeutralButton("취소", null)
            .show()
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        confirmExit()
    }

    private fun characterName(value: Int): String = when (value) {
        1 -> "3D 큐티 댄스"
        else -> "원형 아바타"
    }

    private fun buildProviderSection(def: ProviderDef): LinearLayout {
        val section = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(16) }
        }

        section.addView(TextView(this).apply {
            text = def.displayName
            textSize = 15f
            setTextColor(getColor(R.color.ink))
            setTypeface(typeface, android.graphics.Typeface.BOLD)
        })

        val base = EditText(this).apply {
            hint = "Base URL"
            setText(ProviderConfig.baseUrl(this@SettingsActivity, def.id))
            textSize = 14f
            inputType = InputType.TYPE_TEXT_VARIATION_URI
            addTextChangedListener(dirtyWatcher)
        }
        section.addView(base)

        val model = EditText(this).apply {
            hint = "모델명"
            setText(ProviderConfig.model(this@SettingsActivity, def.id))
            textSize = 14f
            addTextChangedListener(dirtyWatcher)
        }
        section.addView(model)

        val keyRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }
        val key = EditText(this).apply {
            hint = keyHint(def.id)
            textSize = 14f
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            addTextChangedListener(dirtyWatcher)
        }
        keyRow.addView(key)
        keyRow.addView(Button(this).apply {
            text = "키 삭제"
            textSize = 12f
            setOnClickListener {
                SecretStore.clearKey(this@SettingsActivity, def.id)
                key.text.clear()
                key.hint = keyHint(def.id)
                Toast.makeText(this@SettingsActivity, "${def.displayName} 키 삭제됨", Toast.LENGTH_SHORT).show()
            }
        })
        section.addView(keyRow)

        fields[def.id] = Fields(base, model, key)
        return section
    }

    private fun keyHint(id: ProviderId): String {
        val masked = SecretStore.masked(this, id)
        return if (masked != null) "저장됨 $masked (변경하려면 입력)" else "API 키 입력"
    }

    private fun save() {
        val mode = when (radioMode.checkedRadioButtonId) {
            R.id.radioRaon -> ProviderMode.RAON
            R.id.radioExaone -> ProviderMode.EXAONE
            R.id.radioNvidia -> ProviderMode.NVIDIA
            R.id.radioLocal -> ProviderMode.LOCAL
            else -> ProviderMode.AUTO
        }
        ProviderConfig.setProviderMode(this, mode)
        for ((id, f) in fields) {
            ProviderConfig.setBaseUrl(this, id, f.base.text.toString())
            ProviderConfig.setModel(this, id, f.model.text.toString())
            val newKey = f.key.text.toString().trim()
            if (newKey.isNotEmpty()) {
                SecretStore.setKey(this, id, newKey)
            }
            // 평문 키가 화면에 남지 않도록 입력칸 비우고 힌트 갱신
            f.key.text.clear()
            f.key.hint = keyHint(id)
        }
        val turns = editTurns.text.toString().trim().toIntOrNull()
        if (turns != null) ProviderConfig.setContextTurns(this, turns)
        dirty = false
        Toast.makeText(this, "설정 저장됐어요", Toast.LENGTH_SHORT).show()
    }

    private fun confirmDeleteHistory() {
        AlertDialog.Builder(this)
            .setTitle("대화 기록 삭제")
            .setMessage("저장된 대화 기록을 전부 지울까요? 되돌릴 수 없어요.")
            .setPositiveButton("삭제") { _, _ ->
                ChatDb(this).use { it.clearAll() }
                Toast.makeText(this, "대화 기록 삭제됨", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("취소", null)
            .show()
    }

    // ---------- 로컬 모델 (0.7.0) ----------

    private lateinit var localModelLabel: TextView
    private lateinit var fileAccessLabel: TextView

    private fun buildLocalModelSection(): LinearLayout {
        val section = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(16) }
        }
        section.addView(TextView(this).apply {
            text = "로컬 GGUF 모델 (오프라인)"
            textSize = 15f
            setTextColor(getColor(R.color.ink))
            setTypeface(typeface, android.graphics.Typeface.BOLD)
        })
        localModelLabel = TextView(this).apply {
            textSize = 13f
            setTextColor(getColor(R.color.ink_soft))
        }
        section.addView(localModelLabel)
        section.addView(TextView(this).apply {
            text = "PocketPal 등에서 받은 .gguf 파일을 고르면 앱 안으로 복사해요 (2GB급은 1~2분). " +
                "파일 선택기에 안 보이면 파일 관리자에서 Download 폴더로 복사한 뒤 선택해 주세요."
            textSize = 12f
            setTextColor(getColor(R.color.ink_soft))
        })
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }
        row.addView(Button(this).apply {
            text = "GGUF 파일 선택"
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            setOnClickListener { pickGguf() }
        })
        row.addView(Button(this).apply {
            text = "모델 삭제"
            setOnClickListener { deleteLocalModel() }
        })
        section.addView(row)

        // 로컬 엔진 테스트 (0.7.1 P6): 로드 + 1토큰 생성으로 성공/실패 원인을 바로 확인
        localTestLabel = TextView(this).apply {
            textSize = 12f
            setTextColor(getColor(R.color.ink_soft))
        }
        section.addView(Button(this).apply {
            text = "로컬 엔진 테스트"
            setOnClickListener { testLocalEngine() }
        })
        section.addView(localTestLabel)

        // 모드별 권한·도구 현황 (0.7.1 design note 4-8)
        section.addView(TextView(this).apply {
            text = "권한 · 도구\n" +
                " 로컬 모델 : 파일 읽기/이동/삭제 · 앱 실행 · 전화 · 카메라 · 설정 · 문자 읽기 · 메모 · 웹검색 (전체)\n" +
                " 자동/라온/EXAONE/NVIDIA : 웹검색 · 메모 · 클리오에게 맡기기 · PC 저장 (제한)\n" +
                " ※ 기기 제어 도구는 로컬 모드에서만 켜집니다. 모든 파일 접근도 로컬 모드에서만 쓰입니다.\n" +
                " ※ 문자 읽기(READ_SMS)는 로컬 모드 전용입니다 — 문자 내용은 폰 밖으로 나가지 않습니다. 권한은 문자 요약을 처음 요청할 때 팝업으로 묻습니다."
            textSize = 12f
            setTextColor(getColor(R.color.ink_soft))
        })

        refreshLocalModelLabel()
        return section
    }

    private lateinit var localTestLabel: TextView

    private fun testLocalEngine() {
        val path = ProviderConfig.localModelPath(this)
        if (path.isNullOrBlank() || !java.io.File(path).exists()) {
            localTestLabel.text = "테스트 불가: 모델 파일이 없어요"
            return
        }
        localTestLabel.text = "테스트 중... (모델 로드 중)"
        Thread {
            val t0 = System.currentTimeMillis()
            val result = try {
                LocalEngine.ensureLoaded(path)
                var got = false
                LocalEngine.generate(
                    listOf("user" to "안녕"),
                    onToken = { if (it.isNotEmpty()) got = true },
                    shouldStop = { got } // 첫 토큰이 오면 중단
                )
                "성공 (${System.currentTimeMillis() - t0}ms)"
            } catch (t: Throwable) {
                "실패: ${t.message ?: t.javaClass.simpleName}"
            }
            runOnUiThread { localTestLabel.text = "엔진 테스트: $result" }
        }.start()
    }

    private fun refreshLocalModelLabel() {
        val name = ProviderConfig.localModelName(this)
        val path = ProviderConfig.localModelPath(this)
        localModelLabel.text = when {
            path != null && java.io.File(path).exists() ->
                "선택된 모델: ${name ?: java.io.File(path).name}"
            path != null -> "모델 파일이 없어요 (다시 선택해 주세요)"
            else -> "선택된 모델: 없음"
        }
    }

    private fun pickGguf() {
        val intent = android.content.Intent(android.content.Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(android.content.Intent.CATEGORY_OPENABLE)
            type = "*/*"
        }
        @Suppress("DEPRECATION")
        startActivityForResult(intent, REQ_PICK_GGUF)
    }

    private fun deleteLocalModel() {
        val path = ProviderConfig.localModelPath(this)
        if (path != null) runCatching { java.io.File(path).delete() }
        ProviderConfig.setLocalModelPath(this, null)
        ProviderConfig.setLocalModelName(this, null)
        LocalEngine.unload()
        refreshLocalModelLabel()
        Toast.makeText(this, "로컬 모델 삭제됨", Toast.LENGTH_SHORT).show()
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: android.content.Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != REQ_PICK_GGUF || resultCode != RESULT_OK) return
        val uri = data?.data ?: return
        runCatching {
            contentResolver.takePersistableUriPermission(
                uri, android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION
            )
        }
        copyModel(uri)
    }

    private fun displayName(uri: android.net.Uri): String {
        var name = "model.gguf"
        runCatching {
            contentResolver.query(uri, null, null, null, null)?.use { c ->
                val idx = c.getColumnIndex(android.provider.OpenableColumns.DISPLAY_NAME)
                if (idx >= 0 && c.moveToFirst()) name = c.getString(idx) ?: name
            }
        }
        return name
    }

    /** 고른 GGUF를 앱 내부 저장소로 복사한다 (llama.cpp는 실제 파일 경로가 필요). */
    private fun copyModel(uri: android.net.Uri) {
        val name = displayName(uri)
        if (!name.lowercase().endsWith(".gguf")) {
            Toast.makeText(this, ".gguf 파일이 아니에요: $name", Toast.LENGTH_LONG).show()
            return
        }
        val dialog = android.app.ProgressDialog(this).apply {
            setTitle("모델 복사 중")
            setMessage(name)
            setProgressStyle(android.app.ProgressDialog.STYLE_HORIZONTAL)
            setCancelable(false)
            max = 100
            show()
        }
        Thread {
            val destDir = java.io.File(filesDir, "models").apply { mkdirs() }
            val dest = java.io.File(destDir, "model.gguf")
            val tmp = java.io.File(destDir, "model.gguf.tmp")
            var total = -1L
            runCatching {
                contentResolver.query(uri, null, null, null, null)?.use { c ->
                    val idx = c.getColumnIndex(android.provider.OpenableColumns.SIZE)
                    if (idx >= 0 && c.moveToFirst() && !c.isNull(idx)) total = c.getLong(idx)
                }
            }
            val result = runCatching {
                contentResolver.openInputStream(uri)?.use { input ->
                    tmp.outputStream().use { output ->
                        val buf = ByteArray(1024 * 1024)
                        var copied = 0L
                        while (true) {
                            val n = input.read(buf)
                            if (n < 0) break
                            output.write(buf, 0, n)
                            copied += n
                            if (total > 0) {
                                val pct = (copied * 100 / total).toInt()
                                runOnUiThread { dialog.progress = pct }
                            }
                        }
                    }
                } ?: throw IllegalStateException("파일을 열 수 없어요")
                if (dest.exists()) dest.delete()
                check(tmp.renameTo(dest)) { "파일 이동 실패" }
            }
            runOnUiThread {
                dialog.dismiss()
                result.onSuccess {
                    ProviderConfig.setLocalModelPath(this, dest.absolutePath)
                    ProviderConfig.setLocalModelName(this, name)
                    LocalEngine.unload()
                    refreshLocalModelLabel()
                    Toast.makeText(this, "로컬 모델 준비 완료", Toast.LENGTH_SHORT).show()
                }.onFailure { e ->
                    runCatching { tmp.delete() }
                    Toast.makeText(
                        this,
                        "복사 실패: ${e.message ?: e.javaClass.simpleName}",
                        Toast.LENGTH_LONG
                    ).show()
                }
            }
        }.start()
    }

    // ---------- 모든 파일 접근 (0.7.0) ----------

    private fun buildFileAccessSection(): LinearLayout {
        val section = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(16) }
        }
        section.addView(TextView(this).apply {
            text = "모든 파일 접근 (파일 도구용)"
            textSize = 15f
            setTextColor(getColor(R.color.ink))
            setTypeface(typeface, android.graphics.Typeface.BOLD)
        })
        fileAccessLabel = TextView(this).apply {
            textSize = 13f
            setTextColor(getColor(R.color.ink_soft))
        }
        section.addView(fileAccessLabel)
        section.addView(Button(this).apply {
            text = "모든 파일 접근 허용하기"
            setOnClickListener {
                if (android.os.Build.VERSION.SDK_INT >= 30) {
                    val intent = android.content.Intent(
                        android.provider.Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
                        android.net.Uri.parse("package:$packageName")
                    )
                    runCatching { startActivity(intent) }.onFailure {
                        runCatching {
                            startActivity(
                                android.content.Intent(
                                    android.provider.Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION
                                )
                            )
                        }
                    }
                } else {
                    Toast.makeText(this@SettingsActivity, "이 버전에서는 별도 권한이 필요 없어요", Toast.LENGTH_SHORT).show()
                }
            }
        })
        refreshFileAccessLabel()
        return section
    }

    private fun refreshFileAccessLabel() {
        val ok = android.os.Build.VERSION.SDK_INT < 30 ||
            android.os.Environment.isExternalStorageManager()
        fileAccessLabel.text = "상태: " + if (ok) "허용됨 ✅" else "허용 안 됨 ❌ (파일 도구가 제한돼요)"
    }

    override fun onResume() {
        super.onResume()
        if (::fileAccessLabel.isInitialized) refreshFileAccessLabel()
        if (::localModelLabel.isInitialized) refreshLocalModelLabel()
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    companion object {
        private const val REQ_PICK_GGUF = 44
    }
}
