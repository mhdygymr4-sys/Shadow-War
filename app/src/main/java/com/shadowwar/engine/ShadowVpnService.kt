package com.shadowwar.engine

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Intent
import android.net.VpnService
import android.os.Build
import android.os.ParcelFileDescriptor
import android.util.Log
import io.nekohasekai.libbox.CommandServer
import io.nekohasekai.libbox.CommandServerHandler
import io.nekohasekai.libbox.Libbox
import io.nekohasekai.libbox.OverrideOptions
import io.nekohasekai.libbox.PlatformInterface
import io.nekohasekai.libbox.StringIterator
import io.nekohasekai.libbox.TunOptions
import java.lang.reflect.Proxy
import java.util.concurrent.Executors

class ShadowVpnService : VpnService() {
    companion object {
        @Volatile var engineRunning = false
            private set
        @Volatile var engineStarting = false
            private set

        const val EXTRA_PACKAGE = "shadowwar.game.package"
        const val EXTRA_MTU = "shadowwar.tun.mtu"
        const val EXTRA_DNS = "shadowwar.dns.server"
        const val ACTION_STATUS = "com.shadowwar.VPN_STATUS"
        private const val CHANNEL = "shadowwar_vpn"
        private const val NOTIFICATION_ID = 7101
    }

    private val worker = Executors.newSingleThreadExecutor()
    private var commandServer: CommandServer? = null
    private var tunDescriptor: ParcelFileDescriptor? = null
    @Volatile private var running = false
    @Volatile private var failedStart = false

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (engineRunning || engineStarting) {
            Log.w("ShadowWar", "Duplicate start request ignored")
            return START_NOT_STICKY
        }

        failedStart = false
        running = false
        engineRunning = false
        engineStarting = true
        val gamePackage = intent?.getStringExtra(EXTRA_PACKAGE).orEmpty()
        val mtu = intent?.getIntExtra(EXTRA_MTU, 1280) ?: 1280
        val dnsServer = intent?.getStringExtra(EXTRA_DNS) ?: "1.1.1.1"
        if (gamePackage.isBlank()) {
            engineStarting = false
            stopSelf()
            return START_NOT_STICKY
        }

        sendStatus("STARTING", "Preparing local VPN for selected app")
        try {
            startForegroundCompat()
        } catch (e: Exception) {
            failedStart = true
            engineStarting = false
            Log.e("ShadowWar", "Foreground start failed", e)
            sendStatus("ERROR", e.message ?: "Foreground service failed")
            stopSelf(startId)
            return START_NOT_STICKY
        }

