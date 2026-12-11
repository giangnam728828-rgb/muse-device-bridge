package app.muse.devicebridge

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.util.Log
import org.json.JSONObject
import rikka.shizuku.Shizuku
import java.io.ByteArrayOutputStream
import java.util.concurrent.TimeUnit

/**
 * Shell execution with three tiers (best first):
 *   1. Shizuku (ADB-level shell, needs the Shizuku app running + permission)
 *   2. su (root, if the device is rooted)
 *   3. plain sh (app-uid shell, limited but always available)
 *
 * Every call reports which tier actually ran it.
 */
object ShellRunner {

    private const val TAG = "ShellRunner"

    enum class Tier { SHIZUKU, SU, SH }

    data class ShellResult(
        val stdout: String,
        val stderr: String,
        val exitCode: Int,
        val tier: Tier,
        val timedOut: Boolean = false,
    ) {
        fun toJson(): JSONObject = JSONObject().apply {
            put("stdout", stdout)
            put("stderr", stderr)
            put("exitCode", exitCode)
            put("tier", tier.name)
            put("timedOut", timedOut)
        }
    }

    // The Shizuku APP's Android package name. NOTE: "rikka.shizuku" is only
    // the Shizuku API library's Java package name, NOT the app — the real
    // app package is "moe.shizuku.privileged.api" (verified from the
    // official Shizuku APK). Using the wrong name made getPackageInfo()
    // always throw and getLaunchIntentForPackage() always return null.
    const val SHIZUKU_PACKAGE = "moe.shizuku.privileged.api"

    // Shizuku launcher activity (verified from the official Shizuku APK),
    // used as an explicit fallback when getLaunchIntentForPackage() fails.
    const val SHIZUKU_LAUNCHER_ACTIVITY = "moe.shizuku.manager.MainActivity"

    // -- Shizuku state: three separate checks, not one black box ------------
    // pingBinder() alone cannot tell "not installed" from "installed but the
    // service died" (wireless-debugging activation does NOT survive a reboot).
    // Split it so the UI can say exactly what is wrong and what to do.

    enum class ShizukuState {
        NOT_INSTALLED,          // Shizuku app not installed at all
        INSTALLED_NOT_RUNNING,  // installed, but the service is not running
        RUNNING_UNAUTHORIZED,   // service running, permission not granted yet
        AUTHORIZED,             // running + granted
    }

    fun isShizukuInstalled(context: Context): Boolean {
        return try {
            @Suppress("DEPRECATION")
            context.packageManager.getPackageInfo(SHIZUKU_PACKAGE, 0)
            true
        } catch (e: Exception) {
            false
        }
    }

    fun isShizukuRunning(): Boolean {
        return try {
            Shizuku.pingBinder()
        } catch (e: Exception) {
            Log.w(TAG, "Shizuku ping failed: ${e.message}")
            false
        }
    }

    fun shizukuState(context: Context): ShizukuState {
        // Check the binder FIRST: pingBinder() goes through the Shizuku
        // provider, which knows the correct package, so a running service is
        // the strongest signal. PackageManager visibility must never mask a
        // working service and block requestPermission().
        if (isShizukuRunning()) {
            return if (isShizukuAuthorized()) ShizukuState.AUTHORIZED else ShizukuState.RUNNING_UNAUTHORIZED
        }
        if (!isShizukuInstalled(context)) return ShizukuState.NOT_INSTALLED
        return ShizukuState.INSTALLED_NOT_RUNNING
    }

    fun shizukuStateText(context: Context): String = when (shizukuState(context)) {
        ShizukuState.NOT_INSTALLED -> "未安装（请先安装 Shizuku App）"
        ShizukuState.INSTALLED_NOT_RUNNING -> "已安装但未运行（请在 Shizuku App 内启动服务；无线调试激活重启手机后会失效）"
        ShizukuState.RUNNING_UNAUTHORIZED -> "运行中，未授权（点「请求 Shizuku 授权」）"
        ShizukuState.AUTHORIZED -> "已授权 ✓"
    }

    fun isShizukuAvailable(): Boolean {
        return isShizukuRunning()
    }

