package app.filterpod

import app.filterpod.shared.net.Http
import app.filterpod.shared.net.HttpResponse
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible
import java.net.HttpURLConnection
import java.net.URL

/**
 * The shared module's one HTTP seam, implemented with HttpURLConnection — the same
 * client the transcription core already uses, so the app carries exactly one HTTP
 * stack. Redirects go through [openFollowingRedirects].
 */
class AndroidHttp : Http {

    override suspend fun get(url: String, headers: Map<String, String>): HttpResponse =
        runInterruptible(Dispatchers.IO) {
            val connection = openFollowingRedirects(url) {
                connectTimeout = 15_000
                readTimeout = 30_000
                for ((name, value) in headers) setRequestProperty(name, value)
                setRequestProperty("User-Agent", "FilterPod/1.0 (Android)")
            }
            try {
                val status = connection.responseCode
                val body = (if (status >= 400) connection.errorStream else connection.inputStream)
                    ?.use { it.readBytes() } ?: ByteArray(0)
                val responseHeaders = buildMap {
                    for ((name, values) in connection.headerFields) {
                        if (name != null && values.isNotEmpty()) put(name.lowercase(), values.last())
                    }
                }
                HttpResponse(status, responseHeaders, body)
            } finally {
                connection.disconnect()
            }
        }
}

private val REDIRECTS = setOf(301, 302, 303, 307, 308)
private const val MAX_REDIRECTS = 8

/**
 * Opens [url], following redirects by hand.
 *
 * HttpURLConnection will not follow one from http to https or back, and podcast
 * enclosures are measurement prefixes in front of measurement prefixes, full of exactly
 * those hops. The caller owns the returned connection and must disconnect it.
 */
internal fun openFollowingRedirects(
    url: String,
    configure: HttpURLConnection.() -> Unit,
): HttpURLConnection {
    var current = URL(url)
    repeat(MAX_REDIRECTS + 1) {
        val connection = current.openConnection() as HttpURLConnection
        var keep = false
        try {
            connection.configure()
            connection.instanceFollowRedirects = false
            val location = if (connection.responseCode in REDIRECTS) connection.getHeaderField("Location") else null
            if (location == null) {
                keep = true
                return connection
            }
            current = URL(current, location)
            // A feed is untrusted; it may not send us to file: or jar: URLs.
            if (current.protocol != "http" && current.protocol != "https") {
                throw java.io.IOException("redirect to unsupported ${current.protocol}: URL")
            }
        } finally {
            if (!keep) connection.disconnect()
        }
    }
    throw java.io.IOException("too many redirects from $url")
}
