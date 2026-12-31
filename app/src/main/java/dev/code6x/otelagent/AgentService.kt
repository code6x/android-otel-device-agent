package dev.code6x.otelagent

import android.annotation.TargetApi
import android.app.AlarmManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import dev.code6x.otelagent.AgentErrors.Signal
import dev.code6x.otelagent.collect.AppNetworkCollector
import dev.code6x.otelagent.collect.AppNetworkHistory
import dev.code6x.otelagent.collect.BatteryCollector
import dev.code6x.otelagent.collect.BootCollector
import dev.code6x.otelagent.collect.Collector
import dev.code6x.otelagent.collect.CollectorShell
import dev.code6x.otelagent.collect.Collectors
import dev.code6x.otelagent.collect.ExitReasons
import dev.code6x.otelagent.collect.LocationCollector
import dev.code6x.otelagent.collect.LogEntry
import dev.code6x.otelagent.collect.NotAvailable
import dev.code6x.otelagent.collect.PhonePower
import dev.code6x.otelagent.collect.RootShell
import dev.code6x.otelagent.collect.ShizukuShell
import dev.code6x.otelagent.collect.states
import dev.code6x.otelagent.collect.Metrics
import dev.code6x.otelagent.collect.Reading
import dev.code6x.otelagent.config.AgentConfig
import dev.code6x.otelagent.config.BatterySaveConfig
import dev.code6x.otelagent.config.Compression
import dev.code6x.otelagent.config.ConfigLoader
import dev.code6x.otelagent.config.ConfigStore
import dev.code6x.otelagent.config.Endpoints
import dev.code6x.otelagent.config.ExporterConfig
import dev.code6x.otelagent.config.LoadedConfig
import dev.code6x.otelagent.config.ShellAccess
import dev.code6x.otelagent.export.FileQueue
import dev.code6x.otelagent.export.OtlpEncoder
import dev.code6x.otelagent.export.QueueSender
import dev.code6x.otelagent.export.RetryWait
import dev.code6x.otelagent.export.SendGate
import dev.code6x.otelagent.export.SendLock
import dev.code6x.otelagent.export.Target
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit

/**
 * The one foreground service. A timer reads the due collectors, writes one OTLP body to the
 * disk queue and wakes the sender. Whether the timer wakes the CPU is `wake_policy`:
 * - waking: an exact alarm (setExactAndAllowWhileIdle) and a short wake lock for each tick;
 *   without the exact-alarm permission, a partial wake lock held between ticks instead.
 * - not waking: a Handler timer; it stops while the CPU sleeps, so readings may come late.
 *   No alarm and no wake lock then, but for the reading after a plug or unplug, for a move of the phone
 *   (`motion`), and for the position after it (`move_max_age`).
 * In battery save mode ([BatterySave]) other values are in use: see [effective]. The readings at its
 * start and end take the short wake lock in any case.
 */
class AgentService : Service() {
    private lateinit var thread: HandlerThread
    private lateinit var handler: Handler
    private lateinit var sendExecutor: ScheduledExecutorService
    private lateinit var store: ConfigStore
    /** Changed on the tick thread, read by the send thread too. */
    @Volatile private lateinit var loaded: LoadedConfig
    private lateinit var encoder: OtlpEncoder
    private lateinit var metricQueue: FileQueue
    private lateinit var logQueue: FileQueue
    private lateinit var metricSender: QueueSender
    private lateinit var logSender: QueueSender
    /** Two: the endpoints can be on two servers. */
    private val metricWait = RetryWait(SystemClock::elapsedRealtime)
    private val logWait = RetryWait(SystemClock::elapsedRealtime)
    private lateinit var appNetwork: AppNetworkCollector
    private lateinit var collectors: List<Collector>
    private lateinit var shell: CollectorShell
    private lateinit var sends: SendGate
    /** For one tick, until its readings are in the queue. The send has a lock of its own, see [SendGate]. */
    private lateinit var tickLock: PowerManager.WakeLock
    private lateinit var holdLock: PowerManager.WakeLock
    private lateinit var alarmIntent: PendingIntent
    private val plan = TickPlan()
    private lateinit var clock: ClockGate

    /** Why battery save mode is on; null: it is off. Changed on the tick thread, read by the screen too. */
    @Volatile private var saveReason: SaveReason? = null

