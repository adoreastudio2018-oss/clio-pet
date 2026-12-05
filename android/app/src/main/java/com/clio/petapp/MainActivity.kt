package com.clio.petapp

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast

/**
 * 첫 실행 권한 흐름 안내 화면.
 * 순서: 다른 앱 위에 표시 → 알림 → 배터리 최적화 예외 → 펫 시작
 */
class MainActivity : Activity() {

    companion object {
        /** true면 권한이 다 있어도 설정 화면을 보여준다 (대화창 설정 버튼 경유) */
        const val EXTRA_SHOW_SETUP = "show_setup"
    }

    private lateinit var statusOverlay: TextView
    private lateinit var statusNotif: TextView
    private lateinit var statusBattery: TextView
    private lateinit var statusService: TextView
    private lateinit var statusMode: TextView

    private val modeListener: (PetModeState) -> Unit = { state ->
        runOnUiThread { statusMode.text = modeLabel(state) }
    }

    private fun modeLabel(state: PetModeState): String =
        "현재 모드: ${state.variant} (${state.label})"

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        // 첫 설정이 끝난 뒤에는 이 화면을 띄우지 않는다.
        // 권한 3종이 모두 허용돼 있으면 펫만 시작하고 바로 닫는다.
        // (대화창 설정 버튼으로 들어온 경우에만 화면을 보여준다)
        val showSetup = intent?.getBooleanExtra(EXTRA_SHOW_SETUP, false) ?: false
        if (!showSetup && allPermissionsGranted()) {
            if (!PetService.isRunning) {
                val svc = Intent(this, PetService::class.java)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    startForegroundService(svc)
                } else {
                    startService(svc)
                }
            }
            finish()
            return
        }

        setContentView(R.layout.activity_main)

        statusOverlay = findViewById(R.id.statusOverlay)
        statusNotif = findViewById(R.id.statusNotif)
        statusBattery = findViewById(R.id.statusBattery)
        statusService = findViewById(R.id.statusService)

        findViewById<Button>(R.id.btnOverlay).setOnClickListener {
            val intent = Intent(
                Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                Uri.parse("package:$packageName")
            )
            startActivity(intent)
        }

        findViewById<Button>(R.id.btnNotif).setOnClickListener {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 100)
            } else {
                Toast.makeText(this, "이 버전에서는 별도 알림 권한이 필요 없어요", Toast.LENGTH_SHORT).show()
            }
        }

        findViewById<Button>(R.id.btnBattery).setOnClickListener {
            val intent = Intent(
                Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                Uri.parse("package:$packageName")
            )
            runCatching { startActivity(intent) }
                .onFailure {
                    Toast.makeText(this, "배터리 설정 화면을 열 수 없어요", Toast.LENGTH_SHORT).show()
                }
        }

        findViewById<Button>(R.id.btnStart).setOnClickListener {
            if (!Settings.canDrawOverlays(this)) {
                Toast.makeText(this, "먼저 '다른 앱 위에 표시'를 허용해줘", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            val intent = Intent(this, PetService::class.java)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                startForegroundService(intent)
            } else {
                startService(intent)
            }
            refreshStatus()
        }

        findViewById<Button>(R.id.btnStop).setOnClickListener {
            stopService(Intent(this, PetService::class.java))
            refreshStatus()
        }

        findViewById<Button>(R.id.btnChat).setOnClickListener {
            startActivity(Intent(this, ChatActivity::class.java))
        }

        findViewById<Button>(R.id.btnSettings).setOnClickListener {
            startActivity(Intent(this, SettingsActivity::class.java))
        }

        // 모드 테스트: 6모드 버튼 생성
        statusMode = findViewById(R.id.statusMode)
        statusMode.text = modeLabel(PetMode.current)
        val modeContainer = findViewById<LinearLayout>(R.id.modeButtonContainer)
        for (state in PetModeState.values()) {
            val btn = Button(this).apply {
                text = "${state.variant} (${state.label})"
                textSize = 13f
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = (4 * resources.displayMetrics.density).toInt() }
                setOnClickListener {
                    PetMode.set(state)
                    if (!PetService.isRunning) {
                        Toast.makeText(
                            this@MainActivity,
                            "펫이 실행 중이 아니에요 — 시작하면 이 모드로 떠요",
                            Toast.LENGTH_SHORT
                        ).show()
                    }
                }
            }
            modeContainer.addView(btn)
        }
        PetMode.addListener(modeListener)
    }

    override fun onDestroy() {
        PetMode.removeListener(modeListener)
        super.onDestroy()
    }

    override fun onResume() {
        super.onResume()
        refreshStatus()
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        refreshStatus()
    }

    private fun allPermissionsGranted(): Boolean {
        if (!Settings.canDrawOverlays(this)) return false
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        ) return false
        val pm = getSystemService(POWER_SERVICE) as PowerManager
        return pm.isIgnoringBatteryOptimizations(packageName)
    }

    private fun refreshStatus() {
        val overlayOk = Settings.canDrawOverlays(this)
        statusOverlay.text = "다른 앱 위에 표시: " + if (overlayOk) "허용됨 ✅" else "허용 안 됨 ❌"

        val notifOk = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) ==
                PackageManager.PERMISSION_GRANTED
        } else {
            true
        }
        statusNotif.text = "알림: " + if (notifOk) "허용됨 ✅" else "허용 안 됨 ❌"

        val pm = getSystemService(POWER_SERVICE) as PowerManager
        val batteryOk = pm.isIgnoringBatteryOptimizations(packageName)
        statusBattery.text = "배터리 최적화 예외: " + if (batteryOk) "예외 적용됨 ✅" else "예외 아님 ❌"

        statusService.text = "펫 서비스: " + if (PetService.isRunning) "실행 중" else "중지됨"
    }
}
