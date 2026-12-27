package app.filterpod

import com.sun.net.httpserver.HttpServer
import java.io.IOException
import java.net.InetSocketAddress
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/** Enclosures are redirect chains; a hop the client will not follow is a dead episode. */
class RedirectsTest {

    private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply { start() }
    private val base = "http://127.0.0.1:${server.address.port}"

    @AfterTest
    fun stop() = server.stop(0)

    private fun redirect(path: String, to: String) {
        server.createContext(path) {
            it.responseHeaders.add("Location", to)
            it.sendResponseHeaders(302, -1)
            it.close()
        }
    }

    @Test
    fun followsAChainAndSendsTheSameHeadersAtEveryHop() {
        var range: String? = null
        redirect("/a", "$base/b")
        redirect("/b", "/c") // relative
        server.createContext("/c") {
            range = it.requestHeaders.getFirst("Range")
            it.sendResponseHeaders(200, 2)
            it.responseBody.use { body -> body.write("ok".toByteArray()) }
        }
        val connection = openFollowingRedirects("$base/a") { setRequestProperty("Range", "bytes=5-") }
        assertEquals("ok", connection.inputStream.reader().readText())
        assertEquals("bytes=5-", range)
    }

    @Test
    fun refusesALoopAndASchemeThatIsNotTheWeb() {
        redirect("/loop", "/loop")
        redirect("/file", "file:///etc/hosts")
        assertFailsWith<IOException> { openFollowingRedirects("$base/loop") {} }
        assertFailsWith<IOException> { openFollowingRedirects("$base/file") {} }
    }
}
