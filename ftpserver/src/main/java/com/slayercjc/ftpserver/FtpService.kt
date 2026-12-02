package com.slayercjc.ftpserver

import android.app.Notification
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.IBinder
import android.widget.Toast

/** 常驻后台服务：在指定端口提供 FTP，前台通知防杀。 */
class FtpService : Service() {

    companion object {
        const val ACTION_START = "com.slayercjc.ftpserver.START"
        const val ACTION_STOP = "com.slayercjc.ftpserver.STOP"
        const val ACTION_STATE = "com.slayercjc.ftpserver.STATE"
        const val EXTRA_PORT = "port"
        const val DEFAULT_PORT = 3721
        private const val PREF_NAME = "ftpserver"
        private const val PREF_PORT = "port"
        private const val PREF_STATE = "state"       // stopped / starting / running / error
        private const val PREF_MSG = "msg"
        private const val PREF_STATE_PORT = "state_port"
        private const val NOTIFY_ID = 1001

        /** 读取已保存的端口（界面修改后重启仍生效） */
        fun savedPort(context: Context): Int {
            val v = context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
                .getInt(PREF_PORT, DEFAULT_PORT)
            return if (v in 1024..65535) v else DEFAULT_PORT
        }

        /** 保存端口 */
        fun savePort(context: Context, port: Int) {
            context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
                .edit().putInt(PREF_PORT, port).apply()
        }

        /** 保存并广播启动状态，供界面实时显示真实结果 */
        fun notifyState(context: Context, state: String, msg: String, port: Int) {
            context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
                .edit()
                .putString(PREF_STATE, state)
                .putString(PREF_MSG, msg)
                .putInt(PREF_STATE_PORT, port)
                .apply()
            val i = Intent(ACTION_STATE).setPackage(context.packageName)
            try { context.sendBroadcast(i) } catch (_: Exception) {}
        }

        /** 读取当前状态：state, msg, port */
        fun readState(context: Context): Triple<String, String, Int> {
            val p = context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            return Triple(
                p.getString(PREF_STATE, "stopped") ?: "stopped",
                p.getString(PREF_MSG, "") ?: "",
                p.getInt(PREF_STATE_PORT, savedPort(context))
            )
        }
    }

    private var server: FtpServer? = null
    private var worker: Thread? = null
    private var boundPort = DEFAULT_PORT

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val action = intent?.action ?: ACTION_START
        when (action) {
            ACTION_STOP -> {
                stopServerOnly()
                stopSelf()
            }
            else -> {
                // 优先用 Intent 传入端口；没有则从持久化配置读（开机自启走这条）
                val port = if (intent?.hasExtra(EXTRA_PORT) == true)
                    intent.getIntExtra(EXTRA_PORT, DEFAULT_PORT)
                else
                    savedPort(this)
                startServerOnly(port)
            }
        }
        // 被系统杀掉后自动重建，保证后视镜重启/内存紧张时 FTP 仍可用
        return START_STICKY
    }

    private fun startServerOnly(port: Int) {
        // 端口变了：先停掉旧服务。原实现直接 return，导致新端口根本没绑定
        if (server?.isRunning == true && boundPort != port) stopServerOnly()
        if (server?.isRunning == true) {
            notifyState(this, "running", "服务已在运行", boundPort)
            return
        }

        notifyState(this, "starting", "正在启动端口 $port …", port)
        startForegroundCompat(port)
        val srv = FtpServer(port = port)
        server = srv
        boundPort = port
        worker = Thread({
            try {
                // start() 会在端口绑定后立即回调，成功/失败都能上报，不再吞异常
                srv.start { ok, err ->
                    if (ok) {
                        notifyState(this, "running", "FTP 已就绪", port)
                    } else {
                        notifyState(this, "error", err ?: "端口绑定失败", port)
                        try { stopForeground(true) } catch (_: Exception) {}
                    }
                }
            } catch (e: Exception) {
                notifyState(this, "error", "服务异常：${e.message ?: e.javaClass.simpleName}", port)
            }
        }, "70mai-ftp-server").apply { isDaemon = false; start() }
    }

    private fun stopServerOnly() {
        try { server?.stop() } catch (_: Exception) {}
        server = null
        worker = null
        notifyState(this, "stopped", "", boundPort)
        try { stopForeground(true) } catch (_: Exception) {}
    }

    private fun startForegroundCompat(port: Int = DEFAULT_PORT) {
        val pi = PendingIntent.getActivity(
            this, 0,
            Intent(this, MainActivity::class.java),
            if (Build.VERSION.SDK_INT >= 23) PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            else PendingIntent.FLAG_UPDATE_CURRENT
        )
        val notification: Notification
        if (Build.VERSION.SDK_INT >= 26) {
            val channel = android.app.NotificationChannel(
                "ftp", "FTP 服务", android.app.NotificationManager.IMPORTANCE_LOW
            )
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as android.app.NotificationManager
            nm.createNotificationChannel(channel)
            notification = Notification.Builder(this, "ftp")
                .setSmallIcon(android.R.drawable.stat_sys_upload_done)
                .setContentTitle("70迈 FTP 服务运行中")
                .setContentText("端口 $port，供手机下载录像")
                .setContentIntent(pi)
                .setOngoing(true)
                .build()
        } else {
            @Suppress("DEPRECATION")
            notification = Notification.Builder(this)
                .setSmallIcon(android.R.drawable.stat_sys_upload_done)
                .setContentTitle("70迈 FTP 服务运行中")
                .setContentText("端口 $port，供手机下载录像")
                .setContentIntent(pi)
                .setOngoing(true)
                .build()
        }
        try {
            startForeground(NOTIFY_ID, notification)
        } catch (_: Exception) {
            // 通知失败不影响 FTP 本身，状态上报会反映真实绑定结果
        }
    }

    override fun onDestroy() {
        try { server?.stop() } catch (_: Exception) {}
        server = null
        worker = null
        super.onDestroy()
    }
}
