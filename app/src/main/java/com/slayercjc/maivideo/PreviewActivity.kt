package com.slayercjc.maivideo

import android.content.Intent
import android.content.pm.ActivityInfo
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaMuxer
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.View
import android.widget.Button
import android.widget.ImageButton
import android.widget.FrameLayout
import android.widget.MediaController
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import android.widget.VideoView
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.security.MessageDigest

/**
 * 视频预览：先把远程视频缓冲到应用私有缓存，再用 VideoView(MediaPlayer) 播放本地文件。
 *
 * 为什么不直接把 FTP 流交给播放器：
 *  - 老版 FTP 服务端常只允许一个连接，播放器长时间占用会导致列表缩略图/删除全部失败；
 *  - 本地文件天然支持拖动进度、暂停恢复，体验更稳定；
 *  - 缓存命中后二次打开秒开，不消耗流量。
 *
 * 为什么用 VideoView 而不是 Media3 ExoPlayer：
 *  - 后视镜录像转封装后的 MP4 缺少可被 Media3 Timeline/SeekMap 识别的同步信息，
 *    ExoPlayer 的 seekTo 会静默失效（进度条能拖但画面不动）；
 *  - MediaPlayer 对本地文件按毫秒直接 seek，不依赖 Timeline，兼容性更稳。
 */
class PreviewActivity : AppCompatActivity() {

    companion object {
        const val EXTRA_PATH = "path"
        const val EXTRA_NAME = "name"
        const val EXTRA_SIZE = "size"
    }

    private lateinit var playerView: VideoView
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

    // 播放器就绪后才能 seek；未就绪时记录待跳转位置，onPrepared 后兑现
    private var videoReady = false
    private var pendingSeekMs = -1L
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

    /** 自定义控制器：播放/暂停、拖动进度、时间显示、全屏、点击画面切换显隐 */
    private fun setupControls() {
        // 禁用 VideoView 自带控制器，完全用下方自定义栏
        playerView.setMediaController(null)

        btnPlayPause.setOnClickListener {
            if (!videoReady) return@setOnClickListener
            if (playerView.isPlaying) playerView.pause() else playerView.start()
        }

        seekBar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar?, progress: Int, fromUser: Boolean) {
                if (fromUser) tvCurrent.text = formatTime(progress.toLong())
            }

            override fun onStartTrackingTouch(sb: SeekBar?) {
                seekingByUser = true
            }

            override fun onStopTrackingTouch(sb: SeekBar?) {
                seekingByUser = false
                // SeekBar 的进度单位就是毫秒，max = 视频总时长毫秒，直接 seek
                requestSeek((sb?.progress ?: 0).toLong())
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

        // 点画面切换控制栏显隐
        playerView.setOnClickListener {
            val show = controlBar.visibility != View.VISIBLE
            controlBar.visibility = if (show) View.VISIBLE else View.GONE
            findViewById<View>(R.id.top_bar).visibility = if (show) View.VISIBLE else View.GONE
        }
    }

    /**
     * 按毫秒跳转。VideoView.seekTo(int) 直接传给 MediaPlayer，不依赖 Timeline。
     * 播放器未就绪时暂存，onPrepared 后兑现。
     */
    private fun requestSeek(targetMs: Long) {
        val max = totalDurationMs.coerceAtLeast(seekBar.max.toLong())
        val target = targetMs.coerceIn(0L, max)
        tvCurrent.text = formatTime(target)
        if (videoReady) {
            playerView.seekTo(target.toInt())
        } else {
            pendingSeekMs = target
        }
    }

