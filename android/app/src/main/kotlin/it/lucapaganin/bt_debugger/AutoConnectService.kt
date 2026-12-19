package it.lucapaganin.bt_debugger

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.bluetooth.BluetoothA2dp
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothHeadset
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.widget.Toast

/**
 * Foreground service su richiesta: vive solo per la durata dei tentativi (al massimo
 * [AutoConnect.WINDOW_MS]), poi si ferma da solo. Nessun trigger automatico: parte
 * dall'icona "Connetti Alpine" o dal pulsante nella scheda Monitor.
 */
class AutoConnectService : Service() {
    companion object {
        @Volatile
        var running = false
        private const val CHANNEL = "auto_connect"
        private const val NOTIF_ID = 1002
        private const val ACTION_CONNECT = "it.lucapaganin.bt_debugger.CONNECT"
        private const val ACTION_STOP = "it.lucapaganin.bt_debugger.STOP_CONNECT"

        fun start(context: Context) {
            val i = Intent(context, AutoConnectService::class.java).setAction(ACTION_CONNECT)
            if (Build.VERSION.SDK_INT >= 26) context.startForegroundService(i) else context.startService(i)
        }
    }

    private var receiverRegistered = false

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (!AutoConnect.isTarget(deviceAddress(intent))) return
            when (intent.action) {
                BluetoothDevice.ACTION_BOND_STATE_CHANGED ->
                    if (intent.getIntExtra(BluetoothDevice.EXTRA_BOND_STATE, -1) == BluetoothDevice.BOND_BONDED) {
                        AutoConnect.onRebonded()
                    }
                BluetoothA2dp.ACTION_CONNECTION_STATE_CHANGED, BluetoothHeadset.ACTION_CONNECTION_STATE_CHANGED ->
                    AutoConnect.onProfileChanged()
            }
        }
    }

    @Suppress("DEPRECATION")
    private fun deviceAddress(intent: Intent): String? = try {
        val d: BluetoothDevice? = if (Build.VERSION.SDK_INT >= 33) {
            intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE, BluetoothDevice::class.java)
        } else {
            intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE)
        }
        d?.address
    } catch (_: Throwable) {
        null
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        AutoConnect.init(this)
        createChannel()
        try {
            val n = build()
            if (Build.VERSION.SDK_INT >= 29) {
                startForeground(NOTIF_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
            } else {
                startForeground(NOTIF_ID, n)
            }
        } catch (e: Exception) {
            EventStore.emit("auto", "AUTO_SERVICE_ERROR", "Impossibile avviare la connessione: ${e.message}")
            stopSelf()
            return
        }

        val filter = IntentFilter().apply {
            addAction(BluetoothDevice.ACTION_BOND_STATE_CHANGED)
            addAction(BluetoothA2dp.ACTION_CONNECTION_STATE_CHANGED)
            addAction(BluetoothHeadset.ACTION_CONNECTION_STATE_CHANGED)
        }
        if (Build.VERSION.SDK_INT >= 33) {
            registerReceiver(receiver, filter, Context.RECEIVER_EXPORTED)
        } else {
            registerReceiver(receiver, filter)
        }
        receiverRegistered = true
        running = true
        AutoConnect.onFinished = { ok ->
            Toast.makeText(
                applicationContext,
                if (ok) "Autoradio collegata" else "Autoradio non collegata",
                Toast.LENGTH_LONG,
            ).show()
            stopSelf()
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_CONNECT -> if (running) AutoConnect.startWindow("richiesta manuale")
            ACTION_STOP -> {
                AutoConnect.cancelWindow("fermata da te")
                stopSelf()
            }
            else -> stopSelf()
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        AutoConnect.onFinished = null
        if (receiverRegistered) {
            try {
                unregisterReceiver(receiver)
            } catch (_: Exception) {
            }
            receiverRegistered = false
        }
        running = false
        AutoConnect.cancelWindow("servizio fermato")
        super.onDestroy()
    }

    private fun createChannel() {
        if (Build.VERSION.SDK_INT >= 26) {
            val ch = NotificationChannel(CHANNEL, "Connessione autoradio", NotificationManager.IMPORTANCE_LOW)
            ch.description = "Visibile solo durante i tentativi di connessione"
            getSystemService(NotificationManager::class.java).createNotificationChannel(ch)
        }
    }

    private fun build(): Notification {
        val flags = PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        val open = PendingIntent.getActivity(
            this, 1,
            Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            flags,
        )
        val stop = PendingIntent.getService(
            this, 2,
            Intent(this, AutoConnectService::class.java).setAction(ACTION_STOP),
            flags,
        )
        @Suppress("DEPRECATION")
        val b = if (Build.VERSION.SDK_INT >= 26) Notification.Builder(this, CHANNEL) else Notification.Builder(this)
        @Suppress("DEPRECATION")
        return b.setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
            .setContentTitle("Connessione all'autoradio…")
            .setContentText("Si chiude da sola appena collegata, al massimo dopo ${AutoConnect.WINDOW_MS / 60_000} minuti")
            .setOngoing(true)
            .setContentIntent(open)
            .addAction(Notification.Action.Builder(0, "Ferma", stop).build())
            .build()
    }
}