    fun isShizukuAuthorized(): Boolean {
        return try {
            isShizukuRunning() &&
                Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
        } catch (e: Exception) {
            false
        }
    }

    fun requestShizukuPermission(code: Int) {
        try {
            if (isShizukuRunning()) Shizuku.requestPermission(code)
        } catch (e: Exception) {
            Log.w(TAG, "Shizuku requestPermission failed: ${e.message}")
        }
    }

    /** Open the Shizuku app; if it is not installed, open its GitHub
     *  releases page in the browser (no Google Play in mainland China, and
     *  the vivo built-in store does not carry Shizuku). */
    fun openShizukuApp(context: Context): Boolean {
        return try {
            val launch = context.packageManager.getLaunchIntentForPackage(SHIZUKU_PACKAGE)?.apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            if (launch != null) {
                context.startActivity(launch)
            } else {
                // Explicit launcher-activity fallback: PackageManager may
                // still fail to resolve the launch intent even when the app
                // is installed (e.g. visibility quirks); go direct.
                try {
                    val direct = Intent().apply {
                        component = ComponentName(SHIZUKU_PACKAGE, SHIZUKU_LAUNCHER_ACTIVITY)
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    }
                    context.startActivity(direct)
                } catch (e2: Exception) {
                    Log.w(TAG, "direct Shizuku launch failed: ${e2.message}")
                    val releases = Intent(
                        Intent.ACTION_VIEW,
                        Uri.parse("https://github.com/RikkaApps/Shizuku/releases"),
                    ).apply {
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    }
                    context.startActivity(releases)
                }
            }
            true
        } catch (e: Exception) {
            Log.w(TAG, "open Shizuku failed: ${e.message}")
            false
        }
    }

    // -- Root detection: never cache a false result --------------------------

    data class RootCheck(
        val granted: Boolean,
        val stdout: String,
        val stderr: String,
        val exitCode: Int,
        val timedOut: Boolean,
        val suPath: String?,
    ) {
        fun toJson(): JSONObject = JSONObject().apply {
            put("granted", granted)
            put("stdout", stdout)
            put("stderr", stderr)
            put("exitCode", exitCode)
            put("timedOut", timedOut)
            put("suPath", suPath ?: JSONObject.NULL)
        }
    }

    /** Only a confirmed grant is cached. A false result is never cached: if
     *  the first check ran before the user granted root (or timed out while
     *  the Magisk/KernelSU prompt was waiting), it must not stick forever. */
    @Volatile
    private var rootGrantedOnce = false

    /**
     * Authoritative root check: `su -c id` must print uid=0. Tries direct
     * exec first, then via `sh -c`; if the first attempt timed out (a root
     * prompt was probably waiting), it is NOT retried — a second prompt
     * would only confuse things. 10s timeout so an interactive prompt has
     * time to be answered.
     */
    fun checkRoot(timeoutMs: Long = 10000): RootCheck {
        val suPath = runPlain("which su", 3000).stdout.trim().takeIf { it.isNotEmpty() }
            ?: listOf("/system/bin/su", "/system/xbin/su", "/sbin/su", "/magisk/.core/bin/su")
                .firstOrNull { java.io.File(it).exists() }
        val direct = runProcess(arrayOf("su", "-c", "id"), timeoutMs, Tier.SU)
        val result = when {
            direct.exitCode == 0 && direct.stdout.contains("uid=0") -> direct
            direct.timedOut -> direct
            else -> runPlain("su -c id", timeoutMs)
        }
        val granted = result.exitCode == 0 && result.stdout.contains("uid=0")
        if (granted) rootGrantedOnce = true
        return RootCheck(
            granted,
            result.stdout.trim(),
            result.stderr.trim(),
            result.exitCode,
            result.timedOut,
            suPath,
        )
    }

    /** Force a fresh root check (ignores the cached-true shortcut). */
    fun recheckRoot(timeoutMs: Long = 10000): RootCheck = checkRoot(timeoutMs)

    fun isRootAvailable(): Boolean {
        if (rootGrantedOnce) return true
        return checkRoot().granted
    }

    // -- Permission diagnostics ----------------------------------------------
    // One snapshot for the UI section and the /diagnostics endpoint, so
    // "not detected" becomes actionable: state + exact check + raw result.

