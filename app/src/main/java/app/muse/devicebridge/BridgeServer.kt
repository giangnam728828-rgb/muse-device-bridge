package app.muse.devicebridge

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.util.Log
import fi.iki.elonen.NanoHTTPD
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.net.NetworkInterface
import java.util.concurrent.ConcurrentLinkedQueue

/**
 * Local HTTP control server (NanoHTTPD).
 *
 * Binds 0.0.0.0 so the same-device browser AND a same-Wi-Fi PC/phone can
 * reach it; every API call requires the short random pairing token
 * (?token=… or header X-Bridge-Token). The control page itself is served
 * with the token embedded, so opening the page is enough on the device.
 *
 * The service constructs one instance per port attempt (8080..8090) and
 * keeps the first that binds; the token is owned by the service and passed
 * in, so it stays stable across restarts.
 *
 * Endpoints:
 *   GET  /                control web UI
 *   GET  /status          {accessibility, shizuku, root, screen, version}
 *   GET  /diagnostics     per-permission state + exact check + raw result
 *   GET  /screenshot      PNG
 *   GET  /ui              UI hierarchy JSON
 *   POST /tap {x,y}  /swipe {x1,y1,x2,y2,durationMs}  /longpress {x,y}
 *   POST /key {key}  /input {text}  /find {text|contentDescription|resourceId}
 *   POST /shell {cmd, timeoutMs}  /launch {package, action?, uri?}  /kill {package}
 *   GET  /scripts         built-in script list
 *   POST /run {scriptId} or {steps:[...]}
 *   GET  /report/{runId}  stored run report
 *   GET  /log             recent server log lines
 */
