package dev.code6x.otelagent

import dev.code6x.otelagent.config.BatterySaveConfig
import dev.code6x.otelagent.config.Compression
import dev.code6x.otelagent.config.ConfigException
import dev.code6x.otelagent.config.ConfigLoader
import dev.code6x.otelagent.config.Layers
import dev.code6x.otelagent.config.LoadedConfig
import dev.code6x.otelagent.config.RemoteResult
import dev.code6x.otelagent.config.SavePolicy
import dev.code6x.otelagent.config.ShellAccess
import dev.code6x.otelagent.config.Source
import dev.code6x.otelagent.config.UpdateMode
import dev.code6x.otelagent.config.WakePolicy
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class LayersTest {
    private val file = Source.LOCAL_FILE to """{"exporter": {"endpoint": "https://collector.example/v1/metrics"},
        "opamp": {"endpoint": "wss://opamp.example/v1/opamp"}}"""

    private fun source(l: dev.code6x.otelagent.config.LoadedConfig, vararg path: String) =
        l.entries.first { it.path == path.toList() }.source

    @Test fun laterLayerWins_andSourceIsKept() {
        val managed = Source.MANAGED to Layers.managedToJson(mapOf(Layers.KEY_INTERVAL to 30))!!
        val opamp = """{"collectors": {"battery": {"interval": 15}}}"""
        val l = Layers.merge(listOf(file, managed), opamp)
        assertEquals(15, l.config.collector("battery").intervalSeconds)
        assertEquals(30, l.config.collector("power").intervalSeconds)
        assertEquals(Source.OPAMP, source(l, "collectors", "battery", "interval"))
        assertEquals(Source.MANAGED, source(l, "collectors", "power", "interval"))
        assertEquals(Source.LOCAL_FILE, source(l, "exporter", "endpoint"))
        assertEquals(Source.DEFAULT, source(l, "buffer", "max_bytes"))
    }

    @Test fun wakePolicy_fromManaged() {
        val managed = Source.MANAGED to Layers.managedToJson(mapOf(Layers.KEY_WAKE_POLICY to "always"))!!
        val l = Layers.merge(listOf(file, managed), null)
        assertEquals(WakePolicy.ALWAYS, l.config.wakePolicy)
        assertEquals(Source.MANAGED, source(l, "wake_policy"))
    }

    @Test fun wakePolicy_fromOpamp() {
        val r = Layers.checkRemote(listOf(file), """{"wake_policy": "never"}""")
        assertEquals(WakePolicy.NEVER, (r as RemoteResult.Applied).loaded.config.wakePolicy)
        val l = Layers.merge(listOf(file), """{"wake_policy": "never"}""")
        assertEquals(WakePolicy.NEVER, l.config.wakePolicy)
        assertEquals(Source.OPAMP, source(l, "wake_policy"))
    }

    @Test fun compression_fromEveryLayer() {
        fun doc(value: String) = """{"exporter": {"compression": "$value"}}"""
        fun check(expected: Compression, from: Source, l: LoadedConfig) {
            assertEquals(expected, l.config.exporter.compression)
            assertEquals(from, source(l, "exporter", "compression"))
        }
        val local = Source.LOCAL_FILE to doc("gzip")
        val managed = Source.MANAGED to Layers.managedToJson(mapOf(Layers.KEY_CONFIG_JSON to doc("none")))!!
        check(Compression.NONE, Source.DEFAULT, Layers.merge(listOf(file), null))
        check(Compression.GZIP, Source.LOCAL_FILE, Layers.merge(listOf(file, local), null))
        check(Compression.NONE, Source.MANAGED, Layers.merge(listOf(file, local, managed), null))
        check(Compression.GZIP, Source.OPAMP, Layers.merge(listOf(file, managed), doc("gzip")))
        // A wrong value: the layer is not used, and OpAMP gets a refusal.
        val bad = Layers.merge(listOf(file, local, Source.MANAGED to doc("zip")), null)
        check(Compression.GZIP, Source.LOCAL_FILE, bad)
        assertTrue(bad.warnings.any { it.startsWith("managed config not used: exporter > compression") })
        assertTrue(Layers.checkRemote(listOf(file), doc("zip")) is RemoteResult.Refused)
    }

    @Test fun selfUpdate_fromEveryLayer() {
        fun doc(mode: String) = """{"self_update": {"mode": "$mode"}}"""
        fun check(expected: UpdateMode, from: Source, l: LoadedConfig) {
            assertEquals(expected, l.config.selfUpdate.mode)
            assertEquals(from, source(l, "self_update", "mode"))
        }
        val local = Source.LOCAL_FILE to doc("notify")
        val managed = Source.MANAGED to Layers.managedToJson(mapOf(Layers.KEY_CONFIG_JSON to doc("install")))!!
        check(UpdateMode.OFF, Source.DEFAULT, Layers.merge(listOf(file), null))
        check(UpdateMode.NOTIFY, Source.LOCAL_FILE, Layers.merge(listOf(file, local), null))
        check(UpdateMode.INSTALL, Source.MANAGED, Layers.merge(listOf(file, local, managed), null))
        check(UpdateMode.OFF, Source.OPAMP, Layers.merge(listOf(file, local, managed), doc("off")))
        assertTrue(Layers.checkRemote(listOf(file), doc("on")) is RemoteResult.Refused)
    }

    @Test fun batterySave_fromEveryLayer() {
        val local = Source.LOCAL_FILE to """{"battery_save": {"policy": "never", "level": 10, "interval": 600, "wake_policy": "always"}}"""
        val managed = Source.MANAGED to Layers.managedToJson(mapOf(
            Layers.KEY_SAVE_POLICY to "always", Layers.KEY_SAVE_LEVEL to 30,
            Layers.KEY_SAVE_INTERVAL to 1200, Layers.KEY_SAVE_WAKE_POLICY to "when_charging",
        ))!!
        val opamp = """{"battery_save": {"policy": "auto", "level": 40, "interval": 1800, "wake_policy": "never"}}"""
        fun check(expected: BatterySaveConfig, from: Source, l: LoadedConfig) {
            assertEquals(expected, l.config.batterySave)
            for (key in listOf("policy", "level", "interval", "wake_policy")) assertEquals(from, source(l, "battery_save", key))
        }
        check(BatterySaveConfig(SavePolicy.NEVER, 10, 600, WakePolicy.ALWAYS), Source.LOCAL_FILE, Layers.merge(listOf(file, local), null))
        check(BatterySaveConfig(SavePolicy.ALWAYS, 30, 1200, WakePolicy.WHEN_CHARGING), Source.MANAGED, Layers.merge(listOf(file, local, managed), null))
        val all = Layers.merge(listOf(file, local, managed), opamp)
        check(BatterySaveConfig(SavePolicy.AUTO, 40, 1800, WakePolicy.NEVER), Source.OPAMP, all)
        // The server sees the values as they are set, not what save mode makes of the others.
        val effective = JSONObject(ConfigLoader.effectiveJson(all.entries))
        assertEquals(1800, effective.getJSONObject("battery_save").getInt("interval"))
        assertEquals(60, effective.getJSONObject("collectors").getJSONObject("battery").getInt("interval"))
    }

    @Test fun batterySave_managedNotSet() {
        // What an admin tool sends for keys it does not set.
        val empty = mapOf(
            Layers.KEY_SAVE_POLICY to "", Layers.KEY_SAVE_LEVEL to 0,
            Layers.KEY_SAVE_INTERVAL to 0, Layers.KEY_SAVE_WAKE_POLICY to "",
        )
        assertNull(Layers.managedToJson(empty))
        // Level 0 comes from config_json, and the 0 of the other key does not change it.
        val json = Layers.managedToJson(empty + (Layers.KEY_CONFIG_JSON to """{"battery_save": {"level": 0}}"""))!!
        val l = Layers.merge(listOf(file, Source.MANAGED to json), null)
        assertEquals(BatterySaveConfig(SavePolicy.AUTO, 0, 900, WakePolicy.NEVER), l.config.batterySave)
        assertEquals(Source.DEFAULT, source(l, "battery_save", "interval"))
    }

    @Test fun brokenRemote_isRefused() {
        for (bad in listOf("not json", """{"wake_policy": "sometimes"}""", """{"collectors": {"battery": {"interval": 1}}}""")) {
            assertTrue(bad, Layers.checkRemote(listOf(file), bad) is RemoteResult.Refused)
        }
        // No endpoint after the merge.
        val r = Layers.checkRemote(emptyList(), """{"wake_policy": "never"}""")
        assertEquals("no exporter endpoint", (r as RemoteResult.Refused).reason)
    }

    @Test fun brokenStoredRemote_lastGoodStays() {
        val l = Layers.merge(listOf(file), "not json")
        assertEquals(WakePolicy.WHEN_CHARGING, l.config.wakePolicy)
        assertTrue(l.warnings.any { it.startsWith("OpAMP config not used") })
    }

    @Test fun emptyRemote_isKept() {
        assertEquals(RemoteResult.Kept, Layers.checkRemote(listOf(file), ""))
        assertEquals(RemoteResult.Kept, Layers.checkRemote(listOf(file), "  \n"))
    }

    @Test fun opampCannotChangeItsOwnConnection() {
        val l = Layers.merge(listOf(file), """{"opamp": {"enabled": false, "endpoint": "ws://other.example"}}""")
        assertTrue(l.config.opamp.on)
        assertEquals("wss://opamp.example/v1/opamp", l.config.opamp.endpoint)
    }

    @Test fun opampPollInterval_fromTheLocalFileAndManagedButNotFromOpamp() {
        fun check(expected: Int, from: Source, l: LoadedConfig) {
            assertEquals(expected, l.config.opamp.pollIntervalSeconds)
            assertEquals(from, source(l, "opamp", "poll_interval"))
        }
        val local = Source.LOCAL_FILE to """{"opamp": {"poll_interval": 600}}"""
        fun managed(vararg keys: Pair<String, Any>) = Source.MANAGED to Layers.managedToJson(mapOf(*keys))!!
        val json = Layers.KEY_CONFIG_JSON to """{"opamp": {"poll_interval": 1200}}"""
        val remote = """{"wake_policy": "never", "opamp": {"poll_interval": 60}}"""
        check(30, Source.DEFAULT, Layers.merge(listOf(file), null))
        check(600, Source.LOCAL_FILE, Layers.merge(listOf(file, local), null))
        check(1200, Source.MANAGED, Layers.merge(listOf(file, local, managed(json)), null))
        // 0 means "not set".
        check(1200, Source.MANAGED, Layers.merge(listOf(file, local, managed(json, Layers.KEY_OPAMP_POLL_INTERVAL to 0)), null))
        val all = Layers.merge(listOf(file, local, managed(json, Layers.KEY_OPAMP_POLL_INTERVAL to 3600)), remote)
        check(3600, Source.MANAGED, all)
        // The rest of the document is used.
        assertEquals(WakePolicy.NEVER, all.config.wakePolicy)
        assertEquals(listOf("opamp > poll_interval (OpAMP): not allowed from OpAMP, not used"), all.warnings)
        check(30, Source.DEFAULT, Layers.merge(listOf(file), remote))
    }

    @Test fun shellAccess_onlyFromTheLocalFile() {
        fun local(value: String) = Source.LOCAL_FILE to """{"exporter": {"endpoint": "https://collector.example/v1/metrics"},
            "opamp": {"endpoint": "wss://opamp.example/v1/opamp"}, "shell": {"access": "$value"}}"""
        fun check(expected: ShellAccess, from: Source, l: LoadedConfig, vararg warned: String) {
            assertEquals(expected, l.config.shellAccess)
            assertEquals(from, source(l, "shell", "access"))
            assertEquals(warned.map { "shell > access ($it): only the local config can set it, not used" }, l.warnings)
        }
        // No other layer can turn root on or off. The rest of its document is used.
        for (value in listOf("root", "auto", "shizuku", "sudo")) {
            val doc = """{"wake_policy": "never", "shell": {"access": "$value"}}"""
            val managed = Source.MANAGED to Layers.managedToJson(mapOf(Layers.KEY_CONFIG_JSON to doc))!!
            check(ShellAccess.SHIZUKU, Source.DEFAULT, Layers.merge(listOf(file, managed), doc), "managed", "OpAMP")
            for (own in ShellAccess.entries) {
                val l = Layers.merge(listOf(local(own.key), managed), doc)
                check(own, Source.LOCAL_FILE, l, "managed", "OpAMP")
                assertEquals(WakePolicy.NEVER, l.config.wakePolicy)
                check(own, Source.LOCAL_FILE, (Layers.checkRemote(listOf(local(own.key)), doc) as RemoteResult.Applied).loaded, "OpAMP")
            }
        }
        // Other shapes of the same key.
        for (doc in listOf("""{"shell": "root"}""", """{"shell.access": "root"}""", """{"shell": {"access": {"x": "root"}}}""", """{"shell": null}""")) {
            val l = Layers.merge(listOf(file, Source.MANAGED to doc), doc)
            assertEquals(doc, ShellAccess.SHIZUKU, l.config.shellAccess)
            assertEquals(doc, ShellAccess.ROOT, Layers.merge(listOf(local("root"), Source.MANAGED to doc), doc).config.shellAccess)
        }
        // The effective config, sent back by the server.
        val root = Layers.merge(listOf(local("root")), null)
        assertEquals(ShellAccess.SHIZUKU, Layers.merge(listOf(file), ConfigLoader.effectiveJson(root.entries)).config.shellAccess)
    }

    @Test fun opampOff_layerNotUsed() {
        val managed = Source.MANAGED to Layers.managedToJson(mapOf(Layers.KEY_OPAMP_ENABLED to "false"))!!
        val l = Layers.merge(listOf(file, managed), """{"wake_policy": "never"}""")
        assertFalse(l.config.opamp.on)
        assertEquals(WakePolicy.WHEN_CHARGING, l.config.wakePolicy)
        // No endpoint: off too.
        assertFalse(Layers.merge(emptyList(), null).config.opamp.on)
    }

    @Test fun brokenManaged_isLeftOut() {
        val l = Layers.merge(listOf(file, Source.MANAGED to """{"wake_policy": "x"}"""), null)
        assertEquals(WakePolicy.WHEN_CHARGING, l.config.wakePolicy)
        assertEquals("https://collector.example/v1/metrics", l.config.exporter.endpoint)
        assertTrue(l.warnings.any { it.startsWith("managed config not used") })
    }

    @Test fun brokenManaged_doesNotBlockRemote() {
        val base = Layers.usable(listOf(file, Source.MANAGED to """{"wake_policy": "x"}"""))
        assertEquals(listOf(file), base)
        assertTrue(Layers.checkRemote(base, """{"wake_policy": "never"}""") is RemoteResult.Applied)
    }

    /** [layers] over each other, as (endpoint, logs endpoint, header names); null: the key is not set. */
    private fun load(vararg layers: Triple<String?, String?, List<String>>): LoadedConfig =
        ConfigLoader.load(layers.mapIndexed { i, (endpoint, logs, headers) ->
            val exporter = JSONObject().put("headers", JSONObject(headers.associateWith { "token-$it" }))
            endpoint?.let { exporter.put("endpoint", it) }
            logs?.let { exporter.put("logs_endpoint", it) }
            Source.entries[i + 1] to JSONObject().put("exporter", exporter).toString()
        })

    private fun assertHeaders(expected: List<String>, warned: Boolean, l: LoadedConfig) {
        assertEquals(expected, l.config.exporter.headers.keys.toList())
        assertEquals(l.warnings.toString(), warned, l.warnings.any { it.startsWith("exporter > headers") })
        assertFalse(l.warnings.toString(), l.warnings.any { it.contains("token-") || it.contains("example") })
    }

    @Test fun headers_stayWithTheirServer() {
        val low = Triple("https://a.example/v1/metrics", null, listOf("Low"))
        // Another scheme, host or port, for either endpoint.
        for (url in listOf("http://a.example/v1/metrics", "https://b.example/v1/metrics", "https://a.example:8443/v1/metrics", "https://a.example@b.example/",
            "https://b.example\\@a.example:443/", "https://b.example\\a.example/")) {
            assertHeaders(emptyList(), true, load(low, Triple(url, null, emptyList())))
            assertHeaders(emptyList(), true, load(low, Triple(null, url, emptyList())))
            assertHeaders(listOf("High"), true, load(low, Triple(url, null, listOf("High"))))
        }
        // The same server: another path, the default port written out, the host in capitals.
        for (url in listOf("https://a.example/other?x=1", "https://a.example:443/v1/metrics", "https://A.Example/v1/metrics")) {
            assertHeaders(listOf("Low"), false, load(low, Triple(url, null, emptyList())))
            assertHeaders(listOf("Low", "High"), false, load(low, Triple(null, url, listOf("High"))))
        }
        // No header to lose: no warning.
        assertHeaders(emptyList(), false, load(low.copy(third = emptyList()), Triple("https://b.example/", null, emptyList())))
        // A server that the layer under it uses for logs has the headers already.
        val logs = Triple("https://a.example/", "https://b.example/", listOf("Low"))
        assertHeaders(listOf("Low"), false, load(logs, Triple("https://b.example/v1/metrics", null, emptyList())))
    }

    @Test fun opampHeaders_stayWithTheirServer() {
        fun load(managed: String) = Layers.merge(
            listOf(
                Source.LOCAL_FILE to """{"exporter": {"headers": {"E": "x"}}, "opamp": {"endpoint": "wss://a.example/v1/opamp", "headers": {"Authorization": "token-a"}}}""",
                Source.MANAGED to managed,
            ), null,
        )
        for (same in listOf("wss://a.example/other", "wss://a.example:443/")) {
            val l = load("""{"opamp": {"endpoint": "$same"}}""")
            assertEquals(mapOf("Authorization" to "token-a"), l.config.opamp.headers)
            assertEquals(emptyList<String>(), l.warnings)
        }
        for (other in listOf("ws://a.example/v1/opamp", "wss://b.example/v1/opamp", "wss://b.example\\@a.example:443/")) {
            val l = load("""{"opamp": {"endpoint": ${JSONObject.quote(other)}}}""")
            assertEquals(emptyMap<String, String>(), l.config.opamp.headers)
            assertTrue(l.warnings.single(), l.warnings.single().startsWith("opamp > headers (managed)") && "token-a" !in l.warnings.single())
            // The headers of the exporter are of another connection.
            assertEquals(mapOf("E" to "x"), l.config.exporter.headers)
        }
        // Another server for the values changes nothing for OpAMP.
        assertEquals(mapOf("Authorization" to "token-a"), load("""{"exporter": {"endpoint": "https://b.example/"}}""").config.opamp.headers)
    }

    @Test fun opampHeaders_cannotComeFromOpamp() {
        val base = listOf(Source.LOCAL_FILE to """{"exporter": {"endpoint": "https://a.example/"}, "opamp": {"endpoint": "wss://a.example/", "headers": {"X": "token-a"}}}""")
        val l = Layers.merge(base, """{"opamp": {"headers": {"X": "token-b"}}}""")
        assertEquals(mapOf("X" to "token-a"), l.config.opamp.headers)
        assertFalse(l.warnings.toString(), l.warnings.any { it.contains("token-") })
        val line = Layers.merge(base, """{"opamp": {"headers": {"Authorization: Bearer token-b": ""}}}""").warnings.toString()
        assertTrue(line, "opamp > headers > Authorization" in line && "token-" !in line)
    }

    @Test fun headers_setBeforeAnyEndpointGoToTheFirstOne() {
        val token = Triple(null, null, listOf("Low"))
        assertHeaders(listOf("Low"), false, load(token, Triple("https://a.example/", "https://b.example/", emptyList())))
        // From then on they belong to that server.
        assertHeaders(emptyList(), true, load(token, Triple("https://a.example/", null, emptyList()), Triple("https://b.example/", null, emptyList())))
    }

    @Test fun headers_doNotFollowAWayBackOrADetour() {
        val a = Triple("https://a.example/", null, listOf("Low"))
        // The header of b must not go to a, which only the lowest layer used.
        assertHeaders(emptyList(), true, load(a, Triple("https://b.example/", null, listOf("High")), a.copy(third = emptyList())))
        // The endpoint is cleared in between: the header still belongs to a.
        val none = Triple("", null, emptyList<String>())
        assertHeaders(emptyList(), true, load(a, none, Triple("https://b.example/", null, emptyList())))
        assertHeaders(listOf("Low"), false, load(a, none, a.copy(third = emptyList())))
    }

    @Test fun headers_doNotFollowAnotherHostHeaderOrHostSpelling() {
        fun headers(first: String, second: String) =
            Layers.merge(listOf(Source.LOCAL_FILE to first, Source.MANAGED to second), null).config.exporter.headers
        // A proxy can choose the server by the Host header.
        assertEquals(
            mapOf("host" to "b.example"),
            headers("""{"exporter": {"endpoint": "https://a.example/", "headers": {"X-Token": "secret"}}}""", """{"exporter": {"headers": {"host": "b.example"}}}"""),
        )
        // Android and OkHttp read some host names in a different way; such a name is a server of its own.
        assertEquals(
            emptyMap<String, String>(),
            headers("""{"exporter": {"endpoint": "https://xn--fa-hia.example/", "headers": {"X-Token": "secret"}}}""", """{"exporter": {"endpoint": "https://fa\u00df.example/"}}"""),
        )
    }

    @Test fun headers_doNotFollowAUrlWithThreeSlashes() {
        // OkHttp skips the third slash and takes the host after it.
        val a = Triple("https:///a.example/x", null, listOf("Low"))
        assertHeaders(emptyList(), true, load(a, Triple("https:///b.example/x", null, emptyList())))
        assertHeaders(listOf("Low"), false, load(a, a.copy(third = emptyList())))
    }

    @Test fun headers_aHostHeaderThatWasRemovedDoesNotCount() {
        val c = Layers.merge(
            listOf(
                Source.LOCAL_FILE to """{"exporter": {"endpoint": "https://a.example/", "headers": {"Host": "t.example"}}, "opamp": {"endpoint": "wss://o.example/"}}""",
                Source.MANAGED to """{"exporter": {"endpoint": "https://b.example/", "headers": {"X-Token": "secret"}}}""",
            ),
            """{"exporter": {"headers": {"Host": "t.example"}}}""",
        ).config
        assertEquals(mapOf("Host" to "t.example"), c.exporter.headers)
    }

    @Test fun headers_stayWhenOnlyThePathOfAUnicodeHostChanges() {
        val c = Layers.merge(
            listOf(
                Source.LOCAL_FILE to """{"exporter": {"endpoint": "https://b\u00fccher.example/m", "headers": {"X-Token": "t"}}}""",
                Source.MANAGED to """{"exporter": {"logs_endpoint": "https://b\u00fccher.example/l"}}""",
            ),
            null,
        ).config
        assertEquals(mapOf("X-Token" to "t"), c.exporter.headers)
    }

    @Test fun headers_anEndpointWithoutAHostDoesNotCrash() {
        for (url in listOf("http://", "https://:443", "http://[", "http://%", "x")) {
            val over = Source.MANAGED to JSONObject(mapOf("exporter" to mapOf("endpoint" to url))).toString()
            val l = Layers.merge(listOf(file, over), null)
            assertEquals("https://collector.example/v1/metrics", l.config.exporter.endpoint)
            assertTrue(url, l.warnings.any { it.startsWith("managed config not used: exporter > endpoint") })
        }
    }

    @Test fun remoteWithNamesThatStopTheService_isRefused() {
        for (bad in listOf("""{"resource": {"attributes": {"café": "x"}}}""", """{"exporter": {"headers": {"X-Tokén": "x"}}}""")) {
            assertTrue(bad, Layers.checkRemote(listOf(file), bad) is RemoteResult.Refused)
            // One that an older app has saved: left out, so the app runs and the server can send a new one.
            assertTrue(bad, Layers.merge(listOf(file), bad).warnings.any { it.startsWith("OpAMP config not used") })
        }
    }

    @Test fun managedToJson_syntaxErrorDoesNotRepeatTheInput() {
        val messages = listOf("""{"secret-1": 1, "secret-1": 2}""", "secret-2", "{").map { bad ->
            try {
                Layers.managedToJson(mapOf(Layers.KEY_CONFIG_JSON to bad))
                throw AssertionError("not rejected: $bad")
            } catch (e: ConfigException) {
                e.message!!
            }
        }
        assertEquals(messages.toString(), 1, messages.toSet().size)
        assertTrue(messages[0], messages[0].startsWith("config_json: not valid JSON"))
    }

    @Test fun managedToJson_keys() {
        assertNull(Layers.managedToJson(emptyMap()))
        // What an admin tool sends for keys it does not set.
        assertNull(Layers.managedToJson(mapOf(Layers.KEY_ENDPOINT to "", Layers.KEY_INTERVAL to 0, Layers.KEY_CONFIG_JSON to "")))
        val json = Layers.managedToJson(mapOf(
            Layers.KEY_CONFIG_JSON to """{"buffer": {"max_age": 3600}, "exporter": {"timeout": 5}}""",
            Layers.KEY_ENDPOINT to " https://m.example/v1/metrics ",
            Layers.KEY_OPAMP_ENDPOINT to "ws://o.example/v1/opamp",
            Layers.KEY_OPAMP_ENABLED to "true",
        ))!!
        val c = Layers.merge(listOf(Source.MANAGED to json), null).config
        assertEquals(3600L, c.buffer.maxAgeSeconds)
        assertEquals(5, c.exporter.timeoutSeconds)
        assertEquals("https://m.example/v1/metrics", c.exporter.endpoint)
        assertTrue(c.opamp.on)
        try {
            Layers.managedToJson(mapOf(Layers.KEY_CONFIG_JSON to "{"))
            fail()
        } catch (_: ConfigException) {
        }
    }

    @Test fun effectiveJson_hidesHeaders() {
        val l = Layers.merge(listOf(Source.LOCAL_FILE to """{"exporter": {"headers": {"Authorization": "Bearer x"}}}"""), null)
        val j = org.json.JSONObject(dev.code6x.otelagent.config.ConfigLoader.effectiveJson(l.entries))
        assertEquals("(hidden)", j.getJSONObject("exporter").getJSONObject("headers").getString("Authorization"))
        assertEquals("when_charging", j.getString("wake_policy"))
        assertEquals(60, j.getJSONObject("collectors").getJSONObject("battery").getInt("interval"))
    }
}
