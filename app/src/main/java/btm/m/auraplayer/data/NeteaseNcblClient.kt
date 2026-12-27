// NCBL v3 telemetry encryption and upload following NeteaseCloudMusicApiEnhanced/api-enhanced.
package btm.m.auraplayer.data

import okhttp3.FormBody
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.math.BigInteger
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Locale
import java.util.UUID

internal object NeteaseNcblClient {
    private const val UPLOAD_URL = "https://clientlog3.music.163.com/api/clientlog/encrypt/upload?multiupload=true"
    private const val DEVICE_NAME_PATH = "/api/deviceinfo/center/upload"
    private const val DEFAULT_EAPI_ORIGIN = "https://interfacepc.music.163.com"
    internal const val DEFAULT_DEVICE_NAME = "AuraPlayer"

    private const val DESKTOP_APP_VERSION = "3.1.35"
    private const val DESKTOP_VERSION_CODE = "205293"
    private const val DESKTOP_OS_VERSION = "Microsoft-Windows-10-Professional-build-19045-64bit"
    private const val DESKTOP_CHANNEL = "netease"
    private const val DESKTOP_USER_AGENT =
        "Mozilla/5.0 (Windows NT 10.0; WOW64) AppleWebKit/537.36 (KHTML, like Gecko) Safari/537.36 Chrome/91.0.4472.164 NeteaseMusicDesktop/$DESKTOP_APP_VERSION"

    private const val DEVICE_NAME_MAX_LENGTH = 32
    private const val DEVICE_ID_SALT = "auraplayer-scrobble-device:"
    private const val DEVICE_NAME_RETRY_MS = 60L * 60L * 1000L

    private const val NCBL_VERSION = 3
    private const val HEADER_FIXED_LEN = 70
    private const val META_BLOCK_TYPE = 0x4343
    private const val DEFAULT_MAX_FRAME = 0x8000
    private const val ZSTD_BLOCK_MAX = 128 * 1024
    private const val MAX_BODY_SIZE = 512 * 1024
    private const val FIELD_SEP = "\u0001"
    private const val COOKIE_HEX_DIGITS = "0123456789ABCDEF"
    private const val COOKIE_UNRESERVED = "-_.!~*'()"
    private const val UPPER_HEX_DIGITS = "0123456789ABCDEF"

    private val SIGMA = intArrayOf(0x61707865, 0x3320646e, 0x79622d32, 0x6b206574)
    private val RSA_N = BigInteger("fd90bd466ff9bc8a3fec2fbcf263b90d5c564879fa5d7aab89b31c1d5cb4139d", 16)
    private val RSA_E = BigInteger.valueOf(65537L)
    private val random = SecureRandom()
    private val deviceNaming = DeviceNamingCache()

    internal class DeviceNamingCache(private val retryAfterMs: Long = DEVICE_NAME_RETRY_MS) {
        private var namedDeviceId: String? = null
        private var failedDeviceId: String? = null
        private var failedAtMs = 0L

        @Synchronized
        fun shouldName(deviceId: String, nowMs: Long): Boolean {
            if (namedDeviceId == deviceId) return false
            val sinceFailure = nowMs - failedAtMs
            return failedDeviceId != deviceId || sinceFailure < 0L || sinceFailure >= retryAfterMs
        }

        @Synchronized
        fun record(deviceId: String, named: Boolean, nowMs: Long) {
            if (named) {
                namedDeviceId = deviceId
                failedDeviceId = null
            } else {
                failedDeviceId = deviceId
                failedAtMs = nowMs
            }
        }
    }

    internal fun sanitizeDeviceName(raw: String): String {
        val printable = raw.filterNot { it.isISOControl() }.trim()
        if (printable.isEmpty()) return DEFAULT_DEVICE_NAME
        if (printable.length <= DEVICE_NAME_MAX_LENGTH) return printable
        val end = if (printable[DEVICE_NAME_MAX_LENGTH - 1].isHighSurrogate()) {
            DEVICE_NAME_MAX_LENGTH - 1
        } else {
            DEVICE_NAME_MAX_LENGTH
        }
        return printable.substring(0, end).trimEnd().ifEmpty { DEFAULT_DEVICE_NAME }
    }

