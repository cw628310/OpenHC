package io.github.gcbond.openhc.hotspotfix

import android.app.Activity
import android.graphics.Color
import android.graphics.Typeface
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.TypedValue
import android.view.Gravity
import android.view.ViewGroup
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView

/**
 * 「车机热点修复」：一个页面、一个按钮。车机屏幕用不着滚动页面，日志区自己滚。
 * 配色照 OpenHC 的深色：背景 #0F172A、卡片 #1E293B、正文 #E2E8F0、强调 #38BDF8。
 */
class MainActivity : Activity() {

    private val main = Handler(Looper.getMainLooper())
    private lateinit var status: TextView
    private lateinit var log: TextView
    private lateinit var run: Button
    private val logText = StringBuilder()
    private var busy = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(buildUi())
    }

    private fun buildUi(): LinearLayout {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#0F172A"))
            setPadding(dp(32), dp(24), dp(32), dp(24))
        }

        root.addView(text(getString(R.string.title), 28f, "#F8FAFC").apply { setTypeface(typeface, Typeface.BOLD) })
        root.addView(text(getString(R.string.subtitle), 15f, "#94A3B8").apply {
            setPadding(0, dp(8), 0, dp(16))
        })

        status = text(getString(R.string.status_idle), 20f, "#38BDF8").apply {
            setTypeface(typeface, Typeface.BOLD)
            setPadding(0, 0, 0, dp(12))
        }
        root.addView(status)

        val buttons = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        run = Button(this).apply {
            text = getString(R.string.action_fix)
            setOnClickListener { start() }
        }
        buttons.addView(run)
        buttons.addView(Button(this).apply {
            text = getString(R.string.action_clear)
            setOnClickListener {
                logText.setLength(0)
                log.text = ""
            }
        })
        root.addView(buttons)

        log = text("", 13f, "#CBD5E1").apply {
            typeface = Typeface.MONOSPACE
            setTextIsSelectable(true)
            setPadding(dp(16), dp(12), dp(16), dp(12))
            setBackgroundColor(Color.parseColor("#1E293B"))
        }
        val scroll = ScrollView(this).apply {
            isFillViewport = true
            addView(log, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        }
        root.addView(scroll, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f).apply {
            topMargin = dp(16)
            bottomMargin = dp(12)
        })

        root.addView(text(getString(R.string.footer), 13f, "#64748B"))
        return root
    }

    private fun start() {
        if (busy) return
        busy = true
        run.isEnabled = false
        status.text = getString(R.string.status_running)
        status.setTextColor(Color.parseColor("#38BDF8"))
        appendLine("— 开始检查车机 hostapd 启动链（安卓 ${android.os.Build.VERSION.RELEASE}）—")
        val app = applicationContext
        Thread({
            HotspotFixer.run(app, onLine = { line ->
                main.post { appendLine(line) }
            }, onDone = { outcome ->
                main.post {
                    busy = false
                    run.isEnabled = true
                    showOutcome(outcome)
                }
            })
        }, "openhc-hotspot-fix").apply { isDaemon = true }.start()
    }

    private fun showOutcome(outcome: HotspotFixer.Outcome) {
        val (textRes, color) = when (outcome) {
            HotspotFixer.Outcome.HEALTHY -> R.string.status_healthy to "#10B981"
            HotspotFixer.Outcome.FIXED -> R.string.status_fixed to "#10B981"
            HotspotFixer.Outcome.NO_ROOT -> R.string.status_no_root to "#F59E0B"
            HotspotFixer.Outcome.NO_ADB -> R.string.status_no_root to "#F59E0B"
            else -> R.string.status_failed to "#F59E0B"
        }
        status.text = getString(textRes)
        status.setTextColor(Color.parseColor(color))
    }

    private fun appendLine(line: String) {
        logText.append(line).append('\n')
        if (logText.length > 200_000) logText.delete(0, 100_000)
        log.text = logText
        (log.parent as? ScrollView)?.let { scroll ->
            scroll.post { scroll.fullScroll(ScrollView.FOCUS_DOWN) }
        }
    }

    private fun text(value: String, size: Float, color: String): TextView = TextView(this).apply {
        text = value
        setTextSize(TypedValue.COMPLEX_UNIT_SP, size)
        setTextColor(Color.parseColor(color))
        gravity = Gravity.START
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()
}
