package dev.code6x.otelagent

import dev.code6x.otelagent.config.AgentConfig
import dev.code6x.otelagent.config.BatterySaveConfig
import dev.code6x.otelagent.config.ConfigException
import dev.code6x.otelagent.config.ConfigLoader
import dev.code6x.otelagent.config.CurrentUnit
import dev.code6x.otelagent.config.SavePolicy
import dev.code6x.otelagent.config.SelfUpdateConfig
import dev.code6x.otelagent.config.ShellAccess
import dev.code6x.otelagent.config.Source
import dev.code6x.otelagent.config.Compression
import dev.code6x.otelagent.config.UpdateMode
import dev.code6x.otelagent.config.WakePolicy
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.time.LocalDate

class ConfigLoaderTest {
    private fun local(json: String) = ConfigLoader.load(listOf(Source.LOCAL_FILE to json))

    private fun assertRejected(json: String, part: String) {
        try {
            local(json)
            fail("not rejected: $json")
        } catch (e: ConfigException) {
            assertTrue("message '${e.message}' has '$part'", e.message!!.contains(part))
        }
    }

    @Test fun defaults() {
        val c = ConfigLoader.load(emptyList()).config
        assertEquals(WakePolicy.WHEN_CHARGING, c.wakePolicy)
        assertEquals(BatterySaveConfig(SavePolicy.AUTO, 20, 900, WakePolicy.NEVER), c.batterySave)
        assertEquals("", c.exporter.endpoint)
        assertEquals("http/protobuf", c.exporter.protocol)
        assertEquals(10, c.exporter.timeoutSeconds)
        assertEquals(
            listOf("battery", "power", "boot", "network", "device", "thermal", "app_network", "location", "environment", "motion", "apps", "boot_reason", "batterystats", "thermal_sensors", "app_exits", "app_usage", "app_battery", "battery_capacity",
                "storage_health", "thermal_zones", "charger"),
            c.collectors.keys.toList(),
        )
        c.collectors.forEach { (name, it) ->
            assertEquals(name, name in listOf("battery", "power", "boot", "network", "device", "thermal"), it.enabled)
            assertEquals(name, when (name) { "app_network", "battery_capacity", "storage_health" -> 3600; "app_battery" -> 900; else -> 60 }, it.intervalSeconds)
        }
        assertNull(c.appNetworkBackfillStart)
        AgentConfig.PACKAGE_COLLECTORS.forEach { assertTrue(it, c.packages(it).isEmpty()) }
        assertEquals(20L * 1024 * 1024, c.buffer.maxBytes)
        assertEquals(7L * 86400, c.buffer.maxAgeSeconds)
        assertTrue(c.attributes.isEmpty())
        assertEquals(CurrentUnit.AUTO, c.batteryCurrentUnit)
    }

    @Test fun appNetworkConfigAcceptsAnOptionalUtcDate() {
        val c = local(
            """{"collectors":{"app_network":{"enabled":true,"interval":1800,"backfill_start":"2026-02-01"}}}""",
        ).config
        assertTrue(c.collector("app_network").enabled)
        assertEquals(1800, c.collector("app_network").intervalSeconds)
        assertEquals(LocalDate.of(2026, 2, 1), c.appNetworkBackfillStart)
        for (invalid in listOf("2026-02-29", "2026-2-1", "1969-12-31")) {
            assertRejected("""{"collectors":{"app_network":{"backfill_start":"$invalid"}}}""", "backfill_start")
        }
    }

    @Test fun batteryCurrentUnitValues() {
        fun unit(v: String) = local("""{"collectors": {"battery": {"current_unit": "$v"}}}""").config.batteryCurrentUnit
        assertEquals(CurrentUnit.AUTO, unit("auto"))
        assertEquals(CurrentUnit.MICRO_A, unit("uA"))
        assertEquals(CurrentUnit.MILLI_A, unit("mA"))
        assertTrue(local("""{"collectors": {"battery": {"current_unit": "mA"}}}""").warnings.isEmpty())
        assertRejected("""{"collectors": {"battery": {"current_unit": "MA"}}}""", "current_unit")
        assertRejected("""{"collectors": {"battery": {"current_unit": 1000}}}""", "current_unit")
        // Only the battery collector has this key.
        assertEquals(1, local("""{"collectors": {"power": {"current_unit": "mA"}}}""").warnings.size)
    }

