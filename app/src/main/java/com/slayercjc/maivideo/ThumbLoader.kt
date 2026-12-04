package com.slayercjc.maivideo

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaMetadataRetriever
import android.util.LruCache
import kotlinx.coroutines.CompletableDeferred
import java.io.File
import java.io.FileOutputStream
import java.security.MessageDigest
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Semaphore

/**
 * FTP 文件缩略图加载器：零第三方依赖。
 *  - 内存 LruCache（4MB，统一缩放到 160px 后缓存，可容纳数百张）
 *  - 磁盘缓存（cacheDir/thumb/ 下的 JPG，key 含 host/port/path/size，重启仍可用）
 *  - 请求去重（同一文件并发只取一次流）+ 失败记忆（本次会话不再反复重试）
 *  - 最多 2 个并发 FTP 连接，不占用列表/下载的单连接
 */
object ThumbLoader {
    private const val THUMB_SIDE = 160
    private const val MEMORY_KB = 4096

    // sizeOf 返回 KB，所以容量单位是 KB：4MB
    private val cache = object : LruCache<String, Bitmap>(MEMORY_KB) {
        override fun sizeOf(key: String, value: Bitmap): Int = value.byteCount / 1024
    }
    // 同一 key 正在加载时，后来者等待同一个结果，避免重复拉流
    private val inFlight = ConcurrentHashMap<String, CompletableDeferred<Bitmap?>>()
    // 取帧失败的路径：本次会话内不再重试，避免滑过一次就白拉 4~12MB
    private val failed = Collections.newSetFromMap(ConcurrentHashMap<String, Boolean>())
    private val slots = Semaphore(2)

    private val IMAGE_EXT = setOf("jpg", "jpeg", "png", "gif", "bmp", "webp", "heic")
    private val VIDEO_EXT = setOf("mp4", "mov", "avi", "mkv", "ts", "3gp", "webm", "m4v")

    fun isThumbnailable(name: String): Boolean {
        val ext = name.substringAfterLast('.').lowercase()
        return ext in IMAGE_EXT || ext in VIDEO_EXT
    }

    /** 后台取字节 + 解码，返回 160px 缩略图（失败返回 null）。调用方负责切回主线程设置。 */
    suspend fun load(cfg: FtpRepo.Config, file: FtpRepo.RemoteFile, cacheDir: File): Bitmap? {
        // key 带 size：同名文件被替换后不会显示旧图
        val key = "${cfg.host}:${cfg.port}:${file.path}:${file.size}"
        cache.get(key)?.let { return it }
        if (failed.contains(key)) return null

        // D: 请求去重——已有同 key 任务则等待其结果
        val existing = inFlight[key]
        if (existing != null) return existing.await()
        val mine = CompletableDeferred<Bitmap?>()
        if (inFlight.putIfAbsent(key, mine) != null) {
            return inFlight[key]!!.await()
        }

        val result = try {
            loadInternal(cfg, file, cacheDir, key)
        } catch (_: Exception) {
            null
        } finally {
            inFlight.remove(key)
        }
        if (result == null) failed.add(key)
        mine.complete(result)
        return result
    }

    private suspend fun loadInternal(
        cfg: FtpRepo.Config, file: FtpRepo.RemoteFile, cacheDir: File, key: String
    ): Bitmap? {
        // B: 磁盘缓存优先，命中直接解码，零网络
        val dir = File(cacheDir, "thumb")
        val diskFile = File(dir, "${md5(key)}.jpg")
        if (diskFile.exists()) {
            try {
                BitmapFactory.decodeFile(diskFile.absolutePath)?.let { return it }
            } catch (_: Exception) {}
        }

        val ext = file.name.substringAfterLast('.').lowercase()
        // 视频首帧（尤其 TS）关键帧常靠后，取 4MB 提高解码成功率
        val limitBytes = if (ext in VIDEO_EXT) 4 * 1024 * 1024 else 512 * 1024
        val bytes = try {
            slots.acquire()
            try { FtpRepo.fetchThumbnail(cfg, file.path, limitBytes) } finally { slots.release() }
        } catch (_: Exception) { return null }

        val raw = try {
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

        // 统一缩放：列表项只有 46dp，160px 足够清晰且内存占用降到约 1/25
        val thumb = scaleToThumb(raw)
        // 磁盘缓存（JPEG q75，一张约 4~8KB）
        try {
            if (!dir.exists()) dir.mkdirs()
            FileOutputStream(diskFile).use { thumb.compress(Bitmap.CompressFormat.JPEG, 75, it) }
        } catch (_: Exception) {}
        cache.put(key, thumb)
        return thumb
    }

    private fun decodeImage(bytes: ByteArray): Bitmap? {
        val opts = BitmapFactory.Options().apply { inSampleSize = 4 }
        return BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
    }

    private fun decodeVideo(bytes: ByteArray, ext: String, cacheDir: File): Bitmap? {
        // MediaMetadataRetriever 需要真实文件路径；写到缓存临时文件
        val tmp = File(cacheDir, "thumb_${System.currentTimeMillis()}_${(Math.random() * 1e6).toInt()}.${ext}")
        return try {
            FileOutputStream(tmp).use { it.write(bytes) }
            val r = MediaMetadataRetriever()
            try {
                r.setDataSource(tmp.absolutePath)
                // 时间点（微秒）× 解码选项 双循环穷举，尽量捞出首帧
                val times = longArrayOf(
                    0L, 200_000L, 500_000L, 1_000_000L, 2_000_000L, 3_000_000L
                )
                val options = listOf(
                    MediaMetadataRetriever.OPTION_CLOSEST_SYNC,
                    MediaMetadataRetriever.OPTION_CLOSEST,
                    MediaMetadataRetriever.OPTION_PREVIOUS_SYNC,
                    MediaMetadataRetriever.OPTION_NEXT_SYNC
                )
                for (opt in options) {
                    for (t in times) {
                        val frame = try { r.getFrameAtTime(t, opt) } catch (_: Exception) { null }
                        if (frame != null) return frame
                    }
                }
                for (opt in options) {
                    val frame = try { r.getFrameAtTime(-1, opt) } catch (_: Exception) { null }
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

    /** 等比缩放到最大边 160px；兼容 API 26+ 的 HARDWARE bitmap（无法软件绘制，先转 ARGB_8888） */
    private fun scaleToThumb(src: Bitmap): Bitmap {
        val w = src.width
        val h = src.height
        val longest = maxOf(w, h)
        if (longest <= THUMB_SIDE) return src
        val nw = maxOf(1, (w.toFloat() * THUMB_SIDE / longest).toInt())
        val nh = maxOf(1, (h.toFloat() * THUMB_SIDE / longest).toInt())
        val out = try {
            Bitmap.createScaledBitmap(src, nw, nh, true)
        } catch (_: Exception) {
            val soft = src.copy(Bitmap.Config.ARGB_8888, false)
            Bitmap.createScaledBitmap(soft, nw, nh, true)
        }
        try { if (out !== src) src.recycle() } catch (_: Exception) {}
        return out
    }

    private fun md5(s: String): String {
        val d = MessageDigest.getInstance("MD5").digest(s.toByteArray(Charsets.UTF_8))
        val sb = StringBuilder(d.size * 2)
        for (b in d) sb.append(String.format("%02x", b.toInt() and 0xff))
        return sb.toString()
    }
}
