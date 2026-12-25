package com.shadowwar

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.AppOpsManager
import android.app.usage.UsageEvents
import android.app.usage.UsageStatsManager
import android.os.SystemClock
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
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
import java.net.Inet6Address
import java.net.InetSocketAddress
import java.util.Collections
import java.util.concurrent.CancellationException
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
        const val ACTION_STOP = "com.shadowwar.STOP_ENGINE"
        const val EXTRA_DNS = "dns"
        const val EXTRA_TUNNEL_MTU = "tunnel_mtu"
        const val EXTRA_MTU_STATUS = "mtu_status"
        const val EXTRA_ACTIVE_PACKAGE = "active_package"
        private const val CHANNEL = "shadowwar_engine"
        private const val NOTIFICATION_ID = 7101
        private const val TAG = "ShadowWarEngine"
        @Volatile private var libboxInitialized = false
    }

    @Volatile private var startupStage = "Service startup"
    @Volatile private var engineStarting = false
    private val lifecycleLock = Any()
    private var startupThread: Thread? = null
    private var commandServer: CommandServer? = null
    private var tunnel: ParcelFileDescriptor? = null
    @Volatile private var stopRequested = false
    @Volatile private var appliedTunnelMtu = 0
    @Volatile private var mtuProbeStatus = "MTU probe not run"
    private var dnsAddress = "1.1.1.1"
    @Volatile private var activeRoutedPackage = ""
    @Volatile private var lastKnownForegroundPackage = ""
    @Volatile private var cachedHomePackage = ""
    @Volatile private var lastUsageQueryTime = 0L
    @Volatile private var routingCandidatePackage = ""
    @Volatile private var routingCandidateSamples = 0
    @Volatile private var lastReloadAttemptPackage = ""
    @Volatile private var lastReloadAttemptAt = 0L
    @Volatile private var configTemplate = ""
    private val routingExecutor = Executors.newSingleThreadScheduledExecutor()
    @Volatile private var routingTask: ScheduledFuture<*>? = null

    // MTU observation is separate from the automatic app-routing executor.
    private val mtuExecutor = Executors.newSingleThreadScheduledExecutor()
    @Volatile private var mtuWatchTask: ScheduledFuture<*>? = null
    @Volatile private var mtuScanStarted = false
    @Volatile private var tunGeneration = 0L
    @Volatile private var lastOpenedMtu = 0
    @Volatile private var tunnelStartedAtWall = 0L
    private var networkCallback: ConnectivityManager.NetworkCallback? = null
    @Volatile private var defaultInterfaceListener: InterfaceUpdateListener? = null
    @Volatile private var underlyingNetwork: Network? = null
    private val connectivity by lazy {
        getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
    }

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            requestStopEngine()
            return START_NOT_STICKY
        }

        synchronized(lifecycleLock) {
            if (engineStarting || commandServer != null) {
                Log.w(TAG, "Ignoring duplicate engine start request")
                publish(if (engineStarting) "STARTING" else "ENGINE_STARTED")
                return START_NOT_STICKY
            }
            stopRequested = false
            engineStarting = true
            dnsAddress = intent?.getStringExtra(EXTRA_DNS) ?: "1.1.1.1"
        }

        // Capture a validated physical underlay before establishing this VPN.
        underlyingNetwork = findPhysicalNetwork()
        Log.i(
            TAG,
            "Physical underlay=${underlyingNetwork}, " +
                "ipv6=${hasUsableIPv6()}, mtu=${reportedUnderlayMtu()}"
        )

        try {
            startupStage = "startForeground"
            startForeground(NOTIFICATION_ID, buildNotification("Starting engine…"))
        } catch (t: Throwable) {
            recordFailure("startForeground", t)
            finishStop(publishStopped = false)
            publish("ERROR: ${t.javaClass.simpleName}: ${t.message}")
            return START_NOT_STICKY
        }

        publish("STARTING")
        val worker = Thread({
            try {
                startupStage = "Libbox startup"
                startEngine()
                val stopped = synchronized(lifecycleLock) {
                    if (stopRequested) {
                        true
                    } else {
                        engineStarting = false
                        startupThread = null
                        publish("ENGINE_STARTED")
                        updateNotification("Engine active • foreground app routing")
                        false
                    }
                }
                if (stopped) finishStop()
            } catch (t: Throwable) {
                val stopping = synchronized(lifecycleLock) {
                    engineStarting = false
                    startupThread = null
                    stopRequested
                }
                if (stopping || t is CancellationException || t is InterruptedException) {
                    Log.i(TAG, "Engine startup cancelled by stop request")
                    finishStop()
                } else {
                    recordFailure(startupStage, t)
                    finishStop(publishStopped = false)
                    publish("ERROR: ${t.javaClass.simpleName}: ${t.message}")
                }
            }
        }, "ShadowWar-Engine")
        synchronized(lifecycleLock) { startupThread = worker }
        worker.start()
        return START_NOT_STICKY
    }

    private fun ensureNotStopping() {
        if (stopRequested || Thread.currentThread().isInterrupted) {
            throw CancellationException("Engine startup cancelled")
        }
    }

    private fun isPhysicalInternet(network: Network?): Boolean {
        if (network == null) return false
        val caps = try { connectivity.getNetworkCapabilities(network) } catch (_: Exception) { null }
            ?: return false
        return caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
            caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN).not() &&
            (
                caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
                caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) ||
                caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)
            )
    }

    private fun findPhysicalNetwork(): Network? {
        val active = connectivity.activeNetwork
        if (isPhysicalInternet(active)) return active

        return try {
            connectivity.allNetworks
                .filter { isPhysicalInternet(it) }
                .sortedByDescending { network ->
                    connectivity.getNetworkCapabilities(network)
                        ?.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) == true
                }
                .firstOrNull()
        } catch (e: Exception) {
            Log.w(TAG, "Could not enumerate physical networks", e)
            null
        }
    }

    private fun underlayLinkProperties() =
        underlyingNetwork?.let {
            try { connectivity.getLinkProperties(it) } catch (_: Exception) { null }
        }

    private fun reportedUnderlayMtu(): Int {
        val fromLinkProperties = underlayLinkProperties()?.mtu ?: 0
        if (fromLinkProperties in 576..9000) return fromLinkProperties

        val name = underlayLinkProperties()?.interfaceName.orEmpty()
        return try {
            AndroidNetworkInterface.getByName(name)?.mtu
                ?.takeIf { it in 576..9000 } ?: 1280
        } catch (_: Exception) {
            1280
        }
    }

    private fun hasUsableIPv6(): Boolean {
        val properties = underlayLinkProperties() ?: return false
        if (reportedUnderlayMtu() < 1280) return false

        val hasAddress = properties.linkAddresses.any { linkAddress ->
            val address = linkAddress.address
            address is Inet6Address &&
                !address.isLinkLocalAddress &&
                !address.isLoopbackAddress &&
                !address.isAnyLocalAddress
        }
        val hasDefaultRoute = properties.routes.any { route ->
            route.isDefaultRoute && route.destination.address is Inet6Address
        }
        return hasAddress && hasDefaultRoute
    }

    // Without raw ICMP/path-MTU feedback, do not raise MTU speculatively.
    // Use the conservative 1280-byte ceiling, capped by a smaller reported link MTU.
    private fun recommendedTunnelMtu(): Int {
        val reported = reportedUnderlayMtu()
        return if (reported < 1280 && !hasUsableIPv6()) {
            reported.coerceIn(576, 1280)
        } else {
            1280
        }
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
                logMaxLines = 1000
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
        ensureNotStopping()
        setupLibboxOnce()
        ensureNotStopping()

        val underlayMtu = reportedUnderlayMtu()
        ensureNotStopping()

        // Establish the tunnel immediately. MTU probing runs later,
        // after foreground-app routing has detected the launched app.
        val mtu = recommendedTunnelMtu().coerceIn(576, 1500)
        val ipv6Enabled = hasUsableIPv6() && mtu >= 1280

        mtuProbeStatus =
            "Initial TUN MTU: $mtu bytes; path-MTU scan waits for foreground app"
        Log.i(
            TAG,
            "Initial MTU=$mtu, underlay=$underlayMtu, IPv6=$ipv6Enabled"
        )
        val tunAddresses = if (ipv6Enabled) {
            """["172.19.0.1/30", "fdfe:dcba:9876::1/126"]"""
        } else {
            """["172.19.0.1/30"]"""
        }

        val template = """
        {
          "log": {
            "level": "warn",
            "timestamp": false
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
              "address": $tunAddresses,
              "mtu": $mtu,
              "auto_route": true,
              "strict_route": false,
              "stack": "mixed",
              "include_package": [__SHADOW_ACTIVE_PACKAGE_JSON__]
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
        this.configTemplate = template
        val initialPackage = homePackageName()
        activeRoutedPackage = initialPackage
        lastKnownForegroundPackage = initialPackage
        val config = template.replace(
            "__SHADOW_ACTIVE_PACKAGE_JSON__",
            JSONObject.quote(initialPackage)
        )

        Log.i(TAG, "Applying tunnel MTU=$mtu, IPv6=$ipv6Enabled, DNS=$dnsAddress")
        markStage("Libbox.checkConfig")
        ensureNotStopping()
        Libbox.checkConfig(config)
        ensureNotStopping()

        markStage("Libbox.newCommandServer")
        val server = Libbox.newCommandServer(this, this)
        synchronized(lifecycleLock) {
            if (stopRequested) {
                try { server.close() } catch (_: Exception) {}
                throw CancellationException("Stopped before command server start")
            }
            commandServer = server
        }

        markStage("CommandServer.start")
        ensureNotStopping()
        server.start()

        markStage("CommandServer.startOrReloadService")
        ensureNotStopping()
        server.startOrReloadService(config, OverrideOptions())
        ensureNotStopping()
        startForegroundRoutingMonitor()
        startMtuWatch()

        markStage("Network monitor registration")
        registerNetworkMonitor()
        ensureNotStopping()

        markStage("Engine ready")
    }


    private fun startMtuWatch() {
        if (mtuWatchTask != null) return

        mtuWatchTask = mtuExecutor.scheduleWithFixedDelay({
            if (stopRequested || Thread.currentThread().isInterrupted) {
                return@scheduleWithFixedDelay
            }

            val home = homePackageName()
            val foreground = activeRoutedPackage

            if (
                foreground.isNotBlank() &&
                foreground != home &&
                foreground != packageName &&
                !mtuScanStarted
            ) {
                synchronized(lifecycleLock) {
                    if (!stopRequested && !mtuScanStarted) {
                        mtuScanStarted = true
                        mtuExecutor.execute {
                            runForegroundMtuScan(foreground)
                        }
                    }
                }
            }
        }, 2, 2, TimeUnit.SECONDS)
    }

    private fun runForegroundMtuScan(foregroundPackage: String) {
        val underlay = reportedUnderlayMtu()

        publish("MTU_SCANNING")
        updateNotification("Checking path MTU • $foregroundPackage")

        while (!stopRequested && !Thread.currentThread().isInterrupted) {
            val result = try {
                MtuProbe.findPathMtu(underlay)
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
                return
            } catch (e: Exception) {
                Log.w(TAG, "MTU probe attempt failed", e)
                MtuProbeResult(null, "Probe error: ${e.message}")
            }

            if (stopRequested || Thread.currentThread().isInterrupted) return

            val candidate = result.mtu
            if (candidate == null) {
                mtuProbeStatus =
                    "MTU not confirmed; retrying. ${result.detail}"
                publish("MTU_PENDING")
                updateNotification("MTU verification pending")
                try {
                    Thread.sleep(10000L)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    return
                }
                continue
            }

            val server = synchronized(lifecycleLock) {
                if (stopRequested) null else commandServer
            } ?: return

            val template = configTemplate
            if (!template.contains("__SHADOW_ACTIVE_PACKAGE_JSON__")) {
                mtuProbeStatus = "Cannot apply MTU: automatic routing template is missing"
                publish("MTU_PENDING")
                updateNotification("MTU application pending")
                mtuScanStarted = false
                return
            }

            // Use only the package already confirmed by automatic routing.
            val routedPackage = activeRoutedPackage
            if (
                routedPackage.isBlank() ||
                routedPackage == homePackageName() ||
                routedPackage == packageName
            ) {
                mtuProbeStatus = "Waiting for a confirmed automatic app route"
                publish("MTU_PENDING")
                mtuScanStarted = false
                return
            }

            val packageConfig = template.replace(
                "__SHADOW_ACTIVE_PACKAGE_JSON__",
                JSONObject.quote(routedPackage)
            )
            val updatedConfig = packageConfig.replace(
                Regex("\"mtu\"\\s*:\\s*\\d+"),
                "\"mtu\": $candidate"
            )

            try {
                ensureNotStopping()
                Libbox.checkConfig(updatedConfig)
                ensureNotStopping()

                mtuProbeStatus =
                    "Candidate $candidate bytes found; waiting for Android TUN confirmation"
                publish("MTU_PENDING")
                updateNotification("Applying MTU $candidate")

                // Capture the generation inside the serialized routing queue,
                // immediately before this MTU-specific reload begins.
                val reloadFuture = routingExecutor.submit(
                    java.util.concurrent.Callable<Long> {
                        val currentServer = commandServer
                        if (
                            stopRequested ||
                            currentServer == null ||
                            activeRoutedPackage != routedPackage
                        ) {
                            -1L
                        } else {
                            val generationBeforeReload = tunGeneration
                            currentServer.startOrReloadService(
                                updatedConfig,
                                OverrideOptions()
                            )
                            generationBeforeReload
                        }
                    }
                )

                val generationBeforeReload = reloadFuture.get()
                if (generationBeforeReload < 0L) {
                    mtuProbeStatus =
                        "MTU apply deferred because the confirmed app route changed"
                    publish("MTU_PENDING")
                    mtuScanStarted = false
                    return
                }

                // A config reload alone is not proof that Android rebuilt TUN.
                // Wait for openTun() to report the candidate MTU.
                val deadline = SystemClock.elapsedRealtime() + 30000L
                var confirmed = false

                while (
                    !stopRequested &&
                    !Thread.currentThread().isInterrupted &&
                    SystemClock.elapsedRealtime() < deadline
                ) {
                    if (
                        tunGeneration > generationBeforeReload &&
                        lastOpenedMtu == candidate
                    ) {
                        confirmed = true
                        break
                    }
                    Thread.sleep(250L)
                }

                if (confirmed) {
                    mtuProbeStatus =
                        "MTU $candidate bytes confirmed by Android openTun. ${result.detail}"
                    publish("MTU_APPLIED")
                    updateNotification("Tunnel active • MTU $candidate")
                    Log.i(TAG, "MTU successfully applied and confirmed: $candidate")
                } else {
                    mtuProbeStatus =
                        "Candidate $candidate found, but Android TUN re-open was not confirmed. " +
                        "Current applied MTU remains $appliedTunnelMtu"
                    publish("MTU_PENDING")
                    updateNotification("MTU candidate not yet applied")
                    Log.w(TAG, mtuProbeStatus)
                    mtuScanStarted = false
                }
                return
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
                return
            } catch (e: Exception) {
                Log.e(TAG, "Could not apply MTU candidate $candidate", e)
                mtuProbeStatus =
                    "MTU candidate $candidate could not be applied: ${e.message}"
                publish("MTU_PENDING")
                updateNotification("MTU application pending")
                mtuScanStarted = false
                return
            }
        }
    }

    private fun homePackageName(): String {
        cachedHomePackage.takeIf { it.isNotBlank() }?.let { return it }
        return try {
            val homeIntent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)
            val resolved = packageManager.resolveActivity(
                homeIntent,
                android.content.pm.PackageManager.MATCH_DEFAULT_ONLY
            )
            (resolved?.activityInfo?.packageName
                ?.takeIf { it.isNotBlank() && it != packageName }
                ?: packageName).also { cachedHomePackage = it }
        } catch (_: Exception) {
            packageName
        }
    }

    private fun detectForegroundPackage(): String {
        val home = homePackageName()
        return try {
            val appOps = getSystemService(Context.APP_OPS_SERVICE) as AppOpsManager
            val allowed = appOps.checkOpNoThrow(
                AppOpsManager.OPSTR_GET_USAGE_STATS,
                Process.myUid(),
                packageName
            ) == AppOpsManager.MODE_ALLOWED

            if (!allowed) {
                Log.w(TAG, "Usage access is not allowed")
                lastKnownForegroundPackage = home
                return home
            }

            val usage = getSystemService(Context.USAGE_STATS_SERVICE) as UsageStatsManager
            val now = System.currentTimeMillis()
            val previousQuery = lastUsageQueryTime
            val from = if (previousQuery > 0L) {
                (previousQuery - 1_000L).coerceAtLeast(0L)
            } else {
                (now - 10 * 60_000L).coerceAtLeast(0L)
            }

            var foreground = lastKnownForegroundPackage.ifBlank { home }
            var latestResumeTime = 0L
            var eventCount = 0
            val events = usage.queryEvents(from, now)
            val event = UsageEvents.Event()

            if (events != null) {
                while (events.hasNextEvent()) {
                    events.getNextEvent(event)
                    eventCount++

                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q &&
                        event.eventType == UsageEvents.Event.SCREEN_NON_INTERACTIVE
                    ) {
                        foreground = home
                        latestResumeTime = event.timeStamp
                        continue
                    }

                    val eventPackage = event.packageName ?: continue
                    if (eventPackage.isBlank()) continue

                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                        when (event.eventType) {
                            UsageEvents.Event.ACTIVITY_RESUMED -> {
                                foreground = eventPackage
                                latestResumeTime = event.timeStamp
                            }
                            UsageEvents.Event.ACTIVITY_PAUSED,
                            UsageEvents.Event.ACTIVITY_STOPPED -> {
                                if (foreground == eventPackage &&
                                    event.timeStamp >= latestResumeTime
                                ) {
                                    foreground = home
                                }
                            }
                        }
                    } else {
                        @Suppress("DEPRECATION")
                        when (event.eventType) {
                            UsageEvents.Event.MOVE_TO_FOREGROUND -> {
                                foreground = eventPackage
                                latestResumeTime = event.timeStamp
                            }
                            UsageEvents.Event.MOVE_TO_BACKGROUND -> {
                                if (foreground == eventPackage &&
                                    event.timeStamp >= latestResumeTime
                                ) {
                                    foreground = home
                                }
                            }
                        }
                    }
                }
            }

            lastUsageQueryTime = now

            // MIUI fallback: use recent UsageStats only when no fresh resume
            // event was delivered. Never select Shadow War or the launcher.
            val noFreshResume = latestResumeTime == 0L ||
                now - latestResumeTime > 10_000L

            if (noFreshResume && foreground == home) {
                val fallback = try {
                    usage.queryUsageStats(
                        UsageStatsManager.INTERVAL_DAILY,
                        (now - 2 * 60_000L).coerceAtLeast(0L),
                        now
                    )
                        ?.asSequence()
                        ?.filter {
                            it.packageName != packageName &&
                                it.packageName != home &&
                                it.lastTimeUsed > 0L &&
                                now - it.lastTimeUsed in 0L..10_000L
                        }
                        ?.maxByOrNull { it.lastTimeUsed }
                        ?.packageName
                } catch (fallbackError: Exception) {
                    Log.w(TAG, "UsageStats fallback failed", fallbackError)
                    null
                }

                if (!fallback.isNullOrBlank()) {
                    Log.i(TAG, "Foreground fallback selected: $fallback")
                    foreground = fallback
                }
            }

            if (foreground == packageName) foreground = home

            Log.i(
                TAG,
                "Foreground detection: result=$foreground, events=$eventCount, " +
                    "resumeAgeMs=${if (latestResumeTime > 0L) now - latestResumeTime else -1L}"
            )

            lastKnownForegroundPackage = foreground
            foreground
        } catch (e: Exception) {
            Log.w(TAG, "Foreground app detection failed", e)
            lastKnownForegroundPackage.ifBlank { home }
        }
    }

    private fun startForegroundRoutingMonitor() {
        routingTask?.cancel(true)
        routingCandidatePackage = ""
        routingCandidateSamples = 0
        lastReloadAttemptPackage = ""
        lastReloadAttemptAt = 0L

        routingTask = routingExecutor.scheduleWithFixedDelay({
            if (stopRequested) return@scheduleWithFixedDelay

            val target = detectForegroundPackage()
            if (target.isBlank() || target == activeRoutedPackage) {
                routingCandidatePackage = ""
                routingCandidateSamples = 0
                return@scheduleWithFixedDelay
            }

            // Require three consecutive observations of the same foreground app.
            if (routingCandidatePackage != target) {
                routingCandidatePackage = target
                routingCandidateSamples = 1
                return@scheduleWithFixedDelay
            }

            routingCandidateSamples++
            if (routingCandidateSamples < 3) {
                return@scheduleWithFixedDelay
            }

            // Avoid retrying a failed reload on every monitor tick.
            val now = SystemClock.elapsedRealtime()
            if (lastReloadAttemptPackage == target &&
                now - lastReloadAttemptAt < 12_000L
            ) {
                return@scheduleWithFixedDelay
            }

            try {
                if (stopRequested) return@scheduleWithFixedDelay

                val server = commandServer ?: return@scheduleWithFixedDelay
                if (!configTemplate.contains("__SHADOW_ACTIVE_PACKAGE_JSON__")) {
                    throw IllegalStateException("Package placeholder missing from config")
                }

                val updatedConfig = configTemplate.replace(
                    "__SHADOW_ACTIVE_PACKAGE_JSON__",
                    JSONObject.quote(target)
                )

                if (updatedConfig == configTemplate) {
                    throw IllegalStateException("Foreground package replacement failed")
                }

                // Throttle every attempt, including config-validation failures.
                lastReloadAttemptPackage = target
                lastReloadAttemptAt = SystemClock.elapsedRealtime()

                Libbox.checkConfig(updatedConfig)
                if (stopRequested) return@scheduleWithFixedDelay

                Log.i(TAG, "Reloading route for stable foreground app: $target")
                server.startOrReloadService(updatedConfig, OverrideOptions())

                if (stopRequested) return@scheduleWithFixedDelay

                activeRoutedPackage = target
                routingCandidatePackage = ""
                routingCandidateSamples = 0
                updateNotification("Foreground app • $target")
                publish("APP_ROUTED")
                Log.i(TAG, "Foreground routing switched successfully: $target")
            } catch (e: Exception) {
                Log.e(TAG, "Foreground route reload failed: $target", e)
                // Keep the old active package. Retry only after the cooldown.
            }
        }, 500, 900, TimeUnit.MILLISECONDS)
    }

    private fun stopForegroundRoutingMonitor() {
        routingTask?.cancel(true)
        routingCandidatePackage = ""
        routingCandidateSamples = 0
        routingTask = null
    }

    private fun registerNetworkMonitor() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N) return

        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                if (!isPhysicalInternet(network)) return
                if (underlyingNetwork == network) return

                underlyingNetwork = network
                Log.i(TAG, "Physical underlay changed: $network")
                publishDefaultInterface(defaultInterfaceListener)

                try {
                    commandServer?.resetNetwork()
                } catch (e: Exception) {
                    Log.w(TAG, "Network reset notification failed", e)
                }
            }

            override fun onLost(network: Network) {
                if (network != underlyingNetwork) return

                underlyingNetwork = findPhysicalNetwork()
                Log.w(TAG, "Physical underlay lost; replacement=$underlyingNetwork")
                publishDefaultInterface(defaultInterfaceListener)

                try {
                    commandServer?.resetNetwork()
                } catch (e: Exception) {
                    Log.w(TAG, "Network reset after loss failed", e)
                }
            }

            override fun onLinkPropertiesChanged(
                network: Network,
                linkProperties: android.net.LinkProperties
            ) {
                if (network != underlyingNetwork) return

                Log.i(
                    TAG,
                    "Physical link properties changed: " +
                        "${linkProperties.interfaceName}, mtu=${linkProperties.mtu}"
                )
                publishDefaultInterface(defaultInterfaceListener)

                try {
                    commandServer?.resetNetwork()
                } catch (e: Exception) {
                    Log.w(TAG, "Network reset after link change failed", e)
                }
            }
        }

        ensureNotStopping()
        try {
            connectivity.registerDefaultNetworkCallback(callback)
            synchronized(lifecycleLock) {
                if (stopRequested) {
                    try { connectivity.unregisterNetworkCallback(callback) } catch (_: Exception) {}
                    throw CancellationException("Stopped during network callback registration")
                }
                networkCallback = callback
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "Network monitor unavailable", e)
        }
    }

    override fun openTun(options: TunOptions): Int {
        markStage("openTun.enter")
        ensureNotStopping()
        val requestedMtu = options.getMTU().coerceIn(576, 1500)
        val builder = Builder()
            .setSession("Shadow War")
            .setMtu(requestedMtu)
            .setBlocking(false)

        Log.i(TAG, "Requesting Android VPN Builder MTU=$requestedMtu")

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

        val allowedPackages = options.getIncludePackage()
            ?: throw IllegalStateException("Missing include_package filter; refusing device-wide VPN")
        var allowedCount = 0
        while (allowedPackages.hasNext()) {
            val allowedPackage = allowedPackages.next()
            if (allowedPackage.isBlank()) {
                throw IllegalStateException("Empty package in VPN allow-list")
            }
            builder.addAllowedApplication(allowedPackage)
            allowedCount++
        }
        if (allowedCount == 0) {
            throw IllegalStateException("Empty VPN allow-list; refusing device-wide routing")
        }
        Log.i(TAG, "Android VPN allow-list applied: $allowedCount package(s)")

        // This service does not bind protected sockets to a specific Network.
        // Android therefore uses the system default underlay; do not call
        // setUnderlyingNetworks() before the VPN is established.
        val descriptor = builder.establish()
            ?: throw IllegalStateException("Android could not establish VPN interface")

        synchronized(lifecycleLock) {
            if (stopRequested) {
                try { descriptor.close() } catch (_: Exception) {}
                throw CancellationException("Stopped while establishing TUN")
            }
            val previousTunnel = tunnel
            tunnel = descriptor
            appliedTunnelMtu = requestedMtu
            lastOpenedMtu = requestedMtu

            // Persist only the MTU that Android has successfully established.
            // Keep the automatic-routing package placeholder untouched.
            val mtuPattern = Regex("\"mtu\"\\s*:\\s*\\d+")
            if (mtuPattern.containsMatchIn(configTemplate)) {
                configTemplate = mtuPattern.replace(
                    configTemplate,
                    "\"mtu\": $requestedMtu"
                )
            }

            tunGeneration++
            if (tunnelStartedAtWall == 0L) {
                tunnelStartedAtWall = System.currentTimeMillis()
            }
            try { previousTunnel?.close() } catch (closeError: Exception) {
                Log.w(TAG, "Previous TUN close warning", closeError)
            }
        }
        Log.i(TAG, "Android VPN interface established; confirmed MTU=$requestedMtu")
        updateNotification("Tunnel active • MTU $requestedMtu")
        return descriptor.fd
    }

    override fun usePlatformAutoDetectInterfaceControl() = true

    override fun autoDetectInterfaceControl(fd: Int) {
        if (!protect(fd)) {
            throw IllegalStateException("Could not protect engine network socket")
        }
    }

    override fun getInterfaces(): NetworkInterfaceIterator {
        // Never use activeNetwork here: after VPN establishment it may be tun0.
        val active = underlyingNetwork
        val caps = active?.let { connectivity.getNetworkCapabilities(it) }
        val props = active?.let { connectivity.getLinkProperties(it) }
        val physicalName = props?.interfaceName.orEmpty()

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
            ?.mapNotNull { it.gateway?.hostAddress?.substringBefore('%') }
            ?: emptyList()

        val interfaces = try {
            val enumeration = AndroidNetworkInterface.getNetworkInterfaces()
            if (enumeration == null) emptyList()
            else Collections.list(enumeration).mapNotNull { item ->
                try {
                    val isPhysical = physicalName.isNotBlank() &&
                        item.name == physicalName

                    io.nekohasekai.libbox.NetworkInterface().apply {
                        setName(item.name)
                        setIndex(item.index)
                        setMTU(item.mtu.coerceAtLeast(0))
                        setType(if (isPhysical) type else Libbox.InterfaceTypeOther)
                        setFlags(if (item.isUp) 1 else 0)
                        setMetered(
                            isPhysical &&
                            caps?.hasCapability(
                                NetworkCapabilities.NET_CAPABILITY_NOT_METERED
                            ) != true
                        )

                        val addresses = item.interfaceAddresses.mapNotNull {
                            val rawHost = it.address?.hostAddress
                                ?: return@mapNotNull null
                            val host = rawHost.substringBefore('%')
                            "$host/${it.networkPrefixLength}"
                        }

                        setAddresses(LibboxStrings(addresses))
                        setDNSServer(LibboxStrings(if (isPhysical) dns else emptyList()))
                        setGateway(LibboxStrings(if (isPhysical) gateways else emptyList()))
                    }
                } catch (e: Exception) {
                    Log.w(TAG, "Interface inspection failed", e)
                    null
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "Network interface enumeration failed", e)
            emptyList()
        }

        Log.i(TAG, "Physical interface=$physicalName, interfaces=${interfaces.size}")
        return LibboxInterfaces(interfaces)
    }

    private fun publishDefaultInterface(listener: InterfaceUpdateListener?) {
        if (listener == null) return

        try {
            val network = underlyingNetwork
            val props = network?.let {
                try { connectivity.getLinkProperties(it) } catch (_: Exception) { null }
            }
            val name = props?.interfaceName.orEmpty()
            val index = try {
                AndroidNetworkInterface.getByName(name)?.index ?: 0
            } catch (_: Exception) {
                0
            }

            listener.updateDefaultInterface(name, index, false, false)
            listener.updateNetworkPath(name)
            Log.i(TAG, "Default interface updated: $name index=$index")
        } catch (e: Exception) {
            Log.w(TAG, "Default interface update failed", e)
        }
    }

    override fun startDefaultInterfaceMonitor(listener: InterfaceUpdateListener) {
        defaultInterfaceListener = listener
        publishDefaultInterface(listener)
    }

    override fun closeDefaultInterfaceMonitor(listener: InterfaceUpdateListener) {
        if (defaultInterfaceListener === listener) {
            defaultInterfaceListener = null
        }
    }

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
        // Whole-device routing is configured by VPN routes, not owner lookup.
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
        requestStopEngine()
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
        val report = "STAGE: $stage\nTYPE: ${error.javaClass.name}\n${writer}\n"

        Log.e(TAG, report, error)

        try {
            File(filesDir, "engine-crash.txt").appendText(report)
        } catch (writeError: Throwable) {
            Log.e(TAG, "Could not save engine crash report", writeError)
        }
    }

    private fun requestStopEngine() {
        stopForegroundRoutingMonitor()
        val worker: Thread?
        val server: CommandServer?
        val descriptor: ParcelFileDescriptor?
        val callback: ConnectivityManager.NetworkCallback?
        val startupInProgress: Boolean
        synchronized(lifecycleLock) {
            if (stopRequested) return
            stopRequested = true
            startupInProgress = engineStarting
            worker = startupThread
            server = commandServer
            commandServer = null
            descriptor = tunnel
            tunnel = null
            callback = networkCallback
            networkCallback = null
        }

        try { worker?.interrupt() } catch (_: Exception) {}
        closeResources(server, descriptor, callback)
        if (!startupInProgress) finishStop()
        else Log.i(TAG, "Stop requested; waiting for startup worker to unwind")
    }

    private fun finishStop(publishStopped: Boolean = true) {
        val server: CommandServer?
        val descriptor: ParcelFileDescriptor?
        val callback: ConnectivityManager.NetworkCallback?
        synchronized(lifecycleLock) {
            stopRequested = true
            engineStarting = false
            startupThread = null
            server = commandServer
            commandServer = null
            descriptor = tunnel
            tunnel = null
            callback = networkCallback
            networkCallback = null
        }
        closeResources(server, descriptor, callback)
        if (publishStopped) publish("STOPPED")
        try { stopForeground(STOP_FOREGROUND_REMOVE) } catch (_: Exception) {}
        stopSelf()
    }

    private fun closeResources(
        server: CommandServer?,
        descriptor: ParcelFileDescriptor?,
        callback: ConnectivityManager.NetworkCallback?
    ) {
        try { server?.closeService() } catch (e: Exception) {
            Log.w(TAG, "Engine close error", e)
        }
        try { server?.close() } catch (_: Exception) {}
        try { descriptor?.close() } catch (_: Exception) {}
        callback?.let {
            try { connectivity.unregisterNetworkCallback(it) } catch (_: Exception) {}
        }
    }

    private fun publish(state: String) {
        getSharedPreferences("shadowwar_engine_state", MODE_PRIVATE)
            .edit()
            .putString(EXTRA_STATE, state)
            .putInt(EXTRA_TUNNEL_MTU, appliedTunnelMtu)
            .putString(EXTRA_MTU_STATUS, mtuProbeStatus)
            .putString(EXTRA_ACTIVE_PACKAGE, activeRoutedPackage)
            .apply()

        sendBroadcast(
            Intent(ACTION_STATE)
                .setPackage(packageName)
                .putExtra(EXTRA_STATE, state)
                .putExtra(EXTRA_TUNNEL_MTU, appliedTunnelMtu)
                .putExtra(EXTRA_MTU_STATUS, mtuProbeStatus)
                .putExtra(EXTRA_ACTIVE_PACKAGE, activeRoutedPackage)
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

        val appText = activeRoutedPackage.ifBlank { "Waiting for foreground app" }
        val mtuText = if (appliedTunnelMtu > 0) {
            "$appliedTunnelMtu bytes"
        } else {
            "not yet confirmed"
        }
        val detail = "$message • App: $appText • TUN MTU: $mtuText"
        val startedAt = tunnelStartedAtWall
        val notificationTime = if (startedAt > 0L) startedAt else System.currentTimeMillis()

        return if (Build.VERSION.SDK_INT >= 26) {
            Notification.Builder(this, CHANNEL)
                .setContentTitle("SHADOW WAR • VPN ENGINE")
                .setContentText(detail)
                .setStyle(Notification.BigTextStyle().bigText(detail))
                .setSmallIcon(android.R.drawable.stat_sys_upload_done)
                .setContentIntent(open)
                .setWhen(notificationTime)
                .setUsesChronometer(startedAt > 0L)
                .setOngoing(true)
                .build()
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this)
                .setContentTitle("SHADOW WAR • VPN ENGINE")
                .setContentText(detail)
                .setStyle(Notification.BigTextStyle().bigText(detail))
                .setSmallIcon(android.R.drawable.stat_sys_upload_done)
                .setContentIntent(open)
                .setWhen(notificationTime)
                .setUsesChronometer(startedAt > 0L)
                .setOngoing(true)
                .build()
        }
    }

    private fun updateNotification(message: String) {
        getSystemService(NotificationManager::class.java)
            .notify(NOTIFICATION_ID, buildNotification(message))
    }

    override fun onRevoke() {
        Log.w(TAG, "VPN permission revoked by system/user")
        requestStopEngine()
        super.onRevoke()
    }

    override fun onDestroy() {
        stopForegroundRoutingMonitor()
        mtuWatchTask?.cancel(true)
        mtuExecutor.shutdownNow()
        routingExecutor.shutdownNow()
        val server: CommandServer?
        val descriptor: ParcelFileDescriptor?
        val callback: ConnectivityManager.NetworkCallback?
        synchronized(lifecycleLock) {
            stopRequested = true
            startupThread?.interrupt()
            server = commandServer
            commandServer = null
            descriptor = tunnel
            tunnel = null
            callback = networkCallback
            networkCallback = null
        }
        closeResources(server, descriptor, callback)
        super.onDestroy()
    }
}
