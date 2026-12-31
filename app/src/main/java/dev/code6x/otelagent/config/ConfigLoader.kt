package dev.code6x.otelagent.config

import dev.code6x.otelagent.collect.AppNetworkHistory
import dev.code6x.otelagent.collect.LocationCollector
import java.time.LocalDate
import java.time.format.DateTimeParseException
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

/** Where a config value came from. Later sources win. */
enum class Source(val label: String) {
    DEFAULT("default"),
    LOCAL_FILE("local file"),
    MANAGED("managed"),
    OPAMP("OpAMP"),
}

/** One value of the merged config, with its source. The path is the list of JSON keys. */
data class ConfigEntry(val path: List<String>, val value: Any, val source: Source) {
    val key: String get() = path.joinToString(" > ")
}

/** The config in use: the typed config, every value with its source, and warnings. */
data class LoadedConfig(
    val config: AgentConfig,
    val entries: List<ConfigEntry>,
    val warnings: List<String>,
)

/**
 * Reads config documents (JSON), merges them over the built-in defaults and builds the
 * typed [AgentConfig]. Each source (local file, managed configurations, OpAMP) is one layer
 * of the same document shape; see [Layers].
 */
object ConfigLoader {
    val DEFAULTS_JSON = """
        {
          "exporter": {
            "endpoint": "",
            "logs_endpoint": "",
            "protocol": "http/protobuf",
            "headers": {},
            "timeout": 10,
            "compression": "none"
          },
          "resource": {
            "device.id": "",
            "attributes": {}
          },
          "collectors": {
            "battery": {"enabled": true, "interval": 60, "current_unit": "auto"},
            "power": {"enabled": true, "interval": 60},
            "boot": {"enabled": true, "interval": 60},
            "network": {"enabled": true, "interval": 60},
            "app_network": {"enabled": false, "interval": 3600, "backfill_start": ""},
            "device": {"enabled": true, "interval": 60},
            "thermal": {"enabled": true, "interval": 60},
            "location": {"enabled": false, "interval": 60, "mode": "passive", "max_age": 900, "move_max_age": 0, "min_distance": 0, "precision": "approximate"},
            "environment": {"enabled": false, "interval": 60},
            "motion": {"enabled": false, "interval": 60},
            "apps": {"enabled": false, "interval": 60, "packages": ""},
            "boot_reason": {"enabled": false, "interval": 60},
            "batterystats": {"enabled": false, "interval": 60},
            "thermal_sensors": {"enabled": false, "interval": 60},
            "app_exits": {"enabled": false, "interval": 60, "packages": ""},
            "app_usage": {"enabled": false, "interval": 60, "packages": ""},
            "app_battery": {"enabled": false, "interval": 900, "packages": ""},
            "battery_capacity": {"enabled": false, "interval": 3600},
            "storage_health": {"enabled": false, "interval": 3600},
            "thermal_zones": {"enabled": false, "interval": 60},
            "charger": {"enabled": false, "interval": 60}
          },
          "shell": {
            "access": "shizuku"
          },
          "buffer": {
            "max_bytes": 20971520,
            "max_age": 604800
          },
          "wake_policy": "when_charging",
          "battery_save": {
            "policy": "auto",
            "level": 20,
            "interval": 900,
            "wake_policy": "never"
          },
          "opamp": {
            "enabled": true,
            "endpoint": "",
            "poll_interval": 30
          },
          "self_update": {
            "mode": "off",
            "interval": 86400,
            "metered": false
          }
        }
    """.trimIndent()

    private val HEADERS = listOf("exporter", "headers")
    private val OPAMP_HEADERS = listOf("opamp", "headers")
    private val HEADER_MAPS = listOf(HEADERS, OPAMP_HEADERS)
    private val ATTRIBUTES = listOf("resource", "attributes")
    private val LOCATION = listOf("collectors", LocationCollector.NAME)

