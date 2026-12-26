package dev.code6x.otelagent.collect

import android.Manifest
import android.annotation.SuppressLint
import android.app.AlarmManager
import android.content.Context
import android.content.pm.PackageManager
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.location.LocationRequest
import android.os.Build
import android.os.Bundle
import android.os.CancellationSignal
import android.os.Handler
import android.os.PowerManager
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import dev.code6x.otelagent.config.LocationConfig
import dev.code6x.otelagent.config.LocationMode
import kotlin.math.abs
import kotlin.math.asin
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

/** One position. [elapsedMs]: when it was measured, on the clock that also counts while the phone sleeps. */
data class Fix(
    val latitude: Double,
    val longitude: Double,
    val timeMs: Long,
    val elapsedMs: Long,
    val accuracy: Float? = null,
    val altitude: Double? = null,
    val speed: Float? = null,
    val bearing: Float? = null,
) {
    /**
     * Exact to about a kilometre, and only the place. Android does the same for an app that has only the
     * approximate permission. This one may have the precise permission from an earlier config.
     */
    fun approximate() = Fix(
        Math.round(latitude * 100) / 100.0, Math.round(longitude * 100) / 100.0, timeMs, elapsedMs,
        accuracy = maxOf(accuracy ?: 0f, APPROXIMATE_M),
    )

    companion object {
        const val APPROXIMATE_M = 1000f
    }
}

/**
 * The newest position that Android knows. Passive: it was asked for by another app or by Android, and
 * reading it costs nothing. Active: when the newest one is too old, the app asks for one itself.
 * The answer comes later: then [onFix] is called, and the service reads again.
 *
 * A position must never be in the log.
 */
