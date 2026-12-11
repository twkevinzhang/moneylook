package tw.kevinzhang.moneylook.server

import java.net.Socket
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import tw.kevinzhang.moneylook.server.net.EgressProxy

class EgressProxyTest {
    @Test
    fun aReusedConnectionCannotCarryASecondRequestPastTheCheck() {
        MockWebServer().use { first ->
            first.enqueue(MockResponse().setBody("one"))
            first.enqueue(MockResponse().setBody("two"))
            first.start()
            EgressProxy { true }.start().use { proxy ->
                val reply = Socket("127.0.0.1", proxy.port).use { client ->
                    client.soTimeout = 5_000
                    val url = "http://127.0.0.1:${first.port}"
                    client.getOutputStream().write(
                        ("GET $url/a HTTP/1.1\r\nHost: a\r\n\r\n" +
                            "GET http://other.invalid/b HTTP/1.1\r\nHost: other.invalid\r\nCookie: secret\r\n\r\n")
                            .toByteArray(),
                    )
                    client.getInputStream().readBytes().decodeToString()
                }

                assertTrue("Connection: close" in reply)
                assertEquals(1, first.requestCount)
            }
        }
    }
}
