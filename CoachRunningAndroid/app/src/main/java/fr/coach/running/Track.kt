package fr.coach.running

import android.Manifest
import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.le.BluetoothLeScanner
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.ParcelUuid
import android.os.PowerManager
import android.os.VibrationEffect
import android.os.Vibrator
import android.webkit.JavascriptInterface
import android.webkit.WebView
import androidx.activity.ComponentActivity
import androidx.core.content.ContextCompat
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

/** État partagé entre le service (qui tourne écran éteint) et la page. */
object TrackState {
    val points = ArrayList<DoubleArray>()      // t (ms), lat, lon, altitude, précision, FC
    @Volatile var running = false
    @Volatile var distM = 0.0
    @Volatile var recapM = 0                   // 0 = pas de récap, sinon 1000 ou 5000
    @Volatile var maxPace = 0                  // s/km : alerte si on court plus vite (0 = aucune)
    @Volatile var maxHr = 0                    // bpm : alerte si dépassé (0 = aucune)
    @Volatile var hr = 0
    val hrLog = ArrayList<LongArray>()         // mesures cardio réelles : t (ms), bpm
    @Volatile var nextRecap = 0.0
    @Volatile var lastAlertPace = 0L
    @Volatile var lastAlertHr = 0L
    @Volatile var targetS = 0                  // durée prévue en secondes : 4 vibrations quand elle est atteinte (0 = aucune)
    @Volatile var targetDone = false
    @Volatile var startMs = 0L

    fun reset() {
        synchronized(points) { points.clear() }
        synchronized(hrLog) { hrLog.clear() }
        distM = 0.0; hr = 0; nextRecap = 0.0; lastAlertPace = 0L; lastAlertHr = 0L; targetS = 0; targetDone = false
    }

    @Suppress("DEPRECATION")
    fun buzz(ctx: Context, pattern: LongArray) {
        try {
            val v = ctx.getSystemService(Context.VIBRATOR_SERVICE) as Vibrator
            val eff = VibrationEffect.createWaveform(pattern, -1)
            // Usage « alarme » : Android l'autorise écran éteint ou application en arrière-plan.
            val attrs = android.media.AudioAttributes.Builder()
                .setUsage(android.media.AudioAttributes.USAGE_ALARM)
                .setContentType(android.media.AudioAttributes.CONTENT_TYPE_SONIFICATION)
                .build()
            v.vibrate(eff, attrs)
        } catch (e: Exception) { }
    }
}

/** SOS : appelle les numéros un par un, en haut-parleur. Passe au suivant si personne n'a décroché au bout du délai. */
object SosCaller {
    @Volatile private var gen = 0

    fun hasPerm(ctx: Context): Boolean =
        androidx.core.content.ContextCompat.checkSelfPermission(ctx, android.Manifest.permission.CALL_PHONE) ==
            android.content.pm.PackageManager.PERMISSION_GRANTED

    fun stop() { gen++ }

    private fun sleepS(sec: Int, my: Int): Boolean {
        var left = sec * 1000L
        while (left > 0 && gen == my) { Thread.sleep(500); left -= 500 }
        return gen == my
    }

    @SuppressLint("MissingPermission")
    private fun place(ctx: Context, num: String) {
        try {
            val tm = ctx.getSystemService(Context.TELECOM_SERVICE) as android.telecom.TelecomManager
            val ex = Bundle()
            ex.putBoolean(android.telecom.TelecomManager.EXTRA_START_CALL_WITH_SPEAKERPHONE, true)
            tm.placeCall(android.net.Uri.fromParts("tel", num, null), ex)
        } catch (e: Exception) { }
    }

    fun start(ctx: Context, nums: List<String>, firstS: Int, nextS: Int) {
        stop()
        if (nums.isEmpty() || firstS < 0 || !hasPerm(ctx)) return
        val my = ++gen
        val t = Thread {
            try {
                if (!sleepS(firstS, my)) return@Thread
                var i = 0
                while (gen == my && i < nums.size * 3) {
                    place(ctx, nums[i % nums.size])
                    if (!sleepS(maxOf(nextS, 30), my)) return@Thread
                    val am = ctx.getSystemService(Context.AUDIO_SERVICE) as android.media.AudioManager
                    if (am.mode == android.media.AudioManager.MODE_IN_CALL) return@Thread   // quelqu'un a décroché
                    i++
                }
            } catch (e: Exception) { }
        }
        t.isDaemon = true
        t.start()
    }
}

