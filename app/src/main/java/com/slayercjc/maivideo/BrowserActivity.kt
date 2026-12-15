package com.slayercjc.maivideo

import android.app.AlertDialog
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.VelocityTracker
import android.view.View
import android.view.ViewGroup
import android.widget.BaseAdapter
import android.widget.Button
import android.widget.CheckBox
import android.widget.ImageView
import android.widget.ListView
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class BrowserActivity : AppCompatActivity() {

    private lateinit var listView: ListView
    private lateinit var tvPath: TextView
    private lateinit var tvCount: TextView
    private lateinit var tvDownloadStatus: TextView
    private lateinit var btnDownload: Button
    private lateinit var adapter: FileAdapter

    /** 列表是否正在滚动：滚动中暂停缩略图请求，停下后统一加载可见项 */
    private var listIsScrolling = false

    private var currentPath = "/"
    /** 是否处于「搜视频（递归）」视图：返回时先退回普通目录浏览，而不是直接退出页面 */
    private var videoSearchMode = false
    private val items = mutableListOf<FtpRepo.RemoteFile>()
    private val selected = linkedMapOf<String, FtpRepo.RemoteFile>()
    private val cfg by lazy { FtpRepo.loadConfig(this) }

    /** 选择模式：长按文件/视频后开启，此时才显示复选框与全选按钮 */
    private var selectionMode = false
    private lateinit var btnSelectAll: Button
    private lateinit var rowNormalActions: View
    private lateinit var rowSelectionActions: View
    private val longPressHandler = android.os.Handler(android.os.Looper.getMainLooper())
    /** 当前左滑展开的项（path），保证同时只有一项露出操作按钮 */
    private var swipedPath: String? = null

    /** 探测到的实际存储入口；为 null 表示服务端上不存在，对应按钮不显示 */
    private var internalPath: String? = null
    private var sdcardPath: String? = null

    /** 下载进度弹窗：任何关闭方式（×/返回键/取消按钮）都视为取消下载 */
    private var downloadDialog: AlertDialog? = null
    private var downloadDialogView: View? = null
    private var isDownloading = false

    private val progressReceiver = object : BroadcastReceiver() {
        override fun onReceive(ctx: Context, intent: Intent) {
            val done = intent.getIntExtra(DownloadService.EXTRA_DONE, 0)
            val total = intent.getIntExtra(DownloadService.EXTRA_TOTAL, 0)
            val name = intent.getStringExtra(DownloadService.EXTRA_NAME) ?: ""
            val error = intent.getStringExtra(DownloadService.EXTRA_ERROR)
            val percent = intent.getIntExtra(DownloadService.EXTRA_PERCENT, 0)
            val bytes = intent.getLongExtra(DownloadService.EXTRA_BYTES, 0L)
            val totalBytes = intent.getLongExtra(DownloadService.EXTRA_TOTAL_BYTES, 0L)
            val finished = intent.getBooleanExtra(DownloadService.EXTRA_FINISHED, false)
            if (error != null) {
                tvDownloadStatus.text = "⚠ 错误：$error"
            }
            if (total > 0) {
                tvDownloadStatus.text =
                    "进度：$done/$total  ·  $name"
            } else {
                tvDownloadStatus.text = name
            }
            if (finished) {
                // 完成或连接失败：关弹窗、恢复按钮
                dismissDownloadDialog()
                isDownloading = false
                updateDownloadButton()
            } else if (isDownloading) {
                updateDownloadDialog(done, total, name, percent, bytes, totalBytes)
            }
        }
    }

    /** 上传进度弹窗：任何关闭方式（×/返回键/取消按钮）都视为取消上传 */
    private var uploadDialog: AlertDialog? = null
    private var uploadDialogView: View? = null
    private var isUploading = false

    /** 上传进度独立显示，避免和下载进度串台 */
    private val uploadReceiver = object : BroadcastReceiver() {
        override fun onReceive(ctx: Context, intent: Intent) {
            val done = intent.getIntExtra(UploadService.EXTRA_DONE, 0)
            val total = intent.getIntExtra(UploadService.EXTRA_TOTAL, 0)
            val name = intent.getStringExtra(UploadService.EXTRA_NAME) ?: ""
            val error = intent.getStringExtra(UploadService.EXTRA_ERROR)
            val percent = intent.getIntExtra(UploadService.EXTRA_PERCENT, 0)
            val bytes = intent.getLongExtra(UploadService.EXTRA_BYTES, 0L)
            val totalBytes = intent.getLongExtra(UploadService.EXTRA_TOTAL_BYTES, 0L)
            val finished = intent.getBooleanExtra(UploadService.EXTRA_FINISHED, false)
            if (error != null) {
                tvDownloadStatus.text = "⚠ 上传错误：$error"
            }
            tvDownloadStatus.text = if (finished) {
                name
            } else if (total > 0) {
                "上传 $done/$total  ·  $name"
            } else {
                name
            }
            if (finished) {
                dismissUploadDialog()
                isUploading = false
                // 上传完成后自动刷新当前目录，立即看到新文件
                if (error == null) loadDir(currentPath)
            } else if (isUploading) {
                updateUploadDialog(done, total, name, percent, bytes, totalBytes)
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_browser)

        listView = findViewById(R.id.list_view)
        tvPath = findViewById(R.id.tv_path)
        tvCount = findViewById(R.id.tv_count)
        tvDownloadStatus = findViewById(R.id.tv_download_status)
        btnDownload = findViewById(R.id.btn_download)
        btnSelectAll = findViewById(R.id.btn_select_all)
        rowNormalActions = findViewById(R.id.row_normal_actions)
        rowSelectionActions = findViewById(R.id.row_selection_actions)
        adapter = FileAdapter()
        listView.adapter = adapter
        // C: 滚动中暂停缩略图请求，停下后只加载当前可见项，避免快速划过触发几十次取流
        listView.setOnScrollListener(object : android.widget.AbsListView.OnScrollListener {
            override fun onScrollStateChanged(view: android.widget.AbsListView?, scrollState: Int) {
                listIsScrolling = scrollState != android.widget.AbsListView.OnScrollListener.SCROLL_STATE_IDLE
                if (!listIsScrolling) {
                    adapter.notifyDataSetChanged() // 停下后重新 bind 可见项，触发缩略图加载
                }
            }
            override fun onScroll(
                view: android.widget.AbsListView?, first: Int, visible: Int, total: Int
            ) {}
        })

        // 从 FTP 根目录开始，可自由浏览所有目录
        loadDir("/")

        findViewById<View>(R.id.btn_up).setOnClickListener { navigateBack() }
        val btnInternal = findViewById<View>(R.id.btn_internal)
        val btnSdcard = findViewById<View>(R.id.btn_sdcard)
        // 与 ES 一致：先隐藏，探测到真实存在的存储卷才显示
        btnInternal.visibility = View.GONE
        btnSdcard.visibility = View.GONE
        btnInternal.setOnClickListener { jumpToStorage(internalPath, "内部存储") }
        btnSdcard.setOnClickListener { jumpToStorage(sdcardPath, "SD 卡") }
        detectStorages(btnInternal, btnSdcard)
        findViewById<View>(R.id.btn_all_videos).setOnClickListener { loadVideosOnly() }
        btnSelectAll.setOnClickListener {
            val files = items.filter { isDownloadable(it) }
            val allSelected = files.isNotEmpty() && files.all { selected.containsKey(it.path) }
            selected.clear()
            if (!allSelected) files.forEach { selected[it.path] = it }
            tvDownloadStatus.text = if (allSelected) "已取消全选" else "已选中 ${selected.size} 个文件"
            if (allSelected) exitSelectionMode() else adapter.notifyDataSetChanged()
            updateDownloadButton()
        }
        btnDownload.setOnClickListener { startDownload() }
        findViewById<View>(R.id.btn_upload).setOnClickListener { pickFilesToUpload() }
        findViewById<View>(R.id.btn_cancel_selection).setOnClickListener { exitSelectionMode() }
        findViewById<View>(R.id.btn_delete_selected).setOnClickListener { confirmDeleteSelected() }
    }

    /** 调用系统文件选择器，选中的文件上传到当前目录 */
    private fun pickFilesToUpload() {
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "*/*"
            putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            addFlags(Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION)
        }
        try {
            startActivityForResult(intent, REQ_PICK_UPLOAD)
        } catch (e: Exception) {
            toast("无法打开文件选择器：${e.message}")
        }
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != REQ_PICK_UPLOAD || resultCode != RESULT_OK || data == null) return
        val uris = mutableListOf<Uri>()
        data.clipData?.let { clip ->
            for (i in 0 until clip.itemCount) uris.add(clip.getItemAt(i).uri)
        } ?: data.data?.let { uris.add(it) }
        if (uris.isEmpty()) {
            toast("没有选中文件")
            return
        }
        // 持久化读取权限，避免 Service 异步读取时授权过期
        for (uri in uris) {
            try {
                contentResolver.takePersistableUriPermission(
                    uri, Intent.FLAG_GRANT_READ_URI_PERMISSION
                )
            } catch (_: Exception) {}
        }
        val intent = Intent(this, UploadService::class.java).apply {
            action = UploadService.ACTION_UPLOAD
            putParcelableArrayListExtra(UploadService.EXTRA_URIS, ArrayList(uris))
            putExtra(UploadService.EXTRA_REMOTE_DIR, currentPath)
            putExtra(UploadService.EXTRA_HOST, cfg.host)
            putExtra(UploadService.EXTRA_PORT, cfg.port)
            putExtra(UploadService.EXTRA_USER, cfg.user)
            putExtra(UploadService.EXTRA_PASS, cfg.password)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            startForegroundService(intent)
        } else {
            startService(intent)
        }
        isUploading = true
        tvDownloadStatus.text = "上传已开始，可在此弹窗查看进度；切到后台后看通知栏"
        showUploadDialog(uris.size)
    }

    /**
     * ES 式存储探测：进入页面时先看 FTP 根目录实际挂载了哪些卷，
     * 只有真实存在的存储才显示对应快捷按钮；探测结果缓存，点击直接跳转。
     */
    private fun detectStorages(btnInternal: View, btnSdcard: View) {
        lifecycleScope.launch(Dispatchers.IO) {
            // 自研服务端根目录 = /storage，列出的就是真实挂载卷；ES 等后端也能列出卷名
            val rootDirs = try {
                FtpRepo.list("/").filter { it.isDir && !it.isParent }
            } catch (_: Exception) {
                emptyList()
            }

            // 根目录命中优先（最贴近 ES 的「按挂载卷显示」），否则用候选路径兜底
            // 直接用远端返回的原始 path，避免卷名大小写转换后在 Linux 上失配
            val sdNames = setOf("sdcard1", "sdcard2", "ext_sd", "extsd", "external_sd")
            val sd = rootDirs.firstOrNull { it.name.lowercase() in sdNames }?.path
                ?: SD_CANDIDATES.firstOrNull { FtpRepo.dirExists(it) }
            val int = rootDirs.firstOrNull { it.name.equals("emulated", true) }
                ?.let { "${it.path.trimEnd('/')}/0" }
                ?: INTERNAL_CANDIDATES.firstOrNull { FtpRepo.dirExists(it) }

            withUi {
                if (int != null) {
                    internalPath = int
                    btnInternal.visibility = View.VISIBLE
                }
                if (sd != null) {
                    sdcardPath = sd
                    btnSdcard.visibility = View.VISIBLE
                }
            }
        }
    }

    /** 点击已探测到的存储入口：直接跳转，不再重复逐个试探 */
    private fun jumpToStorage(path: String?, label: String) {
        if (path == null) {
            toast("未检测到$label")
            return
        }
        loadDir(path)
    }

    companion object {
        private const val REQ_PICK_UPLOAD = 2001
        // 注意 /sdcard0 是内部存储别名，不能当 SD 卡候选，否则无卡时也会误判
        private val SD_CANDIDATES = listOf(
            "/sdcard1", "/storage/sdcard1", "/ext_sd", "/storage/ext_sd", "/sdcard2"
        )
        private val INTERNAL_CANDIDATES = listOf(
            "/emulated/0", "/sdcard", "/storage/emulated/0"
        )
    }

    override fun onStart() {
        super.onStart()
        val filter = IntentFilter(DownloadService.BROADCAST_PROGRESS)
        val upFilter = IntentFilter(UploadService.BROADCAST_PROGRESS)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(progressReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
            registerReceiver(uploadReceiver, upFilter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            registerReceiver(progressReceiver, filter)
            registerReceiver(uploadReceiver, upFilter)
        }
    }

    override fun onStop() {
        try { unregisterReceiver(progressReceiver) } catch (_: Exception) {}
        try { unregisterReceiver(uploadReceiver) } catch (_: Exception) {}
        super.onStop()
    }

    /** 读取任意目录：从根 / 开始，不再限定绝对路径 */
    private fun loadDir(path: String) {
        tvDownloadStatus.text = "正在读取 $path …"
        lifecycleScope.launch(Dispatchers.IO) {
            try {
                val list = FtpRepo.list(path)
                withUi {
                    currentPath = path
                    videoSearchMode = false
                    items.clear()
                    items.addAll(list)
                    exitSelectionMode(notify = false) // 换目录重置选择模式与勾选，避免误下
                    tvPath.text = path
                    tvCount.text = "${items.count { it.isVideo }} 个视频"
                    adapter.notifyDataSetChanged()
                    tvDownloadStatus.text = if (items.isEmpty()) "此目录为空" else "长按文件进入选择模式，点文件夹进入"
                    updateDownloadButton()
                }
            } catch (e: Exception) {
                withUi { tvDownloadStatus.text = "读取失败：${e.message}" }
            }
        }
    }

    /** 递归扫描当前目录（含子目录）里的所有视频 */
    private fun loadVideosOnly() {
        val root = currentPath
        tvDownloadStatus.text = "正在扫描 $root 及其子目录中的视频 …"
        lifecycleScope.launch(Dispatchers.IO) {
            try {
                val list = FtpRepo.collectVideos(root, maxDepth = 6)
                withUi {
                    videoSearchMode = true
                    items.clear()
                    items.addAll(list)
                    exitSelectionMode(notify = false)
                    tvPath.text = "$root （含子目录）"
                    tvCount.text = "共 ${list.size} 个视频"
                    adapter.notifyDataSetChanged()
                    tvDownloadStatus.text =
                        if (list.isEmpty()) "当前文件夹及其子文件夹没找到视频（TS/MP4 等）"
                        else "已列出当前文件夹及其子文件夹的 ${list.size} 个视频，长按可勾选下载"
                    updateDownloadButton()
                }
            } catch (e: Exception) {
                withUi { tvDownloadStatus.text = "扫描失败：${e.message}" }
            }
        }
    }

    private fun startDownload() {
        if (selected.isEmpty()) {
            toast("请先勾选视频")
            return
        }
        val chosen = selected.values.toList()
        val intent = Intent(this, DownloadService::class.java).apply {
            action = DownloadService.ACTION_DOWNLOAD
            putStringArrayListExtra(
                DownloadService.EXTRA_PATHS,
                ArrayList(chosen.map { it.path })
            )
            putExtra(DownloadService.EXTRA_SIZES, LongArray(chosen.size) { chosen[it].size })
            putExtra(DownloadService.EXTRA_HOST, cfg.host)
            putExtra(DownloadService.EXTRA_PORT, cfg.port)
            putExtra(DownloadService.EXTRA_USER, cfg.user)
            putExtra(DownloadService.EXTRA_PASS, cfg.password)
            putExtra(DownloadService.EXTRA_SUBDIR, "70迈录像")
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            startForegroundService(intent)
        } else {
            startService(intent)
        }
        isDownloading = true
        btnDownload.isEnabled = false
        btnDownload.text = "下载中…"
        tvDownloadStatus.text = "下载已开始，可在此弹窗查看进度；切到后台后看通知栏"
        showDownloadDialog(chosen.size)
        exitSelectionMode(notify = true) // 下载启动后退出选择模式，复选框收起
    }

    /** 显示下载进度弹窗；× / 返回键 / 取消按钮均走 cancelDownload */
    private fun showDownloadDialog(total: Int) {
        val view = layoutInflater.inflate(R.layout.dialog_download, null)
        view.findViewById<View>(R.id.btn_dlg_close).setOnClickListener { cancelDownload() }
        view.findViewById<View>(R.id.btn_dlg_cancel).setOnClickListener { cancelDownload() }
        val dlg = AlertDialog.Builder(this)
            .setView(view)
            .setCancelable(false) // 返回键/点外部统一在 onBackPressed 处理，确保一定发取消广播
            .create()
        dlg.setOnShowListener {
            updateDownloadDialog(0, total, "准备下载…", 0, 0L, 0L)
        }
        downloadDialog = dlg
        downloadDialogView = view
        dlg.show()
        // 去掉 AlertDialog 默认白色直角 window 背景，只保留卡片圆角，避免“方块套圆角”双层边缘
        dlg.window?.setBackgroundDrawableResource(android.R.color.transparent)
    }

    private fun updateDownloadDialog(
        done: Int, total: Int, name: String, percent: Int, bytes: Long, totalBytes: Long
    ) {
        val v = downloadDialogView ?: return
        v.findViewById<TextView>(R.id.tv_dlg_count)?.text =
            "第 ${done + 1} / ${total} 个文件"
        v.findViewById<TextView>(R.id.tv_dlg_name)?.text = name
        v.findViewById<TextView>(R.id.tv_dlg_percent)?.text = "$percent%"
        v.findViewById<ProgressBar>(R.id.pb_dlg)?.progress = percent.coerceIn(0, 100)
        val bytesText = if (totalBytes > 0) {
            "${formatSize(bytes)} / ${formatSize(totalBytes)}"
        } else if (bytes > 0) {
            "已传 ${formatSize(bytes)}  ·  总大小未知"
        } else {
            "已传 0  ·  总大小未知"
        }
        v.findViewById<TextView>(R.id.tv_dlg_bytes)?.text = bytesText
    }

    /** 任何取消入口：发 ACTION_CANCEL 中断传输，关弹窗，恢复按钮 */
    private fun cancelDownload() {
        val intent = Intent(this, DownloadService::class.java).apply {
            action = DownloadService.ACTION_CANCEL
        }
        startService(intent)
        dismissDownloadDialog()
        isDownloading = false
        updateDownloadButton()
        tvDownloadStatus.text = "下载已取消（已下完的文件保留，当前文件丢弃可续传）"
    }

    private fun dismissDownloadDialog() {
        try { downloadDialog?.dismiss() } catch (_: Exception) {}
        downloadDialog = null
        downloadDialogView = null
    }

    /** 显示上传进度弹窗；× / 返回键 / 取消按钮均走 cancelUpload */
    private fun showUploadDialog(total: Int) {
        val view = layoutInflater.inflate(R.layout.dialog_upload, null)
        view.findViewById<View>(R.id.btn_dlg_close).setOnClickListener { cancelUpload() }
        view.findViewById<View>(R.id.btn_dlg_cancel).setOnClickListener { cancelUpload() }
        val dlg = AlertDialog.Builder(this)
            .setView(view)
            .setCancelable(false) // 返回键统一在 onBackPressed 处理，确保一定发取消广播
            .create()
        dlg.setOnShowListener {
            updateUploadDialog(0, total, "准备上传…", 0, 0L, 0L)
        }
        uploadDialog = dlg
        uploadDialogView = view
        dlg.show()
        // 去掉 AlertDialog 默认白色直角 window 背景，只保留卡片圆角
        dlg.window?.setBackgroundDrawableResource(android.R.color.transparent)
    }

    private fun updateUploadDialog(
        done: Int, total: Int, name: String, percent: Int, bytes: Long, totalBytes: Long
    ) {
        val v = uploadDialogView ?: return
        v.findViewById<TextView>(R.id.tv_dlg_count)?.text =
            "第 ${done + 1} / ${total} 个文件"
        v.findViewById<TextView>(R.id.tv_dlg_name)?.text = name
        v.findViewById<TextView>(R.id.tv_dlg_percent)?.text = "$percent%"
        v.findViewById<ProgressBar>(R.id.pb_dlg)?.progress = percent.coerceIn(0, 100)
        val bytesText = if (totalBytes > 0) {
            "${formatSize(bytes)} / ${formatSize(totalBytes)}"
        } else if (bytes > 0) {
            "已传 ${formatSize(bytes)}  ·  总大小未知"
        } else {
            "已传 0  ·  总大小未知"
        }
        v.findViewById<TextView>(R.id.tv_dlg_bytes)?.text = bytesText
    }

    /** 任何取消入口：发 ACTION_CANCEL 中断上传，关弹窗 */
    private fun cancelUpload() {
        val intent = Intent(this, UploadService::class.java).apply {
            action = UploadService.ACTION_CANCEL
        }
        startService(intent)
        dismissUploadDialog()
        isUploading = false
        tvDownloadStatus.text = "上传已取消（当前文件丢弃，未完成的文件需重新上传）"
    }

    private fun dismissUploadDialog() {
        try { uploadDialog?.dismiss() } catch (_: Exception) {}
        uploadDialog = null
        uploadDialogView = null
    }

    /**
     * 返回逻辑：手势返回与左上角 ‹ 按钮共用，按优先级逐步回退，不再一步退回连接页。
     * 上传/下载中 → 取消；选择/左滑态 → 退出选择；搜视频结果 → 退回普通目录浏览；
     * 非根目录 → 返回上级；根目录 → 才退出到连接页。
     */
    private fun navigateBack() {
        if (isUploading && uploadDialog?.isShowing == true) {
            cancelUpload()
            return
        }
        if (isDownloading && downloadDialog?.isShowing == true) {
            cancelDownload()
            return
        }
        if (swipedPath != null || selectionMode) {
            exitSelectionMode()
            return
        }
        if (videoSearchMode) {
            loadDir(currentPath)
            return
        }
        if (currentPath == "/") {
            toast("已经在根目录了，按返回键退出")
            return
        }
        loadDir(parentOf(currentPath))
    }

    override fun onBackPressed() {
        // 根目录时仍允许系统返回退出页面，避免卡在浏览页出不去
        if (currentPath == "/" && !selectionMode && swipedPath == null && !videoSearchMode &&
            !(isUploading && uploadDialog?.isShowing == true) &&
            !(isDownloading && downloadDialog?.isShowing == true)
        ) {
            super.onBackPressed()
            return
        }
        navigateBack()
    }

    override fun onDestroy() {
        dismissDownloadDialog()
        dismissUploadDialog()
        super.onDestroy()
    }

    private fun updateDownloadButton() {
        if (isDownloading) return
        val n = selected.size
        btnDownload.isEnabled = n > 0
        btnDownload.text = if (n > 0) "下载选中 ($n)" else "选择文件后下载"
    }

    private fun parentOf(path: String): String {
        val t = path.trimEnd('/')
        val i = t.lastIndexOf('/')
        return if (i <= 0) "/" else t.substring(0, i)
    }

    /** 所有真实文件都可下载（含 TS/普通文件），仅排除目录与「返回上级」项 */
    private fun isDownloadable(file: FtpRepo.RemoteFile): Boolean =
        !file.isDir && !file.isParent && file.path != ".."

    /** 长按文件/视频进入选择模式：此时才显示复选框与批量操作栏 */
    private fun enterSelectionMode(file: FtpRepo.RemoteFile) {
        if (!isDownloadable(file)) return
        if (!selectionMode) {
            selectionMode = true
            rowNormalActions.visibility = View.GONE
            rowSelectionActions.visibility = View.VISIBLE
            findViewById<View>(R.id.btn_delete_selected).visibility = View.VISIBLE
            tvDownloadStatus.text = "选择模式：点文件勾选，可批量下载或删除"
        }
        selected[file.path] = file
        adapter.notifyDataSetChanged()
        updateDownloadButton()
    }

    /** 退出选择模式：清空勾选、恢复普通操作栏 */
    private fun exitSelectionMode(notify: Boolean = true) {
        selectionMode = false
        selected.clear()
        swipedPath = null
        rowNormalActions.visibility = View.VISIBLE
        rowSelectionActions.visibility = View.GONE
        findViewById<View>(R.id.btn_delete_selected).visibility = View.GONE
        if (notify) adapter.notifyDataSetChanged()
        updateDownloadButton()
    }

    private fun withUi(block: () -> Unit) = runOnUiThread(block)

    private fun toast(msg: String) = Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()

    private inner class FileAdapter : BaseAdapter() {
        private val inflater = LayoutInflater.from(this@BrowserActivity)
        private val touchSlop = android.view.ViewConfiguration.get(this@BrowserActivity).scaledTouchSlop
        /** 胶囊按钮 132dp + 右侧 10dp 边距 */
        private val actionsWidth = (142 * resources.displayMetrics.density).toInt()
        /** 吸附阈值：从 71dp 降到 28dp，滑一点即可展开 */
        private val snapThreshold = (28 * resources.displayMetrics.density).toInt()
        /** 快速轻扫阈值：超过该速度直接按手势方向吸附 */
        private val flingVelocity = 260f

        override fun getCount(): Int = items.size
        override fun getItem(position: Int): FtpRepo.RemoteFile = items[position]
        override fun getItemId(position: Int): Long = position.toLong()

        override fun getView(position: Int, convertView: View?, parent: ViewGroup?): View {
            val view = convertView ?: inflater.inflate(R.layout.item_file, parent, false)
            val file = items[position]
            val front = view.findViewById<View>(R.id.swipe_front)
            val cb = view.findViewById<CheckBox>(R.id.cb_select)
            val icon = view.findViewById<TextView>(R.id.tv_icon)
            val thumb = view.findViewById<ImageView>(R.id.iv_thumb)
            val name = view.findViewById<TextView>(R.id.tv_name)
            val meta = view.findViewById<TextView>(R.id.tv_meta)
            val chevron = view.findViewById<TextView>(R.id.tv_chevron)

            val selectable = isDownloadable(file)
            // 复选框只在选择模式且该项可选时显示
            cb.visibility = if (selectionMode && selectable) View.VISIBLE else View.GONE
            cb.isChecked = selected.containsKey(file.path)
            // 文件夹显示进入箭头；选择模式下收起，避免和复选框抢位置
            chevron.visibility = if (file.isDir && !selectionMode) View.VISIBLE else View.GONE
            // 视频默认用 🎬 兜底；首帧加载成功会被真实缩略图覆盖
            icon.text = if (file.isParent) "⬆" else if (file.isDir) "📁" else if (file.isVideo) "🎬" else "📄"
            icon.visibility = View.VISIBLE

            // 左滑展开状态：复用视图时按 swipedPath 复位，避免串位
            front.translationX = if (swipedPath == file.path) -actionsWidth.toFloat() else 0f

            // 缩略图：先重置，避免 ListView 复用导致串位；再按当前文件异步加载
            thumb.setImageBitmap(null)
            thumb.visibility = View.GONE
            thumb.tag = file.path
            if (!listIsScrolling && !file.isDir && !file.isParent && ThumbLoader.isThumbnailable(file.name)) {
                val cfgNow = cfg
                lifecycleScope.launch(Dispatchers.IO) {
                    val bmp = ThumbLoader.load(cfgNow, file, cacheDir)
                    withContext(Dispatchers.Main) {
                        // 视图可能已被复用给别的文件：tag 一致才设置，防串位
                        if (bmp != null && thumb.tag == file.path) {
                            thumb.setImageBitmap(bmp)
                            thumb.visibility = View.VISIBLE
                            icon.visibility = View.GONE
                        }
                    }
                }
            }

            name.text = file.name
            meta.text = when {
                file.isParent -> "返回上一级目录"
                file.isDir -> "文件夹"
                else -> "${formatSize(file.size)}${if (file.timestamp > 0) "  ·  ${formatTime(file.timestamp)}" else ""}"
            }
            name.setTextColor(
                if (file.isVideo) resources.getColor(android.R.color.holo_blue_dark)
                else resources.getColor(android.R.color.black)
            )

            // 左滑操作按钮
            view.findViewById<View>(R.id.btn_swipe_cancel).setOnClickListener {
                swipedPath = null
                front.translationX = 0f
            }
            view.findViewById<View>(R.id.btn_swipe_delete).setOnClickListener {
                swipedPath = null
                confirmDelete(file)
            }

            // 触摸：左滑展开 / 单击 / 长按即时触发
            var downX = 0f
            var downY = 0f
            var downTranslation = 0f
            var dragging = false
            var longPressFired = false
            var longPressRunnable: Runnable? = null
            var velocityTracker: VelocityTracker? = null

            fun cancelLongPress() {
                val r = longPressRunnable
                if (r != null) longPressHandler.removeCallbacks(r)
                longPressRunnable = null
            }

            front.setOnTouchListener { v, event ->
                when (event.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        downX = event.x
                        downY = event.y
                        downTranslation = v.translationX
                        dragging = false
                        longPressFired = false
                        velocityTracker?.recycle()
                        velocityTracker = VelocityTracker.obtain()
                        velocityTracker?.addMovement(event)
                        v.isPressed = true
                        // 按住 500ms 立即进入选择模式，无需等松手
                        if (selectable) {
                            val r = Runnable {
                                if (!dragging) {
                                    longPressFired = true
                                    v.performHapticFeedback(android.view.HapticFeedbackConstants.LONG_PRESS)
                                    enterSelectionMode(file)
                                }
                            }
                            longPressRunnable = r
                            longPressHandler.postDelayed(r, 500L)
                        }
                        true // 必须 consume 才能持续收到 MOVE/UP
                    }
                    MotionEvent.ACTION_MOVE -> {
                        velocityTracker?.addMovement(event)
                        val dx = event.x - downX
                        val dy = event.y - downY
                        // 一旦发生横向滑动或明显纵向移动，取消长按（避免滚动/左滑误触发选择）
                        if (kotlin.math.abs(dx) > touchSlop || kotlin.math.abs(dy) > touchSlop) {
                            cancelLongPress()
                        }
                        if (!dragging && kotlin.math.abs(dx) > touchSlop && kotlin.math.abs(dx) > kotlin.math.abs(dy)) {
                            dragging = true
                            v.parent?.requestDisallowInterceptTouchEvent(true)
                        }
                        if (dragging && selectable) {
                            v.translationX = (downTranslation + dx).coerceIn(-actionsWidth.toFloat(), 0f)
                            true
                        } else false
                    }
                    MotionEvent.ACTION_UP -> {
                        cancelLongPress()
                        v.parent?.requestDisallowInterceptTouchEvent(false)
                        v.isPressed = false
                        val tracker = velocityTracker
                        tracker?.addMovement(event)
                        tracker?.computeCurrentVelocity(1000)
                        val vx = tracker?.xVelocity ?: 0f
                        tracker?.recycle()
                        velocityTracker = null
                        if (longPressFired) {
                            // 长按已在按住阶段触发，松手不再处理为单击
                            true
                        } else if (dragging && selectable) {
                            // 双向对称吸附：以按下时的状态为基准判断本次手势意图
                            // 收起态：左滑超过 28dp 或快速左扫 → 展开
                            // 展开态：右滑超过 28dp 或快速右扫 → 收起
                            val wasOpen = downTranslation <= -snapThreshold
                            val delta = v.translationX - downTranslation
                            val expand = if (wasOpen) {
                                !(delta > snapThreshold || vx > flingVelocity)
                            } else {
                                delta < -snapThreshold || vx < -flingVelocity
                            }
                            swipedPath = if (expand) file.path else null
                            adapter.notifyDataSetChanged()
                            true
                        } else {
                            if (!dragging) onItemClicked(file)
                            false
                        }
                    }
                    MotionEvent.ACTION_CANCEL -> {
                        cancelLongPress()
                        v.parent?.requestDisallowInterceptTouchEvent(false)
                        v.isPressed = false
                        velocityTracker?.recycle()
                        velocityTracker = null
                        false
                    }
                    else -> false
                }
            }
            return view
        }

        private fun onItemClicked(file: FtpRepo.RemoteFile) {
            // 若该项正处于左滑展开状态，单击先收起，不触发选择/进入
            if (swipedPath == file.path) {
                swipedPath = null
                adapter.notifyDataSetChanged()
                return
            }
            when {
                file.isDir -> loadDir(file.path)
                isDownloadable(file) && selectionMode -> toggle(file)
                file.isVideo -> {
                    // 单击视频直接打开预览；长按仍是选择模式
                    startActivity(Intent(this@BrowserActivity, PreviewActivity::class.java).apply {
                        putExtra(PreviewActivity.EXTRA_PATH, file.path)
                        putExtra(PreviewActivity.EXTRA_NAME, file.name)
                        putExtra(PreviewActivity.EXTRA_SIZE, file.size)
                    })
                }
                isDownloadable(file) -> toast("长按文件进入选择模式")
                else -> toast("返回上一级请点左上角「‹」按钮")
            }
        }

        private fun toggle(file: FtpRepo.RemoteFile) {
            if (selected.containsKey(file.path)) {
                selected.remove(file.path)
                if (selected.isEmpty()) exitSelectionMode()
            } else selected[file.path] = file
            adapter.notifyDataSetChanged()
            updateDownloadButton()
        }
    }

    /** 左滑删除：先确认，再后台执行 DELE，成功后刷新当前目录 */
    private fun confirmDelete(file: FtpRepo.RemoteFile) {
        AlertDialog.Builder(this)
            .setTitle("删除远程文件")
            .setMessage("确定删除「${file.name}」？此操作不可撤销。")
            .setNegativeButton("取消", null)
            .setPositiveButton("删除") { _, _ ->
                tvDownloadStatus.text = "正在删除 ${file.name}…"
                lifecycleScope.launch(Dispatchers.IO) {
                    val ok = try {
                        FtpRepo.deleteFile(file.path)
                    } catch (e: Exception) { false }
                    withUi {
                        toast(if (ok) "已删除 ${file.name}" else "删除失败：服务端不支持或文件被占用")
                        loadDir(currentPath)
                    }
                }
            }
            .show()
    }

    /** 批量删除选中文件：先确认，再逐个执行 DELE，完成后刷新并退出选择模式 */
    private fun confirmDeleteSelected() {
        val files = selected.values.toList()
        if (files.isEmpty()) {
            toast("请先勾选要删除的文件")
            return
        }
        AlertDialog.Builder(this)
            .setTitle("批量删除")
            .setMessage("确定删除选中的 ${files.size} 个文件？此操作不可撤销。")
            .setNegativeButton("取消", null)
            .setPositiveButton("删除") { _, _ ->
                tvDownloadStatus.text = "正在删除 ${files.size} 个文件…"
                lifecycleScope.launch(Dispatchers.IO) {
                    var okCount = 0
                    var failCount = 0
                    for (f in files) {
                        val ok = try { FtpRepo.deleteFile(f.path) } catch (_: Exception) { false }
                        if (ok) okCount++ else failCount++
                    }
                    withUi {
                        toast("已删除 $okCount 个" + if (failCount > 0) "，失败 $failCount 个" else "")
                        exitSelectionMode()
                        loadDir(currentPath)
                    }
                }
            }
            .show()
    }

    private fun formatSize(bytes: Long): String = when {
        bytes <= 0 -> "未知大小"
        bytes < 1024 -> "$bytes B"
        bytes < 1024 * 1024 -> String.format("%.1f KB", bytes / 1024.0)
        bytes < 1024L * 1024 * 1024 -> String.format("%.1f MB", bytes / (1024.0 * 1024))
        else -> String.format("%.2f GB", bytes / (1024.0 * 1024 * 1024))
    }

    private fun formatTime(ms: Long): String {
        val d = java.util.Date(ms)
        return java.text.SimpleDateFormat("yyyy-MM-dd HH:mm", java.util.Locale.getDefault()).format(d)
    }
}
