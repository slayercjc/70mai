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
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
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
import java.nio.ByteBuffer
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
    // 自定义控制栏
    private lateinit var controlBar: View
    private lateinit var seekBar: SeekBar
    private lateinit var tvCurrent: TextView
    private lateinit var tvDuration: TextView
    private lateinit var btnPlayPause: ImageButton
    private lateinit var btnFullscreen: ImageButton

    private var player: ExoPlayer? = null
    private var bufferJob: Job? = null
    private var cancelled = false

    // 进度轮询：绕开 Media3 默认控制器的 duration 依赖
    private val uiHandler = Handler(Looper.getMainLooper())
    private var progressRunnable: Runnable? = null
    private var seekingByUser = false

    /**
     * 拖动时真正要跳转的目标位置（毫秒）。
     *
     * 背景：Media3 的 seekTo() 依赖播放器自己的 timeline 时长。
     * 当时长是 TIME_UNSET（TS 无固定索引、或刚 prepare 尚未 READY）时，
     * 直接 seekTo(探测时长对应的毫秒) 会被 clamp 到 0，表现为「一松手弹回 00:00」。
     * 这里把目标暂存，等 STATE_READY 拿到播放器真实时长后按比例换算再跳。
     */
    private var pendingSeekRatio = -1f
    private var seekSettleUntilMs = 0L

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
        btnPlayPause.setOnClickListener {
            val p = player ?: return@setOnClickListener
            if (p.isPlaying) p.pause() else p.play()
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
                val max = (sb?.max ?: 1).coerceAtLeast(1)
                val ratio = (sb?.progress ?: 0).toFloat() / max
                requestSeek(ratio)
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
     * 按比例跳转。SeekBar 的 max 来自探测时长，可能和播放器 timeline 时长不一致，
     * 因此必须用 ratio 换算，而不是把 progress 当毫秒直接 seekTo。
     */
    private fun requestSeek(ratio: Float) {
        val p = player
        val r = ratio.coerceIn(0f, 1f)
        // 冻结轮询 800ms：seekTo 是异步的，期间 currentPosition 还是旧值，
        // 若不冻结，UI 会在 250ms 内被刷回拖动前的位置（看起来像没跳）。
        seekSettleUntilMs = SystemClock.elapsedRealtime() + 800L
        tvCurrent.text = formatTime((r * seekBar.max).toLong())

        if (p == null) {
            pendingSeekRatio = r
            return
        }
        val duration = p.duration
        if (duration > 0L && duration != Long.MIN_VALUE + 1L) {
            pendingSeekRatio = -1f
            p.seekTo((r * duration).toLong().coerceIn(0L, duration))
        } else {
            // 时长未知：先存比例，等 STATE_READY 时再按真实时长跳转
            pendingSeekRatio = r
        }
    }

    /** 每 250ms 同步播放进度到自定义 SeekBar */
    private fun startProgressLoop() {
        stopProgressLoop()
        val r = object : Runnable {
            override fun run() {
                val p = player
                if (p != null && !seekingByUser &&
                    SystemClock.elapsedRealtime() >= seekSettleUntilMs
                ) {
                    val pos = p.currentPosition.coerceIn(0L, seekBar.max.toLong())
                    seekBar.progress = pos.toInt()
                    tvCurrent.text = formatTime(pos)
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

    /** TS/TSV 等流格式没有 moov 索引，播放器无法拖动进度；转封装成 MP4 后可正常 seek */
    private fun isStreamFormat(name: String): Boolean =
        name.substringAfterLast('.').lowercase() in setOf("ts", "tsv", "m2ts", "mts")

    /** 转封装后的 MP4 缓存文件 */
    private fun remuxedFile(): File {
        val dir = File(cacheDir, "preview")
        if (!dir.exists()) dir.mkdirs()
        return File(dir, "${cacheKey()}.mp4")
    }

    /**
     * 读取媒体真实时长（微秒）。
     * TS 分片没有 moov，MediaMetadataRetriever 常常读不到，但逐 sample 扫一遍时间戳可以拿到。
     * 用它给 ExoPlayer 注入 duration，进度条才会启用 seek。
     */
    private fun probeDurationMs(file: File): Long {
        if (!file.exists() || file.length() <= 0L) return 0L
        // MP4 有 moov 索引，MediaMetadataRetriever 可秒读时长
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
        // TS 等流格式没有 moov，扫描所有 sample 时间戳取最大值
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
     * 无损转封装：TS -> MP4，只换容器不重新编码，速度取决于存储吞吐。
     * 用 MediaExtractor + MediaMuxer（系统 API，无额外依赖）。
     *
     * 的稳定性处理：
     *  - 逐轨 addTrack：MediaMuxer 不支持的轨（如 MP3/AC3 音频）跳过，不让整个转换失败；
     *  - 时间戳强制单调递增：TS 的时间戳常有抖动/回退，MediaMuxer 严格要求递增；
     *  - 产物时长校验：转换后读不出时长视为失败，避免缓存里留下不能拖的坏 MP4。
     *
     * 成功返回 true；任何异常返回 false，调用方回退直接播放原 TS。
     */
    private fun remuxToMp4(src: File, dst: File, onProgress: (Int) -> Unit): Boolean {
        val extractor = MediaExtractor()
        var muxer: MediaMuxer? = null
        try {
            extractor.setDataSource(src.absolutePath)
            val keyMime = android.media.MediaFormat.KEY_MIME

            // 选中所有音视频轨，求最小时间戳（TS 的 PTS 通常不从 0 开始）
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

            // 逐轨 addTrack，跳过 MediaMuxer 不支持的轨；记录 src轨 -> muxer轨 映射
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
                // 强制单调递增，避免 writeSampleData 因时间戳回退抛异常
                val prev = lastPts[dstTrack] ?: -1L
                if (pts <= prev) pts = prev + 1L
                lastPts[dstTrack] = pts
                info.set(0, size, pts, extractor.sampleFlags and MediaCodec.BUFFER_FLAG_KEY_FRAME)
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

            // 产物必须能读出时长，否则视为失败，不让坏 MP4 进缓存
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
        // 命中缓存：TS 优先播已转好的 MP4；其他格式按大小校验后直接播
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
                // 确保连接可用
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

                // 流格式转封装：让进度条可拖动；失败则回退播放原文件（仍会注入时长）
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
                    // 转换成功后删掉原 TS，避免缓存占两份空间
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
     * 播放本地文件。
     * 用 probeDurationMs 扫描真实时长驱动自定义 SeekBar，完全绕开 Media3 默认控制器
     * 在 duration=UNSET 时禁用进度条的限制；拖动直接 seekTo，MP4/TS 均可跳转。
     */
    private fun playLocal(file: File) {
        loadingLayer.visibility = View.GONE
        errorLayer.visibility = View.GONE
        controlBar.visibility = View.VISIBLE
        findViewById<View>(R.id.top_bar).visibility = View.VISIBLE

        player?.release()
        stopProgressLoop()
        pendingSeekRatio = -1f
        seekSettleUntilMs = 0L
        val p = ExoPlayer.Builder(this).build()
        player = p
        playerView.player = p

        // 时长探测放 IO 线程，避免大文件扫描卡界面
        lifecycleScope.launch(Dispatchers.IO) {
            val durationMs = probeDurationMs(file)
            withContext(Dispatchers.Main) {
                if (cancelled || isDestroyed) return@withContext
                if (durationMs > 0L) {
                    seekBar.max = durationMs.toInt()
                    tvDuration.text = formatTime(durationMs)
                } else {
                    // 时长读不到时给个占位，仍允许拖动做粗略跳转
                    seekBar.max = 100
                    tvDuration.text = "--:--"
                }
                seekBar.progress = 0
                tvCurrent.text = "00:00"
                startProgressLoop()
            }
        }

        p.addListener(object : Player.Listener {
            override fun onIsPlayingChanged(isPlaying: Boolean) {
                btnPlayPause.setImageResource(
                    if (isPlaying) R.drawable.ic_pause else R.drawable.ic_play
                )
            }

            override fun onPlaybackStateChanged(playbackState: Int) {
                if (playbackState != Player.STATE_READY) return
                // 播放器时长就绪后，用真实时长同步上限，避免探测时长与 timeline 不一致
                val d = p.duration
                if (d > 0L && d != Long.MIN_VALUE + 1L) {
                    seekBar.max = d.toInt()
                    tvDuration.text = formatTime(d)
                }
                // 兑现拖动时暂存的跳转
                val ratio = pendingSeekRatio
                if (ratio >= 0f) {
                    pendingSeekRatio = -1f
                    seekSettleUntilMs = SystemClock.elapsedRealtime() + 800L
                    val known = d > 0L && d != Long.MIN_VALUE + 1L
                    val target = if (known) (ratio * d).toLong()
                                 else (ratio * seekBar.max).toLong()
                    val upper = if (known) d else seekBar.max.toLong()
                    p.seekTo(target.coerceIn(0L, upper))
                }
            }
        })
        p.setMediaItem(MediaItem.fromUri(Uri.fromFile(file)))
        p.prepare()
        p.playWhenReady = true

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
        player?.release()
        player = null
        super.onDestroy()
    }
}
