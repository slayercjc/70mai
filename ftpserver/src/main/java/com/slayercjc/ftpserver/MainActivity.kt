package com.slayercjc.ftpserver

import android.Manifest
import android.app.Activity
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.net.wifi.WifiManager
import android.os.Build
import android.provider.Settings
import android.os.Bundle
import android.text.SpannableString
import android.text.style.ForegroundColorSpan
import android.text.style.StyleSpan
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast

/**
 * 服务端控制界面：渐变头部 + 卡片分区，显示本机 IP 与服务状态，可手动启动/停止。
 * 纯代码构建 UI，不依赖 AndroidX，兼容 Android 4.1。
 */
class MainActivity : Activity() {

    private lateinit var tvStatus: TextView
    private lateinit var btnToggle: Button
    private lateinit var etPort: EditText
    private var activePort: Int = FtpService.DEFAULT_PORT

    /** 服务真实状态通过广播回传，不再靠 TCP 探测"猜" */
    private val stateReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            val (state, msg, port) = FtpService.readState(this@MainActivity)
            activePort = port
            refreshStatus(state, msg)
            when (state) {
                "running" -> Toast.makeText(this@MainActivity, "FTP 服务已就绪 :$port", Toast.LENGTH_SHORT).show()
                "error" -> Toast.makeText(this@MainActivity, "启动失败：$msg", Toast.LENGTH_LONG).show()
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        requestStoragePermissionIfNeeded()

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#F4F6FA"))
        }

