package dev.code6x.otelagent.config

import android.content.Context
import android.content.RestrictionsManager
import android.os.Bundle
import android.util.Base64
import android.util.Log
import org.json.JSONException
import org.json.JSONObject
import java.io.File
import java.io.FileNotFoundException

/**
 * The config layers on the phone: the local file (imported by file, share sheet, QR code text
 * or adb broadcast), the managed configurations (set by a device admin) and the last good
 * OpAMP config (kept, so a restart or an empty offer from the server does not lose it).
 */
class ConfigStore(private val context: Context) {
    private val file = File(context.filesDir, "config.json")
    /**
     * The last good OpAMP config: `{"endpoint": "...", "hash": "...", "body": "..."}`, one file so
     * all change together. The endpoint is the OpAMP server it came from.
     */
    private val opampFile = File(context.filesDir, "opamp.json")

    /** The saved OpAMP config, only when it came from [endpoint]. */
    private fun opampSaved(endpoint: String): JSONObject? = try {
        val saved = if (opampFile.exists()) JSONObject(opampFile.readText()) else null
        saved?.takeIf { it.optString("endpoint") == endpoint }
    } catch (_: JSONException) {
        // Not the text of the exception: on Android it holds the whole file.
        Log.e(TAG, "saved OpAMP config not readable")
        null
    }

    /** The config in use. A layer that does not work is left out (with a warning), so the app still runs. */
    fun load(): LoadedConfig {
        val warnings = mutableListOf<String>()
        val base = baseLayers(warnings)
        // OpAMP cannot change its own endpoint, so the layers under it say which one is in use.
        val endpoint = Layers.merge(base, null).config.opamp.endpoint
        val loaded = Layers.merge(base, opampSaved(endpoint)?.optString("body"))
        loaded.warnings.forEach { Log.w(TAG, it) }
        return loaded.copy(warnings = warnings + loaded.warnings)
    }

    /** The layers under OpAMP: the local file and the managed configurations. */
    fun baseLayers(warnings: MutableList<String> = mutableListOf()): List<Pair<Source, String>> {
        val out = mutableListOf<Pair<Source, String>>()
        try {
            out += Source.LOCAL_FILE to file.readText()
        } catch (_: FileNotFoundException) {
            // No local config, or it was removed just now.
        }
        try {
            Layers.managedToJson(managed())?.let { out += Source.MANAGED to it }
        } catch (e: ConfigException) {
            warnings += "managed config not used: ${e.message}"
        }
        return out
    }

    private fun managed(): Map<String, Any?> {
        val rm = context.getSystemService(RestrictionsManager::class.java) ?: return emptyMap()
        val b: Bundle = rm.applicationRestrictions ?: return emptyMap()
        @Suppress("DEPRECATION")
        return b.keySet().associateWith { b.get(it) }
    }

    /** Checks the JSON and saves it as the local file. Throws [ConfigException]; nothing changes then. */
    fun import(json: String): LoadedConfig {
        val loaded = ConfigLoader.load(listOf(Source.LOCAL_FILE to json))
        write(file, json)
        Log.i(TAG, "local config imported (${loaded.warnings.size} warnings)")
        return loaded
    }

    /** Sets `shell.access` in the local file; the rest of the file stays. Throws [ConfigException]; nothing changes then. */
    fun setShellAccess(access: ShellAccess): LoadedConfig {
        val text = if (file.exists()) file.readText() else "{}"
        return import(ConfigLoader.parsing {
            val doc = JSONObject(text)
            val shell = doc.optJSONObject("shell") ?: JSONObject().also { doc.put("shell", it) }
            shell.put("access", access.key)
            doc.toString()
        })
    }

    fun reset() {
        file.delete()
        Log.i(TAG, "local config removed")
    }

    /** Hash (hex) of the saved OpAMP config from [endpoint], or empty when there is none or [load] does not use it. */
    fun opampHash(endpoint: String): String {
        val saved = opampSaved(endpoint) ?: return ""
        val used = Layers.checkRemote(Layers.usable(baseLayers()), saved.optString("body")) is RemoteResult.Applied
        return if (used) saved.optString("hash") else ""
    }

    /** Keeps an applied OpAMP config, its hash and the OpAMP endpoint it came from. */
    fun saveOpamp(endpoint: String, body: String, hashHex: String) {
        write(opampFile, JSONObject().put("endpoint", endpoint).put("hash", hashHex).put("body", body).toString())
    }

    private fun write(target: File, text: String) {
        val tmp = File(target.parentFile, target.name + ".tmp")
        tmp.writeText(text)
        if (!tmp.renameTo(target)) throw ConfigException("could not save ${target.name}")
    }

    companion object {
        const val TAG = "OtelAgent"

        fun decodeBase64(text: String): String = String(Base64.decode(text.trim(), Base64.DEFAULT), Charsets.UTF_8)
    }
}
