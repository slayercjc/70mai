package com.slayercjc.maivideo

import android.content.Context
import android.content.SharedPreferences
import org.apache.commons.net.ftp.FTP
import org.apache.commons.net.ftp.FTPClient
import org.apache.commons.net.ftp.FTPFile
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream

/**
 * FTP 连接与文件操作封装。
 * 后视镜上 ES 文件管理器开启的 FTP 服务：匿名登录、被动模式、老版默认端口 3721。
 */
object FtpRepo {

    /** 70迈录像常见目录（仅作参考；浏览器默认从根目录 / 开始，不再锁定此绝对路径） */
    const val SCAN_DIR = "/storage/sdcard1/DCIM/Camera"

    /** 不同 FTP 服务端暴露的路径不同，按优先级探测 */
    private val SCAN_DIR_CANDIDATES = listOf(
        SCAN_DIR,
        "/storage/sdcard0/DCIM/Camera",
        "/storage/emulated/0/DCIM/Camera",
        "/sdcard/DCIM/Camera",
        "/DCIM/Camera"
    )

    data class Config(
        val host: String,
        val port: Int = 3721,
        val user: String = "anonymous",
        val password: String = "anonymous@",
        val startDir: String = "/"
    ) : java.io.Serializable

    data class RemoteFile(
        val name: String,
        val path: String,
        val isDir: Boolean,
        val size: Long,
        val timestamp: Long,
        val isVideo: Boolean
    ) : java.io.Serializable {
        val isParent: Boolean get() = name == ".."
    }

    private val VIDEO_EXT = setOf("mp4", "mov", "avi", "mkv", "ts", "3gp", "webm", "m4v")

    @Volatile
    private var client: FTPClient? = null

    /** 记住最近一次成功配置，连接被服务端空闲断开后可自动重连 */
    @Volatile
    private var lastConfig: Config? = null

    /**
     * 是否有大文件传输（下载/上传）正在进行。
     * 后视镜 FTP 服务端性能弱、连接数有限，缩略图拉取必须给主传输让路，
     * 否则缩略图字节流会与缓冲/上传争抢带宽和 SD 卡 IO，导致两者一起变慢。
     */
    @Volatile
    var transferInProgress: Boolean = false
        private set

    private fun prefs(ctx: Context): SharedPreferences =
        ctx.getSharedPreferences("maivideo", Context.MODE_PRIVATE)

    fun loadConfig(ctx: Context): Config = with(prefs(ctx)) {
        Config(
            host = getString("host", "") ?: "",
            port = getInt("port", 3721),
            user = getString("user", "anonymous") ?: "anonymous",
            password = getString("pass", "anonymous@") ?: "anonymous@",
            // 尊重用户上次停留的目录；默认根目录 /，允许自由浏览所有目录
            startDir = getString("startDir", "/") ?: "/"
        )
    }

    fun saveConfig(ctx: Context, cfg: Config) {
        prefs(ctx).edit()
            .putString("host", cfg.host)
            .putInt("port", cfg.port)
            .putString("user", cfg.user)
            .putString("pass", cfg.password)
            .putString("startDir", cfg.startDir)
            .apply()
    }