    /** Objects whose keys are free (any name, text values). */
    private val FREE_MAPS = setOf(HEADERS, OPAMP_HEADERS, ATTRIBUTES)

    private val EXPORTER_ENDPOINTS = listOf(listOf("exporter", "endpoint"), listOf("exporter", "logs_endpoint"))
    private val OPAMP_ENDPOINTS = listOf(listOf("opamp", "endpoint"))
    private val ENDPOINTS = EXPORTER_ENDPOINTS + OPAMP_ENDPOINTS

    private val defaultsLayer: Map<List<String>, Any> by lazy { flatten(DEFAULTS_JSON) }

    const val MIN_INTERVAL = 10
    const val MAX_INTERVAL = 86400

    private val PACKAGE_NAME = Regex("[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z][A-Za-z0-9_]*)+")

    private fun printableAscii(s: String) = s.all { it in ' '..'~' }

    /** A character of an HTTP header name (a "token"). */
    private fun tokenChar(c: Char) = c in 'a'..'z' || c in 'A'..'Z' || c in '0'..'9' || c in "!#$%&'*+-.^_`|~"

    /** Android reads these as settings of the connection, and throws on another value. */
    private val ANDROID_HEADERS = setOf("x-android-protocols", "x-android-transports")

    /** The connection to the OpAMP server sets these itself. */
    private val CONNECTION_HEADERS = setOf("connection", "content-encoding", "content-length", "content-type", "transfer-encoding", "upgrade")

    /** Without the text of the parser: on Android it holds the whole input, so also the header values. */
    const val BAD_JSON = "not valid JSON (it must be one object in { })"

    /** Turns one JSON document into leaf values by path. Throws [ConfigException]. */
    fun flatten(json: String): Map<List<String>, Any> {
        val out = LinkedHashMap<List<String>, Any>()
        parsing { walk(JSONObject(json), emptyList(), out) }
        return out
    }

    /** Android's JSON parser has no nesting limit: a document nested thousands deep overflows the stack. */
    internal fun <T> parsing(block: () -> T): T = try {
        block()
    } catch (_: JSONException) {
        throw ConfigException(BAD_JSON)
    } catch (_: StackOverflowError) {
        throw ConfigException(BAD_JSON)
    }

    /**
     * The key for a message. Under headers only the good start of the header name: somebody may
     * have put "Name: value" there, or a value as a key.
     */
    private fun label(p: List<String>): String {
        val map = HEADER_MAPS.firstOrNull { p.size > it.size && p.subList(0, it.size) == it }
        if (map == null || isHeader(p) && p.last().all(::tokenChar)) return p.joinToString(" > ")
        return "${map.joinToString(" > ")} > ${p[map.size].takeWhile(::tokenChar)}..."
    }

    private fun walk(obj: JSONObject, path: List<String>, out: MutableMap<List<String>, Any>) {
        for (k in obj.keys()) {
            val p = path + k
            when (val v = obj.get(k)) {
                is JSONObject -> walk(v, p, out)
                is JSONArray -> throw ConfigException("${label(p)}: a list is not allowed here")
                JSONObject.NULL -> {}
                else -> out[p] = v
            }
        }
    }

