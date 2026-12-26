package dev.code6x.otelagent

import android.content.ContextWrapper
import android.content.SharedPreferences
import android.os.Handler
import dev.code6x.otelagent.collect.AppNetworkHistory
import dev.code6x.otelagent.collect.Collectors
import dev.code6x.otelagent.collect.Shell
import dev.code6x.otelagent.collect.ShellCommand
import dev.code6x.otelagent.config.AgentConfig
import dev.code6x.otelagent.config.ConfigLoader
import dev.code6x.otelagent.config.Source
import org.junit.Assert.assertEquals
import org.junit.Test
import java.lang.reflect.Proxy

class CollectorsTest {
    private val context = object : ContextWrapper(null) {
        override fun getApplicationContext() = this
        override fun getSharedPreferences(name: String, mode: Int) = Proxy.newProxyInstance(
            javaClass.classLoader, arrayOf(SharedPreferences::class.java),
        ) { _, method, _ -> error("${method.name} is not used") } as SharedPreferences
    }

    private class FakeShell(val output: Map<ShellCommand, String> = emptyMap()) : Shell {
        override fun check() = Unit
        override fun <T> read(cmd: ShellCommand, parse: (Sequence<String>) -> T): T = parse(output.getValue(cmd).lineSequence())
    }

    @Test fun eachCollectorOfTheConfigIsThere() {
        val names = Collectors.create(context, FakeShell(), Handler(), {}) { ConfigLoader.load(emptyList()).config }.map { it.name }
        // App network usage has its own schedule.
        assertEquals(AgentConfig.COLLECTORS.toSet() - AppNetworkHistory.NAME, names.toSet())
    }

    @Test fun eachCollectorUsesItsOwnPackages() {
        val all = listOf("apps", "app_exits", "app_usage", "app_battery")
        val lists = all.joinToString { """"$it": {"packages": "com.example.$it"}""" }
        val config = ConfigLoader.load(listOf(Source.LOCAL_FILE to """{"collectors": {$lists}}""")).config
        val battery = listOf("9,0,l,bt,0,1,1,1,1,1") + all.map { "9,0,i,uid,10001,com.example.$it" }
        val shell = FakeShell(
            mapOf(
                ShellCommand.PROCESSES to "NAME",
                ShellCommand.PROCESS_USAGE to "1 0:01.00 10 init",
                ShellCommand.BATTERY_USAGE to battery.joinToString("\n"),
            ),
        )
        val collectors = Collectors.create(context, shell, Handler(), {}) { config }
        for (name in all) assertEquals(listOf("com.example.$name"), config.packages(name))
        // Not app_exits: it needs Android 11, and these tests run without Android.
        for (name in listOf("apps", "app_usage", "app_battery")) {
            val packages = collectors.single { it.name == name }.collect().map { it.attributes["app.package"] }
            assertEquals(listOf("com.example.$name"), packages)
        }
    }
}
