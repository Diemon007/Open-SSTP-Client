package kittoku.osc.service

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.ComponentName
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.net.VpnService
import android.os.Build
import android.service.quicksettings.TileService
import androidx.core.app.ActivityCompat
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.ServiceCompat
import androidx.documentfile.provider.DocumentFile
import androidx.preference.PreferenceManager
import kittoku.osc.R
import kittoku.osc.SharedBridge
import kittoku.osc.control.Controller
import kittoku.osc.control.LogWriter
import kittoku.osc.preference.OscPrefKey
import kittoku.osc.preference.accessor.getBooleanPrefValue
import kittoku.osc.preference.accessor.getIntPrefValue
import kittoku.osc.preference.accessor.getURIPrefValue
import kittoku.osc.preference.accessor.resetReconnectionLife
import kittoku.osc.preference.accessor.setBooleanPrefValue
import kittoku.osc.preference.accessor.setIntPrefValue
import kittoku.osc.widget.PULSE_FRAME_COUNT
import kittoku.osc.widget.PULSE_FRAME_INTERVAL
import kittoku.osc.widget.SstpWidgets
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale


internal const val ACTION_VPN_CONNECT = "kittoku.osc.connect"
internal const val ACTION_VPN_DISCONNECT = "kittoku.osc.disconnect"

internal const val DISCONNECT_WATCHDOG_INTERVAL = 3_000L

// The only source of truth about the tunnel for the tile and the widget.
internal enum class VpnState {
    DISCONNECTED,
    CONNECTING,
    CONNECTED,
    DISCONNECTING,
}

internal const val NOTIFICATION_ERROR_CHANNEL = "ERROR"
internal const val NOTIFICATION_RECONNECT_CHANNEL = "RECONNECT"
internal const val NOTIFICATION_DISCONNECT_CHANNEL = "DISCONNECT"
internal const val NOTIFICATION_CERTIFICATE_CHANNEL = "CERTIFICATE"

internal const val NOTIFICATION_ERROR_ID = 1
internal const val NOTIFICATION_RECONNECT_ID = 2
internal const val NOTIFICATION_DISCONNECT_ID = 3
internal const val NOTIFICATION_CERTIFICATE_ID = 4


internal class SstpVpnService : VpnService() {
    internal companion object {
        // Process-local on purpose: when the process is killed (OOM killer, force stop,
        // swipe from recents), this is reset to DISCONNECTED together with the tunnel itself.
        // A preferences flag would survive the death and make the UI claim a dead tunnel is up.
        @Volatile
        internal var currentState = VpnState.DISCONNECTED
            private set
    }

    private lateinit var prefs: SharedPreferences
    private lateinit var listener: SharedPreferences.OnSharedPreferenceChangeListener
    private lateinit var notificationManager: NotificationManagerCompat
    internal lateinit var scope: CoroutineScope

    internal var logWriter: LogWriter? = null
    private var controller: Controller?  = null

    private var jobReconnect: Job? = null
    private var jobPulse: Job? = null

    private fun setRootState(state: Boolean) {
        setBooleanPrefValue(state, OscPrefKey.ROOT_STATE, prefs)
    }

    private fun transitionTo(state: VpnState) {
        currentState = state
        requestTileListening()
        // requestTileListening() only re-binds a tile that is not listening yet; while the
        // shade is open the tile has to redraw itself through its live instance.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            SstpTileService.refreshTile()
        }