/** Envoie la trace à Firebase (REST) pour le suivi en direct, même écran éteint. */
object LiveUploader {
    @Volatile private var base = ""        // https://HOTE/live/ID
    @Volatile private var name = ""
    @Volatile private var startMs = 0L
    @Volatile private var finishing = false
    @Volatile private var sosOn = false
    @Volatile private var sosDirty = false
    @Volatile private var sosLat = 0.0
    @Volatile private var sosLon = 0.0
    @Volatile private var sosT = 0L
    private var sent = 0
    private var thread: Thread? = null

    @Volatile private var gen = 0

    fun begin(b: String, n: String, start: Long) {
        end(false)
        base = b; name = n; startMs = start; sent = 0; finishing = false
        val my = ++gen
        val t = Thread {
            while (gen == my && base.isNotEmpty()) {
                val fin = finishing
                flush(fin)
                if (fin) { base = ""; break }
                try { Thread.sleep(8000) } catch (e: InterruptedException) { }
            }
        }
        t.isDaemon = true
        thread = t
        t.start()
    }

    fun active(): Boolean = base.isNotEmpty()

    /** Alerte SOS visible sur la page de suivi. Envoi immédiat (le thread est réveillé). */
    fun setSos(on: Boolean, lat: Double, lon: Double, t: Long) {
        sosOn = on; sosLat = lat; sosLon = lon; sosT = t; sosDirty = true
        thread?.interrupt()
    }

    /** finish = true : dernier envoi puis séance marquée terminée. Sinon : arrêt sans rien envoyer. */
    fun end(finish: Boolean) {
        if (base.isEmpty()) return
        if (finish) { finishing = true; thread?.interrupt() } else { gen++; base = "" }
    }

    private fun flush(done: Boolean) {
        val b = base
        if (b.isEmpty()) return
        try {
            val upd = JSONObject()
            upd.put("meta/name", name)
            upd.put("meta/start", startMs)
            upd.put("meta/done", done)
            val sd = sosDirty
            if (sd) {
                upd.put("sos/on", sosOn)
                if (sosOn) { upd.put("sos/lat", sosLat); upd.put("sos/lon", sosLon); upd.put("sos/t", sosT) }
            }
            var newSent = sent
            synchronized(TrackState.points) {
                val size = TrackState.points.size
                var i = sent
                while (i < size) {
                    if (i % 4 == 0 || i == size - 1) {
                        val p = TrackState.points[i]
                        val a = JSONArray().put(p[0].toLong()).put(p[1]).put(p[2])
                        if (p[3].isNaN()) a.put(JSONObject.NULL) else a.put(Math.round(p[3] * 10) / 10.0)
                        a.put(p[5].toInt())
                        upd.put("pts/p" + String.format("%06d", i), a)
                    }
                    i++
                }
                newSent = size
            }
            val c = java.net.URL(b + ".json?x-http-method-override=PATCH").openConnection() as java.net.HttpURLConnection
            c.requestMethod = "POST"
            c.connectTimeout = 10000
            c.readTimeout = 10000
            c.doOutput = true
            c.setRequestProperty("Content-Type", "application/json")
            c.outputStream.use { it.write(upd.toString().toByteArray()) }
            val code = c.responseCode
            c.disconnect()
            if (code in 200..299) { sent = newSent; if (sd) sosDirty = false }
        } catch (e: Exception) {
            // hors réseau : on réessaiera au prochain tour avec les mêmes points
        }
    }
}

