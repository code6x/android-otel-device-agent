package dev.code6x.otelagent

import android.content.ContextWrapper
import dev.code6x.otelagent.config.ConfigException
import dev.code6x.otelagent.config.ConfigStore
import dev.code6x.otelagent.config.ShellAccess
import dev.code6x.otelagent.config.Source
import dev.code6x.otelagent.config.WakePolicy
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class ConfigStoreTest {
    @get:Rule val dir = TemporaryFolder()

    private val store by lazy {
        ConfigStore(object : ContextWrapper(null) {
            override fun getFilesDir(): File = dir.root
        })
    }

    private fun localFile(opampEndpoint: String) = store.import(
        """{"exporter": {"endpoint": "https://collector.example/v1/metrics"}, "opamp": {"endpoint": "$opampEndpoint"}}""",
    )

    private fun opampFile(text: String) = File(dir.root, "opamp.json").writeText(text)

    private val never = """{"wake_policy": "never"}"""

    @Test fun savedOpampConfigWithAnotherOrNoEndpointIsNotUsed() {
        localFile(" wss://one.example/v1/opamp ")
        val saved = JSONObject().put("hash", "0a").put("body", never)
        opampFile(saved.put("endpoint", "wss://one.example/v1/opamp").toString())
        assertEquals(WakePolicy.NEVER, store.load().config.wakePolicy)
        opampFile(saved.put("endpoint", "wss://two.example/v1/opamp").toString())
        assertEquals(WakePolicy.WHEN_CHARGING, store.load().config.wakePolicy)
        saved.remove("endpoint")
        opampFile(saved.toString())
        assertEquals(WakePolicy.WHEN_CHARGING, store.load().config.wakePolicy)
    }

    @Test fun opampConfigAndHashAreKeptForTheirEndpoint() {
        localFile("wss://one.example/v1/opamp")
        store.saveOpamp("wss://one.example/v1/opamp", never, "0a")
        assertEquals(WakePolicy.NEVER, store.load().config.wakePolicy)
        assertEquals("0a", store.opampHash("wss://one.example/v1/opamp"))
        // The endpoint is changed: not used and not reported, until the new server sends one.
        localFile("wss://two.example/v1/opamp")
        assertEquals(WakePolicy.WHEN_CHARGING, store.load().config.wakePolicy)
        assertEquals("", store.opampHash("wss://two.example/v1/opamp"))
        // Back to the first server.
        localFile("wss://one.example/v1/opamp")
        assertEquals(WakePolicy.NEVER, store.load().config.wakePolicy)
    }

    @Test fun aSavedOpampConfigThatIsRefusedNowIsNotReported() {
        store.saveOpamp("wss://one.example/v1/opamp", never, "0a")
        // No exporter endpoint any more: the saved config is refused, so its hash must not count as applied.
        store.import("""{"opamp": {"endpoint": "wss://one.example/v1/opamp"}}""")
        assertEquals(WakePolicy.WHEN_CHARGING, store.load().config.wakePolicy)
        assertEquals("", store.opampHash("wss://one.example/v1/opamp"))
    }

    @Test fun shellAccessIsSetInTheLocalFileOnly() {
        assertEquals(ShellAccess.SHIZUKU, store.load().config.shellAccess)
        store.setShellAccess(ShellAccess.AUTO) // No local file yet.
        assertEquals(ShellAccess.AUTO, store.load().config.shellAccess)

        localFile("wss://one.example/v1/opamp")
        // A saved OpAMP config, also one that an older app has saved, cannot set it.
        store.saveOpamp("wss://one.example/v1/opamp", """{"wake_policy": "never", "shell": {"access": "root"}}""", "0a")
        store.load().let {
            assertEquals(WakePolicy.NEVER, it.config.wakePolicy)
            assertEquals(ShellAccess.SHIZUKU, it.config.shellAccess)
        }

        store.setShellAccess(ShellAccess.ROOT)
        store.load().let { l ->
            assertEquals(ShellAccess.ROOT, l.config.shellAccess)
            // The rest of the file stays, and nothing of the other layers gets into it.
            assertEquals("https://collector.example/v1/metrics", l.config.exporter.endpoint)
            assertEquals(Source.OPAMP, l.entries.first { it.path == listOf("wake_policy") }.source)
        }
        assertEquals(setOf("exporter", "opamp", "shell"), JSONObject(File(dir.root, "config.json").readText()).keys().asSequence().toSet())
    }

    @Test fun shellAccessDoesNotReplaceALocalFileThatIsBroken() {
        val file = File(dir.root, "config.json")
        for (bad in listOf("{", """{"wake_policy": "x"}""")) {
            file.writeText(bad)
            try {
                store.setShellAccess(ShellAccess.ROOT)
                throw AssertionError("not refused: $bad")
            } catch (_: ConfigException) {
            }
            assertEquals(bad, file.readText())
        }
    }

    @Test fun savedOpampConfigThatIsNotReadableIsLeftOut() {
        localFile("wss://one.example/v1/opamp")
        opampFile("{")
        assertEquals(WakePolicy.WHEN_CHARGING, store.load().config.wakePolicy)
        assertTrue(store.load().config.opamp.on)
        assertEquals("", store.opampHash("wss://one.example/v1/opamp"))
    }
}
