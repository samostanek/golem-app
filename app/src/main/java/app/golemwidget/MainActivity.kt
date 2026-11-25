package app.golemwidget

import android.app.Activity
import android.appwidget.AppWidgetManager
import android.content.ComponentName
import android.os.Bundle
import android.view.Gravity
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView

/** Minimal launcher screen: lets you pin the widget and force a refresh. */
class MainActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        RefreshWorker.schedulePeriodic(this)

        val pad = (24 * resources.displayMetrics.density).toInt()
        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(pad, pad, pad, pad)
        }
        layout.addView(TextView(this).apply {
            text = "GOLEM Widget"
            textSize = 24f
        })
        layout.addView(TextView(this).apply {
            text = "Shows the latest GOLEM tokamak discharge on your home screen. " +
                "Long-press the home screen → Widgets → GOLEM Widget, or use the button below."
            setPadding(0, pad / 2, 0, pad)
        })

        val awm = getSystemService(AppWidgetManager::class.java)
        if (awm.isRequestPinAppWidgetSupported) {
            layout.addView(Button(this).apply {
                text = "Add widget to home screen"
                setOnClickListener {
                    awm.requestPinAppWidget(ComponentName(this@MainActivity, GolemWidgetReceiver::class.java), null, null)
                }
            })
        }
        layout.addView(Button(this).apply {
            text = "Refresh now"
            setOnClickListener { RefreshWorker.refreshNow(this@MainActivity) }
        })
        setContentView(layout)
    }
}