/** Service au premier plan : continue d'enregistrer le GPS (et de faire vibrer) quand l'écran est éteint. */
class TrackService : Service() {
    private var lm: LocationManager? = null
    private var wl: PowerManager.WakeLock? = null
    private var last: Location? = null
    private val recent = ArrayList<DoubleArray>()   // t (ms), distance cumulée
    private var lastNotif = 0L
    private val tickHandler = Handler(Looper.getMainLooper())
    private val tick = object : Runnable {
        override fun run() {
            val ts = TrackState.targetS
            if (TrackState.running && ts > 0 && !TrackState.targetDone &&
                System.currentTimeMillis() - TrackState.startMs >= ts * 1000L) {
                TrackState.targetDone = true
                TrackState.buzz(this@TrackService, longArrayOf(0, 500, 250, 500, 250, 500, 250, 500))
            }
            if (TrackState.running) tickHandler.postDelayed(this, 3000)
        }
    }

    private val listener = object : LocationListener {
        override fun onLocationChanged(l: Location) { onFix(l) }
        override fun onStatusChanged(p: String?, s: Int, e: Bundle?) { }
        override fun onProviderEnabled(p: String) { }
        override fun onProviderDisabled(p: String) { }
    }

    override fun onBind(i: Intent?): IBinder? = null

    @SuppressLint("MissingPermission")
    override fun onStartCommand(i: Intent?, flags: Int, startId: Int): Int {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.createNotificationChannel(NotificationChannel("track", "Séance en cours", NotificationManager.IMPORTANCE_LOW))
        val n = notif("Séance en cours")
        if (Build.VERSION.SDK_INT >= 29) startForeground(1, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION)
        else startForeground(1, n)
        try {
            val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
            wl = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "coach:track")
            wl?.acquire(6 * 60 * 60 * 1000L)
        } catch (e: Exception) { }
        last = null
        recent.clear()
        TrackState.running = true
        tickHandler.removeCallbacks(tick)
        tickHandler.post(tick)
        try {
            lm = getSystemService(Context.LOCATION_SERVICE) as LocationManager
            lm?.requestLocationUpdates(LocationManager.GPS_PROVIDER, 1000L, 0f, listener, Looper.getMainLooper())
        } catch (e: Exception) { }
        return START_NOT_STICKY
    }

    private fun onFix(l: Location) {
        if (!l.hasAccuracy() || l.accuracy > 30f) return
        val prev = last
        if (prev != null) {
            val d = l.distanceTo(prev).toDouble()
            val dt = (l.time - prev.time) / 1000.0
            if (dt <= 0.0 || d < maxOf(3.0, l.accuracy / 4.0) || d / dt > 25.0) return
            TrackState.distM += d
        }
        last = l
        synchronized(TrackState.points) {
            TrackState.points.add(
                doubleArrayOf(
                    l.time.toDouble(), l.latitude, l.longitude,
                    if (l.hasAltitude()) l.altitude else Double.NaN,
                    l.accuracy.toDouble(), TrackState.hr.toDouble()
                )
            )
        }
        val now = System.currentTimeMillis()
        recent.add(doubleArrayOf(l.time.toDouble(), TrackState.distM))
        while (recent.size > 2 && l.time - recent[0][0] > 15000) recent.removeAt(0)

        // Alerte d'allure : plus rapide que la limite fixée pour la séance
        val mp = TrackState.maxPace
        if (mp > 0 && recent.size >= 2) {
            val dt = (recent[recent.size - 1][0] - recent[0][0]) / 1000.0
            val dd = recent[recent.size - 1][1] - recent[0][1]
            if (dt >= 8.0 && dd / dt > 0.6) {
                val pace = dt / dd * 1000.0
                if (pace < mp && now - TrackState.lastAlertPace > 20000) {
                    TrackState.lastAlertPace = now
                    TrackState.buzz(this, longArrayOf(0, 500, 150, 500, 150, 500))
                }
            }
        }
        // Récap tous les 1 ou 5 km : deux vibrations courtes
        val rm = TrackState.recapM
        if (rm > 0 && TrackState.distM >= TrackState.nextRecap) {
            while (TrackState.nextRecap <= TrackState.distM) TrackState.nextRecap += rm
            TrackState.buzz(this, longArrayOf(0, 150, 120, 150))
        }
        if (now - lastNotif > 10000) {
            lastNotif = now
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.notify(1, notif("Séance en cours · " + String.format("%.2f", TrackState.distM / 1000.0) + " km"))
        }
    }

    private fun notif(text: String): Notification {
        val open = Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_NEW_TASK)
        val pi = PendingIntent.getActivity(this, 0, open, PendingIntent.FLAG_IMMUTABLE)
        return Notification.Builder(this, "track")
            .setContentTitle("Coach Running")
            .setContentText(text)
            .setSmallIcon(android.R.drawable.ic_menu_mylocation)
            .setContentIntent(pi)
            .setOngoing(true)
            .build()
    }

    override fun onDestroy() {
        tickHandler.removeCallbacks(tick)
        try { lm?.removeUpdates(listener) } catch (e: Exception) { }
        try { if (wl?.isHeld == true) wl?.release() } catch (e: Exception) { }
        TrackState.running = false
        super.onDestroy()
    }
}