    internal fun deriveDeviceId(musicU: String, deviceName: String): String {
        val digest = MessageDigest.getInstance("SHA-256")
            .digest((DEVICE_ID_SALT + deviceName + '\u0000' + musicU).toByteArray(Charsets.UTF_8))
        return buildString(32) {
            for (index in 0 until 16) {
                val value = digest[index].toInt() and 0xff
                append(UPPER_HEX_DIGITS[value ushr 4]).append(UPPER_HEX_DIGITS[value and 0x0f])
            }
        }
    }

    fun scrobbleV1(
        client: OkHttpClient,
        rawCookie: String,
        songId: Long,
        playedSec: Int,
        totalSec: Int,
        sourceId: String,
        sourceName: String = "list",
        @Suppress("UNUSED_PARAMETER") bitrateKbps: Int = 320,
        @Suppress("UNUSED_PARAMETER") level: String = "exhigh",
        endReason: String = "playend",
        uploadOrigin: String = "https://clientlog3.music.163.com",
        deviceName: String = DEFAULT_DEVICE_NAME,
        eapiOrigin: String = DEFAULT_EAPI_ORIGIN,
        nowMs: Long = System.currentTimeMillis(),
        namingCache: DeviceNamingCache = deviceNaming,
    ): JSONObject {
        val cookies = parseCookies(rawCookie)
        val musicU = cookies["MUSIC_U"].orEmpty()
        if (musicU.isBlank()) throw CloudApiException(401, "MISSING_MUSIC_U")

        val safePlayed = playedSec.coerceAtLeast(1)
        val safeTotal = totalSec.coerceAtLeast(safePlayed)
        val resolvedSourceId = sourceId.ifBlank { songId.toString() }
        val resolvedSourceName = sourceName.ifBlank { "list" }
        val resolvedDeviceName = sanitizeDeviceName(deviceName)
        val deviceId = deriveDeviceId(musicU, resolvedDeviceName)
        val csrf = cookies["__csrf"].orEmpty()

        nameDeviceIfNeeded(
            client = client,
            eapiOrigin = eapiOrigin,
            musicU = musicU,
            csrf = csrf,
            deviceId = deviceId,
            deviceName = resolvedDeviceName,
            nowMs = nowMs,
            namingCache = namingCache,
        )

        val profile = buildProfile(cookies, musicU, deviceId, resolvedDeviceName, nowMs)
        val metaJson = JSONObject().apply {
            profile.forEach { (key, value) -> put(key, value) }
        }.toString()
        val cookieHeader = buildCookieHeader(profile)

        val nowSec = nowMs / 1000L
        val plvJson = buildPlv(
            songId = songId,
            sourceId = resolvedSourceId,
            sourceName = resolvedSourceName,
            totalSec = safeTotal,
        )
        val pldJson = buildPld(
            songId = songId,
            sourceId = resolvedSourceId,
            sourceName = resolvedSourceName,
            playedSec = safePlayed.coerceAtMost(safeTotal),
            totalSec = safeTotal,
            endReason = endReason.ifBlank { "playend" },
        )

        val plvBody = "${nowSec}${FIELD_SEP}_plv${FIELD_SEP}$plvJson"
        val pldBody = "${nowSec}${FIELD_SEP}_pld${FIELD_SEP}$pldJson"
        val uploadUrl = if (uploadOrigin == "https://clientlog3.music.163.com") {
            UPLOAD_URL
        } else {
            uploadOrigin.trimEnd('/') + "/api/clientlog/encrypt/upload?multiupload=true"
        }

        val plvResult = upload(client, uploadUrl, metaJson, plvBody, cookieHeader)
        if (!plvResult.first) throw CloudApiException(plvResult.second.optInt("code", 500), "NCBL_PLV_FAILED")

        val pldResult = upload(client, uploadUrl, metaJson, pldBody, cookieHeader)
        if (!pldResult.first) throw CloudApiException(pldResult.second.optInt("code", 500), "NCBL_PLD_FAILED")

        return JSONObject()
            .put("code", 200)
            .put("data", "ok")
    }

