package com.shadowwar

import android.app.Activity
import android.os.Bundle
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.*
import android.graphics.drawable.GradientDrawable
import android.net.*
import android.view.*
import android.view.animation.*
import android.widget.*
import java.net.*
import java.util.concurrent.Executors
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
            setOnClickListener { runDiagnostics() }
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
        val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        apps = packageManager.queryIntentActivities(intent, PackageManager.MATCH_ALL)
            .mapNotNull {
                val p = it.activityInfo?.packageName ?: return@mapNotNull null
                if (p == packageName) return@mapNotNull null
                Game(it.loadLabel(packageManager).toString(), p)
            }.distinctBy { it.pkg }.sortedBy { it.name.lowercase() }

        spinner.adapter = ArrayAdapter(
            this, android.R.layout.simple_spinner_dropdown_item, apps.map { it.name }
        )
        addLog("${apps.size} launchable apps detected.")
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
        start.isEnabled = false
        launch.isEnabled = false
        state.text = "ANALYZING SELECTED APP…"
        radar.scanning = true
        radar.invalidate()
        addLog("Starting current-network tests.")

        executor.execute {
            val results = dnsTests()
            val tcpResult = tcpTest()
            runOnUiThread {
                val best = results.filter { it.ms != null }.minByOrNull { it.ms!! }
                dns.text = best?.let { "${it.name}\n${it.ms} ms  •  ${it.ip}" }
                    ?: "No resolver response"
                tcp.text = tcpResult
                state.text = if (best != null) "ANALYSIS COMPLETE" else "PARTIAL RESULTS"
                radar.scanning = false
                radar.invalidate()
                start.isEnabled = true
                launch.isEnabled = selected() != null
                addLog(best?.let { "Fastest DNS response: ${it.name}" } ?: "DNS tests failed.")
                addLog("TCP: $tcpResult")
                addLog("No device-wide settings were changed.")
                addLog("Selected: ${selected()?.name ?: "None"}")
            }
        }
    }

    private fun dnsTests(): List<Result> {
        val providers = listOf(
            "Cloudflare" to "1.1.1.1",
            "Google" to "8.8.8.8",
            "Quad9" to "9.9.9.9",
            "AdGuard" to "94.140.14.14"
        )
        return providers.map { (name, ip) ->
            var best: Long? = null
            repeat(2) {
                try {
                    val packetData = dnsQuery()
                    DatagramSocket().use { socket ->
                        socket.soTimeout = 1700
                        val address = InetAddress.getByName(ip)
                        val packet = DatagramPacket(packetData, packetData.size, address, 53)
                        val begin = System.nanoTime()
                        socket.send(packet)
                        val data = ByteArray(512)
                        val response = DatagramPacket(data, data.size)
                        socket.receive(response)
                        if (response.length >= 12) {
                            val elapsed = (System.nanoTime() - begin) / 1_000_000
                            best = best?.let { min(it, elapsed) } ?: elapsed
                        }
                    }
                } catch (_: Exception) {}
            }
            Result(name, ip, best)
        }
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
                val samples = (1..2).map {
                    Socket().use { socket ->
                        val t = System.nanoTime()
                        socket.connect(InetSocketAddress(host, 443), 2200)
                        (System.nanoTime() - t) / 1_000_000
                    }
                }
                "$host: ${samples.minOrNull()} ms"
            } catch (_: Exception) { null }
        }.joinToString("\n").ifBlank { "Connection failed" }
    }

    private fun launchGame() {
        val app = selected() ?: return
        val i = packageManager.getLaunchIntentForPackage(app.pkg)
        if (i == null) {
            addLog("Launch intent unavailable.")
        } else {
            try { startActivity(i) } catch (e: Exception) {
                addLog("Launch error: ${e.message}")
            }
        }
    }

    override fun onDestroy() {
        executor.shutdownNow()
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
