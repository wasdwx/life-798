package com.water.widget

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.BeforeClass
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLConnection
import java.net.URLStreamHandler
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class DeviceControlProtocolTest {
    private class RecordedConnection(url: URL, private val responseBody: String) : HttpURLConnection(url) {
        val headers = linkedMapOf<String, String>()
        val body = ByteArrayOutputStream()

        override fun setRequestProperty(key: String?, value: String?) {
            if (key != null && value != null) headers[key] = value
            super.setRequestProperty(key, value)
        }

        override fun getRequestProperty(key: String?): String? = headers[key]
        override fun getOutputStream(): OutputStream = body
        override fun getInputStream(): InputStream = ByteArrayInputStream(responseBody.toByteArray(Charsets.UTF_8))
        override fun getErrorStream(): InputStream? = null
        override fun getResponseCode(): Int = 200
        override fun getDate(): Long = System.currentTimeMillis()
        override fun connect() {}
        override fun disconnect() {}
        override fun usingProxy(): Boolean = false
    }

    companion object {
        private val requests = ConcurrentLinkedQueue<RecordedConnection>()
        private var installed = false

        @JvmStatic
        @BeforeClass
        fun installUrlInterceptor() {
            if (installed) return
            URL.setURLStreamHandlerFactory { protocol ->
                if (protocol == "http" || protocol == "https") {
                    object : URLStreamHandler() {
                        override fun openConnection(u: URL): URLConnection {
                            val response = when {
                                u.path.endsWith("/acc/view-info") ->
                                    """{"code":0,"data":{"id":"owner-0123456789"}}"""
                                else -> """{"code":0,"data":{}}"""
                            }
                            return RecordedConnection(u, response).also { requests.add(it) }
                        }
                    }
                } else {
                    null
                }
            }
            installed = true
        }
    }

    @Before
    fun resetState() {
        assumeTrue("需要配置 API_GATEWAY 才能运行协议测试", BuildConfig.API_GATEWAY.startsWith("http"))
        requests.clear()
        IlifeApi::class.java.getDeclaredField("appClockOffsetMillis").apply {
            isAccessible = true
            setLong(null, 0L)
        }
    }

    private fun awaitRequest(action: ((String?) -> Unit) -> Unit): RecordedConnection {
        val latch = CountDownLatch(1)
        action { latch.countDown() }
        assertTrue("请求超时", latch.await(5, TimeUnit.SECONDS))
        val first = requests.poll()
        assertTrue("未捕获到任何 HTTP 请求", first != null)
        return first!!
    }

    @Test
    fun appSmsLoginUses310OctSignatureAndMinimalBody() {
        val before = System.currentTimeMillis()
        val request = awaitRequest { done ->
            IlifeApi.login("13800000000", "123456", true) { _, err -> done(err) }
        }
        val after = System.currentTimeMillis()
        assertEquals("POST", request.requestMethod)
        assertTrue(request.url.path.endsWith("/acc/login"))
        val expected = listOf(before, after).map { "sign=" + ProtocolSign.login("13800000000", "123456", it) }
        assertTrue("Unexpected login query: ${request.url.query}", request.url.query in expected)
        assertEquals("1,1", request.getRequestProperty("ApplicationType"))
        assertEquals(OfficialProtocol.APP, request.getRequestProperty("VersionCode"))
        assertEquals(OfficialProtocol.APP_UA, request.getRequestProperty("User-Agent"))
        assertNull(request.getRequestProperty("Authorization"))
        val body = JSONObject(request.body.toString("UTF-8"))
        assertEquals(2, body.length())
        assertEquals("13800000000", body.getString("un"))
        assertEquals("123456", body.getString("authCode"))
        assertFalse(body.has("openCode"))
        assertFalse(body.has("cid"))
    }

    @Test
    fun devStartAndEndSyncClockAndSignWith310Protocol() {
        val beforeStart = System.currentTimeMillis()
        val lookup = awaitRequest { done ->
            IlifeApi.devStartWithToken("offline-app-token", "owner-0123456789", "device-01") { _, err -> done(err) }
        }
        val afterStart = System.currentTimeMillis()
        assertTrue(lookup.url.path.endsWith("/acc/view-info"))
        val startReq = requests.poll()!!
        assertEquals("GET", startReq.requestMethod)
        assertTrue(startReq.url.path.endsWith("/dev/start"))
        assertEquals("1,1", startReq.getRequestProperty("ApplicationType"))
        assertEquals(OfficialProtocol.APP, startReq.getRequestProperty("VersionCode"))
        assertEquals(OfficialProtocol.APP_UA, startReq.getRequestProperty("User-Agent"))
        assertEquals("offline-app-token", startReq.getRequestProperty("Authorization"))
        val startPrefix = "did=device-01&upgrade=true&ptype=91&rcp=false&cnt=1&sign="
        assertTrue(startReq.url.query.startsWith(startPrefix))
        val expectedStart = listOf(beforeStart, afterStart).map {
            ProtocolSign.device(
                linkedMapOf("did" to "device-01", "upgrade" to "true", "ptype" to "91", "rcp" to "false", "cnt" to "1"),
                "offline-app-token",
                "owner-0123456789",
                ProtocolSign.START,
                it
            )
        }
        assertTrue(startReq.url.query.removePrefix(startPrefix) in expectedStart)

        val beforeEnd = System.currentTimeMillis()
        val endLookup = awaitRequest { done ->
            IlifeApi.devEndWithToken("offline-app-token", "owner-0123456789", "device-01") { _, err -> done(err) }
        }
        val afterEnd = System.currentTimeMillis()
        val endReq = if (endLookup.url.path.endsWith("/acc/view-info")) requests.poll()!! else endLookup
        assertTrue(endReq.url.path.endsWith("/dev/end"))
        val endPrefix = "did=device-01&rcp=false&sign="
        assertTrue(endReq.url.query.startsWith(endPrefix))
        val expectedEnd = listOf(beforeEnd, afterEnd).map {
            ProtocolSign.device(
                linkedMapOf("did" to "device-01", "rcp" to "false"),
                "offline-app-token",
                "owner-0123456789",
                ProtocolSign.END,
                it
            )
        }
        assertTrue(endReq.url.query.removePrefix(endPrefix) in expectedEnd)
    }

    @Test
    fun appScoreSendUsesProtocolSignAnd310Headers() {
        val before = System.currentTimeMillis()
        val first = awaitRequest { done ->
            IlifeApi.scoreSendWithToken("offline-app-token", "owner-0123456789", "1705776998", 10, TaskPlatform.APP) { _, err ->
                done(err)
            }
        }
        val after = System.currentTimeMillis()
        val request = if (first.url.path.endsWith("/acc/view-info")) requests.poll()!! else first
        assertEquals("POST", request.requestMethod)
        assertTrue(request.url.path.endsWith("/acc/score/score-send"))
        assertEquals("1,1", request.getRequestProperty("ApplicationType"))
        assertEquals(OfficialProtocol.APP, request.getRequestProperty("VersionCode"))
        assertEquals(OfficialProtocol.APP_UA, request.getRequestProperty("User-Agent"))
        val expected = listOf(before, after).map {
            "sign=" + ProtocolSign.score("1705776998", "offline-app-token", "owner-0123456789", it) + "&s=1"
        }
        assertTrue("Unexpected score query: ${request.url.query}", request.url.query in expected)
    }

    @Test
    fun useScoreDeviceStatusAndScoreListFollowPlatformHeaders() {
        val upt = awaitRequest { done ->
            IlifeApi.setUseScore("offline-app-token", true) { _, err -> done(err) }
        }
        assertEquals("POST", upt.requestMethod)
        assertTrue(upt.url.path.endsWith("/acc/upt"))
        assertEquals(1, JSONObject(upt.body.toString("UTF-8")).getInt("useScore"))
        assertEquals(OfficialProtocol.APP, upt.getRequestProperty("VersionCode"))

        val status = awaitRequest { done ->
            IlifeApi.deviceStatus("offline-app-token", "device-01") { _, err -> done(err) }
        }
        assertEquals("GET", status.requestMethod)
        assertTrue(status.url.path.endsWith("/ui/app/dev/status"))
        assertEquals("did=device-01&more=false", status.url.query)
        assertEquals(OfficialProtocol.APP, status.getRequestProperty("VersionCode"))

        val appScores = awaitRequest { done ->
            IlifeApi.scoreLstWithToken("offline-app-token", true) { _, err -> done(err) }
        }
        assertEquals("1,1", appScores.getRequestProperty("ApplicationType"))
        assertEquals(OfficialProtocol.APP, appScores.getRequestProperty("VersionCode"))

        val miniScores = awaitRequest { done ->
            IlifeApi.scoreLstWithToken("offline-mini-token", false) { _, err -> done(err) }
        }
        assertEquals("1,5", miniScores.getRequestProperty("ApplicationType"))
        assertEquals(OfficialProtocol.MINI_TASK, miniScores.getRequestProperty("VersionCode"))
    }
}