    internal fun encryptNcbl(
        meta: String,
        body: String,
        keyAOverride: ByteArray? = null,
        uuidOverride: ByteArray? = null,
        baseSeqOverride: Int? = null,
    ): ByteArray {
        val metaBytes = meta.toByteArray(Charsets.UTF_8)
        val bodyBytes = body.toByteArray(Charsets.UTF_8)
        require(bodyBytes.size <= MAX_BODY_SIZE) { "NCBL body too large" }

        val keyA = keyAOverride?.copyOf() ?: ByteArray(32).also(random::nextBytes)
        require(keyA.size == 32) { "invalid NCBL keyA" }
        if ((keyA[0].toInt() and 0xff) >= 0xa3) keyA[0] = 0xa2.toByte()
        val keyB = rsaWrap(keyA)

        val uuid = uuidOverride?.copyOf() ?: ByteArray(16).also {
            random.nextBytes(it)
            it[6] = ((it[6].toInt() and 0x0f) or 0x40).toByte()
            it[8] = ((it[8].toInt() and 0x3f) or 0x80).toByte()
        }
        require(uuid.size == 16) { "invalid NCBL uuid" }

        val nonce = uuid.copyOfRange(0, 12)
        val counter = readIntLE(uuid, 12) ushr 2
        val baseSeq = baseSeqOverride ?: (random.nextInt(0x10000) and 0xffff)
        require(baseSeq in 0..0xffff) { "NCBL sequence must fit in 16 bits" }

        val metaCipher = chacha20(keyB, counter, nonce, metaBytes)
        val metaBlock = ByteBuffer.allocate(4 + metaCipher.size).order(ByteOrder.LITTLE_ENDIAN).apply {
            putShort(META_BLOCK_TYPE.toShort())
            putShort(metaCipher.size.toShort())
            put(metaCipher)
        }.array()
        val headerLen = HEADER_FIXED_LEN + metaBlock.size
        require(headerLen <= 0xffff) { "NCBL meta too large" }

        val compressed = zstdRawFrame(bodyBytes)
        val trailingOut = ByteArrayOutputStream()
        var seq = baseSeq
        var offset = 0
        while (offset < compressed.size || offset == 0) {
            val end = minOf(offset + DEFAULT_MAX_FRAME, compressed.size)
            val slice = compressed.copyOfRange(offset, end)
            val cipher = chacha20(keyA, counter, nonce, slice)
            val frameHead = ByteBuffer.allocate(6).order(ByteOrder.LITTLE_ENDIAN).apply {
                putShort(cipher.size.toShort())
                putInt(seq)
            }.array()
            trailingOut.write(frameHead)
            trailingOut.write(cipher)
            seq++
            if (compressed.isEmpty()) break
            offset += DEFAULT_MAX_FRAME
        }
        val trailing = trailingOut.toByteArray()
        val frameCount = seq - baseSeq

        val header = ByteBuffer.allocate(HEADER_FIXED_LEN).order(ByteOrder.LITTLE_ENDIAN).apply {
            put("NCBL".toByteArray(Charsets.US_ASCII))
            putInt(NCBL_VERSION)
            putShort(headerLen.toShort())
            put(uuid)
            put(keyB)
            putInt(baseSeq)
            putInt(baseSeq + frameCount - 1)
            putInt(trailing.size)
        }.array()

        return ByteArray(header.size + metaBlock.size + trailing.size).apply {
            System.arraycopy(header, 0, this, 0, header.size)
            System.arraycopy(metaBlock, 0, this, header.size, metaBlock.size)
            System.arraycopy(trailing, 0, this, header.size + metaBlock.size, trailing.size)
        }
    }