    @Test fun localFileOverridesDefaultsAndKeepsSources() {
        val l = local(
            """
            {"exporter": {"endpoint": "https://otlp.example.com/v1/metrics", "headers": {"Authorization": "Bearer x"}},
             "resource": {"device.id": "phone-1", "attributes": {"location": "lobby"}},
             "collectors": {"thermal": {"enabled": false}, "battery": {"interval": 30}},
             "wake_policy": "always"}
            """,
        )
        val c = l.config
        assertEquals("https://otlp.example.com/v1/metrics", c.exporter.endpoint)
        assertEquals(mapOf("Authorization" to "Bearer x"), c.exporter.headers)
        assertEquals("phone-1", c.deviceId)
        assertEquals(mapOf("location" to "lobby"), c.attributes)
        assertFalse(c.collector("thermal").enabled)
        assertEquals(60, c.collector("thermal").intervalSeconds)
        assertEquals(30, c.collector("battery").intervalSeconds)
        assertTrue(c.collector("battery").enabled)
        assertEquals(WakePolicy.ALWAYS, c.wakePolicy)

        fun source(vararg p: String) = l.entries.first { it.path == p.toList() }.source
        assertEquals(Source.LOCAL_FILE, source("exporter", "endpoint"))
        assertEquals(Source.DEFAULT, source("exporter", "timeout"))
        assertEquals(Source.LOCAL_FILE, source("collectors", "battery", "interval"))
        assertEquals(Source.DEFAULT, source("collectors", "battery", "enabled"))
        assertEquals(Source.LOCAL_FILE, source("resource", "device.id"))
        assertTrue(l.warnings.isEmpty())
    }

    @Test fun wakePolicyValues() {
        assertEquals(WakePolicy.NEVER, local("""{"wake_policy": "never"}""").config.wakePolicy)
        assertEquals(WakePolicy.WHEN_CHARGING, local("""{"wake_policy": "when_charging"}""").config.wakePolicy)
        assertEquals(WakePolicy.ALWAYS, local("""{"wake_policy": "always"}""").config.wakePolicy)
        assertRejected("""{"wake_policy": "sometimes"}""", "wake_policy")
    }

    @Test fun selfUpdateValues() {
        fun update(json: String) = local("""{"self_update": $json}""").also { assertTrue(it.warnings.isEmpty()) }.config.selfUpdate
        assertEquals(SelfUpdateConfig(UpdateMode.OFF, 86400, false), update("{}"))
        assertEquals(SelfUpdateConfig(UpdateMode.NOTIFY, 3600, true), update("""{"mode": "notify", "interval": 3600, "metered": true}"""))
        assertEquals(SelfUpdateConfig(UpdateMode.INSTALL, 604800, false), update("""{"mode": "install", "interval": 604800}"""))
        for ((json, message) in listOf(
            """{"mode": "on"}""" to "self_update > mode: must be one of off, notify, install",
            """{"mode": true}""" to "self_update > mode: must be text",
            """{"interval": 3599}""" to "self_update > interval: must be from 3600 to 604800",
            """{"interval": 604801}""" to "self_update > interval: must be from 3600 to 604800",
            """{"metered": "yes"}""" to "self_update > metered: must be true or false",
        )) {
            assertRejected("""{"self_update": $json}""", message)
        }
    }

    @Test fun batterySaveValues() {
        fun save(json: String) = local("""{"battery_save": $json}""").also { assertTrue(it.warnings.isEmpty()) }.config.batterySave
        assertEquals(
            BatterySaveConfig(SavePolicy.ALWAYS, 0, 10, WakePolicy.ALWAYS),
            save("""{"policy": "always", "level": 0, "interval": 10, "wake_policy": "always"}"""),
        )
        assertEquals(
            BatterySaveConfig(SavePolicy.NEVER, 99, 86400, WakePolicy.WHEN_CHARGING),
            save("""{"policy": "never", "level": 99, "interval": 86400, "wake_policy": "when_charging"}"""),
        )
        // A key that is not set keeps its default.
        assertEquals(BatterySaveConfig(SavePolicy.AUTO, 30, 900, WakePolicy.NEVER), save("""{"level": 30}"""))
        for ((json, message) in listOf(
            """{"policy": "on"}""" to "battery_save > policy: must be one of auto, never, always",
            """{"level": -1}""" to "battery_save > level: must be from 0 to 99",
            """{"level": 100}""" to "battery_save > level: must be from 0 to 99",
            """{"level": "20"}""" to "battery_save > level: must be a number",
            """{"interval": 9}""" to "battery_save > interval: must be from 10 to 86400",
            """{"interval": 86401}""" to "battery_save > interval: must be from 10 to 86400",
            """{"wake_policy": "auto"}""" to "battery_save > wake_policy: must be one of never, when_charging, always",
        )) {
            assertRejected("""{"battery_save": $json}""", message)
        }
    }

