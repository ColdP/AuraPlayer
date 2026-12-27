// SPDX-License-Identifier: AGPL-3.0-or-later
package btm.m.auraplayer.data

import android.util.Base64
import okhttp3.CacheControl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.security.KeyFactory
import java.security.MessageDigest
import java.security.spec.X509EncodedKeySpec
import java.util.UUID
import java.util.concurrent.TimeUnit
import javax.crypto.Cipher

/** The on-device subset of md3Music's KuGou request protocol. All requests go to KuGou over HTTPS. */
internal class KugouDirectApi(private val deviceId: String) {
    private val gateway = "https://gateway.kugou.com"
    private val login = "https://login-user.kugou.com"

    fun qrKey() = call(login, "/v2/qrcode", mapOf(
        "appid" to "1001", "type" to "1", "plat" to "4", "srcappid" to "2919",
        "qrcode_txt" to "https://h5.kugou.com/apps/loginQRCode/html/index.html?appid=3116&",
    ), web = true)

    fun qrStatus(key: String) = call(login, "/v2/get_userinfo_qrcode", mapOf(
        "plat" to "4", "srcappid" to "2919", "qrcode" to key,
    ), web = true)

    fun profile(session: KugouSession): JSONObject {
        val time = System.currentTimeMillis() / 1000L
        val proof = JSONObject().put("token", session.token).put("clienttime", time)
        return call(gateway, "/v3/get_my_info", mapOf("plat" to "1"),
            JSONObject().put("visit_time", time).put("usertype", 1).put("p", encryptProfile(proof))
                .put("userid", session.userId),
            session, router = "usercenter.kugou.com")
    }

    fun membership(session: KugouSession) = call("https://kugouvip.kugou.com", "/v1/get_union_vip",
        mapOf("busi_type" to "concept"), session = session)

    fun playlists(session: KugouSession, page: Int, size: Int) = call(gateway, "/v7/get_all_list",
        mapOf("plat" to "1"),
        JSONObject().put("userid", session.userId.toString()).put("token", session.token)
            .put("total_ver", 979).put("type", 2).put("page", page).put("pagesize", size),
        session, router = "cloudlist.service.kugou.com")

    fun playlist(session: KugouSession, listId: Long, page: Int, size: Int) =
        call(gateway, "/v4/get_list_all_file", body =
            JSONObject().put("listid", listId).put("userid", session.userId.toString())
                .put("area_code", 1).put("show_relate_goods", 0).put("pagesize", size)
                .put("allplatform", 1).put("show_cover", 1).put("type", 0)
                .put("token", session.token).put("page", page),
            session = session, router = "cloudlist.service.kugou.com")

    fun publicPlaylist(session: KugouSession, id: String, offset: Int, size: Int) =
        call(gateway, "/pubsongs/v2/get_other_list_file_nofilt", mapOf(
            "area_code" to "1", "begin_idx" to offset.toString(), "plat" to "1", "type" to "1",
            "mode" to "1", "personal_switch" to "1", "pagesize" to size.toString(),
            "global_collection_id" to id,
        ), session = session)

    fun track(session: KugouSession, hash: String, quality: String, albumId: String?, audioId: String?): JSONObject {
        return call(gateway, "/v5/url", mapOf(
            "album_id" to albumId.orEmpty().ifBlank { "0" }, "album_audio_id" to audioId.orEmpty().ifBlank { "0" },
            "area_code" to "1", "hash" to hash, "ssa_flag" to "is_fromtrack", "version" to "11430",
            "page_id" to "967177915", "quality" to quality, "behavior" to "play",
            "pid" to "411", "cmd" to "26", "pidversion" to "3001", "IsFreePart" to "0",
            "ppage_id" to "356753938,823673182,967485191", "cdnBackup" to "1", "module" to "",
            "clientver" to "11430", "key" to md5(hash + TRACK_KEY + APP_ID + deviceId + session.userId),
        ), session = session, router = "trackercdn.kugou.com")
    }

    fun addFavorite(session: KugouSession, listId: Long, song: Song, hash: String) = writeFavorite(
        session, listId, "/cloudlist.service/v6/add_song",
        JSONArray().put(JSONObject().put("number", 1).put("name", song.title).put("hash", hash)
            .put("size", 0).put("sort", 0).put("timelen", song.duration).put("bitrate", 0)
            .put("album_id", song.albumId).put("mixsongid", song.albumRemoteId.toLongOrNull() ?: 0)),
    )

    fun removeFavorite(session: KugouSession, listId: Long, fileId: Long) = writeFavorite(
        session, listId, "/cloudlist.service/v4/delete_songs",
        JSONArray().put(JSONObject().put("fileid", fileId)),
    )

