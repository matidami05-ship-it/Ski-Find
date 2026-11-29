package com.ski.find

import android.Manifest
import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.location.Location
import android.os.BatteryManager
import android.os.Build
import android.os.IBinder
import android.os.Looper
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.google.android.gms.location.FusedLocationProviderClient
import com.google.android.gms.location.LocationCallback
import com.google.android.gms.location.LocationRequest
import com.google.android.gms.location.LocationResult
import com.google.android.gms.location.LocationServices
import com.google.android.gms.location.Priority
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Keeps sharing this phone's location while the app is closed.
 * Android requires a small ongoing notification for this.
 */
class LocationService : Service() {

    companion object {
        private const val TAG = "SkiFind"
        const val CHANNEL = "sharing"
        const val ALERTS = "alerts"
        private const val NOTIF_ID = 7
        private const val INTERVAL_MS = 60_000L        // GPS check every minute
        private const val SAVER_INTERVAL_MS = 12 * 60_000L // battery saver
        private const val HEARTBEAT_MS = 10 * 60_000L  // upload at least every 10 minutes even when still
        private const val MOVE_METERS = 25f            // otherwise upload when moved this far

        fun hasForeground(ctx: Context) =
            ContextCompat.checkSelfPermission(ctx, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED ||
                ContextCompat.checkSelfPermission(ctx, Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED

        fun hasBackground(ctx: Context) =
            ContextCompat.checkSelfPermission(ctx, Manifest.permission.ACCESS_BACKGROUND_LOCATION) == PackageManager.PERMISSION_GRANTED

        /** Starts (or nudges for a fresh fix) the sharing service if it should run. */
        fun start(ctx: Context) {
            val prefs = Prefs(ctx)
            if (prefs.circleId == null || !prefs.sharing || !hasForeground(ctx)) return
            try {
                ContextCompat.startForegroundService(ctx, Intent(ctx, LocationService::class.java))
            } catch (e: Exception) {
                Log.w(TAG, "Couldn't start sharing service", e)
            }
        }

        fun stop(ctx: Context) {
            ctx.stopService(Intent(ctx, LocationService::class.java))
        }

        fun ensureChannel(ctx: Context) {
            val nm = ctx.getSystemService(NotificationManager::class.java)
            if (nm.getNotificationChannel(ALERTS) == null) {
                nm.createNotificationChannel(
                    NotificationChannel(ALERTS, "Arrive & leave alerts", NotificationManager.IMPORTANCE_HIGH).apply {
                        description = "When someone arrives at or leaves a saved place"
                    }
                )
            }
            if (nm.getNotificationChannel(CHANNEL) == null) {
                nm.createNotificationChannel(
                    NotificationChannel(CHANNEL, "Location sharing", NotificationManager.IMPORTANCE_LOW).apply {
                        description = "Shown while Ski Find shares your location"
                        setShowBadge(false)
                    }
                )
            }
        }

        fun batteryInfo(ctx: Context): Pair<Int?, Boolean> {
            val bm = ctx.getSystemService(BatteryManager::class.java)
            val level = bm?.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)?.takeIf { it in 0..100 }
            val status = ctx.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
                ?.getIntExtra(BatteryManager.EXTRA_STATUS, -1) ?: -1
            val charging = status == BatteryManager.BATTERY_STATUS_CHARGING || status == BatteryManager.BATTERY_STATUS_FULL
            return level to charging
        }
    }

    private lateinit var fused: FusedLocationProviderClient
    private lateinit var cloud: Cloud
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val uploadLock = Mutex()
    private var listening = false
    private var listeningSaver = false
    @Volatile private var lastFix: Location? = null
    @Volatile private var places: List<Place> = emptyList()
    @Volatile private var placesLoaded = false
    private val placeLock = Mutex()

    private val callback = object : LocationCallback() {
        override fun onLocationResult(result: LocationResult) {
            result.lastLocation?.let { onFix(it, force = false) }
        }
    }

    override fun onCreate() {
        super.onCreate()
        fused = LocationServices.getFusedLocationProviderClient(this)
        cloud = Cloud(this)
        ensureChannel(this)
        // Every 30 s: answer refresh requests and check the other person's arrive/leave alerts;
        // every 5 minutes refresh saved places.
        scope.launch {
            var tick = 0
            while (isActive) {
                val cid = cloud.prefs.circleId
                if (cid != null) {
                    if (tick % 10 == 0) runCatching { places = cloud.places(cid); placesLoaded = true }
                    runCatching { checkPing(cid) }
                    if (tick % 2 == 0) runCatching { checkEvents(cid) }
                }
                tick++
                delay(30_000)
            }
        }
        // Heartbeat so your partner can see you're still sharing while you sit still.
        scope.launch {
            while (isActive) {
                delay(HEARTBEAT_MS)
                lastFix?.let { onFix(it, force = true) }
            }
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    @SuppressLint("MissingPermission")
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val prefs = cloud.prefs
        try {
            val type = if (Build.VERSION.SDK_INT >= 29) ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION else 0
            ServiceCompat.startForeground(this, NOTIF_ID, notification(), type)
        } catch (e: Exception) {
            // Android refuses if location permission was taken away while we were in the background.
            Log.w(TAG, "startForeground refused", e)
            stopSelf()
            return START_NOT_STICKY
        }
        if (prefs.circleId == null || !prefs.sharing || !hasForeground(this)) {
            stopSelf()
            return START_NOT_STICKY
        }
        // Battery saver: Wi-Fi/cell location every ~12 minutes instead of GPS every minute.
        val saver = prefs.batterySaver
        if (listening && listeningSaver != saver) {
            fused.removeLocationUpdates(callback)
            listening = false
        }
        if (!listening) {
            val request = if (saver) {
                LocationRequest.Builder(Priority.PRIORITY_BALANCED_POWER_ACCURACY, SAVER_INTERVAL_MS)
                    .setMinUpdateIntervalMillis(5 * 60_000L)
                    .setMinUpdateDistanceMeters(50f)
                    .build()
            } else {
                LocationRequest.Builder(Priority.PRIORITY_HIGH_ACCURACY, INTERVAL_MS)
                    .setMinUpdateIntervalMillis(INTERVAL_MS / 2)
                    .setWaitForAccurateLocation(false)
                    .build()
            }
            fused.requestLocationUpdates(request, callback, Looper.getMainLooper())
            listening = true
            listeningSaver = saver
        }
        // Pick up places added or changed in the app.
        prefs.circleId?.let { cid -> scope.launch { runCatching { places = cloud.places(cid); placesLoaded = true } } }
        // Every start (app opened, boot, toggle) also sends a fresh position right away.
        fused.getCurrentLocation(Priority.PRIORITY_HIGH_ACCURACY, null)
            .addOnSuccessListener { loc -> if (loc != null) onFix(loc, force = true) }
        return START_STICKY
    }

    private fun onFix(loc: Location, force: Boolean) {
        lastFix = loc
        val prefs = cloud.prefs
        val cid = prefs.circleId ?: return
        if (!prefs.sharing) return
        scope.launch { placeLock.withLock { runCatching { checkPlaces(cid, loc) } } }
        val moved = FloatArray(1)
        Location.distanceBetween(prefs.lastUploadLat, prefs.lastUploadLng, loc.latitude, loc.longitude, moved)
        val stale = System.currentTimeMillis() - prefs.lastUploadAt > HEARTBEAT_MS
        if (!force && !stale && moved[0] < MOVE_METERS) return
        scope.launch {
            uploadLock.withLock {
                try {
                    val (battery, charging) = batteryInfo(this@LocationService)
                    cloud.uploadLocation(
                        cid, loc.latitude, loc.longitude,
                        loc.accuracy.toDouble(), if (loc.hasSpeed()) loc.speed.toDouble() else 0.0,
                        battery, charging, sharing = true,
                    )
                    prefs.lastUploadAt = System.currentTimeMillis()
                    prefs.lastUploadLat = loc.latitude
                    prefs.lastUploadLng = loc.longitude
                } catch (e: HttpError) {
                    Log.w(TAG, "upload failed", e)
                    val removed = e.code == 403 &&
                        runCatching { cloud.loadCircle(cid) == null }.getOrDefault(false)
                    if (removed) {
                        // Removed from the circle on the other phone.
                        prefs.circleId = null
                        stopSelf()
                    }
                } catch (e: Exception) {
                    Log.w(TAG, "upload failed (offline?)", e)
                }
            }
        }
    }

    /** Works out whether we just arrived at or left a saved place, and tells the circle. */
    private fun checkPlaces(cid: String, loc: Location) {
        if (loc.accuracy > 200 || !placesLoaded) return
        val prefs = cloud.prefs
        val list = places
        val inside = prefs.insidePlaces.toMutableSet()
        val known = prefs.knownPlaces.toMutableSet()
        val ids = list.map { it.id }.toSet()
        inside.retainAll(ids)
        known.retainAll(ids)
        for (p in list) {
            val d = FloatArray(1)
            Location.distanceBetween(p.lat, p.lng, loc.latitude, loc.longitude, d)
            val wasIn = p.id in inside
            val margin = maxOf(40.0, minOf(loc.accuracy.toDouble(), 100.0))
            val nowIn = if (wasIn) d[0] <= p.radius + margin else d[0] <= p.radius
            if (nowIn) inside += p.id else inside -= p.id
            if (p.id !in known) {
                known += p.id // first look at this place: just remember, no alert
            } else if (nowIn != wasIn) {
                cloud.addEvent(cid, p.name, arrived = nowIn)
            }
        }
        prefs.insidePlaces = inside
        prefs.knownPlaces = known
    }

    /** Someone tapped refresh: send a fresh position now. */
    @SuppressLint("MissingPermission")
    private fun checkPing(cid: String) {
        val prefs = cloud.prefs
        val at = cloud.latestPing(cid)
        if (at <= prefs.lastPingSeen) return
        val first = prefs.lastPingSeen == 0L
        prefs.lastPingSeen = at
        if (first || System.currentTimeMillis() - at > 10 * 60_000L || !prefs.sharing) return
        fused.getCurrentLocation(Priority.PRIORITY_HIGH_ACCURACY, null)
            .addOnSuccessListener { loc -> if (loc != null) onFix(loc, force = true) }
    }

    /** Shows a notification for each new arrive/leave by someone else. */
    private fun checkEvents(cid: String) {
        val prefs = cloud.prefs
        val now = System.currentTimeMillis()
        if (prefs.lastEventAt == 0L) prefs.lastEventAt = now
        val events = cloud.eventsSince(cid, prefs.lastEventAt)
        if (events.isEmpty()) return
        prefs.lastEventAt = events.maxOf { it.at }
        if (!prefs.alerts) return
        val me = prefs.uid
        val nm = getSystemService(NotificationManager::class.java)
        for (e in events) {
            if (e.uid == me || now - e.at > 2 * 60 * 60_000L) continue
            val text = if (e.arrived) "${e.person} arrived at ${e.place}" else "${e.person} left ${e.place}"
            val open = PendingIntent.getActivity(
                this, 1, Intent(this, MainActivity::class.java),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            )
            val n = NotificationCompat.Builder(this, ALERTS)
                .setSmallIcon(R.drawable.ic_stat_find)
                .setContentTitle(text)
                .setContentText(java.text.DateFormat.getTimeInstance(java.text.DateFormat.SHORT).format(java.util.Date(e.at)))
                .setContentIntent(open)
                .setAutoCancel(true)
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .build()
            try {
                nm.notify(e.id.hashCode(), n)
            } catch (_: SecurityException) {
                // Notifications turned off.
            }
        }
    }

    private fun notification(): Notification {
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        return NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_stat_find)
            .setContentTitle("Sharing your location")
            .setContentText("Ski Find · tap to see the map")
            .setContentIntent(open)
            .setOngoing(true)
            .setSilent(true)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .build()
    }

    override fun onDestroy() {
        if (listening) fused.removeLocationUpdates(callback)
        listening = false
        scope.cancel()
        super.onDestroy()
    }
}
