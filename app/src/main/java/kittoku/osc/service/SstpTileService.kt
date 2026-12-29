package kittoku.osc.service

import android.app.PendingIntent
import android.content.ComponentName
import android.content.Intent
import android.graphics.Canvas
import android.graphics.drawable.Icon
import android.net.VpnService
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import androidx.annotation.RequiresApi
import androidx.core.content.ContextCompat
import androidx.core.graphics.createBitmap
import androidx.preference.PreferenceManager
import kittoku.osc.R
import kittoku.osc.activity.MainActivity
import kittoku.osc.preference.checkPreferences
import java.lang.ref.WeakReference


internal const val TILE_RECONCILE_INTERVAL = 4_000L


@RequiresApi(Build.VERSION_CODES.N)
internal class SstpTileService : TileService() {
    internal companion object {
        private var liveTile = WeakReference<SstpTileService>(null)

        // While the tile is listening (the shade is open) neither requestListeningState()
        // nor onStartListening() is called again, so the service cannot rely on them to
        // redraw the tile. It asks the live instance instead.
        internal fun refreshTile() {
            Handler(Looper.getMainLooper()).post {
                liveTile.get()?.renderCurrentState()
            }
        }
    }

    private val prefs by lazy {
        PreferenceManager.getDefaultSharedPreferences(this)
    }

    private val vpnState: VpnState
        get() = SstpVpnService.currentState

    private val isVpnPrepared: Boolean
        get() = VpnService.prepare(this) == null

    // SystemUI loads a resource-based icon in its own process, where the app theme and the
    // vector's attributes are not guaranteed to resolve; when that fails the tile silently
    // falls back to the launcher icon. Handing over a ready bitmap removes that failure mode.
    private val lockIcon: Icon by lazy { buildBitmapIcon(R.drawable.ic_tile_vpn_24) }
    private val syncIcon: Icon by lazy { buildBitmapIcon(R.drawable.ic_tile_sync_24) }

    private fun buildBitmapIcon(resId: Int): Icon {
        val drawable = ContextCompat.getDrawable(this, resId)
            ?: return Icon.createWithResource(this, resId)

        val size = (24 * resources.displayMetrics.density).toInt().coerceAtLeast(1)
        val bitmap = createBitmap(size, size)

        drawable.setBounds(0, 0, size, size)
        drawable.draw(Canvas(bitmap))

        return Icon.createWithBitmap(bitmap)
    }

    private fun renderCurrentState() {
        render(vpnState)
    }

    private fun render(state: VpnState) {
        val tile = qsTile ?: return

        // Icon and label are always set together, so they cannot end up out of sync.
        // Without the VPN permission the service cannot be started from here, so the tap has
        // to lead to the app. STATE_UNAVAILABLE is not used on purpose: some ROMs hide the
        // label and make the tile unclickable, leaving no way to open the app.
        when {
            !isVpnPrepared -> {
                tile.state = Tile.STATE_INACTIVE
                tile.label = getString(R.string.tile_label_setup)
                tile.icon = lockIcon
                tile.contentDescription = null
            }

            state == VpnState.CONNECTED -> {
                tile.state = Tile.STATE_ACTIVE
                tile.label = getString(R.string.tile_label)
                tile.icon = lockIcon
                tile.contentDescription = null
            }

            state == VpnState.CONNECTING -> {
                tile.state = Tile.STATE_INACTIVE
                tile.label = getString(R.string.tile_label_connecting)
                tile.icon = syncIcon
                tile.contentDescription = getString(R.string.tile_content_connecting)
            }

            state == VpnState.DISCONNECTING -> {
                tile.state = Tile.STATE_INACTIVE
                tile.label = getString(R.string.tile_label_disconnecting)
                tile.icon = lockIcon
                tile.contentDescription = getString(R.string.tile_content_disconnecting)
            }

            else -> {
                tile.state = Tile.STATE_INACTIVE
                tile.label = getString(R.string.tile_label)
                tile.icon = lockIcon
                tile.contentDescription = null
            }
        }

        tile.updateTile()
    }

    private fun launchMainActivity() {
        val intent = Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            val pendingIntent = PendingIntent.getActivity(
                this,
                0,
                intent,
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            )
            startActivityAndCollapse(pendingIntent)
        } else {
            try {
                TileService::class.java.getMethod("startActivityAndCollapse", Intent::class.java).invoke(this, intent)
            } catch (_: Exception) {
                startActivity(intent)
            }
        }
    }

    override fun onStartListening() {
        super.onStartListening()

        liveTile = WeakReference(this)

        renderCurrentState()
    }

    override fun onTileAdded() {
        super.onTileAdded()

        requestListeningState(this, ComponentName(this, SstpTileService::class.java))

        renderCurrentState()
    }

    override fun onTileRemoved() {
        liveTile.clear()

        super.onTileRemoved()
    }

    override fun onDestroy() {
        liveTile.clear()

        super.onDestroy()
    }

    private fun startVpnService(action: String) {
        val intent = Intent(this, SstpVpnService::class.java).setAction(action)

        if ((action == ACTION_VPN_CONNECT) && (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O)) {
            startForegroundService(intent)
        } else {
            startService(intent)
        }
    }

    override fun onClick() {
        if (!isVpnPrepared || (checkPreferences(prefs) != null)) {
            launchMainActivity()
            return
        }

        val targetAction = when (vpnState) {
            VpnState.CONNECTED, VpnState.CONNECTING -> ACTION_VPN_DISCONNECT

            VpnState.DISCONNECTED -> ACTION_VPN_CONNECT

            VpnState.DISCONNECTING -> {
                // Let the ongoing teardown finish instead of starting a session on top of it.
                renderCurrentState()
                return
            }
        }

        val isConnecting = targetAction == ACTION_VPN_CONNECT

        // Report the request instantly: the service may need a cold start before it can say
        // anything, and the tile itself gives no feedback while that happens.
        render(if (isConnecting) VpnState.CONNECTING else VpnState.DISCONNECTING)

        try {
            startVpnService(targetAction)
        } catch (_: Exception) {
            renderCurrentState()
            launchMainActivity()
            return
        }

        // Safety net: if the service never picks the request up, do not leave the tile
        // stuck on the transitional label.
        Handler(Looper.getMainLooper()).postDelayed({ renderCurrentState() }, TILE_RECONCILE_INTERVAL)
    }
}
