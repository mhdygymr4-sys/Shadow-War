package com.shadowwar

import android.app.Activity
import android.os.Bundle
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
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
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.math.*

private const val BG = 0xFF050B08.toInt()
private const val PANEL = 0xCC102219.toInt()
private const val GREEN = 0xFF42FF91.toInt()
private const val MUTED = 0xFF91B5A0.toInt()
private const val WHITE = 0xFFE9FFF1.toInt()

data class Game(val name: String, val pkg: String)
data class Result(val name: String, val ip: String, val ms: Long?)

class MainActivity : Activity() {
    private val executor = Executors.newSingleThreadExecutor()
    private val dnsExecutor = Executors.newFixedThreadPool(4)
    private lateinit var apps: List<Game>
    private lateinit var spinner: Spinner
    private lateinit var state: TextView
    private lateinit var dns: TextView
    private lateinit var tcp: TextView
    private lateinit var mtu: TextView
    private lateinit var log: TextView
    private lateinit var radar: Radar
    private lateinit var start: Button
    private lateinit var launch: Button
    private var engineActive = false
    private var receiverRegistered = false
    private var bestDnsIp = "1.1.1.1"
    @Volatile private var pendingPackage = ""
    @Volatile private var activePackage = ""
    private val vpnRequestCode = 7102

    private val engineReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            val value = intent?.getStringExtra(VpnEngineService.EXTRA_STATE) ?: return
            when {
                value == "ENGINE_STARTED" || value == "ACTIVE" -> {
                    engineActive = true
                    state.text = "VPN STARTED / TRAFFIC UNVERIFIED"
                    start.text = "STOP ENGINE"
                    activePackage = pendingPackage
                    spinner.isEnabled = false
                    launch.isEnabled = activePackage.isNotBlank()
                    addLog("VPN service started; game traffic is not yet verified.")
                    addLog("Routed package: $activePackage")
                }
                value == "STARTING" -> {
                    state.text = "STARTING REAL VPN ENGINE..."
                    launch.isEnabled = false
                }
                value.startsWith("ERROR") -> {
                    engineActive = false
                    state.text = value
                    start.text = "RETRY ENGINE"
                    launch.isEnabled = false
                    spinner.isEnabled = true
                    activePackage = ""
                    pendingPackage = ""
                    addLog(value)
                }
                value == "STOPPED" -> {
                    engineActive = false
                    state.text = "ENGINE STOPPED"
                    start.text = "START ADAPTIVE SCAN"
                    launch.isEnabled = false
                    spinner.isEnabled = true
                    activePackage = ""
                    pendingPackage = ""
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

    private fun glass(): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(d(13), d(11), d(13), d(11))
        background = GradientDrawable(
            GradientDrawable.Orientation.TL_BR,
            intArrayOf(0xE51A3526.toInt(), 0xCC09150F.toInt())
        ).apply {
            cornerRadius = d(15).toFloat()
            setStroke(d(1), 0x8842FF91.toInt())
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.statusBarColor = BG
        window.navigationBarColor = BG
        createUi()
        scanApps()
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
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(d(12), d(10), d(12), d(10))
            setBackgroundColor(BG)
        }
        val left = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val right = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }

        left.addView(label("SHADOW WAR  /  COMMAND ENGINE", 20f, GREEN, true))
        left.addView(label("ADAPTIVE NETWORK SYSTEM  •  API 28+", 10f, MUTED))

        radar = Radar(this)
        left.addView(radar, LinearLayout.LayoutParams(-1, 0, 1f))

        val selector = glass()
        selector.addView(label("SELECT GAME / APPLICATION", 11f, GREEN, true))
        spinner = Spinner(this)
        selector.addView(spinner)
        left.addView(selector, LinearLayout.LayoutParams(-1, d(94)))

        val status = glass()
        status.addView(label("ENGINE STATUS", 11f, GREEN, true))
        state = label("STANDBY  /  WAITING", 16f, WHITE, true)
        status.addView(state)
        right.addView(status, LinearLayout.LayoutParams(-1, d(73)))

        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val a = glass()
        a.addView(label("DNS ANALYSIS", 11f, GREEN, true))
        dns = label("Not tested", 12f)
        a.addView(dns)
        row.addView(a, LinearLayout.LayoutParams(0, d(100), 1f))
        val b = glass()
        b.addView(label("TCP CONNECT", 11f, GREEN, true))
        tcp = label("Not tested", 12f)
        b.addView(tcp)
        row.addView(b, LinearLayout.LayoutParams(0, d(100), 1f))
        right.addView(row)

        val net = glass()
        net.addView(label("NETWORK INTELLIGENCE", 11f, GREEN, true))
        mtu = label("Reading interface…", 12f)
        net.addView(mtu)
        right.addView(net, LinearLayout.LayoutParams(-1, d(74)))

        val logs = glass()
        logs.addView(label("LIVE SYSTEM LOG", 11f, GREEN, true))
        log = label("System initialized.\nAwaiting diagnostics.", 11f, MUTED)
        logs.addView(log)
        right.addView(logs, LinearLayout.LayoutParams(-1, 0, 1f))

        start = Button(this).apply {
            text = "START ADAPTIVE SCAN"
            setTextColor(Color.BLACK)
            setBackgroundColor(GREEN)
            setOnClickListener { if (engineActive) stopEngine() else runDiagnostics() }
        }
        right.addView(start, LinearLayout.LayoutParams(-1, d(48)))

        launch = Button(this).apply {
            text = "ENTER GAME"
            setTextColor(GREEN)
            setBackgroundColor(0xFF173B27.toInt())
            isEnabled = false
            setOnClickListener { launchGame() }
        }
        right.addView(launch, LinearLayout.LayoutParams(-1, d(46)))

        root.addView(left, LinearLayout.LayoutParams(0, -1, 1.08f).apply {
            marginEnd = d(10)
        })
        root.addView(right, LinearLayout.LayoutParams(0, -1, 1f))
        setContentView(root)
    }