        // 渐变头部
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable(
                GradientDrawable.Orientation.TL_BR,
                intArrayOf(
                    Color.parseColor("#0D47A1"),
                    Color.parseColor("#1565C0"),
                    Color.parseColor("#42A5F5")
                )
            )
            setPadding(dp(20), dp(22), dp(20), dp(22))
        }
        header.addView(TextView(this).apply {
            text = "70迈 FTP 服务端"
            textSize = 21f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.WHITE)
        })
        header.addView(TextView(this).apply {
            text = "让手机访问后视镜里的文件"
            textSize = 13f
            setTextColor(Color.parseColor("#D6E6FA"))
            setPadding(0, dp(4), 0, 0)
        })
        root.addView(header)

        val scroll = ScrollView(this).apply { setBackgroundColor(Color.parseColor("#F4F6FA")) }
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(14), dp(14), dp(20))
        }

        // 卡片 1：连接信息（状态彩色）
        val statusCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = cardBg()
            setPadding(dp(16), dp(16), dp(16), dp(16))
        }
        statusCard.addView(TextView(this).apply {
            text = "① 连接信息"
            textSize = 15f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor("#0D47A1"))
        })
        tvStatus = TextView(this).apply {
            textSize = 14f
            setTextColor(Color.parseColor("#37474F"))
            setLineSpacing(dp(3).toFloat(), 1f)
            setPadding(0, dp(12), 0, 0)
        }
        statusCard.addView(tvStatus)
        content.addView(statusCard)

        // 卡片 2：端口与开关
        val portCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = cardBg()
            setPadding(dp(16), dp(16), dp(16), dp(16))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(14) }
        }
        portCard.addView(TextView(this).apply {
            text = "② FTP 端口与开关"
            textSize = 15f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor("#0D47A1"))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(10) }
        })
        portCard.addView(TextView(this).apply {
            text = "默认 3721；如与其他端口冲突可自行修改（范围 1024~65535）"
            textSize = 12f
            setTextColor(Color.parseColor("#78909C"))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(6) }
        })
        activePort = FtpService.savedPort(this)
        etPort = EditText(this).apply {
            setText(activePort.toString())
            inputType = android.text.InputType.TYPE_CLASS_NUMBER
            textSize = 16f
            setTextColor(Color.parseColor("#263238"))
            background = inputBg()
            setPadding(dp(12), dp(12), dp(12), dp(12))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }
        portCard.addView(etPort)
        btnToggle = Button(this).apply {
            text = "启动 FTP 服务"
            textSize = 15f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.WHITE)
            background = primaryBtnBg()
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(46)
            ).apply { topMargin = dp(12) }
            setOnClickListener { toggleService() }
        }
        portCard.addView(btnToggle)
        content.addView(portCard)

        // 卡片 3：开机自启动权限入口
        val autoCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = cardBg()
            setPadding(dp(16), dp(16), dp(16), dp(16))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(14) }
        }
        autoCard.addView(TextView(this).apply {
            text = "③ 开机自启动（重要）"
            textSize = 15f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor("#0D47A1"))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(8) }
        })
        autoCard.addView(TextView(this).apply {
            text = "想让后视镜重启后 FTP 自动开启，需要在系统设置里允许本 APP 自启动 / 后台运行。不同系统叫法不同，点下方按钮直接跳转。"
            textSize = 13f
            setTextColor(Color.parseColor("#546E7A"))
            setLineSpacing(dp(3).toFloat(), 1f)
        })
        val btnAutoStart = Button(this).apply {
            text = "去开启自启动权限"
            textSize = 15f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.WHITE)
            background = primaryBtnBg()
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(46)
            ).apply { topMargin = dp(12) }
            setOnClickListener { openAutoStartSettings() }
        }
        autoCard.addView(btnAutoStart)
        content.addView(autoCard)

        scroll.addView(content)
        root.addView(scroll)
        setContentView(root)
        refreshStatus()
    }

    override fun onResume() {
        super.onResume()
        try {
            registerReceiver(stateReceiver, IntentFilter(FtpService.ACTION_STATE))
        } catch (_: Exception) {}
        val (state, msg, port) = FtpService.readState(this)
        activePort = port
        refreshStatus(state, msg)
    }

    override fun onPause() {
        try { unregisterReceiver(stateReceiver) } catch (_: Exception) {}
        super.onPause()
    }

    private fun refreshStatus() {
        val (state, msg, port) = FtpService.readState(this)
        activePort = port
        refreshStatus(state, msg)
    }

    private fun refreshStatus(state: String, msg: String) {
        val ip = deviceIpAddress()
        val running = state == "running"
        val statusLine = when (state) {
            "running" -> "服务状态：运行中 ✓"
            "starting" -> "服务状态：启动中…"
            "error" -> "服务状态：启动失败 ✗"
            else -> "服务状态：未运行"
        }
        val statusColor = when (state) {
            "running" -> "#2E7D32"
            "error" -> "#C62828"
            "starting" -> "#EF6C00"
            else -> "#757575"
        }
        val msgLine = if (msg.isNotBlank() && (state == "error" || state == "starting")) "\n$msg" else ""
        val body = "本机 IP：$ip\n" +
            "端口：$activePort\n" +
            statusLine + msgLine
        val sp = SpannableString(body)
        val s = body.indexOf(statusLine)
        if (s >= 0) {
            sp.setSpan(ForegroundColorSpan(Color.parseColor(statusColor)), s, s + statusLine.length, 0)
            sp.setSpan(StyleSpan(Typeface.BOLD), s, s + statusLine.length, 0)
        }
        tvStatus.text = sp
        btnToggle.text = if (running) "停止 FTP 服务" else "启动 FTP 服务"
        etPort.isEnabled = !running && state != "starting"
    }

    /**
     * 跳转自启动权限设置。不同 ROM 入口不同，按优先级尝试：
     * 小米 → 华为 → OPPO → vivo → 通用应用详情；任一成功即停。
     */
    private fun openAutoStartSettings() {
        val pkg = packageName
        val candidates = mutableListOf<Intent>()

        // 小米 / 红米
        candidates += Intent("miui.intent.action.APP_PERM_EDITOR").apply {
            setClassName("com.miui.securitycenter", "com.miui.permcenter.permissions.AppPermissionsEditorActivity")
            putExtra("extra_pkgname", pkg)
        }
        // 华为 / 荣耀
        candidates += Intent().apply {
            setClassName("com.huawei.systemmanager", "com.huawei.systemmanager.startupmgr.ui.StartupNormalAppListActivity")
        }
        // OPPO
        candidates += Intent().apply {
            setClassName("com.coloros.safecenter", "com.coloros.safecenter.permission.startup.StartupAppListActivity")
        }
        // vivo
        candidates += Intent().apply {
            setClassName("com.vivo.permissionmanager", "com.vivo.permissionmanager.activity.BgStartUpManagerActivity")
        }
        // 通用：应用详情页（所有系统都有，用户可在此找"自启动/后台运行"）
        candidates += Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
            data = Uri.parse("package:$pkg")
        }

        for (intent in candidates) {
            try {
                intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                startActivity(intent)
                return
            } catch (_: Exception) {
                // 该 ROM 无此页面，试下一个
            }
        }
        Toast.makeText(this, "无法打开自启动设置，请到 系统设置→应用→本 APP→自启动 手动开启", Toast.LENGTH_LONG).show()
    }

    private fun toggleService() {
        val (state, _, _) = FtpService.readState(this)
        val running = state == "running"
        val i = Intent(this, FtpService::class.java)
        i.action = if (running) FtpService.ACTION_STOP else FtpService.ACTION_START
        if (!running) {
            val port = etPort.text.toString().trim().toIntOrNull() ?: FtpService.DEFAULT_PORT
            if (port !in 1024..65535) {
                Toast.makeText(this, "端口需在 1024~65535 之间", Toast.LENGTH_SHORT).show()
                return
            }
            activePort = port
            FtpService.savePort(this, port)
            i.putExtra(FtpService.EXTRA_PORT, port)
        }
        try {
            if (!running && Build.VERSION.SDK_INT >= 26) startForegroundService(i) else startService(i)
            // 不再提前弹"已启动"——真实结果由服务的状态广播回传（成功/失败都会显示）
        } catch (e: Exception) {
            FtpService.notifyState(this, "error", "启动服务失败：${e.message ?: e.javaClass.simpleName}", activePort)
            Toast.makeText(this, "操作失败：${e.message}", Toast.LENGTH_LONG).show()
        }
        tvStatus.postDelayed({ refreshStatus() }, 600)
    }

    private fun deviceIpAddress(): String {
        try {
            val wm = applicationContext.getSystemService(WIFI_SERVICE) as WifiManager
            @Suppress("DEPRECATION")
            val i = wm.connectionInfo.ipAddress
            if (i != 0) {
                return (i and 0xFF).toString() + "." +
                    (i shr 8 and 0xFF) + "." +
                    (i shr 16 and 0xFF) + "." +
                    (i shr 24 and 0xFF)
            }
        } catch (_: Exception) {}
        // 兜底：枚举网卡
        try {
            val eni = java.net.NetworkInterface.getNetworkInterfaces()
            while (eni.hasMoreElements()) {
                val ni = eni.nextElement()
                val adds = ni.inetAddresses
                while (adds.hasMoreElements()) {
                    val a = adds.nextElement()
                    if (a is java.net.Inet4Address && !a.isLoopbackAddress && !a.isAnyLocalAddress) {
                        return a.hostAddress
                    }
                }
            }
        } catch (_: Exception) {}
        return "未知（请连上 WiFi 后查看）"
    }

    private fun requestStoragePermissionIfNeeded() {
        if (Build.VERSION.SDK_INT >= 23) {
            val need = arrayOf(
                Manifest.permission.READ_EXTERNAL_STORAGE,
                Manifest.permission.WRITE_EXTERNAL_STORAGE
            ).filter {
                checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED
            }
            if (need.isNotEmpty()) {
                requestPermissions(need.toTypedArray(), 100)
            }
        }
    }

    // ---------- 纯代码圆角背景（兼容 Android 4.x，不用 AndroidX） ----------
    private fun cardBg(): GradientDrawable = GradientDrawable().apply {
        setColor(Color.WHITE)
        cornerRadius = dp(14).toFloat()
        setStroke(dp(1), Color.parseColor("#E3E8EF"))
    }

    private fun inputBg(): GradientDrawable = GradientDrawable().apply {
        setColor(Color.parseColor("#F7F9FC"))
        cornerRadius = dp(10).toFloat()
        setStroke(dp(1), Color.parseColor("#CFD8E3"))
    }

    private fun primaryBtnBg(): GradientDrawable =
        GradientDrawable(
            GradientDrawable.Orientation.LEFT_RIGHT,
            intArrayOf(Color.parseColor("#1565C0"), Color.parseColor("#1976D2"))
        ).apply { cornerRadius = dp(10).toFloat() }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()
}