    /**
     * 测试连接，成功返回欢迎信息/系统标识，失败抛异常。
     *
     * 注意：不要在这里先做独立的 TCP 探测。ES 老版 FTP 通常只允许一个客户端，
     * 额外探测会占掉唯一连接名额，导致紧接着的 FTP 握手被服务端立即关闭，
     * 表现为 Commons Net 的 "setSoTimeout ... null object reference"。
     * 因此直接握手，失败后短暂等待再重试一次。
     */
    @Synchronized
    fun connect(cfg: Config): String {
        disconnect()
        var lastError: Exception? = null
        for (attempt in 1..2) {
            val c = FTPClient()
            c.connectTimeout = 10000
            // defaultTimeout 会在 connect() 成功后自动应用到 socket 读超时。
            // 切勿在 connect() 前调用 c.soTimeout=... ——此时 Commons Net 的
            // 内部 socket 仍为 null，setSoTimeout 会抛 NPE（socket 为 null），
            // 且发生在 try 块之外，绕开所有错误翻译，表现为"连接建立后立即断开"。
            c.defaultTimeout = 30000
            c.controlEncoding = "UTF-8"
            // 老版 ES 的 FTP 常不响应 FEAT 命令，autodetectUTF8 会拖慢甚至卡住握手，关闭
            c.autodetectUTF8 = false
            // 手机热点/NAT 下，ES 返回的 PASV 数据地址可能与控制连接地址不一致，
            // Commons Net 默认会校验并拒绝该数据连接。关闭校验是移动网络下的标准做法。
            c.setRemoteVerificationEnabled(false)
            var loginFailed = false
            try {
                c.connect(cfg.host, cfg.port)
                val system = try { c.systemName } catch (_: Exception) { null }

                // 依次尝试几组匿名凭据：老版 ES 对 anonymous 的密码要求不一致
                val cred = listOf(
                    cfg.user to cfg.password,
                    "anonymous" to "anonymous",
                    "anonymous" to "",
                    "anonymous" to "anonymous@"
                ).distinct()
                var ok = false
                for ((u, p) in cred) {
                    ok = try { c.login(u, p) } catch (_: Exception) { false }
                    if (ok) break
                }
                if (!ok) {
                    loginFailed = true
                    throw IOException("登录失败：ES 拒绝了所有匿名凭据，请确认 FTP 服务允许匿名访问")
                }
                c.enterLocalPassiveMode()
                c.setFileType(FTP.BINARY_FILE_TYPE)
                // 登录后立刻 NOOP 一次，确认控制通道真的活着（避免"连上却是假连接"）
                if (!c.sendNoOp()) throw IOException("FTP 控制通道无响应，请重试")
                client = c
                lastConfig = cfg
                return system?.takeIf { it.isNotBlank() } ?: "FTP 连接成功"
            } catch (e: Exception) {
                lastError = e
                try { c.disconnect() } catch (_: Exception) {}
                if (loginFailed) throw e
                if (attempt == 1) {
                    try { Thread.sleep(800) } catch (_: InterruptedException) {}
                }
            }
        }
        throw IOException(friendlyConnectError(cfg, lastError))
    }

    /**
     * 把 Commons Net 的底层异常翻译成可操作的提示。
     * 失败后单独探测端口，用于区分「端口没开」和「端口开着但 FTP 握手失败」。
     */
    private fun friendlyConnectError(cfg: Config, e: Exception?): String {
        val raw = e?.message ?: e?.javaClass?.simpleName ?: "未知错误"
        return try {
            probeTcp(cfg.host, cfg.port)
            "FTP 端口 ${cfg.port} 能连通，但 FTP 握手失败（$raw）。\n" +
                "可能原因：① 该端口不是 FTP（以 ES 显示的 FTP 地址/端口为准）；" +
                "② ES 只允许一个客户端，先断开电脑或其他手机上的连接再试；" +
                "③ 后视镜 FTP 刚启动，等几秒重试；④ 后视镜系统较老，尝试重启 ES 的 FTP 服务。"
        } catch (pe: IOException) {
            pe.message ?: "连接失败：$raw"
        }
    }

    /**
     * 纯 TCP 连通性探测，失败时抛出可读的中文错误。
     * 区分：主机不可达 / 连接被拒绝（端口没开）/ 超时 / 地址格式错误。
     */
    private fun probeTcp(host: String, port: Int) {
        if (host.isBlank()) throw IOException("IP 不能为空，请先扫描或手动填写后视镜地址")
        val socket = java.net.Socket()
        try {
            socket.connect(java.net.InetSocketAddress(host, port), 6000)
        } catch (e: java.net.SocketTimeoutException) {
            throw IOException("连接超时：$host:$port 无响应。检查后视镜是否在线、是否同一网络")
        } catch (e: java.net.ConnectException) {
            throw IOException("连接被拒绝：$host:$port 没有服务监听。后视镜 FTP 未启动，或 IP/端口填错")
        } catch (e: java.net.UnknownHostException) {
            throw IOException("无法解析地址：$host，请填写 IP 数字")
        } catch (e: IOException) {
            throw IOException("网络不通：$host:$port（${e.message ?: e.javaClass.simpleName}）。确认手机与后视镜在同一 WiFi/热点")
        } finally {
            try { socket.close() } catch (_: Exception) {}
        }
    }