    /**
     * Wraps [input] in a valid RFC 8878 Zstandard frame using raw blocks only.
     * NetEase clientlog3 acknowledges gzip bodies with HTTP 200 but silently drops them;
     * Zstd frames are required for plays to be counted in official listening reports.
     */
    internal fun zstdRawFrame(input: ByteArray): ByteArray {
        val chunks = if (input.isEmpty()) {
            listOf(ByteArray(0))
        } else {
            ArrayList<ByteArray>((input.size + ZSTD_BLOCK_MAX - 1) / ZSTD_BLOCK_MAX).apply {
                var start = 0
                while (start < input.size) {
                    val end = minOf(start + ZSTD_BLOCK_MAX, input.size)
                    add(input.copyOfRange(start, end))
                    start = end
                }
            }
        }
        val totalSize = 4 + 1 + 4 + chunks.sumOf { 3 + it.size }
        val buffer = ByteBuffer.allocate(totalSize).order(ByteOrder.LITTLE_ENDIAN).apply {
            putInt(0xFD2FB528.toInt())
            // Single_Segment_flag = 1, Frame_Content_Size_flag = 2 (4-byte FCS, no window descriptor)
            put(0xA0.toByte())
            putInt(input.size)
            chunks.forEachIndexed { index, chunk ->
                val last = if (index == chunks.lastIndex) 1 else 0
                val blockHeader = last or (chunk.size shl 3)
                put((blockHeader and 0xff).toByte())
                put(((blockHeader ushr 8) and 0xff).toByte())
                put(((blockHeader ushr 16) and 0xff).toByte())
                put(chunk)
            }
        }
        return buffer.array()
    }

    internal fun rsaWrap(keyA: ByteArray): ByteArray {
        val wrapped = BigInteger(1, keyA).modPow(RSA_E, RSA_N).toByteArray()
        val out = ByteArray(32)
        val srcStart = if (wrapped.size > 32) wrapped.size - 32 else 0
        val copyLen = minOf(wrapped.size, 32)
        System.arraycopy(wrapped, srcStart, out, 32 - copyLen, copyLen)
        return out
    }

    internal fun chacha20(key: ByteArray, counter: Int, nonce: ByteArray, data: ByteArray): ByteArray {
        val out = ByteArray(data.size)
        var offset = 0
        while (offset < data.size) {
            val block = chachaBlock(key, counter + (offset ushr 6), nonce)
            val end = minOf(offset + 64, data.size)
            for (i in offset until end) {
                out[i] = (data[i].toInt() xor block[i - offset].toInt()).toByte()
            }
            offset += 64
        }
        return out
    }

    private fun chachaBlock(key: ByteArray, counter: Int, nonce: ByteArray): ByteArray {
        val state = IntArray(16)
        state[0] = SIGMA[0]
        state[1] = SIGMA[1]
        state[2] = SIGMA[2]
        state[3] = SIGMA[3]
        for (i in 0 until 8) state[4 + i] = readIntLE(key, i * 4)
        state[12] = counter
        state[13] = readIntLE(nonce, 0)
        state[14] = readIntLE(nonce, 4)
        state[15] = readIntLE(nonce, 8)

        val work = state.copyOf()
        repeat(10) {
            quarterRound(work, 0, 4, 8, 12)
            quarterRound(work, 1, 5, 9, 13)
            quarterRound(work, 2, 6, 10, 14)
            quarterRound(work, 3, 7, 11, 15)
            quarterRound(work, 0, 5, 10, 15)
            quarterRound(work, 1, 6, 11, 12)
            quarterRound(work, 2, 7, 8, 13)
            quarterRound(work, 3, 4, 9, 14)
        }
        val out = ByteBuffer.allocate(64).order(ByteOrder.LITTLE_ENDIAN)
        for (i in 0 until 16) out.putInt(work[i] + state[i])
        return out.array()
    }

    private fun quarterRound(s: IntArray, a: Int, b: Int, c: Int, d: Int) {
        s[a] += s[b]; s[d] = Integer.rotateLeft(s[d] xor s[a], 16)
        s[c] += s[d]; s[b] = Integer.rotateLeft(s[b] xor s[c], 12)
        s[a] += s[b]; s[d] = Integer.rotateLeft(s[d] xor s[a], 8)
        s[c] += s[d]; s[b] = Integer.rotateLeft(s[b] xor s[c], 7)
    }