    fun diagnostics(context: Context): JSONObject {
        val a11y = TestBridgeService.isEnabled()
        val shState = shizukuState(context)
        val root = checkRoot()
        val mp = ScreenshotHelper.isMediaProjectionActive()
        return JSONObject().apply {
            put("accessibility", JSONObject().apply {
                put("state", if (a11y) "enabled" else "disabled")
                put("check", "TestBridgeService.instance != null")
                put("detail", if (a11y) "无障碍服务已开启" else "未开启：手势（点按/滑动）不可用，请在设置里开启「Muse 测试桥」")
            })
            put("shizuku", JSONObject().apply {
                put("state", shState.name)
                put("installed", isShizukuInstalled(context))
                put("running", isShizukuRunning())
                put("authorized", isShizukuAuthorized())
                put("check", "PackageManager moe.shizuku.privileged.api / Shizuku.pingBinder() / checkSelfPermission()")
                put("detail", shizukuStateText(context))
            })
            put("root", JSONObject().apply {
                put("state", if (root.granted) "granted" else "denied")
                put("check", "su -c id (10s timeout) + which su")
                put("stdout", root.stdout)
                put("stderr", root.stderr)
                put("exitCode", root.exitCode)
                put("timedOut", root.timedOut)
                put("suPath", root.suPath ?: JSONObject.NULL)
                put("detail", if (root.granted) "Root 可用 ✓ (uid=0)" else "未拿到 root：请确认已在 Magisk/KernelSU 里给本 App 授权，或点「测试 Root」看原始输出")
            })
            put("mediaProjection", JSONObject().apply {
                put("state", if (mp) "active" else "inactive")
                put("check", "ScreenshotHelper.mediaProjection != null")
                put("lastError", ScreenshotHelper.lastError ?: JSONObject.NULL)
                put("detail", if (mp) "屏幕录制已启动（截图备用通道）" else "未启动（截图走 Shizuku/root 的 screencap；都没有时才需要它）" + (ScreenshotHelper.lastError?.let { "；上次失败：$it" } ?: ""))
            })
        }
    }

    /** Run one command. [tier] may force SHIZUKU/SU/SH, or null for auto. */
    fun run(cmd: String, timeoutMs: Long = 15000, tier: Tier? = null): ShellResult {
        return when (tier) {
            Tier.SHIZUKU -> runShizuku(cmd, timeoutMs)
            Tier.SU -> runSu(cmd, timeoutMs)
            Tier.SH -> runPlain(cmd, timeoutMs)
            null -> {
                if (isShizukuAvailable() && isShizukuAuthorized()) {
                    val r = runShizuku(cmd, timeoutMs)
                    if (r.exitCode != -1 || r.stdout.isNotEmpty()) return r
                }
                if (isRootAvailable()) {
                    val r = runSu(cmd, timeoutMs)
                    if (r.exitCode != -1) return r
                }
                runPlain(cmd, timeoutMs)
            }
        }
    }

    private fun runPlain(cmd: String, timeoutMs: Long): ShellResult {
        return runProcess(arrayOf("sh", "-c", cmd), timeoutMs, Tier.SH)
    }

    private fun runSu(cmd: String, timeoutMs: Long): ShellResult {
        return runProcess(arrayOf("su", "-c", cmd), timeoutMs, Tier.SU)
    }

    /**
     * Shizuku.newProcess is private in API 13 (Shizuku hid it; the documented
     * path is a full UserService). We call it via reflection, pinned to
     * 13.1.5, and fall back to su/sh if reflection fails. This keeps the
     * Shizuku shell tier without a whole AIDL service.
     */
    private val newProcessMethod: java.lang.reflect.Method? by lazy {
        try {
            Shizuku::class.java.getDeclaredMethod(
                "newProcess",
                Array<String>::class.java,
                Array<String>::class.java,
                String::class.java,
            ).apply { isAccessible = true }
        } catch (e: Exception) {
            Log.w(TAG, "Shizuku.newProcess not found: ${e.message}")
            null
        }
    }