    /** The config of the last [checkSave]; only for the tick thread. */
    private var saveConfig: BatterySaveConfig? = null

    /** The config with the intervals and the wake policy that are in use now. */
    private val effective: AgentConfig
        get() = loaded.config.let { if (saveReason != null) it.inSaveMode() else it }

    /** The OpAMP client; null when OpAMP is off. Changed only on the tick thread. */
    @Volatile private var opamp: OpampAgent? = null

    /** The notification says that the location is read: the person with the phone must be able to see it. */
    @Volatile private var showsLocation = false

    /** Set in onDestroy; a tick still running then must not set an alarm or take a lock. */
    @Volatile private var destroyed = false

    private val tickRunnable = Runnable { tick() }
    private val pingRunnable = Runnable { updateOpampPing() }

    private val powerReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            val charging = when (intent.action) {
                Intent.ACTION_POWER_CONNECTED -> true
                Intent.ACTION_POWER_DISCONNECTED -> false
                else -> null // Battery Saver went on or off.
            }
            // On battery the phone can fall asleep at once, and the receiver would not know of the unplug for hours.
            if (charging != null) lockForSend()
            handler.post {
                if (charging != null) {
                    // The phone may sleep for hours after this, so the reading goes out now or very late.
                    endWaits()
                    awaitCharging(charging)
                    plan.plugChanged(SystemClock.elapsedRealtime())
                }
                tick()
            }
        }
    }

    /** A device admin changed the managed configurations. */
    private val restrictionsReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            Log.i(TAG, "managed configurations changed")
            reload()
        }
    }

    private val networkCallback = object : ConnectivityManager.NetworkCallback() {
        /** The way to the internet: Wi-Fi, mobile data and so on. A VPN also has those of the network below it. Null: no internet. */
        private var way: List<Int>? = null

        override fun onAvailable(network: Network) = sendNow()

        /**
         * The same network has internet again, for example after the login page of a Wi-Fi, or a VPN has another network
         * below it. This comes often, also for example with each new signal strength.
         */
        override fun onCapabilitiesChanged(network: Network, networkCapabilities: NetworkCapabilities) {
            val now = if (networkCapabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED))
                TRANSPORTS.filter(networkCapabilities::hasTransport) else null
            if (now != null && now != way) sendNow()
            way = now
        }
    }

    /** A send that failed before may work now. */
    private fun sendNow() {
        endWaits()
        sends.request(awake = false)
    }

    private fun endWaits() {
        metricWait.end()
        logWait.end()
    }

    override fun onCreate() {
        super.onCreate()
        instance = this
        startInForeground()
        RestartJob.clearRefused(this)
        thread = HandlerThread("agent-tick").apply { start() }
        handler = Handler(thread.looper)
        sendExecutor = Executors.newSingleThreadScheduledExecutor()
        val pm = getSystemService(PowerManager::class.java)
        tickLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "otelagent:tick").apply { setReferenceCounted(false) }
        holdLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "otelagent:hold").apply { setReferenceCounted(false) }
        val sendLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "otelagent:send").apply { setReferenceCounted(false) }
        sends = SendGate(sendExecutor, object : SendLock {
            override fun hold() = sendLock.acquire(60_000)
            override fun release() {
                if (sendLock.isHeld) sendLock.release()
            }
        }, SystemClock::elapsedRealtime, ::drainAll)
        alarmIntent = PendingIntent.getBroadcast(
            this, 0, Intent(this, TickReceiver::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        clock = ClockGate(packageManager.getPackageInfo(packageName, 0).lastUpdateTime)
        store = ConfigStore(this)
        shell = CollectorShell(ShizukuShell, RootShell(rootMemory(), SystemClock::elapsedRealtime, onState = ::onRoot))
        collectors = Collectors.create(this, shell, handler, ::readAgain) { effective }
        val queueRoot = File(filesDir, "queue")
        metricQueue = FileQueue(File(queueRoot, "metrics"), 0, 0)
        logQueue = FileQueue(File(queueRoot, "logs"), 0, 0)
        appNetwork = AppNetworkCollector(this, metricQueue)
        metricSender = QueueSender(
            metricQueue,
            onFailure = { AgentState.errors.sendFailed(Signal.METRICS, it) },
            onSent = { AgentState.errors.lastSendMs = System.currentTimeMillis() },
            onFileDone = sends::fileDone,
        )
        logSender = QueueSender(logQueue, onFailure = { AgentState.errors.sendFailed(Signal.LOGS, it) }, onFileDone = sends::fileDone)
        applyConfig(store.load())

        registerReceiver(powerReceiver, IntentFilter().apply {
            addAction(Intent.ACTION_POWER_CONNECTED)
            addAction(Intent.ACTION_POWER_DISCONNECTED)
            addAction(PowerManager.ACTION_POWER_SAVE_MODE_CHANGED)
        })
        registerReceiver(restrictionsReceiver, IntentFilter(Intent.ACTION_APPLICATION_RESTRICTIONS_CHANGED))
        try {
            getSystemService(ConnectivityManager::class.java)?.registerDefaultNetworkCallback(networkCallback)
        } catch (e: RuntimeException) {
            Log.w(TAG, "no network callback: ${e.message}")
        }
        sendExecutor.scheduleWithFixedDelay({ sends.request(awake = false) }, 30, 30, TimeUnit.SECONDS)
        handler.post(tickRunnable)
        Log.i(TAG, "service created, pid=${android.os.Process.myPid()}")
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startInForeground()
        if (intent?.action == ACTION_RELOAD) reload()
        return START_STICKY
    }

    override fun onDestroy() {
        Log.w(TAG, "service destroyed")
        destroyed = true
        instance = null
        metricSender.stopped = true
        logSender.stopped = true
        cancelAlarm()
        handler.removeCallbacksAndMessages(null)
        // On the tick thread, after a tick or an updateOpamp() that may still run there.
        handler.post {
            shell.root.close()
            collectors.forEach { it.close() }
            opamp?.stop()
            opamp = null
            AgentState.opampStatus = "off"
        }
        try {
            unregisterReceiver(powerReceiver)
            unregisterReceiver(restrictionsReceiver)
            getSystemService(ConnectivityManager::class.java)?.unregisterNetworkCallback(networkCallback)
        } catch (_: RuntimeException) {
        }
        sends.close()
        sendExecutor.shutdown()
        thread.quitSafely()
        synchronized(this) {
            // A schedule() that ran before `destroyed` was set may have set these again.
            cancelAlarm()
            if (tickLock.isHeld) tickLock.release()
            if (holdLock.isHeld) holdLock.release()
        }
        AgentState.timerMode = "stopped"
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    /** Read the config file again and use it from the next tick (which is now). */
    fun reload() {
        handler.post {
            applyConfig(store.load())
            tick()
        }
    }

    private fun rootMemory() = object : RootShell.Memory {
        private val prefs = getSharedPreferences(PREFS, MODE_PRIVATE)
        override var last: RootShell.State?
            get() = prefs.getString("root_last", null).let { key -> RootShell.State.entries.firstOrNull { it.key == key } }
            set(value) = prefs.edit().putString("root_last", value?.key).apply()
        override var nextTryMs: Long
            get() = prefs.getLong(ROOT_NEXT_TRY, 0)
            set(value) = prefs.edit().putLong(ROOT_NEXT_TRY, value).apply()
    }

    /** `su` answered. */
    private fun onRoot(state: RootShell.State) {
        Log.i(TAG, "root shell: ${state.text}")
        if (state != RootShell.State.READY) return
        handler.post {
            // Read now, not after an interval: the shell collectors had no root shell before this.
            plan.reset(AgentConfig.SHELL_COLLECTORS)
            tick()
        }
    }

    /** The button on the screen: asks for root now, also when it was refused before. */
    private fun askForRoot() {
        handler.post {
            shell.root.forget()
            tick()
        }
    }

    private fun applyConfig(c: LoadedConfig) {
        loaded = c
        val cfg = c.config
        encoder = OtlpEncoder(
            OtlpEncoder.resource(
                BuildConfig.VERSION_NAME, Build.MODEL, Build.MANUFACTURER, Build.VERSION.RELEASE,
                cfg.deviceId, cfg.attributes,
            ),
            BuildConfig.VERSION_NAME,
        )
        for (q in listOf(metricQueue, logQueue)) {
            q.maxBytes = cfg.buffer.maxBytes
            q.maxAgeMs = cfg.buffer.maxAgeSeconds * 1000
        }
        for (w in listOf(metricWait, logWait)) w.configChanged(cfg.buffer.maxAgeSeconds)
        plan.reset()
        collectors.forEach { it.configChanged() }
        // The screen must not go on showing the values of a collector that is off, for example a position.
        AgentState.collectors.keys.retainAll(cfg.collectors.filterValues { it.enabled }.keys)
        val location = cfg.collector(LocationCollector.NAME).enabled
        if (location != showsLocation) {
            showsLocation = location
            // After the end of the service nobody would take it away again.
            if (!destroyed) getSystemService(NotificationManager::class.java).notify(NOTIFICATION_ID, notification())
        }
        Log.i(TAG, "config: endpoint ${if (cfg.exporter.endpoint.isEmpty()) "not set" else "set"}, " +
            "wake_policy=${cfg.wakePolicy.key}, battery_save=${cfg.batterySave.policy.key}, collectors on: " +
            cfg.collectors.filter { it.value.enabled }.keys.joinToString() +
            ", OpAMP ${if (cfg.opamp.on) "on" else "off"}, self_update=${cfg.selfUpdate.mode.key}")
        updateOpamp()
        UpdateJob.configChanged(this, cfg.selfUpdate)
    }

    /** Starts, stops or restarts the OpAMP client to match the config. When off: no connection. */
    private fun updateOpamp() {
        val want = loaded.config.opamp.takeIf { it.on }
        val current = opamp
        val ping = want?.pingSeconds(BatteryCollector.power(this).charging) ?: 0
        if (current != null && current.endpoint == want?.endpoint && current.headers == want.headers && current.pingSeconds == ping) {
            current.configChanged()
            return
        }
        current?.stop()
        opamp = null
        AgentState.opampStatus = "off"
        if (destroyed || want == null) return
        try {
            opamp = OpampAgent(
                want.endpoint, want.headers, ping, { loaded.config.opampPollSeconds(saving = saveReason != null) },
                store, instanceUid(), { ConfigLoader.effectiveJson(loaded.entries) }, { reload() },
            ).also { it.start() }
        } catch (e: Exception) {
            AgentState.opampStatus = "could not start: ${e.javaClass.simpleName}: ${Endpoints.safeText("${e.message}")}"
            Log.e(TAG, "OpAMP ${AgentState.opampStatus}")
        }
    }

    /** A WebSocket pings only on the charger. An open one cannot change that, so it is opened again. */
    private fun updateOpampPing() {
        handler.removeCallbacks(pingRunnable)
        val current = opamp ?: return
        if (current.pingSeconds == loaded.config.opamp.pingSeconds(BatteryCollector.power(this).charging)) return
        val wait = plan.pingWait(SystemClock.elapsedRealtime())
        if (wait > 0) handler.postDelayed(pingRunnable, wait) else updateOpamp()
    }

    private fun instanceUid(): ByteArray {
        val prefs = getSharedPreferences(PREFS, MODE_PRIVATE)
        val uid = prefs.getString("opamp_uid", null) ?: OpampAgent.newUid().also {
            prefs.edit().putString("opamp_uid", it).apply()
        }
        return with(OpampAgent) { uid.decodeHex() }
    }

    private fun intervals(): Map<String, Int> =
        effective.collectors.filter { it.value.enabled }.mapValues { it.value.intervalSeconds }

    /**
     * Android tells that the charger came or went just before it updates the battery state, which
     * the check and the reading need: with the old one, a reading would show the wrong power
     * source until the next one. Waits at most 1 s; most times not at all.
     */
    private fun awaitCharging(charging: Boolean) {
        repeat(20) {
            if (BatteryCollector.isCharging(this) == charging) return
            SystemClock.sleep(50)
        }
    }

    /**
     * Turns battery save mode on or off, or waits with it when the last change was just now. At a change:
     * a log record, and all collectors read in this tick. The state is kept, so a restart of the app is
     * no change. The lock: as for [checkExits].
     */
    private fun checkSave(phone: PhonePower, now: Long, wall: Long): Unit = synchronized(AgentService) {
        val cfg = loaded.config.batterySave
        val prefs = getSharedPreferences(PREFS, MODE_PRIVATE)
        val last = SaveReason.parse(prefs.getString("battery_save", null))
        val (on, change) = BatterySave.check(cfg, phone, last, saveConfig)
        saveConfig = cfg
        val mayChange = plan.saveMayChange(now, change)
        if (change != null && !mayChange) {
            saveReason = last
            return
        }
        saveReason = on
        AgentState.batterySave = BatterySave.text(on)
        if (change != null) {
            val l = BatterySave.log(on != null, change, phone.level, wall)
            Log.i(TAG, l.body)
            queueLogs(listOf(l))
            collectors.forEach { it.configChanged() }
            lockForSend()
        }
        // commit, not apply: the process may be killed at any time, and then the record would be sent twice.
        if (on != last) prefs.edit().putString("battery_save", on?.key).commit()
    }

    /** Keeps the CPU awake for this tick and its send, also when the timer does not wake it. */
    @Synchronized
    private fun lockForSend() {
        if (!destroyed) tickLock.acquire(60_000)
    }

    /** On the tick thread: the collector [name] has something new. Keeps the CPU awake until it is sent. */
    private fun readAgain(name: String) {
        if (destroyed) return
        lockForSend()
        plan.readAgain(name)
        tick()
    }

    /**
     * False: the clock shows an old date, so nothing is read; it looks again soon. The first time it is true, the
     * records about the start of the device and the ends of the app are made, so they have the right date too.
     */
    private fun clockReady(): Boolean {
        val before = clock.state
        if (before != null && before != ClockGate.State.WAIT) return true
        val state = clock.check(System.currentTimeMillis(), SystemClock.elapsedRealtime())
        if (state == ClockGate.State.WAIT) {
            if (before == null) Log.w(TAG, "the clock shows an old date, so the first reading waits until it is set, or until 10 minutes after the start of the device")
            AgentState.timerMode = "waits: the clock of the device shows an old date"
            // The timer below stands still when the CPU sleeps.
            lockForSend()
            if (!destroyed) handler.postDelayed(tickRunnable, 2_000)
            return false
        }
        if (state == ClockGate.State.GAVE_UP) Log.w(TAG, "the clock was not set, so the readings have its old date")
        // Also when it was set between the start of the process and this check.
        else if (AgentState.processStartMs < clock.notBeforeMs) {
            Log.i(TAG, "the clock is set")
            AgentState.clockSet()
            // A send with the old date can fail, because a certificate is not valid yet.
            endWaits()
        }
        checkBoot()
        if (Build.VERSION.SDK_INT >= 30) checkExits()
        return true
    }

    private fun tick() {
        handler.removeCallbacks(tickRunnable)
        if (!clockReady()) return
        val now = SystemClock.elapsedRealtime()
        // This clock stands still when the phone sleeps.
        val busy = SystemClock.uptimeMillis()
        val wall = System.currentTimeMillis()
        val phone = BatteryCollector.power(this)
        val saveBefore = saveReason
        checkSave(phone, now, wall)
        // Again here: another tick may have released it, or a timer started this one.
        val waited = plan.waits
        if (waited) lockForSend()
        val wake = effective.wakePolicy.wakes(phone.charging)
        val shellOn = AgentConfig.SHELL_COLLECTORS.any { loaded.config.collector(it).enabled }
        // Not in a tick after onDestroy: nothing would close the root shell then.
        shell.update(loaded.config.shellAccess, shellOn && !destroyed)
        val due = plan.due(now, intervals())
        if (due.isNotEmpty()) {
            val readings = mutableListOf<Reading>()
            for (c in collectors.filter { it.name in due }) {
                try {
                    val r = c.collect()
                    readings += r
                    AgentState.collectors[c.name] = AgentState.CollectorState(wall, r, null)
                    queueLogs(c.takeLogs())
                } catch (e: NotAvailable) {
                    Log.w(TAG, "collector ${c.name}: ${e.message}")
                    AgentState.collectors[c.name] = AgentState.CollectorState(wall, emptyList(), e.message)
                } catch (e: Exception) {
                    Log.e(TAG, "collector ${c.name} failed", e)
                    AgentState.errors.collectorFailed(c.name)
                    AgentState.collectors[c.name] = AgentState.CollectorState(wall, emptyList(), e.toString())
                }
            }
            if (AppNetworkHistory.NAME in due) {
                val name = AppNetworkHistory.NAME
                try {
                    val status = appNetwork.collect(wall, loaded.config.appNetworkBackfillStart, encoder)
                    readings += status
                    AgentState.collectors[name] = AgentState.CollectorState(wall, listOf(status), null)
                } catch (e: Exception) {
                    Log.e(TAG, "collector $name failed", e)
                    AgentState.errors.collectorFailed(name)
                    AgentState.collectors[name] = AgentState.CollectorState(wall, emptyList(), e.toString())
                }
            }
            if (shellOn && loaded.config.shellAccess != ShellAccess.SHIZUKU) {
                readings += states(Metrics.AGENT_SHELL, "shell.state", CollectorShell.STATES, shell.states())
            }
            if (shellOn && shell.usesShizuku) {
                val state = ShizukuShell.state()
                AgentState.shizuku = state.text
                readings += states(Metrics.AGENT_SHIZUKU, "shizuku.state", ShizukuShell.State.entries.map { it.key }, setOf(state.key))
            } else {
                AgentState.shizuku = if (shellOn) "not used (shell access is root)" else "not used (no shell collector is on)"
            }
            readings += Reading(Metrics.AGENT_START_TIME, (AgentState.processStartMs / 1000).toDouble())
            readings += Reading(Metrics.AGENT_QUEUE_SIZE, metricQueue.sizeBytes().toDouble())
            readings += Reading(Metrics.AGENT_QUEUE_DROPPED, (metricQueue.dropped + logQueue.dropped).toDouble())
            readings += AgentState.errors.readings(
                wall,
                loaded.config.collectors.filterValues { it.enabled }.keys,
                if (loaded.config.exporter.logsEndpoint.isEmpty()) listOf(Signal.METRICS) else Signal.entries,
            )
            readings += Reading(Metrics.AGENT_WAKE, if (wake) 1.0 else 0.0)
            readings += Reading(Metrics.AGENT_BATTERY_SAVE, if (saveReason != null) 1.0 else 0.0)
            readings += BatterySave.reasons(saveReason)
            try {
                metricQueue.add(encoder.metrics(readings, wall))
            } catch (e: Exception) {
                Log.e(TAG, "queue write failed", e)
            }
            AgentState.lastReadingMs = wall
            Log.i(TAG, "tick: read ${due.joinToString()}; charging=${phone.charging} wake=$wake battery_save=${saveReason?.key ?: "off"}")
        }
        // The late reading after a plug or unplug, or those of a battery save change: as in [powerReceiver].
        if ((waited && !plan.waits) || saveReason != saveBefore) endWaits()
        updateOpampPing()
        // Keep the CPU awake for the send too, if this tick came by alarm.
        sends.request(awake = tickLock.isHeld)
        // From the time now: the readings, most of all those of shell collectors, can take seconds.
        val delay = plan.nextDelay(SystemClock.elapsedRealtime(), intervals(), tookMs = SystemClock.uptimeMillis() - busy)
        schedule(delay, wake || plan.waits)
        if (tickLock.isHeld) tickLock.release()
    }

    @Synchronized
    private fun schedule(delay: Long?, wake: Boolean) {
        if (destroyed) return
        cancelAlarm()
        handler.removeCallbacks(tickRunnable)
        if (delay == null) {
            if (holdLock.isHeld) holdLock.release()
            AgentState.timerMode = "no collector on"
            return
        }
        if (wake && canExact()) {
            if (holdLock.isHeld) holdLock.release()
            val am = getSystemService(AlarmManager::class.java)
            try {
                am.setExactAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, SystemClock.elapsedRealtime() + delay, alarmIntent)
                // Backup, in case the alarm does not come: runs only while the CPU is awake.
                handler.postDelayed(tickRunnable, delay + 30_000)
                AgentState.timerMode = "wakes the CPU (exact alarm)"
                return
            } catch (e: SecurityException) {
                Log.w(TAG, "exact alarm not allowed: ${e.message}")
            }
        }
        if (wake) {
            // No exact alarms allowed: keep the CPU awake between ticks instead.
            holdLock.acquire(delay + 60_000)
            AgentState.timerMode = "wakes the CPU (wake lock; exact alarms not allowed)"
        } else {
            if (holdLock.isHeld) holdLock.release()
            AgentState.timerMode = "does not wake the CPU (timer)"
        }
        // This timer stands still while the CPU sleeps, the due times do not. So it looks again after
        // a minute awake at most: a long interval would else take hours on a phone that sleeps.
        handler.postDelayed(tickRunnable, minOf(delay, 60_000))
    }

    private fun canExact(): Boolean =
        Build.VERSION.SDK_INT < 31 || getSystemService(AlarmManager::class.java).canScheduleExactAlarms()

    private fun cancelAlarm() {
        getSystemService(AlarmManager::class.java).cancel(alarmIntent)
    }

    /** Called by [TickReceiver] when the exact alarm fires; the system holds a wake lock until we take ours. */
    fun onAlarm() {
        if (destroyed) return
        tickLock.acquire(60_000)
        handler.post(tickRunnable)
    }

    private fun checkBoot() {
        val prefs = getSharedPreferences(PREFS, MODE_PRIVATE)
        val now = BootCollector.read(this)
        val lastCount = if (prefs.contains("boot_count")) prefs.getInt("boot_count", 0) else null
        val lastTime = if (prefs.contains("boot_time")) prefs.getLong("boot_time", 0) else null
        if (!BootCollector.isNewBoot(lastCount, lastTime, now)) return
        val cfg = loaded.config
        if (cfg.collectors["boot"]?.enabled == true && cfg.exporter.logsEndpoint.isNotEmpty()) {
            val attrs = mutableMapOf("device.boot.time" to now.bootTimeS.toString())
            now.bootCount?.let { attrs["device.boot.count"] = it.toString() }
            try {
                val f = logQueue.add(encoder.log("device.boot", "device boot", attrs, now.bootTimeS * 1000, System.currentTimeMillis()))
                Log.i(TAG, "boot record ${if (f == null) "dropped, too large" else "queued"} (boot count ${now.bootCount})")
            } catch (e: Exception) {
                Log.e(TAG, "boot record not queued", e)
            }
        }
        prefs.edit().apply {
            if (now.bootCount != null) putInt("boot_count", now.bootCount) else remove("boot_count")
            putLong("boot_time", now.bootTimeS)
            // The time counts from the boot, and a boot is a reason to try again.
            remove(ROOT_NEXT_TRY)
        }.apply()
    }

    /**
     * One record for each exit since the last one sent. The lock: the tick thread of a destroyed
     * service may still run this while the next service starts.
     */
    @TargetApi(30)
    private fun checkExits(): Unit = synchronized(AgentService) {
        val prefs = getSharedPreferences(PREFS, MODE_PRIVATE)
        val last = if (prefs.contains("exit_time")) prefs.getLong("exit_time", 0) else null
        val exits = try {
            ExitReasons.read(this)
        } catch (e: RuntimeException) {
            Log.w(TAG, "exit reasons not read: ${e.javaClass.simpleName}")
            return
        }
        // Without a logs endpoint nothing is queued, but the exits count as seen (as for a boot).
        val wanted = loaded.config.exporter.logsEndpoint.isNotEmpty()
        val newest = ExitReasons.send(exits, last) { exit ->
            if (!wanted) return@send
            val l = ExitReasons.log(exit)
            try {
                val f = logQueue.add(encoder.log(l.event, l.body, l.attributes, l.timeMs, System.currentTimeMillis()))
                Log.i(TAG, "log record ${if (f == null) "dropped, too large" else "queued"}: ${l.event} (${l.body})")
            } catch (e: Exception) {
                Log.e(TAG, "log record ${l.event} not queued", e)
                throw e
            }
        }
        // commit, not apply: the process may be killed at any time, and then they would be sent twice.
        if (newest != null && newest != last) prefs.edit().putLong("exit_time", newest).commit()
    }

    private fun queueLogs(logs: List<LogEntry>) {
        if (logs.isEmpty() || loaded.config.exporter.logsEndpoint.isEmpty()) return
        for (l in logs) {
            try {
                val f = logQueue.add(encoder.log(l.event, l.body, l.attributes, l.timeMs, System.currentTimeMillis()))
                Log.i(TAG, "log record ${if (f == null) "dropped, too large" else "queued"}: ${l.event}")
            } catch (e: Exception) {
                Log.e(TAG, "log record ${l.event} not queued", e)
            }
        }
    }

    /** Address, headers and compression from the same config: a reload during a send must not mix two of them. */
    private fun target(url: String, exporter: ExporterConfig): Target? =
        if (url.isEmpty()) null else Target(url, exporter.headers, exporter.timeoutSeconds, exporter.compression == Compression.GZIP)

    private fun nextTry(wait: RetryWait) = wait.seconds.let { if (it == 0L) "" else ", next try after $it s" }

    private fun drainAll() {
        try {
            // The config is read inside: a change during the send ends the wait, and this one may still use the old one.
            val r = metricWait.send { loaded.config.exporter.let { metricSender.drain(target(it.endpoint, it)) } }
            if (r != null && !r.idle) {
                AgentState.lastExportMs = System.currentTimeMillis()
                AgentState.lastExportResult = r.text()
                Log.i(TAG, "send: ${AgentState.lastExportResult}, ${r.left} files wait${nextTry(metricWait)}")
            }
            if (loaded.config.exporter.logsEndpoint.isNotEmpty()) {
                val l = logWait.send { loaded.config.exporter.let { logSender.drain(target(it.logsEndpoint, it)) } }
                if (l != null && !l.idle) {
                    AgentState.lastLogExportMs = System.currentTimeMillis()
                    AgentState.lastLogExportResult = l.text()
                    Log.i(TAG, "send logs: ${AgentState.lastLogExportResult}, ${l.left} files wait${nextTry(logWait)}")
                }
            }
            AgentState.queueFiles = metricQueue.files().size
            AgentState.queueBytes = metricQueue.sizeBytes()
            if (r != null && (r.sent > 0 || r.error != null)) opamp?.updateHealth()
        } catch (e: Exception) {
            // Only the type: the message can hold a header value.
            Log.e(TAG, "send failed: ${e.javaClass.name}")
        }
    }

    private fun startInForeground() {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(CHANNEL, getString(R.string.channel_name), NotificationManager.IMPORTANCE_MIN))
        if (Build.VERSION.SDK_INT >= 34) {
            startForeground(NOTIFICATION_ID, notification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } else {
            startForeground(NOTIFICATION_ID, notification())
        }
    }

    private fun notification(): Notification {
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE,
        )
        return Notification.Builder(this, CHANNEL)
            .setContentTitle(getString(R.string.app_name))
            .setContentText(getString(if (showsLocation) R.string.notification_text_location else R.string.notification_text))
            .setSmallIcon(android.R.drawable.stat_notify_sync)
            .setContentIntent(open)
            .setOngoing(true)
            .build()
    }

    companion object {
        const val TAG = "OtelAgent"
        const val PREFS = "agent"
        const val CHANNEL = "agent"
        const val NOTIFICATION_ID = 1
        const val ACTION_RELOAD = "dev.code6x.otelagent.RELOAD"
        private const val ROOT_NEXT_TRY = "root_next_try"
        private val TRANSPORTS = listOf(
            NetworkCapabilities.TRANSPORT_CELLULAR, NetworkCapabilities.TRANSPORT_WIFI, NetworkCapabilities.TRANSPORT_BLUETOOTH,
            NetworkCapabilities.TRANSPORT_ETHERNET, NetworkCapabilities.TRANSPORT_VPN,
        )

        @Volatile var instance: AgentService? = null
            private set

        fun wanted(context: Context) = context.getSharedPreferences(PREFS, MODE_PRIVATE).getBoolean("enabled", false)

        /** Starts the service and remembers that it should run (also after a reboot, and for [RestartJob]). */
        fun start(context: Context) {
            context.getSharedPreferences(PREFS, MODE_PRIVATE).edit().putBoolean("enabled", true).apply()
            try {
                context.startForegroundService(Intent(context, AgentService::class.java))
            } finally {
                // Also when Android refused the start: the job then tries again. Not before the start:
                // the job runs for the first time at once, and must find the service running.
                RestartJob.schedule(context)
            }
        }

        fun stop(context: Context) {
            context.getSharedPreferences(PREFS, MODE_PRIVATE).edit().putBoolean("enabled", false).apply()
            RestartJob.cancel(context)
            UpdateJob.cancel(context)
            context.stopService(Intent(context, AgentService::class.java))
        }

        /** Applies a new config: at once when the service runs. Returns false when it is not running. */
        fun reload(): Boolean {
            val s = instance ?: return false
            s.reload()
            return true
        }

        fun queueBytes(): Long? = instance?.metricQueue?.sizeBytes()
        fun queueFiles(): Int? = instance?.metricQueue?.files()?.size
        fun currentConfig(): LoadedConfig? = instance?.loaded

        /** Null when the service does not run. */
        fun rootState(): RootShell.State? = instance?.shell?.root?.state
        fun askForRoot() = instance?.askForRoot()

        /** With the intervals that are in use now, also in battery save mode. */
        fun effectiveConfig(): AgentConfig? = instance?.effective
    }
}
