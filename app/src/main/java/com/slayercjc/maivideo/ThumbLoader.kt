package com.slayercjc.maivideo

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaMetadataRetriever
import android.os.Build
import java.io.File
import java.io.FileOutputStream
import android.util.LruCache
import java.util.concurrent.Semaphore

/**
 * FTP 文件缩略图加载器：零第三方依赖，参考开源 FTP 客户端「先取本地字节再解码」思路。
 *  - 图片：直接把 FTP 前若干字节交给 BitmapFactory 解码（inSampleSize 降采样）
 *  - 视频：字节落临时文件，用系统 MediaMetadataRetriever 取第一帧（TS/MP4 均尝试）
 *  - 内存 LruCache 缓存，滚动列表不重复取流
 *  - 独立 FTP 连接（FtpRepo.fetchThumbnail），不占用列表/下载的单连接
 */
object ThumbLoader {
    private val cache = object : LruCache<String, Bitmap>(120) {
        override fun sizeOf(key: String, value: Bitmap): Int = value.byteCount / 1024
    }
    // 最多 2 个并发 FTP 缩略图连接：ES 服务端多为单连接，自研服务端连接池也有限
    private val slots = Semaphore(2)

    private val IMAGE_EXT = setOf("jpg", "jpeg", "png", "gif", "bmp", "webp", "heic")
    private val VIDEO_EXT = setOf("mp4", "mov", "avi", "mkv", "ts", "3gp", "webm", "m4v")

    fun isThumbnailable(name: String): Boolean {
        val ext = name.substringAfterLast('.').lowercase()
        return ext in IMAGE_EXT || ext in VIDEO_EXT
    }

    /** 后台取字节 + 解码，返回 Bitmap（失败返回 null）。调用方负责切回主线程设置。 */
    suspend fun load(cfg: FtpRepo.Config, file: FtpRepo.RemoteFile, cacheDir: File): Bitmap? {
        val key = "${cfg.host}:${cfg.port}:${file.path}"
        cache.get(key)?.let { return it }

        val ext = file.name.substringAfterLast('.').lowercase()
        // 视频首帧（尤其 TS）关键帧常靠后，取 4MB 提高解码成功率
        val limitBytes = if (ext in VIDEO_EXT) 4 * 1024 * 1024 else 512 * 1024
        val bytes = try {
            slots.acquire()
            try { FtpRepo.fetchThumbnail(cfg, file.path, limitBytes) } finally { slots.release() }
        } catch (_: Exception) { return null }

        val bmp = try {
            if (ext in IMAGE_EXT) {
                decodeImage(bytes)
            } else {
                // 首帧解码失败时加大字节量再拉一次（8MB），尽量取到首帧
                decodeVideo(bytes, ext, cacheDir) ?: run {
                    val more = try {
                        slots.acquire()
                        try { FtpRepo.fetchThumbnail(cfg, file.path, 8 * 1024 * 1024) }
                        finally { slots.release() }
                    } catch (_: Exception) { null }
                    if (more != null) decodeVideo(more, ext, cacheDir) else null
                }
            }
        } catch (_: Exception) { null } ?: return null

        cache.put(key, bmp)
        return bmp
    }

    private fun decodeImage(bytes: ByteArray): Bitmap? {
        val opts = BitmapFactory.Options().apply { inSampleSize = 4 }
        return BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
    }

    private fun decodeVideo(bytes: ByteArray, ext: String, cacheDir: File): Bitmap? {
        // MediaMetadataRetriever 需要真实文件路径；写到缓存临时文件
        val tmp = File(cacheDir, "thumb_${System.currentTimeMillis()}.${ext}")
        return try {
            FileOutputStream(tmp).use { it.write(bytes) }
            val r = MediaMetadataRetriever()
            try {
                r.setDataSource(tmp.absolutePath)
                // 时间点（微秒）× 解码选项 双循环穷举，尽量捞出首帧
                // TS 传输流无索引，不同 ROM 解码器对 option 支持不一，交叉尝试提高命中率
                val times = longArrayOf(
                    0L,          // 起始
                    200_000L,    // 0.2s
                    500_000L,    // 0.5s
                    1_000_000L,  // 1s
                    2_000_000L,  // 2s
                    3_000_000L   // 3s
                )
                val options = mutableListOf(
                    MediaMetadataRetriever.OPTION_CLOSEST_SYNC,
                    MediaMetadataRetriever.OPTION_CLOSEST,
                    MediaMetadataRetriever.OPTION_PREVIOUS_SYNC,
                    MediaMetadataRetriever.OPTION_NEXT_SYNC
                )
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
                    options.add(MediaMetadataRetriever.OPTION_ANY_SYNC)
                }
                // 先按 option 优先、再按时间点遍历（CLOSEST_SYNC 最接近"首帧"语义）
                for (opt in options) {
                    for (t in times) {
                        val frame = try {
                            r.getFrameAtTime(t, opt)
                        } catch (_: Exception) { null }
                        if (frame != null) return frame
                    }
                }
                // 最后再试负时间（部分解码器用 -1 表示任意帧）
                for (opt in options) {
                    val frame = try {
                        r.getFrameAtTime(-1, opt)
                    } catch (_: Exception) { null }
                    if (frame != null) return frame
                }
                null
            } finally {
                try { r.release() } catch (_: Exception) {}
            }
        } catch (_: Exception) {
            null
        } finally {
            try { tmp.delete() } catch (_: Exception) {}
        }
    }
}
