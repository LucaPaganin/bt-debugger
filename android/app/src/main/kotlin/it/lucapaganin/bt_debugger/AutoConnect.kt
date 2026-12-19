package it.lucapaganin.bt_debugger

import android.bluetooth.BluetoothA2dp
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothHeadset
import android.bluetooth.BluetoothProfile
import android.bluetooth.BluetoothSocket
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import java.lang.reflect.InvocationTargetException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID

/**
 * Connessione avviata dal telefono, solo su richiesta. Con l'Alpine la connessione riesce quando la
 * avvia il telefono (la link key viene rifiutata ma il pairing Just Works si rifà da
 * solo), mentre fallisce quando la avvia la radio. Qui, dentro una "finestra" aperta
 * da un tocco (icona "Connetti Alpine" o pulsante nella scheda Monitor), il
 * telefono chiama la radio ogni [RETRY_MS] finché HFP o A2DP risultano connessi.
 *
 * Strategie, in ordine:
 *  1. connect() dei profili HFP/A2DP, cioè quello che fanno le Impostazioni. È un'API
 *     di sistema: su Android recenti può essere negata, e allora non la si riprova.
 *  2. Socket RFCOMM sicuro verso il servizio vivavoce (0x111E): costringe il telefono a
 *     fare page, aprire il link e autenticarsi (rifacendo il pairing se serve). Poi si
 *     chiude subito e si lascia alla radio o allo stack il collegamento dei profili.
 */
object AutoConnect {
    private const val PREFS = "bt_debugger"
    private val HFP_UUID: UUID = UUID.fromString("0000111e-0000-1000-8000-00805f9b34fb")

    const val RETRY_MS = 30_000L
    /** Attesa ridotta quando il tentativo è caduto subito dopo un nuovo pairing. */
    const val FAST_RETRY_MS = 3_000L
    /** Entro quanto dal nuovo pairing una caduta dei profili conta come "caduta per pairing". */
    private const val REBOND_RECENT_MS = 5_000L
    /** Massimo di tentativi ravvicinati per finestra, poi si torna a [RETRY_MS]. */
    private const val MAX_FAST_RETRIES = 8
    /** Durata massima dei tentativi dopo un tocco. */
    const val WINDOW_MS = 3 * 60_000L
    private const val PROXY_WAIT_MS = 200L
    private const val PROXY_WAIT_TRIES = 15
    private const val SOCKET_TIMEOUT_MS = 25_000L
    private const val PROFILE_CHECK_MS = 12_000L

    private lateinit var ctx: Context
    private val main = Handler(Looper.getMainLooper())
    private val timeFmt = SimpleDateFormat("HH:mm", Locale.ITALY)

    @Volatile var windowUntil = 0L
        private set
    @Volatile var windowReason: String? = null
        private set
    @Volatile var lastResult: String? = null
        private set
    @Volatile var attempts = 0
        private set

    @Volatile private var attempting = false
    @Volatile private var socket: BluetoothSocket? = null
    private var recorderHeld = false
    private var linkOkNoProfiles = 0
    private var lastRebondAt = 0L
    private var fastRetries = 0
    /** Un tentativo ravvicinato è già in coda: altri eventi non devono rimandarlo. */
    private var fastPending = false
    /** null = non ancora provato, true = funziona, false = negato da Android. */
    private var systemConnectAllowed: Boolean? = null

    fun init(context: Context) {
        ctx = context.applicationContext
        BtBridge.init(ctx)
        BtBridge.ensureProxies()
        EventStore.init(ctx)
    }

    private fun prefs() = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun hasTarget(): Boolean = targetAddress() != null

    /** Avvisato sul main thread quando i tentativi finiscono (true = collegata). */
    var onFinished: ((Boolean) -> Unit)? = null

    private fun targetAddress(): String? = prefs().getString("target_address", null)

    private fun targetDevice(): BluetoothDevice? {
        val addr = targetAddress() ?: return null
        return try {
            BtBridge.adapter?.getRemoteDevice(addr)
        } catch (_: Throwable) {
            null
        }
    }

    fun isTarget(address: String?): Boolean =
        address != null && address.equals(targetAddress(), ignoreCase = true)