    @Test fun opampPollInterval() {
        fun poll(json: String) = local("""{"opamp": $json}""").also { assertTrue(it.warnings.isEmpty()) }.config.opamp.pollIntervalSeconds
        assertEquals(30, poll("{}"))
        assertEquals(30, poll("""{"poll_interval": 30}"""))
        assertEquals(86400, poll("""{"poll_interval": 86400}"""))
        for ((value, message) in listOf(
            "29" to "must be from 30 to 86400",
            "0" to "must be from 30 to 86400",
            "86401" to "must be from 30 to 86400",
            "60.5" to "must be a whole number",
            "\"60\"" to "must be a number",
        )) {
            assertRejected("""{"opamp": {"poll_interval": $value}}""", "opamp > poll_interval: $message")
        }
    }

    /** In battery save mode the export comes first; without exports only a poll can bring a new config. */
    @Test fun opampPollSeconds() {
        fun poll(json: String, saving: Boolean) = local(json).config.opampPollSeconds(saving)
        val on = """"exporter": {"endpoint": "https://collector.example/v1/metrics"}, "opamp": {"poll_interval": 600}"""
        assertEquals(600, poll("{$on}", saving = false))
        assertEquals(86400, poll("{$on}", saving = true))
        val off = AgentConfig.COLLECTORS.joinToString { """"$it": {"enabled": false}""" }
        for (saving in listOf(true, false)) {
            assertEquals(600, poll("""{"opamp": {"poll_interval": 600}}""", saving))
            assertEquals(600, poll("""{$on, "collectors": {$off}}""", saving))
            assertEquals(900, poll("""{"opamp": {"poll_interval": 901}}""", saving))
            assertEquals(900, poll("""{${on.replace("600", "86400")}, "collectors": {$off}}""", saving))
        }
        assertEquals(86400, poll("{${on.replace("600", "86400")}}", saving = false))
    }

    @Test fun opampPingsOnlyOnAWebSocketAndOnTheCharger() {
        fun ping(url: String, charging: Boolean) = local("""{"opamp": {"endpoint": "$url"}}""").config.opamp.pingSeconds(charging)
        for (url in listOf("ws://opamp.example/", "wss://opamp.example/")) {
            assertEquals(20, ping(url, charging = true))
            assertEquals(0, ping(url, charging = false))
        }
        for (url in listOf("http://opamp.example/", "https://opamp.example/")) assertEquals(0, ping(url, charging = true))
    }

    @Test fun compressionValues() {
        assertEquals(Compression.NONE, local("{}").config.exporter.compression)
        assertEquals(Compression.NONE, local("""{"exporter": {"compression": "none"}}""").config.exporter.compression)
        assertEquals(Compression.GZIP, local("""{"exporter": {"compression": "gzip"}}""").config.exporter.compression)
        for (bad in listOf("\"zstd\"", "\"GZIP\"", "\"\"")) {
            assertRejected("""{"exporter": {"compression": $bad}}""", "exporter > compression: must be one of none, gzip")
        }
        assertRejected("""{"exporter": {"compression": true}}""", "exporter > compression: must be text")
    }

    @Test fun wakePolicyWakes() {
        assertFalse(WakePolicy.NEVER.wakes(true))
        assertFalse(WakePolicy.NEVER.wakes(false))
        assertTrue(WakePolicy.WHEN_CHARGING.wakes(true))
        assertFalse(WakePolicy.WHEN_CHARGING.wakes(false))
        assertTrue(WakePolicy.ALWAYS.wakes(true))
        assertTrue(WakePolicy.ALWAYS.wakes(false))
    }

    @Test fun unknownKeysAreWarnedNotUsed() {
        val l = local("""{"colectors": {"battery": {"enabled": false}}, "collectors": {"gps": {"enabled": true}}}""")
        assertEquals(2, l.warnings.size)
        assertTrue(l.config.collector("battery").enabled)
    }

