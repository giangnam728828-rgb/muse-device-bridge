package app.muse.devicebridge

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.util.Log
import androidx.core.app.NotificationCompat
import java.util.UUID

/**
 * Foreground service that hosts the HTTP control server.
 *
 * The server MUST live in a foreground service: the user switches to the
 * app under test while the bridge keeps running in the background, and a
 * plain Activity process would be killed.
 *
 * Owns the pairing token (stable for the service lifetime) and tries ports
 * 8080..8090, keeping the first that binds.
 */
class BridgeForegroundService : Service() {

    companion object {
        private const val TAG = "BridgeService"
        private const val CHANNEL_ID = "bridge"
        private const val NOTIF_ID = 1

        const val ACTION_START = "app.muse.devicebridge.START"
        const val ACTION_STOP = "app.muse.devicebridge.STOP"

        @Volatile
        var server: BridgeServer? = null
            private set

        @Volatile
        var token: String = UUID.randomUUID().toString().replace("-", "").substring(0, 8)
            private set

        @Volatile
        var runningPort: Int = -1
            private set

        fun isRunning(): Boolean = server?.running == true

        fun start(context: Context) {
            val intent = Intent(context, BridgeForegroundService::class.java).apply {
                action = ACTION_START
            }
            context.startForegroundService(intent)
        }

        fun stop(context: Context) {
            val intent = Intent(context, BridgeForegroundService::class.java).apply {
                action = ACTION_STOP
            }
            context.startService(intent)
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START -> startBridge()
            ACTION_STOP -> {
                stopBridge()
                stopSelf()
            }
        }
        return START_STICKY
    }

    private fun startBridge() {
        if (isRunning()) {
            Log.i(TAG, "already running on port $runningPort")
            return
        }
        createChannel()
        val pending = PendingIntent.getActivity(
            this, 0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val notification: Notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("Muse 真机测试桥运行中")
            .setContentText("控制页: http://127.0.0.1:8080 (token 见主界面)")
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setContentIntent(pending)
            .setOngoing(true)
            .build()
        // Run with both foreground-service types: specialUse for the HTTP
        // server, mediaProjection so MediaProjectionManager.getMediaProjection()
        // works on Android 14+ (it throws SecurityException without a
        // mediaProjection foreground service). The 3-arg overload needs
        // API 29+; older devices fall back to the 2-arg call.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(
                NOTIF_ID, notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE or
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
            )
        } else {
            startForeground(NOTIF_ID, notification)
        }

        for (port in 8080..8090) {
            try {
                val s = BridgeServer(this, port, token)
                s.startServer()
                server = s
                runningPort = port
                BridgeServer.log("bridge up: port=$port")
                updateNotification(port)
                return
            } catch (e: Exception) {
                Log.w(TAG, "port $port failed: ${e.message}")
            }
        }
        Log.e(TAG, "no free port in 8080..8090")
        stopSelf()
    }

    private fun updateNotification(port: Int) {
        val pending = PendingIntent.getActivity(
            this, 0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val notification: Notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("Muse 真机测试桥运行中")
            .setContentText("控制页: http://127.0.0.1:$port/?token=$token")
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setContentIntent(pending)
            .setOngoing(true)
            .build()
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.notify(NOTIF_ID, notification)
    }

    private fun stopBridge() {
        try {
            server?.stopServer()
        } catch (_: Exception) {
        }
        server = null
        runningPort = -1
        stopForeground(STOP_FOREGROUND_REMOVE)
    }

    private fun createChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID, "测试桥服务", NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Muse 真机测试桥 HTTP 控制服务"
            }
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.createNotificationChannel(channel)
        }
    }

    override fun onDestroy() {
        stopBridge()
        super.onDestroy()
    }
}
