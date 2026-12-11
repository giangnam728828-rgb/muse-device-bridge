package app.muse.devicebridge

import android.content.Context
import android.util.Base64
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * Test script engine.
 *
 * A script is a JSON document:
 *   { "id": "...", "name": "...", "description": "...",
 *     "steps": [ { "type": "tap", "x": 100, "y": 200, "name": "…" }, … ] }
 *
 * Step types: tap, swipe, longpress, key, input, findTap, launch, kill,
 * shell, wait, screenshot, dump, assertText, assertPackage, scroll.
 *
 * A step may carry "enabled": false to skip it, and "name" for reporting.
 * Runs execute sequentially on a background thread; the report is kept in
 * memory and served by GET /report/{runId}.
 */
object ScriptEngine {

    private const val TAG = "ScriptEngine"

    data class StepResult(
        val index: Int,
        val name: String,
        val type: String,
        val ok: Boolean,
        val ms: Long,
        val note: String,
        val screenshotB64: String? = null,
    ) {
        fun toJson(): JSONObject = JSONObject().apply {
            put("index", index)
            put("name", name)
            put("type", type)
            put("ok", ok)
            put("ms", ms)
            put("note", note)
            if (screenshotB64 != null) put("screenshot", screenshotB64)
        }
    }

    data class RunReport(
        val runId: String,
        val scriptId: String,
        val scriptName: String,
        val startedAt: Long,
        val finishedAt: Long,
        val steps: List<StepResult>,
    ) {
        val passed: Int get() = steps.count { it.ok }
        val failed: Int get() = steps.count { !it.ok }
        fun toJson(): JSONObject = JSONObject().apply {
            put("runId", runId)
            put("scriptId", scriptId)
            put("scriptName", scriptName)
            put("startedAt", startedAt)
            put("finishedAt", finishedAt)
            put("passed", passed)
            put("failed", failed)
            val arr = JSONArray()
            steps.forEach { arr.put(it.toJson()) }
            put("steps", arr)
        }
    }

    private val reports = ConcurrentHashMap<String, RunReport>()

    fun getReport(runId: String): RunReport? = reports[runId]

    fun listReports(): List<String> = reports.keys().toList()

    data class ScriptMeta(val id: String, val name: String, val description: String, val stepCount: Int)

    fun listScripts(context: Context): List<ScriptMeta> {
        val out = mutableListOf<ScriptMeta>()
        val files = try {
            context.assets.list("scripts")?.filter { it.endsWith(".json") }?.sorted() ?: emptyList()
        } catch (e: Exception) {
            Log.w(TAG, "list scripts failed: ${e.message}")
            emptyList()
        }
        for (file in files) {
            try {
                val json = JSONObject(context.assets.open("scripts/$file").bufferedReader().readText())
                out.add(
                    ScriptMeta(
                        id = json.optString("id", file.removeSuffix(".json")),
                        name = json.optString("name", file),
                        description = json.optString("description", ""),
                        stepCount = json.optJSONArray("steps")?.length() ?: 0,
                    )
                )
            } catch (e: Exception) {
                Log.w(TAG, "parse $file failed: ${e.message}")
            }
        }
        return out
    }

    fun loadScript(context: Context, scriptId: String): JSONObject? {
        val candidates = listOf("scripts/$scriptId.json", "scripts/$scriptId")
        for (path in candidates) {
            try {
                return JSONObject(context.assets.open(path).bufferedReader().readText())
            } catch (_: Exception) {
            }
        }
        return null
    }

    /**
     * Run a script (or an inline step list) synchronously on the calling
     * thread. Callers should run this on a background thread.
     */
    fun run(context: Context, script: JSONObject, runId: String = UUID.randomUUID().toString().substring(0, 8)): RunReport {
        val scriptId = script.optString("id", "inline")
        val scriptName = script.optString("name", scriptId)
        val startedAt = System.currentTimeMillis()
        val results = mutableListOf<StepResult>()
        val steps = script.optJSONArray("steps") ?: JSONArray()
        for (i in 0 until steps.length()) {
            val step = steps.optJSONObject(i) ?: continue
            if (!step.optBoolean("enabled", true)) {
                results.add(StepResult(i, step.optString("name", ""), step.optString("type", "?"), true, 0, "skipped (enabled=false)"))
                continue
            }
            val type = step.optString("type", "?")
            val name = step.optString("name", type)
            val t0 = System.currentTimeMillis()
            try {
                val (ok, note, shot) = executeStep(context, step)
                results.add(StepResult(i, name, type, ok, System.currentTimeMillis() - t0, note, shot))
            } catch (e: Exception) {
                Log.w(TAG, "step $i ($type) failed: ${e.message}")
                results.add(StepResult(i, name, type, false, System.currentTimeMillis() - t0, "exception: ${e.message}"))
            }
        }
        val report = RunReport(runId, scriptId, scriptName, startedAt, System.currentTimeMillis(), results)
        reports[runId] = report
        return report
    }

