package com.slayercjc.maivideo

import android.content.Intent
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaMuxer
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
     * 无损转封装：TS -> MP4，只换容器不重新编码，速度取决于存储吞吐。
     * 用 MediaExtractor + MediaMuxer（系统 API，无额外依赖）。
     * 成功返回 true；任何异常返回 false，调用方回退直接播放原 TS。
     */
    private fun remuxToMp4(src: File, dst: File, onProgress: (Int) -> Unit): Boolean {
        val extractor = MediaExtractor()
        var muxer: MediaMuxer? = null
        try {
            extractor.setDataSource(src.absolutePath)
            val fmt = android.media.MediaFormat.KEY_MIME
            // 只保留系统 MP4 封装器支持的视频/音频轨；不支持的轨会被跳过
            val srcToDst = HashMap<Int, Int>()
            val formats = ArrayList<android.media.MediaFormat>()
            for (i in 0 until extractor.trackCount) {
                val format = extractor.getTrackFormat(i)
                val mime = format.getString(fmt) ?: continue
                if (mime.startsWith("video/") || mime.startsWith("audio/")) {
                    extractor.selectTrack(i)
                    srcToDst[i] = formats.size
                    formats.add(format)
                }
            }
            if (formats.isEmpty()) return false

            // 求最小时间戳：TS 的 PTS 通常不从 0 开始，直接写入会导致 MP4 开头黑屏/时长偏长
            var basePts = Long.MAX_VALUE
            while (true) {
                if (extractor.sampleTrackIndex < 0) break
                val pts = extractor.sampleTime
                if (pts >= 0 && pts < basePts) basePts = pts
                extractor.advance()
            }
            if (basePts == Long.MAX_VALUE) basePts = 0L
            extractor.seekTo(0L, MediaExtractor.SEEK_TO_CLOSEST_SYNC)

            if (dst.exists()) dst.delete()
            muxer = MediaMuxer(dst.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            for (f in formats) muxer.addTrack(f)
            muxer.start()

            val buffer: ByteBuffer = ByteBuffer.allocateDirect(512 * 1024)
            val info = MediaCodec.BufferInfo()
            val total = src.length().coerceAtLeast(1L)
            var lastPct = -1
            var written = 0L
            while (true) {
                val srcTrack = extractor.sampleTrackIndex
                if (srcTrack < 0) break
                val dstTrack = srcToDst[srcTrack]
                if (dstTrack == null) {
                    extractor.advance()
                    continue
                }
                buffer.clear()
                val size = extractor.readSampleData(buffer, 0)
                if (size < 0) break
                val pts = (extractor.sampleTime - basePts).coerceAtLeast(0L)
                info.set(0, size, pts, extractor.sampleFlags)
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

                // 流格式转封装：让进度条可拖动；失败则回退直接播放原文件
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
