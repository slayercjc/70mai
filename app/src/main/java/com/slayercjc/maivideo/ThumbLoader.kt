package com.slayercjc.maivideo

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaMetadataRetriever
import java.io.File
import java.io.FileOutputStream
import android.util.LruCache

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
        val bytes = try { FtpRepo.fetchThumbnail(cfg, file.path) } catch (_: Exception) { return null }

        val bmp = try {
            if (ext in IMAGE_EXT) decodeImage(bytes) else decodeVideo(bytes, ext, cacheDir)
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
        val tmp = File(cacheDir, "thumb_${System.currentTimeMillis()}_${ext}.tmp")
        return try {
            FileOutputStream(tmp).use { it.write(bytes) }
            val r = MediaMetadataRetriever()
            try {
                r.setDataSource(tmp.absolutePath)
                r.getFrameAtTime(0, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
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
