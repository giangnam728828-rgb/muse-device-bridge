package app.muse.devicebridge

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

    @Volatile
    private var cachedRoot: Boolean? = null

    fun isShizukuAvailable(): Boolean {
        return try {
            Shizuku.pingBinder()
        } catch (e: Exception) {
            Log.w(TAG, "Shizuku ping failed: ${e.message}")
            false
        }
    }

    fun isShizukuAuthorized(): Boolean {
        return try {
            isShizukuAvailable() &&
                Shizuku.checkSelfPermission() == android.content.pm.PackageManager.PERMISSION_GRANTED
        } catch (e: Exception) {
            false
        }
    }

    fun requestShizukuPermission(code: Int) {
        try {
            if (isShizukuAvailable()) Shizuku.requestPermission(code)
        } catch (e: Exception) {
            Log.w(TAG, "Shizuku requestPermission failed: ${e.message}")
        }
    }

    fun isRootAvailable(): Boolean {
        cachedRoot?.let { return it }
        val result = runPlain("su -c id", 3000)
        val rooted = result.exitCode == 0 && result.stdout.contains("uid=0")
        cachedRoot = rooted
        return rooted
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
