package com.example.weaknetlimiter

import android.app.*
import android.content.Intent
import android.net.VpnService
import android.os.ParcelFileDescriptor
import android.os.IBinder
import hev.htproxy.TProxyService
import java.io.File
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
        configuredRate = intent?.getIntExtra(EXTRA_RATE_KBPS, configuredRate) ?: configuredRate
        selectedPackage = intent?.getStringExtra(EXTRA_PACKAGE)
        if (configuredRate !in 1..1000) { stopSelf(); return START_NOT_STICKY }
        startForeground(NOTIFICATION_ID, notification())
        if (!running.getAndSet(true)) startEngine()
        return START_STICKY
    }

    private fun startEngine() {
        bucket = TokenBucket(configuredRate * 1024L)
        val builder = Builder().setSession("WeakNetLimiter").setMtu(1500)
            .addAddress("10.7.0.2", 32).addAddress("fd00:7::2", 128)
            .addRoute("0.0.0.0", 0).addRoute("::", 0)
        selectedPackage?.let { runCatching { builder.addAllowedApplication(it) } }
        tun = builder.establish()
        if (tun == null) { stopSelf(); return }
        proxy = LocalSocks5Proxy(
            protect = { socket -> protect(socket) },
            protectDatagram = { datagram -> protect(datagram) },
            bucket = bucket
        ).also { it.start() }
        configFile = File(filesDir, "hev-socks5.yml").also { file ->
            file.writeText("""
                tunnel:
                  mtu: 1500
                  ipv4: 10.7.0.2
                  ipv6: 'fd00:7::2'
                  icmp: 'off'
                socks5:
                  address: 127.0.0.1
                  port: ${proxy!!.port}
                  udp: 'udp'
                misc:
                  log-level: error
            """.trimIndent())
        }
        if (!TProxyService.TProxyStartService(configFile!!.absolutePath, tun!!.fd)) {
            stopSelf(); return
        }
        control = FloatingControl(this, object : FloatingControl.Callbacks {
            override fun apply() { dropAll = false; bucket.blocked = false; bucket.setRate(configuredRate * 1024L) }
            override fun block() { dropAll = true; bucket.blocked = true; bucket.wake() }
            override fun normal() { stopSelf() }
        }).also { it.show() }
    }

    override fun onDestroy() {
        running.set(false); control?.remove(); control = null
        try { TProxyService.TProxyStopService() } catch (_: Throwable) {}
        proxy?.stop(); proxy = null
        try { tun?.close() } catch (_: Exception) {}
        configFile?.delete(); configFile = null
        super.onDestroy()
    }
    override fun onBind(intent: Intent?): IBinder? = super.onBind(intent)

    private fun notification(): Notification {
        if (android.os.Build.VERSION.SDK_INT >= 26) getSystemService(NotificationManager::class.java).createNotificationChannel(NotificationChannel(CHANNEL, "弱網限速", NotificationManager.IMPORTANCE_LOW))
        return Notification.Builder(this, CHANNEL).setContentTitle("弱網限速器").setContentText("${configuredRate} KB/s｜懸浮球控制中").setSmallIcon(android.R.drawable.ic_dialog_info).build()
    }
}