class LocationCollector(
    private val context: Context,
    /** The thread of the readings. */
    private val handler: Handler,
    /** Null: the collector is off. */
    private val config: () -> LocationConfig?,
    private val onFix: () -> Unit,
) : Collector {
    override val name = NAME

    private val manager: LocationManager? by lazy { context.getSystemService(LocationManager::class.java) }
    private val plan = LocationPlan()
    private var request: Request? = null
    private val moves = MoveSensor(context, handler) {
        Log.i(TAG, "location: the phone has moved")
        plan.moved()
        lookNow()
    }

    /** After a move the newest position can still be new enough: then this looks again when it is not. */
    private val alarms: AlarmManager by lazy { context.getSystemService(AlarmManager::class.java) }
    private val alarm = AlarmManager.OnAlarmListener { lookNow() }
    private var alarmSet = false
    private var toldNoSensor = false
    private var closed = false
    private val place = HeldPlace()

    /** By provider: the raw time of its last position, and what was made of it. */
    private val seen = HashMap<String, Pair<Long, Fix>>()

    /** For the whole of an active request: the time limits stand still when the CPU sleeps. */
    private val lock by lazy {
        context.getSystemService(PowerManager::class.java)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "otelagent:location").apply { setReferenceCounted(false) }
    }

    override fun collect(): List<Reading> {
        val cfg = config() ?: return emptyList()
        missing(context, cfg)?.let { throw NotAvailable(it) }
        val lm = manager ?: throw NotAvailable("this phone has no location service")
        val fix = look(lm, cfg) ?: return emptyList()
        return readings(place.of(fix, cfg.minDistanceMetres), cfg.precise)
    }

    /** The newest position. Asks for another one when it is time for that. */
    private fun look(lm: LocationManager, cfg: LocationConfig): Fix? {
        val fix = newest(lm)
        if (closed) return fix
        if (request == null && plan.asks(cfg, SystemClock.elapsedRealtime(), fix?.elapsedMs)) ask(lm, cfg)
        // This position is good, also when the wait for the next move fails.
        safely { watchMoves(cfg, fix) }
        return fix
    }

    /** As [look], but not for a reading: a move, or its alarm. */
    private fun lookNow() = safely {
        val cfg = config()
        val lm = manager
        if (cfg != null && lm != null && missing(context, cfg) == null) look(lm, cfg)
    }

    /** Outside of a reading nothing else catches a fault of Android. Only its type goes to the log. */
    private inline fun safely(block: () -> Unit) {
        try {
            block()
        } catch (e: RuntimeException) {
            Log.w(TAG, "location: ${e.javaClass.simpleName}")
        }
    }

    /** Waits for the next move, or after one for the time when the newest position is too old. */
    private fun watchMoves(cfg: LocationConfig?, fix: Fix?) {
        if (cfg?.mode != LocationMode.ACTIVE || cfg.moveMaxAgeSeconds == 0) {
            moves.disarm()
            stopAlarm()
            return
        }
        if (!moves.exists) {
            if (!toldNoSensor) Log.i(TAG, "location: this phone has no sensor for significant motion, so move_max_age is not used")
            toldNoSensor = true
            return
        }
        if (!plan.hasMoved) moves.arm()
        // During a request: its end comes here again.
        val at = if (request == null) plan.lookAt(cfg, SystemClock.elapsedRealtime(), fix?.elapsedMs) else null
        stopAlarm()
        if (at != null) {
            alarmSet = true
            val type = AlarmManager.ELAPSED_REALTIME_WAKEUP
            try {
                alarms.setExact(type, at, ALARM, alarm, handler)
            } catch (_: SecurityException) {
                // Android 12 and 13 want the permission for exact alarms also here. This one can be some minutes late.
                alarms.setWindow(type, at, WINDOW_MS, ALARM, alarm, handler)
            }
        }
    }

    private fun stopAlarm() {
        if (alarmSet) alarms.cancel(alarm)
        alarmSet = false
    }

    /** What the last request of each provider left. This starts nothing. */
    @SuppressLint("MissingPermission")
    private fun newest(lm: LocationManager): Fix? = lm.allProviders.mapNotNull { p ->
        try {
            lm.getLastKnownLocation(p)?.let { read(p, it) }
        } catch (_: SecurityException) {
            // Android 8 to 10: GPS and the passive provider need the precise permission.
            null
        }
    }.maxByOrNull { it.elapsedMs }

    /** The same position keeps the time it got at first: also when that was a guess, it then gets older. */
    private fun read(provider: String, l: Location): Fix {
        val wall = System.currentTimeMillis()
        val now = SystemClock.elapsedRealtime()
        seen[provider]?.let { (raw, old) ->
            if (raw == l.elapsedRealtimeNanos) return LocationPlan.onClock(old, wall, now).also { seen[provider] = raw to it }
        }
        val age = LocationPlan.age(wall, now, l.time, l.elapsedRealtimeNanos / 1_000_000)
        val fix = Fix(
            l.latitude, l.longitude, wall - age, now - age,
            accuracy = l.accuracy.takeIf { l.hasAccuracy() },
            altitude = l.altitude.takeIf { l.hasAltitude() },
            speed = l.speed.takeIf { l.hasSpeed() },
            bearing = l.bearing.takeIf { l.hasBearing() },
        )
        seen[provider] = l.elapsedRealtimeNanos to fix
        return fix
    }

    private fun ask(lm: LocationManager, cfg: LocationConfig) {
        val providers = LocationPlan.providers(cfg.precise, Build.VERSION.SDK_INT, lm.getProviders(true))
        if (providers.isEmpty()) {
            Log.i(TAG, "location: no provider for a request")
            return
        }
        Log.i(TAG, "location: asks for a position (${providers.joinToString()})")
        lock.acquire(providers.size * (LIMIT_MS + 5000))
        request = Request(lm, cfg.precise, providers.toMutableList()).also { it.next() }
    }

    private fun done(found: Boolean) {
        request = null
        Log.i(TAG, "location: ${if (found) "a new position" else "no position"}")
        // First the reading, which takes a lock of its own.
        plan.ended(SystemClock.elapsedRealtime(), found)
        if (found) onFix()
        safely { watchMoves(config(), manager?.let { newest(it) }) }
        if (lock.isHeld) lock.release()
    }

    /** Asks one provider after the other, until one of them has a position. All on [handler]. */
    private inner class Request(private val lm: LocationManager, val precise: Boolean, private val providers: MutableList<String>) {
        private var stop = CancellationSignal()
        private var turn = 0

        @SuppressLint("MissingPermission")
        fun next() {
            val provider = providers.removeFirstOrNull() ?: return done(false)
            val mine = ++turn
            val signal = CancellationSignal().also { stop = it }
            // The end of this turn, only once: a position, none, or the time is over.
            val end = { found: Boolean ->
                if (mine == turn && request === this) {
                    signal.cancel()
                    if (found) done(true) else next()
                }
            }
            // Android 8 to 10 have no limit. The one of Android 11 can come hours later while the phone sleeps,
            // and the GPS would run until then. This one counts while the CPU is awake: [lock] sees to that.
            handler.postDelayed({ end(false) }, LIMIT_MS)
            try {
                if (Build.VERSION.SDK_INT >= 31) {
                    val r = LocationRequest.Builder(LIMIT_MS).setDurationMillis(LIMIT_MS)
                        .setQuality(if (provider == LocationManager.NETWORK_PROVIDER) LocationRequest.QUALITY_LOW_POWER else LocationRequest.QUALITY_HIGH_ACCURACY)
                        .build()
                    lm.getCurrentLocation(provider, r, signal, { handler.post(it) }) { end(it != null) }
                } else if (Build.VERSION.SDK_INT >= 30) {
                    lm.getCurrentLocation(provider, signal, { handler.post(it) }) { end(it != null) }
                } else {
                    val listener = Once { end(true) }
                    signal.setOnCancelListener { lm.removeUpdates(listener) }
                    @Suppress("DEPRECATION")
                    lm.requestSingleUpdate(provider, listener, handler.looper)
                }
            } catch (e: RuntimeException) {
                // The permission or the provider went away just now. Only the type: no text from Android here.
                Log.w(TAG, "location: $provider: ${e.javaClass.simpleName}")
                handler.post { end(false) }
            }
        }

        fun cancel() = stop.cancel()
    }

    /** Before Android 11 all four methods are called, and the last three have no default. */
    private class Once(private val block: () -> Unit) : LocationListener {
        override fun onLocationChanged(location: Location) = block()

        @Deprecated("Deprecated in Java")
        override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) = Unit
        override fun onProviderEnabled(provider: String) = Unit
        override fun onProviderDisabled(provider: String) = Unit
    }

    /** Battery save mode, or a new config that no longer wants this request: the GPS stops now. */
    override fun configChanged() {
        val cfg = config()
        if (cfg?.mode != LocationMode.ACTIVE || cfg.precise != request?.precise) stopRequest()
        // The next reading starts it again.
        moves.disarm()
        stopAlarm()
    }

    override fun close() {
        closed = true
        stopRequest()
        moves.disarm()
        stopAlarm()
    }

    private fun stopRequest() {
        val r = request ?: return
        request = null
        r.cancel()
        if (lock.isHeld) lock.release()
    }

    companion object {
        const val NAME = "location"
        private const val TAG = "OtelAgent"

        /** The longest time for one provider. */
        const val LIMIT_MS = 30_000L

        private const val ALARM = "otelagent:location"

        /** Android makes it longer, up to 10 minutes, and a phone that sleeps wakes only at its end. So ask for a short one. */
        private const val WINDOW_MS = 1000L

        private fun has(context: Context, permission: String) =
            context.checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED

        /** The permissions to ask for, in this order. Android 11+ gives the last one only on a screen of its own. */
        fun permissions(precise: Boolean): List<String> =
            listOf(if (precise) Manifest.permission.ACCESS_FINE_LOCATION else Manifest.permission.ACCESS_COARSE_LOCATION) +
                if (Build.VERSION.SDK_INT >= 29) listOf(Manifest.permission.ACCESS_BACKGROUND_LOCATION) else emptyList()

        /** What stops the collector, in words for the screen; null: nothing. */
        fun missing(context: Context, cfg: LocationConfig): String? {
            val lm = context.getSystemService(LocationManager::class.java)
            return when {
                !has(context, permissions(cfg.precise).first()) ->
                    if (cfg.precise) "needs the permission for the precise location" else "needs the location permission"
                !permissions(cfg.precise).all { has(context, it) } -> "needs the location permission \"Allow all the time\""
                !on(context, lm) -> "location is off in the settings of the phone"
                else -> null
            }
        }

        @Suppress("DEPRECATION")
        private fun on(context: Context, lm: LocationManager?): Boolean =
            if (Build.VERSION.SDK_INT >= 28) lm?.isLocationEnabled != false
            else Settings.Secure.getInt(context.contentResolver, Settings.Secure.LOCATION_MODE, Settings.Secure.LOCATION_MODE_OFF) != Settings.Secure.LOCATION_MODE_OFF

        /** The only way from a position to what is sent: not [precise] is never exact. */
        fun readings(fix: Fix, precise: Boolean): List<Reading> = map(if (precise) fix else fix.approximate())

        private fun map(f: Fix): List<Reading> = listOfNotNull(
            Reading(Metrics.LOCATION_LATITUDE, f.latitude),
            Reading(Metrics.LOCATION_LONGITUDE, f.longitude),
            Reading(Metrics.LOCATION_TIME, Math.floorDiv(f.timeMs, 1000L).toDouble()),
            f.accuracy?.let { Reading(Metrics.LOCATION_ACCURACY, it.toDouble()) },
            f.altitude?.let { Reading(Metrics.LOCATION_ALTITUDE, it) },
            f.speed?.let { Reading(Metrics.LOCATION_SPEED, it.toDouble()) },
            f.bearing?.let { Reading(Metrics.LOCATION_BEARING, it.toDouble()) },
        )
    }
}

