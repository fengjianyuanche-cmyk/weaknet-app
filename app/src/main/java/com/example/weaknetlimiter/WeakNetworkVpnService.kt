package com.example.weaknetlimiter

import android.app.*
import android.content.Intent
import android.net.VpnService
import android.content.pm.ServiceInfo
import android.os.Handler
import android.os.ParcelFileDescriptor
import android.os.IBinder
import hev.htproxy.TProxyService
import java.io.File
import java.lang.Exception
import java.util.concurrent.atomic.AtomicBoolean

class WeakNetworkVpnService : VpnService() {
    companion object {
        const val EXTRA_RATE_KBPS = "rate_kbps"
        const val EXTRA_PACKAGE = "package_name"
        private const val CHANNEL = "weaknet"
        private const val NOTIFICATION_ID = 1001
    }
    private var tun: ParcelFileDescriptor? = null
    private var proxy: LocalSocks5Proxy? = null
    private var configFile: File? = null
    private var control: FloatingControl? = null
    private lateinit var bucket: TokenBucket
    private val running = AtomicBoolean(false)
    @Volatile private var dropAll = false
    private var configuredRate = 128
    private var selectedPackage: String? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        try {
            configuredRate = intent?.getIntExtra(EXTRA_RATE_KBPS, configuredRate) ?: configuredRate
            selectedPackage = intent?.getStringExtra(EXTRA_PACKAGE)?.trim()?.takeIf { it.isNotEmpty() }
            if (configuredRate !in 1..1000) throw IllegalArgumentException("限速值必須介於 1 到 1000 KB/s")
            startForegroundSafely()
            if (!running.getAndSet(true)) startEngine()
            return START_STICKY
        } catch (error: Throwable) {
            reportStartupError(error)
            running.set(false)
            cleanupStartupResources()
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            return START_NOT_STICKY
        }
    }

    private fun startEngine() {
        try {
            bucket = TokenBucket(configuredRate * 1024L)
            proxy = LocalSocks5Proxy(
                protect = { socket -> protect(socket) },
                protectDatagram = { datagram -> protect(datagram) },
                bucket = bucket
            ).also { it.start() }

            val builder = Builder().setSession("WeakNetLimiter").setMtu(1500)
                .addAddress("10.7.0.2", 32).addAddress("fd00:7::2", 128)
                .addRoute("0.0.0.0", 0).addRoute("::", 0)
                .addDnsServer("198.18.0.2")
            val selected = selectedPackage?.trim()
            if (!selected.isNullOrEmpty()) {
                builder.addAllowedApplication(selected)
            } else {
                builder.addDisallowedApplication(packageName)
            }
            tun = builder.establish() ?: throw IllegalStateException("VPN TUN 建立失敗（裝置可能拒絕連線權限）")
            val proxyPort = proxy!!.port
            if (proxyPort <= 0) throw IllegalStateException("本機 SOCKS5 代理連接埠無效")
            configFile = File(filesDir, "hev-socks5.yml").also { file ->
                file.writeText("""
                    tunnel:
                      name: tun0
                      mtu: 1500
                      ipv4: 10.7.0.2
                      ipv6: 'fd00:7::2'
                      icmp: 'off'
                    socks5:
                      address: 127.0.0.1
                      port: $proxyPort
                      udp: 'udp'
                    mapdns:
                      address: 198.18.0.2
                      port: 53
                      network: 100.64.0.0
                      netmask: 255.192.0.0
                      cache-size: 10000
                    misc:
                      log-level: error
                """.trimIndent())
            }
            val nativeError = TProxyService.loadError
            if (nativeError != null) throw IllegalStateException("無法載入 HevSocks5Tunnel：${nativeError.message}", nativeError)
            val tunFd = tun!!.fd
            if (tunFd < 0) throw IllegalStateException("VPN TUN descriptor 無效")
            val configPath = configFile!!.absolutePath
            Thread({
                try {
                    if (!TProxyService.TProxyStartService(configPath, tunFd)) {
                        throw IllegalStateException("HevSocks5Tunnel 啟動失敗；請檢查設定檔與原生庫")
                    }
                } catch (error: Throwable) {
                    Handler(mainLooper).post {
                        reportStartupError(error)
                        running.set(false)
                        cleanupStartupResources()
                        stopForeground(STOP_FOREGROUND_REMOVE)
                        stopSelf()
                    }
                }
            }, "hev-socks5-start").start()
            control = FloatingControl(this, object : FloatingControl.Callbacks {
                override fun apply() { dropAll = false; bucket.blocked = false; bucket.setRate(configuredRate * 1024L) }
                override fun block() { dropAll = true; bucket.blocked = true; bucket.wake() }
                override fun normal() { stopSelf() }
            }).also { it.show() }
        } catch (error: Throwable) {
            reportStartupError(error)
            running.set(false)
            cleanupStartupResources()
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
        }
    }

    private fun cleanupStartupResources() {
        control?.remove()
        control = null
        try { TProxyService.TProxyStopService() } catch (_: Throwable) {}
        proxy?.stop()
        proxy = null
        try { tun?.close() } catch (_: Exception) {}
        tun = null
        configFile?.delete()
        configFile = null
    }

    private fun startForegroundSafely() {
        val notification = notification()
        if (android.os.Build.VERSION.SDK_INT >= 34) {
            startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun reportStartupError(error: Throwable) {
        val message = error.message?.takeIf { it.isNotBlank() } ?: error.javaClass.simpleName
        android.os.Handler(mainLooper).post {
            android.widget.Toast.makeText(applicationContext, "VPN 啟動失敗：$message", android.widget.Toast.LENGTH_LONG).show()
        }
        android.util.Log.e("WeakNetworkVpnService", "VPN startup failed", error)
    }

    override fun onDestroy() {
        running.set(false)
        cleanupStartupResources()
        super.onDestroy()
    }
    override fun onBind(intent: Intent?): IBinder? = super.onBind(intent)

    private fun notification(): Notification {
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) {
            val channel = NotificationChannel(CHANNEL, "弱網限速", NotificationManager.IMPORTANCE_LOW).apply {
                description = "弱網限速 VPN 前景服務"
                setShowBadge(false)
            }
            getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
        }
        val builder = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) {
            Notification.Builder(this, CHANNEL)
        } else {
            Notification.Builder(this)
        }
        return builder.setContentTitle("弱網限速器").setContentText("${configuredRate} KB/s｜懸浮球控制中").setSmallIcon(android.R.drawable.ic_dialog_info).setOngoing(true).build()
    }
}
