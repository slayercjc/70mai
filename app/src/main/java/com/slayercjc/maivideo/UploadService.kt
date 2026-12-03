package com.slayercjc.maivideo

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.Uri
import android.os.Build
import android.os.IBinder
import android.provider.OpenableColumns
import androidx.core.app.ServiceCompat
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.InputStream

/**
 * 后台上传服务：把手机选中的文件上传到 FTP 服务端当前目录。
 * 使用 SAF 的 content:// URI，通过 ContentResolver 读取，无需存储权限。
 */
class UploadService : Service() {

    companion object {
        const val ACTION_UPLOAD = "com.slayercjc.maivideo.action.UPLOAD"
        const val ACTION_CANCEL = "com.slayercjc.maivideo.action.CANCEL_UPLOAD"
        const val EXTRA_URIS = "upload_uris"            // ArrayList<Uri>
        const val EXTRA_REMOTE_DIR = "upload_remote_dir"
        const val EXTRA_HOST = "upload_host"
        const val EXTRA_PORT = "upload_port"
        const val EXTRA_USER = "upload_user"
        const val EXTRA_PASS = "upload_pass"

        const val BROADCAST_PROGRESS = "com.slayercjc.maivideo.UPLOAD_PROGRESS"
        const val EXTRA_DONE = "done"
        const val EXTRA_TOTAL = "total"
        const val EXTRA_NAME = "name"
        const val EXTRA_PERCENT = "percent"
        const val EXTRA_FINISHED = "finished"
        const val EXTRA_ERROR = "error"

        private const val CHANNEL_ID = "upload_channel"
        private const val NOTIFY_ID = 1002
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var job: Job? = null
    @Volatile private var cancelled = false
    private var notifyManager: NotificationManager? = null

    override fun onCreate() {
        super.onCreate()
        notifyManager = getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
        createChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_CANCEL -> {
                cancelled = true
                job?.cancel()
                publish(0, 0, "正在取消…", 0, false, null)
                return START_NOT_STICKY
            }
            ACTION_UPLOAD -> {
                val uris = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    intent.getParcelableArrayListExtra(EXTRA_URIS, Uri::class.java)
                } else {
                    @Suppress("DEPRECATION")
                    intent.getParcelableArrayListExtra<Uri>(EXTRA_URIS)
                }
                val host = intent.getStringExtra(EXTRA_HOST)
                if (uris.isNullOrEmpty() || host.isNullOrBlank()) {
                    stopSelf(startId)
                    return START_NOT_STICKY
                }
                cancelled = false
                val cfg = FtpRepo.Config(
                    host = host,
                    port = intent.getIntExtra(EXTRA_PORT, 3721),
                    user = intent.getStringExtra(EXTRA_USER) ?: "anonymous",
                    password = intent.getStringExtra(EXTRA_PASS) ?: "anonymous@"
                )
                val remoteDir = intent.getStringExtra(EXTRA_REMOTE_DIR) ?: "/"
                startAsForeground()
                job = scope.launch {
                    try {
                        withContext(Dispatchers.IO) { runUploads(cfg, uris, remoteDir) }
                    } finally {
                        stopSelf(startId)
                    }
                }
                return START_NOT_STICKY
            }
            else -> return START_NOT_STICKY
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    private fun createChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val ch = NotificationChannel(CHANNEL_ID, "文件上传", NotificationManager.IMPORTANCE_LOW)
                .apply { description = "70迈文件上传进度" }
            notifyManager?.createNotificationChannel(ch)
        }
    }

    private fun startAsForeground() {
        val n = buildNotification(0, 0, "准备上传…", 0)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ServiceCompat.startForeground(
                this, NOTIFY_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
            )
        } else {
            @Suppress("DEPRECATION")
            startForeground(NOTIFY_ID, n)
        }
    }

    private fun buildNotification(done: Int, total: Int, name: String, percent: Int): Notification {
        val cancelIntent = Intent(this, UploadService::class.java).apply { action = ACTION_CANCEL }
        val flags = PendingIntent.FLAG_UPDATE_CURRENT or
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) PendingIntent.FLAG_IMMUTABLE else 0
        val pi = PendingIntent.getService(this, 3, cancelIntent, flags)
        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, CHANNEL_ID)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this)
        }
        builder
            .setSmallIcon(android.R.drawable.stat_sys_upload)
            .setContentTitle(if (total > 0) "上传中 $done/$total" else "文件上传")
            .setContentText(name)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .addAction(android.R.drawable.ic_menu_close_clear_cancel, "取消", pi)
        if (total > 0) builder.setProgress(100, percent, false)
        return builder.build()
    }

    private fun updateNotification(done: Int, total: Int, name: String, percent: Int) {
        notifyManager?.notify(NOTIFY_ID, buildNotification(done, total, name, percent))
    }

    private suspend fun runUploads(cfg: FtpRepo.Config, uris: List<Uri>, remoteDir: String) {
        try {
            FtpRepo.connect(cfg)
        } catch (e: Exception) {
            publish(0, uris.size, "连接失败", 0, true, e.message ?: "连接失败")
            return
        }

        var succeeded = 0
        var failed = 0
        var skipped = 0
        try {
            for ((index, uri) in uris.withIndex()) {
                if (cancelled) break
                val meta = queryMeta(uri)
                val name = meta.first
                val size = meta.second
                publish(index, uris.size, name, 0, false, null)
                var input: InputStream? = null
                try {
                    input = contentResolver.openInputStream(uri)
                        ?: throw java.io.IOException("无法读取手机文件：$name")
                    val remotePath = join(remoteDir, name)
                    // 远端已存在且大小一致则跳过，避免重复上传
                    val remoteSize = FtpRepo.remoteSize(remotePath)
                    if (remoteSize == size && size > 0) {
                        skipped++
                        publish(index + 1, uris.size, "$name（已存在，跳过）", 100, false, null)
                    } else {
                        var lastPercent = -1
                        FtpRepo.upload(
                            remotePath = remotePath,
                            input = input,
                            offset = 0L,
                            onProgress = { transferred ->
                                val percent = if (size > 0) {
                                    ((transferred * 100) / size).toInt().coerceIn(0, 99)
                                } else -1
                                if (percent != lastPercent) {
                                    lastPercent = percent
                                    val p = if (percent < 0) 0 else percent
                                    updateNotification(index + 1, uris.size, name, p)
                                    publish(index, uris.size, name, p, false, null)
                                }
                            },
                            shouldCancel = { cancelled }
                        )
                        succeeded++
                    }
                } catch (e: CancellationException) {
                    break
                } catch (e: InterruptedException) {
                    break
                } catch (e: Exception) {
                    failed++
                    publish(index + 1, uris.size, name, 0, false, e.message ?: "上传失败")
                } finally {
                    try { input?.close() } catch (_: Exception) {}
                }
            }
        } finally {
            FtpRepo.disconnect()
        }

        val msg = buildString {
            append("上传完成：成功 $succeeded 个")
            if (skipped > 0) append("，跳过 $skipped 个")
            if (failed > 0) append("，失败 $failed 个")
            if (cancelled) append("（已取消）")
            append("。目标目录：$remoteDir")
        }
        updateNotification(uris.size, uris.size, msg, 100)
        publish(uris.size, uris.size, msg, 100, true, null)
    }

    /** 返回值：文件名、字节数 */
    private fun queryMeta(uri: Uri): Pair<String, Long> {
        var name = ""
        var size = -1L
        contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)
            ?.use { cur ->
                if (cur.moveToFirst()) {
                    val ni = cur.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    val si = cur.getColumnIndex(OpenableColumns.SIZE)
                    if (ni >= 0) name = cur.getString(ni) ?: ""
                    if (si >= 0) size = cur.getLong(si)
                }
            }
        if (name.isBlank()) name = uri.lastPathSegment ?: "upload_${System.currentTimeMillis()}"
        return name to size
    }

    private fun join(dir: String, name: String): String =
        if (dir == "/" || dir.isBlank()) "/$name" else "$dir/$name"

    private fun publish(
        done: Int, total: Int, name: String, percent: Int,
        finished: Boolean, error: String?
    ) {
        val i = Intent(BROADCAST_PROGRESS).apply {
            putExtra(EXTRA_DONE, done)
            putExtra(EXTRA_TOTAL, total)
            putExtra(EXTRA_NAME, name)
            putExtra(EXTRA_PERCENT, percent)
            putExtra(EXTRA_FINISHED, finished)
            putExtra(EXTRA_ERROR, error)
            setPackage(packageName)
        }
        sendBroadcast(i)
    }
}
