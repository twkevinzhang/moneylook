package tw.kevinzhang.marketplace

import com.google.gson.Gson
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class GitHubMarketplaceClientTest {
    private val revision = "0123456789abcdef0123456789abcdef01234567"
    private val requests = mutableListOf<String>()
    private val manifest = """{"id":"tw.example","name":"範例","version":2,"versionName":"2.0.0","description":"",
        "credential":{"fields":[{"key":"user","label":"帳號","type":"text","required":true,"summary":true}]},
        "syncTrigger":{"scriptPath":"s.js"}}"""

    private fun client(bodyFor: (String) -> String?) = GitHubMarketplaceClient(
        OkHttpClient.Builder().addInterceptor(Interceptor { chain ->
            val request = chain.request()
            requests += request.url.encodedPath
            val body = bodyFor(request.url.encodedPath)
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1)
                .code(if (body == null) 404 else 200).message("x")
                .body((body ?: "").toResponseBody()).build()
        }).build(),
        Gson(),
    )

    @Test
    fun `canonical url accepts only github dot com repositories`() {
        val client = client { null }
        assertEquals("https://github.com/o/r", client.canonicalRepoUrl("https://github.com/o/r/"))
        assertEquals("https://github.com/o/r", client.canonicalRepoUrl("https://github.com/o/r.git"))
        listOf(
            "http://github.com/o/r",
            "https://gitlab.com/o/r",
            "https://raw.githubusercontent.com/o/r/main",
            "https://github.com/o/r/tree/main",
            "https://user@github.com/o/r",
        ).forEach { url ->
            try {
                client.canonicalRepoUrl(url)
                fail("accepted $url")
            } catch (_: IllegalArgumentException) {
            }
        }
    }

    @Test
    fun `pinned url requires a full commit sha`() {
        val client = client { null }
        assertEquals(
            "https://raw.githubusercontent.com/o/r/$revision",
            client.pinnedRepoUrl("https://github.com/o/r", revision),
        )
        try {
            client.pinnedRepoUrl("https://github.com/o/r", "main")
            fail("accepted a branch name")
        } catch (_: IllegalArgumentException) {
        }
    }

    @Test
    fun `an extension is fetched from the commit the default branch resolved to`() {
        val client = client { path ->
            when (path) {
                "/repos/o/r/git/ref/heads/main" -> """{"object":{"sha":"$revision"}}"""
                "/o/r/$revision/index.min.json" -> """[{"id":"tw.example","name":"範例","version":2,"versionName":"2.0.0","path":"tw.example"}]"""
                "/o/r/$revision/tw.example/manifest.json" -> manifest
                "/o/r/$revision/tw.example/s.js" -> "run()"
                else -> null
            }
        }
        val repo = "https://github.com/o/r"
        assertEquals("tw.example", client.fetchIndex(repo).single().id)
        val fetched = client.fetchExtension(repo, "tw.example")
        assertEquals(revision, fetched.revision)
        assertEquals("run()", fetched.script.toString(Charsets.UTF_8))
        assertEquals("run()".toByteArray().sha256(), fetched.scriptSha256)
        assertTrue(requests.none { it.contains("/main/") })
    }

    @Test
    fun `an unsafe script path in the manifest is refused`() {
        val client = client { path ->
            when {
                path.endsWith("manifest.json") -> manifest.replace("s.js", "../x.js")
                else -> null
            }
        }
        try {
            client.fetchExtension("https://raw.githubusercontent.com/o/r/$revision", "tw.example")
            fail("accepted a path outside the extension")
        } catch (_: IllegalArgumentException) {
        }
    }
}
