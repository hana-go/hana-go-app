package com.hanago.app

import android.app.Activity
import android.content.Intent
import android.graphics.Color
import android.os.Build
import android.os.Bundle
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ScrollView
import android.widget.TextView
import org.mozilla.geckoview.GeckoRuntime
import org.mozilla.geckoview.GeckoSession
import org.mozilla.geckoview.GeckoView
import kotlin.concurrent.thread

class MainActivity : Activity() {

    private lateinit var runtime: GeckoRuntime
    private lateinit var session: GeckoSession
    private lateinit var geckoView: GeckoView
    private lateinit var status: TextView
    private lateinit var statusScroll: ScrollView
    @Volatile
    private var destroyed = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        runtime = GeckoRuntime.create(this)
        session = GeckoSession()
        session.open(runtime)
        geckoView = GeckoView(this)
        geckoView.setSession(session)
        geckoView.visibility = View.INVISIBLE

        status = TextView(this).apply {
            setTextColor(Color.parseColor("#3a3a3a"))
            setBackgroundColor(Color.parseColor("#f7f1e7"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            setPadding(32, 48, 32, 32)
            gravity = Gravity.TOP
        }
        statusScroll = ScrollView(this).apply {
            addView(status)
            setBackgroundColor(Color.parseColor("#f7f1e7"))
        }

        val root = FrameLayout(this).apply {
            addView(
                geckoView,
                FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT
                )
            )
            addView(
                statusScroll,
                FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT
                )
            )
        }
        setContentView(root)

        val svc = Intent(this, HanaEngineService::class.java)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) startForegroundService(svc) else startService(svc)
        watch()
    }

    /** 轮询 EngineHost：刷日志；port 一出现就把 GeckoView 指到 /mobile/。 */
    private fun watch() {
        thread(name = "ui-watch") {
            var lastLogVersion = -1L
            var loadedPort = -1
            while (!destroyed) {
                val port = EngineHost.port
                val logs = EngineHost.logs()
                val version = EngineHost.logVersion
                val showGecko = port != null && port != loadedPort
                if (showGecko) loadedPort = port!!
                runOnUiThread {
                    if (destroyed) return@runOnUiThread
                    if (version != lastLogVersion) {
                        lastLogVersion = version
                        status.text = logs.joinToString("\n")
                        statusScroll.post { statusScroll.fullScroll(View.FOCUS_DOWN) }
                    }
                    if (showGecko) {
                        statusScroll.visibility = View.GONE
                        geckoView.visibility = View.VISIBLE
                        session.loadUri("http://127.0.0.1:$port/mobile/")
                    }
                }
                Thread.sleep(200)
            }
        }
    }

    override fun onDestroy() {
        destroyed = true
        try {
            session.close()
        } catch (_: Throwable) {
        }
        try {
            runtime.shutdown()
        } catch (_: Throwable) {
        }
        super.onDestroy()
    }
}
