package com.shadowwar

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import java.net.NetworkInterface as AndroidNetworkInterface
import android.net.VpnService
import android.os.Build
import android.os.ParcelFileDescriptor
import android.os.Process
import android.util.Log
import io.nekohasekai.libbox.*
import java.net.InetAddress
import java.net.InetSocketAddress
import java.util.Collections
import java.io.File
import java.io.PrintWriter
import java.io.StringWriter
import org.json.JSONObject

private class LibboxStrings(private val values: List<String>) : StringIterator {
    private var position = 0
    override fun hasNext() = position < values.size
    override fun len() = values.size
    override fun next() = values[position++]
}

private class LibboxInterfaces(
    private val values: List<io.nekohasekai.libbox.NetworkInterface>
) : NetworkInterfaceIterator {
    private var position = 0
    override fun hasNext() = position < values.size
    override fun next() = values[position++]
}

class VpnEngineService : VpnService(), PlatformInterface, CommandServerHandler {

    companion object {
        const val ACTION_STATE = "com.shadowwar.ENGINE_STATE"
        const val EXTRA_STATE = "state"
        const val EXTRA_PACKAGE = "package"
        const val EXTRA_DNS = "dns"
        private const val CHANNEL = "shadowwar_engine"
        private const val NOTIFICATION_ID = 7101
        private const val TAG = "ShadowWarEngine"
        @Volatile private var libboxInitialized = false
    }