    private fun readIntLE(bytes: ByteArray, offset: Int): Int =
        (bytes[offset].toInt() and 0xff) or
            ((bytes[offset + 1].toInt() and 0xff) shl 8) or
            ((bytes[offset + 2].toInt() and 0xff) shl 16) or
            ((bytes[offset + 3].toInt() and 0xff) shl 24)

    private fun nameDeviceIfNeeded(
        client: OkHttpClient,
        eapiOrigin: String,
        musicU: String,
        csrf: String,
        deviceId: String,
        deviceName: String,
        nowMs: Long,
        namingCache: DeviceNamingCache,
    ) {
        if (!namingCache.shouldName(deviceId, nowMs)) return
        val named = try {
            val requestId = "${nowMs}_${random.nextInt(10_000).toString().padStart(4, '0')}"
            val headerMap = linkedMapOf(
                "osver" to DESKTOP_OS_VERSION,
                "deviceId" to deviceId,
                "os" to "pc",
                "appver" to "$DESKTOP_APP_VERSION.$DESKTOP_VERSION_CODE",
                "versioncode" to "140",
                "mobilename" to deviceName,
                "buildver" to (nowMs / 1000L).toString(),
                "resolution" to "1920x1080",
                "__csrf" to csrf,
                "channel" to DESKTOP_CHANNEL,
                "requestId" to requestId,
                "MUSIC_U" to musicU,
            )
            val headerJson = JSONObject().apply {
                headerMap.forEach { (key, value) -> put(key, value) }
            }
            val payload = JSONObject()
                .put("deviceName", deviceName)
                .put("header", headerJson)
                .put("e_r", false)
            val encrypted = NeteaseCrypto.eapi(DEVICE_NAME_PATH, payload.toString())
            val formBody = FormBody.Builder().apply {
                encrypted.forEach { (key, value) -> add(key, value) }
            }.build()
            val cookieHeader = headerMap.entries.joinToString("; ") { (key, value) ->
                "${encodeCookiePart(key)}=${encodeCookiePart(value)}"
            }
            val url = eapiOrigin.trimEnd('/') + DEVICE_NAME_PATH.replaceFirst("/api/", "/eapi/")
            val request = Request.Builder()
                .url(url)
                .header("User-Agent", DESKTOP_USER_AGENT)
                .header("Cookie", cookieHeader)
                .post(formBody)
                .build()
            client.newCall(request).execute().use { response ->
                val raw = response.body?.string().orEmpty()
                response.isSuccessful && runCatching { JSONObject(raw).optInt("code", -1) == 200 }.getOrDefault(false)
            }
        } catch (_: Exception) {
            false
        }
        namingCache.record(deviceId, named, System.currentTimeMillis())
    }

    private fun upload(
        client: OkHttpClient,
        url: String,
        metaJson: String,
        body: String,
        cookieHeader: String,
    ): Pair<Boolean, JSONObject> {
        val payload = encryptNcbl(metaJson, body)
        val pid = 10000 + random.nextInt(90000)
        val suffix = (random.nextLong() and 0xffffffffL).coerceAtLeast(1L)
        val fileName = "op_${pid}_0_$suffix"
        val boundary = UUID.randomUUID().toString().replace("-", "")
        val multipart = MultipartBody.Builder(boundary)
            .setType(MultipartBody.FORM)
            .addFormDataPart(
                "file",
                fileName,
                payload.toRequestBody("multipart/form-data".toMediaType()),
            )
            .build()
        val request = Request.Builder()
            .url(url)
            .header("Referer", "https://music.163.com/di")
            .header("User-Agent", DESKTOP_USER_AGENT)
            .header("Accept-Language", "zh-CN,zh;q=0.8")
            .header("Cookie", cookieHeader)
            .post(multipart)
            .build()
        client.newCall(request).execute().use { response ->
            val raw = response.body?.string().orEmpty()
            if (!response.isSuccessful) throw IOException("HTTP ${response.code}")
            val json = runCatching { JSONObject(raw) }.getOrElse { throw IOException("INVALID_NCBL_RESPONSE") }
            val code = json.optInt("code", -1)
            val files = json.optJSONObject("data")?.optJSONArray("successfiles")
            val accepted = code == 200 && files != null && (0 until files.length()).any { files.optString(it) == fileName }
            return accepted to json
        }
    }

