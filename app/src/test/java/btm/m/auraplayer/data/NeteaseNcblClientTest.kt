package btm.m.auraplayer.data

import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetAddress

class NeteaseNcblClientTest {
    @Test
    fun chacha20MatchesRfc8439Vector() {
        val plaintext = (
            "Ladies and Gentlemen of the class of '99: If I could offer you only one tip " +
                "for the future, sunscreen would be it."
            ).toByteArray(Charsets.UTF_8)
        val cipher = NeteaseNcblClient.chacha20(
            key = ByteArray(32) { it.toByte() },
            counter = 1,
            nonce = hex("000000000000004a00000000"),
            data = plaintext,
        )
        assertEquals(
            "6e2e359a2568f98041ba0728dd0d6981e97e7aec1d4360c20a27afccfd9fae0bf91b65c5524733ab8f593dabcd62b357" +
                "1639d624e65152ab8f530c359f0861d807ca0dbf500d6a6156a38e088a22b65e52bc514d16ccf806818ce91ab7793736" +
                "5af90bbf74a35be6b40b8eedf2785e42874d",
            cipher.toHex(),
        )
    }

    @Test
    fun zstdRawFrameHandlesEmptyAndMultiBlockInputs() {
        assertEquals("28b52ffda000000000010000", NeteaseNcblClient.zstdRawFrame(ByteArray(0)).toHex())

        val input = ByteArray(128 * 1024 + 1) { it.toByte() }
        val frame = NeteaseNcblClient.zstdRawFrame(input)
        assertEquals(9 + 3 + 128 * 1024 + 3 + 1, frame.size)
        assertEquals((128 * 1024) shl 3, readUInt24(frame, 9))
        assertEquals(1 or (1 shl 3), readUInt24(frame, 9 + 3 + 128 * 1024))
        assertArrayEquals(byteArrayOf(input.last()), frame.copyOfRange(frame.size - 1, frame.size))
    }

    @Test
    fun encryptNcblMatchesReferenceVectorByteForByte() {
        val meta = """{"MUSIC_U":"token","os":"pc"}"""
        val body = "1700000000\u0001_plv\u0001{\"id\":\"186016\"}"
        val encoded = NeteaseNcblClient.encryptNcbl(
            meta = meta,
            body = body,
            keyAOverride = ByteArray(32) { (0xB0 + it).toByte() },
            uuidOverride = ByteArray(16) { (0x10 + it).toByte() },
            baseSeqOverride = 0x1234,
        )
        assertEquals(
            "4e43424c030000006700101112131415161718191a1b1c1d1e1f8238dfd506a64b25dc872decedbb447490dce212e2ef" +
                "46ebb6c04ee5d3ba1fa634120000341200003100000043431d004368db6703e23931643487b5fb8b956d298eec593ab0" +
                "8242d0de76b3942b00341200006ee8edbc902a0296698d9f4bbc210ac9dcc279070781ad55a42ff615569d34858a5e00" +
                "a91e916173adb484",
            encoded.toHex(),
        )
    }

    @Test
    fun sanitizeDeviceNameAndDeriveDeviceIdAreStable() {
        assertEquals(NeteaseNcblClient.DEFAULT_DEVICE_NAME, NeteaseNcblClient.sanitizeDeviceName("  \n\t  "))
        assertEquals("Phone X", NeteaseNcblClient.sanitizeDeviceName("  Phone\u0000 X\n"))
        val longWithSurrogate = "a".repeat(31) + "\uD83D\uDE00"
        assertEquals(31, NeteaseNcblClient.sanitizeDeviceName(longWithSurrogate).length)

        val id1 = NeteaseNcblClient.deriveDeviceId("token-a", "Pixel")
        val id2 = NeteaseNcblClient.deriveDeviceId("token-a", "Pixel")
        val id3 = NeteaseNcblClient.deriveDeviceId("token-a", "Xiaomi")
        assertEquals(32, id1.length)
        assertEquals(id1, id2)
        assertFalse(id1 == id3)
    }

    @Test
    fun buildCookieHeaderEncodesNonAsciiDeviceNameAndPreservesNnidComma() {
        val profile = NeteaseNcblClient.buildProfile(
            cookies = emptyMap(),
            musicU = "tok",
            deviceId = "ABCDEF1234567890ABCDEF1234567890",
            deviceName = "一加 15",
            nowMs = 1_700_000_000_123L,
        )
        val header = NeteaseNcblClient.buildCookieHeader(profile)
        assertTrue(header.contains("_ntes_nnid=,"))
        assertTrue(header.contains("mode=%E4%B8%80%E5%8A%A0%2015"))
        assertTrue(header.contains("os=pc"))
        assertTrue(header.contains("appver=3.1.35.205293"))
        assertTrue(header.contains("__remember_me=true"))
    }

