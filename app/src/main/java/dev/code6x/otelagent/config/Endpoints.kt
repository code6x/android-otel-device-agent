package dev.code6x.otelagent.config

import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/** Endpoint URLs: which server one is on, and how to show one without its secrets. */
object Endpoints {
    private const val HIDDEN = "(hidden)"
    private val URL_START = Regex("(?:http|ws)s?://")

    /** Null: not a URL with a usable host. OkHttp reads ws:// as http:// and wss:// as https://, so we do too. */
    fun parse(url: String): HttpUrl? {
        val u = url.trim()
        return (if (u.startsWith("ws")) "http" + u.removePrefix("ws") else u).toHttpUrlOrNull()
    }

    /**
     * Scheme, host and port, to compare. A URL that does not parse is a server of its own. So is
     * one whose host name is written in another way than OkHttp reads it (for example with ß):
     * Android's sender may read it as another host. Such names are compared as they are written.
     * A URL with three slashes is a server of its own too: its host part is empty. So is one with a
     * backslash before the path: OkHttp ends the host there, and others do not.
     */
    fun server(url: String): String {
        val u = parse(url) ?: return url
        val authority = url.substringAfter("://").takeWhile { it !in "/?#" }
        val written = authority.substringAfterLast('@')
        if (written.isEmpty() || '\\' in authority) return url
        return if (written.contains(u.host, ignoreCase = true)) "${u.scheme}://${u.host}:${u.port}" else "${u.scheme}://$written"
    }

    /** The URL to show: user name, password, query and fragment hidden, as they can hold a token. */
    fun safe(url: String): String {
        if (url.isBlank()) return url
        val u = parse(url) ?: return "(hidden: not a valid URL)"
        val user = u.encodedUsername.isNotEmpty() || u.encodedPassword.isNotEmpty()
        if (!user && u.encodedQuery == null && u.encodedFragment == null) return url
        val b = u.newBuilder()
        if (user) b.username(HIDDEN).password("")
        if (u.encodedQuery != null) b.query(HIDDEN)
        if (u.encodedFragment != null) b.fragment(HIDDEN)
        val s = b.build().toString()
        return if (url.trim().startsWith("ws")) "ws" + s.removePrefix("http") else s
    }

    /** An error text to show. A URL in it is made safe; it counts to the end, as a URL may hold spaces. */
    fun safeText(text: String): String {
        val start = URL_START.find(text)?.range?.first ?: return text
        return text.substring(0, start) + safe(text.substring(start))
    }
}