    @Volatile private var startupStage = "Service startup"
    private var commandServer: CommandServer? = null
    private var tunnel: ParcelFileDescriptor? = null
    private var selectedPackage = ""
    private var dnsAddress = "1.1.1.1"
    private var networkCallback: ConnectivityManager.NetworkCallback? = null
    private val connectivity by lazy {
        getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
    }

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == "STOP") {
            stopEngine()
            return START_NOT_STICKY
        }

        selectedPackage = intent?.getStringExtra(EXTRA_PACKAGE).orEmpty()
        dnsAddress = intent?.getStringExtra(EXTRA_DNS) ?: "1.1.1.1"

        if (selectedPackage.isBlank()) {
            publish("ERROR: No application selected")
            stopSelf()
            return START_NOT_STICKY
        }

        try {
            startupStage = "startForeground"
            startForeground(NOTIFICATION_ID, buildNotification("Starting engine…"))
        } catch (t: Throwable) {
            recordFailure("startForeground", t)
            publish("ERROR: ${t.javaClass.simpleName}: ${t.message}")
            stopSelf()
            return START_NOT_STICKY
        }

        publish("STARTING")

        Thread({
            try {
                startupStage = "Libbox startup"
                startEngine()
                publish("ACTIVE")
                updateNotification("Engine active • $selectedPackage")
            } catch (t: Throwable) {
                recordFailure(startupStage, t)
                stopEngine()
                publish("ERROR: ${t.javaClass.simpleName}: ${t.message}")
            }
        }, "ShadowWar-Engine").start()

        return START_NOT_STICKY
    }

    private fun markStage(stage: String) {
        startupStage = stage
        try {
            File(filesDir, "engine-stage.txt").writeText("$stage\n")
        } catch (_: Throwable) {}
        Log.i(TAG, "ENGINE_STAGE=$stage")
    }

    private fun setupLibboxOnce() {
        synchronized(VpnEngineService::class.java) {
            if (libboxInitialized) return

            val workDir = getExternalFilesDir(null) ?: filesDir
            workDir.mkdirs()

            markStage("Libbox.setup")
            val setup = SetupOptions().apply {
                basePath = filesDir.absolutePath
                workingPath = workDir.absolutePath
                tempPath = cacheDir.absolutePath
                fixAndroidStack = true
                commandServerListenPort = 0
                commandServerSecret = ""
                logMaxLines = 3000
                debug = false
                crashReportSource = "ShadowWar"
                appVersion = "1"
                appMarketingVersion = "1.0.0"
                oomKillerEnabled = false
                powerReportEnabled = false
                platformMetadata = JSONObject().apply {
                    put("os", "Android ${Build.VERSION.RELEASE}")
                    put("sdk", Build.VERSION.SDK_INT)
                    put("manufacturer", Build.MANUFACTURER)
                    put("model", Build.MODEL)
                }.toString()
            }

            Libbox.setup(setup)
            libboxInitialized = true
            markStage("Libbox.setup.complete")
        }
    }

    private fun startEngine() {
        markStage("Engine initialization")
        setupLibboxOnce()

        val config = """
        {
          "log": {
            "level": "info",
            "timestamp": true
          },
          "dns": {
            "servers": [
              {
                "type": "udp",
                "tag": "shadow-dns",
                "server": "${dnsAddress}"
              }
            ],
            "final": "shadow-dns",
            "strategy": "prefer_ipv4"
          },
          "inbounds": [
            {
              "type": "tun",
              "tag": "shadow-tun",
              "interface_name": "shadowwar0",
              "address": [
                "172.19.0.1/30",
                "fdfe:dcba:9876::1/126"
              ],
              "mtu": 1280,
              "auto_route": true,
              "strict_route": false,
              "stack": "mixed",
              "include_package": [
                "${selectedPackage}"
              ]
            }
          ],
          "outbounds": [
            {
              "type": "direct",
              "tag": "direct"
            }
          ],
          "route": {
            "auto_detect_interface": true,
            "final": "direct"
          }
        }
        """.trimIndent()

        markStage("Libbox.checkConfig")
        Libbox.checkConfig(config)

        markStage("Libbox.newCommandServer")
        val server = Libbox.newCommandServer(this, this)
        commandServer = server

        markStage("CommandServer.start")
        server.start()

        markStage("CommandServer.startOrReloadService")
        server.startOrReloadService(config, OverrideOptions())

        markStage("Network monitor registration")
        registerNetworkMonitor()

        markStage("Engine ready")
    }

    private fun registerNetworkMonitor() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N) return
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                try {
                    commandServer?.resetNetwork()
                } catch (e: Exception) {
                    Log.w(TAG, "Network reset notification failed", e)
                }
            }

            override fun onLost(network: Network) {
                try {
                    commandServer?.resetNetwork()
                } catch (_: Exception) {}
            }
        }
        networkCallback = callback
        try {
            connectivity.registerDefaultNetworkCallback(callback)
        } catch (e: Exception) {
            Log.w(TAG, "Network monitor unavailable", e)
        }
    }

    override fun openTun(options: TunOptions): Int {
        markStage("openTun.enter")
        tunnel?.close()
        val builder = Builder()
            .setSession("Shadow War")
            .setMtu(options.getMTU().coerceIn(576, 9000))
            .setBlocking(false)

        var addressCount = 0

        fun addAddresses(iterator: RoutePrefixIterator?) {
            if (iterator == null) return
            while (iterator.hasNext()) {
                val prefix = iterator.next()
                builder.addAddress(prefix.address(), prefix.prefix())
                addressCount++
            }
        }

        fun addRoutes(iterator: RoutePrefixIterator?) {
            if (iterator == null) return
            while (iterator.hasNext()) {
                val prefix = iterator.next()
                builder.addRoute(prefix.address(), prefix.prefix())
            }
        }

        addAddresses(options.getInet4Address())
        addAddresses(options.getInet6Address())

        if (addressCount == 0) {
            builder.addAddress("172.19.0.1", 30)
        }

        addRoutes(options.getInet4RouteAddress())
        addRoutes(options.getInet4RouteRange())
        addRoutes(options.getInet6RouteAddress())
        addRoutes(options.getInet6RouteRange())

        val dns = options.getDNSServerAddress()
        if (dns != null) {
            while (dns.hasNext()) builder.addDnsServer(dns.next())
        }

        val packages = options.getIncludePackage()
        var allowedCount = 0
        if (packages != null) {
            while (packages.hasNext()) {
                val pkg = packages.next()
                builder.addAllowedApplication(pkg)
                allowedCount++
            }
        }

        if (allowedCount == 0) {
            throw IllegalStateException("Engine did not provide an allowed application")
        }

        val descriptor = builder.establish()
            ?: throw IllegalStateException("Android could not establish VPN interface")

        tunnel = descriptor
        return descriptor.fd
    }

    override fun usePlatformAutoDetectInterfaceControl() = true

    override fun autoDetectInterfaceControl(fd: Int) {
        if (!protect(fd)) {
            throw IllegalStateException("Could not protect engine network socket")
        }
    }

    override fun getInterfaces(): NetworkInterfaceIterator {
        val active = connectivity.activeNetwork
        val caps = active?.let { connectivity.getNetworkCapabilities(it) }
        val props = active?.let { connectivity.getLinkProperties(it) }

        val type = when {
            caps?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true ->
                Libbox.InterfaceTypeWIFI
            caps?.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) == true ->
                Libbox.InterfaceTypeCellular
            caps?.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) == true ->
                Libbox.InterfaceTypeEthernet
            else -> Libbox.InterfaceTypeOther
        }

        val dns = props?.dnsServers?.mapNotNull { it.hostAddress } ?: emptyList()
        val gateways = props?.routes
            ?.filter { it.isDefaultRoute }
            ?.mapNotNull { it.gateway?.hostAddress }
            ?: emptyList()

        val interfaces = try {
            val enumeration = AndroidNetworkInterface.getNetworkInterfaces()
            if (enumeration == null) emptyList()
            else Collections.list(enumeration).mapNotNull { item ->
                try {
                    io.nekohasekai.libbox.NetworkInterface().apply {
                        setName(item.name)
                        setIndex(item.index)
                        setMTU(item.mtu.coerceAtLeast(0))
                        setType(type)
                        setFlags(if (item.isUp) 1 else 0)
                        setMetered(
                            caps?.hasCapability(
                                NetworkCapabilities.NET_CAPABILITY_NOT_METERED
                            ) != true
                        )
                        val addresses = item.interfaceAddresses.mapNotNull {
                            val rawHost = it.address?.hostAddress
                                ?: return@mapNotNull null

                            // Remove IPv6 zone identifiers (for example %rmnet_data0).
                            // Keep the original IP address and prefix length unchanged.
                            val host = rawHost.substringBefore('%')
                            "$host/${it.networkPrefixLength}"
                        }
                        setAddresses(LibboxStrings(addresses))
                        setDNSServer(LibboxStrings(dns))
                        setGateway(LibboxStrings(gateways))
                    }
                } catch (e: Exception) {
                    Log.w(TAG, "Interface inspection failed", e)
                    null
                }
            }
        } catch (_: Exception) {
            emptyList()
        }

        return LibboxInterfaces(interfaces)
    }

    override fun startDefaultInterfaceMonitor(listener: InterfaceUpdateListener) {
        try {
            val props = connectivity.activeNetwork?.let {
                connectivity.getLinkProperties(it)
            }
            val name = props?.interfaceName.orEmpty()
            val index = try {
                AndroidNetworkInterface.getByName(name)?.index ?: 0
            } catch (_: Exception) { 0 }
            listener.updateDefaultInterface(name, index, false, false)
            listener.updateNetworkPath(name)
        } catch (e: Exception) {
            Log.w(TAG, "Initial network monitor update failed", e)
        }
    }

    override fun closeDefaultInterfaceMonitor(listener: InterfaceUpdateListener) {}
    override fun startNeighborMonitor(listener: NeighborUpdateListener) {}
    override fun closeNeighborMonitor(listener: NeighborUpdateListener) {}

    override fun findConnectionOwner(
        ipProtocol: Int,
        sourceAddress: String,
        sourcePort: Int,
        destinationAddress: String,
        destinationPort: Int
    ): ConnectionOwner {
        // Disabled temporarily: Android 15 SELinux denies /proc/net/tcp access.
        // Per-app VPN filtering is handled independently by addAllowedApplication.
        Log.d(TAG, "Connection-owner lookup skipped")
        return ConnectionOwner()
    }

    override fun readWIFIState(): WIFIState = Libbox.newWIFIState("", "")
    override fun includeAllNetworks() = false
    override fun underAppStore() = false
    override fun underNetworkExtension() = false
    override fun usePlatformBridge() = false
    override fun usePlatformShell() = false
    override fun registerMyInterface(name: String) {}
    override fun clearDNSCache() {}
    override fun localDNSTransport(): LocalDNSTransport? = null
    override fun cancelNotification(id: String, type: Int) {}
    override fun sendNotification(notification: io.nekohasekai.libbox.Notification) {}
    override fun checkPlatformShell() {}
    override fun lookupSFTPServer(): String = ""
    override fun readSystemSSHHostKey(): String = ""
    override fun tailscaleHostname(): String = "${Build.MANUFACTURER} ${Build.MODEL}"

    override fun lookupUser(username: String): PlatformUser {
        return PlatformUser().apply {
            setUsername(username)
            setUid(Process.myUid())
            setGid(Process.myUid())
            setHomeDir(filesDir.absolutePath)
            setShell("")
        }
    }

    override fun openShellSession(
        user: PlatformUser,
        command: String,
        environ: StringIterator,
        term: String,
        rows: Int,
        cols: Int
    ): ShellSession {
        throw UnsupportedOperationException("Shell integration is not available")
    }

    override fun createBridge(options: BridgeOptions): BridgeSession {
        throw UnsupportedOperationException("Bridge integration is not available")
    }

    override fun connectSSHAgent(): Int = -1

    override fun getSystemProxyStatus(): SystemProxyStatus {
        return SystemProxyStatus().apply {
            setAvailable(false)
            setEnabled(false)
        }
    }

    override fun serviceReload() {}
    override fun serviceStop() {
        stopEngine()
    }
    override fun setSystemProxyEnabled(enabled: Boolean) {}
    override fun triggerNativeCrash() {
        throw UnsupportedOperationException("Native crash trigger disabled")
    }
    override fun writeDebugMessage(message: String) {
        Log.d(TAG, message)
    }

    private fun recordFailure(stage: String, error: Throwable) {
        val writer = StringWriter()
        error.printStackTrace(PrintWriter(writer))
        val report = "STAGE: $stage\\nTYPE: ${error.javaClass.name}\\n${writer}\\n"

        Log.e(TAG, report, error)

        try {
            File(filesDir, "engine-crash.txt").appendText(report)
        } catch (writeError: Throwable) {
            Log.e(TAG, "Could not save engine crash report", writeError)
        }
    }

    private fun stopEngine() {
        try {
            commandServer?.closeService()
        } catch (e: Exception) {
            Log.w(TAG, "Engine close error", e)
        }
        try {
            commandServer?.close()
        } catch (_: Exception) {}
        commandServer = null

        try {
            tunnel?.close()
        } catch (_: Exception) {}
        tunnel = null

        networkCallback?.let {
            try { connectivity.unregisterNetworkCallback(it) } catch (_: Exception) {}
        }
        networkCallback = null

        publish("STOPPED")
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun publish(state: String) {
        sendBroadcast(
            Intent(ACTION_STATE)
                .setPackage(packageName)
                .putExtra(EXTRA_STATE, state)
        )
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= 26) {
            val manager = getSystemService(NotificationManager::class.java)
            manager.createNotificationChannel(
                NotificationChannel(
                    CHANNEL,
                    "Shadow War Engine",
                    NotificationManager.IMPORTANCE_LOW
                )
            )
        }
    }

    private fun buildNotification(message: String): Notification {
        val open = PendingIntent.getActivity(
            this, 0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return if (Build.VERSION.SDK_INT >= 26) {
            Notification.Builder(this, CHANNEL)
                .setContentTitle("Shadow War")
                .setContentText(message)
                .setSmallIcon(android.R.drawable.stat_sys_upload_done)
                .setContentIntent(open)
                .setOngoing(true)
                .build()
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this)
                .setContentTitle("Shadow War")
                .setContentText(message)
                .setSmallIcon(android.R.drawable.stat_sys_upload_done)
                .setContentIntent(open)
                .setOngoing(true)
                .build()
        }
    }

    private fun updateNotification(message: String) {
        getSystemService(NotificationManager::class.java)
            .notify(NOTIFICATION_ID, buildNotification(message))
    }

    override fun onDestroy() {
        try { commandServer?.closeService() } catch (_: Exception) {}
        try { commandServer?.close() } catch (_: Exception) {}
        try { tunnel?.close() } catch (_: Exception) {}
        networkCallback?.let {
            try { connectivity.unregisterNetworkCallback(it) } catch (_: Exception) {}
        }
        super.onDestroy()
    }
}
