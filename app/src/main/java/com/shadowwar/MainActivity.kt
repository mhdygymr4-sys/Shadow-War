package com.shadowwar

import android.app.Activity
import android.app.AppOpsManager
import android.provider.Settings
import android.os.Bundle
import android.os.SystemClock
import android.os.Looper
import android.content.Context
import android.content.Intent
import android.graphics.*
import android.graphics.drawable.GradientDrawable
import android.net.*
import android.net.VpnService
import android.os.Build
import android.content.BroadcastReceiver
import android.content.IntentFilter
import android.view.*
import android.view.animation.*
import android.widget.*
import java.net.*
import java.io.File
import java.util.ArrayDeque
import java.util.Date
import java.util.Locale
import java.text.SimpleDateFormat
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import kotlin.math.*

private const val BG = 0xFF050B14.toInt()
private const val PANEL = 0xCC101D31.toInt()
private const val GREEN = 0xFF39FF91.toInt()
private const val MUTED = 0xFF9AB9D2.toInt()
private const val WHITE = 0xFFEAF7FF.toInt()

data class Result(
    val name: String,
    val ip: String,
    val ms: Long?,
    val successes: Int = 0,
    val attempts: Int = 0
)

private data class MonitorSnapshot(
    val tcp50: Long?,
    val tcp95: Long?,
    val dns50: Long?,
    val dns95: Long?,
    val tcpDeltaMedian: Long?,
    val tcpFailureRate: Int,
    val dnsFailureRate: Int,
    val udpStun50: Long?,
    val udpStunFailureRate: Int
)

class MainActivity : Activity() {
    private val executor = Executors.newSingleThreadExecutor()
    private val dnsExecutor = Executors.newFixedThreadPool(4)
    private val monitorExecutor = Executors.newSingleThreadScheduledExecutor()
    private val routeExecutor = Executors.newSingleThreadScheduledExecutor()
    private val stunRandom = java.security.SecureRandom()
    @Volatile private var routeCheckTask: ScheduledFuture<*>? = null
    @Volatile private var previousTunCounters: Triple<Long, Long, Long>? = null
    @Volatile private var monitorTask: ScheduledFuture<*>? = null
    @Volatile private var latestTunRate = "TUN rate: waiting for counters"
    @Volatile private var lastRouteStatus = ""
    private val monitorLock = Any()
    private val monitorSuccess = ArrayDeque<Boolean>()
    private val udpDnsSuccess = ArrayDeque<Boolean>()
    private val udpStunSuccess = ArrayDeque<Boolean>()
    private val tcpSamples = ArrayDeque<Long>()
    private val udpDnsSamples = ArrayDeque<Long>()
    private val udpStunSamples = ArrayDeque<Long>()
    private lateinit var state: TextView
    private lateinit var dns: TextView
    private lateinit var tcp: TextView
    private lateinit var mtu: TextView
    private lateinit var transportMtu: TextView
    private lateinit var monitor: TextView
    private lateinit var log: TextView
    private lateinit var logScroll: ScrollView
    private val liveEvents = ArrayDeque<String>()
    private lateinit var radar: Radar
    private lateinit var start: Button
    @Volatile private var activityVisible = false
    private var engineActive = false
    private var engineStartingUi = false
    private var receiverRegistered = false
    private var bestDnsIp = "1.1.1.1"
    @Volatile private var appliedTunnelMtuUi = 0
    @Volatile private var mtuProbeStatusUi = "MTU probe: waiting"
    private var pendingUsageAccess = false
    private lateinit var routingModeText: TextView
    private lateinit var trafficProof: TextView
    @Volatile private var routedPackageUi = ""
    @Volatile private var previousUidTraffic: Pair<Long, Long>? = null
    private val vpnRequestCode = 7102