    @Test fun appPackages() {
        val c = local("""{"collectors": {"apps": {"enabled": true, "packages": " com.example.a, org.example.b_2 ,"}}}""").config
        assertEquals(listOf("com.example.a", "org.example.b_2"), c.packages("apps"))
        assertTrue(c.collector("apps").enabled)
        assertRejected("""{"collectors": {"apps": {"packages": "com.example.a; rm -rf /"}}}""", "not a package name")
        assertRejected("""{"collectors": {"apps": {"packages": "nodot"}}}""", "not a package name")
        assertTrue(local("""{"collectors": {"apps": {"enabled": true}}}""").warnings.any { it.contains("packages is empty") })
        assertTrue(local("""{"collectors": {"apps": {"enabled": false}}}""").warnings.isEmpty())
    }

    @Test fun eachPackageCollectorHasItsOwnList() {
        for (name in AgentConfig.PACKAGE_COLLECTORS) {
            val c = local("""{"collectors": {"$name": {"enabled": true, "packages": "com.example.a, com.example.b"}}}""").config
            for (n in AgentConfig.PACKAGE_COLLECTORS) {
                assertEquals(n, if (n == name) listOf("com.example.a", "com.example.b") else emptyList<String>(), c.packages(n))
            }
            assertRejected("""{"collectors": {"$name": {"packages": "nodot"}}}""", "$name > packages")
            assertTrue(local("""{"collectors": {"$name": {"enabled": true}}}""").warnings.any { it.contains("$name > packages is empty") })
        }
    }

    @Test fun shellAccessValues() {
        assertEquals(ShellAccess.SHIZUKU, local("{}").config.shellAccess)
        for (a in ShellAccess.entries) assertEquals(a, local("""{"shell": {"access": "${a.key}"}}""").config.shellAccess)
        for (bad in listOf("su", "Root", "")) assertRejected("""{"shell": {"access": "$bad"}}""", "shell > access: must be one of shizuku, root, auto")
        assertRejected("""{"shell": {"access": true}}""", "must be text")
    }

    @Test fun badValuesAreRejected() {
        assertRejected("not json", "not valid JSON")
        assertRejected("""{"collectors": {"battery": {"interval": 5}}}""", "from 10 to 86400")
        assertRejected("""{"collectors": {"battery": {"interval": 60.5}}}""", "whole number")
        assertRejected("""{"collectors": {"battery": {"interval": "60"}}}""", "must be a number")
        assertRejected("""{"collectors": {"battery": {"enabled": "yes"}}}""", "true or false")
        assertRejected("""{"exporter": {"protocol": "grpc"}}""", "http/protobuf")
        assertRejected("""{"exporter": {"endpoint": "otlp.example.com"}}""", "http://")
        assertRejected("""{"exporter": {"headers": {"X-Token": 5}}}""", "must be text")
        assertRejected("""{"resource": {"attributes": ["a"]}}""", "list")
        assertRejected("""{"buffer": {"max_bytes": 10}}""", "buffer > max_bytes")
    }

    @Test fun deepNestingIsRejectedAndDoesNotOverflowTheStack() {
        val deep = "[".repeat(30_000) + "0" + "]".repeat(30_000)
        // The JVM's JSON parser has a limit of its own; Android's does not, and overflows the stack.
        assertRejected("""{"exporter": {"headers": {"Authorization": $deep}}}""", ConfigLoader.BAD_JSON)
        assertEquals("x", ConfigLoader.parsing { "x" })
        try {
            ConfigLoader.parsing { throw StackOverflowError() }
            throw AssertionError("not rejected")
        } catch (e: ConfigException) {
            assertEquals(ConfigLoader.BAD_JSON, e.message)
        }
    }

    @Test fun badResourceAttributeNamesAreRejected() {
        fun doc(name: String) = """{"resource": {"attributes": {${JSONObject.quote(name)}: "x"}}}"""
        for (name in listOf("", "café", "a\nb", "a\u007f", "a".repeat(256))) {
            assertRejected(doc(name), "resource > attributes > $name: the name must be")
        }
        for (name in listOf("a", "a b~", "a".repeat(255))) {
            assertEquals(mapOf(name to "x"), local(doc(name)).config.attributes)
        }
    }