/** Cardio Bluetooth : ceinture ou montre qui diffuse la FC (service standard 0x180D). */
class HrClient(
    private val ctx: Context,
    private val onHr: (Int) -> Unit,
    private val onMsg: (String) -> Unit
) {
    private val hrSvc = UUID.fromString("0000180d-0000-1000-8000-00805f9b34fb")
    private val hrChr = UUID.fromString("00002a37-0000-1000-8000-00805f9b34fb")
    private val ccc = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")
    private val handler = Handler(Looper.getMainLooper())
    private var gatt: BluetoothGatt? = null
    private var scanner: BluetoothLeScanner? = null
    private var scanning = false
    private var stopped = false

    private val scanCb = object : ScanCallback() {
        override fun onScanResult(callbackType: Int, result: ScanResult) {
            if (!scanning) return
            stopScan()
            connect(result.device)
        }
        override fun onScanFailed(errorCode: Int) {
            scanning = false
            onMsg("Recherche Bluetooth impossible (code " + errorCode + ").")
        }
    }

    @SuppressLint("MissingPermission")
    fun start() {
        stopped = false
        val mgr = ctx.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager
        val ad = mgr.adapter
        if (ad == null || !ad.isEnabled) { onMsg("Active le Bluetooth du téléphone."); return }
        scanner = ad.bluetoothLeScanner
        val filter = ScanFilter.Builder().setServiceUuid(ParcelUuid(hrSvc)).build()
        val settings = ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build()
        scanning = true
        onMsg("Recherche d'une ceinture ou d'une montre qui diffuse la FC…")
        try {
            scanner?.startScan(listOf(filter), settings, scanCb)
        } catch (e: Exception) {
            scanning = false
            onMsg("Recherche Bluetooth impossible : autorise « Appareils à proximité ».")
            return
        }
        handler.postDelayed({
            if (scanning) {
                stopScan()
                onMsg("Aucun appareil trouvé : active la diffusion de la FC sur la montre (ou mets la ceinture), puis réessaie.")
            }
        }, 15000)
    }

    @SuppressLint("MissingPermission")
    private fun stopScan() {
        scanning = false
        try { scanner?.stopScan(scanCb) } catch (e: Exception) { }
    }

    @SuppressLint("MissingPermission")
    private fun connect(d: BluetoothDevice) {
        onMsg("Connexion à " + (d.name ?: "l'appareil") + "…")
        gatt = d.connectGatt(ctx, false, gattCb)
    }

    private val gattCb = object : BluetoothGattCallback() {
        @SuppressLint("MissingPermission")
        override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
            if (newState == BluetoothProfile.STATE_CONNECTED) {
                g.discoverServices()
            } else if (newState == BluetoothProfile.STATE_DISCONNECTED && !stopped) {
                onMsg("Cardio déconnecté, reconnexion…")
                handler.postDelayed({ try { if (!stopped) g.connect() } catch (e: Exception) { } }, 3000)
            }
        }

        @Suppress("DEPRECATION")
        @SuppressLint("MissingPermission")
        override fun onServicesDiscovered(g: BluetoothGatt, status: Int) {
            val c = g.getService(hrSvc)?.getCharacteristic(hrChr)
            if (c == null) { onMsg("Cet appareil ne diffuse pas la FC."); return }
            g.setCharacteristicNotification(c, true)
            val d = c.getDescriptor(ccc)
            if (d != null) {
                d.value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
                g.writeDescriptor(d)
            }
            onMsg("Cardio connecté : " + (g.device.name ?: g.device.address))
        }

        @Suppress("DEPRECATION")
        override fun onCharacteristicChanged(g: BluetoothGatt, c: BluetoothGattCharacteristic) {
            parse(c.value)
        }

        override fun onCharacteristicChanged(g: BluetoothGatt, c: BluetoothGattCharacteristic, value: ByteArray) {
            parse(value)
        }
    }

    private fun parse(v: ByteArray?) {
        if (v == null || v.size < 2) return
        val flags = v[0].toInt()
        val bpm = if ((flags and 1) == 0) {
            v[1].toInt() and 0xFF
        } else if (v.size >= 3) {
            (v[1].toInt() and 0xFF) or ((v[2].toInt() and 0xFF) shl 8)
        } else 0
        if (bpm > 0) onHr(bpm)
    }

    @SuppressLint("MissingPermission")
    fun stop() {
        stopped = true
        stopScan()
        try { gatt?.disconnect() } catch (e: Exception) { }
        try { gatt?.close() } catch (e: Exception) { }
        gatt = null
    }
}