    fun windowActive(): Boolean = windowUntil > System.currentTimeMillis()

    fun status(): Map<String, Any?> = mapOf(
        "serviceRunning" to AutoConnectService.running,
        "windowUntil" to windowUntil.takeIf { it > System.currentTimeMillis() },
        "windowReason" to windowReason,
        "attempts" to attempts,
        "lastResult" to lastResult,
        "target" to targetAddress(),
        "systemConnect" to systemConnectAllowed,
    )

    // ---------------------------------------------------------------- stato profili

    private fun state(profile: BluetoothProfile?, d: BluetoothDevice): Int =
        try {
            profile?.getConnectionState(d) ?: BluetoothProfile.STATE_DISCONNECTED
        } catch (_: Throwable) {
            BluetoothProfile.STATE_DISCONNECTED
        }

    fun isProfileConnected(d: BluetoothDevice): Boolean {
        BtBridge.ensureProxies()
        return state(BtBridge.headsetProxy, d) == BluetoothProfile.STATE_CONNECTED ||
            state(BtBridge.a2dpProxy, d) == BluetoothProfile.STATE_CONNECTED
    }

    private fun isProfileConnecting(d: BluetoothDevice): Boolean =
        state(BtBridge.headsetProxy, d) == BluetoothProfile.STATE_CONNECTING ||
            state(BtBridge.a2dpProxy, d) == BluetoothProfile.STATE_CONNECTING

    private fun profilesText(d: BluetoothDevice): String {
        val hfp = BtNames.connState(state(BtBridge.headsetProxy, d))
        val a2dp = BtNames.connState(state(BtBridge.a2dpProxy, d))
        return "HFP $hfp, A2DP $a2dp"
    }

    // ---------------------------------------------------------------- finestra

    /**
     * Apre la finestra di tentativi; se è già aperta la prolunga e riprova subito.
     * Dopo un avvio a freddo i proxy dei profili arrivano in ritardo: senza di loro non si
     * può né sapere se la radio è già collegata né chiamare connect(), quindi si aspettano.
     */
    fun startWindow(reason: String) {
        main.post { whenProxiesReady(PROXY_WAIT_TRIES) { openWindow(reason) } }
    }

    private fun whenProxiesReady(triesLeft: Int, then: () -> Unit) {
        BtBridge.ensureProxies()
        val ready = BtBridge.headsetProxy != null && BtBridge.a2dpProxy != null
        if (ready || triesLeft <= 0) then()
        else main.postDelayed({ whenProxiesReady(triesLeft - 1, then) }, PROXY_WAIT_MS)
    }

    private fun openWindow(reason: String) {
        if (!AutoConnectService.running) return // fermata mentre si aspettavano i proxy
        val d = targetDevice()
        if (d == null) {
            log("AUTO_NO_TARGET", "Connessione: nessun dispositivo monitorato. Sceglilo in Dispositivi.")
            onFinished?.invoke(false)
            return
        }
        val name = BtRecorder.safeName(d)
        if (isProfileConnected(d)) {
            lastResult = "già connessa (${profilesText(d)})"
            log("AUTO_ALREADY", "Connessione: $lastResult", d.address, name)
            onFinished?.invoke(true)
            return
        }
        val already = windowActive()
        windowUntil = System.currentTimeMillis() + WINDOW_MS
        windowReason = reason
        linkOkNoProfiles = 0
        lastRebondAt = 0L
        fastRetries = 0
        fastPending = false
        if (!already) attempts = 0
        if (!recorderHeld) {
            BtRecorder.acquire(ctx)
            recorderHeld = true
        }
        log(
            "AUTO_WINDOW_START",
            "Connessione: $reason → il telefono chiama la radio fino alle ${timeFmt.format(Date(windowUntil))}",
            d.address, name,
        )
        main.removeCallbacks(tick)
        main.post(tick)
    }

    /** Chiamata dal servizio quando un profilo del target cambia stato: verifica subito. */
    fun onProfileChanged() {
        if (!windowActive()) return
        main.removeCallbacks(checkOnly)
        main.post(checkOnly)
    }

