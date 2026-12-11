package app.muse.devicebridge

import android.Manifest
import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.util.Log
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.ImageView
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.google.zxing.BarcodeFormat
import com.google.zxing.WriterException
import com.google.zxing.qrcode.QRCodeWriter
import rikka.shizuku.Shizuku
import java.util.concurrent.Executors

class MainActivity : AppCompatActivity() {

    companion object {
        private const val TAG = "MainActivity"
        private const val SHIZUKU_REQ_CODE = 1001
        private const val MEDIA_PROJECTION_REQ_CODE = 1002
    }

    private val executor = Executors.newSingleThreadExecutor()
    private lateinit var tvStatus: TextView
    private lateinit var tvUrl: TextView
    private lateinit var ivQr: ImageView
    private lateinit var tvLastRun: TextView
    private lateinit var tvDiagnostics: TextView
    private lateinit var spScripts: Spinner
    private var scriptMetas: List<ScriptEngine.ScriptMeta> = emptyList()

    private val shizukuListener = Shizuku.OnRequestPermissionResultListener { _, grantResult ->
        runOnUiThread {
            Toast.makeText(
                this,
                if (grantResult == PackageManager.PERMISSION_GRANTED) "Shizuku 已授权" else "Shizuku 未授权",
                Toast.LENGTH_SHORT
            ).show()
            refreshStatus()
        }
    }

    // Live refresh when the Shizuku binder connects or dies (e.g. the user
    // starts/stops the service in the Shizuku app, or it dies on reboot).
    // refreshStatus() is thread-safe (it posts to the executor, then UI).
    private val shizukuBinderReceivedListener = Shizuku.OnBinderReceivedListener {
        refreshStatus()
    }
    private val shizukuBinderDeadListener = Shizuku.OnBinderDeadListener {
        refreshStatus()
    }