    /** Merges the layers over the defaults (later layers win) and builds the config. */
    fun load(layers: List<Pair<Source, String>>): LoadedConfig {
        val merged = LinkedHashMap<List<String>, ConfigEntry>()
        defaultsLayer.forEach { (p, v) -> merged[p] = ConfigEntry(p, v, Source.DEFAULT) }
        val warnings = mutableListOf<String>()
        // Headers belong to the servers they were set for: the ones in use when a layer set them,
        // or, when no endpoint was set yet, the first ones that a later layer sets.
        val owners = listOf(HeaderOwner(HEADERS, EXPORTER_ENDPOINTS), HeaderOwner(OPAMP_HEADERS, OPAMP_ENDPOINTS))
        for ((source, json) in layers) {
            val layer = LinkedHashMap<List<String>, ConfigEntry>()
            for ((p, v) in flatten(json)) {
                if (source == Source.OPAMP && p[0] == "opamp") {
                    // The server must not move or turn off its own connection.
                    warnings += "${label(p)} (${source.label}): not allowed from OpAMP, not used"
                    continue
                }
                if (source != Source.LOCAL_FILE && p[0] == "shell") {
                    // Root is for the user of the phone to give, not for a server or an admin.
                    warnings += "${p.joinToString(" > ")} (${source.label}): only the local config can set it, not used"
                    continue
                }
                if (source != Source.LOCAL_FILE && locationOnly(p, v)) {
                    // The same for the place of the phone. Others may turn it off, and set the interval.
                    warnings += "${p.joinToString(" > ")} (${source.label}): only the local config can turn on or change the location, not used"
                    continue
                }
                if (!known(p)) {
                    warnings += "${label(p)} (${source.label}): unknown key, not used"
                    continue
                }
                layer[p] = ConfigEntry(p, v, source)
            }
            for (o in owners) {
                val now = o.serversOf(merged + layer)
                val old = merged.keys.filter { isHeader(it, o.headers) }
                if (o.servers.isNotEmpty() && !o.servers.containsAll(now) && old.isNotEmpty()) {
                    merged.keys.removeAll(old.toSet())
                    warnings += "${o.headers.joinToString(" > ")} (${source.label}): this layer sets an endpoint or a Host header of another server, " +
                        "so headers from the layers under it are not used: ${old.joinToString { it.last() }}"
                }
            }
            merged += layer
            // After the change, so a header that was removed does not count.
            for (o in owners) o.serversOf(merged).let { if (it.isNotEmpty()) o.servers = it }
        }
        val config = build(merged.mapValues { it.value.value })
        for (name in AgentConfig.PACKAGE_COLLECTORS) {
            if (config.collector(name).enabled && config.packages(name).isEmpty()) {
                warnings += "collectors > $name: on, but collectors > $name > packages is empty, so it sends nothing"
            }
        }
        return LoadedConfig(config, merged.values.toList(), warnings)
    }

    private fun isHeader(p: List<String>, map: List<String>) = p.size == map.size + 1 && p.subList(0, map.size) == map

    private fun isHeader(p: List<String>) = HEADER_MAPS.any { isHeader(p, it) }

    /** The [headers] of the exporter or of OpAMP, and the [servers] of its [endpoints] in the layers read before. */
    private class HeaderOwner(val headers: List<String>, val endpoints: List<List<String>>) {
        var servers = emptySet<String>()

        /** Empty when no endpoint is set. A Host header is part of it: a proxy can choose the server by it. */
        fun serversOf(m: Map<List<String>, ConfigEntry>): Set<String> {
            val urls = endpoints.map { (m[it]?.value as? String).orEmpty().trim() }.filter { it.isNotEmpty() }
            if (urls.isEmpty()) return emptySet()
            val hosts = m.filterKeys { isHeader(it, headers) && it.last().equals("Host", ignoreCase = true) }.values
            return (urls.map { Endpoints.server(it) } + hosts.map { "Host ${it.value}" }).toSet()
        }
    }

    /** True for a value of the collector `location` that only the local config can set. */
    private fun locationOnly(p: List<String>, value: Any): Boolean =
        p.size > 2 && p.subList(0, 2) == LOCATION && p[2] != "interval" && !(p[2] == "enabled" && value == false)

    private fun known(p: List<String>): Boolean {
        if (FREE_MAPS.any { p.size == it.size + 1 && p.subList(0, it.size) == it }) return true
        if (p.size == 3 && p[0] == "collectors") {
            return (p[1] in AgentConfig.COLLECTORS && p[2] in setOf("enabled", "interval")) || p in defaultsLayer.keys
        }
        return p in defaultsLayer.keys
    }

