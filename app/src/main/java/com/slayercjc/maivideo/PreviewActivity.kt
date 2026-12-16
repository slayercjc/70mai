package com.slayercjc.maivideo

import android.content.Intent
import android.content.pm.ActivityInfo
import android.media.MediaExtractor
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.View
import android.widget.Button
import android.widget.ImageButton
import android.widget.FrameLayout
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.videolan.libvlc.LibVLC
import org.videolan.libvlc.Media
import org.videolan.libvlc.MediaPlayer
import org.videolan.libvlc.util.VLCVideoLayout
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.security.MessageDigest

/**
 * 视频预览：先把远程视频缓冲到应用私有缓存，再用 libVLC 播放本地文件。
 *
 * 为什么用 libVLC 而不是 Media3 ExoPlayer / 系统 MediaPlayer：
 *  - 后视镜录像多为 H.265/HEVC 的 TS 流：系统 MediaPlayer 只走硬解，会「有声音但全黑」；
 *  - ExoPlayer 的 seek 依赖 Timeline/SeekMap，转封装出来的 MP4 索引不完整时会静默吞掉 seekTo
 *    （进度条能拖、画面不动，反复调参无效）；
 *  - libVLC 内置 FFmpeg，可直接 demux 原始 TS 并建立 PCR 索引，seek 走 mediaPlayer.time=毫秒，
 *    不经过 Timeline 抽象；同时自带 H.265 软解。因此不再需要 TS→MP4 转封装（也省去缓冲慢的一环）。
 *
 * 不直接把 FTP 流交给播放器：老服务端常只允许一个连接，长时间占用会导致列表/删除失败；
 * 本地文件也能命中缓存秒开。
 */
class PreviewActivity : AppCompatActivity() {

    companion object {
        const val EXTRA_PATH = "path"
        const val EXTRA_NAME = "name"
        const val EXTRA_SIZE = "size"
    }

    private lateinit var playerView: VLCVideoLayout
    private var libVLC: LibVLC? = null
    private var player: MediaPlayer? = null

    private lateinit var loadingLayer: FrameLayout
    private lateinit var errorLayer: FrameLayout
    private lateinit var tvLoading: TextView
    private lateinit var tvLoadingSub: TextView
    private lateinit var tvError: TextView
    private lateinit var tvTitle: TextView
    // 自定义控制栏
    private lateinit var controlBar: View
    private lateinit var seekBar: SeekBar
    private lateinit var tvCurrent: TextView
    private lateinit var tvDuration: TextView
    private lateinit var btnPlayPause: ImageButton
    private lateinit var btnFullscreen: ImageButton

    private var bufferJob: Job? = null
    private var cancelled = false

    // 进度轮询
    private val uiHandler = Handler(Looper.getMainLooper())
    private var progressRunnable: Runnable? = null
    private var seekingByUser = false

    private var videoReady = false
    private var pendingSeekRatio = -1f
    private var seekSettleUntilMs = 0L
    private var totalDurationMs = 0L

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

        controlBar = findViewById(R.id.control_bar)
        seekBar = findViewById(R.id.seek_bar)
        tvCurrent = findViewById(R.id.tv_current)
        tvDuration = findViewById(R.id.tv_duration)
        btnPlayPause = findViewById(R.id.btn_play_pause)
        btnFullscreen = findViewById(R.id.btn_fullscreen)

        findViewById<ImageButton>(R.id.btn_back).setOnClickListener { finish() }
        findViewById<Button>(R.id.btn_retry).setOnClickListener { startBuffer(force = true) }
        findViewById<Button>(R.id.btn_download).setOnClickListener { downloadCurrent() }