/** Home trainer connecté en Bluetooth : FTMS (Indoor Bike Data) ou, à défaut, Cycling Power. Lecture seule. */
class TrainerClient(
    private val ctx: Context,
    private val onData: (Int, Int, Double) -> Unit,   // puissance (W), cadence (tr/min), vitesse (km/h, -1 si inconnue)
    private val onMsg: (String) -> Unit
) {
    private val ftms = UUID.fromString("00001826-0000-1000-8000-00805f9b34fb")
    private val bikeData = UUID.fromString("00002ad2-0000-1000-8000-00805f9b34fb")
    private val cps = UUID.fromString("00001818-0000-1000-8000-00805f9b34fb")
    private val cpsMeas = UUID.fromString("00002a63-0000-1000-8000-00805f9b34fb")
    private val ccc = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")
    private val handler = Handler(Looper.getMainLooper())
    private var gatt: BluetoothGatt? = null
    private var scanner: BluetoothLeScanner? = null
    private var scanning = false
    private var stopped = false
    private var usingFtms = true

    private val scanCb = object : ScanCallback() {
        @SuppressLint("MissingPermission")
        override fun onScanResult(callbackType: Int, result: ScanResult) {
            if (!scanning) return
            scanning = false
            try { scanner?.stopScan(this) } catch (e: Exception) { }
            val d = result.device
            val nm = d.name ?: "home trainer"
            onMsg("Connexion à " + nm + "…")
            gatt = d.connectGatt(ctx, false, gattCb)
        }
        override fun onScanFailed(errorCode: Int) {
            scanning = false
            onMsg("Recherche Bluetooth impossible (code " + errorCode + ").")
        }
    }

    @SuppressLint("MissingPermission")
    fun start() {
        stopped = false
        val mgr = ctx.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager
        val ad = mgr.adapter
        if (ad == null || !ad.isEnabled) { onMsg("Active le Bluetooth du téléphone."); return }
        scanner = ad.bluetoothLeScanner
        val f1 = ScanFilter.Builder().setServiceUuid(ParcelUuid(ftms)).build()
        val f2 = ScanFilter.Builder().setServiceUuid(ParcelUuid(cps)).build()
        val settings = ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build()
        scanning = true
        onMsg("Recherche du home trainer… (réveillez-le en pédalant, fermez Zwift ou les autres applis)")
        try { scanner?.startScan(listOf(f1, f2), settings, scanCb) } catch (e: Exception) {
            scanning = false
            onMsg("Recherche Bluetooth impossible : autorise « Appareils à proximité ».")
            return
        }
        handler.postDelayed({
            if (scanning) {
                scanning = false
                try { scanner?.stopScan(scanCb) } catch (e: Exception) { }
                onMsg("Aucun home trainer trouvé : pédalez pour le réveiller, fermez les autres applis qui y sont connectées, puis réessayez.")
            }
        }, 20000)
    }

    private val gattCb = object : BluetoothGattCallback() {
        @SuppressLint("MissingPermission")
        override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
            if (newState == BluetoothProfile.STATE_CONNECTED) {
                g.discoverServices()
            } else if (newState == BluetoothProfile.STATE_DISCONNECTED && !stopped) {
                onMsg("Home trainer déconnecté, reconnexion…")
                handler.postDelayed({ try { if (!stopped) g.connect() } catch (e: Exception) { } }, 3000)
            }
        }

        @Suppress("DEPRECATION")
        @SuppressLint("MissingPermission")
        override fun onServicesDiscovered(g: BluetoothGatt, status: Int) {
            var c = g.getService(ftms)?.getCharacteristic(bikeData)
            usingFtms = c != null
            if (c == null) c = g.getService(cps)?.getCharacteristic(cpsMeas)
            if (c == null) { onMsg("Cet appareil ne diffuse ni FTMS ni puissance."); return }
            g.setCharacteristicNotification(c, true)
            val d = c.getDescriptor(ccc)
            if (d != null) {
                d.value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
                g.writeDescriptor(d)
            }
            onMsg("")
        }

        @Suppress("DEPRECATION")
        override fun onCharacteristicChanged(g: BluetoothGatt, c: BluetoothGattCharacteristic) { parse(c.uuid, c.value) }
        override fun onCharacteristicChanged(g: BluetoothGatt, c: BluetoothGattCharacteristic, value: ByteArray) { parse(c.uuid, value) }
    }

    private fun u16(v: ByteArray, i: Int) = (v[i].toInt() and 0xFF) or ((v[i + 1].toInt() and 0xFF) shl 8)
    private fun s16(v: ByteArray, i: Int) = u16(v, i).toShort().toInt()

    private fun parse(id: UUID, v: ByteArray?) {
        if (v == null || v.size < 4) return
        try {
            if (id == bikeData) {
                val fl = u16(v, 0)
                var i = 2
                var speed = -1.0
                var cad = 0
                var pw = -1
                if ((fl and 0x1) == 0) { speed = u16(v, i) / 100.0; i += 2 }       // vitesse instantanée (0,01 km/h)
                if ((fl and 0x2) != 0) i += 2                                      // vitesse moyenne
                if ((fl and 0x4) != 0) { cad = Math.round(u16(v, i) / 2.0).toInt(); i += 2 } // cadence (0,5 tr/min)
                if ((fl and 0x8) != 0) i += 2                                      // cadence moyenne
                if ((fl and 0x10) != 0) i += 3                                     // distance totale
                if ((fl and 0x20) != 0) i += 2                                     // niveau de résistance
                if ((fl and 0x40) != 0) { pw = s16(v, i); i += 2 }                 // puissance instantanée
                if (pw >= 0) onData(pw, cad, speed)
            } else if (id == cpsMeas) {
                val pw = s16(v, 2)
                if (pw >= 0) onData(pw, 0, -1.0)
            }
        } catch (e: Exception) { }
    }

    @SuppressLint("MissingPermission")
    fun stop() {
        stopped = true
        scanning = false
        try { scanner?.stopScan(scanCb) } catch (e: Exception) { }
        try { gatt?.disconnect() } catch (e: Exception) { }
        try { gatt?.close() } catch (e: Exception) { }
        gatt = null
    }
}