        updateWidgetPulse(state)
        SstpWidgets.updateAllWidgets(this)
    }

    // The pulse runs only while a connection is being established or torn down, so it costs
    // nothing while the VPN sits idle or stays connected.
    private fun updateWidgetPulse(state: VpnState) {
        val isTransitional = (state == VpnState.CONNECTING) || (state == VpnState.DISCONNECTING)

        if (!isTransitional) {
            jobPulse?.cancel()
            jobPulse = null

            return
        }

        if (jobPulse?.isActive == true) return

        jobPulse = scope.launch {
            var frame = 0

            while (true) {
                SstpWidgets.renderPulse(this@SstpVpnService, frame)

                delay(PULSE_FRAME_INTERVAL)

                frame = (frame + 1) % PULSE_FRAME_COUNT
            }
        }
    }

    // Called right after the tunnel has been actually established.
    internal fun notifyConnected() {
        if (currentState == VpnState.CONNECTED) return

        transitionTo(VpnState.CONNECTED)
        setRootState(true)
    }

    private fun requestTileListening() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            TileService.requestListeningState(this,
                ComponentName(this, SstpTileService::class.java)
            )
        }
    }

    override fun onCreate() {
        notificationManager = NotificationManagerCompat.from(this)

        prefs = PreferenceManager.getDefaultSharedPreferences(this)

        listener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            if (key == OscPrefKey.ROOT_STATE.name) {
                val newState = getBooleanPrefValue(OscPrefKey.ROOT_STATE, prefs)

                setBooleanPrefValue(newState, OscPrefKey.HOME_CONNECTOR, prefs)
                requestTileListening()
                SstpWidgets.updateAllWidgets(this)
            }
        }

        prefs.registerOnSharedPreferenceChangeListener(listener)

        scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        return when (intent?.action) {
            ACTION_VPN_CONNECT -> {
                startConnection()
                START_STICKY
            }

            ACTION_VPN_DISCONNECT -> {
                stopConnection()
                START_NOT_STICKY
            }

            else -> {
                // Requests without our actions come from the system (service restart,
                // always-on VPN, a stale notification action). They are NOT a request to
                // disconnect, so the current session must be left alone.
                if (currentState == VpnState.DISCONNECTED) {
                    close()
                }

                START_NOT_STICKY
            }
        }
    }

    private fun startConnection() {
        if (currentState != VpnState.DISCONNECTED) {
            // Already connecting/connected (or still tearing down). Restarting the session
            // here is what used to kill a freshly started connection and make the second tap
            // appear to do nothing at all.
            return
        }

        transitionTo(VpnState.CONNECTING)

        beForegrounded()
        resetReconnectionLife(prefs)
        if (getBooleanPrefValue(OscPrefKey.LOG_DO_SAVE_LOG, prefs)) {
            prepareLogWriter()
        }

        logWriter?.write("Establish VPN connection")

        initializeClient()

        setRootState(true)
    }

    private fun stopConnection() {
        if (currentState == VpnState.DISCONNECTED) {
            close()
            return
        }

        if (currentState == VpnState.DISCONNECTING) {
            return
        }

        transitionTo(VpnState.DISCONNECTING)

        // A pending reconnection must not resurrect the session the user is closing.
        jobReconnect?.cancel()
        jobReconnect = null

        val current = controller
        if (current == null) {
            close()
            return
        }

        // Controller kills the session on its own scope and calls close() afterwards, which is
        // what lets the graceful disconnect packet be sent. Calling close() here as well would
        // cancel that scope midway (onDestroy -> scope.cancel) and abort the cleanup.
        current.disconnect()
        controller = null

        // Controller.kill() returns early when its mutex is already taken, so make sure a stuck
        // teardown cannot leave a foreground service (and its notification) behind.
        scope.launch {
            delay(DISCONNECT_WATCHDOG_INTERVAL)
            if (currentState != VpnState.DISCONNECTED) {
                close()
            }
        }
    }

    private fun initializeClient() {
        controller = Controller(SharedBridge(this)).also {
            it.launchJobMain()
        }
    }

    private fun prepareLogWriter() {
        val currentDateTime = SimpleDateFormat("yyyyMMddHHmmss", Locale.getDefault()).format(Date())
        val filename = "log_osc_${currentDateTime}.txt"

        val prefURI = getURIPrefValue(OscPrefKey.LOG_DIR, prefs)
        if (prefURI == null) {
            notifyError("LOG: ERR_NULL_PREFERENCE")
            return
        }

        val dirURI = DocumentFile.fromTreeUri(this, prefURI)
        if (dirURI == null) {
            notifyError("LOG: ERR_NULL_DIRECTORY")
            return
        }

        val fileURI = dirURI.createFile("text/plain", filename)
        if (fileURI == null) {
            notifyError("LOG: ERR_NULL_FILE")
            return
        }

        val stream = contentResolver.openOutputStream(fileURI.uri, "wa")
        if (stream == null) {
            notifyError("LOG: ERR_NULL_STREAM")
            return
        }

        logWriter = LogWriter(stream)
    }

    internal fun launchJobReconnect() {
        jobReconnect = scope.launch {
            try {
                getIntPrefValue(OscPrefKey.RECONNECTION_LIFE, prefs).also {
                    val life = it - 1
                    setIntPrefValue(life, OscPrefKey.RECONNECTION_LIFE, prefs)

                    val message = "Reconnection will be tried (LIFE = $life)"
                    notifyMessage(message, NOTIFICATION_RECONNECT_ID, NOTIFICATION_RECONNECT_CHANNEL)
                    logWriter?.report(message)
                }

                delay(getIntPrefValue(OscPrefKey.RECONNECTION_INTERVAL, prefs) * 1000L)

                initializeClient()
            } catch (_: CancellationException) { }
            finally {
                cancelNotification(NOTIFICATION_RECONNECT_ID)
            }
        }
    }

    private fun beForegrounded() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            arrayOf(
                NOTIFICATION_ERROR_CHANNEL,
                NOTIFICATION_RECONNECT_CHANNEL,
                NOTIFICATION_DISCONNECT_CHANNEL,
                NOTIFICATION_CERTIFICATE_CHANNEL,
            ).map {
                NotificationChannel(it, it, NotificationManager.IMPORTANCE_DEFAULT)
            }.also {
                notificationManager.createNotificationChannels(it)
            }
        }

        val pendingIntent = PendingIntent.getService(
            this,
            0,
            Intent(this, SstpVpnService::class.java).setAction(ACTION_VPN_DISCONNECT),
            PendingIntent.FLAG_ONE_SHOT or PendingIntent.FLAG_IMMUTABLE
        )

        val builder = NotificationCompat.Builder(this, NOTIFICATION_DISCONNECT_CHANNEL).also {
            it.priority = NotificationCompat.PRIORITY_DEFAULT
            it.setOngoing(true)
            it.setAutoCancel(true)
            it.setSmallIcon(R.drawable.ic_baseline_vpn_lock_24)
            it.addAction(R.drawable.ic_baseline_close_24, "DISCONNECT", pendingIntent)
        }

        val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
        } else {
            0
        }

        try {
            ServiceCompat.startForeground(
                this,
                NOTIFICATION_DISCONNECT_ID,
                builder.build(),
                type
            )
        } catch (_: Exception) {
            startForeground(NOTIFICATION_DISCONNECT_ID, builder.build())
        }
    }

    internal fun notifyMessage(message: String, id: Int, channel: String) {
        NotificationCompat.Builder(this, channel).also {
            it.setSmallIcon(R.drawable.ic_baseline_vpn_lock_24)
            it.setContentText(message)
            it.priority = NotificationCompat.PRIORITY_DEFAULT
            it.setAutoCancel(true)

            tryNotify(it.build(), id)
        }
    }

    internal fun notifyError(message: String) {
        notifyMessage(message, NOTIFICATION_ERROR_ID, NOTIFICATION_ERROR_CHANNEL)
    }

    internal fun tryNotify(notification: Notification, id: Int) {
        if (ActivityCompat.checkSelfPermission(
                this,
                Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
        ) {
            notificationManager.notify(id, notification)
        }
    }

    internal fun cancelNotification(id: Int) {
        notificationManager.cancel(id)
    }

    internal fun close() {
        stopForeground(true)
        stopSelf()
    }

    override fun onDestroy() {
        logWriter?.write("Terminate VPN connection")
        logWriter?.close()
        logWriter = null

        controller?.kill(false, null)
        controller = null

        jobPulse?.cancel()
        jobPulse = null

        scope.cancel()

        transitionTo(VpnState.DISCONNECTED)
        setRootState(false)
        prefs.unregisterOnSharedPreferenceChangeListener(listener)
    }
}
