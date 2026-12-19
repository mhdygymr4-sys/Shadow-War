package com.shadowwar

import android.app.Activity
import android.content.Intent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.IntentFilter
import android.os.Build
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.graphics.Path
import android.net.Uri
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.widget.*
import java.util.concurrent.Executors

class MainActivity : Activity() {
    private val worker = Executors.newSingleThreadExecutor()
    private val bg = Color.rgb(5, 9, 8)
    private val panel = Color.rgb(13, 23, 18)
    private val green = Color.rgb(73, 255, 139)
    private val muted = Color.rgb(145, 169, 153)
    private val white = Color.rgb(235, 245, 238)

    private lateinit var status: TextView
    private lateinit var network: TextView
    private lateinit var dns: TextView
    private lateinit var tcp: TextView
    private lateinit var log: TextView
    private lateinit var gamePicker: Spinner
    private lateinit var startButton: Button
    private lateinit var enterButton: Button
    private var testing = false
    private var testsComplete = false

    private val games = mutableListOf<Game>()
    private var selectedDns = "1.1.1.1"
    private var selectedMtu = 1280
    private var pendingGamePackage = ""
    private var statusReceiverRegistered = false

    private val vpnStatusReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action != com.shadowwar.engine.ShadowVpnService.ACTION_STATUS) return
            val state = intent.getStringExtra("state") ?: return
            val message = intent.getStringExtra("message").orEmpty()

            when (state) {
                "STARTING" -> {
                    status.text = "VPN STARTING"
                    enterButton.isEnabled = false
                    enterButton.alpha = 0.45f
                }
                "ACTIVE" -> {
                    status.text = "VPN ACTIVE"
                    enterButton.isEnabled = testsComplete
                    enterButton.alpha = if (testsComplete) 1f else 0.45f
                    log.append("\n\nVPN: $message")
                }
                "ERROR" -> {
                    status.text = "VPN ERROR"
                    enterButton.isEnabled = false
                    enterButton.alpha = 0.45f
                    log.append("\n\nERROR: $message")
                }
                "STOPPED" -> {
                    status.text = "VPN STOPPED"
                    enterButton.isEnabled = false
                    enterButton.alpha = 0.45f
                    log.append("\n\n$message")
                }
            }
        }
    }

    override fun onStart() {
        super.onStart()
        if (!statusReceiverRegistered) {
            val filter = IntentFilter(com.shadowwar.engine.ShadowVpnService.ACTION_STATUS)
            if (Build.VERSION.SDK_INT >= 33) {
                registerReceiver(vpnStatusReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
            } else {
                @Suppress("DEPRECATION")
                registerReceiver(vpnStatusReceiver, filter)
            }
            statusReceiverRegistered = true
        }

        val saved = getSharedPreferences("shadow_vpn_status", MODE_PRIVATE)
        val state = saved.getString("state", null)
        val message = saved.getString("message", "").orEmpty()
        val live = com.shadowwar.engine.ShadowVpnService.engineRunning

        when {
            state == "ACTIVE" && live -> {
                status.text = "VPN ACTIVE"
                enterButton.isEnabled = testsComplete
                enterButton.alpha = if (testsComplete) 1f else 0.45f
                log.append("\n\nVPN: $message")
            }
            state == "STARTING" && com.shadowwar.engine.ShadowVpnService.engineStarting -> {
                status.text = "VPN STARTING"
                enterButton.isEnabled = false
                enterButton.alpha = 0.45f
            }
            state == "ERROR" -> {
                status.text = "VPN ERROR"
                enterButton.isEnabled = false
                enterButton.alpha = 0.45f
            }
            else -> {
                status.text = "VPN STOPPED"
                enterButton.isEnabled = false
                enterButton.alpha = 0.45f
            }
        }
    }

    override fun onStop() {
        if (statusReceiverRegistered) {
            unregisterReceiver(vpnStatusReceiver)
            statusReceiverRegistered = false
        }
        super.onStop()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.statusBarColor = bg
        window.navigationBarColor = bg
        @Suppress("DEPRECATION")
        window.decorView.systemUiVisibility =
            View.SYSTEM_UI_FLAG_FULLSCREEN or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or
                View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
        loadLaunchableApps()
        buildUi()
        refreshNetwork()
    }

    private fun buildUi() {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(22, 12, 22, 12)
            setBackgroundColor(bg)
        }

        val header = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL }
        val brand = TextView(this).apply {
            text = "SHADOW WAR"
            textSize = 25f
            setTextColor(green)
            typeface = Typeface.create("sans-serif-black", Typeface.BOLD)
        }
        header.addView(brand)
        header.addView(TextView(this).apply {
            text = "   /   LOCAL GAME NETWORK LAB"
            textSize = 10f
            setTextColor(muted)
        })
        status = TextView(this).apply {
            text = "SYSTEM READY"
            textSize = 11f
            setTextColor(green)
            gravity = Gravity.END
            typeface = Typeface.DEFAULT_BOLD
        }
        header.addView(status, LinearLayout.LayoutParams(0, -2, 1f))
        root.addView(header)

        val body = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, 12, 0, 0)
        }

        val left = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, 0, 12, 0)
        }
        left.addView(section("TARGET GAME"))
        gamePicker = Spinner(this).apply {
            adapter = ArrayAdapter(this@MainActivity, android.R.layout.simple_spinner_dropdown_item, games.map { it.name })
        }
        left.addView(gamePicker, LinearLayout.LayoutParams(-1, 46))
        left.addView(section("LIVE NETWORK SNAPSHOT"))
        network = bodyText("Reading active network…")
        left.addView(panel(network), LinearLayout.LayoutParams(-1, 0, 1f))
        val radar = RadarView()
        left.addView(radar, LinearLayout.LayoutParams(-1, 0, 1.15f).apply { topMargin = 10 })

        body.addView(left, LinearLayout.LayoutParams(0, -1, 0.92f))

        val right = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val metricRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val dnsCard = metric("DNS BENCHMARK", "Not tested")
        dns = dnsCard.second
        val tcpCard = metric("TCP REACHABILITY", "Not tested")
        tcp = tcpCard.second
        metricRow.addView(dnsCard.first, LinearLayout.LayoutParams(0, 88, 1f))
        metricRow.addView(tcpCard.first, LinearLayout.LayoutParams(0, 88, 1f).apply { leftMargin = 9 })
        right.addView(metricRow)
        right.addView(section("ENGINE REPORT"))
        log = bodyText(
            "READY  •  Diagnostics only\\n" +
            "DNS benchmark: pending\\n" +
            "TCP reachability: pending\\n" +
            "Path MTU: not tested\\n" +
            "Local VPN: implemented; awaiting start\\n" +
            "Packet optimization: not active"
        )
        right.addView(panel(log), LinearLayout.LayoutParams(-1, 0, 1f))
        startButton = Button(this).apply {
            text = "START  •  ANALYZE NETWORK"
            setTextColor(Color.BLACK)
            setBackgroundColor(green)
            setOnClickListener { runTests() }
        }
        right.addView(startButton, LinearLayout.LayoutParams(-1, 50).apply { topMargin = 9 })
        enterButton = Button(this).apply {
            text = "ENTER SELECTED GAME"
            setTextColor(white)
            setBackgroundColor(Color.rgb(27, 45, 35))
            isEnabled = false
            alpha = 0.45f
            setOnClickListener { launchSelectedGame() }
        }
        right.addView(enterButton, LinearLayout.LayoutParams(-1, 46).apply { topMargin = 7 })
        body.addView(right, LinearLayout.LayoutParams(0, -1, 1.35f))

        root.addView(body, LinearLayout.LayoutParams(-1, 0, 1f))
        setContentView(root)
    }

    private fun section(value: String) = TextView(this).apply {
        text = value
        textSize = 10f
        setTextColor(green)
        typeface = Typeface.DEFAULT_BOLD
        setPadding(0, 9, 0, 6)
    }

    private fun bodyText(value: String) = TextView(this).apply {
        text = value
        textSize = 12f
        setTextColor(white)
        setPadding(12, 10, 12, 10)
        typeface = Typeface.create("sans-serif", Typeface.NORMAL)
    }

    private fun panel(content: TextView) = FrameLayout(this).apply {
        setBackgroundColor(panel)
        addView(content)
    }

    private fun metric(title: String, initial: String): Pair<View, TextView> {
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(12, 9, 10, 7)
            setBackgroundColor(panel)
        }
        box.addView(TextView(this).apply {
            text = title
            textSize = 9f
            setTextColor(green)
            typeface = Typeface.DEFAULT_BOLD
        })
        val value = TextView(this).apply {
            text = initial
            textSize = 16f
            setTextColor(white)
            setPadding(0, 8, 0, 0)
        }
        box.addView(value)
        return box to value
    }

    private fun refreshNetwork() {
        worker.execute {
            val result = NetworkDiagnostics.networkSummary(this)
            runOnUiThread { network.text = result }
        }
    }

    private fun runTests() {
        if (testing || com.shadowwar.engine.ShadowVpnService.engineRunning || com.shadowwar.engine.ShadowVpnService.engineStarting) return

        testing = true
        status.text = "TESTING NETWORK..."
        dns.text = "Benchmarking..."
        tcp.text = "Measuring..."
        log.text = "Running DNS benchmark and TCP latency tests...\nPlease wait."

        worker.execute {
            try {
                val dnsReports = NetworkDiagnostics.benchmarkDns(this@MainActivity, 3)
                val tcpReport = NetworkDiagnostics.measureTcp(
                    this@MainActivity, "1.1.1.1", 443, 5
                )

                val bestDns = dnsReports
                    .filter { it.averageMs != null && it.successes > 0 }
                    .minByOrNull { it.averageMs!! }

                selectedDns = bestDns?.server
                    ?.substringAfterLast("(")
                    ?.substringBefore(")")
                    ?.takeIf { it in setOf("1.1.1.1", "8.8.8.8", "9.9.9.9", "94.140.14.14") }
                    ?: "1.1.1.1"
                selectedMtu = NetworkDiagnostics.recommendedTunMtu(this@MainActivity)

                val dnsResult = bestDns?.let {
                    "${it.server.substringBefore(" (")} / " +
                        "${"%.1f".format(it.averageMs)} ms"
                } ?: "Unavailable"

                val tcpResult = tcpReport?.averageMs?.let {
                    "${"%.1f".format(it)} ms avg"
                } ?: "Unavailable"

                val details = buildString {
                    append("NETWORK DIAGNOSTICS\n\n")
                    append("TCP CONNECTIVITY — 1.1.1.1:443\n")
                    if (tcpReport != null) {
                        append("Successful: ${tcpReport.successes}/${tcpReport.attempts}\n")
                        append("Average: ${tcpReport.averageMs?.let { "%.1f".format(it) } ?: "N/A"} ms\n")
                        append("Minimum: ${tcpReport.minMs?.let { "$it ms" } ?: "N/A"}\n")
                        append("Maximum: ${tcpReport.maxMs?.let { "$it ms" } ?: "N/A"}\n")
                        append("Jitter: ${tcpReport.jitterMs?.let { "%.1f".format(it) } ?: "N/A"} ms\n")
                        append("Failed attempts: ${"%.1f".format(tcpReport.lossPercent)}%\n")
                    } else append("TCP test unavailable\n")

                    append("\nDNS BENCHMARK — UDP/53\n")
                    if (dnsReports.isEmpty()) append("DNS tests unavailable\n")
                    else dnsReports.forEach {
                        append("${it.server}\n")
                        append("  Success: ${it.successes}/${it.attempts}\n")
                        append("  Average: ${it.averageMs?.let { v -> "%.1f".format(v) } ?: "N/A"} ms\n")
                        append("  Failed: ${"%.1f".format(it.lossPercent)}%\n")
                    }

                    append("\nNETWORK INTERFACE / MTU\n")
                    append(NetworkDiagnostics.linkMtuSummary(this@MainActivity))
                    append("\n\nNOTE\n")
                    append("TCP connection time is not in-game ping.\n")
                    append("DNS response time does not predict match latency.\n")
                    append("Selected DNS: $selectedDns\n")
                    append("Selected TUN MTU: $selectedMtu\n")
                    append("MTU is based on reported interface data, not path-MTU discovery.")
                }

                runOnUiThread {
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    dns.text = dnsResult
                    tcp.text = tcpResult
                    log.text = details
                    status.text = "DIAGNOSTICS COMPLETE — STARTING VPN"
                    testsComplete = true
                    enterButton.isEnabled = false
                    enterButton.alpha = 0.45f
                    requestShadowVpn()
                }
            } catch (e: Exception) {
                runOnUiThread {
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    status.text = "DIAGNOSTICS FAILED"
                    log.text = "Network test failed: ${e.javaClass.simpleName}\nPlease retry."
                    testsComplete = false
                    enterButton.isEnabled = false
                    enterButton.alpha = 0.45f
                }
            } finally {
                runOnUiThread {
                    if (!isFinishing && !isDestroyed) {
                        testing = false
                    }
                }
            }
        }
    }


    private fun loadLaunchableApps() {
        val launcher = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val discovered = packageManager.queryIntentActivities(launcher, 0)
            .mapNotNull { info ->
                val activityInfo = info.activityInfo ?: return@mapNotNull null
                val pkg = activityInfo.packageName
                if (pkg == packageName) null
                else Game(info.loadLabel(packageManager).toString(), pkg)
            }
            .distinctBy { it.packageName }
            .sortedBy { it.name.lowercase() }

        games.clear()
        games.addAll(discovered)
        if (games.isEmpty()) games.add(Game("No launchable apps found", ""))
    }

    private fun selectedShadowPackage(): String {
        return games.getOrNull(gamePicker.selectedItemPosition)?.packageName.orEmpty()
    }

    private fun requestShadowVpn() {
        val gamePackage = selectedShadowPackage()
        if (gamePackage.isBlank()) {
            status.text = "SELECT A SUPPORTED GAME"
            return
        }

        pendingGamePackage = gamePackage
        val permission = android.net.VpnService.prepare(this)
        if (permission != null) {
            startActivityForResult(permission, 7412)
        } else {
            pendingGamePackage = ""
            startShadowVpn(gamePackage)
        }
    }

    private fun startShadowVpn(gamePackage: String) {
        val intent = android.content.Intent(this, com.shadowwar.engine.ShadowVpnService::class.java)
            .putExtra(com.shadowwar.engine.ShadowVpnService.EXTRA_PACKAGE, gamePackage)
            .putExtra(com.shadowwar.engine.ShadowVpnService.EXTRA_MTU, selectedMtu)
            .putExtra(com.shadowwar.engine.ShadowVpnService.EXTRA_DNS, selectedDns)

        try {
            if (android.os.Build.VERSION.SDK_INT >= 26) {
                startForegroundService(intent)
            } else {
                startService(intent)
            }
            status.text = "STARTING LOCAL VPN..."
        } catch (e: Exception) {
            status.text = "VPN START FAILED: ${e.message}"
        }
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: android.content.Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == 7412) {
            if (resultCode == RESULT_OK) {
                val gamePackage = pendingGamePackage
                pendingGamePackage = ""
                if (gamePackage.isNotBlank()) startShadowVpn(gamePackage)
            } else {
                pendingGamePackage = ""
                testsComplete = false
                status.text = "VPN PERMISSION DENIED"
                enterButton.isEnabled = false
                enterButton.alpha = 0.45f
            }
        }
    }

    private fun launchSelectedGame() {
        val game = games.getOrNull(gamePicker.selectedItemPosition)
        if (game == null || game.packageName.isBlank()) {
            Toast.makeText(this, "Select a supported installed game.", Toast.LENGTH_LONG).show()
            return
        }

        val launchIntent = packageManager.getLaunchIntentForPackage(game.packageName)
        if (launchIntent == null) {
            Toast.makeText(this, "Game not installed or not visible to Shadow War.", Toast.LENGTH_LONG).show()
            return
        }

        launchIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        startActivity(launchIntent)
    }

    override fun onDestroy() {
        worker.shutdownNow()
        super.onDestroy()
    }

    private data class Game(val name: String, val packageName: String)

    private inner class RadarView : View(this@MainActivity) {
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val cx = width / 2f
            val cy = height / 2f
            val radius = minOf(width, height) * 0.38f
            paint.style = Paint.Style.STROKE
            paint.strokeWidth = 1.2f
            paint.color = Color.rgb(28, 83, 53)
            for (factor in floatArrayOf(1f, 0.68f, 0.36f)) {
                canvas.drawCircle(cx, cy, radius * factor, paint)
            }
            canvas.drawLine(cx - radius, cy, cx + radius, cy, paint)
            canvas.drawLine(cx, cy - radius, cx, cy + radius, paint)
            paint.color = green
            paint.strokeWidth = 2.4f
            canvas.drawArc(cx - radius, cy - radius, cx + radius, cy + radius, -42f, 72f, false, paint)
            paint.style = Paint.Style.FILL
            canvas.drawCircle(cx, cy, 4f, paint)
            paint.textSize = 10f
            paint.typeface = Typeface.DEFAULT_BOLD
            canvas.drawText("LOCAL LINK RADAR", 10f, 16f, paint)
            paint.color = muted
            paint.textSize = 9f
            canvas.drawText("PASSIVE • NO PACKET CAPTURE", 10f, height - 8f, paint)
        }
    }
}