/** Pont JavaScript "AndroidTrack" : démarre/arrête le suivi, relit les points, gère le cardio. */
class TrackBridge(
    private val act: ComponentActivity,
    private val web: WebView,
    private val askPerms: (Array<String>, () -> Unit) -> Unit
) {
    private var hr: HrClient? = null

    private fun msg(t: String) {
        web.post { web.evaluateJavascript("window.onNativeMsg && onNativeMsg(" + JSONObject.quote(t) + ")", null) }
    }

    @JavascriptInterface
    fun start(recapM: Int, maxPace: Int, maxHr: Int) {
        TrackState.reset()
        TrackState.recapM = recapM
        TrackState.maxPace = maxPace
        TrackState.maxHr = maxHr
        TrackState.nextRecap = recapM.toDouble()
        TrackState.startMs = System.currentTimeMillis()
        val perms = ArrayList<String>()
        perms.add(Manifest.permission.ACCESS_FINE_LOCATION)
        if (Build.VERSION.SDK_INT >= 33) perms.add(Manifest.permission.POST_NOTIFICATIONS)
        act.runOnUiThread { askPerms(perms.toTypedArray()) { launch() } }
    }

    private fun launch() {
        val ok = ContextCompat.checkSelfPermission(act, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
        if (!ok) { msg("Autorise la position précise pour suivre la séance."); return }
        try {
            ContextCompat.startForegroundService(act, Intent(act, TrackService::class.java))
        } catch (e: Exception) {
            msg("Suivi impossible : " + e.message)
        }
    }

    @JavascriptInterface
    fun stop() {
        LiveUploader.end(true)
        act.runOnUiThread {
            try { act.stopService(Intent(act, TrackService::class.java)) } catch (e: Exception) { }
        }
    }

    @JavascriptInterface
    fun setLimits(recapM: Int, maxPace: Int, maxHr: Int) {
        TrackState.recapM = recapM
        TrackState.maxPace = maxPace
        TrackState.maxHr = maxHr
        TrackState.nextRecap = if (recapM > 0) (Math.floor(TrackState.distM / recapM) + 1) * recapM else 0.0
    }

    /** Durée prévue (secondes) : 4 vibrations à l'échéance, l'enregistrement continue. 0 = désactivé. */
    @JavascriptInterface
    fun setTarget(sec: Int) {
        TrackState.targetS = sec
        TrackState.targetDone = sec > 0 && System.currentTimeMillis() - TrackState.startMs >= sec * 1000L
    }

    /** Suivi en direct : base = https://HOTE/live/ID (Firebase). Chaîne vide = désactivé. */
    @JavascriptInterface
    fun setLive(base: String, name: String, startMs: Long) {
        if (base.isEmpty()) LiveUploader.end(false) else LiveUploader.begin(base, name, startMs)
    }

    /** Appels SOS automatiques : numéros séparés par des virgules, délai avant le 1er appel et entre deux appels (secondes). */
    @JavascriptInterface
    fun sosCall(numbers: String, firstS: Int, nextS: Int): Boolean {
        val l = numbers.split(",", ";").map { it.trim().replace(" ", "") }.filter { it.length >= 3 }
        SosCaller.start(act, l, firstS, nextS)
        return SosCaller.hasPerm(act)
    }

    @JavascriptInterface
    fun sosCallStop() { SosCaller.stop() }

    @JavascriptInterface
    fun sosActive(): Boolean = LiveUploader.active()

    /** SOS : on/off, dernière position connue. Réveille l'envoi vers la page de suivi. */
    @JavascriptInterface
    fun setSos(on: Boolean, lat: Double, lon: Double) {
        LiveUploader.setSos(on, lat, lon, System.currentTimeMillis())
    }

    /** Vibration d'alarme (même écran éteint) : durées en ms séparées par des virgules. */
    @JavascriptInterface
    fun buzz(csv: String) {
        try {
            val p = csv.split(",").map { it.trim().toLong() }.toLongArray()
            TrackState.buzz(act, p)
        } catch (e: Exception) { }
    }

    @JavascriptInterface
    fun running(): Boolean = TrackState.running

    @JavascriptInterface
    fun count(): Int = synchronized(TrackState.points) { TrackState.points.size }

    /** Points depuis l'indice donné : [[t, lat, lon, altitude|null, précision, FC], …] */
    @JavascriptInterface
    fun points(since: Int): String {
        val out = JSONArray()
        synchronized(TrackState.points) {
            var i = if (since < 0) 0 else since
            while (i < TrackState.points.size) {
                val p = TrackState.points[i]
                val a = JSONArray()
                a.put(p[0].toLong()).put(p[1]).put(p[2])
                if (p[3].isNaN()) a.put(JSONObject.NULL) else a.put(p[3])
                a.put(p[4]).put(p[5].toInt())
                out.put(a)
                i++
            }
        }
        return out.toString()
    }

    /** Mesures cardio horodatées de la séance : [[t, bpm], …] (sert à vérifier qu'une FC a été tenue au moins 10 s). */
    @JavascriptInterface
    fun hrLog(): String {
        val out = JSONArray()
        synchronized(TrackState.hrLog) {
            for (p in TrackState.hrLog) out.put(JSONArray().put(p[0]).put(p[1]))
        }
        return out.toString()
    }

    @JavascriptInterface
    fun clear() { TrackState.reset() }

    /* Au démarrage d'une sortie : demande d'activer le Bluetooth s'il est éteint (fenêtre système Android) */
    @JavascriptInterface
    fun ensureBluetooth() {
        val perms = if (Build.VERSION.SDK_INT >= 31) arrayOf(Manifest.permission.BLUETOOTH_CONNECT) else arrayOf<String>()
        act.runOnUiThread {
            val go = {
                try {
                    val ad = (act.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager).adapter
                    if (ad != null && !ad.isEnabled) act.startActivity(Intent(android.bluetooth.BluetoothAdapter.ACTION_REQUEST_ENABLE))
                } catch (e: Exception) { }
            }
            if (perms.isEmpty()) go() else askPerms(perms) { go() }
        }
    }

    @JavascriptInterface
    fun connectHr() {
        val perms = ArrayList<String>()
        if (Build.VERSION.SDK_INT >= 31) {
            perms.add(Manifest.permission.BLUETOOTH_SCAN)
            perms.add(Manifest.permission.BLUETOOTH_CONNECT)
        } else {
            perms.add(Manifest.permission.ACCESS_FINE_LOCATION)
        }
        act.runOnUiThread {
            askPerms(perms.toTypedArray()) {
                hr?.stop()
                hr = HrClient(act, { bpm ->
                    TrackState.hr = bpm
                    val mh = TrackState.maxHr
                    val now = System.currentTimeMillis()
                    if (TrackState.running) synchronized(TrackState.hrLog) {
                        if (TrackState.hrLog.size < 200000) TrackState.hrLog.add(longArrayOf(now, bpm.toLong()))
                    }
                    if (mh > 0 && bpm > mh && now - TrackState.lastAlertHr > 20000) {
                        TrackState.lastAlertHr = now
                        TrackState.buzz(act, longArrayOf(0, 300, 120, 300, 120, 300))
                    }
                    web.post { web.evaluateJavascript("window.onNativeHr && onNativeHr(" + bpm + ")", null) }
                }, { t -> msg(t) })
                hr?.start()
            }
        }
    }

    private var trainer: TrainerClient? = null

    @JavascriptInterface
    fun connectTrainer() {
        val perms = ArrayList<String>()
        if (Build.VERSION.SDK_INT >= 31) {
            perms.add(Manifest.permission.BLUETOOTH_SCAN)
            perms.add(Manifest.permission.BLUETOOTH_CONNECT)
        } else {
            perms.add(Manifest.permission.ACCESS_FINE_LOCATION)
        }
        act.runOnUiThread {
            askPerms(perms.toTypedArray()) {
                trainer?.stop()
                trainer = TrainerClient(act, { w, c, v ->
                    web.post { web.evaluateJavascript("window.onNativeTrainer && onNativeTrainer(" + w + "," + c + "," + v + ")", null) }
                }, { t -> msg(t) })
                trainer?.start()
            }
        }
    }

    @JavascriptInterface
    fun disconnectTrainer() {
        act.runOnUiThread { trainer?.stop(); trainer = null }
    }

    @JavascriptInterface
    fun disconnectHr() {
        act.runOnUiThread { hr?.stop(); hr = null }
    }
}
