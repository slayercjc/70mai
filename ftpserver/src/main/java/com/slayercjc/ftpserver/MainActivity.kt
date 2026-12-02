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
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Bundle
import android.view.Gravity
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast

/**
 * 简易控制界面：显示本机 IP 与服务状态，可手动启动/停止。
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

        val pad = dp(20)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#F5F5F5"))
            setPadding(pad, pad, pad, pad)
        }

        val title = TextView(this).apply {
            text = "70迈后视镜 FTP 服务"
            textSize = 22f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor("#222222"))
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(24) }
        }
        root.addView(title)

        tvStatus = TextView(this).apply {
            textSize = 16f
            setTextColor(Color.parseColor("#333333"))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(20) }
        }
        root.addView(tvStatus)

        // 端口设置：默认 3721；若 ES 的 FTP 也开着，可改成 3722 等值避免冲突
        val portLabel = TextView(this).apply {
            text = "FTP 端口（默认 3721；如与 ES 冲突可改）"
            textSize = 14f
            setTextColor(Color.parseColor("#555555"))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(6) }
        }
        root.addView(portLabel)

        activePort = FtpService.savedPort(this)
        etPort = EditText(this).apply {
            setText(activePort.toString())
            inputType = android.text.InputType.TYPE_CLASS_NUMBER
            textSize = 16f
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(12) }
        }
        root.addView(etPort)

        btnToggle = Button(this).apply {
            text = "启动 FTP 服务"
            textSize = 16f
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(16) }
            setOnClickListener { toggleService() }
        }
        root.addView(btnToggle)

        val help = TextView(this).apply {
            text = buildHelpText()
            textSize = 14f
            setTextColor(Color.parseColor("#555555"))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }
        root.addView(help)

        val scroll = ScrollView(this).apply { addView(root) }
        setContentView(scroll)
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
        val msgLine = if (msg.isNotBlank() && (state == "error" || state == "starting")) "\n$msg\n" else ""
        tvStatus.text =
            "本机 IP：$ip\n" +
            "端口：$activePort\n" +
            statusLine + msgLine + "\n" +
            "手机端 APP 连接地址：\nftp://$ip:$activePort"
        tvStatus.setTextColor(
            if (state == "error") Color.parseColor("#C62828") else Color.parseColor("#333333")
        )
        btnToggle.text = if (running) "停止 FTP 服务" else "启动 FTP 服务"
        etPort.isEnabled = !running && state != "starting"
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

    private fun buildHelpText(): String {
        return "两种方案二选一：\n" +
            "A. 用本 APP（推荐，免 ES 操作）：\n" +
            "   装好后开机自动开 FTP，手机填上方 IP + 端口即可下载。\n" +
            "B. 继续用 ES：\n" +
            "   关掉本服务，在 ES 里开「PC 网络/远程管理」的 FTP，\n" +
            "   手机填 ES 显示的 IP + 端口（老版多为 3721）。\n\n" +
            "注意：本服务与 ES 的 FTP 不能占用同一端口。\n" +
            "若开了 ES 又开本服务导致启动失败，把端口改成 3722，\n" +
            "手机端也填 3722 即可。两者不冲突。\n\n" +
            "若服务未自启：点上方按钮手动启动，并在系统设置中\n" +
            "允许本 APP 自启动 / 后台运行。"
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

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()
}