    private fun build(m: Map<List<String>, Any>): AgentConfig {
        fun name(p: List<String>) = label(p)
        fun str(vararg p: String): String = when (val v = m[p.toList()]) {
            is String -> v.trim()
            null -> ""
            else -> throw ConfigException("${name(p.toList())}: must be text")
        }
        fun long(vararg p: String, min: Long, max: Long): Long {
            val v = m[p.toList()]
            val n = (v as? Number) ?: throw ConfigException("${name(p.toList())}: must be a number")
            if (n.toDouble() != Math.floor(n.toDouble())) throw ConfigException("${name(p.toList())}: must be a whole number")
            val l = n.toLong()
            if (l < min || l > max) throw ConfigException("${name(p.toList())}: must be from $min to $max")
            return l
        }
        fun bool(vararg p: String): Boolean =
            m[p.toList()] as? Boolean ?: throw ConfigException("${name(p.toList())}: must be true or false")
        fun freeMap(prefix: List<String>): Map<String, String> {
            val out = LinkedHashMap<String, String>()
            for ((p, v) in m) {
                if (p.size == prefix.size + 1 && p.subList(0, prefix.size) == prefix) {
                    out[p.last()] = v as? String ?: throw ConfigException("${name(p)}: must be text")
                }
            }
            return out
        }

        val endpoint = str("exporter", "endpoint")
        val logsEndpoint = str("exporter", "logs_endpoint")
        for ((key, url) in listOf("endpoint" to endpoint, "logs_endpoint" to logsEndpoint)) {
            if (url.isNotEmpty() && !url.startsWith("http://") && !url.startsWith("https://")) {
                throw ConfigException("exporter > $key: must start with http:// or https://")
            }
            // Refused here, as the sender would fail with an error that holds the URL.
            if (url.isNotEmpty() && Endpoints.parse(url) == null) throw ConfigException("exporter > $key: not a valid URL")
        }
        // HttpURLConnection throws on a bad header, and its message can hold the value.
        // One line break at the end is normal for a token read from a file: Android removes it, so do we.
        fun headers(map: List<String>): Map<String, String> {
            val out = freeMap(map).mapValues { it.value.removeSuffix("\n").removeSuffix("\r") }
            for ((k, v) in out) {
                if (k.isEmpty() || !k.all(::tokenChar) || k.lowercase() in ANDROID_HEADERS) {
                    throw ConfigException("${name(map + k)}: not a valid HTTP header name, or reserved by Android")
                }
                if (v.any { it < ' ' && it != '\t' || it == '\u007f' }) {
                    throw ConfigException("${name(map + k)}: the value must not have control characters (it is not shown here)")
                }
            }
            return out
        }
        val headers = headers(HEADERS)
        val opampHeaders = headers(OPAMP_HEADERS)
        for ((k, v) in opampHeaders) {
            if (k.lowercase().let { it in CONNECTION_HEADERS || it.startsWith("sec-websocket-") }) {
                throw ConfigException("${name(OPAMP_HEADERS + k)}: the connection sets this header itself")
            }
            // OkHttp throws on another character, and its message can hold the value.
            if (v.any { it > '~' }) throw ConfigException("${name(OPAMP_HEADERS + k)}: the value must be ASCII (it is not shown here)")
        }
        // The OpenTelemetry SDK throws on any other name, and the service would not start.
        val attributes = freeMap(ATTRIBUTES)
        attributes.keys.firstOrNull { it.length !in 1..255 || !printableAscii(it) }?.let {
            throw ConfigException("${name(ATTRIBUTES)} > $it: the name must be 1 to 255 printable ASCII characters")
        }
        val protocol = str("exporter", "protocol")
        if (protocol != "http/protobuf") throw ConfigException("exporter > protocol: only http/protobuf is supported")
        val compression = Compression.parse(str("exporter", "compression"))
            ?: throw ConfigException("exporter > compression: must be one of ${Compression.entries.joinToString { it.key }}")
        fun wake(vararg p: String): WakePolicy = WakePolicy.parse(str(*p))
            ?: throw ConfigException("${name(p.toList())}: must be one of ${WakePolicy.entries.joinToString { it.key }}")
        val savePolicy = SavePolicy.parse(str("battery_save", "policy"))
            ?: throw ConfigException("battery_save > policy: must be one of ${SavePolicy.entries.joinToString { it.key }}")
        val shellAccess = ShellAccess.parse(str("shell", "access"))
            ?: throw ConfigException("shell > access: must be one of ${ShellAccess.entries.joinToString { it.key }}")
        val unit = CurrentUnit.parse(str("collectors", "battery", "current_unit"))
            ?: throw ConfigException("collectors > battery > current_unit: must be one of ${CurrentUnit.entries.joinToString { it.key }}")
        val locationMode = LocationMode.parse(str("collectors", LocationCollector.NAME, "mode"))
            ?: throw ConfigException("collectors > location > mode: must be one of ${LocationMode.entries.joinToString { it.key }}")
        val precise = when (str("collectors", LocationCollector.NAME, "precision")) {
            "approximate" -> false
            "precise" -> true
            else -> throw ConfigException("collectors > location > precision: must be one of approximate, precise")
        }
        val updateMode = UpdateMode.parse(str("self_update", "mode"))
            ?: throw ConfigException("self_update > mode: must be one of ${UpdateMode.entries.joinToString { it.key }}")
        val moveMaxAge = long("collectors", LocationCollector.NAME, "move_max_age", min = 0, max = MAX_INTERVAL.toLong()).toInt()
        // A request can take a minute: a shorter time would leave no pause between two of them.
        if (moveMaxAge in 1 until 60) throw ConfigException("collectors > location > move_max_age: must be 0 (off) or 60 to $MAX_INTERVAL")
        fun packages(collector: String): List<String> {
            val all = str("collectors", collector, "packages").split(',').map { it.trim() }.filter { it.isNotEmpty() }
            all.firstOrNull { !PACKAGE_NAME.matches(it) }?.let {
                throw ConfigException("collectors > $collector > packages: \"$it\" is not a package name")
            }
            return all
        }
        val opampEndpoint = str("opamp", "endpoint")
        if (opampEndpoint.isNotEmpty() && listOf("ws://", "wss://", "http://", "https://").none { opampEndpoint.startsWith(it) }) {
            throw ConfigException("opamp > endpoint: must start with ws://, wss://, http:// or https://")
        }
        if (opampEndpoint.isNotEmpty() && Endpoints.parse(opampEndpoint) == null) throw ConfigException("opamp > endpoint: not a valid URL")
        val backfill = str("collectors", AppNetworkHistory.NAME, "backfill_start")
        val backfillStart = if (backfill.isEmpty()) null else {
            try {
                LocalDate.parse(backfill).also {
                    if (it.year !in 1970..9999 || backfill.length != 10) {
                        throw ConfigException("collectors > app_network > backfill_start: must be a date in YYYY-MM-DD format")
                    }
                }
            } catch (_: DateTimeParseException) {
                throw ConfigException("collectors > app_network > backfill_start: must be a date in YYYY-MM-DD format")
            }
        }
        val collectors = AgentConfig.COLLECTORS.associateWith { c ->
            CollectorConfig(
                enabled = bool("collectors", c, "enabled"),
                intervalSeconds = long("collectors", c, "interval", min = MIN_INTERVAL.toLong(), max = MAX_INTERVAL.toLong()).toInt(),
            )
        }
        return AgentConfig(
            exporter = ExporterConfig(
                endpoint = endpoint,
                logsEndpoint = logsEndpoint,
                protocol = protocol,
                headers = headers,
                timeoutSeconds = long("exporter", "timeout", min = 1, max = 300).toInt(),
                compression = compression,
            ),
            deviceId = str("resource", "device.id"),
            attributes = attributes,
            collectors = collectors,
            buffer = BufferConfig(
                maxBytes = long("buffer", "max_bytes", min = 64L * 1024, max = 1024L * 1024 * 1024),
                maxAgeSeconds = long("buffer", "max_age", min = 60, max = 90L * 86400),
            ),
            wakePolicy = wake("wake_policy"),
            batterySave = BatterySaveConfig(
                policy = savePolicy,
                level = long("battery_save", "level", min = 0, max = 99).toInt(),
                intervalSeconds = long("battery_save", "interval", min = MIN_INTERVAL.toLong(), max = MAX_INTERVAL.toLong()).toInt(),
                wakePolicy = wake("battery_save", "wake_policy"),
            ),
            batteryCurrentUnit = unit,
            packages = AgentConfig.PACKAGE_COLLECTORS.associateWith { packages(it) },
            appNetworkBackfillStart = backfillStart,
            shellAccess = shellAccess,
            location = LocationConfig(
                mode = locationMode,
                maxAgeSeconds = long("collectors", LocationCollector.NAME, "max_age", min = MIN_INTERVAL.toLong(), max = MAX_INTERVAL.toLong()).toInt(),
                moveMaxAgeSeconds = moveMaxAge,
                minDistanceMetres = long("collectors", LocationCollector.NAME, "min_distance", min = 0, max = 100_000).toInt(),
                precise = precise,
            ),
            opamp = OpampConfig(
                enabled = bool("opamp", "enabled"),
                endpoint = opampEndpoint,
                headers = opampHeaders,
                pollIntervalSeconds = long("opamp", "poll_interval", min = 30, max = MAX_INTERVAL.toLong()).toInt(),
            ),
            selfUpdate = SelfUpdateConfig(
                mode = updateMode,
                intervalSeconds = long("self_update", "interval", min = 3600, max = 7L * 86400).toInt(),
                metered = bool("self_update", "metered"),
            ),
        )
    }

