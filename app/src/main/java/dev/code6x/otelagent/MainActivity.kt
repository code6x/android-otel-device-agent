package dev.code6x.otelagent

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.format.DateFormat
import android.view.View
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import dev.code6x.otelagent.collect.RootShell
import dev.code6x.otelagent.collect.ShizukuShell
import dev.code6x.otelagent.config.AgentConfig
import dev.code6x.otelagent.config.ConfigException
import dev.code6x.otelagent.config.ConfigLoader
import dev.code6x.otelagent.config.ConfigStore
import dev.code6x.otelagent.config.Endpoints
import dev.code6x.otelagent.config.LoadedConfig
import dev.code6x.otelagent.config.ShellAccess
import rikka.shizuku.Shizuku
import java.util.Date

/**
 * The only screen: status, setup checklist and the config in use. Also the share target
 * for config files and text (for example from a QR code scanner).
 */
class MainActivity : Activity() {
    private val ui = Handler(Looper.getMainLooper())

    /** The screen for a permission that the user does not give when the app asks. */
    private var afterNo: Intent? = null
    private var lastNo = emptyList<String>()
    private lateinit var status: TextView
    private lateinit var setupBox: LinearLayout
    private lateinit var configText: TextView
    private lateinit var startStop: Button
    private lateinit var updateText: TextView
    private lateinit var checkUpdate: Button
    private val refresher = object : Runnable {
        override fun run() {
            refresh()
            ui.postDelayed(this, 2000)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val pad = (16 * resources.displayMetrics.density).toInt()
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad, pad, pad)
        }
        fun header(t: String) = TextView(this).apply {
            text = t
            textSize = 20f
            setPadding(0, pad, 0, pad / 2)
        }
        startStop = Button(this).apply { setOnClickListener { toggleService() } }
        status = TextView(this).apply { setTextIsSelectable(true) }
        setupBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        configText = TextView(this).apply {
            setTextIsSelectable(true)
            typeface = android.graphics.Typeface.MONOSPACE
            textSize = 12f
        }
        root.addView(header("Status"))
        root.addView(startStop)
        root.addView(status)
        root.addView(header("Updates of this app"))
        updateText = TextView(this).apply { setTextIsSelectable(true) }
        checkUpdate = Button(this).apply {
            text = "Check for update"
            setOnClickListener { checkForUpdate() }
        }
        root.addView(updateText)
        root.addView(checkUpdate)
        root.addView(header("Setup checklist"))
        root.addView(setupBox)
        root.addView(header("Config in use"))
        root.addView(Button(this).apply {
            text = "Import config file"
            setOnClickListener { pickFile() }
        })
        root.addView(Button(this).apply {
            text = "Back to defaults"
            setOnClickListener { confirmReset() }
        })
        root.addView(configText)
        setContentView(ScrollView(this).apply {
            // Android 15 draws the app under the title bar and the system bars: leave space for them.
            fitsSystemWindows = true
            addView(root)
        })
        if (Build.VERSION.SDK_INT >= 33) requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 1)
        // Made again by Android: the old shared config was shown before, do not ask for it again.
        if (savedInstanceState == null) handleShare(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleShare(intent)
    }

    override fun onResume() {
        super.onResume()
        onTop = this
        ui.post(refresher)
    }

    override fun onPause() {
        onTop = null
        ui.removeCallbacks(refresher)
        super.onPause()
    }

    private fun time(ms: Long) = if (ms == 0L) "never" else DateFormat.format("yyyy-MM-dd HH:mm:ss", Date(ms)).toString()

    private fun refresh() {
        val running = AgentService.instance != null
        startStop.text = if (running) "Stop" else "Start"
        val loaded = AgentService.currentConfig() ?: ConfigStore(this).load()
        val sb = StringBuilder()
        sb.append("Service: ").append(if (running) "running since ${time(AgentState.processStartMs)}" else "stopped").append('\n')
        val refused = RestartJob.refusedMs(this)
        if (!running && refused != 0L) {
            sb.append("Android refused to start the service again (last try: ${time(refused)}). ")
                .append("Turn battery optimisation off (setup checklist), or press Start.\n")
        }
        sb.append("Timer: ").append(AgentState.timerMode.ifEmpty { "-" }).append('\n')
        sb.append("Battery save mode: ").append(if (running) AgentState.batterySave else "-").append('\n')
        sb.append("Endpoint: ").append(if (loaded.config.exporter.endpoint.isEmpty()) "not set (data stays in the queue)" else Endpoints.safe(loaded.config.exporter.endpoint)).append('\n')
        sb.append("OpAMP: ").append(if (!loaded.config.opamp.on) "off" else if (running) AgentState.opampStatus else "on, not running").append('\n')
        sb.append("Shizuku: ").append(if (running) AgentState.shizuku else "-").append('\n')
        if (loaded.config.shellAccess != ShellAccess.SHIZUKU && AgentConfig.SHELL_COLLECTORS.any { loaded.config.collector(it).enabled }) sb.append("Root: ").append(AgentService.rootState()?.text ?: "-").append('\n')
        sb.append("Last export: ").append(time(AgentState.lastExportMs))
        if (AgentState.lastExportResult.isNotEmpty()) sb.append(" (").append(AgentState.lastExportResult).append(')')
        sb.append('\n')
        if (loaded.config.exporter.logsEndpoint.isNotEmpty()) {
            sb.append("Last log export: ").append(time(AgentState.lastLogExportMs))
            if (AgentState.lastLogExportResult.isNotEmpty()) sb.append(" (").append(AgentState.lastLogExportResult).append(')')
            sb.append('\n')
        }
        val files = AgentService.queueFiles()
        val bytes = AgentService.queueBytes()
        sb.append("Queue: ").append(if (files == null) "-" else "$files files, ${bytes!! / 1024} KiB").append('\n')
        sb.append("Last reading: ").append(time(AgentState.lastReadingMs)).append("\n\n")
        val effective = AgentService.effectiveConfig() ?: loaded.config
        for (name in AgentConfig.COLLECTORS) {
            val on = effective.collector(name)
            if (!on.enabled) {
                // Also without the values from before: one of them can be a position.
                sb.append(name).append(" (off)\n")
                continue
            }
            sb.append(name).append(" (every ${on.intervalSeconds} s)")
            val st = AgentState.collectors[name]
            if (st == null) {
                sb.append(": no reading yet\n")
                continue
            }
            sb.append(" at ").append(time(st.timeMs)).append('\n')
            st.error?.let { sb.append("  error: ").append(it).append('\n') }
            for (r in st.readings.filter { it.attributes.isEmpty() || it.value != 0.0 }) {
                sb.append("  ").append(r.def.name)
                if (r.attributes.isNotEmpty()) sb.append(r.attributes.values.joinToString(",", "{", "}"))
                sb.append(" = ").append(fmt(r.value))
                if (r.def.unit != "1") sb.append(' ').append(r.def.unit)
                sb.append('\n')
            }
        }
        status.text = sb.toString()
        updateText.text = UpdatePlan.text(loaded.config.selfUpdate, BuildConfig.VERSION_NAME, Updater.state(this), ::time)

        setupBox.removeAllViews()
        for (item in Setup.items(this, loaded.config)) {
            val mark = when (item.done) {
                true -> "[ok] "
                false -> "[ ! ] "
                null -> "[ ? ] "
            }
            setupBox.addView(TextView(this).apply { text = mark + item.title + "\n" + item.help })
            item.open?.let { open ->
                setupBox.addView(Button(this).apply {
                    text = "Open"
                    setOnClickListener {
                        if (item.permissions.isEmpty()) openScreen(open)
                        else {
                            afterNo = open
                            requestPermissions(item.permissions.toTypedArray(), PERMISSIONS)
                        }
                    }
                })
            }
        }
        val shellOn = AgentConfig.SHELL_COLLECTORS.any { loaded.config.collector(it).enabled }
        val access = loaded.config.shellAccess
        val rootState = AgentService.rootState()
        // Also without a collector: a server can turn one on later, and root must be easy to turn off.
        if (shellOn || access != ShellAccess.SHIZUKU) {
            setupBox.addView(Button(this).apply {
                text = "Shell access: ${access.key} (change)"
                setOnClickListener { chooseShellAccess() }
            })
        }
        if (shellOn && access != ShellAccess.SHIZUKU) {
            val ok = rootState == RootShell.State.READY
            setupBox.addView(TextView(this).apply {
                text = (if (ok) "[ok] " else "[ ! ] ") + "Root: " + (rootState?.text ?: "the service is stopped") +
                    "\nUsed by the shell collectors. If no question comes, allow this app in your root manager (Magisk, KernelSU, APatch)."
            })
            if (rootState != null && !ok && rootState != RootShell.State.ASKING) {
                setupBox.addView(Button(this).apply {
                    text = "Ask for root"
                    setOnClickListener { AgentService.askForRoot() }
                })
            }
        }
        if (shellOn && (access == ShellAccess.SHIZUKU || access == ShellAccess.AUTO && rootState != RootShell.State.READY)) {
            val st = ShizukuShell.state()
            val ok = st == ShizukuShell.State.READY
            setupBox.addView(TextView(this).apply {
                text = (if (ok) "[ok] " else "[ ! ] ") + "Shizuku: " + st.text +
                    "\nNeeded by the shell collectors. On a phone without root, start Shizuku again after each boot."
            })
            if (st == ShizukuShell.State.NO_PERMISSION) {
                setupBox.addView(Button(this).apply {
                    text = "Ask for Shizuku permission"
                    setOnClickListener {
                        try {
                            Shizuku.requestPermission(ShizukuShell.PERMISSION_REQUEST)
                        } catch (e: RuntimeException) {
                            Toast.makeText(this@MainActivity, "Shizuku: ${e.message}", Toast.LENGTH_LONG).show()
                        }
                    }
                })
            }
        }
        val c = StringBuilder()
        loaded.entries.forEach { c.append(ConfigLoader.display(it)).append('\n') }
        loaded.warnings.forEach { c.append("warning: ").append(it).append('\n') }
        configText.text = c.toString()
    }

    private fun fmt(v: Double) = if (v == Math.floor(v) && kotlin.math.abs(v) < 1e15) v.toLong().toString() else String.format(java.util.Locale.ROOT, "%.3f", v)

    private fun openScreen(screen: Intent) {
        try {
            startActivity(screen)
        } catch (e: ActivityNotFoundException) {
            Toast.makeText(this, "This phone has no such screen", Toast.LENGTH_LONG).show()
        }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode != PERMISSIONS) return
        val no = permissions.filterIndexed { i, _ -> grantResults.getOrNull(i) != PackageManager.PERMISSION_GRANTED }
        // Not given, and Android does not ask again: only the settings of the app are left. It says the same after
        // "approximate" in place of "precise", but then it asks once more: so not before the same answer comes twice.
        val final = no.isNotEmpty() && no.none { shouldShowRequestPermissionRationale(it) }
        if (final && (no.size == permissions.size || no == lastNo)) afterNo?.let(::openScreen)
        lastNo = no
        afterNo = null
    }

    private fun toggleService() {
        if (AgentService.instance != null) AgentService.stop(this) else AgentService.start(this)
        ui.postDelayed({ refresh() }, 500)
    }

    /** Works in every mode and on every network: the user asked for it. */
    private fun checkForUpdate() {
        checkUpdate.isEnabled = false
        update({ it.check() }) { release ->
            val newer = release.code > BuildConfig.VERSION_CODE
            val question = AlertDialog.Builder(this)
                .setTitle(if (newer) "Version ${release.version} is available" else "No newer version")
                .setMessage("This version: ${BuildConfig.VERSION_NAME}. Newest version: ${release.version}.")
                .setNegativeButton("Close", null)
            if (newer) {
                question.setPositiveButton("Install") { _, _ ->
                    checkUpdate.isEnabled = false
                    update({ it.install(release) }) {}
                }
                question.setNeutralButton("Release page") { _, _ -> openScreen(Intent(Intent.ACTION_VIEW, Uri.parse(release.page))) }
            }
            question.show()
        }
    }

    /** Runs [work] in the background, and then [done], or shows why it did not work. */
    private fun <T> update(work: (Updater) -> T, done: (T) -> Unit) {
        Thread({
            val result = runCatching { work(Updater(applicationContext)) }
            ui.post {
                if (isDestroyed) return@post
                checkUpdate.isEnabled = true
                refresh()
                result.onSuccess(done).onFailure {
                    AlertDialog.Builder(this).setTitle("No update").setMessage(it.message).setPositiveButton("OK", null).show()
                }
            }
        }, "agent-update").start()
    }

    private fun pickFile() {
        val i = Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("*/*")
        startActivityForResult(i, PICK)
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == PICK && resultCode == RESULT_OK) data?.data?.let { readUri(it)?.let(::askImport) }
    }

    private fun readUri(uri: Uri): String? = try {
        contentResolver.openInputStream(uri)?.use { s ->
            val bytes = s.readBytes()
            if (bytes.size > MAX_BYTES) throw ConfigException("file larger than ${MAX_BYTES / 1024} KiB")
            String(bytes, Charsets.UTF_8)
        }
    } catch (e: Exception) {
        Toast.makeText(this, "Could not read the file: ${e.message}", Toast.LENGTH_LONG).show()
        null
    }

    /** A config from another app (share sheet, QR scanner, file manager). */
    private fun handleShare(i: Intent?) {
        if (i == null) return
        val text = when (i.action) {
            Intent.ACTION_SEND -> i.getStringExtra(Intent.EXTRA_TEXT)
                ?: @Suppress("DEPRECATION") (i.getParcelableExtra<Uri>(Intent.EXTRA_STREAM))?.let { readUri(it) }
            Intent.ACTION_VIEW -> i.data?.let { readUri(it) }
            else -> null
        } ?: return
        setIntent(Intent(this, MainActivity::class.java))
        askImport(text)
    }

    /** Shows what the config sets, and asks before using it: it may come from somebody else. */
    private fun askImport(text: String) {
        val values = try {
            ConfigLoader.preview(text)
        } catch (e: ConfigException) {
            notImported(e)
            return
        }
        AlertDialog.Builder(this)
            .setTitle("Use this config?")
            .setMessage(if (values.length > 4000) values.take(4000) + "\n(cut here, the config sets more)" else values)
            .setPositiveButton("Import") { _, _ -> importText(text) }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun chooseShellAccess() {
        AlertDialog.Builder(this)
            .setTitle("How the shell collectors run")
            .setItems(ShellAccess.entries.map { "${it.key}: ${it.text}" }.toTypedArray()) { _, i ->
                val access = ShellAccess.entries[i]
                changeConfig("Shell access: ${access.key}") { it.setShellAccess(access) }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun importText(text: String) = changeConfig("Config imported") { it.import(text) }

    /** Changes the local config and uses it at once. */
    private fun changeConfig(done: String, change: (ConfigStore) -> LoadedConfig) {
        try {
            val loaded = change(ConfigStore(this))
            AgentService.reload()
            val w = if (loaded.warnings.isEmpty()) "" else "\n" + loaded.warnings.joinToString("\n")
            Toast.makeText(this, done + w, Toast.LENGTH_LONG).show()
        } catch (e: ConfigException) {
            notImported(e)
        } catch (e: java.io.IOException) {
            Toast.makeText(this, "Could not save: ${e.message}", Toast.LENGTH_LONG).show()
        }
        refresh()
    }

    private fun notImported(e: ConfigException) {
        AlertDialog.Builder(this).setTitle("Config not imported").setMessage(e.message).setPositiveButton("OK", null).show()
    }

    private fun confirmReset() {
        AlertDialog.Builder(this)
            .setTitle("Back to defaults?")
            .setMessage("The local config file is removed. The endpoint is then not set.")
            .setPositiveButton("Reset") { _, _ ->
                ConfigStore(this).reset()
                AgentService.reload()
                refresh()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    companion object {
        /** Not null while the user sees this screen. */
        @Volatile var onTop: MainActivity? = null
            private set

        private const val PICK = 2
        private const val PERMISSIONS = 3
        private const val MAX_BYTES = 64 * 1024
    }
}