/** Keeps the place while new positions are near it, for `min_distance`. */
class HeldPlace {
    /** The position that gave the place. */
    private var held: Fix? = null

    /**
     * What to send for [fix]: nearer than [metres] to the held place it gets that place, and keeps its own time. So a phone that
     * lies still stays at one place, and small steps still add up to a new one. A much more accurate position
     * is a better place: the first one is often from the network.
     */
    fun of(fix: Fix, metres: Int): Fix {
        val h = held
        if (h == null || metres == 0 || LocationPlan.distance(h, fix) >= metres || better(fix, h)) {
            held = fix
            return fix
        }
        val altitude = h.altitude ?: fix.altitude
        held = h.copy(altitude = altitude)
        return fix.copy(latitude = h.latitude, longitude = h.longitude, altitude = altitude.takeIf { fix.altitude != null })
    }

    private fun better(fix: Fix, than: Fix) = fix.accuracy != null && (than.accuracy == null || fix.accuracy < than.accuracy / 2)
}

/** When to ask for a position, and whom. No Android calls here, so that unit tests can check it. */
class LocationPlan {
    private var askedMs: Long? = null
    private var answeredMs: Long? = null
    private var endedMs: Long? = null
    private var readsAnswer = false
    private var precise: Boolean? = null

    /** The phone has moved since the last request. */
    var hasMoved = false
        private set