    /**
     * Chiamata dal servizio quando il target torna BONDED. Con l'Alpine il pairing si rifà a
     * ogni connessione e spesso i profili cadono nello stesso istante: in quel caso si
     * riprova dopo [FAST_RETRY_MS] invece di [RETRY_MS]. L'ordine fra questo evento e la
     * caduta dei profili non è garantito, quindi si ricontrolla in entrambi i casi.
     */
    fun onRebonded() {
        if (!windowActive()) return
        lastRebondAt = SystemClock.elapsedRealtime()
        onProfileChanged()
    }

    fun cancelWindow(reason: String) {
        main.post {
            if (windowUntil == 0L) return@post
            endWindow(reason, ok = false)
        }
    }

    private fun endWindow(result: String, ok: Boolean) {
        windowUntil = 0L
        main.removeCallbacks(tick)
        main.removeCallbacks(checkOnly)
        lastResult = result
        val d = targetDevice()
        log(if (ok) "AUTO_OK" else "AUTO_STOP", "Connessione: $result", d?.address, d?.let { BtRecorder.safeName(it) })
        if (recorderHeld) {
            BtRecorder.release()
            recorderHeld = false
        }
        onFinished?.invoke(ok)
    }

    /** Controllo di successo senza tentativo (dopo un cambio di profilo). */
    private val checkOnly = Runnable {
        val d = targetDevice()
        if (d != null && isProfileConnected(d)) {
            endWindow("connessa dopo $attempts tentativi (${profilesText(d)})", ok = true)
        } else if (d != null && windowActive() && !fastPending) {
            val rebonded = lastRebondAt != 0L && SystemClock.elapsedRealtime() - lastRebondAt < REBOND_RECENT_MS
            val fast = rebonded && !isProfileConnecting(d) && fastRetries < MAX_FAST_RETRIES
            if (fast) {
                lastRebondAt = 0L
                fastRetries += 1
                fastPending = true
                log("AUTO_FAST_RETRY", "Caduta subito dopo il nuovo pairing: riprovo fra ${FAST_RETRY_MS / 1000} s", d.address, BtRecorder.safeName(d))
            }
            main.removeCallbacks(tick)
            main.postDelayed(tick, if (fast) FAST_RETRY_MS else RETRY_MS)
        }
    }

    private val tick: Runnable = object : Runnable {
        override fun run() {
            fastPending = false
            if (windowUntil == 0L) return
            val d = targetDevice()
            if (d == null) {
                endWindow("nessun dispositivo monitorato", ok = false)
                return
            }
            if (isProfileConnected(d)) {
                endWindow("connessa dopo $attempts tentativi (${profilesText(d)})", ok = true)
                return
            }
            if (System.currentTimeMillis() >= windowUntil) {
                endWindow("finestra scaduta dopo $attempts tentativi senza connessione", ok = false)
                return
            }
            main.removeCallbacks(this)
            main.postDelayed(this, RETRY_MS)
            if (!attempting && !isProfileConnecting(d) && d.bondState != BluetoothDevice.BOND_BONDING) attempt(d)
        }
    }

    // ---------------------------------------------------------------- tentativi

    private fun attempt(d: BluetoothDevice) {
        attempts += 1
        val n = attempts
        if (systemConnectAllowed != false) {
            val (ok, detail) = trySystemConnect(d)
            if (ok) {
                systemConnectAllowed = true
                lastResult = "tentativo $n: connessione chiesta allo stack"
                log("AUTO_ATTEMPT", "Tentativo $n: connect() HFP/A2DP accettato dallo stack ($detail)", d.address, BtRecorder.safeName(d))
                return
            }
            if (systemConnectAllowed == false) {
                log("AUTO_SYSTEM_DENIED", "connect() dei profili negato da Android ($detail): da qui in poi uso il socket RFCOMM", d.address, BtRecorder.safeName(d))
            } else {
                log("AUTO_SYSTEM_FAIL", "Tentativo $n: connect() dei profili non riuscito ($detail), provo il socket RFCOMM", d.address, BtRecorder.safeName(d))
            }
        }
        rfcommKick(d, n)
    }