    @Test fun badHeadersAreRejectedAndTheValueIsNotRepeated() {
        fun doc(name: String, value: String) =
            """{"exporter": {"headers": {${JSONObject.quote(name)}: ${JSONObject.quote(value)}}}}"""
        fun message(json: String): String = try {
            local(json)
            throw AssertionError("not rejected: $json")
        } catch (e: ConfigException) {
            e.message!!
        }
        for (value in listOf("secret\n\n", "secret\r\nX-Other: 1", "secret\u0000", "secret\u007f")) {
            val m = message(doc("X-Token", value))
            assertTrue(m, m.contains("exporter > headers > X-Token"))
            assertFalse(m, m.contains("secret"))
        }
        for (name in listOf("", "X Token", "X-Token:", "X-Tokén", "X\nToken", "(X)", "X-Android-Protocols", "x-android-transports")) {
            assertTrue(name, message(doc(name, "v")).contains("not a valid HTTP header name"))
        }
        // A whole header line as the name: the part after the name is the value.
        val m = message(doc("Authorization: Bearer secret", ""))
        assertTrue(m, m.contains("Authorization"))
        assertFalse(m, m.contains("secret"))
        // The same with a value of a wrong type, a list or an object.
        for (value in listOf("false", "[1]", """{"a": {"b": 1}}""")) {
            val json = """{"exporter": {"headers": {"Authorization: Bearer secret": $value}}}"""
            val text = try { local(json).warnings.joinToString() } catch (e: ConfigException) { e.message!! }
            assertFalse(text, text.contains("secret"))
        }

        val nested = local("""{"exporter": {"headers": {"Authorization": {"Bearer secret": true}}}}""").warnings.joinToString()
        assertTrue(nested, nested.contains("exporter > headers > Authorization"))
        assertFalse(nested, nested.contains("secret"))

        // v0.1.0 and Android take a tab and text that is not ASCII, so an update must not refuse them.
        val ok = mapOf("Authorization" to "Basic dXNlcjpwYXNz==", "x_a.b~1" to " !~", "X-Empty" to "", "X-Label" to "caf\u00e9\t1")
        assertEquals(ok, local(JSONObject(mapOf("exporter" to mapOf("headers" to ok))).toString()).config.exporter.headers)
        // A token read from a file often ends with a line break; Android removes it when sending.
        for (end in listOf("\n", "\r\n")) {
            assertEquals(mapOf("X-Token" to "abc"), local(doc("X-Token", "abc$end")).config.exporter.headers)
        }
    }

    /** Android's JSON parser puts the whole input in its message, so none of its text is used. */
    @Test fun jsonErrorsDoNotRepeatTheInput() {
        val messages = listOf(
            """{"secret-1": 1, "secret-1": 2}""", """{"a" "secret-2"}""", "secret-3", """["secret-4"]""", "{",
        ).map { bad ->
            try {
                local(bad)
                throw AssertionError("not rejected: $bad")
            } catch (e: ConfigException) {
                e.message!!
            }
        }
        assertEquals(messages.toString(), 1, messages.toSet().size)
        assertFalse(messages[0], messages[0].contains("secret"))
    }

    private val secretUrls = """
        {"exporter": {"endpoint": "https://user:pass-1@otlp.example.com:8443/v1/metrics?key=secret-1#frag-1",
                      "logs_endpoint": "http://user-2@otlp.example.com/v1/logs"},
         "opamp": {"endpoint": "wss://opamp.example.com/v1/opamp?token=secret-3"}}
    """
    private val secrets = Regex("user|pass-|secret-|key=|token=|frag-")

    @Test fun endpointsAreShownWithoutUserInfoAndQuery() {
        val text = local(secretUrls).entries.joinToString("\n") { ConfigLoader.display(it) }
        assertFalse(text, secrets.containsMatchIn(text))
        assertTrue(text, text.contains("""exporter > endpoint = "https://(hidden)@otlp.example.com:8443/v1/metrics?(hidden)#(hidden)"  [local file]"""))
        assertTrue(text, text.contains("""exporter > logs_endpoint = "http://(hidden)@otlp.example.com/v1/logs"  [local file]"""))
        assertTrue(text, text.contains("""opamp > endpoint = "wss://opamp.example.com/v1/opamp?(hidden)"  [local file]"""))
        // The config itself keeps them.
        assertTrue(local(secretUrls).config.exporter.endpoint.contains("user:pass-1@"))
    }

    @Test fun effectiveConfigHasNoUserInfoAndQuery() {
        val json = ConfigLoader.effectiveJson(local(secretUrls).entries)
        assertFalse(json, secrets.containsMatchIn(json))
        assertEquals("wss://opamp.example.com/v1/opamp?(hidden)", JSONObject(json).getJSONObject("opamp").getString("endpoint"))
    }

