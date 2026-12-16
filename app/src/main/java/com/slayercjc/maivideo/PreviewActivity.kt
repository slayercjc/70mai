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
import androidx.media3.common.PlaybackException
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
 *
 * 为什么用 ExoPlayer 而不是 VideoView(MediaPlayer)：
 *  - 后视镜录像多为 H.265/HEVC，系统 MediaPlayer 只走硬解，解不出画面（有声音但全黑）；
 *  - ExoPlayer 解码链路更稳，能正常渲染这类视频（实测上一版有画面）；
 *  - seek 失效的根因不是播放器引擎，而是自定义进度条的时长/进度单位不一致，
 *    本版统一用「比例换算 + 播放器真实时长」，并在拖动时暂停轮询避免回弹。
 */
class PreviewActivity : AppCompatActivity() {

    companion object {
        const val EXTRA_PATH = "path"
        const val EXTRA_NAME = "name"
        const val EXTRA_SIZE = "size"
    }

    private lateinit var playerView: PlayerView
    private var player: ExoPlayer? = null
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

    // 播放器就绪后才能 seek；未就绪时记录待跳转比例，STATE_READY 后兑现
    private var videoReady = false
    private var pendingSeekRatio = -1f
    private var seekSettleUntilMs = 0L
    private var totalDurationMs = 0L
    /** 当前正在播放的本地文件，供 seek 兜底重建使用 */
    private var currentFile: File? = null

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
        // 布局已关闭 PlayerView 默认控制器（use_controller=false），完全用下方自定义栏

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
                // 用比例换算，避开「探测时长」与播放器 timeline 时长不一致导致的错位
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

        // 点画面切换控制栏显隐
        playerView.setOnClickListener {
            val show = controlBar.visibility != View.VISIBLE
            controlBar.visibility = if (show) View.VISIBLE else View.GONE
            findViewById<View>(R.id.top_bar).visibility = if (show) View.VISIBLE else View.GONE
        }
    }

    /**
     * 按比例跳转（ratio ∈ [0,1]）。
     * 关键：seekBar 的 max 来自探测时长，播放器 timeline 时长可能不同，
     * 所以必须换算成播放器自己的时长再 seek，不能直接把 progress 当毫秒。
     *
     * 双保险：
     *  1) seekTo 立即执行，冻结轮询 800ms 避免被旧 position 覆盖；
     *  2) 400ms 后校验实际位置，若偏差过大（seekTo 被 timeline 吞掉），
     *     用 setMediaItem(mediaItem, startPositionMs) 强制重建并定位。
     */
    private fun requestSeek(ratio: Float) {
        val p = player
        val r = ratio.coerceIn(0f, 1f)
        val target = (r * totalDurationMs).toLong().coerceIn(0L, totalDurationMs)
        tvCurrent.text = formatTime(target)

        if (p == null || !videoReady || totalDurationMs <= 0L) {
            pendingSeekRatio = r
            return
        }

        // 冻结轮询，避免 seekTo 异步期间被旧位置刷回
        seekSettleUntilMs = SystemClock.elapsedRealtime() + 800L
        p.seekTo(target)

        // 兜底校验：部分转封装 MP4 的 seekTo 会被 timeline 静默吞掉
        uiHandler.postDelayed({
            val cur = player
            if (cur == null || seekingByUser) return@postDelayed
            val actual = cur.currentPosition
            if (actual >= 0L && kotlin.math.abs(actual - target) > 2000L) {
                // 重建并指定起始位置，绕开 seekMap 的问题
                currentFile?.let { f ->
                    val item = MediaItem.Builder().setUri(Uri.fromFile(f)).build()
                    cur.setMediaItem(item, target)
                    cur.prepare()
                    cur.playWhenReady = true
                    seekSettleUntilMs = SystemClock.elapsedRealtime() + 800L
                }
            }
        }, 400L)
    }

    /** 每 250ms 同步播放进度到自定义 SeekBar */
    private fun startProgressLoop() {
        stopProgressLoop()
        val r = object : Runnable {
            override fun run() {
                val p = player
                if (p != null && videoReady && !seekingByUser &&
                    SystemClock.elapsedRealtime() >= seekSettleUntilMs
                ) {
                    val pos = p.currentPosition
                    if (pos >= 0) {
                        val seekPos = if (totalDurationMs > 0L) {
                            (pos.toDouble() / totalDurationMs * seekBar.max).toInt()
                        } else {
                            pos.toInt()
                        }
                        seekBar.progress = seekPos.coerceIn(0, seekBar.max)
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

    /**
     * 缓存 key：host+port+path 的 MD5。
     * 刻意不含 size：录像文件录制中 size 会增长、FTP 列表 size 也可能有偏差，
     * 带 size 会导致缓存频繁失效、每次打开都重新下载（缓冲变慢的根因之一）。
     * 文件被同名替换的极端情况由「下载后覆盖写」兜底，不影响正确性。
     */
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
        // 不再要求 size 精确相等：录制中文件/FTP 列表 size 偏差会导致缓存反复失效
        val hitSrc = src.exists() && src.length() > 0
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
     * 播放本地文件。用 ExoPlayer：解码链路比系统 MediaPlayer 稳，
     * 能正常渲染后视镜的 H.265/HEVC 录像（MediaPlayer 会「有声音但全黑」）。
     */
    private fun playLocal(file: File) {
        loadingLayer.visibility = View.GONE
        errorLayer.visibility = View.GONE
        controlBar.visibility = View.VISIBLE
        findViewById<View>(R.id.top_bar).visibility = View.VISIBLE

        currentFile = file
        player?.release()
        stopProgressLoop()
        videoReady = false
        pendingSeekRatio = -1f
        seekSettleUntilMs = 0L
        totalDurationMs = 0L
        seekBar.progress = 0
        tvCurrent.text = "00:00"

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
                    seekBar.max = 100
                    tvDuration.text = "--:--"
                }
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
                videoReady = true
                // 播放器真实时长为准，覆盖探测值，保证比例换算一致
                val d = p.duration
                if (d > 0L && d != Long.MIN_VALUE + 1L) {
                    totalDurationMs = d
                    seekBar.max = d.toInt()
                    tvDuration.text = formatTime(d)
                } else if (totalDurationMs <= 0L) {
                    val probe = probeDurationMs(file)
                    totalDurationMs = probe.coerceAtLeast(0L)
                    if (totalDurationMs > 0L) {
                        seekBar.max = totalDurationMs.toInt()
                        tvDuration.text = formatTime(totalDurationMs)
                    }
                }

                // 兑现缓冲期间暂存的拖动
                val ratio = pendingSeekRatio
                if (ratio >= 0f && totalDurationMs > 0L) {
                    pendingSeekRatio = -1f
                    val target = (ratio * totalDurationMs).toLong()
                    seekSettleUntilMs = SystemClock.elapsedRealtime() + 800L
                    p.seekTo(target.coerceIn(0L, totalDurationMs))
                }
                startProgressLoop()
            }

            override fun onPlayerError(error: PlaybackException) {
                showError("播放器错误：${error.errorCodeName}")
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