    @Synchronized
    fun disconnect() {
        try { client?.logout() } catch (_: Exception) {}
        try { client?.disconnect() } catch (_: Exception) {}
        client = null
    }

    /**
     * 删除服务端文件（DELE）。返回 true 表示服务端确认 250。
     * 连接被服务端断开时重连后重试一次，避免偶发失败。
     */
    @Synchronized
    fun deleteFile(path: String): Boolean {
        fun attempt(): Boolean = try {
            requireClient().deleteFile(path)
        } catch (e: Exception) {
            false
        }
        if (attempt()) return true
        disconnect()
        try { requireClient() } catch (_: Exception) {}
        return attempt()
    }

    /**
     * 连接后定位录像目录的真实 FTP 路径。
     * ES 的根目录是 /，路径为 /storage/sdcard1/DCIM/Camera；
     * 内置 FTP Server 的根目录是外部存储，路径为 /DCIM/Camera（同时已支持绝对路径别名）。
     */
    @Synchronized
    fun detectScanDir(): String {
        val c = requireClient()
        // 1) 按优先级直接切换绝对路径
        for (candidate in SCAN_DIR_CANDIDATES) {
            try {
                if (c.changeWorkingDirectory(candidate)) return candidate.trimEnd('/')
            } catch (_: Exception) {}
        }
        // 2) 兜底：从根目录逐层找名为 DCIM、Camera 的目录，适配任意路径映射
        try {
            for (dcim in findDirs(c, "/", "DCIM", 3)) {
                for (cam in findDirs(c, dcim, "Camera", 2)) {
                    return cam.trimEnd('/')
                }
            }
        } catch (_: Exception) {}
        // 3) 都找不到时返回默认路径，让 list() 给出明确的"路径不存在"提示
        return SCAN_DIR
    }

    /** 在 dir 之下（含自身）按名字查找目录，限制深度与总访问量，返回最多 limit 个 */
    private fun findDirs(c: FTPClient, dir: String, target: String, depth: Int, limit: Int = 8): List<String> {
        val out = mutableListOf<String>()
        var visited = 0
        val maxVisited = 60 // 防止目录树过大时长时间卡住
        fun walk(d: String, lv: Int) {
            if (out.size >= limit || lv > depth || visited >= maxVisited) return
            visited++
            val arr = try { c.listFiles(d) } catch (_: Exception) { null } ?: return
            for (f: FTPFile in arr) {
                if (!f.isDirectory || f.name == "." || f.name == "..") continue
                val full = join(d, f.name)
                if (f.name.equals(target, ignoreCase = true)) out += full
                if (lv < depth && visited < maxVisited) walk(full, lv + 1)
            }
        }
        walk(dir, 0)
        return out
    }

    /**
     * 确保控制连接可用；若被服务端空闲断开，用最近一次配置自动重连。
     * 这样用户在列表页停留较久后再下载，也不会因假连接失败。
     */
    @Synchronized
    private fun requireClient(): FTPClient {
        val cur = client
        if (cur != null && cur.isConnected) return cur
        val cfg = lastConfig
        if (cfg != null) {
            try {
                connect(cfg)
                return client ?: throw IOException("连接已断开，请返回重试")
            } catch (_: Exception) {}
        }
        throw IOException("连接已断开，请返回重新连接")
    }