class BridgeServer(
    private val context: Context,
    val port: Int,
    val token: String,
) : NanoHTTPD("0.0.0.0", port) {

    companion object {
        private const val TAG = "BridgeServer"
        const val HEADER_TOKEN = "X-Bridge-Token"

        private val logLines = ConcurrentLinkedQueue<String>()

        fun log(msg: String) {
            val line = "[${System.currentTimeMillis()}] $msg"
            logLines.add(line)
            while (logLines.size > 200) logLines.poll()
            Log.i(TAG, msg)
        }

        fun recentLog(): JSONArray {
            val arr = JSONArray()
            logLines.forEach { arr.put(it) }
            return arr
        }
    }

    @Volatile
    var running: Boolean = false
        private set

    fun startServer() {
        start(SOCKET_READ_TIMEOUT, false)
        running = true
        log("server started on port $port, token=$token")
    }

    fun stopServer() {
        try {
            stop()
        } catch (_: Exception) {
        }
        running = false
        log("server stopped")
    }

    fun lanAddress(): String? {
        return try {
            val interfaces = NetworkInterface.getNetworkInterfaces()
            while (interfaces.hasMoreElements()) {
                val iface = interfaces.nextElement()
                if (!iface.isUp || iface.isLoopback) continue
                val addrs = iface.inetAddresses
                while (addrs.hasMoreElements()) {
                    val addr = addrs.nextElement()
                    if (!addr.isLoopbackAddress && addr is java.net.Inet4Address) {
                        return addr.hostAddress
                    }
                }
            }
            null
        } catch (e: Exception) {
            Log.w(TAG, "lanAddress failed: ${e.message}")
            null
        }
    }

    fun localUrl(): String = "http://127.0.0.1:$port/?token=$token"

    fun lanUrl(): String? {
        val lan = lanAddress() ?: return null
        return "http://$lan:$port/?token=$token"
    }

    // ------------------------------------------------------------------
    // Request handling
    // ------------------------------------------------------------------

    private fun unauthorized(): Response {
        return newFixedLengthResponse(
            Response.Status.UNAUTHORIZED, "application/json",
            JSONObject().put("error", "missing or wrong token").toString()
        )
    }

    private fun jsonResponse(status: Response.Status, obj: JSONObject): Response {
        return newFixedLengthResponse(status, "application/json", obj.toString())
    }

    private fun jsonResponse(obj: JSONObject): Response = jsonResponse(Response.Status.OK, obj)

    private fun checkToken(session: IHTTPSession): Boolean {
        val q = session.parameters["token"]?.firstOrNull()
        if (q == token) return true
        val h = session.headers[HEADER_TOKEN.lowercase()] ?: session.headers[HEADER_TOKEN]
        if (h == token) return true
        return false
    }

    private fun readJsonBody(session: IHTTPSession): JSONObject {
        return try {
            val files = HashMap<String, String>()
            session.parseBody(files)
            val raw = files["postData"] ?: ""
            if (raw.isBlank()) JSONObject() else JSONObject(raw)
        } catch (e: Exception) {
            JSONObject()
        }
    }

    override fun serve(session: IHTTPSession): Response {
        val uri = session.uri
        val method = session.method
        return try {
            when {
                uri == "/" && method == Method.GET -> serveIndex()
                uri == "/status" && method == Method.GET -> {
                    if (!checkToken(session)) return unauthorized()
                    jsonResponse(statusJson())
                }
                uri == "/diagnostics" && method == Method.GET -> {
                    if (!checkToken(session)) return unauthorized()
                    jsonResponse(ShellRunner.diagnostics(context))
                }
                uri == "/screenshot" && method == Method.GET -> {
                    if (!checkToken(session)) return unauthorized()
                    serveScreenshot()
                }
                uri == "/ui" && method == Method.GET -> {
                    if (!checkToken(session)) return unauthorized()
                    val svc = TestBridgeService.instance
                    if (svc == null) {
                        jsonResponse(Response.Status.SERVICE_UNAVAILABLE, JSONObject().put("error", "accessibility service off"))
                    } else {
                        jsonResponse(svc.dumpUi())
                    }
                }
                uri == "/tap" && method == Method.POST -> {
                    if (!checkToken(session)) return unauthorized()
                    val body = readJsonBody(session)
                    val svc = TestBridgeService.instance
                        ?: return jsonResponse(Response.Status.SERVICE_UNAVAILABLE, JSONObject().put("error", "accessibility service off"))
                    val r = svc.tap(body.optDouble("x", 0.0).toFloat(), body.optDouble("y", 0.0).toFloat())
                    jsonResponse(JSONObject().put("ok", r.ok).put("note", r.note))
                }
                uri == "/longpress" && method == Method.POST -> {
                    if (!checkToken(session)) return unauthorized()
                    val body = readJsonBody(session)
                    val svc = TestBridgeService.instance
                        ?: return jsonResponse(Response.Status.SERVICE_UNAVAILABLE, JSONObject().put("error", "accessibility service off"))
                    val r = svc.longPress(body.optDouble("x", 0.0).toFloat(), body.optDouble("y", 0.0).toFloat())
                    jsonResponse(JSONObject().put("ok", r.ok).put("note", r.note))
                }
                uri == "/swipe" && method == Method.POST -> {
                    if (!checkToken(session)) return unauthorized()
                    val body = readJsonBody(session)
                    val svc = TestBridgeService.instance
                        ?: return jsonResponse(Response.Status.SERVICE_UNAVAILABLE, JSONObject().put("error", "accessibility service off"))
                    val r = svc.swipe(
                        body.optDouble("x1", 0.0).toFloat(), body.optDouble("y1", 0.0).toFloat(),
                        body.optDouble("x2", 0.0).toFloat(), body.optDouble("y2", 0.0).toFloat(),
                        body.optLong("durationMs", 400)
                    )
                    jsonResponse(JSONObject().put("ok", r.ok).put("note", r.note))
                }
                uri == "/key" && method == Method.POST -> {
                    if (!checkToken(session)) return unauthorized()
                    val body = readJsonBody(session)
                    val svc = TestBridgeService.instance
                        ?: return jsonResponse(Response.Status.SERVICE_UNAVAILABLE, JSONObject().put("error", "accessibility service off"))
                    val ok = when (body.optString("key")) {
                        "back" -> svc.keyBack()
                        "home" -> svc.keyHome()
                        "recents" -> svc.keyRecents()
                        else -> false
                    }
                    jsonResponse(JSONObject().put("ok", ok))
                }
                uri == "/input" && method == Method.POST -> {
                    if (!checkToken(session)) return unauthorized()
                    val body = readJsonBody(session)
                    val svc = TestBridgeService.instance
                        ?: return jsonResponse(Response.Status.SERVICE_UNAVAILABLE, JSONObject().put("error", "accessibility service off"))
                    val ok = svc.inputText(body.optString("text", ""))
                    jsonResponse(JSONObject().put("ok", ok))
                }
                uri == "/find" && method == Method.POST -> {
                    if (!checkToken(session)) return unauthorized()
                    val body = readJsonBody(session)
                    val svc = TestBridgeService.instance
                        ?: return jsonResponse(Response.Status.SERVICE_UNAVAILABLE, JSONObject().put("error", "accessibility service off"))
                    val r = svc.findAndTap(
                        body.optString("text").takeIf { it.isNotEmpty() },
                        body.optString("contentDescription").takeIf { it.isNotEmpty() },
                        body.optString("resourceId").takeIf { it.isNotEmpty() },
                    )
                    jsonResponse(JSONObject().put("found", r.found).put("ok", r.tapped).put("note", r.note))
                }
                uri == "/shell" && method == Method.POST -> {
                    if (!checkToken(session)) return unauthorized()
                    val body = readJsonBody(session)
                    val r = ShellRunner.run(body.optString("cmd", ""), body.optLong("timeoutMs", 15000))
                    jsonResponse(r.toJson())
                }
                uri == "/launch" && method == Method.POST -> {
                    if (!checkToken(session)) return unauthorized()
                    val body = readJsonBody(session)
                    val pkg = body.optString("package", "")
                    val uriStr = body.optString("uri").takeIf { it.isNotEmpty() }
                    val action = body.optString("action").takeIf { it.isNotEmpty() }
                    // Package-only launch uses monkey (resolves the launcher
                    // activity without the class name); explicit action/uri uses am.
                    val cmd = if (action == null && uriStr == null) {
                        "monkey -p $pkg -c android.intent.category.LAUNCHER 1"
                    } else {
                        buildString {
                            append("am start")
                            if (action != null) append(" -a $action")
                            if (uriStr != null) append(" -d '$uriStr'")
                            append(" $pkg")
                        }
                    }
                    val r = ShellRunner.run(cmd, 10000)
                    jsonResponse(JSONObject().put("ok", r.exitCode == 0).put("tier", r.tier.name).put("stderr", r.stderr))
                }
                uri == "/kill" && method == Method.POST -> {
                    if (!checkToken(session)) return unauthorized()
                    val body = readJsonBody(session)
                    val pkg = body.optString("package", "")
                    val r = ShellRunner.run("am force-stop $pkg", 10000)
                    jsonResponse(JSONObject().put("ok", r.exitCode == 0).put("tier", r.tier.name))
                }
                uri == "/scripts" && method == Method.GET -> {
                    if (!checkToken(session)) return unauthorized()
                    val arr = JSONArray()
                    ScriptEngine.listScripts(context).forEach { meta ->
                        arr.put(JSONObject().apply {
                            put("id", meta.id)
                            put("name", meta.name)
                            put("description", meta.description)
                            put("stepCount", meta.stepCount)
                        })
                    }
                    jsonResponse(JSONObject().put("scripts", arr))
                }
                uri == "/run" && method == Method.POST -> {
                    if (!checkToken(session)) return unauthorized()
                    val body = readJsonBody(session)
                    val report = runScript(body)
                    jsonResponse(report.toJson())
                }
                uri.startsWith("/report/") && method == Method.GET -> {
                    if (!checkToken(session)) return unauthorized()
                    val runId = uri.removePrefix("/report/").trim('/')
                    val report = ScriptEngine.getReport(runId)
                    if (report == null) {
                        jsonResponse(Response.Status.NOT_FOUND, JSONObject().put("error", "unknown runId: $runId"))
                    } else {
                        jsonResponse(report.toJson())
                    }
                }
                uri == "/log" && method == Method.GET -> {
                    if (!checkToken(session)) return unauthorized()
                    jsonResponse(JSONObject().put("log", recentLog()))
                }
                else -> newFixedLengthResponse(Response.Status.NOT_FOUND, "text/plain", "not found: $uri")
            }
        } catch (e: Exception) {
            Log.e(TAG, "serve $uri failed", e)
            jsonResponse(Response.Status.INTERNAL_ERROR, JSONObject().put("error", e.message ?: "internal error"))
        }
    }

    private fun runScript(body: JSONObject): ScriptEngine.RunReport {
        val scriptId = body.optString("scriptId").takeIf { it.isNotEmpty() }
        val script = when {
            scriptId != null -> ScriptEngine.loadScript(context, scriptId)
                ?: return ScriptEngine.RunReport("?", scriptId, scriptId, System.currentTimeMillis(), System.currentTimeMillis(), listOf(
                    ScriptEngine.StepResult(0, "load", "load", false, 0, "script not found: $scriptId")
                ))
            body.has("steps") -> JSONObject().apply {
                put("id", "inline")
                put("name", "inline")
                put("steps", body.getJSONArray("steps"))
            }
            else -> JSONObject().apply {
                put("id", "inline")
                put("name", "inline")
                put("steps", JSONArray())
            }
        }
        log("run started: ${script.optString("id")}")
        val report = ScriptEngine.run(context, script)
        log("run finished: ${report.runId} passed=${report.passed} failed=${report.failed}")
        return report
    }

    private fun serveIndex(): Response {
        return try {
            val html = context.assets.open("www/index.html").bufferedReader().readText()
                .replace("__BRIDGE_TOKEN__", token)
            newFixedLengthResponse(Response.Status.OK, "text/html", html)
        } catch (e: Exception) {
            newFixedLengthResponse(Response.Status.NOT_FOUND, "text/plain", "control UI missing")
        }
    }

    private fun serveScreenshot(): Response {
        val shot = ScreenshotHelper.take()
        if (shot == null) {
            return jsonResponse(Response.Status.SERVICE_UNAVAILABLE, JSONObject().put("error", "screenshot failed (no source)"))
        }
        val stream = ByteArrayInputStream(shot.png)
        return newChunkedResponse(Response.Status.OK, "image/png", stream).apply {
            addHeader("X-Shot-Source", shot.source.name)
            addHeader("X-Shot-Size", "${shot.width}x${shot.height}")
        }
    }

    fun statusJson(): JSONObject {
        val wm = context.getSystemService(Context.WINDOW_SERVICE) as android.view.WindowManager
        val metrics = android.util.DisplayMetrics()
        @Suppress("DEPRECATION")
        wm.defaultDisplay.getRealMetrics(metrics)
        return JSONObject().apply {
            put("accessibility", TestBridgeService.isEnabled())
            put("shizuku", ShellRunner.isShizukuRunning())
            put("shizukuInstalled", ShellRunner.isShizukuInstalled(context))
            put("shizukuRunning", ShellRunner.isShizukuRunning())
            put("shizukuState", ShellRunner.shizukuState(context).name)
            put("shizukuAuthorized", ShellRunner.isShizukuAuthorized())
            put("root", ShellRunner.isRootAvailable())
            put("mediaProjection", ScreenshotHelper.isMediaProjectionActive())
            put("serverPort", port)
            put("screen", JSONObject().apply {
                put("w", metrics.widthPixels)
                put("h", metrics.heightPixels)
                put("density", metrics.densityDpi)
            })
            put("version", BuildConfig.VERSION_NAME)
            put("versionCode", BuildConfig.VERSION_CODE)
            put("model", Build.MODEL)
            put("android", Build.VERSION.RELEASE)
            put("lanAddress", lanAddress() ?: JSONObject.NULL)
        }
    }

    fun openControlPage(context: Context) {
        val intent = Intent(Intent.ACTION_VIEW, Uri.parse(localUrl())).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        context.startActivity(intent)
    }
}