    fun moved() {
        hasMoved = true
    }

    /** A request ended at [now]. When it [found] a position, the next reading comes from this, and does not ask again. */
    fun ended(now: Long, found: Boolean) {
        endedMs = now
        if (!found) return
        answeredMs = now
        readsAnswer = true
    }

    /**
     * True when it is time for an active request at [now]: the newest position ([fixMs], null: none) is older than
     * [LocationConfig.maxAgeSeconds], or than [LocationConfig.moveMaxAgeSeconds] after a move. A request that found nothing counts too: without this, a phone
     * in a cellar would search all the time.
     */
    fun asks(cfg: LocationConfig, now: Long, fixMs: Long?): Boolean {
        // When max_age is shorter than a request, or Android gives an old position, it would never stop.
        if (readsAnswer) {
            readsAnswer = false
            return false
        }
        if (cfg.mode != LocationMode.ACTIVE) return false
        // The last request may have had nobody to ask: other sources count now.
        if (cfg.precise != precise) askedMs = null
        precise = cfg.precise
        if (now < next(cfg, fixMs) - SLACK_MS) return false
        askedMs = now
        hasMoved = false
        return true
    }

    /** After a move: the time when the newest position ([fixMs]) is too old. Null: there was no move. */
    fun lookAt(cfg: LocationConfig, now: Long, fixMs: Long?): Long? =
        if (cfg.mode != LocationMode.ACTIVE || cfg.moveMaxAgeSeconds == 0 || !hasMoved) null else maxOf(next(cfg, fixMs), now + 1000)

