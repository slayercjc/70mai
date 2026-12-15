package com.slayercjc.maivideo

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.view.View
import android.widget.Button
import android.widget.ImageButton
import android.widget.FrameLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import androidx.media3.common.MediaItem
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.PlayerView
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.security.MessageDigest

/**
 * 视频预览：先把远程视频缓冲到应用私有缓存，再用 ExoPlayer 播放本地文件。
 *
 * 为什么不直接把 FTP 流交给播放器：
 *  - 老版 FTP 服务端常只允许一个连接，播放器长时间占用会导致列表缩略图/删除全部失败；
 *  - 本地文件天然支持拖动进度、暂停恢复，体验更稳定；
 *  - 缓存命中后二次打开秒开，不消耗流量。
 */
class PreviewActivity : AppCompatActivity() {

    companion object {
        const val EXTRA_PATH = "path"
        const val EXTRA_NAME = "name"
        const val EXTRA_SIZE = "size"
    }

    private lateinit var playerView: PlayerView
    private lateinit var loadingLayer: FrameLayout
    private lateinit var errorLayer: FrameLayout
    private lateinit var tvLoading: TextView
    private lateinit var tvLoadingSub: TextView
    private lateinit var tvError: TextView
    private lateinit var tvTitle: TextView
    private var player: ExoPlayer? = null
    private var bufferJob: Job? = null
    private var cancelled = false

    private val cfg by lazy { FtpRepo.loadConfig(this) }
    private lateinit var remotePath: String
    private lateinit var fileName: String
    private var remoteSize: Long = 0L

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_preview)

        remotePath = intent.getStringExtra(EXTRA_PATH) ?: ""
        fileName = intent.getStringExtra(EXTRA_NAME) ?: "视频"
        remoteSize = intent.getLongExtra(EXTRA_SIZE, 0L)
        if (remotePath.isEmpty()) {
            Toast.makeText(this, "视频路径无效", Toast.LENGTH_SHORT).show()
            finish()
            return
        }

        playerView = findViewById(R.id.player_view)
        loadingLayer = findViewById(R.id.loading_layer)
        errorLayer = findViewById(R.id.error_layer)
        tvLoading = findViewById(R.id.tv_loading)
        tvLoadingSub = findViewById(R.id.tv_loading_sub)
        tvError = findViewById(R.id.tv_error)
        tvTitle = findViewById(R.id.tv_title)
        tvTitle.text = fileName

        findViewById<ImageButton>(R.id.btn_back).setOnClickListener { finish() }
        findViewById<Button>(R.id.btn_retry).setOnClickListener { startBuffer(force = true) }
        findViewById<Button>(R.id.btn_download).setOnClickListener { downloadCurrent() }

        startBuffer(force = false)
    }

    /** 缓存 key：host + port + 路径 + 大小，避免同名文件串缓存 */
    private fun cacheKey(): String {
        val raw = "${cfg.host}:${cfg.port}|$remotePath|$remoteSize"
        val md5 = MessageDigest.getInstance("MD5").digest(raw.toByteArray())
        return md5.joinToString("") { "%02x".format(it) }
    }

    private fun cacheFile(): File {
        val dir = File(cacheDir, "preview")
        if (!dir.exists()) dir.mkdirs()
        val ext = fileName.substringAfterLast('.', "ts").take(8).ifEmpty { "ts" }
        return File(dir, "${cacheKey()}.$ext")
    }

    private fun startBuffer(force: Boolean) {
        cancelled = false
        errorLayer.visibility = View.GONE
        loadingLayer.visibility = View.VISIBLE
        tvLoading.text = "正在缓冲视频…"
        tvLoadingSub.text = "正在从后视镜读取，请稍候"

        val file = cacheFile()
        // 命中缓存：大小一致（或远程大小未知但文件非空）直接播放
        val hit = file.exists() && file.length() > 0 &&
            (remoteSize <= 0 || file.length() == remoteSize)
        if (hit && !force) {
            playLocal(file)
            return
        }

        bufferJob?.cancel()
        bufferJob = lifecycleScope.launch(Dispatchers.IO) {
            try {
                // 确保连接可用
                try { FtpRepo.connect(cfg) } catch (_: Exception) {}
                val out = BufferedOutputStream(FileOutputStream(file))
                var lastPct = -1
                FtpRepo.download(
                    remotePath = remotePath,
                    out = out,
                    offset = 0L,
                    onProgress = { bytes ->
                        if (remoteSize > 0) {
                            val pct = (bytes * 100 / remoteSize).toInt().coerceIn(0, 100)
                            if (pct != lastPct) {
                                lastPct = pct
                                lifecycleScope.launch(Dispatchers.Main) {
                                    tvLoading.text = "正在缓冲视频… $pct%"
                                }
                            }
                        } else {
                            lifecycleScope.launch(Dispatchers.Main) {
                                tvLoading.text = "正在缓冲视频… ${bytes / 1024 / 1024} MB"
                            }
                        }
                    },
                    shouldCancel = { cancelled || !isActive }
                )
                withContext(Dispatchers.Main) {
                    if (!cancelled && file.length() > 0) playLocal(file)
                }
            } catch (e: Exception) {
                withContext(Dispatchers.Main) {
                    if (!cancelled) showError(e.message ?: "未知错误")
                }
            }
        }
    }

    private fun showError(msg: String) {
        loadingLayer.visibility = View.GONE
        errorLayer.visibility = View.VISIBLE
        tvError.text = "⚠ 播放失败：$msg"
    }

    private fun playLocal(file: File) {
        loadingLayer.visibility = View.GONE
        errorLayer.visibility = View.GONE
        player?.release()
        player = ExoPlayer.Builder(this).build().also { p ->
            playerView.player = p
            p.setMediaItem(MediaItem.fromUri(Uri.fromFile(file)))
            p.prepare()
            p.playWhenReady = true
        }
    }

    /** 顶部「下载」：复用现有下载服务，把当前视频存进相册 */
    private fun downloadCurrent() {
        val intent = Intent(this, DownloadService::class.java).apply {
            action = DownloadService.ACTION_DOWNLOAD
            putExtra(DownloadService.EXTRA_PATHS, arrayListOf(remotePath))
            putExtra(DownloadService.EXTRA_SIZES, longArrayOf(remoteSize))
            putExtra(DownloadService.EXTRA_HOST, cfg.host)
            putExtra(DownloadService.EXTRA_PORT, cfg.port)
            putExtra(DownloadService.EXTRA_USER, cfg.user)
            putExtra(DownloadService.EXTRA_PASS, cfg.password)
            putExtra(DownloadService.EXTRA_SUBDIR, "70迈录像")
        }
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) {
            startForegroundService(intent)
        } else {
            startService(intent)
        }
        Toast.makeText(this, "已开始下载「$fileName」", Toast.LENGTH_SHORT).show()
    }

    override fun onDestroy() {
        cancelled = true
        bufferJob?.cancel()
        player?.release()
        player = null
        super.onDestroy()
    }
}