    /** connect() dei proxy di profilo via reflection. Ritorna (accettato, dettaglio). */
    private fun trySystemConnect(d: BluetoothDevice): Pair<Boolean, String> {
        BtBridge.ensureProxies()
        val parts = mutableListOf<String>()
        var anyOk = false
        var denied = 0
        var tried = 0

        fun call(label: String, proxy: Any?, cls: Class<*>) {
            if (proxy == null) {
                parts += "$label: proxy non pronto"
                return
            }
            tried += 1
            try {
                val r = cls.getMethod("connect", BluetoothDevice::class.java).invoke(proxy, d)
                if (r == true) anyOk = true
                parts += "$label: $r"
            } catch (e: InvocationTargetException) {
                val c = e.targetException
                if (c is SecurityException) denied += 1
                parts += "$label: ${c?.javaClass?.simpleName}"
            } catch (_: NoSuchMethodException) {
                denied += 1
                parts += "$label: API nascosta non accessibile"
            } catch (e: Throwable) {
                parts += "$label: ${e.javaClass.simpleName}"
            }
        }

        call("HFP", BtBridge.headsetProxy, BluetoothHeadset::class.java)
        call("A2DP", BtBridge.a2dpProxy, BluetoothA2dp::class.java)
        if (!anyOk && tried > 0 && denied == tried) systemConnectAllowed = false
        return anyOk to parts.joinToString(", ")
    }

    /**
     * Apre e chiude un socket RFCOMM sicuro verso il vivavoce della radio: page, link ACL,
     * autenticazione (o nuovo pairing). È lo stesso percorso di quando ti colleghi tu dal telefono.
     */
    private fun rfcommKick(d: BluetoothDevice, n: Int) {
        attempting = true
        val addr = d.address
        val name = BtRecorder.safeName(d)
        val watchdog = Runnable {
            if (attempting) try {
                socket?.close()
            } catch (_: Throwable) {
            }
        }
        main.postDelayed(watchdog, SOCKET_TIMEOUT_MS)
        Thread {
            val t0 = System.currentTimeMillis()
            var linkOk = false
            val outcome = try {
                try {
                    BtBridge.adapter?.cancelDiscovery()
                } catch (_: Throwable) {
                }
                val s = d.createRfcommSocketToServiceRecord(HFP_UUID)
                socket = s
                s.use {
                    it.connect()
                    linkOk = true
                    Thread.sleep(300)
                }
                "link aperto e autenticato in ${System.currentTimeMillis() - t0} ms; canale chiuso, ora i profili li collega la radio o lo stack"
            } catch (e: Throwable) {
                "nessun link dopo ${System.currentTimeMillis() - t0} ms (${e.javaClass.simpleName}: ${e.message}): radio spenta, fuori portata o autenticazione rifiutata"
            } finally {
                socket = null
            }
            main.post {
                main.removeCallbacks(watchdog)
                attempting = false
                lastResult = "tentativo $n: $outcome"
                log(if (linkOk) "AUTO_LINK_OK" else "AUTO_LINK_FAIL", "Tentativo $n (RFCOMM): $outcome", addr, name)
                if (linkOk) main.postDelayed({ checkProfilesAfterLink(n) }, PROFILE_CHECK_MS)
            }
        }.start()
    }

    private fun checkProfilesAfterLink(n: Int) {
        if (windowUntil == 0L) return
        val d = targetDevice() ?: return
        if (isProfileConnected(d)) {
            endWindow("connessa al tentativo $n (${profilesText(d)})", ok = true)
            return
        }
        linkOkNoProfiles += 1
        log(
            "AUTO_NO_PROFILES",
            "Tentativo $n: link autenticato ma dopo ${PROFILE_CHECK_MS / 1000} s nessun profilo collegato (${profilesText(d)})",
            d.address, BtRecorder.safeName(d),
        )
        if (linkOkNoProfiles >= 2) {
            endWindow(
                "mi fermo: il link si apre ma né la radio né lo stack collegano HFP/A2DP. Da app normale non si può chiedere il collegamento dei profili",
                ok = false,
            )
        }
    }

    private fun log(action: String, summary: String, address: String? = null, name: String? = null) {
        EventStore.emit("auto", action, summary, address, name)
    }
}