    /** The time of the next request, when no newer position comes before it. */
    private fun next(cfg: LocationConfig, fixMs: Long?): Long {
        val asked = askedMs
        val answered = answeredMs
        // The answer comes some seconds after the reading that asked. It counts from that reading: with an
        // interval as long as max_age, it would else be a little too new each time, and every second request left out.
        // A position that came after the answer is from another app, and saves the request.
        val own = asked != null && answered != null && fixMs != null && fixMs in asked..answered + SLACK_MS
        val last = (if (own) asked else listOfNotNull(fixMs, asked).maxOrNull()) ?: return 0
        val old = last + cfg.maxAgeSeconds * 1000L
        if (!hasMoved || cfg.moveMaxAgeSeconds == 0) return old
        // From the end of a request: one that finds nothing can take a minute, and then needs a pause too.
        return minOf(old, maxOf(last, endedMs ?: last) + cfg.moveMaxAgeSeconds * 1000L)
    }

    companion object {
        /**
         * How old a position is, in milliseconds. It has two times, and on some phones one of them is wrong
         * by hours or years: [fixElapsedMs] since the boot, and [fixWallMs] from the clock of the GPS chip.
         * The first one that is possible counts. When none is, the position is new now.
         */
        fun age(wallMs: Long, nowElapsedMs: Long, fixWallMs: Long, fixElapsedMs: Long): Long {
            val sinceBoot = nowElapsedMs - fixElapsedMs
            if (fixElapsedMs > 0 && sinceBoot >= -CLOCK_MS) return maxOf(sinceBoot, 0)
            return (wallMs - fixWallMs).takeIf { it in 0..nowElapsedMs } ?: 0
        }

        /**
         * [fix] with its time on the clock of the phone as it is now: the clock may have been corrected since. A small
         * difference is left out, or the time would move by a second now and then.
         */
        fun onClock(fix: Fix, wallMs: Long, nowElapsedMs: Long): Fix {
            val time = wallMs - (nowElapsedMs - fix.elapsedMs)
            return if (abs(time - fix.timeMs) <= CLOCK_MS) fix else fix.copy(timeMs = time)
        }

        /** Metres between two positions, on a ball: less than 1 % wrong. */
        fun distance(a: Fix, b: Fix): Double {
            fun half(from: Double, to: Double) = sin(Math.toRadians(to - from) / 2).let { it * it }
            val h = half(a.latitude, b.latitude) +
                cos(Math.toRadians(a.latitude)) * cos(Math.toRadians(b.latitude)) * half(a.longitude, b.longitude)
            return 2 * EARTH_RADIUS * asin(sqrt(h.coerceIn(0.0, 1.0)))
        }

        private const val EARTH_RADIUS = 6_371_000.0

        /** The two clocks are read one after the other. */
        private const val CLOCK_MS = 1000L

        /** A timer can come a little early, as in `TickPlan`; and a position is read a little after it came. */
        private const val SLACK_MS = 2000L

        private const val GPS = "gps"
        private const val NETWORK = "network"
        private const val FUSED = "fused"

        /**
         * Whom to ask, one after the other. Approximate: only the network provider, as any other one can start the GPS.
         * Precise: Android's own mix of all sources from Android 12 on, else GPS; then the network, which also works indoors.
         */
        fun providers(precise: Boolean, sdk: Int, on: List<String>): List<String> =
            (if (!precise) listOf(NETWORK) else if (sdk >= 31 && FUSED in on) listOf(FUSED, NETWORK) else listOf(GPS, NETWORK))
                .filter { it in on }
    }
}