        setupControls()
        startBuffer(force = false)
    }

    /** 自定义控制栏：播放/暂停、拖动进度、时间显示、全屏、点击画面切换显隐 */
    private fun setupControls() {
        btnPlayPause.setOnClickListener {
            val p = player ?: return@setOnClickListener
            if (!videoReady) return@setOnClickListener
            if (p.isPlaying) p.pause() else p.play()
        }

        seekBar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar?, progress: Int, fromUser: Boolean) {
                if (fromUser) {
                    val max = (sb?.max ?: 1).coerceAtLeast(1)
                    val ratio = progress.toFloat() / max
                    tvCurrent.text = formatTime((ratio * totalDurationMs).toLong())
                }
            }

            override fun onStartTrackingTouch(sb: SeekBar?) {
                seekingByUser = true
            }

            override fun onStopTrackingTouch(sb: SeekBar?) {
                seekingByUser = false
                val max = (sb?.max ?: 1).coerceAtLeast(1)
                requestSeek((sb?.progress ?: 0).toFloat() / max)
            }
        })

        btnFullscreen.setOnClickListener {
            val landscape = requestedOrientation == ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
            requestedOrientation = if (landscape) {
                ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
            } else {
                ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
            }
        }

        playerView.setOnClickListener {
            val show = controlBar.visibility != View.VISIBLE
            controlBar.visibility = if (show) View.VISIBLE else View.GONE
            findViewById<View>(R.id.top_bar).visibility = if (show) View.VISIBLE else View.GONE
        }
    }

    /**
     * 按比例跳转（ratio ∈ [0,1]）。
     * libVLC 的 seek 直接作用于 demux 层：mediaPlayer.time = 目标毫秒。
     * 时长未就绪时先存比例，等 LengthChanged/Playing 拿到真实时长再兑现。
     */
    private fun requestSeek(ratio: Float) {
        val mp = player
        val r = ratio.coerceIn(0f, 1f)
        if (mp == null || !videoReady || totalDurationMs <= 0L) {
            pendingSeekRatio = r
            tvCurrent.text = formatTime((r * totalDurationMs).toLong())
            return
        }
        val target = (r * totalDurationMs).toLong().coerceIn(0L, totalDurationMs)
        tvCurrent.text = formatTime(target)
        seekSettleUntilMs = SystemClock.elapsedRealtime() + 600L
        mp.time = target

        // 兜底：TS 某些片段 time seek 可能滞后，500ms 后用 position 再校一次
        uiHandler.postDelayed({
            val cur = player ?: return@postDelayed
            if (seekingByUser) return@postDelayed
            val actual = cur.time
            if (actual >= 0L && kotlin.math.abs(actual - target) > 2000L) {
                cur.position = r
                seekSettleUntilMs = SystemClock.elapsedRealtime() + 600L
            }
        }, 500L)
    }

    /** 每 250ms 同步 libVLC 的播放位置到自定义 SeekBar */
    private fun startProgressLoop() {
        stopProgressLoop()
        val r = object : Runnable {
            override fun run() {
                val mp = player
                if (mp != null && videoReady && !seekingByUser &&
                    SystemClock.elapsedRealtime() >= seekSettleUntilMs
                ) {
                    val pos = mp.time
                    if (pos >= 0L) {
                        val seekPos = if (totalDurationMs > 0L) {
                            (pos.toDouble() / totalDurationMs * seekBar.max).toInt()
                        } else {
                            pos.toInt()
                        }
                        seekBar.progress = seekPos.coerceIn(0, seekBar.max)
                        tvCurrent.text = formatTime(pos)
                    }
                    // 时长可能播放后才拿到，持续校正
                    val len = mp.length
                    if (len > 0L && len != totalDurationMs) {
                        totalDurationMs = len
                        seekBar.max = len.toInt()
                        tvDuration.text = formatTime(len)
                    }
                }
                uiHandler.postDelayed(this, 250L)
            }
        }
        progressRunnable = r
        uiHandler.post(r)
    }

    private fun stopProgressLoop() {
        progressRunnable?.let { uiHandler.removeCallbacks(it) }
        progressRunnable = null
    }

    private fun formatTime(ms: Long): String {
        val totalSec = (ms / 1000L).coerceAtLeast(0L)
        val m = totalSec / 60L
        val s = totalSec % 60L
        return "%02d:%02d".format(m, s)
    }

    /** 缓存 key：host+port+path 的 MD5，不含 size（避免录像 size 变化导致缓存频繁失效） */
    private fun cacheKey(): String {
        val raw = "${cfg.host}|${cfg.port}|${remotePath}"
        return MessageDigest.getInstance("MD5")
            .digest(raw.toByteArray())
            .joinToString("") { "%02x".format(it) }
    }

    private fun cacheFile(): File {
        val dir = File(cacheDir, "preview")
        if (!dir.exists()) dir.mkdirs()
        val ext = fileName.substringAfterLast('.', "ts").take(8).ifEmpty { "ts" }
        return File(dir, "${cacheKey()}.$ext")
    }

    /**
     * 读取媒体时长（毫秒）兜底。libVLC 通常播放后能拿到 length，
     * 这里用 MediaExtractor 扫时间戳，供 length 一直读不到时初始化进度条。
     */
    private fun probeDurationMs(file: File): Long {
        if (!file.exists() || file.length() <= 0L) return 0L
        val ex = MediaExtractor()
        try {
            ex.setDataSource(file.absolutePath)
            val keyMime = android.media.MediaFormat.KEY_MIME
            for (i in 0 until ex.trackCount) {
                val mime = ex.getTrackFormat(i).getString(keyMime) ?: ""
                if (mime.startsWith("video/") || mime.startsWith("audio/")) ex.selectTrack(i)
            }
            var maxUs = 0L
            while (ex.sampleTrackIndex >= 0) {
                val t = ex.sampleTime
                if (t > maxUs) maxUs = t
                ex.advance()
            }
            return maxUs / 1000L
        } catch (_: Exception) {
            return 0L
        } finally {
            ex.release()
        }
    }

    private fun startBuffer(force: Boolean) {
        cancelled = false
        errorLayer.visibility = View.GONE
        loadingLayer.visibility = View.VISIBLE
        tvLoading.text = "正在缓冲视频…"
        tvLoadingSub.text = "正在从后视镜读取，请稍候"

        val src = cacheFile()
        if (!force && src.exists() && src.length() > 0L) {
            playLocal(src)
            return
        }

        bufferJob?.cancel()
        bufferJob = lifecycleScope.launch(Dispatchers.IO) {
            try {
                try { FtpRepo.connect(cfg) } catch (_: Exception) {}
                val out = BufferedOutputStream(FileOutputStream(src))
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
                if (cancelled || src.length() <= 0L) return@launch

                withContext(Dispatchers.Main) {
                    if (!cancelled && src.length() > 0) playLocal(src)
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

    /** 释放 libVLC 实例（切换视频或页面销毁时调用） */
    private fun releasePlayer() {
        stopProgressLoop()
        try { player?.setEventListener(null) } catch (_: Exception) {}
        try { player?.detachViews() } catch (_: Exception) {}
        try { player?.release() } catch (_: Exception) {}
        try { libVLC?.release() } catch (_: Exception) {}
        player = null
        libVLC = null
        videoReady = false
    }

    /**
     * 用 libVLC 播放本地文件（TS 直接播放，不再转封装）。
     * VLC 内置 FFmpeg 软解 H.265，demux 原始 TS 即建立可 seek 的索引。
     */
    private fun playLocal(file: File) {
        loadingLayer.visibility = View.GONE
        errorLayer.visibility = View.GONE
        controlBar.visibility = View.VISIBLE
        findViewById<View>(R.id.top_bar).visibility = View.VISIBLE

        releasePlayer()
        pendingSeekRatio = -1f
        seekSettleUntilMs = 0L
        totalDurationMs = 0L
        seekBar.progress = 0
        seekBar.max = 100
        tvCurrent.text = "00:00"
        tvDuration.text = "00:00"

        try {
            val options = arrayListOf(
                "--no-video-title-show",
                "--no-osd",
                "--avcodec-hw=any"
            )
            val lv = LibVLC(this, options)
            libVLC = lv
            val mp = MediaPlayer(lv)
            player = mp
            mp.attachViews(playerView, null, false, false)

            val media = Media(lv, Uri.fromFile(file))
            mp.media = media
            media.release()

            mp.setEventListener { event ->
                when (event.type) {
                    MediaPlayer.Event.LengthChanged -> {
                        val len = mp.length
                        if (len > 0L) {
                            totalDurationMs = len
                            seekBar.max = len.toInt()
                            tvDuration.text = formatTime(len)
                            val ratio = pendingSeekRatio
                            if (ratio >= 0f) {
                                pendingSeekRatio = -1f
                                mp.time = (ratio * len).toLong().coerceIn(0L, len)
                            }
                        }
                    }
                    MediaPlayer.Event.Playing -> {
                        videoReady = true
                        btnPlayPause.setImageResource(R.drawable.ic_pause)
                        startProgressLoop()
                    }
                    MediaPlayer.Event.Paused -> {
                        btnPlayPause.setImageResource(R.drawable.ic_play)
                    }
                    MediaPlayer.Event.EndReached -> {
                        btnPlayPause.setImageResource(R.drawable.ic_play)
                    }
                    MediaPlayer.Event.EncounteredError -> {
                        showError("VLC 解码失败")
                    }
                }
            }
            mp.play()

            // 时长兜底：VLC 迟迟拿不到 length 时用 MediaExtractor 探测初始化进度条
            lifecycleScope.launch(Dispatchers.IO) {
                val probe = probeDurationMs(file)
                withContext(Dispatchers.Main) {
                    if (cancelled || isDestroyed || totalDurationMs > 0L) return@withContext
                    if (probe > 0L) {
                        totalDurationMs = probe
                        seekBar.max = probe.toInt()
                        tvDuration.text = formatTime(probe)
                    } else {
                        tvDuration.text = "--:--"
                    }
                }
            }
            Toast.makeText(this, "VLC 播放中，可拖动进度条", Toast.LENGTH_SHORT).show()
        } catch (e: Exception) {
            showError("播放器初始化失败：${e.message}")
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
        releasePlayer()
        super.onDestroy()
    }
}