    /** The value to show: header values are hidden, as they often hold a token, and so are the secrets of a URL. */
    private fun shown(e: ConfigEntry): Any = when {
        isHeader(e.path) -> "(hidden)"
        e.path in ENDPOINTS -> Endpoints.safe(e.value.toString())
        else -> e.value
    }

    /** The config in use as one JSON document (for OpAMP), without secrets. */
    fun effectiveJson(entries: List<ConfigEntry>): String {
        val root = JSONObject()
        for (e in entries) {
            var o = root
            for (k in e.path.dropLast(1)) o = o.optJSONObject(k) ?: JSONObject().also { o.put(k, it) }
            o.put(e.path.last(), shown(e))
        }
        return root.toString()
    }

    private val LINE_BREAKS = Regex("[\\r\\n\\u000B\\u000C\\u0085\\u2028\\u2029]+")

    /** Text for the screen, without secrets. */
    fun display(entry: ConfigEntry): String {
        val value = shown(entry)
        // One line for each value: a line break in a value must not look like the next value.
        val text = if (value is String && !isHeader(entry.path)) "\"${value.trim().replace(LINE_BREAKS, " ")}\"" else value
        return "${entry.key} = $text  [${entry.source.label}]"
    }

    /**
     * The values one document sets, as [display] shows them, for the question before an import. Throws [ConfigException].
     * Another app can send the document, so root and the location come first, in our own words: no text in the document can hide them.
     */
    fun preview(json: String): String {
        val l = load(listOf(Source.LOCAL_FILE to json))
        val root = if (l.config.shellAccess == ShellAccess.SHIZUKU) null else "ROOT: with this config the app asks for root and uses it."
        val location = if (l.config.collector(LocationCollector.NAME).enabled) "LOCATION: with this config the app reads and sends where the phone is." else null
        val lines = l.entries.filter { it.source == Source.LOCAL_FILE }.map { display(it) }
        return (listOfNotNull(root, location) + lines.ifEmpty { listOf("This config sets no value.") } +
            l.warnings.map { "warning: ${it.replace(LINE_BREAKS, " ")}" }).joinToString("\n")
    }
}
