package kittoku.osc.widget

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.net.VpnService
import android.os.Build
import android.service.quicksettings.TileService
import android.view.View
import android.widget.RemoteViews
import androidx.core.graphics.createBitmap
import androidx.preference.PreferenceManager
import kittoku.osc.R
import kittoku.osc.activity.MainActivity
import kittoku.osc.preference.checkPreferences
import kittoku.osc.service.ACTION_VPN_CONNECT
import kittoku.osc.service.ACTION_VPN_DISCONNECT
import kittoku.osc.service.SstpTileService
import kittoku.osc.service.SstpVpnService
import kittoku.osc.service.VpnState

internal const val ACTION_WIDGET_TOGGLE = "kittoku.osc.WIDGET_TOGGLE"
internal const val ACTION_WIDGET_UPDATE = "kittoku.osc.WIDGET_UPDATE"

internal const val PULSE_FRAME_COUNT = 8
internal const val PULSE_FRAME_INTERVAL = 150L

private const val COLOR_ON = 0xFF2DB45F.toInt()
private const val COLOR_OFF = 0xFF6E6E6E.toInt()

abstract class SstpWidgetProviderBase : AppWidgetProvider() {
    protected abstract val layoutRes: Int

    // Diameter of the circle itself, in dp.
    protected abstract val circleDiameterDp: Int

    // Diameter of the animating ring, in dp. It is bigger than the circle it surrounds.
    protected abstract val pulseDiameterDp: Int

    override fun onUpdate(
        context: Context,
        appWidgetManager: AppWidgetManager,
        appWidgetIds: IntArray,
    ) {
        appWidgetIds.forEach {
            render(context, appWidgetManager, it, SstpVpnService.currentState, null)
        }
    }

