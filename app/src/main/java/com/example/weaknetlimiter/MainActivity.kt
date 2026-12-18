package com.example.weaknetlimiter

import android.app.Activity
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.net.VpnService
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.widget.*
import androidx.core.content.ContextCompat
import java.io.File
import java.io.PrintWriter
import java.io.StringWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class MainActivity : Activity() {
    private lateinit var rateEdit: EditText
    private lateinit var rateSeek: SeekBar
    private lateinit var appSpinner: Spinner
    private lateinit var statsView: TextView
    private val statsHandler = android.os.Handler(android.os.Looper.getMainLooper())
    private val statsUpdater = object : Runnable {
        override fun run() {
            val (requests, bytes) = LocalSocks5Proxy.stats()
            statsView.text = "已攔截請求數：$requests  ｜  轉發位元組數：$bytes"
            statsHandler.postDelayed(this, 1000)
        }
    }
    private var apps = listOf<AppChoice>()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        installCrashHandler()
        showCrashReportIfPresent()
        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            requestPermissions(arrayOf(android.Manifest.permission.POST_NOTIFICATIONS), NOTIFICATION_REQUEST)
        }
        buildUi()
    }

    private fun installCrashHandler() {
        if (crashHandlerInstalled) return
        previousCrashHandler = Thread.getDefaultUncaughtExceptionHandler()
        val context = applicationContext
        crashHandler = Thread.UncaughtExceptionHandler { thread, error ->
            try {
                val stackTrace = StringWriter().also { PrintWriter(it).use { writer -> error.printStackTrace(writer) } }.toString()
                val timestamp = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSSZ", Locale.US).format(Date())
                val report = buildString {
                    append("timestamp=").append(timestamp).append('\n')
                    append("thread=").append(thread.name).append('\n')
                    append("process=").append(android.os.Process.myPid()).append('\n')
                    append(stackTrace)
                }
                File(context.filesDir, CRASH_REPORT_FILE).writeText(report)
            } catch (_: Throwable) {
            } finally {
                if (previousCrashHandler !== crashHandler) {
                    previousCrashHandler?.uncaughtException(thread, error)
                }
            }
        }
        Thread.setDefaultUncaughtExceptionHandler(crashHandler)
        crashHandlerInstalled = true
    }

    private fun showCrashReportIfPresent() {
        val reportFile = File(filesDir, CRASH_REPORT_FILE)
        if (!reportFile.isFile) return
        val report = runCatching { reportFile.readText() }.getOrNull()?.takeIf { it.isNotBlank() } ?: return
        android.app.AlertDialog.Builder(this)
            .setTitle("上次程式異常")
            .setMessage(report)
            .setPositiveButton("確定") { dialog, _ -> dialog.dismiss() }
            .setOnDismissListener { reportFile.delete() }
            .show()
    }

    private fun buildUi() {
        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(32, 28, 32, 24) }
        val title = TextView(this).apply { text = "弱網限速器"; textSize = 26f; setTextColor(0xff111827.toInt()) }
        val subtitle = TextView(this).apply { text = "本機 VPN｜不經外部伺服器｜1 KB/s = 1024 Bytes/s"; textSize = 13f }
        root.addView(title); root.addView(subtitle)

        rateEdit = EditText(this).apply {
            hint = "限速 (1–1000 KB/s)"; inputType = InputType.TYPE_CLASS_NUMBER
            setText("128"); setSelectAllOnFocus(true)
        }
        root.addView(rateEdit, LinearLayout.LayoutParams(-1, -2).apply { topMargin = 26 })
        rateSeek = SeekBar(this).apply { max = 999; progress = 127 }
        rateSeek.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(s: SeekBar?, p: Int, fromUser: Boolean) { if (fromUser) rateEdit.setText((p + 1).toString()) }
            override fun onStartTrackingTouch(s: SeekBar?) {}
            override fun onStopTrackingTouch(s: SeekBar?) {}
        })
        root.addView(rateSeek)

        root.addView(TextView(this).apply { text = "只限速指定 App（可選）"; textSize = 16f }, LinearLayout.LayoutParams(-1, -2).apply { topMargin = 20 })
        appSpinner = Spinner(this)
        apps = loadApps()
        appSpinner.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, apps.map { it.label })
        root.addView(appSpinner)

        val status = TextView(this).apply { text = "狀態：未啟動"; textSize = 15f }
        root.addView(status, LinearLayout.LayoutParams(-1, -2).apply { topMargin = 20 })
        val start = Button(this).apply { text = "啟動本機限速" }
        val stop = Button(this).apply { text = "停止並恢復正常"; isEnabled = false }
        root.addView(start); root.addView(stop)
        val hint = TextView(this).apply {
            text = "提示：Android 會顯示 VPN 連線確認。懸浮球可在遊戲中套用、瞬斷或恢復。"
            textSize = 12f
        }
        root.addView(hint, LinearLayout.LayoutParams(-1, -2).apply { topMargin = 14 })
        statsView = TextView(this).apply {
            text = "已攔截請求數：0  ｜  轉發位元組數：0"
            textSize = 13f
        }
        root.addView(statsView, LinearLayout.LayoutParams(-1, -2).apply { topMargin = 18 })
        setContentView(ScrollView(this).apply { addView(root) })
        statsHandler.post(statsUpdater)

        start.setOnClickListener {
            val rate = rateEdit.text.toString().toIntOrNull()
            if (rate == null || rate !in 1..1000) { rateEdit.error = "請輸入 1 到 1000 的整數 KB/s"; return@setOnClickListener }
            if (!Settings.canDrawOverlays(this)) {
                startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, android.net.Uri.parse("package:$packageName")))
                Toast.makeText(this, "請允許懸浮視窗後再按一次啟動", Toast.LENGTH_LONG).show(); return@setOnClickListener
            }
            try {
                val prepare = VpnService.prepare(this)
                if (prepare != null) { startActivityForResult(prepare, VPN_REQUEST); return@setOnClickListener }
                startVpn(rate, apps[appSpinner.selectedItemPosition].packageName)
                status.text = "狀態：啟動中（${rate} KB/s）"; start.isEnabled = false; stop.isEnabled = true
            } catch (error: Throwable) {
                Toast.makeText(this, "VPN 啟動失敗：${error.message ?: error.javaClass.simpleName}", Toast.LENGTH_LONG).show()
            }
        }
        stop.setOnClickListener { stopService(Intent(this, WeakNetworkVpnService::class.java)); status.text = "狀態：未啟動"; start.isEnabled = true; stop.isEnabled = false }
    }

    override fun onDestroy() {
        statsHandler.removeCallbacks(statsUpdater)
        super.onDestroy()
    }

    private fun startVpn(rate: Int, selectedPackage: String?) {
        try {
            val i = Intent(this, WeakNetworkVpnService::class.java).apply {
                putExtra(WeakNetworkVpnService.EXTRA_RATE_KBPS, rate)
                putExtra(WeakNetworkVpnService.EXTRA_PACKAGE, selectedPackage)
            }
            ContextCompat.startForegroundService(this, i)
        } catch (error: Throwable) {
            Toast.makeText(this, "VPN 啟動失敗：${error.message ?: error.javaClass.simpleName}", Toast.LENGTH_LONG).show()
        }
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == VPN_REQUEST && resultCode == RESULT_OK) {
            val rate = rateEdit.text.toString().toIntOrNull()
            if (rate != null && rate in 1..1000) startVpn(rate, apps[appSpinner.selectedItemPosition].packageName)
        }
    }

    private fun loadApps(): List<AppChoice> = buildList {
        add(AppChoice("全部 App", null))
        packageManager.getInstalledApplications(0).asSequence()
            .filter { it.flags and ApplicationInfo.FLAG_SYSTEM == 0 }
            .sortedBy { packageManager.getApplicationLabel(it).toString().lowercase() }
            .forEach { add(AppChoice(packageManager.getApplicationLabel(it).toString() + "\n" + it.packageName, it.packageName)) }
    }
    data class AppChoice(val label: String, val packageName: String?)
    companion object {
        private const val VPN_REQUEST = 9001
        private const val NOTIFICATION_REQUEST = 9002
        private const val CRASH_REPORT_FILE = "uncaught-exception.txt"
        private var crashHandlerInstalled = false
        private var previousCrashHandler: Thread.UncaughtExceptionHandler? = null
        private var crashHandler: Thread.UncaughtExceptionHandler? = null
    }
}
