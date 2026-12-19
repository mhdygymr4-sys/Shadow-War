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
    private val bg = Color.rgb(7, 11, 18)
    private val panel = Color.rgb(17, 25, 37)
    private val green = Color.rgb(113, 190, 235)
    private val muted = Color.rgb(133, 153, 177)
    private val white = Color.rgb(235, 243, 252)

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
        requestedOrientation = android.content.pm.ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE
        fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()
        fun shape(color: Int, stroke: Int = Color.TRANSPARENT) = android.graphics.drawable.GradientDrawable().apply {
            setColor(color); cornerRadius = dp(14).toFloat()
            if (stroke != Color.TRANSPARENT) setStroke(dp(1), stroke)
        }
        fun txt(value: String, size: Float, color: Int, bold: Boolean = false) = TextView(this).apply {
            text = value; textSize = size; setTextColor(color); gravity = Gravity.CENTER_VERTICAL
            if (bold) typeface = Typeface.create("sans-serif", Typeface.BOLD)
        }
        fun card(title: String, content: View) = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; setPadding(dp(12), dp(8), dp(12), dp(8))
            background = shape(panel, Color.rgb(43, 61, 82))
            addView(txt(title, 10f, green, true))
            addView(content, LinearLayout.LayoutParams(-1, 0, 1f))
        }

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; setPadding(dp(17), dp(9), dp(17), dp(9)); setBackgroundColor(bg)
        }
        val header = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        header.addView(txt("SHADOW WAR", 23f, white, true))
        header.addView(txt("   /   LOCAL GAME NETWORK ENGINE", 9f, muted))
        status = txt("●  SYSTEM READY", 10f, green, true).apply { gravity = Gravity.END or Gravity.CENTER_VERTICAL }
        header.addView(status, LinearLayout.LayoutParams(0, dp(36), 1f))
        root.addView(header, LinearLayout.LayoutParams(-1, dp(38)))

        val stage = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; setPadding(0, dp(7), 0, dp(7)) }
        val left = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(0, 0, dp(9), 0) }
        left.addView(txt("TARGET APPLICATION", 10f, green, true))
        gamePicker = Spinner(this).apply {
            adapter = ArrayAdapter(this@MainActivity, android.R.layout.simple_spinner_dropdown_item, games.map { it.name })
            background = shape(Color.rgb(23, 34, 49), Color.rgb(55, 78, 103)); setPadding(dp(7), 0, dp(7), 0)
        }
        left.addView(gamePicker, LinearLayout.LayoutParams(-1, dp(42)).apply { topMargin = dp(5); bottomMargin = dp(8) })
        network = txt("Reading active network…", 11f, white).apply { gravity = Gravity.TOP; setPadding(dp(9), dp(8), dp(9), dp(8)) }
        left.addView(card("LIVE NETWORK SNAPSHOT", network), LinearLayout.LayoutParams(-1, 0, 1f))
        stage.addView(left, LinearLayout.LayoutParams(0, -1, 0.88f))

        val center = FrameLayout(this).apply { background = shape(Color.rgb(9, 16, 27), Color.rgb(43, 67, 94)) }
        val earth = object : View(this@MainActivity) {
            private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
            private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = dp(1).toFloat() }
            private var phase = 0f
            private val tick = object : Runnable { override fun run() { phase += .035f; if (phase > 6.283f) phase = 0f; invalidate(); postDelayed(this, 55L) } }
            override fun onAttachedToWindow() { super.onAttachedToWindow(); post(tick) }
            override fun onDetachedFromWindow() { removeCallbacks(tick); super.onDetachedFromWindow() }
            override fun onDraw(canvas: Canvas) {
                super.onDraw(canvas)
                val cx = width / 2f; val cy = height / 2f + dp(8); val r = minOf(width, height) * .275f
                fill.shader = android.graphics.RadialGradient(cx, cy, r * 1.7f,
                    intArrayOf(Color.argb(65, 69, 157, 224), Color.TRANSPARENT), null, android.graphics.Shader.TileMode.CLAMP)
                canvas.drawCircle(cx, cy, r * 1.7f, fill); fill.shader = null
                fill.color = Color.rgb(20, 66, 105); canvas.drawCircle(cx, cy, r, fill)
                stroke.color = Color.rgb(90, 163, 205); canvas.drawCircle(cx, cy, r, stroke)
                val land = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.rgb(105, 166, 183) }
                val continents = Path().apply {
                    moveTo(cx-r*.72f, cy-r*.22f); lineTo(cx-r*.48f, cy-r*.53f); lineTo(cx-r*.12f, cy-r*.43f)
                    lineTo(cx+r*.02f, cy-r*.15f); lineTo(cx-r*.18f, cy+r*.03f); lineTo(cx-r*.31f, cy+r*.45f)
                    lineTo(cx-r*.54f, cy+r*.26f); close()
                    moveTo(cx+r*.18f, cy-r*.48f); lineTo(cx+r*.58f, cy-r*.32f); lineTo(cx+r*.68f, cy+r*.03f)
                    lineTo(cx+r*.42f, cy+r*.28f); lineTo(cx+r*.22f, cy+r*.12f); lineTo(cx+r*.09f, cy-r*.12f); close()
                }
                canvas.save(); canvas.clipPath(Path().apply { addCircle(cx, cy, r, Path.Direction.CW) }); canvas.drawPath(continents, land)
                canvas.save(); canvas.rotate((phase * 57.2958f) % 360f, cx, cy)
                canvas.drawOval(cx-r*.38f, cy-r, cx+r*.38f, cy+r, stroke); canvas.restore()
                stroke.color = Color.argb(190, 178, 224, 255)
                val scanY = cy + kotlin.math.sin(phase.toDouble()).toFloat() * r * .78f
                canvas.drawLine(cx-r, scanY, cx+r, scanY, stroke); canvas.restore()
                stroke.color = Color.argb(105, 104, 183, 235)
                canvas.drawOval(cx-r*1.35f, cy-r*.48f, cx+r*1.35f, cy+r*.48f, stroke)
                canvas.save(); canvas.rotate(-28f, cx, cy)
                canvas.drawOval(cx-r*1.35f, cy-r*.48f, cx+r*1.35f, cy+r*.48f, stroke); canvas.restore()
            }
        }
        center.addView(earth, FrameLayout.LayoutParams(-1, -1))
        val centerTitle = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER
            addView(txt("GLOBAL NETWORK VIEW", 10f, green, true).apply { gravity = Gravity.CENTER })
            addView(txt("LOCAL ROUTE  •  LIVE SCAN", 9f, muted).apply { gravity = Gravity.CENTER })
        }
        center.addView(centerTitle, FrameLayout.LayoutParams(-1, dp(42), Gravity.TOP))
        stage.addView(center, LinearLayout.LayoutParams(0, -1, 1.42f).apply { leftMargin = dp(2); rightMargin = dp(9) })

        val right = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val metricRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        dns = txt("—", 17f, white, true); tcp = txt("—", 17f, white, true)
        metricRow.addView(card("DNS RESPONSE", dns), LinearLayout.LayoutParams(0, dp(73), 1f))
        metricRow.addView(card("TCP CONNECT", tcp), LinearLayout.LayoutParams(0, dp(73), 1f).apply { leftMargin = dp(7) })
        right.addView(metricRow)
        log = txt("SESSION REPORT\nWaiting for analysis…\n\nPath MTU       —\nPacket loss    —\nJitter         —\nVPN status     STOPPED\n\nNo settings have been applied.", 10f, white)
            .apply { gravity = Gravity.TOP; setPadding(dp(10), dp(8), dp(8), dp(7)) }
        right.addView(card("PERFORMANCE & ENGINE REPORT", log), LinearLayout.LayoutParams(-1, 0, 1f).apply { topMargin = dp(8) })
        stage.addView(right, LinearLayout.LayoutParams(0, -1, 1.02f))
        root.addView(stage, LinearLayout.LayoutParams(-1, 0, 1f))

        val footer = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        footer.addView(txt("NETWORK MONITOR   •   DNS ENGINE   •   MTU ANALYSIS   •   SESSION DATA", 9f, muted),
            LinearLayout.LayoutParams(0, dp(47), 1f))
        startButton = Button(this).apply {
            text = "START ENGINE"; isAllCaps = false; textSize = 12f; setTextColor(Color.rgb(7, 15, 24))
            background = shape(Color.rgb(125, 202, 244)); setOnClickListener { runTests() }
        }
        footer.addView(startButton, LinearLayout.LayoutParams(dp(145), dp(42)).apply { leftMargin = dp(7) })
        enterButton = Button(this).apply {
            text = "ENTER GAME"; isAllCaps = false; textSize = 12f; setTextColor(white)
            background = shape(Color.rgb(35, 51, 70), Color.rgb(77, 111, 145)); isEnabled = false; alpha = .45f
            setOnClickListener { launchSelectedGame() }
        }
        footer.addView(enterButton, LinearLayout.LayoutParams(dp(132), dp(42)).apply { leftMargin = dp(7) })
        root.addView(footer, LinearLayout.LayoutParams(-1, dp(48)))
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