    override fun onReceive(context: Context, intent: Intent) {
        when (intent.action) {
            ACTION_WIDGET_TOGGLE -> toggle(context)

            ACTION_WIDGET_UPDATE -> SstpWidgets.updateAllWidgets(context)

            // The system keeps the last drawn snapshot across an app update, so the widget
            // may keep claiming the VPN is up when it is not. Re-register the tile as well.
            Intent.ACTION_MY_PACKAGE_REPLACED -> {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                    TileService.requestListeningState(
                        context,
                        ComponentName(context, SstpTileService::class.java),
                    )
                }

                SstpWidgets.updateAllWidgets(context)
            }

            else -> super.onReceive(context, intent)
        }
    }

    internal fun render(
        context: Context,
        appWidgetManager: AppWidgetManager,
        appWidgetId: Int,
        state: VpnState,
        pulseFrame: Int?,
    ) {
        val views = RemoteViews(context.packageName, layoutRes)

        // Circle colour, ring and label are all derived from the same state value, so they
        // cannot disagree with each other.
        val isOn = (state == VpnState.CONNECTED) || (state == VpnState.CONNECTING)

        views.setImageViewBitmap(
            R.id.widget_power,
            createPowerBitmap(context, isOn),
        )

        if (pulseFrame == null) {
            views.setViewVisibility(R.id.widget_pulse, View.GONE)
        } else {
            views.setViewVisibility(R.id.widget_pulse, View.VISIBLE)
            views.setImageViewBitmap(R.id.widget_pulse, createPulseBitmap(context, pulseFrame, isOn))
        }

        val description = when (state) {
            VpnState.CONNECTED -> R.string.state_connected
            VpnState.CONNECTING -> R.string.state_connecting
            VpnState.DISCONNECTING -> R.string.state_disconnecting
            VpnState.DISCONNECTED -> R.string.state_disconnected
        }

        views.setContentDescription(R.id.widget_container, context.getString(description))

        val toggleIntent = Intent(context, javaClass).apply {
            action = ACTION_WIDGET_TOGGLE
        }

        views.setOnClickPendingIntent(
            R.id.widget_container,
            PendingIntent.getBroadcast(
                context,
                appWidgetId,
                toggleIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            ),
        )

        appWidgetManager.updateAppWidget(appWidgetId, views)
    }

    // The button is drawn to a square bitmap on purpose: a layer-list with a highlight layer
    // gets that layer's aspect as its intrinsic size, and ImageView stretches it, which turns
    // the circle into an oval. Drawing it here keeps the geometry exact.
    private fun createPowerBitmap(context: Context, isOn: Boolean): Bitmap {
        val density = context.resources.displayMetrics.density
        val size = (circleDiameterDp * density).toInt().coerceAtLeast(1)

        val bitmap = createBitmap(size, size)
        val canvas = Canvas(bitmap)

        val paint = Paint(Paint.ANTI_ALIAS_FLAG)

        val center = size / 2f
        val radius = size / 2f

        paint.color = if (isOn) COLOR_ON else COLOR_OFF
        canvas.drawCircle(center, center, radius, paint)

        // Inner shade, as in the sample: stronger while the button is off.
        val innerRadius = radius - (size * 0.10f)
        paint.color = Color.argb(if (isOn) 52 else 92, 0, 0, 0)
        canvas.drawCircle(center, center, innerRadius, paint)

        // Half-height ellipse at the top of the inner circle: the glossy highlight.
        paint.color = Color.argb(if (isOn) 32 else 14, 255, 255, 255)

        val highlight = RectF(
            center - innerRadius,
            center - innerRadius,
            center + innerRadius,
            center,
        )
        canvas.drawOval(highlight, paint)

        return bitmap
    }

    private fun createPulseBitmap(context: Context, frame: Int, isOn: Boolean): Bitmap {
        val density = context.resources.displayMetrics.density
        val size = (pulseDiameterDp * density).toInt().coerceAtLeast(1)

        val bitmap = createBitmap(size, size)
        val canvas = Canvas(bitmap)

        val progress = frame.toFloat() / PULSE_FRAME_COUNT
        val half = size / 2f

        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 2.5f * density
            color = if (isOn) COLOR_ON else COLOR_OFF
            alpha = (200 * (1f - progress)).toInt().coerceIn(0, 255)
        }

        // The ring starts right at the edge of the circle and grows outwards while fading.
        val startRadius = ((circleDiameterDp * density) / 2f) * 1.04f
        val maxRadius = half - (paint.strokeWidth / 2f)
        val endRadius = minOf(maxRadius, startRadius * 1.30f)
        val radius = startRadius + (endRadius - startRadius) * progress

        canvas.drawCircle(half, half, radius, paint)

        return bitmap
    }

    private fun toggle(context: Context) {
        val prefs = PreferenceManager.getDefaultSharedPreferences(context)

        if ((VpnService.prepare(context) != null) || (checkPreferences(prefs) != null)) {
            launchMainActivity(context)
            return
        }

        val targetAction = when (SstpVpnService.currentState) {
            VpnState.CONNECTED, VpnState.CONNECTING -> ACTION_VPN_DISCONNECT

            VpnState.DISCONNECTED -> ACTION_VPN_CONNECT

            VpnState.DISCONNECTING -> {
                // Let the ongoing teardown finish instead of starting a session on top of it.
                SstpWidgets.updateAllWidgets(context)
                return
            }
        }

        try {
            val vpnIntent = Intent(context, SstpVpnService::class.java).setAction(targetAction)

            if ((targetAction == ACTION_VPN_CONNECT) && (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O)) {
                context.startForegroundService(vpnIntent)
            } else {
                context.startService(vpnIntent)
            }
        } catch (_: Exception) {
            launchMainActivity(context)
        }
    }

    private fun launchMainActivity(context: Context) {
        val mainIntent = Intent(context, MainActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }

        context.startActivity(mainIntent)
    }
}

internal object SstpWidgets {
    private val providers by lazy {
        listOf(SstpWidgetSmallProvider(), SstpWidgetLargeProvider())
    }

    fun updateAllWidgets(context: Context) {
        val state = SstpVpnService.currentState

        render(context, state, null)
    }

    // Called only while a connection is being established or torn down.
    fun renderPulse(context: Context, frame: Int) {
        render(context, SstpVpnService.currentState, frame)
    }

    private fun render(context: Context, state: VpnState, pulseFrame: Int?) {
        val manager = AppWidgetManager.getInstance(context)

        providers.forEach { provider ->
            manager.getAppWidgetIds(ComponentName(context, provider.javaClass)).forEach {
                provider.render(context, manager, it, state, pulseFrame)
            }
        }
    }
}