    @Test
    fun scrobbleV1NamesDeviceOnceAndUploadsPlvThenPldWithMultipartFormData() {
        val server = MockWebServer().apply { start(InetAddress.getByName("127.0.0.1"), 0) }
        val base = "http://127.0.0.1:${server.port}"
        val client = OkHttpClient()
        val namingCache = NeteaseNcblClient.DeviceNamingCache()
        val deviceName = "一加 15"
        val expectedDeviceId = NeteaseNcblClient.deriveDeviceId("test-token", deviceName)
        try {
            // First call verifies request order & headers with dynamic file acceptance using dispatcher
            server.dispatcher = object : okhttp3.mockwebserver.Dispatcher() {
                override fun dispatch(request: okhttp3.mockwebserver.RecordedRequest): MockResponse {
                    return if (request.path == "/eapi/deviceinfo/center/upload") {
                        MockResponse().setBody("""{"code":200}""")
                    } else {
                        val rawBody = request.body.readUtf8()
                        val fileName = rawBody.substringAfter("filename=\"").substringBefore('"')
                        MockResponse().setBody("""{"code":200,"data":{"successfiles":["$fileName"]}}""")
                    }
                }
            }

            val result1 = NeteaseNcblClient.scrobbleV1(
                client = client,
                rawCookie = "MUSIC_U=test-token; __csrf=csrf1",
                songId = 186016L,
                playedSec = 200,
                totalSec = 240,
                sourceId = "1001",
                deviceName = deviceName,
                uploadOrigin = base,
                eapiOrigin = base,
                nowMs = 1_700_000_000_123L,
                namingCache = namingCache,
            )
            assertEquals(200, result1.getInt("code"))

            val nameReq = server.takeRequest()
            val plvReq = server.takeRequest()
            val pldReq = server.takeRequest()
            assertEquals("/eapi/deviceinfo/center/upload", nameReq.path)
            assertEquals("/api/clientlog/encrypt/upload?multiupload=true", plvReq.path)
            assertEquals("/api/clientlog/encrypt/upload?multiupload=true", pldReq.path)

            listOf(plvReq, pldReq).forEach { req ->
                val cookie = req.getHeader("Cookie").orEmpty()
                assertTrue(cookie.contains("deviceId=$expectedDeviceId"))
                assertTrue(cookie.contains("mode=%E4%B8%80%E5%8A%A0%2015"))
                assertTrue(cookie.contains("os=pc"))
                val bodyText = req.body.readUtf8()
                assertTrue(bodyText.contains("Content-Type: multipart/form-data"))
            }

            // Second upload with same deviceId must skip device naming
            NeteaseNcblClient.scrobbleV1(
                client = client,
                rawCookie = "MUSIC_U=test-token; __csrf=csrf1",
                songId = 186016L,
                playedSec = 180,
                totalSec = 240,
                sourceId = "1001",
                deviceName = deviceName,
                uploadOrigin = base,
                eapiOrigin = base,
                nowMs = 1_700_000_010_000L,
                namingCache = namingCache,
            )
            assertEquals("/api/clientlog/encrypt/upload?multiupload=true", server.takeRequest().path)
            assertEquals("/api/clientlog/encrypt/upload?multiupload=true", server.takeRequest().path)
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun deviceNamingFailureDoesNotBlockUploadsAndUsesCooldown() {
        val server = MockWebServer().apply { start(InetAddress.getByName("127.0.0.1"), 0) }
        val base = "http://127.0.0.1:${server.port}"
        val client = OkHttpClient()
        val namingCache = NeteaseNcblClient.DeviceNamingCache()
        val deviceId = NeteaseNcblClient.deriveDeviceId("test-token", "TestPhone")
        try {
            server.dispatcher = object : okhttp3.mockwebserver.Dispatcher() {
                override fun dispatch(request: okhttp3.mockwebserver.RecordedRequest): MockResponse {
                    return if (request.path == "/eapi/deviceinfo/center/upload") {
                        MockResponse().setBody("""{"code":400,"message":"error"}""")
                    } else {
                        val rawBody = request.body.readUtf8()
                        val fileName = rawBody.substringAfter("filename=\"").substringBefore('"')
                        MockResponse().setBody("""{"code":200,"data":{"successfiles":["$fileName"]}}""")
                    }
                }
            }
            val nowMs = 1_700_000_000_123L
            NeteaseNcblClient.scrobbleV1(
                client = client,
                rawCookie = "MUSIC_U=test-token",
                songId = 42L,
                playedSec = 60,
                totalSec = 120,
                sourceId = "42",
                deviceName = "TestPhone",
                uploadOrigin = base,
                eapiOrigin = base,
                nowMs = nowMs,
                namingCache = namingCache,
            )
            assertEquals("/eapi/deviceinfo/center/upload", server.takeRequest().path)
            assertEquals("/api/clientlog/encrypt/upload?multiupload=true", server.takeRequest().path)
            assertEquals("/api/clientlog/encrypt/upload?multiupload=true", server.takeRequest().path)
            assertFalse(namingCache.shouldName(deviceId, nowMs))
            assertTrue(namingCache.shouldName(deviceId, nowMs + 60L * 60L * 1000L))
        } finally {
            server.shutdown()
        }
    }

    private fun readUInt24(bytes: ByteArray, offset: Int): Int =
        (bytes[offset].toInt() and 0xff) or
            ((bytes[offset + 1].toInt() and 0xff) shl 8) or
            ((bytes[offset + 2].toInt() and 0xff) shl 16)

    private fun hex(value: String): ByteArray =
        ByteArray(value.length / 2) { value.substring(it * 2, it * 2 + 2).toInt(16).toByte() }

    private fun ByteArray.toHex(): String =
        joinToString("") { "%02x".format(it.toInt() and 0xff) }
}