    private fun parseCookies(raw: String): Map<String, String> =
        raw.split(';').map { it.trim() }.filter { '=' in it }
            .associate { it.substringBefore('=').trim() to it.substringAfter('=').trim() }

    internal fun buildProfile(
        cookies: Map<String, String>,
        musicU: String,
        deviceId: String,
        deviceName: String,
        nowMs: Long,
    ): LinkedHashMap<String, String> = linkedMapOf(
        "JSESSIONID-WYYY" to cookies["JSESSIONID-WYYY"].orEmpty(),
        "MUSIC_U" to musicU,
        "NMTID" to cookies["NMTID"].orEmpty(),
        "WEVNSM" to "1.0.0",
        "WNMCID" to cookies["WNMCID"].orEmpty().ifBlank { "${deviceId.take(6).lowercase(Locale.ROOT)}.$nowMs.01.0" },
        "__csrf" to cookies["__csrf"].orEmpty(),
        "_iuqxldmzr_" to "33",
        "_ntes_nnid" to cookies["_ntes_nnid"].orEmpty().ifBlank { "," },
        "_ntes_nuid" to cookies["_ntes_nuid"].orEmpty(),
        "appver" to "$DESKTOP_APP_VERSION.$DESKTOP_VERSION_CODE",
        "channel" to DESKTOP_CHANNEL,
        "clientSign" to "",
        "deviceId" to deviceId,
        "mode" to deviceName,
        "ntes_kaola_ad" to "1",
        "os" to "pc",
        "osver" to DESKTOP_OS_VERSION,
    )

    internal fun buildCookieHeader(profile: Map<String, String>): String {
        val cookies = LinkedHashMap(profile)
        cookies["__remember_me"] = "true"
        return cookies.entries.joinToString("; ") { (name, value) ->
            "$name=${if (value.all(::isRawCookieChar)) value else encodeCookiePart(value)}"
        }
    }

    private fun isRawCookieChar(char: Char): Boolean = char in '!'..'~' && char != ';'

    private fun encodeCookiePart(value: String): String = buildString {
        value.toByteArray(Charsets.UTF_8).forEach { byte ->
            val code = byte.toInt() and 0xff
            val char = code.toChar()
            if (code < 0x80 && (char.isLetterOrDigit() || char in COOKIE_UNRESERVED)) {
                append(char)
            } else {
                append('%').append(COOKIE_HEX_DIGITS[code shr 4]).append(COOKIE_HEX_DIGITS[code and 0x0f])
            }
        }
    }

    private fun commonRecordJson(
        songId: Long,
        sourceId: String,
        sourceName: String,
        totalSec: Int,
    ): JSONObject = JSONObject()
        .put("mode", "circulation")
        .put("download", 0)
        .put("alg", "")
        .put("status", "front")
        .put("id", songId.toString())
        .put("type", "song")
        .put("is_listentogether", 0)
        .put("source", sourceName)
        .put("is_heart", 0)
        .put("resource_ratio", "")
        .put("resource_time", totalSec)
        .put("musiceffect_id", "")
        .put("file", 4)
        .put("rightSource", 0)
        .put("sourceId", sourceId)
        .put("sourcetype", "track")
        .put("libra_abt", "")
        .put("channel", DESKTOP_CHANNEL)
        .put("curStartChannel", "")

    private fun buildPlv(
        songId: Long,
        sourceId: String,
        sourceName: String,
        totalSec: Int,
    ): String = commonRecordJson(songId, sourceId, sourceName, totalSec)
        .put("app_mode", 2)
        .toString()

    private fun buildPld(
        songId: Long,
        sourceId: String,
        sourceName: String,
        playedSec: Int,
        totalSec: Int,
        endReason: String,
    ): String = commonRecordJson(songId, sourceId, sourceName, totalSec)
        .put("app_mode", 1)
        .put("time", playedSec)
        .put("realtime", playedSec)
        .put("end", endReason)
        .toString()
}