    /** Execute one step. Returns (ok, note, optional base64 screenshot). */
    private fun executeStep(context: Context, step: JSONObject): Triple<Boolean, String, String?> {
        val svc = TestBridgeService.instance
        return when (val type = step.optString("type")) {
            "tap" -> {
                if (svc == null) return Triple(false, "accessibility service off", null)
                val r = svc.tap(step.optDouble("x", 0.0).toFloat(), step.optDouble("y", 0.0).toFloat())
                Triple(r.ok, r.note, null)
            }
            "longpress" -> {
                if (svc == null) return Triple(false, "accessibility service off", null)
                val r = svc.longPress(step.optDouble("x", 0.0).toFloat(), step.optDouble("y", 0.0).toFloat())
                Triple(r.ok, r.note, null)
            }
            "swipe" -> {
                if (svc == null) return Triple(false, "accessibility service off", null)
                val r = svc.swipe(
                    step.optDouble("x1", 0.0).toFloat(), step.optDouble("y1", 0.0).toFloat(),
                    step.optDouble("x2", 0.0).toFloat(), step.optDouble("y2", 0.0).toFloat(),
                    step.optLong("durationMs", 400)
                )
                Triple(r.ok, r.note, null)
            }
            "scroll" -> {
                if (svc == null) return Triple(false, "accessibility service off", null)
                val dir = step.optString("direction", "forward")
                val ok = if (dir == "backward") svc.scrollBackward() else svc.scrollForward()
                Triple(ok, "scroll $dir -> $ok", null)
            }
            "key" -> {
                if (svc == null) return Triple(false, "accessibility service off", null)
                val ok = when (step.optString("key")) {
                    "back" -> svc.keyBack()
                    "home" -> svc.keyHome()
                    "recents" -> svc.keyRecents()
                    else -> false
                }
                Triple(ok, "key ${step.optString("key")}", null)
            }
            "input" -> {
                if (svc == null) return Triple(false, "accessibility service off", null)
                val ok = svc.inputText(step.optString("text", ""))
                Triple(ok, "input '${step.optString("text", "")}' -> $ok", null)
            }
            "findTap" -> {
                if (svc == null) return Triple(false, "accessibility service off", null)
                val r = svc.findAndTap(
                    text = step.optString("text").takeIf { it.isNotEmpty() },
                    contentDescription = step.optString("contentDescription").takeIf { it.isNotEmpty() },
                    resourceId = step.optString("resourceId").takeIf { it.isNotEmpty() },
                )
                Triple(r.tapped, r.note, null)
            }
            "launch" -> {
                val pkg = step.optString("package", "")
                val uri = step.optString("uri").takeIf { it.isNotEmpty() }
                val action = step.optString("action").takeIf { it.isNotEmpty() }
                // Package-only launch: monkey resolves the launcher activity
                // without needing the activity class name (more robust than
                // `am start <package>`). With an explicit action/uri, use am.
                val cmd = if (action == null && uri == null) {
                    "monkey -p $pkg -c android.intent.category.LAUNCHER 1"
                } else {
                    buildString {
                        append("am start")
                        if (action != null) append(" -a $action")
                        if (uri != null) append(" -d '$uri'")
                        append(" $pkg")
                    }
                }
                val r = ShellRunner.run(cmd, 10000)
                Triple(r.exitCode == 0, "launch $pkg via ${r.tier} (exit ${r.exitCode}) ${r.stderr.take(200)}", null)
            }
            "kill" -> {
                val pkg = step.optString("package", "")
                val r = ShellRunner.run("am force-stop $pkg", 10000)
                Triple(r.exitCode == 0, "kill $pkg via ${r.tier} (exit ${r.exitCode})", null)
            }
            "shell" -> {
                val r = ShellRunner.run(step.optString("cmd", ""), step.optLong("timeoutMs", 15000))
                val note = "exit ${r.exitCode} via ${r.tier}: ${r.stdout.trim().take(300)}${if (r.stderr.isNotBlank()) " | err: ${r.stderr.trim().take(200)}" else ""}"
                Triple(r.exitCode == 0, note, null)
            }
            "wait" -> {
                val ms = step.optLong("ms", 1000)
                Thread.sleep(ms.coerceIn(0, 60000))
                Triple(true, "waited ${ms}ms", null)
            }
            "screenshot" -> {
                val shot = ScreenshotHelper.take()
                if (shot == null) return Triple(false, "screenshot failed (no source)", null)
                val b64 = Base64.encodeToString(shot.png, Base64.NO_WRAP)
                Triple(true, "screenshot ${shot.width}x${shot.height} via ${shot.source}", b64)
            }
            "dump" -> {
                if (svc == null) return Triple(false, "accessibility service off", null)
                val dump = svc.dumpUi()
                Triple(true, "dump: ${dump.optInt("nodeCount", 0)} nodes, pkg=${dump.optString("package")}", null)
            }
            "assertText" -> {
                if (svc == null) return Triple(false, "accessibility service off", null)
                val needle = step.optString("text", "")
                val found = svc.allText().contains(needle, ignoreCase = true)
                Triple(found, if (found) "found '$needle'" else "NOT found '$needle'", null)
            }
            "assertPackage" -> {
                if (svc == null) return Triple(false, "accessibility service off", null)
                val want = step.optString("package", "")
                val got = svc.foregroundPackage()
                Triple(got == want, "foreground=$got, want=$want", null)
            }
            else -> Triple(false, "unknown step type: $type", null)
        }
    }

    fun screenshotBase64(): String? {
        val shot = ScreenshotHelper.take() ?: return null
        return Base64.encodeToString(shot.png, Base64.NO_WRAP)
    }
}
