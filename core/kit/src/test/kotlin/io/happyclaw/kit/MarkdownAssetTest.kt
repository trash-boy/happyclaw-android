package io.happyclaw.kit

import kotlinx.coroutines.runBlocking
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.*
import org.junit.Test
import java.util.Base64

class MarkdownAssetTest {
    private val jid = "web:main#agent:wt-1"
    @Test fun relativeFilesUseMessageWorkspaceAndWorktreeSession() {
        for (path in listOf("output/停车 A.jpg", "./output/停车 A.jpg", "output/../output/停车 A.jpg")) {
            assertEquals(MarkdownAsset.Workspace("web:main", "wt-1", "output/停车 A.jpg"), MarkdownAsset.resolve(path, jid))
        }
        assertEquals(MarkdownAsset.Workspace("web:main", null, "A.jpg"), MarkdownAsset.resolve("A.jpg", "web:main"))
        assertNull(MarkdownAsset.resolve("A.jpg", null))
    }
    @Test fun webDoesNotMapAbsoluteOrProtocolRelativePathsToWorkspace() {
        for (path in listOf("/workspace/group/output/A.jpg", "/absolute/workspace/output/A.jpg", "//cdn.example/A.jpg", "file:///etc/file", "javascript:x")) assertNull(MarkdownAsset.resolve(path, jid))
        assertEquals(MarkdownAsset.Remote("https://example.test/停车 A.jpg?size=2"), MarkdownAsset.resolve("https://example.test/停车 A.jpg?size=2", jid))
        assertTrue(MarkdownAsset.resolve("http://example.test/A.jpg", jid) is MarkdownAsset.Remote)
        assertTrue(MarkdownAsset.resolve("data:image/png;base64,YQ==", jid) is MarkdownAsset.Inline)
    }
    @Test fun preventsEscapingIncludingPercentEncodedTraversal() {
        for (path in listOf("../A.jpg", "./../../A.jpg", "output/../../A.jpg", "%2e%2e/A.jpg", "a/../../../A.jpg", "a\\..\\A.jpg", "a%00.jpg")) assertNull(path, MarkdownAsset.resolve(path, jid))
    }
    @Test fun encodesUnicodeSpacesAndSessionWithoutLosingBasePrefix() {
        val asset = MarkdownAsset.resolve("./output/%E5%81%9C%E8%BD%A6%20A.jpg", jid) as MarkdownAsset.Workspace
        val url = asset.fileUrl("https://example.test/proxy/".toHttpUrl())
        assertEquals("/proxy/api/groups/web:main/files/download/" + Base64.getUrlEncoder().withoutPadding().encodeToString("output/停车 A.jpg".toByteArray()), url.encodedPath)
        assertEquals("wt-1", url.queryParameter("agentId"))
        assertEquals("%FF中", MarkdownAsset.decodePath("%FF%E4%B8%AD"))
        assertEquals("output/a+b%2F%3F.jpg", (MarkdownAsset.resolve("output/a+b%2F%3F.jpg", jid) as MarkdownAsset.Workspace).path)
    }
    @Test fun queryAndFragmentRulesMatchWebImagesAndLinks() {
        assertEquals("A.jpg?raw=1#part", (MarkdownAsset.resolve("A.jpg?raw=1#part", jid) as MarkdownAsset.Workspace).path)
        assertEquals("A.jpg", (MarkdownAsset.resolve("A.jpg?raw=1#part", jid, link = true) as MarkdownAsset.Workspace).path)
        assertNull(MarkdownAsset.resolve("#part", jid, link = true))
        assertTrue(MarkdownAsset.isImage("output/A.JPG?raw=1"))
        assertFalse(MarkdownAsset.isImage("report.pdf"))
    }
    @Test fun binaryRequestsUseBearerOrCookieOnlyForWorkspaceAndKeepBasePath() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            HappyClawApiClient(server.url("/proxy").toString(), "secret").use { api ->
                val asset = MarkdownAsset.resolve("output/停车 A.jpg", jid)!!
                server.enqueue(MockResponse().setBody("image-bytes"))
                assertEquals("image-bytes", api.fetchMarkdownAsset(asset).decodeToString())
                val request = server.takeRequest()
                assertTrue(request.path!!.startsWith("/proxy/api/groups/web:main/files/download/"))
                assertEquals("wt-1", request.requestUrl!!.queryParameter("agentId"))
                assertEquals("Bearer secret", request.getHeader("Authorization"))
                api.setSessionToken("cookie:happyclaw_session=legacy")
                server.enqueue(MockResponse().setBody("legacy"))
                api.fetchMarkdownAsset(asset)
                val legacy = server.takeRequest()
                assertNull(legacy.getHeader("Authorization")); assertEquals("happyclaw_session=legacy", legacy.getHeader("Cookie"))
                server.enqueue(MockResponse().setBody("remote"))
                api.fetchMarkdownAsset(MarkdownAsset.Remote(server.url("/remote%20%E4%B8%AD.jpg?x=1").toString()))
                val remote = server.takeRequest()
                assertNull(remote.getHeader("Authorization")); assertNull(remote.getHeader("Cookie"))
                assertEquals("1", remote.requestUrl!!.queryParameter("x"))
            }
        }
    }
    @Test fun inlineDataSupportsBase64AndRawBinaryEscapes() {
        assertArrayEquals(byteArrayOf(-1, -40, -1), decodeMarkdownInlineImage("data:image/jpeg,%FF%D8%FF"))
        assertArrayEquals("中+".toByteArray(), decodeMarkdownInlineImage("data:image/png,%E4%B8%AD+"))
        assertArrayEquals(byteArrayOf(97), decodeMarkdownInlineImage("data:image/png;base64,YQ=="))
        for (uri in listOf("data:text/plain;base64,YQ==", "data:image/png,%", "data:image/png;base64,??")) {
            try { decodeMarkdownInlineImage(uri); fail("Expected invalid data rejection") } catch (_: IllegalArgumentException) { }
        }
    }
    @Test fun boundsUnknownLengthChunkedDownloads() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            server.enqueue(MockResponse().setChunkedBody(okio.Buffer().write(ByteArray(MarkdownAsset.MAX_BYTES + 1)), 8192))
            HappyClawApiClient(server.url("/").toString(), "secret").use { api ->
                try { api.fetchMarkdownAsset(MarkdownAsset.Workspace("w", null, "a.jpg")); fail("Expected size rejection") }
                catch (_: IllegalArgumentException) { }
            }
        }
    }
    @Test fun rejectsOversizeErrorsAndWorkspaceRedirectsAndDecodesInlineWithoutNetwork() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            HappyClawApiClient(server.url("/").toString(), "secret").use { api ->
                val asset = MarkdownAsset.Workspace("w", "s", "a.jpg")
                for (response in listOf(MockResponse().setResponseCode(404), MockResponse().setHeader("Content-Length", MarkdownAsset.MAX_BYTES + 1), MockResponse().setResponseCode(302).setHeader("Location", server.url("/elsewhere")))) {
                    server.enqueue(response)
                    try { api.fetchMarkdownAsset(asset); fail("Expected failure") } catch (_: Exception) { }
                    server.takeRequest()
                }
                assertEquals("a", api.fetchMarkdownAsset(MarkdownAsset.Inline("data:image/png;base64,YQ==")).decodeToString())
                assertEquals(3, server.requestCount)
            }
        }
    }
}