    private fun newShizukuProcess(cmd: String): Process? {
        val method = newProcessMethod ?: return null
        return try {
            method.invoke(null, arrayOf("sh", "-c", cmd), null, null) as? Process
        } catch (e: Exception) {
            Log.w(TAG, "Shizuku.newProcess invoke failed: ${e.message}")
            null
        }
    }

    private fun runShizuku(cmd: String, timeoutMs: Long): ShellResult {
        return try {
            val process = newShizukuProcess(cmd)
                ?: return ShellResult("", "shizuku newProcess unavailable", -1, Tier.SHIZUKU)
            val outBuf = ByteArrayOutputStream()
            val errBuf = ByteArrayOutputStream()
            val outThread = Thread { process.inputStream.copyTo(outBuf) }.apply { start() }
            val errThread = Thread { process.errorStream.copyTo(errBuf) }.apply { start() }
            val finished = process.waitFor(timeoutMs, TimeUnit.MILLISECONDS)
            if (!finished) {
                try { process.destroy() } catch (_: Exception) { }
                return ShellResult(outBuf.toString(Charsets.UTF_8), errBuf.toString(Charsets.UTF_8), -1, Tier.SHIZUKU, timedOut = true)
            }
            outThread.join(1000)
            errThread.join(1000)
            ShellResult(
                outBuf.toString(Charsets.UTF_8),
                errBuf.toString(Charsets.UTF_8),
                process.exitValue(),
                Tier.SHIZUKU,
            )
        } catch (e: Exception) {
            Log.w(TAG, "Shizuku run failed: ${e.message}")
            ShellResult("", "shizuku error: ${e.message}", -1, Tier.SHIZUKU)
        }
    }

    private fun runProcess(command: Array<String>, timeoutMs: Long, tier: Tier): ShellResult {
        return try {
            val process = Runtime.getRuntime().exec(command)
            val outBuf = ByteArrayOutputStream()
            val errBuf = ByteArrayOutputStream()
            val outThread = Thread { process.inputStream.copyTo(outBuf) }.apply { start() }
            val errThread = Thread { process.errorStream.copyTo(errBuf) }.apply { start() }
            val finished = process.waitFor(timeoutMs, TimeUnit.MILLISECONDS)
            if (!finished) {
                try { process.destroyForcibly() } catch (_: Exception) { }
                return ShellResult(outBuf.toString(Charsets.UTF_8), errBuf.toString(Charsets.UTF_8), -1, tier, timedOut = true)
            }
            outThread.join(1000)
            errThread.join(1000)
            ShellResult(
                outBuf.toString(Charsets.UTF_8),
                errBuf.toString(Charsets.UTF_8),
                process.exitValue(),
                tier,
            )
        } catch (e: Exception) {
            ShellResult("", "exec error: ${e.message}", -1, tier)
        }
    }

    // -- Convenience helpers -------------------------------------------------

    /** screencap -p via the best available shell tier. Returns PNG bytes or null. */
    fun screencapBytes(): Pair<ByteArray, Tier>? {
        val tiers = listOfNotNull(
            if (isShizukuAvailable() && isShizukuAuthorized()) Tier.SHIZUKU else null,
            if (isRootAvailable()) Tier.SU else null,
            Tier.SH,
        )
        for (tier in tiers) {
            val result = runRawBytes("screencap -p", 10000, tier)
            if (result != null && result.size > 1000) return result to tier
        }
        return null
    }

    private fun runRawBytes(cmd: String, timeoutMs: Long, tier: Tier): ByteArray? {
        return try {
            val process = when (tier) {
                Tier.SHIZUKU -> newShizukuProcess(cmd) ?: return null
                Tier.SU -> Runtime.getRuntime().exec(arrayOf("su", "-c", cmd))
                Tier.SH -> Runtime.getRuntime().exec(arrayOf("sh", "-c", cmd))
            }
            val finished = process.waitFor(timeoutMs, TimeUnit.MILLISECONDS)
            if (!finished) {
                try { process.destroy() } catch (_: Exception) { }
                return null
            }
            if (process.exitValue() != 0) return null
            process.inputStream.readBytes()
        } catch (e: Exception) {
            Log.w(TAG, "screencap via $tier failed: ${e.message}")
            null
        }
    }
}