    private fun writeFavorite(session: KugouSession, listId: Long, path: String, items: JSONArray): JSONObject {
        val body = JSONObject().put("listid", listId).put("userid", session.userId).put("token", session.token)
            .put("list_ver", 0).put("type", 0).put("data", items)
        if (path.endsWith("/add_song")) body.put("slow_upload", 1).put("scene", "false;null")
        return call(gateway, path, mapOf("last_time" to (System.currentTimeMillis() / 1000L).toString(),
            "last_area" to "gztx"), body, session)
    }

    private fun call(
        base: String, path: String, query: Map<String, String> = emptyMap(), body: JSONObject? = null,
        session: KugouSession? = null, web: Boolean = false, router: String? = null,
    ): JSONObject {
        val params = sortedMapOf(
            "appid" to APP_ID, "clientver" to "11440", "clienttime" to (System.currentTimeMillis() / 1000L).toString(),
            "mid" to deviceId, "dfid" to "-", "uuid" to "-",
        )
        if (session != null) {
            params["userid"] = session.userId.toString()
            params["token"] = session.token
        }
        params.putAll(query)
        val raw = body?.toString().orEmpty()
        val salt = if (web) WEB_SIGNATURE else APP_SIGNATURE
        val signature = md5(salt + params.entries.joinToString("") { "${it.key}=${it.value}" } + raw + salt)
        val url = (base + path).toHttpUrl().newBuilder().apply {
            params.forEach { (name, value) -> addQueryParameter(name, value) }
            addQueryParameter("signature", signature)
        }.build()
        val request = Request.Builder().url(url).cacheControl(CacheControl.FORCE_NETWORK)
            .header("Accept", "application/json")
            .header("User-Agent", "AuraPlayer/1.0")
            .header("mid", deviceId).header("clienttime", params.getValue("clienttime")).header("dfid", "-")
            .header("kg-rc", "1").header("kg-thash", "5d816a0").header("kg-rec", "1")
            .apply {
                if (router != null) header("x-router", router)
                if (body != null) post(raw.toRequestBody("application/json".toMediaType()))
                if (session != null) header("Cookie", "userid=${session.userId}; token=${session.token}")
            }.build()
        return try {
            http.newCall(request).execute().use { response ->
                if (!response.isSuccessful) throw IOException("KUGOU_HTTP_${response.code}")
                val data = response.body?.byteStream()?.readLimited(4 * 1024 * 1024)
                    ?: throw IOException("KUGOU_RESPONSE_REQUIRED")
                JSONObject(data.decodeToString())
            }
        } catch (e: IOException) {
            // Transport exceptions may include the authenticated URL.
            throw IOException(e.message?.takeIf { it.matches(Regex("KUGOU_[A-Z0-9_]+")) } ?: "KUGOU_NETWORK_FAILED")
        }
    }

    private fun encryptProfile(proof: JSONObject): String {
        val input = proof.toString().toByteArray(Charsets.UTF_8)
        require(input.size <= 128) { "KUGOU_PROFILE_PROOF_INVALID" }
        val key = KeyFactory.getInstance("RSA").generatePublic(
            X509EncodedKeySpec(Base64.decode(PROFILE_KEY, Base64.DEFAULT)),
        )
        val cipher = Cipher.getInstance("RSA/ECB/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key)
        return cipher.doFinal(input.copyOf(128)).joinToString("") { "%02X".format(it.toInt() and 255) }
    }

    companion object {
        private const val APP_ID = "3116"
        private const val WEB_SIGNATURE = "NVPh5oo715z5DIWAeQlhMDsWXXQV4hwt"
        private const val APP_SIGNATURE = "LnT6xpN3khm36zse0QzvmgTZ3waWdRSA"
        private const val TRACK_KEY = "185672dd44712f60bb1736df5a377e82"
        private const val PROFILE_KEY = "MIGfMA0GCSqGSIb3DQEBAQUAA4GNADCBiQKBgQDECi0Np2UR87scwrvTr72L6oO01rBbbBPriSDFPxr3Z5syug0O24QyQO8bg27+0+4kBzTBTBOZ/WWU0WryL1JSXRTXLgFVxtzIY41Pe7lPOgsfTCn5kZcvKhYKJesKnnJDNr5/abvTGf+rHG3YRwsCHcQ08/q6ifSioBszvb3QiwIDAQAB"
        private val http = OkHttpClient.Builder().followRedirects(false).followSslRedirects(false)
            .connectTimeout(8, TimeUnit.SECONDS).callTimeout(14, TimeUnit.SECONDS).build()

        private fun md5(value: String): String = MessageDigest.getInstance("MD5").digest(value.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it.toInt() and 0xFF) }

        fun newDeviceId(): String = md5(UUID.randomUUID().toString().replace("-", ""))
    }
}