    @Test fun importQuestionShowsWhatTheDocumentSets() {
        val json = """
            {"exporter": {"endpoint": "https://user:secret@otlp.example.com/v1/metrics?key=secret",
                          "headers": {"Authorization": "Bearer secret"}, "header": {"X-Token": "secret"}},
             "wake_policy": "always"}
        """
        assertEquals(
            """
            exporter > endpoint = "https://(hidden)@otlp.example.com/v1/metrics?(hidden)"  [local file]
            wake_policy = "always"  [local file]
            exporter > headers > Authorization = (hidden)  [local file]
            warning: exporter > header > X-Token (local file): unknown key, not used
            """.trimIndent(),
            ConfigLoader.preview(json),
        )
        assertEquals("This config sets no value.", ConfigLoader.preview("{}"))
        val e = assertThrows(ConfigException::class.java) { ConfigLoader.preview("Bearer secret") }
        assertTrue(e.message!!, e.message!!.startsWith("not valid JSON") && !e.message!!.contains("secret"))
    }

    /** Another app can send the document, and the end of a long question is cut off. */
    @Test fun importQuestionCannotHideRoot() {
        val root = "ROOT: with this config the app asks for root and uses it."
        for (access in listOf("root", "auto", " ".repeat(5000) + "root", "\\n\u3000 auto")) {
            val lines = ConfigLoader.preview(
                """{"resource": {"device.id": "a\nshell > access = \"shizuku\""}, "x\nshell > access": 1, "shell": {"access": "$access"}}""",
            ).lines()
            assertEquals(root, lines[0])
            assertEquals("resource > device.id = \"a shell > access = \"shizuku\"\"  [local file]", lines[1])
            assertEquals("shell > access = \"${if ("auto" in access) "auto" else "root"}\"  [local file]", lines[2])
            // One line for each warning too.
            assertEquals(4, lines.size)
        }
        assertFalse(ConfigLoader.preview("""{"shell": {"access": "shizuku"}}""").contains("ROOT"))
    }

    /** The error of the sender for such a URL holds the whole URL, so it must not get there. */
    @Test fun endpointsThatAreNoUrlAreRejected() {
        for (url in listOf("http://", "https://?key=secret", "http://user:secret/x@otlp.example.com/", "http://h:99999/", "http://a b/")) {
            for (key in listOf("endpoint", "logs_endpoint")) {
                assertRejected("""{"exporter": {"$key": "$url"}}""", "exporter > $key: not a valid URL")
            }
            assertRejected("""{"opamp": {"endpoint": "${url.replace("http", "ws")}"}}""", "opamp > endpoint: not a valid URL")
        }
        for (url in listOf("http://HOST:4318/v1/metrics", "http://my_host", "http://[::1]:4318/", " http://192.0.2.1/ ")) {
            assertEquals(url.trim(), local("""{"exporter": {"endpoint": "$url"}}""").config.exporter.endpoint)
        }
    }

    @Test fun opampHeaders() {
        fun doc(name: String, value: String) = """{"opamp": {"headers": {${JSONObject.quote(name)}: ${JSONObject.quote(value)}}}}"""
        val l = local(doc("Authorization", "Bearer secret\n"))
        assertEquals(mapOf("Authorization" to "Bearer secret"), l.config.opamp.headers)
        assertTrue(l.entries.joinToString("\n") { ConfigLoader.display(it) }.contains("opamp > headers > Authorization = (hidden)  [local file]"))
        assertFalse(ConfigLoader.effectiveJson(l.entries).contains("secret"))
        for ((name, value) in listOf("Upgrade" to "secret", "Sec-WebSocket-Key" to "secret", "X" to "secret\u0000", "X" to "secré", "X Y" to "secret", "X: secret" to "")) {
            val e = assertThrows(ConfigException::class.java) { local(doc(name, value)) }
            assertTrue(e.message, e.message!!.startsWith("opamp > headers > ") && "secr" !in e.message!!)
        }
    }

    @Test fun headerValuesAreHiddenOnScreen() {
        val l = local("""{"exporter": {"headers": {"Authorization": "Bearer secret"}}}""")
        val text = l.entries.joinToString("\n") { ConfigLoader.display(it) }
        assertFalse(text.contains("secret"))
        assertTrue(text.contains("exporter > headers > Authorization = (hidden)  [local file]"))
    }
}
