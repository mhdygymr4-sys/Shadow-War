package com.shadowwar

import android.app.Activity
import android.graphics.Color
import android.graphics.Typeface
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.widget.*
import java.util.concurrent.Executors

class MainActivity : Activity() {
    private val worker = Executors.newSingleThreadExecutor()
    private lateinit var status: TextView
    private lateinit var dnsValue: TextView
    private lateinit var tcpValue: TextView
    private lateinit var networkValue: TextView
    private lateinit var logValue: TextView
    private var running = false

    private val bg = Color.rgb(5, 10, 8)
    private val panel = Color.rgb(14, 25, 19)
    private val green = Color.rgb(77, 255, 139)
    private val muted = Color.rgb(155, 180, 164)
    private val white = Color.rgb(235, 245, 238)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.statusBarColor = bg
        window.navigationBarColor = bg
        window.decorView.systemUiVisibility =
            View.SYSTEM_UI_FLAG_FULLSCREEN or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or
            View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
        buildUi()
        refreshNetwork()
    }

    private fun buildUi() {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(bg)
            setPadding(22, 14, 22, 14)
        }

        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val brand = TextView(this).apply {
            text = "SHADOW WAR"
            textSize = 25f
            setTextColor(green)
            typeface = Typeface.create("sans-serif-black", Typeface.BOLD)
        }
        val sub = TextView(this).apply {
            text = "  /  LOCAL NETWORK ENGINE"
            textSize = 11f
            setTextColor(muted)
        }
        header.addView(brand)
        header.addView(sub)
        status = TextView(this).apply {
            text = "READY  •  DIAGNOSTICS ONLY"
            textSize = 11f
            setTextColor(green)
            gravity = Gravity.END
        }
        header.addView(status, LinearLayout.LayoutParams(0, -2, 1f))
        root.addView(header)

        val body = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, 18, 0, 0)
        }

        val left = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        left.addView(sectionTitle("GAME PROFILE"))
        val game = Spinner(this).apply {
            adapter = ArrayAdapter(
                this@MainActivity,
                android.R.layout.simple_spinner_dropdown_item,
                listOf("Call of Duty Mobile", "PUBG Mobile", "Free Fire", "Other")
            )
        }
        left.addView(game, matchWrap())
        left.addView(sectionTitle("NETWORK SNAPSHOT"))
        networkValue = valueText("Checking network…")
        left.addView(card(networkValue), LinearLayout.LayoutParams(-1, 0, 1f))
        body.addView(left, LinearLayout.LayoutParams(0, -1, 1.05f))

        val right = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(14, 0, 0, 0)
        }
        val metrics = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val dnsBox = metricCard("DNS TEST", "Not tested")
        dnsValue = dnsBox.second
        val tcpBox = metricCard("TCP CONNECT", "Not tested")
        tcpValue = tcpBox.second
        metrics.addView(dnsBox.first, LinearLayout.LayoutParams(0, 92, 1f))
        metrics.addView(tcpBox.first, LinearLayout.LayoutParams(0, 92, 1f).apply { leftMargin = 10 })
        right.addView(metrics)

        right.addView(sectionTitle("ENGINE STATUS"))
        logValue = valueText(
            "• DNS probe: ready\n" +
            "• TCP reachability: ready\n" +
            "• MTU discovery: pending safe probe design\n" +
            "• UDP tunnel: not enabled\n" +
            "• Packet capture/logging: disabled"
        )
        right.addView(card(logValue), LinearLayout.LayoutParams(-1, 0, 1f))

        val buttons = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val test = Button(this).apply {
            text = "RUN NETWORK TESTS"
            setTextColor(Color.BLACK)
            setBackgroundColor(green)
            setOnClickListener { runTests() }
        }
        val refresh = Button(this).apply {
            text = "REFRESH"
            setTextColor(white)
            setBackgroundColor(panel)
            setOnClickListener { refreshNetwork() }
        }
        buttons.addView(test, LinearLayout.LayoutParams(0, 52, 1f))
        buttons.addView(refresh, LinearLayout.LayoutParams(0, 52, 1f).apply { leftMargin = 10 })
        right.addView(buttons)
        body.addView(right, LinearLayout.LayoutParams(0, -1, 1.35f))

        root.addView(body, LinearLayout.LayoutParams(-1, 0, 1f))
        setContentView(root)
    }

    private fun sectionTitle(s: String) = TextView(this).apply {
        text = s
        textSize = 11f
        setTextColor(green)
        typeface = Typeface.DEFAULT_BOLD
        setPadding(0, 12, 0, 7)
    }

    private fun valueText(s: String) = TextView(this).apply {
        text = s
        textSize = 13f
        setTextColor(white)
        setPadding(12, 10, 12, 10)
    }

    private fun card(content: TextView) = FrameLayout(this).apply {
        setBackgroundColor(panel)
        addView(content)
    }

    private fun metricCard(title: String, initial: String): Pair<View, TextView> {
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(12, 10, 12, 8)
            setBackgroundColor(panel)
        }
        box.addView(TextView(this).apply {
            text = title
            textSize = 10f
            setTextColor(green)
            typeface = Typeface.DEFAULT_BOLD
        })
        val value = TextView(this).apply {
            text = initial
            textSize = 17f
            setTextColor(white)
            setPadding(0, 9, 0, 0)
        }
        box.addView(value)
        return Pair(box, value)
    }

    private fun matchWrap() = LinearLayout.LayoutParams(-1, -2)

    private fun refreshNetwork() {
        worker.execute {
            val info = NetworkDiagnostics.networkSummary(this)
            runOnUiThread { networkValue.text = info }
        }
    }

    private fun runTests() {
        if (running) return
        running = true
        status.text = "TESTING…"
        dnsValue.text = "Testing…"
        tcpValue.text = "Testing…"
        worker.execute {
            val dns = NetworkDiagnostics.dnsProbe("1.1.1.1")
            val tcp = NetworkDiagnostics.tcpConnect("1.1.1.1", 443)
            runOnUiThread {
                dnsValue.text = dns
                tcpValue.text = tcp
                status.text = "TEST COMPLETE"
                running = false
            }
        }
    }

    override fun onDestroy() {
        worker.shutdownNow()
        super.onDestroy()
    }
}
