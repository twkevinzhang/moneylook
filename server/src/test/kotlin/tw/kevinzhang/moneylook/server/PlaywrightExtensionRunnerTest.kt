package tw.kevinzhang.moneylook.server

import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.SocketTimeoutException
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import tw.kevinzhang.core.data.model.InstalledExtension
import tw.kevinzhang.extension_runtime.ExtensionCredential
import tw.kevinzhang.extension_runtime.ExtensionSyncContext
import tw.kevinzhang.extension_runtime.data.SyncResult
import tw.kevinzhang.moneylook.server.host.PlaywrightExtensionRunner
import tw.kevinzhang.moneylook.server.net.AddressPolicy
import tw.kevinzhang.moneylook.server.net.EgressProxy

/** Drives the installed Chrome against a local stand-in for a bank. */
class PlaywrightExtensionRunnerTest {
    @get:Rule val folder = TemporaryFolder()

    private val bank = MockWebServer().apply {
        dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when (request.path) {
                "/page" -> MockResponse().setHeader("Content-Type", "text/html").setBody("<html><body>bank</body></html>")
                "/jump" -> MockResponse().setResponseCode(302).setHeader("Location", "/page")
                else -> MockResponse().setBody("${request.method} ${request.path} ${request.body.readUtf8()}")
            }
        }
    }

    private fun run(policy: AddressPolicy, script: String, timeoutMs: Long = 30_000): SyncResult = EgressProxy(policy).start().use { proxy ->
        val http = OkHttpClient.Builder()
            .proxy(Proxy(Proxy.Type.HTTP, InetSocketAddress("127.0.0.1", proxy.port)))
            .build()
        val file = folder.newFile().apply { writeText(script) }
        val extension = InstalledExtension("demo::repo", "demo", "Demo", 1, "repo", file.absolutePath, null)
        runBlocking {
            PlaywrightExtensionRunner(http, "http://127.0.0.1:${proxy.port}", scriptTimeoutMs = timeoutMs)
                .run(extension, ExtensionCredential("""{"userId":"demo"}"""), ExtensionSyncContext())
        }
    }

    private fun base() = "http://127.0.0.1:${bank.port}"

    @Test
    fun theBundleUsesNativeHttpAndTheBrowserSession() {
        bank.start()
        val result = run(
            AddressPolicy { true },
            """(async () => {
                const direct = await sdk.http.request({ url: '${base()}/direct', method: 'GET' });
                const opened = await sdk.browser.open({ url: '${base()}/jump' });
                const inPage = await sdk.browser.request({ url: '${base()}/xhr', method: 'POST', body: 'k=v' });
                const posted = await sdk.browser.post({ url: '${base()}/form', body: 'a=' + sdk.credential.userId });
                return { accounts: [{ name: [direct.body, inPage.body, opened.url, posted.url].join('|'), balance: 1 }] };
            })()""",
        )

        val name = (result as? SyncResult.Success)?.accounts?.single()?.name
            ?: error((result as SyncResult.Error).run { "$message $code $rawMessage" })
        assertEquals("GET /direct |POST /xhr k=v|${base()}/page|${base()}/form", name)
        bank.shutdown()
    }

    @Test
    fun neitherTransportReachesALocalAddress() {
        bank.start()
        val result = run(
            AddressPolicy.PUBLIC_ONLY,
            """(async () => {
                const direct = await sdk.http.request({ url: '${base()}/direct', method: 'GET' });
                let page = 'loaded';
                try { await sdk.browser.open({ url: '${base()}/page' }); } catch (e) { page = e.code; }
                return { accounts: [{ name: direct.status + ' ' + page, balance: 1 }] };
            })()""",
        )

        assertEquals(0, bank.requestCount)
        assertEquals("403 BROWSER_NAVIGATION", (result as SyncResult.Success).accounts.single().name)
        bank.shutdown()
    }

    @Test
    fun webRtcCannotSendPacketsAroundTheProxy() {
        DatagramSocket(0, InetAddress.getByName("127.0.0.1")).use { listener ->
            listener.soTimeout = 100
            run(
                AddressPolicy.PUBLIC_ONLY,
                """(async () => {
                    const peer = new RTCPeerConnection({ iceServers: [{ urls: 'stun:127.0.0.1:${listener.localPort}' }] });
                    peer.createDataChannel('probe');
                    await peer.setLocalDescription(await peer.createOffer());
                    await new Promise(r => setTimeout(r, 3000));
                    return { accounts: [] };
                })()""",
            )

            assertThrows(SocketTimeoutException::class.java) {
                listener.receive(DatagramPacket(ByteArray(1500), 1500))
            }
        }
    }

    @Test
    fun aScriptStuckInALoopStillTimesOut() {
        bank.start()
        val result = run(
            AddressPolicy { true },
            """(async () => {
                const first = sdk.http.request({ url: '${base()}/a', method: 'GET' }).then(() => { for (;;) {} });
                const second = sdk.http.request({ url: '${base()}/b', method: 'GET' });
                await Promise.all([first, second]);
                return { accounts: [] };
            })()""",
            timeoutMs = 5_000,
        )

        assertEquals("SCRIPT_TIMEOUT", (result as SyncResult.Error).code)
        bank.shutdown()
    }

    @Test
    fun aScriptErrorKeepsItsCode() {
        bank.start()
        val result = run(
            AddressPolicy { true },
            """(async () => { const e = new Error('nope'); e.code = 'CREDENTIAL_REJECTED'; throw e; })()""",
        )

        assertEquals("CREDENTIAL_REJECTED", (result as SyncResult.Error).code)
        bank.shutdown()
    }
}
