package com.syn.syndrive

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.PowerManager
import android.provider.Settings
import android.text.InputType
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.lifecycleScope
import com.google.android.material.appbar.MaterialToolbar
import com.orcholdings.pharmtally.R
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * SynDrive 설정 화면 — PharmTally 폴더 버튼으로 열린다.
 *
 * (원래 SynDrive 의 MainActivity. 통합되면서 PharmTally 의 Flutter MainActivity 와
 * 구분하기 위해 SyndriveActivity 로 이름을 바꿨다.)
 *
 * 통합 포인트: "폰 폴더 선택"으로 고른 SAF 폴더의 실제 경로를 PharmTally 가 읽는
 * SharedPreferences 키에도 써넣어, SynDrive 가 받는 폴더 = PharmTally 가 읽는
 * 폴더가 자동으로 일치하게 한다.
 */
class SyndriveActivity : AppCompatActivity() {

    private lateinit var prefs: Prefs
    private lateinit var auth: AuthManager

    private lateinit var btnLogin: Button
    private lateinit var tvAuthStatus: TextView
    private lateinit var etRemotePath: EditText
    private lateinit var etLocalPath: EditText
    private lateinit var btnInterval: Button
    private lateinit var btnSyncNow: Button
    private lateinit var btnBattery: Button
    private lateinit var tvLastSync: TextView
    private lateinit var tvLog: TextView
    private lateinit var scrollLog: ScrollView

    // 15분 미만은 WorkManager 제한 때문에 상시 실행 서비스(고속 모드)로 동작.
    // 목록에 없는 값은 "직접 입력"으로 1~1440분 사이에서 자유롭게 정할 수 있다.
    private val intervalPresets = intArrayOf(1, 2, 5, 10, 15, 30, 60, 180)