    private val engineReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            val value = intent?.getStringExtra(VpnEngineService.EXTRA_STATE) ?: return
            when {
                value == "ENGINE_STARTED" || value == "ACTIVE" -> {
                    engineActive = true
                    engineStartingUi = false
                    state.text = "VPN STARTED / TRAFFIC UNVERIFIED"
                    start.text = "STOP ENGINE"
                    start.isEnabled = true
                    val appliedMtu =
                        intent?.getIntExtra(VpnEngineService.EXTRA_TUNNEL_MTU, 0) ?: 0
                    val mtuStatus =
                        intent?.getStringExtra(VpnEngineService.EXTRA_MTU_STATUS).orEmpty()
                    routedPackageUi =
                        intent?.getStringExtra(VpnEngineService.EXTRA_ACTIVE_PACKAGE).orEmpty()
                    previousUidTraffic = null

                    if (appliedMtu > 0) {
                        appliedTunnelMtuUi = appliedMtu
                        mtu.text = "TUN MTU (applied): $appliedMtu bytes\n$mtuStatus"
                        transportMtu.text = "TCP MTU (configured): $appliedMtu bytes\nUDP MTU (configured): $appliedMtu bytes\nShared Android TUN MTU • not game-server MTU"
                        addLog("TUN MTU applied by Android VPN Builder: $appliedMtu")
                        addLog(mtuStatus)
                    }

                    addLog("VPN service started; foreground-app routing configured, traffic not yet verified.")
                    startNetworkMonitor()
                    startVpnRouteVerification()
                }
                value == "APP_ROUTED" -> {
                    val routed = intent?.getStringExtra(VpnEngineService.EXTRA_ACTIVE_PACKAGE).orEmpty()
                    if (routed.isNotBlank()) {
                        routedPackageUi = routed
                        previousUidTraffic = null
                        routingModeText.text = "Routing: $routed"
                        addLog("Foreground route changed: $routed")
                    }
                }
                value == "MTU_APPLIED" || value == "MTU_PENDING" ||
                    value == "MTU_SCANNING" -> {
                    val appliedMtu =
                        intent?.getIntExtra(VpnEngineService.EXTRA_TUNNEL_MTU, 0) ?: 0
                    val mtuStatus =
                        intent?.getStringExtra(VpnEngineService.EXTRA_MTU_STATUS).orEmpty()
                    if (appliedMtu > 0) {
                        appliedTunnelMtuUi = appliedMtu
                        mtu.text = "TUN MTU (confirmed): $appliedMtu bytes\\n$mtuStatus"
                        transportMtu.text =
                            "TCP MTU: $appliedMtu bytes\\nUDP MTU: $appliedMtu bytes\\nShared Android TUN MTU"
                    } else {
                        mtu.text = "TUN MTU: awaiting confirmation\\n$mtuStatus"
                    }
                    addLog(mtuStatus)
                }
                value == "STARTING" -> {
                    engineStartingUi = true
                    state.text = "STARTING REAL VPN ENGINE..."
                    start.text = "CANCEL / STOP"
                    start.isEnabled = true
                }
                value.startsWith("ERROR") -> {
                    appliedTunnelMtuUi = 0
                    transportMtu.text = "TCP MTU: --\nUDP MTU: --\nShared Android TUN MTU • inactive"
                    engineActive = false
                    engineStartingUi = false
                    state.text = value
                    start.text = "RETRY ENGINE"
                    start.isEnabled = true
                    stopNetworkMonitor()
                    stopVpnRouteVerification()
                    addLog(value)
                }
                value == "STOPPED" -> {
                    appliedTunnelMtuUi = 0
                    transportMtu.text = "TCP MTU: --\nUDP MTU: --\nShared Android TUN MTU • inactive"
                    engineActive = false
                    engineStartingUi = false
                    state.text = "ENGINE STOPPED"
                    start.text = "START ADAPTIVE SCAN"
                    start.isEnabled = true
                    stopNetworkMonitor()
                    stopVpnRouteVerification()
                    monitor.text = "Monitor idle • start engine to measure"
                    addLog("VPN engine stopped.")
                }
            }
        }
    }

    private fun d(n: Int) = (n * resources.displayMetrics.density).toInt()

    private fun label(s: String, size: Float, color: Int = WHITE, bold: Boolean = false) =
        TextView(this).apply {
            text = s
            textSize = size
            setTextColor(color)
            if (bold) setTypeface(null, Typeface.BOLD)
        }


    private fun sectionHeader(title: String, symbol: String): LinearLayout =
        LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = android.view.Gravity.CENTER_VERTICAL

            val iconFrame = TextView(this@MainActivity).apply {
                text = symbol
                textSize = 15f
                gravity = android.view.Gravity.CENTER
                setTextColor(GREEN)
                background = GradientDrawable().apply {
                    setColor(0x2239FF91)
                    cornerRadius = d(7).toFloat()
                    setStroke(d(1), 0x9939FF91.toInt())
                }
            }
            addView(iconFrame, LinearLayout.LayoutParams(d(27), d(25)))

            val heading = label(title, 8f, GREEN, true)
            val headingParams = LinearLayout.LayoutParams(
                0, -2, 1f
            )
            headingParams.marginStart = d(7)
            addView(heading, headingParams)
        }

    private fun glass(): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(d(13), d(10), d(13), d(10))
        background = GradientDrawable(
            GradientDrawable.Orientation.TL_BR,
            intArrayOf(0xD91A3552.toInt(), 0xC9091729.toInt())
        ).apply {
            cornerRadius = d(15).toFloat()
            setStroke(d(1), 0x9939FF91.toInt())
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.statusBarColor = BG
        window.navigationBarColor = BG
        window.setFlags(
            android.view.WindowManager.LayoutParams.FLAG_FULLSCREEN,
            android.view.WindowManager.LayoutParams.FLAG_FULLSCREEN
        )
        @Suppress("DEPRECATION")
        window.decorView.systemUiVisibility = (
            View.SYSTEM_UI_FLAG_FULLSCREEN or
            View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or
            View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY or
            View.SYSTEM_UI_FLAG_LAYOUT_STABLE
        )
        createUi()
        showNetwork()
        val filter = IntentFilter(VpnEngineService.ACTION_STATE)
        if (Build.VERSION.SDK_INT >= 33) {
            registerReceiver(engineReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            @Suppress("DEPRECATION")
            registerReceiver(engineReceiver, filter)
        }
        receiverRegistered = true
    }

    private fun createUi() {
        val frame = FrameLayout(this).apply {
            background = GradientDrawable(
                GradientDrawable.Orientation.TL_BR,
                intArrayOf(0xFF030812.toInt(), 0xFF08182A.toInt(), 0xFF040A14.toInt())
            )
        }

        val rails = View(this).apply {
            background = GradientDrawable(
                GradientDrawable.Orientation.TOP_BOTTOM,
                intArrayOf(0x332D9CCB, 0x002D9CCB, 0x222D9CCB)
            )
        }
        frame.addView(rails, FrameLayout.LayoutParams(-1, d(3), Gravity.TOP))

        val content = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(d(14), d(9), d(14), d(9))
        }

        // LEFT: identity, routing and actual live event stream.
        val left = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        left.addView(label("SHADOW WAR", 23f, WHITE, true))
        left.addView(label("BUILD #47  •  COMMIT e277ec6", 10f, MUTED, true))
        left.addView(label("BASELINE RUN47", 9f, MUTED))
        left.addView(label("ADAPTIVE NETWORK SYSTEM", 8f, GREEN, true))

        val accent = View(this).apply { setBackgroundColor(GREEN) }
        val accentParams = LinearLayout.LayoutParams(d(42), d(2))
        accentParams.topMargin = d(7)
        accentParams.bottomMargin = d(7)
        left.addView(accent, accentParams)

        val routeCard = glass()
        routeCard.addView(sectionHeader("ACTIVE ROUTING", "⇄"))
        routeCard.addView(label("FOREGROUND APP", 12f, WHITE, true))
        routingModeText = label("Waiting for active app…", 9f, MUTED)
        routeCard.addView(routingModeText)
        left.addView(routeCard, LinearLayout.LayoutParams(-1, -2))

        val systemLine = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(d(10), d(6), d(10), d(6))
            background = GradientDrawable().apply {
                setColor(0x66101F32)
                cornerRadius = d(9).toFloat()
                setStroke(d(1), 0x553F9CC7)
            }
        }
        systemLine.addView(
            label("ANDROID 28+", 8f, MUTED, true),
            LinearLayout.LayoutParams(0, -2, 1f)
        )
        systemLine.addView(label("ARM64", 8f, GREEN, true))
        val systemParams = LinearLayout.LayoutParams(-1, -2)
        systemParams.topMargin = d(6)
        left.addView(systemLine, systemParams)

        val liveCard = glass().apply {
            setPadding(d(10), d(8), d(10), d(7))
        }
        val liveHeader = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val liveDot = View(this).apply {
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(0xFF5BE6C4.toInt())
            }
        }
        liveHeader.addView(liveDot, LinearLayout.LayoutParams(d(7), d(7)))
        val liveTitleParams = LinearLayout.LayoutParams(0, -2, 1f)
        liveTitleParams.marginStart = d(6)
        liveHeader.addView(label("LIVE MONITOR", 9f, WHITE, true), liveTitleParams)
        liveHeader.addView(label("REAL DATA", 7f, GREEN, true))
        liveCard.addView(liveHeader)

        log = label("Waiting for app and network events…", 8f, 0xFFD4E8F5.toInt())
        log.typeface = Typeface.MONOSPACE
        log.setLineSpacing(d(2).toFloat(), 1f)

        logScroll = ScrollView(this).apply {
            isFillViewport = true
            overScrollMode = View.OVER_SCROLL_IF_CONTENT_SCROLLS
            addView(log, FrameLayout.LayoutParams(-1, -2))
        }
        val feedParams = LinearLayout.LayoutParams(-1, 0, 1f)
        feedParams.topMargin = d(6)
        liveCard.addView(logScroll, feedParams)

        val footParams = LinearLayout.LayoutParams(-1, -2)
        footParams.topMargin = d(5)
        liveCard.addView(
            label("ENGINE • ROUTE • DNS • TCP • UDP • TUN", 6.5f, MUTED, true),
            footParams
        )
        val liveParams = LinearLayout.LayoutParams(-1, 0, 1f)
        liveParams.topMargin = d(7)
        left.addView(liveCard, liveParams)

        // CENTER: diagnostic radar; it does not pretend to visualize packets.
        val center = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(d(4), d(2), d(4), d(2))
        }
        center.addView(label("NETWORK SCANNER", 12f, GREEN, true))
        center.addView(label("DEVICE CONNECTIVITY ANALYSIS", 7f, MUTED, true))
        radar = Radar(this).apply { minimumHeight = d(170) }
        center.addView(radar, LinearLayout.LayoutParams(-1, 0, 1f))
        center.addView(
            label("RADAR ANIMATION • NOT LIVE PACKET TRACKING", 7f, MUTED, true)
        )

        // RIGHT: existing measurements and existing Start/Stop actions.
        val right = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }

        val status = glass().apply {
            setPadding(d(11), d(7), d(11), d(7))
        }
        status.addView(sectionHeader("ENGINE STATUS", "◆"))
        state = label("STANDBY / WAITING", 11f, WHITE, true)
        status.addView(state)
        right.addView(status, LinearLayout.LayoutParams(-1, d(49)))

        val metrics = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
        }
        val dnsCard = glass().apply { setPadding(d(9), d(7), d(8), d(6)) }
        dnsCard.addView(sectionHeader("DNS ANALYSIS", "◎"))
        dns = label("Not tested", 8.5f, WHITE)
        dnsCard.addView(dns)
        metrics.addView(dnsCard, LinearLayout.LayoutParams(0, d(70), 1f))

        val tcpCard = glass().apply { setPadding(d(9), d(7), d(8), d(6)) }
        tcpCard.addView(sectionHeader("TCP CONNECT", "↔"))
        tcp = label("Not tested", 8.5f, WHITE)
        tcpCard.addView(tcp)
        val tcpParams = LinearLayout.LayoutParams(0, d(70), 1f)
        tcpParams.marginStart = d(6)
        metrics.addView(tcpCard, tcpParams)

        val metricsParams = LinearLayout.LayoutParams(-1, d(70))
        metricsParams.topMargin = d(6)
        right.addView(metrics, metricsParams)

        val networkCard = glass().apply {
            setPadding(d(11), d(7), d(11), d(6))
        }
        networkCard.addView(sectionHeader("NETWORK INTELLIGENCE", "▦"))
        mtu = label("Reading interface…", 8.5f, WHITE)
        networkCard.addView(mtu)
        transportMtu = label(
            "TCP MTU: --\nUDP MTU: --\nShared Android TUN MTU • inactive",
            8f, WHITE
        )
        transportMtu.setLineSpacing(d(1).toFloat(), 1f)
        networkCard.addView(transportMtu)
        monitor = label("Monitor idle • start engine to measure", 8f, MUTED)
        monitor.setLineSpacing(d(1).toFloat(), 1f)
        networkCard.addView(monitor)
        trafficProof = label(
            "APP FLOW: waiting for routed app and UID counters",
            7.2f, MUTED
        )
        trafficProof.setLineSpacing(d(1).toFloat(), 1f)
        networkCard.addView(trafficProof)
        val networkParams = LinearLayout.LayoutParams(-1, d(190))
        networkParams.topMargin = d(6)
        right.addView(networkCard, networkParams)

        start = Button(this).apply {
            text = "START ADAPTIVE SCAN"
            textSize = 11f
            isAllCaps = false
            setTextColor(0xFF03111C.toInt())
            typeface = Typeface.DEFAULT_BOLD
            elevation = d(5).toFloat()
            background = GradientDrawable(
                GradientDrawable.Orientation.LEFT_RIGHT,
                intArrayOf(0xFF16D978.toInt(), 0xFF8CFFC1.toInt())
            ).apply {
                cornerRadius = d(10).toFloat()
                setStroke(d(1), 0xFF39FF91.toInt())
            }
            setOnClickListener {
                if (engineActive || engineStartingUi) stopEngine() else runDiagnostics()
            }
        }
        val buttonParams = LinearLayout.LayoutParams(-1, d(42))
        buttonParams.topMargin = d(7)
        right.addView(start, buttonParams)

        val leftParams = LinearLayout.LayoutParams(0, -1, 0.96f)
        leftParams.marginEnd = d(10)
        content.addView(left, leftParams)

        val centerParams = LinearLayout.LayoutParams(0, -1, 1.08f)
        centerParams.marginEnd = d(10)
        content.addView(center, centerParams)

        content.addView(right, LinearLayout.LayoutParams(0, -1, 1.04f))
        frame.addView(content, FrameLayout.LayoutParams(-1, -1))
        setContentView(frame)
    }

    private fun addLog(message: String) {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            runOnUiThread { addLog(message) }
            return
        }
        val stamp = SimpleDateFormat("HH:mm:ss", Locale.US).format(Date())
        liveEvents.addLast("[$stamp] $message")
        while (liveEvents.size > 24) liveEvents.removeFirst()
        log.text = liveEvents.joinToString("\n")
        logScroll.post { logScroll.fullScroll(View.FOCUS_DOWN) }
    }

    private fun showNetwork() {
        try {
            val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
            val physical = cm.allNetworks.firstOrNull { network ->
                cm.getNetworkCapabilities(network)?.hasTransport(
                    NetworkCapabilities.TRANSPORT_VPN
                ) != true
            }
            val caps = physical?.let { cm.getNetworkCapabilities(it) }
            val lp = physical?.let { cm.getLinkProperties(it) }
            val type = when {
                caps?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true -> "Wi-Fi"
                caps?.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) == true -> "Mobile"
                else -> "Unknown"
            }
            val underlayMtu = lp?.mtu?.toString() ?: "Unavailable"
            mtu.text = if (appliedTunnelMtuUi > 0) {
                "TUN MTU (service-applied): $appliedTunnelMtuUi bytes\nPhysical underlay: $type • MTU $underlayMtu\n$mtuProbeStatusUi"
            } else {
                "Physical underlay: $type\nUnderlay MTU: $underlayMtu\nTUN MTU: not active"
            }

            transportMtu.text = if (appliedTunnelMtuUi > 0) {
                "TCP MTU (configured): $appliedTunnelMtuUi bytes\n" +
                    "UDP MTU (configured): $appliedTunnelMtuUi bytes\n" +
                    "One shared Android TUN MTU • not game-server MTU"
            } else {
                "TCP MTU: --\nUDP MTU: --\nShared Android TUN MTU • inactive"
            }
        } catch (_: Exception) {
            mtu.text = "Network information unavailable"
        }
    }

    private fun runDiagnostics() {
        start.isEnabled = false
        state.text = "ANALYZING NETWORK…"
        radar.scanning = true
        radar.invalidate()
        addLog("Starting device network diagnostics.")

        executor.execute {
            val results = dnsTests()
            val tcpResult = tcpTest()
            runOnUiThread {
                val best = results.filter { it.ms != null && it.attempts > 0 && it.successes * 4 >= it.attempts * 3 }
                    .sortedWith(compareByDescending<Result> { it.successes }
                        .thenBy { it.ms ?: Long.MAX_VALUE })
                    .firstOrNull()
                bestDnsIp = best?.ip ?: "1.1.1.1"
                dns.text = best?.let {
                    "${it.name}\nMedian ${it.ms} ms • ${it.successes}/${it.attempts} OK\n${it.ip}"
                } ?: "No valid DNS response; using Cloudflare fallback"
                tcp.text = tcpResult
                radar.scanning = false
                radar.invalidate()
                start.isEnabled = true
                addLog(best?.let {
                    "Selected DNS: ${it.name} (median ${it.ms} ms, ${it.successes}/${it.attempts} valid)"
                } ?: "DNS tests failed; using fallback 1.1.1.1.")
                addLog("TCP connect baseline (not game ping): $tcpResult")
                addLog("MTU uses IPv4 ICMP DF estimation when available; this is not game UDP path MTU.")
                addLog("DNS/TCP measurements are connectivity checks, not in-game ping.")
                requestVpnPermission()
            }
        }
    }

    // TCP and UDP-DNS probes are diagnostic baselines, NOT game-server ping.
    // Delta between TCP samples is explicitly not labelled as UDP jitter.
    private fun startNetworkMonitor() {
        if (!activityVisible || !engineActive) return
        if (monitorTask?.isCancelled == false && monitorTask?.isDone == false) return

        synchronized(monitorLock) {
            monitorSuccess.clear()
            udpDnsSuccess.clear()
            udpStunSuccess.clear()
            tcpSamples.clear()
            udpDnsSamples.clear()
            udpStunSamples.clear()
            latestTunRate = "TUN rate: waiting for counters"
        }

        monitor.text = "Sampling TCP + UDP-DNS + UDP-STUN stability..."
        monitorTask = monitorExecutor.scheduleWithFixedDelay({
            if (!activityVisible || !engineActive || Thread.currentThread().isInterrupted) {
                return@scheduleWithFixedDelay
            }

            val targets = listOf("1.1.1.1", "8.8.8.8")
            val results = targets.map { host -> tcpProbe(host, 443) }

            if (!activityVisible || !engineActive || Thread.currentThread().isInterrupted) {
                return@scheduleWithFixedDelay
            }

            val cycleRtt = results.filterNotNull()
                .takeIf { it.isNotEmpty() }?.average()?.toLong()
            val udpDns = udpDnsProbe(bestDnsIp)

            if (!activityVisible || !engineActive || Thread.currentThread().isInterrupted) {
                return@scheduleWithFixedDelay
            }

            val udpStun = udpStunProbe()

            if (!activityVisible || !engineActive || Thread.currentThread().isInterrupted) {
                return@scheduleWithFixedDelay
            }

            val snapshot = synchronized(monitorLock) {
                results.forEach { value -> monitorSuccess.addLast(value != null) }
                udpDnsSuccess.addLast(udpDns != null)
                udpStunSuccess.addLast(udpStun != null)
                if (cycleRtt != null) tcpSamples.addLast(cycleRtt)
                if (udpDns != null) udpDnsSamples.addLast(udpDns)
                if (udpStun != null) udpStunSamples.addLast(udpStun)

                while (monitorSuccess.size > 24) monitorSuccess.removeFirst()
                while (udpDnsSuccess.size > 24) udpDnsSuccess.removeFirst()
                while (udpStunSuccess.size > 24) udpStunSuccess.removeFirst()
                while (tcpSamples.size > 48) tcpSamples.removeFirst()
                while (udpDnsSamples.size > 24) udpDnsSamples.removeFirst()
                while (udpStunSamples.size > 24) udpStunSamples.removeFirst()

                val tcpValues = tcpSamples.toList()
                val dnsValues = udpDnsSamples.toList()
                val deltas = if (tcpValues.size >= 2) {
                    tcpValues.zipWithNext { a, b -> kotlin.math.abs(b - a) }
                } else emptyList()

                val tcpFailures = monitorSuccess.count { !it }
                val dnsFailures = udpDnsSuccess.count { !it }
                val stunFailures = udpStunSuccess.count { !it }
                MonitorSnapshot(
                    tcp50 = median(tcpValues),
                    tcp95 = percentile(tcpValues, 0.95),
                    dns50 = median(dnsValues),
                    dns95 = percentile(dnsValues, 0.95),
                    tcpDeltaMedian = median(deltas),
                    tcpFailureRate = if (monitorSuccess.isEmpty()) 0
                        else tcpFailures * 100 / monitorSuccess.size,
                    dnsFailureRate = if (udpDnsSuccess.isEmpty()) 0
                        else dnsFailures * 100 / udpDnsSuccess.size,
                    udpStun50 = median(udpStunSamples.toList()),
                    udpStunFailureRate = if (udpStunSuccess.isEmpty()) 0
                        else stunFailures * 100 / udpStunSuccess.size
                )
            }

            runOnUiThread {
                if (activityVisible && engineActive) {
                    monitor.text = buildString {
                        append("TCP avg p50/p95: ")
                        append(snapshot.tcp50?.toString() ?: "--")
                        append("/")
                        append(snapshot.tcp95?.toString() ?: "--")
                        append(" ms • TCP fail ")
                        append(snapshot.tcpFailureRate)
                        append("%\nUDP-DNS p50/p95: ")
                        append(snapshot.dns50?.toString() ?: "--")
                        append("/")
                        append(snapshot.dns95?.toString() ?: "--")
                        append(" ms • DNS fail ")
                        append(snapshot.dnsFailureRate)
                        append("%\nUDP-STUN p50: ")
                        append(snapshot.udpStun50?.let { "$it ms" } ?: "--")
                        append(" • no-response ")
                        append(snapshot.udpStunFailureRate)
                        append("%\nΔTCP median: ")
                        append(snapshot.tcpDeltaMedian?.let { "$it ms" } ?: "--")
                        val stability = (
                            (100 - snapshot.tcpFailureRate).coerceIn(0, 100) +
                            (100 - snapshot.dnsFailureRate).coerceIn(0, 100) +
                            (100 - snapshot.udpStunFailureRate).coerceIn(0, 100)
                        ) / 3
                        append("%\nSTABILITY: ")
                        append(stability)
                        append("% • TUN ")
                        append(latestTunRate)
                        append("\nTCP/UDP-DNS/STUN diagnostics • NOT GAME PING/JITTER")
                    }
                    addLog(
                        "SAMPLE • TCP p50 ${snapshot.tcp50?.let { "${it}ms" } ?: "--"} / " +
                        "p95 ${snapshot.tcp95?.let { "${it}ms" } ?: "--"} • " +
                        "UDP-DNS ${snapshot.dns50?.let { "${it}ms" } ?: "--"} • " +
                        "STUN ${snapshot.udpStun50?.let { "${it}ms" } ?: "--"} • " +
                        "TCP fail ${snapshot.tcpFailureRate}% / DNS fail ${snapshot.dnsFailureRate}%"
                    )
                }
            }
        }, 0, 10, TimeUnit.SECONDS)

        addLog("Monitor active: TCP percentiles + UDP DNS + TUN byte rate; not game ping.")
    }

    private fun median(values: List<Long>): Long? {
        if (values.isEmpty()) return null
        val sorted = values.sorted()
        val middle = sorted.size / 2
        return if (sorted.size % 2 == 0) {
            (sorted[middle - 1] + sorted[middle]) / 2
        } else sorted[middle]
    }

    private fun percentile(values: List<Long>, fraction: Double): Long? {
        if (values.isEmpty()) return null
        val sorted = values.sorted()
        val index = kotlin.math.ceil((sorted.size - 1) * fraction)
            .toInt().coerceIn(0, sorted.lastIndex)
        return sorted[index]
    }

    private fun udpDnsProbe(host: String): Long? {
        return try {
            val query = dnsQuery()
            DatagramSocket().use { socket ->
                socket.soTimeout = 1400
                val server = InetAddress.getByName(host)
                socket.connect(server, 53)

                val request = DatagramPacket(query, query.size, server, 53)
                val started = System.nanoTime()
                socket.send(request)

                val buffer = ByteArray(1500)
                val response = DatagramPacket(buffer, buffer.size)
                socket.receive(response)

                if (!isValidDnsResponse(buffer, response.length)) {
                    null
                } else {
                    (System.nanoTime() - started) / 1_000_000
                }
            }
        } catch (_: Exception) {
            null
        }
    }


    // RFC 5389 STUN Binding request. Diagnostic only; not game ping.
    private fun udpStunProbe(): Long? {
        return try {
            val server = InetAddress.getByName("stun.l.google.com")
            val port = 19302

            DatagramSocket().use { socket ->
                socket.soTimeout = 1800
                socket.connect(server, port)

                val transaction = ByteArray(12)
                stunRandom.nextBytes(transaction)

                val request = ByteArray(20)
                request[0] = 0
                request[1] = 1
                request[4] = 0x21
                request[5] = 0x12
                request[6] = 0xA4.toByte()
                request[7] = 0x42
                System.arraycopy(transaction, 0, request, 8, 12)

                val started = System.nanoTime()
                socket.send(DatagramPacket(request, request.size, server, port))

                val buffer = ByteArray(512)
                val response = DatagramPacket(buffer, buffer.size)
                socket.receive(response)

                val length = response.length
                if (response.address != server || response.port != port || length < 20) {
                    return@use null
                }

                fun u16(offset: Int): Int =
                    ((buffer[offset].toInt() and 0xff) shl 8) or
                    (buffer[offset + 1].toInt() and 0xff)

                val messageLength = u16(2)
                if (
                    u16(0) != 0x0101 ||
                    messageLength % 4 != 0 ||
                    messageLength != length - 20 ||
                    buffer[4] != 0x21.toByte() ||
                    buffer[5] != 0x12.toByte() ||
                    buffer[6] != 0xA4.toByte() ||
                    buffer[7] != 0x42.toByte() ||
                    !(0 until 12).all { buffer[8 + it] == transaction[it] }
                ) {
                    return@use null
                }

                var offset = 20
                val end = 20 + messageLength
                var mappedAddressFound = false

                while (offset < end) {
                    if (offset + 4 > end) return@use null

                    val type = u16(offset)
                    val attrLength = u16(offset + 2)
                    val paddedLength = (attrLength + 3) / 4 * 4

                    if (offset + 4 + paddedLength > end) return@use null

                    if (type == 0x0020 || type == 0x0001) {
                        if (attrLength < 4) return@use null

                        val family = buffer[offset + 5].toInt() and 0xff
                        val validAddressLength =
                            (family == 1 && attrLength == 8) ||
                            (family == 2 && attrLength == 20)

                        if (!validAddressLength) return@use null
                        mappedAddressFound = true
                    }

                    offset += 4 + paddedLength
                }

                if (!mappedAddressFound || offset != end) null
                else (System.nanoTime() - started) / 1_000_000
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun stopNetworkMonitor() {
        monitorTask?.cancel(true)
        monitorTask = null
        synchronized(monitorLock) {
            monitorSuccess.clear()
            udpDnsSuccess.clear()
            udpStunSuccess.clear()
            tcpSamples.clear()
            udpDnsSamples.clear()
            udpStunSamples.clear()
        }
    }

    // Read interface counters using sysfs first, then procfs as fallback.
    private fun readInterfaceCounters(iface: String): Pair<Long, Long>? {
        if (iface.isBlank()) return null

        val rx = runCatching {
            File("/sys/class/net/$iface/statistics/rx_bytes")
                .readText().trim().toLong()
        }.getOrNull()

        val tx = runCatching {
            File("/sys/class/net/$iface/statistics/tx_bytes")
                .readText().trim().toLong()
        }.getOrNull()

        if (rx != null && tx != null) return rx to tx

        return runCatching {
            val row = File("/proc/net/dev").useLines { lines ->
                lines.firstOrNull {
                    it.substringBefore(":").trim() == iface
                }
            } ?: return@runCatching null

            val fields = row.substringAfter(":").trim().split(Regex("\\s+"))
            if (fields.size < 16) return@runCatching null

            val procRx = fields[0].toLongOrNull() ?: return@runCatching null
            val procTx = fields[8].toLongOrNull() ?: return@runCatching null
            procRx to procTx
        }.getOrNull()
    }

    // Checks Android VPN default route and TUN byte counters.
    // This does not prove end-to-end delivery to game servers.
    // Read-only correlation only. UID counters do not prove packet ownership
    // inside the VPN; unsupported counters are explicitly reported as unknown.
    private fun readAppTrafficStatus(tunMoving: Boolean): String {
        val pkg = routedPackageUi
        if (pkg.isBlank()) {
            previousUidTraffic = null
            return "APP FLOW: unknown • no foreground package reported"
        }

        return try {
            val info = packageManager.getApplicationInfo(pkg, 0)
            val appName = packageManager.getApplicationLabel(info).toString()
            val uid = info.uid
            val rx = android.net.TrafficStats.getUidRxBytes(uid)
            val tx = android.net.TrafficStats.getUidTxBytes(uid)

            if (rx < 0L || tx < 0L) {
                previousUidTraffic = null
                "$appName • UID counters unavailable • app tunnel flow: unknown"
            } else {
                val previous = previousUidTraffic
                previousUidTraffic = rx to tx

                if (previous == null) {
                    "$appName • collecting UID baseline • app tunnel flow: unknown"
                } else {
                    val uidMoving = rx > previous.first || tx > previous.second
                    val status = when {
                        uidMoving && tunMoving ->
                            "UID + TUN activity observed together; not packet-level proof"
                        uidMoving ->
                            "UID traffic observed; matching TUN activity not observed"
                        tunMoving ->
                            "TUN activity observed; this app's UID traffic not confirmed"
                        else ->
                            "No matching UID/TUN activity observed in this sample"
                    }
                    "$appName • UID RX ${rx - previous.first} B / TX ${tx - previous.second} B\n$status"
                }
            }
        } catch (_: Exception) {
            previousUidTraffic = null
            "$pkg • UID statistics unavailable • app tunnel flow: unknown"
        }
    }

    private fun startVpnRouteVerification() {
        if (!activityVisible || !engineActive) return
        routeCheckTask?.cancel(true)
        previousTunCounters = null
        lastRouteStatus = ""
        state.text = "VPN STARTED / VERIFYING ROUTE"

        routeCheckTask = routeExecutor.scheduleWithFixedDelay({
            if (!activityVisible || !engineActive || Thread.currentThread().isInterrupted) {
                return@scheduleWithFixedDelay
            }
            try {
                val cm = getSystemService(
                    Context.CONNECTIVITY_SERVICE
                ) as ConnectivityManager

                // Find VPN independently of activeNetwork.
                // Shadow War may be excluded from its own per-app VPN.
                val vpnNetwork = cm.allNetworks.firstOrNull { network ->
                    cm.getNetworkCapabilities(network)
                        ?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true
                }

                val caps = vpnNetwork?.let {
                    cm.getNetworkCapabilities(it)
                }
                val props = vpnNetwork?.let {
                    cm.getLinkProperties(it)
                }

                val isVpn = vpnNetwork != null
                val iface = props?.interfaceName.orEmpty()

                val hasDefaultRoute =
                    props?.routes?.any { it.isDefaultRoute } == true

                val netIf = if (iface.isNotBlank())
                    runCatching { NetworkInterface.getByName(iface) }.getOrNull()
                else null

                // null means state is unknown, not that the interface is down.
                val interfaceUp = runCatching { netIf?.isUp }.getOrNull()
                val counters = readInterfaceCounters(iface)

                val now = SystemClock.elapsedRealtime()
                val current = counters?.let {
                    Triple(it.first, it.second, now)
                }

                val prior = previousTunCounters

                val moving = current != null && prior != null &&
                    (current.first > prior.first ||
                     current.second > prior.second)

                val appFlowStatus = readAppTrafficStatus(moving)

                if (current != null) {
                    if (prior != null) {
                        val elapsed = (current.third - prior.third).coerceAtLeast(1L)
                        val rxRate = (((current.first - prior.first).coerceAtLeast(0L) * 1000L) / elapsed) / 1024L
                        val txRate = (((current.second - prior.second).coerceAtLeast(0L) * 1000L) / elapsed) / 1024L
                        latestTunRate = "TUN RX ${rxRate} / TX ${txRate} KB/s"
                    }
                    previousTunCounters = current
                } else {
                    latestTunRate = "TUN counters unavailable"
                }

                val message = when {
                    !isVpn ->
                        "VPN NETWORK NOT FOUND"

                    !hasDefaultRoute ->
                        "VPN NETWORK FOUND / DEFAULT ROUTE NOT CONFIRMED"

                    interfaceUp == false ->
                        "VPN ROUTE FOUND / INTERFACE DOWN"

                    moving ->
                        "VPN ROUTE + TUN DATA FLOW VERIFIED"

                    current == null ->
                        "VPN ROUTE VERIFIED / COUNTERS UNAVAILABLE"

                    else ->
                        "VPN ROUTE VERIFIED / WAITING FOR DATA"
                }

                val statusChanged = message != lastRouteStatus
                if (statusChanged) lastRouteStatus = message

                runOnUiThread {
                    if (activityVisible && engineActive) {
                        state.text = message
                        trafficProof.text = appFlowStatus

                        if (iface.isNotBlank()) {
                            val applied = if (appliedTunnelMtuUi > 0) {
                                "$appliedTunnelMtuUi bytes"
                            } else {
                                "Awaiting service confirmation"
                            }
                            mtu.text =
                                "TUN MTU (service-applied): $applied\nVPN interface: $iface • OS MTU: ${props?.mtu ?: "Unavailable"}\n$latestTunRate"
                        }

                        if (statusChanged) {
                            addLog("Route verification: $message")
                        }
                    }
                }
            } catch (_: Exception) {
                runOnUiThread {
                    if (activityVisible && engineActive) {
                        state.text = "ROUTE CHECK UNAVAILABLE"
                    }
                }
            }
        }, 0, 5, TimeUnit.SECONDS)

        addLog(
            "VPN route verification started: " +
            "Android default route + TUN byte counters."
        )
    }

    private fun stopVpnRouteVerification() {
        routeCheckTask?.cancel(true)
        routeCheckTask = null
        previousTunCounters = null
    }

    private fun tcpProbe(host: String, port: Int): Long? {
        return try {
            Socket().use { socket ->
                val started = System.nanoTime()
                socket.connect(InetSocketAddress(host, port), 1300)
                (System.nanoTime() - started) / 1_000_000
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun hasUsageAccess(): Boolean {
        return try {
            val appOps = getSystemService(Context.APP_OPS_SERVICE) as AppOpsManager
            appOps.checkOpNoThrow(
                AppOpsManager.OPSTR_GET_USAGE_STATS,
                android.os.Process.myUid(),
                packageName
            ) == AppOpsManager.MODE_ALLOWED
        } catch (_: Exception) {
            false
        }
    }

    private fun requestVpnPermission() {
        if (!hasUsageAccess()) {
            pendingUsageAccess = true
            state.text = "USAGE ACCESS REQUIRED"
            addLog("Grant Usage Access to enable foreground-app routing.")
            try {
                startActivity(Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS))
            } catch (e: Exception) {
                pendingUsageAccess = false
                state.text = "CANNOT OPEN USAGE ACCESS SETTINGS"
                addLog("Usage Access settings error: ${e.message}")
                start.isEnabled = true
            }
            return
        }

        val permissionIntent = VpnService.prepare(this)
        if (permissionIntent != null) {
            startActivityForResult(permissionIntent, vpnRequestCode)
        } else {
            startWholeDeviceEngine()
        }
    }

    override fun onStart() {
        super.onStart()
        activityVisible = true
        if (engineActive) {
            startNetworkMonitor()
            startVpnRouteVerification()
        }
    }

    override fun onStop() {
        activityVisible = false
        stopNetworkMonitor()
        stopVpnRouteVerification()
        super.onStop()
    }

    override fun onResume() {
        super.onResume()
        if (pendingUsageAccess) {
            pendingUsageAccess = false
            if (hasUsageAccess()) {
                addLog("Usage Access granted.")
                requestVpnPermission()
            } else {
                state.text = "USAGE ACCESS NOT GRANTED"
                addLog("Foreground routing requires Usage Access.")
                start.isEnabled = true
            }
        }

        val saved = getSharedPreferences("shadowwar_engine_state", MODE_PRIVATE)
        val savedMtu = saved.getInt(VpnEngineService.EXTRA_TUNNEL_MTU, 0)
        val savedStatus = saved.getString(VpnEngineService.EXTRA_MTU_STATUS, "").orEmpty()
        val savedPackage =
            saved.getString(VpnEngineService.EXTRA_ACTIVE_PACKAGE, "").orEmpty()

        if (savedPackage.isNotBlank()) {
            routedPackageUi = savedPackage
            routingModeText.text = "Routing: $savedPackage"
        }
        if (savedMtu > 0) {
            appliedTunnelMtuUi = savedMtu
            mtu.text = "TUN MTU (service-confirmed): $savedMtu bytes\\n$savedStatus"
        } else if (savedStatus.isNotBlank()) {
            mtu.text = "TUN MTU: awaiting confirmation\\n$savedStatus"
        }
    }

    @Deprecated("Android VPN consent callback")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == vpnRequestCode) {
            if (resultCode == RESULT_OK) startWholeDeviceEngine()
            else {
                state.text = "VPN PERMISSION DENIED"
                addLog("VPN permission was not granted.")
                start.isEnabled = true
            }
        }
    }

    private fun startWholeDeviceEngine() {
        val intent = Intent(this, VpnEngineService::class.java).apply {
            putExtra(VpnEngineService.EXTRA_DNS, bestDnsIp)
        }
        try {
            if (Build.VERSION.SDK_INT >= 26) startForegroundService(intent)
            else startService(intent)
            engineStartingUi = true
            state.text = "STARTING ENGINE..."
            start.text = "CANCEL / STOP"
            start.isEnabled = true
        } catch (e: Exception) {
            engineStartingUi = false
            state.text = "ENGINE START FAILED"
            addLog("Start error: ${e.message}")
            start.text = "RETRY ENGINE"
            start.isEnabled = true
        }
    }

    private fun stopEngine() {
        val intent = Intent(this, VpnEngineService::class.java).apply {
            action = VpnEngineService.ACTION_STOP
        }
        try {
            // The Activity is foreground here; deliver STOP without creating a new FGS.
            startService(intent)
            engineStartingUi = true
            state.text = "STOPPING ENGINE..."
            start.text = "STOPPING..."
            start.isEnabled = false
            addLog("Explicit stop command sent to VPN service.")
        } catch (e: Exception) {
            addLog("Stop command error: ${e.message}")
            engineStartingUi = engineActive
            state.text = "STOP REQUEST FAILED"
            start.text = if (engineActive) "STOP ENGINE" else "RETRY ENGINE"
            start.isEnabled = true
        }
    }

    private fun dnsTests(): List<Result> {
        val providers = listOf(
            "Cloudflare" to "1.1.1.1",
            "Google" to "8.8.8.8",
            "Quad9" to "9.9.9.9",
            "AdGuard" to "94.140.14.14"
        )
        val attemptsPerProvider = 4
        val futures = providers.map { (name, ip) ->
            dnsExecutor.submit<Result> {
                val samples = ArrayList<Long>()
                repeat(attemptsPerProvider) {
                    try {
                        val query = dnsQuery()
                        DatagramSocket().use { socket ->
                            socket.soTimeout = 900
                            val server = InetAddress.getByName(ip)
                            socket.connect(server, 53)
                            val request = DatagramPacket(query, query.size, server, 53)
                            val started = System.nanoTime()
                            socket.send(request)
                            val buffer = ByteArray(1500)
                            val response = DatagramPacket(buffer, buffer.size)
                            socket.receive(response)
                            if (isValidDnsResponse(buffer, response.length)) {
                                samples.add((System.nanoTime() - started) / 1_000_000)
                            }
                        }
                    } catch (_: Exception) {
                        // Timeouts and invalid replies count as failed attempts.
                    }
                }
                Result(
                    name = name,
                    ip = ip,
                    ms = median(samples),
                    successes = samples.size,
                    attempts = attemptsPerProvider
                )
            }
        }

        return futures.mapIndexed { index, future ->
            try {
                future.get(4600, TimeUnit.MILLISECONDS)
            } catch (_: Exception) {
                Result(providers[index].first, providers[index].second, null, 0, attemptsPerProvider)
            }
        }
    }

    private fun isValidDnsResponse(data: ByteArray, length: Int): Boolean {
        if (length < 12) return false
        fun u16(offset: Int): Int =
            ((data[offset].toInt() and 0xff) shl 8) or
                (data[offset + 1].toInt() and 0xff)

        val id = u16(0)
        val flags = u16(2)
        val questions = u16(4)
        val answers = u16(6)
        val isResponse = (flags and 0x8000) != 0
        val standardQuery = (flags and 0x7800) == 0
        val isTruncated = (flags and 0x0200) != 0
        val responseCode = flags and 0x000f
        return id == 0x5121 && isResponse && standardQuery && !isTruncated &&
            responseCode == 0 && questions >= 1 && answers >= 1
    }

    private fun dnsQuery(): ByteArray {
        // Fixed DNS query for example.com A record; avoids boxed Byte
        // objects and intermediate List/encoding allocations.
        return byteArrayOf(
            0x51, 0x21, 0x01, 0x00,
            0x00, 0x01, 0x00, 0x00,
            0x00, 0x00, 0x00, 0x00,
            0x07, 0x65, 0x78, 0x61,
            0x6d, 0x70, 0x6c, 0x65,
            0x03, 0x63, 0x6f, 0x6d,
            0x00, 0x00, 0x01, 0x00,
            0x01
        )
    }

    private fun tcpTest(): String {
        val targets = listOf("1.1.1.1", "8.8.8.8")
        return targets.mapNotNull { host ->
            try {
                Socket().use { socket ->
                    val started = System.nanoTime()
                    socket.connect(InetSocketAddress(host, 443), 1600)
                    val elapsed = (System.nanoTime() - started) / 1_000_000
                    "$host: $elapsed ms"
                }
            } catch (_: Exception) {
                null
            }
        }.joinToString("\n").ifBlank { "Connection failed" }
    }

    override fun onDestroy() {
        stopNetworkMonitor()
        stopVpnRouteVerification()
        routeExecutor.shutdownNow()
        executor.shutdownNow()
        dnsExecutor.shutdownNow()
        monitorExecutor.shutdownNow()
        if (receiverRegistered) {
            try { unregisterReceiver(engineReceiver) } catch (_: Exception) {}
        }
        super.onDestroy()
    }
}

class Radar(context: Context) : View(context) {
    @Volatile var scanning = false
    private val p = Paint(Paint.ANTI_ALIAS_FLAG)
    private var angle = 0f

    override fun onDraw(c: Canvas) {
        super.onDraw(c)
        val x = width / 2f
        val y = height / 2f
        val r = min(width, height) * .34f

        p.style = Paint.Style.STROKE
        p.strokeWidth = 1.5f
        p.color = 0xFF397DA8.toInt()
        for (i in 1..4) c.drawCircle(x, y, r * i / 4f, p)
        c.drawLine(x - r, y, x + r, y, p)
        c.drawLine(x, y - r, x, y + r, p)

        p.color = 0x3369D8FF
        p.style = Paint.Style.FILL
        c.drawCircle(x, y, r * .17f, p)

        p.color = GREEN
        p.style = Paint.Style.STROKE
        p.strokeWidth = 3f
        if (scanning) {
            c.drawArc(x-r, y-r, x+r, y+r, angle, 70f, false, p)
            angle = (angle + 4f) % 360f
            postInvalidateDelayed(30)
        } else {
            c.drawCircle(x, y, r * .72f, p)
        }

        p.style = Paint.Style.FILL
        p.textAlign = Paint.Align.CENTER
        p.textSize = 13f * resources.displayMetrics.density
        c.drawText(if (scanning) "SCANNING NETWORK" else "SHADOW RADAR",
            x, y + r + 28f, p)
    }
}