    /** 列目录，自动在前面插入一个「返回上级」项；读取异常时自动重连重试一次 */
    @Synchronized
    fun list(path: String): List<RemoteFile> {
        var arr = try {
            requireClient().listFiles(path)
        } catch (e: Exception) {
            // 可能是连接被服务端中途断开：强制重连后再读一次
            disconnect()
            try { requireClient() } catch (_: Exception) {}
            try { requireClient().listFiles(path) } catch (_: Exception) { null }
        }
        if (arr == null) {
            // 再试一次：有的 ES 对 PASV 偶发失败，退回默认被动模式重读
            try {
                requireClient().enterLocalPassiveMode()
                arr = requireClient().listFiles(path)
            } catch (_: Exception) {}
        }
        if (arr == null) throw IOException("无法读取目录：$path（路径不存在、权限不足或连接不稳定）")

        val result = mutableListOf<RemoteFile>()
        // 不再插入「..」返回上级条目：返回上一级统一用界面左上角 ‹ 按钮，
        // 避免把该项误认成文件夹点进去后直接退回上级
        for (f: FTPFile in arr) {
            val name = f.name
            if (name == "." || name == "..") continue
            val full = join(path, name)
            val video = !f.isDirectory && name.substringAfterLast('.').lowercase() in VIDEO_EXT
            result += RemoteFile(
                name = name,
                path = full,
                isDir = f.isDirectory,
                size = if (f.isDirectory) 0 else f.size,
                timestamp = try { f.timestamp?.timeInMillis ?: 0L } catch (_: Exception) { 0L },
                isVideo = video
            )
        }
        // 目录在前（目录间仍按名称升序，方便找文件夹）；文件在后按时间降序——最新在前，
        // 与「搜视频」结果保持一致。时间相同或服务端不返回时间时，按名称降序兜底
        // （录像文件名一般带时间，降序即最新在前）。
        return result.sortedWith(
            compareByDescending<RemoteFile> { it.isDir }
                .then(Comparator { a, b ->
                    if (a.isDir) {
                        a.name.lowercase().compareTo(b.name.lowercase())
                    } else {
                        val byTime = b.timestamp.compareTo(a.timestamp)
                        if (byTime != 0) byTime else b.name.lowercase().compareTo(a.name.lowercase())
                    }
                })
        )
    }

    /**
     * 目录存在性探测（给「内部存储 / SD 卡」快捷入口用）。
     * 不能用 list() 判断：Commons Net 对不存在的路径返回空数组，而 list() 会自动插入 ".." 项，
     * 导致任何候选路径都被误判为存在。这里用 CWD 的返回码判断，失败即 550。
     */
    @Synchronized
    fun dirExists(path: String): Boolean {
        val c = try { requireClient() } catch (_: Exception) { return false }
        return try {
            c.changeWorkingDirectory(path)
        } catch (_: Exception) {
            false
        }
    }

    /** 递归收集指定目录下所有视频（默认只限录像目录，不再全盘扫描） */
    @Synchronized
    fun collectVideos(root: String = SCAN_DIR, maxDepth: Int = 12, maxCount: Int = 5000): List<RemoteFile> {
        val c = requireClient()
        val out = mutableListOf<RemoteFile>()
        val queue = ArrayDeque<Pair<String, Int>>()
        queue.add(root to 0)
        var visited = 0
        while (queue.isNotEmpty() && out.size < maxCount) {
            val (dir, depth) = queue.removeFirst()
            if (depth > maxDepth) continue
            visited++
            if (visited > 3000) break
            val arr = try { c.listFiles(dir) } catch (_: Exception) { null } ?: continue
            for (f: FTPFile in arr) {
                val name = f.name
                if (name == "." || name == "..") continue
                val full = join(dir, name)
                if (f.isDirectory) {
                    // 跳过常见的系统/隐藏目录，加快扫描
                    if (!name.startsWith(".") && name != "loss" && name != "LOST.DIR") {
                        queue.add(full to (depth + 1))
                    }
                } else if (name.substringAfterLast('.').lowercase() in VIDEO_EXT) {
                    out += RemoteFile(
                        name = name, path = full, isDir = false, size = f.size,
                        timestamp = try { f.timestamp?.timeInMillis ?: 0L } catch (_: Exception) { 0L },
                        isVideo = true
                    )
                }
            }
        }
        return out.sortedByDescending { it.timestamp }
    }

    /** 流式下载单个文件，支持断点续传（offset 为本地已有字节数） */
    @Synchronized
    fun download(
        remotePath: String,
        out: OutputStream,
        offset: Long,
        onProgress: (bytes: Long) -> Unit,
        shouldCancel: () -> Boolean
    ) {
        val c = requireClient()
        c.setFileType(FTP.BINARY_FILE_TYPE)
        c.enterLocalPassiveMode()
        if (offset > 0) c.setRestartOffset(offset)

        val input = c.retrieveFileStream(remotePath)
            ?: throw IOException("无法读取远程文件：$remotePath")
        var transferred = 0L
        val buf = ByteArray(64 * 1024)
        transferInProgress = true
        try {
            while (true) {
                if (shouldCancel()) throw InterruptedException("已取消")
                val n = input.read(buf)
                if (n <= 0) break
                out.write(buf, 0, n)
                transferred += n
                onProgress(transferred)
            }
        } finally {
            transferInProgress = false
            try { input.close() } catch (_: Exception) {}
            try { out.flush() } catch (_: Exception) {}
        }
        if (!c.completePendingCommand()) {
            throw IOException("传输未完成（服务器未确认），文件可能不完整")
        }
    }