    private val notifPermission =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_syndrive)

        // 좌측 상단 뒤로가기 화살표 → PharmTally 로 복귀.
        val toolbar = findViewById<MaterialToolbar>(R.id.toolbar)
        setSupportActionBar(toolbar)
        supportActionBar?.apply {
            setDisplayHomeAsUpEnabled(true)
            title = "동기화 설정"
        }

        // Android 15 edge-to-edge: 시스템 바 영역만큼 패딩 추가 (기본 16dp 유지)
        val basePad = (16 * resources.displayMetrics.density).toInt()
        ViewCompat.setOnApplyWindowInsetsListener(findViewById(R.id.rootLayout)) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            v.setPadding(basePad + bars.left, basePad + bars.top, basePad + bars.right, basePad + bars.bottom)
            WindowInsetsCompat.CONSUMED
        }

        prefs = Prefs(this)
        auth = AuthManager(prefs)

        btnLogin = findViewById(R.id.btnLogin)
        tvAuthStatus = findViewById(R.id.tvAuthStatus)
        etRemotePath = findViewById(R.id.etRemotePath)
        etLocalPath = findViewById(R.id.etLocalPath)
        btnInterval = findViewById(R.id.btnInterval)
        btnSyncNow = findViewById(R.id.btnSyncNow)
        btnBattery = findViewById(R.id.btnBattery)
        tvLastSync = findViewById(R.id.tvLastSync)
        tvLog = findViewById(R.id.tvLog)
        scrollLog = findViewById(R.id.scrollLog)

        etRemotePath.setText(prefs.remotePath)
        // 저장된 폴더가 있으면 그 이름을, 없으면 기본값 OneSyncFiles 를 보여준다.
        etLocalPath.setText(prefs.localDirPath?.let { friendlyLocalName(it) } ?: "OneSyncFiles")

        // 주기 선택: 스피너 대신 버튼 + 선택 창. (폰에서 스피너 드롭다운으로는
        // 주기를 바꿀 수 없던 문제를 피한다.)
        btnInterval.setOnClickListener { showIntervalDialog() }

        btnLogin.setOnClickListener { startLogin() }
        btnSyncNow.setOnClickListener { runSyncNow() }
        btnBattery.setOnClickListener { requestBatteryException() }

        updateUi()
        applySchedule() // 재부팅 후 앱을 열면 고속 모드 서비스가 다시 시작된다
    }

    override fun onResume() {
        super.onResume()
        updateUi()
    }

    private fun intervalLabel(minutes: Int): String {
        val base = when {
            minutes < 60 -> "${minutes}분마다"
            minutes % 60 == 0 -> "${minutes / 60}시간마다"
            else -> "${minutes / 60}시간 ${minutes % 60}분마다"
        }
        return if (minutes < 15) "$base (고속 모드)" else base
    }

    /** 동기화 주기 선택 창: 자주 쓰는 값 목록 + 직접 입력. */
    private fun showIntervalDialog() {
        val labels = intervalPresets.map { intervalLabel(it) } + "직접 입력…"
        val checked = intervalPresets.indexOf(prefs.intervalMinutes)
            .let { if (it >= 0) it else labels.size - 1 }
        androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle("동기화 주기")
            .setSingleChoiceItems(labels.toTypedArray(), checked) { dialog, which ->
                dialog.dismiss()
                if (which < intervalPresets.size) setInterval(intervalPresets[which])
                else showCustomIntervalDialog()
            }
            .setNegativeButton("취소", null)
            .show()
    }

    /** 분 단위 직접 입력 (1~1440분). */
    private fun showCustomIntervalDialog() {
        val input = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_NUMBER
            hint = "분 (1~1440)"
            setText(prefs.intervalMinutes.toString())
            setSelection(text.length)
        }
        val pad = (20 * resources.displayMetrics.density).toInt()
        val box = FrameLayout(this).apply {
            setPadding(pad, pad / 2, pad, 0)
            addView(input)
        }
        androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle("동기화 주기 직접 입력")
            .setMessage("몇 분마다 동기화할지 입력하세요. 15분 미만은 고속 모드(상시 알림)로 동작합니다.")
            .setView(box)
            .setPositiveButton("확인") { _, _ ->
                val m = input.text.toString().trim().toIntOrNull()
                if (m == null || m < 1 || m > 1440) {
                    Toast.makeText(this, "1~1440 사이의 숫자를 입력하세요", Toast.LENGTH_SHORT).show()
                } else {
                    setInterval(m)
                }
            }
            .setNegativeButton("취소", null)
            .show()
    }

    private fun setInterval(minutes: Int) {
        if (prefs.intervalMinutes != minutes) {
            prefs.intervalMinutes = minutes
            applySchedule()
            appendLog("동기화 주기 변경: ${intervalLabel(minutes)}")
            if (!auth.isSignedIn) appendLog("(로그인 후부터 자동 동기화가 시작됩니다)")
        }
        updateUi()
    }

    /** 좌측 상단 뒤로가기 화살표 → PharmTally 로 복귀. */
    override fun onSupportNavigateUp(): Boolean {
        finish()
        return true
    }

    /** 주기에 맞는 실행 방식 선택: 15분 미만 = 상시 실행 서비스, 이상 = WorkManager */
    private fun applySchedule() {
        if (!auth.isSignedIn) return
        if (prefs.intervalMinutes < 15) {
            SyncWorker.cancel(this)
            ensureNotifPermission()
            FastSyncService.start(this)
        } else {
            FastSyncService.stop(this)
            SyncWorker.schedule(this, prefs.intervalMinutes)
        }
    }

    private fun ensureNotifPermission() {
        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            notifPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }

    override fun onPause() {
        super.onPause()
        saveTextSettings()
    }

    private fun saveTextSettings() {
        val newPath = etRemotePath.text.toString().trim()
        if (newPath != prefs.remotePath) {
            prefs.remotePath = newPath
            prefs.deltaLink = null // 원격 폴더가 바뀌었으니 전체 재열거
        }

        // 폰 저장 폴더(이름 또는 경로) → 실제 경로로 변환해 저장 + PharmTally 연동.
        val localInput = etLocalPath.text.toString().trim()
        if (localInput.isNotEmpty()) {
            val resolved = resolveLocalPath(localInput)
            if (resolved != prefs.localDirPath) {
                prefs.localDirPath = resolved
                prefs.deltaLink = null // 대상 폴더가 바뀌었으니 전체 재열거
                bridgeFolderToPharmTally(resolved)
            }
        }
    }

    /**
     * 입력값을 실제 경로로 변환. "/"로 시작하면 절대경로 그대로,
     * 아니면 내부 저장공간 기준 상대 폴더로 본다. (예: "OneSyncFiles"
     * → /storage/emulated/0/OneSyncFiles)
     */
    private fun resolveLocalPath(input: String): String {
        val t = input.trim()
        return if (t.startsWith("/")) {
            t.trimEnd('/')
        } else {
            "${Environment.getExternalStorageDirectory().absolutePath}/${t.trim('/')}"
        }
    }

    /** 저장된 전체 경로에서 보여줄 짧은 이름(내부 저장공간 기준 상대 경로). */
    private fun friendlyLocalName(fullPath: String): String {
        val root = Environment.getExternalStorageDirectory().absolutePath
        return if (fullPath.startsWith(root)) fullPath.removePrefix(root).trim('/') else fullPath
    }

    /** 디바이스 코드 로그인: 코드를 띄우고 브라우저를 연 뒤 승인될 때까지 폴링 */
    private fun startLogin() {
        saveTextSettings()
        btnLogin.isEnabled = false
        appendLog("── 로그인 시작 ──")
        lifecycleScope.launch {
            try {
                val dc = auth.requestDeviceCode()
                // 코드를 클립보드에 복사해두고 브라우저를 연다
                val cm = getSystemService(CLIPBOARD_SERVICE) as android.content.ClipboardManager
                cm.setPrimaryClip(android.content.ClipData.newPlainText("code", dc.userCode))
                appendLog("브라우저에서 코드를 입력하세요: ${dc.userCode}")
                appendLog("(코드는 복사돼 있습니다. 붙여넣기 하세요)")
                showCodeDialog(dc.userCode, dc.verificationUri)
                startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(dc.verificationUri)))
                auth.pollForToken(dc) { }
                appendLog("로그인 성공 ✓")
                applySchedule()
            } catch (e: Exception) {
                appendLog("로그인 실패: ${e.message}")
            }
            btnLogin.isEnabled = true
            updateUi()
        }
    }

    private fun showCodeDialog(code: String, url: String) {
        androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle("Microsoft 로그인")
            .setMessage("브라우저가 열립니다.\n\n아래 코드를 입력하세요 (이미 복사됨):\n\n$code\n\n입력 후 원드라이브 계정으로 로그인하면 이 앱으로 자동 연결됩니다.")
            .setPositiveButton("브라우저 다시 열기") { _, _ ->
                startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
            }
            .setNegativeButton("확인", null)
            .show()
    }

    private fun runSyncNow() {
        saveTextSettings()
        // 경로 직접 쓰기에는 "모든 파일 접근" 권한이 필요.
        if (!ensureAllFilesAccess()) {
            appendLog("'모든 파일 접근' 권한을 켠 뒤 다시 시도하세요.")
            return
        }
        btnSyncNow.isEnabled = false
        appendLog("── ${now()} 수동 동기화 시작 ──")
        lifecycleScope.launch {
            try {
                val summary = SyncEngine(this@SyndriveActivity, prefs, auth).sync(forceFull = true) { msg ->
                    runOnUiThread { appendLog(msg) }
                }
                prefs.lastSyncInfo = "${now()} 수동 — $summary"
                appendLog("완료: $summary")
                // 수동 동기화로 받은 새 엑셀도 알림을 띄운다.
                NewFileNotifier.notifyNewFiles(applicationContext, summary.newExcelFiles)
            } catch (e: Exception) {
                appendLog("동기화 오류: ${e.message}")
            }
            btnSyncNow.isEnabled = true
            updateUi()
        }
    }

    @SuppressLint("BatteryLife")
    private fun requestBatteryException() {
        val pm = getSystemService(POWER_SERVICE) as PowerManager
        if (pm.isIgnoringBatteryOptimizations(packageName)) {
            Toast.makeText(this, "이미 배터리 최적화에서 제외되어 있습니다", Toast.LENGTH_SHORT).show()
            return
        }
        startActivity(
            Intent(
                Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                Uri.parse("package:$packageName")
            )
        )
    }

    private fun updateUi() {
        tvAuthStatus.text = if (auth.isSignedIn) "로그인됨 ✓" else "로그인 필요"
        tvLastSync.text = "마지막 동기화: ${prefs.lastSyncInfo}"
        btnInterval.text = "동기화 주기: ${intervalLabel(prefs.intervalMinutes)}  ▾"
    }

    private fun appendLog(msg: String) {
        tvLog.append("$msg\n")
        scrollLog.post { scrollLog.fullScroll(View.FOCUS_DOWN) }
    }

    private fun now(): String = SimpleDateFormat("MM-dd HH:mm", Locale.KOREA).format(Date())

    // ── PharmTally 연동 ────────────────────────────────────────────────────

    /**
     * 동기화 받을 폴더 경로를 PharmTally(Flutter) 가 읽는 SharedPreferences 키에
     * 써넣는다. PharmTally 는 dart:io + "모든 파일 접근" 권한으로 이 경로를 직접
     * 읽으므로, SynDrive 가 내려받는 폴더 = PharmTally 가 읽는 폴더가 된다.
     */
    private fun bridgeFolderToPharmTally(path: String) {
        // Flutter shared_preferences 는 "FlutterSharedPreferences" 파일에
        // "flutter." 접두어를 붙여 저장한다.
        getSharedPreferences("FlutterSharedPreferences", Context.MODE_PRIVATE)
            .edit()
            .putString("flutter.pharm_tally.savedFolderPath", path)
            .apply()
        appendLog("PharmTally 읽기 폴더로 연결됨: $path")
    }

    /**
     * 파일을 경로로 직접 쓰려면 "모든 파일 접근(MANAGE_EXTERNAL_STORAGE)" 권한이
     * 필요하다. 없으면 설정 화면을 열어 요청하고 false 를 돌려준다.
     */
    private fun ensureAllFilesAccess(): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            if (!Environment.isExternalStorageManager()) {
                try {
                    startActivity(
                        Intent(
                            Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
                            Uri.parse("package:$packageName")
                        )
                    )
                } catch (e: Exception) {
                    startActivity(Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION))
                }
                return false
            }
        }
        return true
    }
}
