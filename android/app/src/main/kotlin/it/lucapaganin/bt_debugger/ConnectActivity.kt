package it.lucapaganin.bt_debugger

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.widget.Toast

/**
 * Icona "Connetti Alpine": un tocco avvia i tentativi di connessione e si chiude subito,
 * senza aprire l'app. Se manca qualcosa (permessi, dispositivo, Bluetooth) apre l'app.
 */
class ConnectActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        AutoConnect.init(this)
        val permitted = Build.VERSION.SDK_INT < 31 ||
            checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED
        val problem = when {
            !permitted -> "Concedi prima i permessi Bluetooth"
            !AutoConnect.hasTarget() -> "Scegli prima l'autoradio in Dispositivi e impostala come monitorata"
            BtBridge.adapter?.isEnabled != true -> "Il Bluetooth è spento"
            else -> null
        }
        if (problem == null) {
            try {
                AutoConnectService.start(this)
                toast("Mi collego all'autoradio…")
            } catch (e: Exception) {
                toast("Non riesco a partire: ${e.message}")
            }
        } else {
            toast(problem)
            startActivity(Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        }
        finish()
    }

    private fun toast(msg: String) = Toast.makeText(applicationContext, msg, Toast.LENGTH_LONG).show()
}