    /** 每 250ms 同步播放进度到自定义 SeekBar */
    private fun startProgressLoop() {
        stopProgressLoop()
        val r = object : Runnable {
            override fun run() {
                if (videoReady && !seekingByUser) {
                    val pos = playerView.currentPosition.toLong()
                    if (pos >= 0) {
                        seekBar.progress = pos.toInt().coerceIn(0, seekBar.max)
                        tvCurrent.text = formatTime(pos)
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

    /** 缓存 key：host+port+path+size 的 MD5，避免同名文件串缓存 */
    private fun cacheKey(): String {
        val raw = "${cfg.host}|${cfg.port}|${remotePath}|${remoteSize}"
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

    /** TS/TSV 等流格式没有 moov 索引，播放器无法拖动进度；转封装成 MP4 后 MediaPlayer 可 seek */
    private fun isStreamFormat(name: String): Boolean =
        name.substringAfterLast('.').lowercase() in setOf("ts", "tsv", "m2ts", "mts")

    /** 转封装后的 MP4 缓存文件 */
    private fun remuxedFile(): File {
        val dir = File(cacheDir, "preview")
        if (!dir.exists()) dir.mkdirs()
        return File(dir, "${cacheKey()}.mp4")
    }

    /**
     * 读取媒体真实时长（毫秒）。
     * MP4 用 MediaMetadataRetriever 快读；TS 无 moov，用 MediaExtractor 扫时间戳兜底。
     * 仅用于转封装产物校验，播放时长以 MediaPlayer.getDuration() 为准。
     */
    private fun probeDurationMs(file: File): Long {
        if (!file.exists() || file.length() <= 0L) return 0L
        if (file.name.endsWith(".mp4", ignoreCase = true)) {
            val retriever = android.media.MediaMetadataRetriever()
            try {
                retriever.setDataSource(file.absolutePath)
                val ms = retriever.extractMetadata(
                    android.media.MediaMetadataRetriever.METADATA_KEY_DURATION
                )?.toLongOrNull() ?: 0L
                if (ms > 0L) return ms
            } catch (_: Exception) {
            } finally {
                try { retriever.release() } catch (_: Exception) {}
            }
        }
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
        } catch (e: Exception) {
            return 0L
        } finally {
            ex.release()
        }
    }

    /**
     * 无损转封装：TS -> MP4，只换容器不重新编码。
     *  - 逐轨 addTrack：不支持的轨（如 MP3/AC3 音频）跳过，不让整个转换失败；
     *  - PTS 减 basePts 避免开头黑屏，并强制单调递增；
     *  - 保留 BUFFER_FLAG_KEY_FRAME 标志，MediaPlayer 才能建立关键帧索引用于 seek；
     *  - 产物时长校验：读不出时长视为失败，不留坏 MP4 进缓存。
     */
    private fun remuxToMp4(src: File, dst: File, onProgress: (Int) -> Unit): Boolean {
        val extractor = MediaExtractor()
        var muxer: MediaMuxer? = null
        try {
            extractor.setDataSource(src.absolutePath)
            val keyMime = android.media.MediaFormat.KEY_MIME

            // 求最小 PTS（TS 的 PTS 通常不从 0 开始）
            var basePts = Long.MAX_VALUE
            for (i in 0 until extractor.trackCount) {
                val mime = extractor.getTrackFormat(i).getString(keyMime) ?: ""
                if (mime.startsWith("video/") || mime.startsWith("audio/")) extractor.selectTrack(i)
            }
            while (extractor.sampleTrackIndex >= 0) {
                val pts = extractor.sampleTime
                if (pts >= 0 && pts < basePts) basePts = pts
                extractor.advance()
            }
            if (basePts == Long.MAX_VALUE) basePts = 0L
            extractor.seekTo(0L, MediaExtractor.SEEK_TO_CLOSEST_SYNC)

            if (dst.exists()) dst.delete()
            muxer = MediaMuxer(dst.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)

            val srcToDst = HashMap<Int, Int>()
            val lastPts = HashMap<Int, Long>()
            for (i in 0 until extractor.trackCount) {
                val format = extractor.getTrackFormat(i)
                val mime = format.getString(keyMime) ?: continue
                if (!mime.startsWith("video/") && !mime.startsWith("audio/")) continue
                try {
                    val dstIdx = muxer.addTrack(format)
                    srcToDst[i] = dstIdx
                    lastPts[dstIdx] = -1L
                } catch (e: Exception) {
                    try { extractor.unselectTrack(i) } catch (_: Exception) {}
                }
            }
            if (srcToDst.isEmpty()) return false
            muxer.start()

            val buffer: ByteBuffer = ByteBuffer.allocateDirect(512 * 1024)
            val info = MediaCodec.BufferInfo()
            val total = src.length().coerceAtLeast(1L)
            var lastPct = -1
            var written = 0L
            while (extractor.sampleTrackIndex >= 0) {
                val srcTrack = extractor.sampleTrackIndex
                val dstTrack = srcToDst[srcTrack]
                if (dstTrack == null) {
                    extractor.advance()
                    continue
                }
                buffer.clear()
                val size = extractor.readSampleData(buffer, 0)
                if (size < 0) break
                var pts = (extractor.sampleTime - basePts).coerceAtLeast(0L)
                val prev = lastPts[dstTrack] ?: -1L
                if (pts <= prev) pts = prev + 1L
                lastPts[dstTrack] = pts
                // 保留关键帧标志，MediaPlayer 才能建立 seek 索引
                val flags = extractor.sampleFlags and MediaCodec.BUFFER_FLAG_KEY_FRAME
                info.set(0, size, pts, flags)
                muxer.writeSampleData(dstTrack, buffer, info)
                written += size
                extractor.advance()
                val pct = (written * 100 / total).toInt().coerceIn(0, 100)
                if (pct != lastPct) {
                    lastPct = pct
                    onProgress(pct)
                }
            }
            muxer.stop()

            if (probeDurationMs(dst) <= 0L) {
                if (dst.exists()) dst.delete()
                return false
            }
            return dst.length() > 0
        } catch (e: Exception) {
            if (dst.exists()) dst.delete()
            return false
        } finally {
            try { muxer?.release() } catch (_: Exception) {}
            extractor.release()
        }
    }

    private fun startBuffer(force: Boolean) {
        cancelled = false
        errorLayer.visibility = View.GONE
        loadingLayer.visibility = View.VISIBLE
        tvLoading.text = "正在缓冲视频…"
        tvLoadingSub.text = "正在从后视镜读取，请稍候"

        val src = cacheFile()
        val mp4 = remuxedFile()
        val needRemux = isStreamFormat(src.name)
        val hitMp4 = needRemux && mp4.exists() && mp4.length() > 0
        val hitSrc = src.exists() && src.length() > 0 &&
            (remoteSize <= 0 || src.length() == remoteSize)
        if (!force && (hitMp4 || (!needRemux && hitSrc))) {
            playLocal(if (hitMp4) mp4 else src)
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

                val toPlay: File = if (needRemux) {
                    withContext(Dispatchers.Main) {
                        tvLoading.text = "正在转换格式…"
                        tvLoadingSub.text = "转换为可拖动进度，请稍候"
                    }
                    val ok = remuxToMp4(src, mp4) { pct ->
                        lifecycleScope.launch(Dispatchers.Main) {
                            tvLoading.text = "正在转换格式… $pct%"
                        }
                    }
                    if (ok && mp4.length() > 0) {
                        try { src.delete() } catch (_: Exception) {}
                        mp4
                    } else src
                } else src

                withContext(Dispatchers.Main) {
                    if (!cancelled && toPlay.length() > 0) playLocal(toPlay)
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

    /**
     * 播放本地文件。VideoView(MediaPlayer) 直接对本地文件按毫秒 seek，
     * 时长用 getDuration()，不依赖 Media3 Timeline，根治「能拖条但不前进」。
     */
    private fun playLocal(file: File) {
        loadingLayer.visibility = View.GONE
        errorLayer.visibility = View.GONE
        controlBar.visibility = View.VISIBLE
        findViewById<View>(R.id.top_bar).visibility = View.VISIBLE

        stopProgressLoop()
        videoReady = false
        pendingSeekMs = -1L
        totalDurationMs = 0L
        seekBar.progress = 0
        tvCurrent.text = "00:00"

        playerView.setOnPreparedListener { mp ->
            videoReady = true
            totalDurationMs = mp.duration.toLong().coerceAtLeast(0L)
            if (totalDurationMs > 0L) {
                seekBar.max = totalDurationMs.toInt()
                tvDuration.text = formatTime(totalDurationMs)
            } else {
                // 时长读不到时用探测值兜底，至少允许粗略拖动
                val probe = probeDurationMs(file)
                if (probe > 0L) {
                    totalDurationMs = probe
                    seekBar.max = probe.toInt()
                    tvDuration.text = formatTime(probe)
                } else {
                    seekBar.max = 100
                    tvDuration.text = "--:--"
                }
            }
            // 兑现缓冲期间暂存的跳转
            val pending = pendingSeekMs
            if (pending >= 0L) {
                pendingSeekMs = -1L
                playerView.seekTo(pending.coerceIn(0L, totalDurationMs).toInt())
            }
            mp.start()
            btnPlayPause.setImageResource(R.drawable.ic_pause)
            startProgressLoop()
        }

        playerView.setOnCompletionListener {
            btnPlayPause.setImageResource(R.drawable.ic_play)
        }

        playerView.setOnErrorListener { _, what, extra ->
            showError("播放器错误($what/$extra)")
            true
        }

        playerView.setVideoURI(Uri.fromFile(file))
        playerView.requestFocus()

        val optimized = file.name.endsWith(".mp4", ignoreCase = true)
        Toast.makeText(
            this,
            if (optimized) "已优化，进度条可拖动" else "可拖动进度条跳转",
            Toast.LENGTH_SHORT
        ).show()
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
        stopProgressLoop()
        playerView.stopPlayback()
        super.onDestroy()
    }
}