    private fun scanApps() {
        apps = packageManager.getInstalledApplications(PackageManager.GET_META_DATA)
            .asSequence()
            .filter { it.packageName != packageName }
            .map {
                val label = try {
                    packageManager.getApplicationLabel(it).toString()
                } catch (_: Exception) {
                    it.packageName
                }
                Game(label, it.packageName)
            }
            .distinctBy { it.pkg }
            .sortedBy { it.name.lowercase() }
            .toList()

        spinner.adapter = ArrayAdapter(
            this,
            android.R.layout.simple_spinner_dropdown_item,
            apps.map { "${it.name}  •  ${it.pkg}" }
        )
        addLog("${apps.size} installed applications detected.")
    }

    private fun selected() = apps.getOrNull(spinner.selectedItemPosition)

    private fun addLog(s: String) {
        log.text = (log.text.toString() + "\n" + s).takeLast(850)
    }

    private fun showNetwork() {
        try {
            val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
            val n = cm.activeNetwork
            val caps = n?.let { cm.getNetworkCapabilities(it) }
            val lp = n?.let { cm.getLinkProperties(it) }
            val type = when {
                caps?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true -> "Wi-Fi"
                caps?.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) == true -> "Mobile"
                else -> "Unknown"
            }
            mtu.text = "Network: $type\nInterface MTU: ${lp?.mtu ?: "Unavailable"}"
        } catch (_: Exception) {
            mtu.text = "Network information unavailable"
        }
    }

    private fun runDiagnostics() {
        val target = selected()
        if (target == null) {
            state.text = "SELECT AN APPLICATION"
            return
        }

        pendingPackage = target.pkg
        activePackage = ""
        spinner.isEnabled = false
        start.isEnabled = false
        launch.isEnabled = false
        state.text = "ANALYZING ${target.name}…"
        radar.scanning = true
        radar.invalidate()
        addLog("Starting diagnostics for ${target.pkg}.")

        executor.execute {
            val results = dnsTests()
            val tcpResult = tcpTest()
            runOnUiThread {
                val best = results.filter { it.ms != null }.minByOrNull { it.ms!! }
                bestDnsIp = best?.ip ?: "1.1.1.1"
                dns.text = best?.let { "${it.name}\n${it.ms} ms  •  ${it.ip}" }
                    ?: "No valid DNS response; using Cloudflare fallback"
                tcp.text = tcpResult
                radar.scanning = false
                radar.invalidate()
                start.isEnabled = true
                addLog(best?.let { "Selected DNS: ${it.name} (${it.ms} ms average)" }
                    ?: "DNS tests failed; using fallback 1.1.1.1.")
                addLog("TCP connect baseline (not game ping): $tcpResult")
                addLog("Tunnel MTU uses a conservative network-aware cap; true path-MTU probing is unavailable without a reliable probe endpoint.")
                addLog("Locked app for this session: $pendingPackage")
                if (pendingPackage.isNotBlank()) requestVpnPermission()
                else {
                    spinner.isEnabled = true
                    state.text = "SELECT AN APPLICATION"
                }
            }
        }
    }

    private fun requestVpnPermission() {
        val permissionIntent = VpnService.prepare(this)
        if (permissionIntent != null) {
            startActivityForResult(permissionIntent, vpnRequestCode)
        } else {
            startSelectedEngine()
        }
    }

    @Deprecated("Android VPN consent callback")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == vpnRequestCode) {
            if (resultCode == RESULT_OK) startSelectedEngine()
            else {
                state.text = "VPN PERMISSION DENIED"
                spinner.isEnabled = true
                pendingPackage = ""
                addLog("VPN permission was not granted.")
            }
        }
    }

    private fun startSelectedEngine() {
        val pkg = pendingPackage.ifBlank { selected()?.pkg.orEmpty() }
        if (pkg.isBlank()) {
            spinner.isEnabled = true
            state.text = "SELECT AN APPLICATION"
            return
        }
        pendingPackage = pkg
        val intent = Intent(this, VpnEngineService::class.java).apply {
            putExtra(VpnEngineService.EXTRA_PACKAGE, pkg)
            putExtra(VpnEngineService.EXTRA_DNS, bestDnsIp)
        }
        try {
            if (Build.VERSION.SDK_INT >= 26) startForegroundService(intent)
            else startService(intent)
            state.text = "STARTING ENGINE..."
            start.isEnabled = false
            spinner.isEnabled = false
        } catch (e: Exception) {
            state.text = "ENGINE START FAILED"
            spinner.isEnabled = true
            pendingPackage = ""
            addLog("Start error: ${e.message}")
            start.isEnabled = true
        }
    }

    private fun stopEngine() {
        stopService(Intent(this, VpnEngineService::class.java))
        engineActive = false
        launch.isEnabled = false
        spinner.isEnabled = true
        activePackage = ""
        pendingPackage = ""
        start.text = "START ADAPTIVE SCAN"
        start.isEnabled = true
        state.text = "STOPPING ENGINE..."
    }

    private fun dnsTests(): List<Result> {
        val providers = listOf(
            "Cloudflare" to "1.1.1.1",
            "Google" to "8.8.8.8",
            "Quad9" to "9.9.9.9",
            "AdGuard" to "94.140.14.14"
        )

        val futures = providers.map { (name, ip) ->
            dnsExecutor.submit<Result> {
                val samples = ArrayList<Long>()
                repeat(2) {
                    try {
                        val query = dnsQuery()
                        DatagramSocket().use { socket ->
                            socket.soTimeout = 1200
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
                    }
                }
                val average = if (samples.isEmpty()) null else samples.average().toLong()
                Result(name, ip, average)
            }
        }

        return futures.mapIndexed { index, future ->
            try {
                future.get(2800, TimeUnit.MILLISECONDS)
            } catch (_: Exception) {
                Result(providers[index].first, providers[index].second, null)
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
        val responseCode = flags and 0x000f
        return id == 0x5121 && isResponse && responseCode == 0 &&
            questions >= 1 && answers >= 1
    }

    private fun dnsQuery(): ByteArray {
        val out = ArrayList<Byte>()
        listOf(0x51, 0x21, 1, 0, 0, 1, 0, 0, 0, 0, 0, 0).forEach {
            out.add(it.toByte())
        }
        "example.com".split(".").forEach {
            out.add(it.length.toByte())
            it.toByteArray(Charsets.US_ASCII).forEach(out::add)
        }
        out.add(0); out.add(0); out.add(1); out.add(0); out.add(1)
        return out.toByteArray()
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

    private fun launchGame() {
        val pkg = activePackage.ifBlank { pendingPackage }
        if (pkg.isBlank()) {
            addLog("No application is locked to the active session.")
            return
        }
        val launchIntent = packageManager.getLaunchIntentForPackage(pkg)
        if (launchIntent == null) {
            addLog("No launcher activity found for $pkg.")
            return
        }
        try {
            startActivity(launchIntent)
            addLog("Launching selected app: $pkg")
        } catch (e: Exception) {
            addLog("Launch error for $pkg: ${e.message}")
        }
    }

    override fun onDestroy() {
        executor.shutdownNow()
        dnsExecutor.shutdownNow()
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
        p.color = 0xFF24563A.toInt()
        for (i in 1..4) c.drawCircle(x, y, r * i / 4f, p)
        c.drawLine(x - r, y, x + r, y, p)
        c.drawLine(x, y - r, x, y + r, p)

        p.color = 0x3342FF91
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