    private val mediaProjectionLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK && result.data != null) {
            // Only report success when the projection is really live:
            // getMediaProjection() throws SecurityException on Android 14+
            // without a mediaProjection foreground service, and the old code
            // toasted "started" unconditionally while it had failed.
            val ok = ScreenshotHelper.startMediaProjection(this, result.resultCode, result.data!!)
            if (ok) {
                Toast.makeText(this, "屏幕录制已启动（截图备用通道）", Toast.LENGTH_SHORT).show()
            } else {
                val reason = ScreenshotHelper.lastError ?: "未知错误"
                Toast.makeText(this, "屏幕录制启动失败：$reason", Toast.LENGTH_LONG).show()
            }
        } else {
            Toast.makeText(this, "未授予屏幕录制权限", Toast.LENGTH_SHORT).show()
        }
        refreshStatus()
        refreshDiagnostics()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        tvStatus = findViewById(R.id.tvStatus)
        tvUrl = findViewById(R.id.tvUrl)
        ivQr = findViewById(R.id.ivQr)
        tvLastRun = findViewById(R.id.tvLastRun)
        tvDiagnostics = findViewById(R.id.tvDiagnostics)
        spScripts = findViewById(R.id.spScripts)

        findViewById<Button>(R.id.btnAccessibility).setOnClickListener {
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        }
        findViewById<Button>(R.id.btnShizuku).setOnClickListener {
            // The old button did nothing when pingBinder() was false. Now it
            // says exactly why and opens Shizuku so the user can start it.
            when (ShellRunner.shizukuState(this)) {
                ShellRunner.ShizukuState.NOT_INSTALLED -> {
                    Toast.makeText(this, "未安装 Shizuku，正在打开应用商店页面", Toast.LENGTH_LONG).show()
                    ShellRunner.openShizukuApp(this)
                }
                ShellRunner.ShizukuState.INSTALLED_NOT_RUNNING -> {
                    Toast.makeText(this, "Shizuku 已安装但服务未运行，正在打开 Shizuku（请在里面点「启动」）", Toast.LENGTH_LONG).show()
                    ShellRunner.openShizukuApp(this)
                }
                else -> ShellRunner.requestShizukuPermission(SHIZUKU_REQ_CODE)
            }
        }
        findViewById<Button>(R.id.btnOpenShizuku).setOnClickListener {
            if (!ShellRunner.openShizukuApp(this)) {
                Toast.makeText(this, "打不开 Shizuku（未安装？）", Toast.LENGTH_LONG).show()
            }
        }
        findViewById<Button>(R.id.btnRecheck).setOnClickListener {
            refreshStatus()
            refreshDiagnostics()
        }
        findViewById<Button>(R.id.btnTestRoot).setOnClickListener { testRoot() }
        findViewById<Button>(R.id.btnServer).setOnClickListener { toggleServer() }
        findViewById<Button>(R.id.btnMediaProjection).setOnClickListener { toggleMediaProjection() }
        findViewById<Button>(R.id.btnCopyUrl).setOnClickListener { copyUrl() }
        findViewById<Button>(R.id.btnOpenPage).setOnClickListener { openControlPage() }
        findViewById<Button>(R.id.btnRunScript).setOnClickListener { runSelectedScript() }

        Shizuku.addRequestPermissionResultListener(shizukuListener)
        Shizuku.addBinderReceivedListener(shizukuBinderReceivedListener)
        Shizuku.addBinderDeadListener(shizukuBinderDeadListener)
        requestNotificationPermissionIfNeeded()
        loadScripts()
        refreshStatus()
        refreshDiagnostics()
    }

    override fun onDestroy() {
        Shizuku.removeRequestPermissionResultListener(shizukuListener)
        Shizuku.removeBinderReceivedListener(shizukuBinderReceivedListener)
        Shizuku.removeBinderDeadListener(shizukuBinderDeadListener)
        super.onDestroy()
    }

    override fun onResume() {
        super.onResume()
        refreshStatus()
    }

    private fun requestNotificationPermissionIfNeeded() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
                requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 2001)
            }
        }
    }

    private fun loadScripts() {
        scriptMetas = ScriptEngine.listScripts(this)
        val names = scriptMetas.map { "${it.name}（${it.stepCount} 步）" }
        val adapter = ArrayAdapter(this, android.R.layout.simple_spinner_item, names)
        adapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
        spScripts.adapter = adapter
    }

    private fun toggleServer() {
        if (BridgeForegroundService.isRunning()) {
            BridgeForegroundService.stop(this)
            Toast.makeText(this, "服务已停止", Toast.LENGTH_SHORT).show()
        } else {
            BridgeForegroundService.start(this)
            Toast.makeText(this, "服务启动中…", Toast.LENGTH_SHORT).show()
        }
        // Refresh after a short delay so the service state settles.
        tvStatus.postDelayed({ refreshStatus() }, 1200)
    }

    private fun toggleMediaProjection() {
        if (ScreenshotHelper.isMediaProjectionActive()) {
            ScreenshotHelper.stopMediaProjection()
            Toast.makeText(this, "屏幕录制已停止", Toast.LENGTH_SHORT).show()
        } else {
            // getMediaProjection() needs a mediaProjection foreground service
            // already running (Android 14+). Start the bridge service first
            // if it is off — the user takes a second to confirm the system
            // dialog, so the service is in the foreground by then.
            if (!BridgeForegroundService.isRunning()) {
                BridgeForegroundService.start(this)
                Toast.makeText(this, "正在启动桥服务…确认后将开始录屏", Toast.LENGTH_SHORT).show()
            }
            val intent = ScreenshotHelper.createScreenCaptureIntent(this)
            mediaProjectionLauncher.launch(intent)
        }
        refreshStatus()
    }

    private fun copyUrl() {
        val server = BridgeForegroundService.server
        val url = server?.localUrl() ?: run {
            Toast.makeText(this, "服务未启动", Toast.LENGTH_SHORT).show()
            return
        }
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        cm.setPrimaryClip(ClipData.newPlainText("bridge-url", url))
        Toast.makeText(this, "已复制：$url", Toast.LENGTH_SHORT).show()
    }

    private fun openControlPage() {
        val server = BridgeForegroundService.server
        if (server == null) {
            Toast.makeText(this, "服务未启动", Toast.LENGTH_SHORT).show()
            return
        }
        server.openControlPage(this)
    }

    private fun runSelectedScript() {
        val meta = scriptMetas.getOrNull(spScripts.selectedItemPosition) ?: run {
            Toast.makeText(this, "没有可选脚本", Toast.LENGTH_SHORT).show()
            return
        }
        tvLastRun.text = "正在运行：${meta.name}…"
        executor.execute {
            val script = ScriptEngine.loadScript(this, meta.id)
            if (script == null) {
                runOnUiThread { tvLastRun.text = "加载脚本失败：${meta.id}" }
                return@execute
            }
            val report = ScriptEngine.run(this, script)
            runOnUiThread {
                val sb = StringBuilder()
                sb.append("脚本：${report.scriptName}\n")
                sb.append("通过 ${report.passed} / 失败 ${report.failed}（runId ${report.runId}）\n")
                report.steps.forEach { step ->
                    sb.append(if (step.ok) "✓ " else "✗ ")
                        .append("#${step.index} ${step.name}: ${step.note}\n")
                }
                tvLastRun.text = sb.toString()
                refreshStatus()
            }
        }
    }

    private fun refreshStatus() {
        executor.execute {
            val a11y = TestBridgeService.isEnabled()
            val shizukuText = ShellRunner.shizukuStateText(this)
            val root = ShellRunner.isRootAvailable()
            val mp = ScreenshotHelper.isMediaProjectionActive()
            val server = BridgeForegroundService.server
            val running = server?.running == true
            val port = BridgeForegroundService.runningPort
            val token = BridgeForegroundService.token
            val lan = server?.lanAddress()
            runOnUiThread {
                val sb = StringBuilder()
                sb.append("无障碍服务：").append(if (a11y) "已开启 ✓" else "未开启 ✗（手势不可用）").append("\n")
                sb.append("Shizuku：").append(shizukuText).append("\n")
                sb.append("Root：").append(if (root) "有 ✓" else "无").append("\n")
                sb.append("屏幕录制：").append(if (mp) "已启动" else "未启动").append("\n")
                sb.append("服务：").append(if (running) "运行中（端口 $port）" else "未启动")
                tvStatus.text = sb.toString()
                findViewById<Button>(R.id.btnServer).text = if (running) "停止服务" else "启动服务"
                findViewById<Button>(R.id.btnMediaProjection).text =
                    if (mp) "停止屏幕录制" else "启动屏幕录制（截图备用通道）"
                if (running && server != null) {
                    val local = server.localUrl()
                    val lanUrl = server.lanUrl()
                    tvUrl.text = buildString {
                        append("本机：").append(local).append("\n")
                        append("局域网：").append(lanUrl ?: "（无 Wi-Fi 地址）").append("\n")
                        append("Token：").append(token)
                    }
                    ivQr.setImageBitmap(makeQrBitmap(local, 480))
                } else {
                    tvUrl.text = "服务未启动"
                    ivQr.setImageBitmap(null)
                }
            }
        }
    }

    // -- Permission diagnostics -------------------------------------------
    // Runs the real checks (10s root timeout) on a background thread and
    // shows the raw result, so "not detected" is never a black box again.

    private fun refreshDiagnostics() {
        executor.execute {
            val diag = ShellRunner.diagnostics(this)
            runOnUiThread { tvDiagnostics.text = formatDiagnostics(diag) }
        }
    }

    private fun formatDiagnostics(diag: org.json.JSONObject): String {
        fun section(key: String, label: String): String {
            val o = diag.optJSONObject(key) ?: return "$label：未知\n"
            val sb = StringBuilder()
            sb.append(label).append("：").append(o.optString("detail", o.optString("state"))).append("\n")
            sb.append("  检查：").append(o.optString("check")).append("\n")
            if (key == "root") {
                sb.append("  原始输出：stdout=[").append(o.optString("stdout"))
                    .append("] stderr=[").append(o.optString("stderr"))
                    .append("] exit=").append(o.optInt("exitCode"))
                    .append(" 超时=").append(o.optBoolean("timedOut"))
                    .append(" su路径=").append(if (o.isNull("suPath")) "（未找到）" else o.optString("suPath"))
                    .append("\n")
            }
            if (key == "shizuku") {
                sb.append("  已安装=").append(o.optBoolean("installed"))
                    .append(" 运行中=").append(o.optBoolean("running"))
                    .append(" 已授权=").append(o.optBoolean("authorized")).append("\n")
            }
            return sb.toString()
        }
        return buildString {
            append(section("accessibility", "无障碍"))
            append(section("shizuku", "Shizuku"))
            append(section("root", "Root"))
            append(section("mediaProjection", "屏幕录制"))
        }
    }

    /** Explicit root test: forces a fresh `su -c id` (10s) and shows the raw output. */
    private fun testRoot() {
        tvDiagnostics.text = "正在测试 Root（su -c id，10 秒超时）…"
        executor.execute {
            val check = ShellRunner.recheckRoot()
            val raw = buildString {
                append("Root 测试（su -c id，10 秒超时）：\n")
                append("  结果：").append(if (check.granted) "已拿到 root ✓ (uid=0)" else "未拿到 root").append("\n")
                append("  stdout=[").append(check.stdout).append("]\n")
                append("  stderr=[").append(check.stderr).append("]\n")
                append("  exit=").append(check.exitCode).append(" 超时=").append(check.timedOut)
                    .append(" su路径=").append(check.suPath ?: "（未找到）").append("\n")
                append("  若未拿到：请确认已在 Magisk/KernelSU 里给「Muse 测试桥」授权；若弹过授权窗但点了拒绝，需在 Magisk/KernelSU 里把授权改回允许再点「测试 Root」。")
            }
            runOnUiThread {
                tvDiagnostics.text = raw
                refreshStatus()
            }
        }
    }

    private fun makeQrBitmap(content: String, size: Int): Bitmap? {
        return try {
            val matrix = QRCodeWriter().encode(content, BarcodeFormat.QR_CODE, size, size)
            val bmp = Bitmap.createBitmap(size, size, Bitmap.Config.RGB_565)
            for (x in 0 until size) {
                for (y in 0 until size) {
                    bmp.setPixel(x, y, if (matrix.get(x, y)) Color.BLACK else Color.WHITE)
                }
            }
            bmp
        } catch (e: WriterException) {
            Log.w(TAG, "QR failed: ${e.message}")
            null
        }
    }
}