    /**
     * 流式上传单个文件到远程路径，支持断点续传（offset>0 时用 REST 追加）。
     * 注意：STOR 前必须确保已切到二进制类型与被动模式。
     */
    @Synchronized
    fun upload(
        remotePath: String,
        input: InputStream,
        offset: Long,
        onProgress: (bytes: Long) -> Unit,
        shouldCancel: () -> Boolean
    ) {
        val c = requireClient()
        c.setFileType(FTP.BINARY_FILE_TYPE)
        c.enterLocalPassiveMode()
        // 断点续传：跳过已上传字节；服务端按 REST 以追加模式打开
        if (offset > 0) c.setRestartOffset(offset)

        val out = c.storeFileStream(remotePath)
            ?: throw IOException("无法写入远程文件：$remotePath（可能是目录不可写或连接不稳定）")
        var transferred = 0L
        val buf = ByteArray(64 * 1024)
        transferInProgress = true
        try {
            while (true) {
                if (shouldCancel()) throw InterruptedException("已取消")
                val n = input.read(buf)
                if (n <= 0) break
                out.write(buf, 0, n)
                transferred += n
                onProgress(transferred)
            }
        } finally {
            transferInProgress = false
            try { out.close() } catch (_: Exception) {}
        }
        if (!c.completePendingCommand()) {
            throw IOException("上传未完成（服务器未确认），文件可能不完整")
        }
    }

    /**
     * 抓取缩略图字节：走独立连接，绝不占用列表/下载共用的单例连接（ES 只允许单连接）。
     * 只读取前 limit 字节就主动断开，避免把几百 MB 的录像整个拉下来。
     */
    fun fetchThumbnail(cfg: Config, remotePath: String, limit: Int = 512 * 1024): ByteArray {
        // 主传输（缓冲/上传）进行中时直接让路，避免拖慢关键传输
        if (transferInProgress) throw IOException("传输进行中，缩略图稍后再取")
        val c = FTPClient()
        c.connectTimeout = 8000
        c.defaultTimeout = 12000
        c.controlEncoding = "UTF-8"
        c.autodetectUTF8 = false
        c.setRemoteVerificationEnabled(false)
        try {
            c.connect(cfg.host, cfg.port)
            val ok = try { c.login(cfg.user, cfg.password) } catch (_: Exception) { false }
            if (!ok) throw IOException("缩略图登录失败")
            c.setFileType(FTP.BINARY_FILE_TYPE)
            c.enterLocalPassiveMode()
            val input = c.retrieveFileStream(remotePath)
                ?: throw IOException("无法读取缩略图：$remotePath")
            val out = java.io.ByteArrayOutputStream()
            val buf = ByteArray(16 * 1024)
            try {
                while (out.size() < limit) {
                    // 传输开始后立即中止缩略图，把带宽让给缓冲/上传
                    if (transferInProgress) break
                    val want = minOf(buf.size, limit - out.size())
                    val n = input.read(buf, 0, want)
                    if (n <= 0) break
                    out.write(buf, 0, n)
                }
            } finally {
                try { input.close() } catch (_: Exception) {}
            }
            return out.toByteArray()
        } finally {
            // 只读取了文件前一段就关闭，传输未完成，不能发 QUIT/logout（可能卡在等 226）
            try { c.disconnect() } catch (_: Exception) {}
        }
    }

    private fun join(dir: String, name: String): String =
        if (dir == "/") "/$name" else "$dir/$name"

    private fun parentOf(path: String): String {
        val trimmed = path.trimEnd('/')
        val i = trimmed.lastIndexOf('/')
        return if (i <= 0) "/" else trimmed.substring(0, i)
    }
}