        worker.execute {
            try {
                startEngine(gamePackage, mtu, dnsServer)
            } catch (e: Exception) {
                Log.e("ShadowWar", "VPN start failed", e)
                failedStart = true
                stopEngine(false)
                sendStatus("ERROR", e.message ?: "Engine start failed")
                stopSelf()
            }
        }
        return START_NOT_STICKY
    }

    private fun startEngine(gamePackage: String, mtu: Int, dnsServer: String) {
        val platform = createPlatform()
        val handler = createHandler()

        val server = CommandServer(handler, platform)
        commandServer = server
        server.start()

        val overrides = OverrideOptions().apply {
            includePackage = stringIterator(listOf(gamePackage))
        }

        server.startOrReloadService(ShadowConfig.create(mtu, dnsServer), overrides)
        if (tunDescriptor == null) error("VPN tunnel was not established")
        running = true
        engineStarting = false
        engineRunning = true
        sendStatus("ACTIVE", "VPN tunnel established for selected app")
    }

    private fun createPlatform(): PlatformInterface {
        return Proxy.newProxyInstance(
            PlatformInterface::class.java.classLoader,
            arrayOf(PlatformInterface::class.java)
        ) { _, method, args ->
            when (method.name) {
                "autoDetectInterfaceControl" -> {
                    if (!protect(args!![0] as Int)) error("Socket protect failed")
                    null
                }
                "openTun" -> openTun(args!![0] as TunOptions)
                "usePlatformAutoDetectInterfaceControl" -> true
                "useProcFS", "underNetworkExtension",
                "includeAllNetworks", "usePlatformBridge",
                "usePlatformShell" -> false
                "getInterfaces" -> emptyIterator(
                    io.nekohasekai.libbox.NetworkInterfaceIterator::class.java
                )
                "readWIFIState", "localDNSTransport" -> null
                "lookupSFTPServer", "tailscaleHostname",
                "readSystemSSHHostKey" -> ""
                "clearDNSCache", "registerMyInterface",
                "startDefaultInterfaceMonitor", "closeDefaultInterfaceMonitor",
                "startNeighborMonitor", "closeNeighborMonitor",
                "sendNotification", "cancelNotification" -> null
                "checkPlatformShell", "createBridge", "findConnectionOwner",
                "lookupUser", "openShellSession" ->
                    throw UnsupportedOperationException("${method.name} is not enabled")
                else -> primitiveDefault(method.returnType)
            }
        } as PlatformInterface
    }

    private fun createHandler(): CommandServerHandler {
        return Proxy.newProxyInstance(
            CommandServerHandler::class.java.classLoader,
            arrayOf(CommandServerHandler::class.java)
        ) { _, method, args ->
            when (method.name) {
                "connectSSHAgent" -> -1
                "getSystemProxyStatus" -> null
                "serviceReload" -> null
                "serviceStop" -> {
                    stopEngine()
                    stopSelf()
                    null
                }
                "setSystemProxyEnabled" -> null
                "triggerNativeCrash" -> null
                "writeDebugMessage" -> {
                    Log.d("ShadowWar", args?.getOrNull(0)?.toString() ?: "")
                    null
                }
                else -> primitiveDefault(method.returnType)
            }
        } as CommandServerHandler
    }

    private fun openTun(options: TunOptions): Int {
        val builder = Builder()
            .setSession("Shadow War")
            .setMtu(options.mtu)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            builder.setMetered(false)
        }

        val v4 = options.inet4Address
        while (v4.hasNext()) {
            val a = v4.next()
            builder.addAddress(a.address(), a.prefix())
        }

        val v6 = options.inet6Address
        while (v6.hasNext()) {
            val a = v6.next()
            builder.addAddress(a.address(), a.prefix())
        }

        if (options.autoRoute) {
            if (options.dnsMode.value != Libbox.DNSModeDisabled) {
                val dns = options.dnsServerAddress
                while (dns.hasNext()) builder.addDnsServer(dns.next())
            }

            val routes4 = options.inet4RouteRange
            while (routes4.hasNext()) {
                val route = routes4.next()
                builder.addRoute(route.address(), route.prefix())
            }

            val routes6 = options.inet6RouteRange
            while (routes6.hasNext()) {
                val route = routes6.next()
                builder.addRoute(route.address(), route.prefix())
            }

            val included = options.includePackage
            while (included.hasNext()) {
                builder.addAllowedApplication(included.next())
            }

            val excluded = options.excludePackage
            while (excluded.hasNext()) {
                builder.addDisallowedApplication(excluded.next())
            }
        }

        val pfd = builder.establish() ?: error("Android refused to establish VPN")
        tunDescriptor = pfd
        return pfd.fd
    }

    private fun stringIterator(values: List<String>): StringIterator {
        val iterator = values.iterator()
        return Proxy.newProxyInstance(
            StringIterator::class.java.classLoader,
            arrayOf(StringIterator::class.java)
        ) { _, method, _ ->
            when (method.name) {
                "hasNext" -> iterator.hasNext()
                "next" -> iterator.next()
                "len" -> values.size
                else -> primitiveDefault(method.returnType)
            }
        } as StringIterator
    }

    private fun emptyIterator(type: Class<*>): Any {
        return Proxy.newProxyInstance(type.classLoader, arrayOf(type)) { _, method, _ ->
            when (method.name) {
                "hasNext" -> false
                "next" -> null
                else -> primitiveDefault(method.returnType)
            }
        }
    }

    private fun primitiveDefault(type: Class<*>): Any? = when (type) {
        java.lang.Boolean.TYPE -> false
        java.lang.Integer.TYPE -> 0
        java.lang.Long.TYPE -> 0L
        java.lang.Float.TYPE -> 0f
        java.lang.Double.TYPE -> 0.0
        else -> null
    }

    private fun startForegroundCompat() {
        val manager = getSystemService(NotificationManager::class.java)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            manager.createNotificationChannel(
                NotificationChannel(CHANNEL, "Shadow War VPN", NotificationManager.IMPORTANCE_LOW)
            )
        }

        val notification = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, CHANNEL)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this)
        }.setContentTitle("Shadow War")
            .setContentText("Preparing local game connection")
            .setSmallIcon(android.R.drawable.stat_sys_download_done)
            .setOngoing(true)
            .build()

        if (Build.VERSION.SDK_INT >= 34) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun sendStatus(state: String, message: String) {
        getSharedPreferences("shadow_vpn_status", MODE_PRIVATE).edit()
            .putString("state", state)
            .putString("message", message)
            .apply()

        sendBroadcast(Intent(ACTION_STATUS).setPackage(packageName)
            .putExtra("state", state)
            .putExtra("message", message))
    }

    private fun stopEngine(notify: Boolean = true) {
        running = false
        engineRunning = false
        engineStarting = false
        runCatching { commandServer?.closeService() }
        runCatching { commandServer?.close() }
        commandServer = null
        runCatching { tunDescriptor?.close() }
        tunDescriptor = null
        if (notify) sendStatus("STOPPED", "VPN stopped")
    }

    override fun onRevoke() {
        stopEngine()
        stopSelf()
        super.onRevoke()
    }

    override fun onDestroy() {
        stopEngine(!failedStart)
        worker.shutdownNow()
        super.onDestroy()
    }
}
