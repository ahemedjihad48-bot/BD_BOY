package com.zx.visit.engine

import android.content.Context
import android.util.Base64
import com.zx.visit.core.NativeShield
import com.zx.visit.service.PlayerProfile
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import okhttp3.Authenticator
import okhttp3.ConnectionPool
import okhttp3.Credentials
import okhttp3.Dispatcher
import okhttp3.FormBody
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.net.InetSocketAddress
import java.net.Proxy
import java.security.MessageDigest
import java.security.SecureRandom
import java.security.cert.X509Certificate
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManager
import javax.net.ssl.X509TrustManager

data class ProbeResult(
    val ok: Boolean,
    val serverUrl: String = "",
    val profile: PlayerProfile? = null,
    val probeToken: String = "",
    val payload: ByteArray = ByteArray(0),
    val payloadMode: String = "",
    val errorSummary: String = ""
)

data class LoginBatchSummary(
    val loaded: Int,
    val valid: Int,
    val failed: Int,
    val lastError: String
)

data class LiveVerCfg(
    val releaseVer: String,
    val appVer: String,
    val serverUrl: String,
    val sign: String
)

data class GeneratedAccountResult(
    val ok: Boolean,
    val account: GuestAccount? = null,
    val token: CachedToken? = null,
    val nickname: String = "",
    val accountId: String = "",
    val actualRegion: String = "",
    val error: String = ""
)

object DirectOb56Engine {

    const val RELEASE_VERSION = "OB56"
    const val CLIENT_VERSION = "1.135.3"
    const val CLIENT_VERSION_CODE = "2019121489"
    const val GEN_UVER = "2018.4.12f1"
    const val GEN_UA_UNITY = "UnityPlayer/2018.4.12f1 (UnityWebRequest/1.0, libcurl/8.5.0-DEV)"

    private const val GUEST_REGISTER_V2_URL = "https://100067.connect.garena.com/api/v2/oauth/guest:register"
    private const val OAUTH_V2_URL = "https://100067.connect.garena.com/api/v2/oauth/guest/token:grant"
    private const val OAUTH_V1_URL = "https://100067.connect.garena.com/oauth/guest/token/grant"
    private const val CLIENT_ID = 100067

    private val LEGACY_AES_KEY = "Yg&tc%DEuh6%Zc^8".toByteArray(Charsets.UTF_8)
    private val LEGACY_AES_IV = "6oyZDr22E3ychjM%".toByteArray(Charsets.UTF_8)

    private val XOR_KS = byteArrayOf(
        0x30, 0x30, 0x30, 0x32, 0x30, 0x31, 0x37, 0x30,
        0x30, 0x30, 0x30, 0x30, 0x32, 0x30, 0x31, 0x37,
        0x30, 0x30, 0x30, 0x30, 0x30, 0x32, 0x30, 0x31,
        0x37, 0x30, 0x30, 0x30, 0x30, 0x30, 0x32, 0x30
    )

    private val OB56_F102: ByteArray by lazy { Base64.decode("SlIXF1haXwhIUw4XDlgRDRc6XQUIVFxzCRQHahUHUltDa1oBYg==", Base64.DEFAULT) }
    private val OB56_F108: ByteArray by lazy { Base64.decode("R0dSRQEBAQB0AgAAocAy2pc5/KnUJnWzauLYux62I2Pbnpqs9eMbabukKfGWryqNB/xhMkFxj3thQQn6Otc3907QfYECcZYGq+Sgi5U1tO3ryCDzKnG17GwTaRuV/ybcP8BMe1aWF0O6OYWAzIL+ZTAF9BegWBT02ackpLDIiVTBQcdl3n7kgzz3LbVstlsEFED7yFy5AetqjDkZiWReGCM9QOtIhBHXHNqa8Ce5dG0FqNTq+nN9ud1Kh27ujMtafXaumsPHhqLmAbwOvVBpajSzsODmunS0YIzXOzpROs2p7dwF0j2tdLSEDZnhx6u32IDBUZgGEkumOu2kKlZY5FtzEdWn0OHR4XyVu4PJ8jxtX/oy7yqhMUCEcn//lXBPUZTi95zQLF3VQHox+t5l9TJG1/HyZy662Oy9XO8vVTWPIDB7gGQvK2lLs0u1Gj7r9hX54NyBV/Fa3qT7EYfa6vERQcX0KZvf6/XagC/8qi0sHc2g7Loq8vuVoDqTpgGJUI8dVaPodZ/BLxWJpAvndvlBJQEno6TFDPs8UnIgEYHGFaR5/3OyafTQrUJ+yVef7HFM5Ggh2xKF86psSsCMGNIJ3R22ZcSX8kkm+2P/wpkja8EriwqO7HsC+hvSoNFjtSUgcGqWrtpbcVFErW9DdgrBuOZNVRPE6wp7648fxFrMkqj3zud/7j40EalPuBkhqzR6YShNIDGJlneg7+EaT6QKRuU/89nh4zPeIV7qqxbY8WiFxF8aEc8o1P49CPWNNKCjJrubxDdPxevz+N94FjCwTRBnkTl8JqN/iRrrFyK3LDwheJ8HU9Y9UIsnBdYqS1Zxrvro6QLAQd6gS9v3FSOoW7uzeY4WITMBfUdRZlzR9vOVndXUjXhzVBuMCt5XMelLgXf2sIk=", Base64.DEFAULT) }
    private val OB56_GLD_F108: ByteArray by lazy { Base64.decode("R0dSRQEBAQB0AgAACvxSrSjJYjIPwJpQPAIP9BlZKx/1fJSGGGpB9FDYIenNhi2evkYRUcPiM4EU+nE/SJwDPJEUy2c3V5oOOYTZ5T0y7nPaOdH1XVEAqeQMifIPnZ1A/1JL7u7RooGzsPPP/Bzf4t9CfBdLDGgZEEmkVohs3/zsV8DBefhyrKzZePUF2PzzHjnp+wWdcsbkH2efqHjr6avTWNpwDmqe/N6rgJj/aaF8f6679eY0ms+0n67Gm/jzWAimS6HU6071woh8HxKe+B0Au0nfx2QL+ekzx3AtpNzqKtYGmIGQjxjd6hqQqx5tERvXxs7WGR1DTuvj4I6s2tziJGboo8h2BS+jdp1LZvrol/ELusBfj75BGb04ooc5iN6qYbQeuXg/KtdJCICsm9J2+/eW/B8xy/7JyAf+BeG6ADw+8ANreTggYJbJXEdYweTofXHkZ8l8ecZ/PJWOO2e0DaxN7oOnBYprH4HvhR7e0g2RrvWVqYERgq+e0oVjXusL88mzDgsfEOV/9EtW124+VF4/zo95kQXosp8v8bE4I8fTInL6rydVFGZAc3R8KhwMQ7ct2aN8YQ6aPKssmuf3HGDnQU0VTG2k+aYrcVcxzyTH6fSargA+Au3shReleAK2O4vywfywVLD92u7wA7/ZsEJOeyUv34VfEE4960tg/FsTqa9os6Yjh6A4NlBqwUyUOmLhF/JWul5J2r9/EDyzuMJ5rzVdxHGjMMe8pgt8yL7+nHQ6vLYMAMZC9NUZnVLWBZvmIDxHSxkob+sDx/ddGDKUbTfiiTv2mHdN1xLepD6rtOcOx2+jM+lVz8wEvWzpAC0EMRZAKJdu784dlAV4em3gHwRAXbeaZp2u1Q14xLwrfayJ+sxNroYre2pLl5Y0k8sbnDU=", Base64.DEFAULT) }
    private val OB56_BAK_F102: ByteArray by lazy { Base64.decode("QlAWEgBdXgBKVw9EXgcWDkpuDwIPXQ99XA98C1NdbQ8CYg==", Base64.DEFAULT) }
    private val OB56_BAK_F108: ByteArray by lazy { Base64.decode("R0dSRQEBAQB6AgAAz/iDOlvuWQblSRxjjm+hFKdE4+XhMerIIxCnaIR/uDWKgXSJwZRWJaE0RWjHVOrTb4jyUxO1dJ7sqqo6gfkda/Lvq1euxh9FkmGTPUasCDXxVpBoRdK/Cja8Lcv67NUvOYRR8CepYBA8VpKSlsJ5u0KKL7h31RpFOFPaba4Ipc9xd/+ZC3itz44T5Ow3up1lc/P8uzPyTEVc3wYv7D/5wvkg2+xAvSfxcD2/JYxqM1z8xqHaDqbY8TmMPDDLcWZP2lFbgepXS9Xp0X4PSJOh/Lya0Dl0dq4pxhgda9qu9ROd2mEg8juhVlTtu/m2Vq2Ikt6+jiyhS+YMWe+OAq+FIcP8e2ynK+aaASSZKmFJzjcgMQU6DekR0Laf2rXrMRHnvKQhTscMdw3OAlSWcw3g4GdOOpV0hyWWGTs5mqSseKd7qRSZu57d1Q1bt2t07ZuzT/3frRRcqoxifgmxuYRccaOLxLhVHXBqi8t5BqHbRqjii5MRDmSq/hnGX8oihxs0ehuxJ07zSqPcpaE1OAOZaZcAI1ZZaEcPAhYn+EBi6NaoalJ/1h6L8OX+anaga/M49DaasOvh8ZaNgUztdQTMx/5q+Gux6zouJD7e3DjXK0G0FMOYUA0xMhR7mRxYnNEJax09d3ws+ugHbwROGBLN/GRa9O6sqlfryGNq5TkMUrcgZ1TtVnS5TN8SSHj1ZoLPwQtMnCaVp0r7Y6R7EGrXZojPk2VU2dyjvPINo8X1KELcdEnDLEMju3SHU+tYOTA8SC47JUcatPdcUHNUpHjx8MbKtgHU5jZTxbx1bdXNaH1HsIJb2gtyj67zap22DNLo4t/gAalPxfd3MRfBPKfZfqNXjvOTPObbj1OUZlrr69TqNLfgCXRFGSVdoY4OjBHNPlQ=", Base64.DEFAULT) }

    private val OB56_AES_KEY: ByteArray by lazy { Base64.decode(NativeShield.resolveAesKeyB64(), Base64.DEFAULT) }
    private val OB56_AES_IV: ByteArray by lazy { Base64.decode(NativeShield.resolveAesIvB64(), Base64.DEFAULT) }
    private val GEN_HKEY: String by lazy { NativeShield.resolveHkey() }

    private val ONBOARD_P1: ByteArray by lazy { aesEncrypt(ProtoCodec.buildProto(mapOf(1 to 1)), OB56_AES_KEY, OB56_AES_IV) }
    private val ONBOARD_P2: ByteArray by lazy {
        aesEncrypt(byteArrayOf(0x08, 0xA5.toByte(), 0xCB.toByte(), 0xD1.toByte(), 0x30, 0x10, 0x01), OB56_AES_KEY, OB56_AES_IV)
    }
    private val ONBOARD_P3: ByteArray by lazy {
        aesEncrypt(byteArrayOf(0x08, 0xEA.toByte(), 0xE4.toByte(), 0x8F.toByte(), 0xAE.toByte(), 0x03), OB56_AES_KEY, OB56_AES_IV)
    }

    private val REGION_LANG = mapOf(
        "BD" to "bn", "IND" to "hi", "ID" to "id", "SG" to "en", "VN" to "vi",
        "TH" to "th", "PK" to "ur", "ME" to "ar", "BR" to "pt", "SAC" to "es",
        "TW" to "zh", "CIS" to "ru"
    )

    private val DEVICE_MODELS = listOf(
        "samsung SM-A155F",
        "samsung SM-A525F",
        "Redmi Note 11",
        "realme RMX3630",
        "vivo V2149"
    )

    private val STYLISH_TAGS = listOf(
        "NOVA", "APEX", "VEX", "KAI", "NEO", "ZEN", "REX", "LUX",
        "SKY", "VIP", "ACE", "FOX", "RAY", "ZED", "MAX", "PRO",
        "RYU", "KNG", "ZYN", "AXE", "ONYX", "FURY", "VOLT", "ECHO"
    )

    private val REGION_SERVERS = mapOf(
        "IND" to "https://client.ind.freefiremobile.com",
        "BR" to "https://client.us.freefiremobile.com",
        "US" to "https://client.us.freefiremobile.com",
        "SAC" to "https://client.us.freefiremobile.com",
        "NA" to "https://client.us.freefiremobile.com",
        "BD" to "https://clientbp.ppmainecoonghj.com",
        "SG" to "https://clientbp.ppmainecoonghj.com",
        "ID" to "https://clientbp.ppmainecoonghj.com",
        "TH" to "https://clientbp.ppmainecoonghj.com",
        "VN" to "https://clientbp.ppmainecoonghj.com",
        "ME" to "https://clientbp.ppmainecoonghj.com",
        "PK" to "https://clientbp.ppmainecoonghj.com"
    )

    private val AUTO_LOGIN_BASES = listOf(
        Pair("https://loginbp.ppmainecoonghj.com", "BD"),
        Pair("https://client.ind.freefiremobile.com", "IND"),
        Pair("https://loginbp.freefireind.in", "IND"),
        Pair("https://clientbp.freefireind.in", "IND"),
        Pair("https://loginbp.us.freefiremobile.com", "BR")
    )

    val CLUSTER_SERVERS = listOf(
        "https://clientbp.ppmainecoonghj.com",
        "https://client.ind.freefiremobile.com",
        "https://clientbp.freefireind.in",
        "https://client.us.freefiremobile.com"
    )

    private val vercfgCache = ConcurrentHashMap<String, LiveVerCfg>()
    private val winVariantByReg = ConcurrentHashMap<String, String>()
    private val winLoginHostByReg = ConcurrentHashMap<String, String>()
    @Volatile
    private var winPayloadMode: String? = null

    private val trustAllManager = object : X509TrustManager {
        override fun checkClientTrusted(chain: Array<X509Certificate>, authType: String) {}
        override fun checkServerTrusted(chain: Array<X509Certificate>, authType: String) {}
        override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
    }

    private val trustAllSslFactory by lazy {
        val sslCtx = SSLContext.getInstance("TLS")
        sslCtx.init(null, arrayOf<TrustManager>(trustAllManager), SecureRandom())
        sslCtx.socketFactory
    }

    val httpClient: OkHttpClient by lazy {
        val dispatcher = Dispatcher().apply {
            maxRequests = 600
            maxRequestsPerHost = 600
        }
        OkHttpClient.Builder()
            .proxy(Proxy.NO_PROXY)
            .protocols(listOf(Protocol.HTTP_1_1))
            .sslSocketFactory(trustAllSslFactory, trustAllManager)
            .hostnameVerifier { _, _ -> true }
            .dispatcher(dispatcher)
            .connectionPool(ConnectionPool(300, 60, TimeUnit.SECONDS))
            .connectTimeout(6, TimeUnit.SECONDS)
            .readTimeout(10, TimeUnit.SECONDS)
            .writeTimeout(10, TimeUnit.SECONDS)
            .retryOnConnectionFailure(true)
            .build()
    }

    private fun buildClientForProxy(proxyRaw: String?): OkHttpClient {
        val raw = proxyRaw?.trim().orEmpty()
        if (raw.isEmpty()) return httpClient
        var host = ""
        var port = 0
        var user = ""
        var pass = ""

        val cleaned = raw.removePrefix("http://").removePrefix("https://")
        if (cleaned.contains("@")) {
            val authPart = cleaned.substringBefore("@")
            val hpPart = cleaned.substringAfter("@")
            user = authPart.substringBefore(":")
            pass = authPart.substringAfter(":", "")
            host = hpPart.substringBefore(":")
            port = hpPart.substringAfter(":", "0").toIntOrNull() ?: 0
        } else {
            val parts = cleaned.split(":")
            if (parts.size == 4) {
                host = parts[0]
                port = parts[1].toIntOrNull() ?: 0
                user = parts[2]
                pass = parts[3]
            } else if (parts.size == 2) {
                host = parts[0]
                port = parts[1].toIntOrNull() ?: 0
            }
        }
        if (host.isBlank() || port <= 0) return httpClient

        val builder = httpClient.newBuilder()
            .proxy(Proxy(Proxy.Type.HTTP, InetSocketAddress(host, port)))
            .connectTimeout(7, TimeUnit.SECONDS)
            .readTimeout(12, TimeUnit.SECONDS)
        if (user.isNotBlank()) {
            builder.proxyAuthenticator(Authenticator { _, response ->
                val cred = Credentials.basic(user, pass)
                response.request.newBuilder().header("Proxy-Authorization", cred).build()
            })
        }
        return builder.build()
    }

    fun getServerUrl(region: String, customUrl: String? = null): String {
        val c = customUrl?.trim().orEmpty()
        if (c.isNotEmpty()) {
            val full = if (c.startsWith("http")) c else "https://$c"
            return full.trimEnd('/')
        }
        return REGION_SERVERS[region.trim().uppercase()] ?: "https://clientbp.ppmainecoonghj.com"
    }

    fun extractHost(url: String): String {
        return url.replace(Regex("^https?://"), "").substringBefore("/")
    }

    fun isIndServer(url: String): Boolean {
        val u = url.lowercase()
        return u.contains("freefireind") || u.contains(".ind.") || u.contains("clientind") || u.contains("loginind")
    }

    private fun sha256Bytes(s: String): ByteArray {
        return MessageDigest.getInstance("SHA-256").digest(s.toByteArray(Charsets.UTF_8))
    }

    private fun sha256Hex(s: String): String {
        val b = sha256Bytes(s)
        val sb = StringBuilder(b.size * 2)
        for (x in b) sb.append(String.format("%02x", x.toInt() and 0xFF))
        return sb.toString()
    }

    private fun hmacSha256Hex(key: ByteArray, data: ByteArray): String {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(key, "HmacSHA256"))
        val out = mac.doFinal(data)
        val sb = StringBuilder(out.size * 2)
        for (x in out) sb.append(String.format("%02x", x.toInt() and 0xFF))
        return sb.toString()
    }

    private fun encodeF14(openId: String): ByteArray {
        val raw = openId.toByteArray(Charsets.ISO_8859_1)
        val out = ByteArray(raw.size)
        for (i in raw.indices) {
            out[i] = ((raw[i].toInt() and 0xFF) xor (XOR_KS[i % XOR_KS.size].toInt() and 0xFF)).toByte()
        }
        return out
    }

    private fun randomHex(len: Int): String {
        val chars = "0123456789ABCDEF"
        val rnd = SecureRandom()
        val sb = StringBuilder(len)
        for (i in 0 until len) sb.append(chars[rnd.nextInt(chars.length)])
        return sb.toString()
    }

    private fun randomNick(): String {
        val rnd = SecureRandom()
        val tag = STYLISH_TAGS[rnd.nextInt(STYLISH_TAGS.size)]
        val num = 10 + rnd.nextInt(90)
        return "ZX_${tag}$num".take(12)
    }

    private fun deterministicUuid(seed: String): String {
        val h = sha256Hex(seed)
        return "${h.substring(0, 8)}-${h.substring(8, 12)}-4${h.substring(13, 16)}-a${h.substring(17, 20)}-${h.substring(20, 32)}"
    }

    private fun deterministicIp(seed: String, region: String): String {
        val h = sha256Bytes("ip:$region:$seed")
        val pairs = if (region.uppercase() in setOf("IND", "IN")) {
            arrayOf(intArrayOf(27, 56), intArrayOf(49, 36), intArrayOf(106, 200), intArrayOf(157, 48), intArrayOf(223, 178))
        } else {
            arrayOf(intArrayOf(103, 108), intArrayOf(103, 230), intArrayOf(27, 147), intArrayOf(118, 179), intArrayOf(103, 145))
        }
        val b0 = h[0].toInt() and 0xFF
        val b1 = h[1].toInt() and 0xFF
        val b2 = h[2].toInt() and 0xFF
        val p = pairs[b0 % pairs.size]
        return "${p[0]}.${p[1]}.${1 + (b1 % 253)}.${2 + (b2 % 251)}"
    }

    private fun aesEncrypt(raw: ByteArray, key: ByteArray, iv: ByteArray): ByteArray {
        val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), IvParameterSpec(iv))
        return cipher.doFinal(raw)
    }

    private fun aesDecrypt(raw: ByteArray, key: ByteArray, iv: ByteArray): ByteArray? {
        if (raw.size < 16 || raw.size % 16 != 0) return null
        return try {
            val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
            cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), IvParameterSpec(iv))
            cipher.doFinal(raw)
        } catch (_: Exception) {
            null
        }
    }

    fun createUidPayload(uid: Long, mode: String): ByteArray {
        val f2 = if (mode.endsWith("_f1")) byteArrayOf(0x10, 0x01) else byteArrayOf(0x10, 0x07)
        val raw = byteArrayOf(0x08) + ProtoCodec.encodeVarint(uid) + f2
        return if (mode.startsWith("legacy")) {
            aesEncrypt(raw, LEGACY_AES_KEY, LEGACY_AES_IV)
        } else {
            aesEncrypt(raw, OB56_AES_KEY, OB56_AES_IV)
        }
    }

    fun createUidPayloadVariants(uid: Long): List<Pair<String, ByteArray>> {
        val modes = mutableListOf("ob56_f7", "ob56_f1", "legacy_f7", "legacy_f1")
        val win = winPayloadMode
        if (win != null && win in modes) {
            modes.remove(win)
            modes.add(0, win)
        }
        return modes.map { Pair(it, createUidPayload(uid, it)) }
    }

    fun extractProfile(responseBytes: ByteArray, fallbackUid: String): PlayerProfile? {
        if (responseBytes.isEmpty()) return null
        val candidates = ArrayList<ByteArray>()
        candidates.add(responseBytes)
        aesDecrypt(responseBytes, OB56_AES_KEY, OB56_AES_IV)?.let { candidates.add(it) }
        aesDecrypt(responseBytes, LEGACY_AES_KEY, LEGACY_AES_IV)?.let { candidates.add(it) }
        for (buf in candidates) {
            val prof = ProtoCodec.extractProfileFromBuf(buf, fallbackUid)
            if (prof != null) return prof
        }
        return null
    }

    private fun fetchLiveVercfg(region: String): LiveVerCfg {
        val reg = LocalVaultStore.normalizeRegion(region)
        vercfgCache[reg]?.let { return it }
        val lang = REGION_LANG[reg] ?: "en"
        val hosts = if (reg == "IND") {
            listOf("https://version.freefireind.in", "https://version.ggwhitehawk.com")
        } else {
            listOf("https://version.ggwhitehawk.com")
        }
        for (host in hosts) {
            val url = "$host/live/ver.php?version=$CLIENT_VERSION&lang=$lang&device=android&channel=android&appstore=googleplay&region=$reg&whitelist_version=1.3.0&whitelist_sp_version=1.0.0"
            try {
                val req = Request.Builder().url(url).get().build()
                httpClient.newCall(req).execute().use { resp ->
                    if (resp.isSuccessful) {
                        val txt = resp.body?.string().orEmpty()
                        val d = JSONObject(txt)
                        val rel = d.optString("latest_release_version", RELEASE_VERSION).ifBlank { RELEASE_VERSION }
                        val cv = d.optString("remote_version", CLIENT_VERSION).ifBlank { CLIENT_VERSION }
                        var su = d.optString("server_url", "").trimEnd('/')
                        val sign = d.optString("vercfg_sign", "")
                        if (reg == "IND" && !isIndServer(su)) {
                            su = "https://client.ind.freefiremobile.com"
                        }
                        val out = LiveVerCfg(rel, cv, su, sign)
                        vercfgCache[reg] = out
                        return out
                    }
                }
            } catch (_: Exception) {
            }
        }
        val fallbackSu = if (reg == "IND") "https://client.ind.freefiremobile.com" else "https://loginbp.ppmainecoonghj.com"
        val def = LiveVerCfg(RELEASE_VERSION, CLIENT_VERSION, fallbackSu, "")
        vercfgCache[reg] = def
        return def
    }

    private fun postSignedGarena(
        client: OkHttpClient,
        url: String,
        rawJson: String,
        ua: String
    ): Triple<Int, JSONObject, String> {
        val bodyBytes = rawJson.toByteArray(Charsets.UTF_8)
        val sig = hmacSha256Hex(GEN_HKEY.toByteArray(Charsets.UTF_8), bodyBytes)
        val req = Request.Builder()
            .url(url)
            .header("User-Agent", ua)
            .header("Authorization", "Signature $sig")
            .header("Accept", "application/json")
            .header("Connection", "Keep-Alive")
            .header("Content-Type", "application/json; charset=utf-8")
            .header("Host", "100067.connect.garena.com")
            .post(bodyBytes.toRequestBody("application/json; charset=utf-8".toMediaType()))
            .build()
        return try {
            client.newCall(req).execute().use { resp ->
                val txt = resp.body?.string().orEmpty()
                val j = try { JSONObject(txt) } catch (_: Exception) { JSONObject() }
                Triple(resp.code, j, txt)
            }
        } catch (e: Exception) {
            Triple(0, JSONObject(), e.javaClass.simpleName)
        }
    }

    private fun fetchGuestOAuth(
        uid: String,
        password: String,
        devUuid: String,
        region: String = "BD",
        client: OkHttpClient = httpClient,
        model: String = "samsung SM-A525F"
    ): Pair<Pair<String, String>?, String> {
        val regNorm = LocalVaultStore.normalizeRegion(region)
        val lang = REGION_LANG[regNorm] ?: "en"
        val uaCountry = if (regNorm == "IND") "IN" else regNorm
        val deviceId = "02-$devUuid"
        val uaV2 = "GarenaMSDK/4.0.44($model;Android 13;$lang;$uaCountry;app $CLIENT_VERSION $CLIENT_VERSION_CODE;)"
        val uidVal = if (uid.all { it.isDigit() }) uid else "\"$uid\""
        val rawBody = "{\"client_id\":$CLIENT_ID,\"client_secret\":\"$GEN_HKEY\",\"client_type\":2,\"device_id\":\"$deviceId\",\"password\":\"$password\",\"response_type\":\"token\",\"uid\":$uidVal}"

        val (st2, j2, txt2) = postSignedGarena(client, OAUTH_V2_URL, rawBody, uaV2)
        val tokObj = j2.optJSONObject("data") ?: j2
        val at2 = tokObj.optString("access_token", "")
        val oid2 = tokObj.optString("open_id", "")
        if (st2 == 200 && at2.isNotEmpty() && oid2.isNotEmpty()) {
            return Pair(Pair(oid2, at2), "OK")
        }
        var lastErr = "OAuthV2_${st2}_${j2.optString("code", j2.optString("error", txt2.take(20)))}"

        try {
            val form = FormBody.Builder()
                .add("uid", uid)
                .add("password", password)
                .add("response_type", "token")
                .add("client_type", "2")
                .add("client_secret", GEN_HKEY)
                .add("client_id", CLIENT_ID.toString())
                .build()
            val reqV1 = Request.Builder()
                .url(OAUTH_V1_URL)
                .header("User-Agent", "GarenaMSDK/4.0.19P8(ASUS_Z01QD ;Android 12;en;US;)")
                .header("Connection", "Keep-Alive")
                .post(form)
                .build()
            client.newCall(reqV1).execute().use { resp ->
                if (resp.code == 200) {
                    val j = JSONObject(resp.body?.string().orEmpty())
                    val at = j.optString("access_token", "")
                    val oid = j.optString("open_id", "")
                    if (at.isNotEmpty() && oid.isNotEmpty()) {
                        return Pair(Pair(oid, at), "OK")
                    }
                }
                lastErr = "$lastErr|V1_${resp.code}"
            }
        } catch (e: Exception) {
            lastErr = "$lastErr|V1_${e.javaClass.simpleName}"
        }
        return Pair(null, lastErr)
    }

    private fun buildMajorLoginPayload(
        openId: String,
        accessToken: String,
        devUuid: String,
        stableIp: String,
        region: String,
        variant: String,
        vercfgSign: String,
        appVer: String = CLIENT_VERSION,
        forGetLogin: Boolean = false,
        city: String = "",
        state: String = "",
        model: String = "samsung SM-S908E"
    ): Pair<ByteArray, Long> {
        val regNorm = LocalVaultStore.normalizeRegion(region)
        val isInd = regNorm == "IND"
        val useFfiPaths = variant == "OB56_IND_FFI"
        val tzOffset = if (isInd) 19800L else 21600L
        val ts = System.currentTimeMillis() / 1000L
        val fmt = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).apply {
            timeZone = TimeZone.getTimeZone("UTC")
        }
        val syncStr = fmt.format(Date((ts + tzOffset) * 1000L))
        val defCity = if (isInd) "Mumbai" else "Dhaka"
        val defState = if (isInd) "MH" else "C"

        val libPath = if (useFfiPaths) {
            "/data/app/~~OlJmIW-Yzl-44x2WnJP4Nw==/com.garena.game.ffi-_eDk_pQQMiFk1YUeqwJBvQ==/lib/arm64"
        } else {
            "/data/app/com.dts.freefireth-luEmAzOfnaLrcevaINXDzw==/lib/arm64"
        }
        val apkPath = if (useFfiPaths) {
            "dd9d4c174e0472d34b7fd34bd5924bc9|/data/app/~~OlJmIW-Yzl-44x2WnJP4Nw==/com.garena.game.ffi-_eDk_pQQMiFk1YUeqwJBvQ==/base.apk"
        } else {
            "2005116b63d621a3d42d55a46afff998|/data/app/com.dts.freefireth-luEmAzOfnaLrcevaINXDzw==/base.apk"
        }
        val hotfix106 = if (useFfiPaths) {
            "https://dl-tata.freefireind.in/live/ABHotUpdates/|https://core-tata.freefireind.in/live/ABHotUpdates/|dff941d41e6e3a9e76f05ed71fdc8d87"
        } else {
            "https://dl-bs.ggpolarbear.com/live/ABHotUpdates/|https://core-bs.ggpolarbear.com/live/ABHotUpdates/|6a424c8e961f5b2ca2bb70259b5a2685"
        }

        val fields = LinkedHashMap<Int, Any>()
        if (variant == "OB56_IND_MAX") {
            val langCode = REGION_LANG[regNorm] ?: "en"
            fields[3] = syncStr
            fields[4] = "free fire"
            fields[5] = 1
            fields[7] = "2.133.21"
            fields[8] = "Android OS 10 / API-29 (QP1A.190711.020/1617006012)"
            fields[9] = "Handheld"
            fields[10] = "Vi India"
            fields[11] = "WIFI"
            fields[12] = 1600
            fields[13] = 720
            fields[14] = "320"
            fields[15] = "ARM64 FP ASIMD AES | 2301 | 8"
            fields[16] = 2799
            fields[17] = "PowerVR Rogue GE8320"
            fields[18] = "OpenGL ES 3.2 build 1.11@5425693"
            fields[19] = "Google|$devUuid"
            fields[20] = stableIp.ifBlank { "27.59.76.116" }
            fields[21] = langCode
            fields[22] = openId
            fields[23] = "4"
            fields[24] = "Handheld"
            fields[25] = "realme RMX2189"
            fields[26] = regNorm
            fields[29] = accessToken
            fields[30] = 1
            fields[41] = "Vi India"
            fields[42] = "WIFI"
            fields[57] = "1ac4b80ecf0478a44203bf8fac6120f5"
            fields[60] = 19799
            fields[61] = 398
            fields[62] = 5056
            fields[64] = 630
            fields[65] = 19999
            fields[66] = 398
            fields[67] = 19799
            fields[73] = 1
            fields[74] = "/data/app/com.dts.freefiremax-wM_nCGkPxQvCg13Ysj9JlQ==/lib/arm64"
            fields[76] = 2
            fields[77] = "38f4751a330688ab124c2c804cec90a5|/data/app/com.dts.freefiremax-wM_nCGkPxQvCg13Ysj9JlQ==/base.apk"
            fields[78] = 2
            fields[79] = 2
            fields[81] = "64"
            fields[83] = "2019118527"
            fields[85] = 3
            fields[86] = "OpenGLES3"
            fields[87] = 3071
            fields[88] = 4
            fields[92] = 26920
            fields[93] = "android_max"
            fields[94] = "KqsHT6NSaJMIoBpF19ueWylT2LLilQWlyDB5nQyQ2jsLu3lEd8JXKTxMx65YpoRiQkxpKiSBnUtmwpxCc5vDg6wfBGbnRWlykj7m2+kr9/ErkBD9"
            fields[95] = 111207
            fields[96] = "{\"cur_rate\":null,\"support_etc2\":true}"
            fields[97] = 1
            fields[99] = if (forGetLogin) "0" else "4"
            fields[100] = "4"
            fields[104] = 13135
            fields[105] = 1
            fields[106] = "https://dl-tata.freefireind.in/live/ABHotUpdates/|https://core-tata.freefireind.in/live/ABHotUpdates/|b6756df94c9ff39b46f783f0998378a7"
            fields[107] = "1.ba9dc3de1bf701c3"
        } else if (variant.startsWith("OB56_BAK")) {
            val sign107 = if (vercfgSign.isNotEmpty() && variant.endsWith("_LIVE")) vercfgSign else "1.108e74e66cea27d2"
            fields[3] = syncStr
            fields[4] = "free fire"
            fields[5] = 1
            fields[7] = appVer.ifBlank { CLIENT_VERSION }
            fields[8] = "Android OS 13 / API-33 (TP1A.220624.014)"
            fields[9] = "Handheld"
            fields[10] = "WIFI"
            fields[11] = "WIFI"
            fields[12] = 1610
            fields[13] = 720
            fields[14] = "272"
            fields[15] = "ARM64 FP ASIMD AES | 5606 | 8"
            fields[16] = 7659
            fields[17] = "Adreno (TM) 610"
            fields[18] = "OpenGL ES 3.2 V@0615.98 (GIT@0c393b63cf, I94e2bd5684, 1746191168) (Date:05/02/25)"
            fields[19] = "Google|$devUuid"
            fields[20] = stableIp
            fields[21] = "en"
            fields[22] = openId
            fields[23] = "4"
            fields[24] = "Handheld"
            fields[25] = model
            fields[26] = regNorm
            fields[29] = accessToken
            fields[30] = 1
            fields[41] = "WIFI"
            fields[42] = "WIFI"
            fields[57] = "7428b253defc164018c604a1ebbfebdf"
            fields[60] = 105308
            fields[61] = 71075
            fields[62] = 2425
            fields[64] = 71203
            fields[65] = 105308
            fields[66] = 71203
            fields[67] = 105308
            fields[73] = 2
            fields[74] = "/data/app/com.dts.freefireth-IvlePL3CBy1rVOMJGfd-wA==/lib/arm64"
            fields[76] = 1
            fields[77] = "2005116b63d621a3d42d55a46afff998|/data/app/com.dts.freefireth-IvlePL3CBy1rVOMJGfd-wA==/base.apk"
            fields[78] = 3
            fields[79] = 2
            fields[81] = "64"
            fields[83] = CLIENT_VERSION_CODE
            fields[85] = 3
            fields[86] = "OpenGLES2"
            fields[87] = 4095
            fields[88] = 4
            fields[92] = 10123
            fields[93] = "android"
            fields[94] = "KqsHT60SZJ2vbUIUIKXlL1vAhOPCowY+c96F3FQ1xVV6FLAULrqvG8rcurMU2tygUYH9ae+rcUYyH9rNoJ/pdHo7KP0="
            fields[95] = 21111207
            fields[96] = "{\"cur_rate\":null,\"support_etc2\":false}"
            fields[97] = 1
            fields[99] = if (forGetLogin) "0" else "4"
            fields[100] = "4"
            fields[102] = OB56_BAK_F102
            fields[104] = 49863
            fields[105] = 1
            fields[106] = "https://dl-bs.ggpolarbear.com/live/ABHotUpdates/|https://core-bs.ggpolarbear.com/live/ABHotUpdates/|ac2c27398b1d5d95a4b6b6e04fa94066"
            fields[107] = sign107
            fields[108] = OB56_BAK_F108
        } else {
            val sign107 = if (vercfgSign.isNotEmpty() && (variant == "OB56_LIVE" || variant == "OB56_IND_FFI")) vercfgSign else "1.d730388340c30660"
            fields[3] = syncStr
            fields[4] = "free fire"
            fields[5] = 1
            fields[7] = appVer.ifBlank { CLIENT_VERSION }
            fields[8] = "Android OS 9 / API-28 (TP1A.220624.014/S908EXXS2BWA2)"
            fields[9] = "Handheld"
            fields[10] = "AT&T"
            fields[11] = "WIFI"
            fields[12] = 1280
            fields[13] = 720
            fields[14] = "240"
            fields[15] = "ARMv7 VFPv3 NEON | 2000 | 2"
            fields[16] = 2998
            fields[17] = "Adreno (TM) 540"
            fields[18] = "OpenGL ES 3.2 (4.5.0 NVIDIA 560.94)"
            fields[19] = "Google|$devUuid"
            fields[20] = stableIp
            fields[21] = "en"
            fields[22] = openId
            fields[23] = "4"
            fields[24] = "Handheld"
            fields[25] = "samsung SM-S908E"
            fields[26] = regNorm
            fields[29] = accessToken
            fields[30] = 1
            fields[41] = "AT&T"
            fields[42] = "WIFI"
            fields[57] = "7428b253defc164018c604a1ebbfebdf"
            fields[60] = 128886
            fields[61] = 113791
            fields[62] = 7998
            fields[63] = 5785
            fields[64] = 120361
            fields[65] = 128886
            fields[66] = 120361
            fields[67] = 128886
            fields[73] = 1
            fields[74] = libPath
            fields[76] = 1
            fields[77] = apkPath
            fields[78] = 3
            fields[79] = 2
            fields[81] = "64"
            fields[83] = CLIENT_VERSION_CODE
            fields[85] = 3
            fields[86] = "OpenGLES2"
            fields[87] = 4095
            fields[88] = 4
            fields[92] = 9622
            fields[93] = "android"
            fields[94] = "KqsHT1hO1xhyQE4gOz5eq2jezkBXoumfV0v2eLvK19diMOQRnISUlcWJWKey66B09v/TlkvzDswFhx5cm+ApsbUHZxg="
            fields[95] = 61111207
            fields[96] = "{\"cur_rate\":null,\"support_etc2\":false}"
            fields[97] = 1
            fields[98] = 1
            fields[99] = if (forGetLogin) "0" else "4"
            fields[100] = "4"
            fields[102] = OB56_F102
            fields[104] = 66549
            fields[105] = 1
            fields[106] = hotfix106
            fields[107] = sign107
            fields[108] = if (forGetLogin) OB56_GLD_F108 else OB56_F108
        }
        if (forGetLogin) {
            fields[90] = city.ifBlank { defCity }
            fields[91] = state.ifBlank { defState }
            fields[103] = 1
        }
        val proto = ProtoCodec.buildProto(fields)
        return Pair(aesEncrypt(proto, OB56_AES_KEY, OB56_AES_IV), ts)
    }

    private data class ParsedLoginMeta(
        val jwt: String,
        val serverUrl: String,
        val actualRegion: String,
        val lockRegion: String,
        val accountId: String,
        val city: String,
        val state: String
    )

    private fun extractMajorLoginMeta(rawBytes: ByteArray, fallbackRegion: String): ParsedLoginMeta? {
        val candidates = ArrayList<ByteArray>()
        aesDecrypt(rawBytes, OB56_AES_KEY, OB56_AES_IV)?.let { candidates.add(it) }
        candidates.add(rawBytes)

        var jwt = ""
        var serverUrl = ""
        var city = ""
        var state = ""
        var f1AccId = ""
        val offsets = intArrayOf(0, 64, 48, 32, 80, 16, 8)

        for (buf in candidates) {
            if (jwt.isEmpty()) {
                for (off in offsets) {
                    if (off >= buf.size) continue
                    val fields = ProtoCodec.parseRawFields(buf, off)
                    val f8 = fields[8] as? ByteArray
                    if (f8 != null) {
                        val s = String(f8, Charsets.UTF_8).trim()
                        if (s.startsWith("eyJ")) jwt = s
                    }
                    val f10 = fields[10] as? ByteArray
                    if (f10 != null && serverUrl.isEmpty()) {
                        val s = String(f10, Charsets.UTF_8).trim()
                        if (s.contains("client")) {
                            serverUrl = if (s.startsWith("http")) s.trimEnd('/') else "https://$s".trimEnd('/')
                        }
                    }
                    val f19 = fields[19] as? ByteArray
                    if (f19 != null && city.isEmpty()) city = String(f19, Charsets.UTF_8).trim()
                    val f20 = fields[20] as? ByteArray
                    if (f20 != null && state.isEmpty()) state = String(f20, Charsets.UTF_8).trim()
                    val f1 = fields[1] as? Long
                    if (f1 != null && f1 > 10000L && f1AccId.isEmpty()) f1AccId = f1.toString()
                    if (jwt.isNotEmpty()) break
                }
                if (jwt.isEmpty()) jwt = ProtoCodec.extractJwtFallback(buf)
            }
            if (serverUrl.isEmpty()) {
                val txt = String(buf, Charsets.ISO_8859_1)
                val m = Regex("https?://[a-zA-Z0-9._-]+client[a-zA-Z0-9._-]*").find(txt)
                if (m != null) serverUrl = m.value.trimEnd('/')
            }
        }
        if (jwt.isEmpty()) return null

        val meta = ProtoCodec.decodeJwtPayload(jwt)
        val lockRegRaw = meta?.optString("lock_region", "")?.uppercase().orEmpty()
        val jwtRegRaw = meta?.optString("region", "")?.uppercase().orEmpty()
        val notiRegRaw = meta?.optString("noti_region", "")?.uppercase().orEmpty()
        val accFromJwt = meta?.optString("account_id", "")?.trim().orEmpty().ifBlank {
            meta?.optString("AccountId", "")?.trim().orEmpty()
        }
        val lockNorm = if (lockRegRaw == "IN") "IND" else if (lockRegRaw in REGION_SERVERS) lockRegRaw else ""
        val jwtNorm = if (jwtRegRaw == "IN") "IND" else if (jwtRegRaw in REGION_SERVERS) jwtRegRaw else ""
        val notiNorm = if (notiRegRaw == "IN") "IND" else if (notiRegRaw in REGION_SERVERS) notiRegRaw else ""

        val actualReg = when {
            lockNorm.isNotEmpty() -> lockNorm
            isIndServer(serverUrl) -> "IND"
            jwtNorm.isNotEmpty() -> jwtNorm
            notiNorm.isNotEmpty() -> notiNorm
            else -> LocalVaultStore.normalizeRegion(fallbackRegion)
        }
        val finalSrv = if (serverUrl.isNotEmpty()) serverUrl else getServerUrl(actualReg)
        val finalAccId = if (accFromJwt.length >= 5) accFromJwt else f1AccId
        return ParsedLoginMeta(jwt, finalSrv, actualReg, lockNorm, finalAccId, city, state)
    }

    fun loginSingleAccount(acc: GuestAccount): Pair<CachedToken?, String> {
        val devUuid = deterministicUuid("visit:${acc.uid}")
        val (oauth, oauthErr) = fetchGuestOAuth(acc.uid, acc.password, devUuid, acc.region)
        if (oauth == null) return Pair(null, oauthErr)
        return loginWithOAuth(acc, oauth.first, oauth.second, devUuid)
    }

    private fun loginWithOAuth(
        acc: GuestAccount,
        openId: String,
        accessToken: String,
        devUuid: String,
        client: OkHttpClient = httpClient
    ): Pair<CachedToken?, String> {
        val pref = LocalVaultStore.normalizeRegion(acc.region)
        val stableIp = deterministicIp(acc.uid, pref)
        val vc = fetchLiveVercfg(pref)

        val bases = AUTO_LOGIN_BASES.toMutableList()
        if (pref == "IND") {
            bases.sortBy { if (it.second == "IND") 0 else 1 }
        } else if (pref == "BR") {
            bases.sortBy { if (it.second == "BR") 0 else 1 }
        }

        val variants = if (pref == "IND") {
            mutableListOf("OB56_IND_MAX", "OB56_EXACT", "OB56_IND_FFI", "OB56_BAK")
        } else {
            mutableListOf("OB56_EXACT", "OB56_LIVE", "OB56_BAK")
        }
        var lastErr = "ml_fail"

        for ((loginBase, regGuess) in bases) {
            if (pref == "IND" && regGuess != "IND") continue
            val loginHost = extractHost(loginBase)
            for (variant in variants) {
                if (variant == "OB56_LIVE" && vc.sign.isEmpty()) continue
                val (bodyBytes, syncTs) = buildMajorLoginPayload(
                    openId = openId,
                    accessToken = accessToken,
                    devUuid = devUuid,
                    stableIp = stableIp,
                    region = pref,
                    variant = variant,
                    vercfgSign = vc.sign,
                    appVer = vc.appVer
                )
                val req = Request.Builder()
                    .url("$loginBase/MajorLogin")
                    .header("Accept", "*/*")
                    .header("Authorization", "Bearer")
                    .header("Content-Type", "application/x-www-form-urlencoded")
                    .header("Host", loginHost)
                    .header("ReleaseVersion", vc.releaseVer)
                    .header("User-Agent", GEN_UA_UNITY)
                    .header("X-GA", "v1 1")
                    .header("X-GA-SV", syncTs.toString())
                    .header("X-Unity-Version", GEN_UVER)
                    .post(bodyBytes.toRequestBody("application/x-www-form-urlencoded".toMediaType()))
                    .build()
                var breakBase = false
                try {
                    client.newCall(req).execute().use { resp ->
                        val raw = resp.body?.bytes() ?: ByteArray(0)
                        if (resp.code == 200 && raw.isNotEmpty()) {
                            val parsed = extractMajorLoginMeta(raw, pref)
                            if (parsed != null) {
                                return Pair(
                                    CachedToken(
                                        uid = acc.uid,
                                        token = parsed.jwt,
                                        region = parsed.actualRegion,
                                        serverUrl = parsed.serverUrl,
                                        updatedAt = System.currentTimeMillis() / 1000L
                                    ),
                                    "OK"
                                )
                            }
                            lastErr = "ML_200_NO_JWT_$regGuess"
                        } else if (resp.code == 404) {
                            lastErr = "ML_404_$regGuess"
                            breakBase = true
                        } else {
                            lastErr = "ML_${resp.code}_$regGuess"
                        }
                    }
                } catch (e: Exception) {
                    lastErr = "ML_${e.javaClass.simpleName}_$regGuess"
                    breakBase = true
                }
                if (breakBase) break
            }
        }
        return Pair(null, lastErr)
    }

    fun generateAndActivateAccount(region: String, proxyRaw: String? = null): GeneratedAccountResult {
        val regUpper = LocalVaultStore.normalizeRegion(region)
        val isInd = regUpper == "IND"
        val lang = REGION_LANG[regUpper] ?: "en"
        val uaCountry = if (isInd) "IN" else regUpper
        val client = buildClientForProxy(proxyRaw)
        val model = DEVICE_MODELS[SecureRandom().nextInt(DEVICE_MODELS.size)]
        val seed = UUID.randomUUID().toString()
        val devUuid = deterministicUuid("dev:$seed")
        val stableIp = deterministicIp(seed, regUpper)
        val genUa = "GarenaMSDK/4.0.44($model;Android 13;$lang;$uaCountry;app $CLIENT_VERSION $CLIENT_VERSION_CODE;)"
        val password = randomHex(16)
        var nick = randomNick()

        val regJson = "{\"app_id\":$CLIENT_ID,\"client_type\":2,\"password\":\"$password\",\"source\":2}"
        val (stReg, resReg, txtReg) = postSignedGarena(client, GUEST_REGISTER_V2_URL, regJson, genUa)
        val regData = resReg.optJSONObject("data") ?: resReg
        val uid = regData.optString("uid", "").ifBlank {
            val n = regData.optLong("uid", 0L)
            if (n > 0L) n.toString() else ""
        }
        if (stReg != 200 || uid.isEmpty()) {
            val codeR = resReg.optString("code", resReg.optString("error", txtReg.take(24)))
            return GeneratedAccountResult(ok = false, error = "Reg $stReg $codeR".trim())
        }

        val (oauth, oauthErr) = fetchGuestOAuth(uid, password, devUuid, regUpper, client, model)
        if (oauth == null) {
            return GeneratedAccountResult(ok = false, account = GuestAccount(uid, password, regUpper), error = oauthErr)
        }
        val (openId, accessToken) = oauth
        val accObj = GuestAccount(uid, password, regUpper)

        val vc = fetchLiveVercfg(regUpper)
        val profiles = ArrayList<String>()
        if (isInd) {
            profiles.add("OB56_IND_MAX")
            profiles.add("OB56_EXACT")
            profiles.add("OB56_IND_FFI")
            profiles.add("OB56_BAK")
        } else {
            profiles.add("OB56_EXACT")
            if (vc.sign.isNotEmpty() && vc.sign != "1.d730388340c30660") profiles.add("OB56_LIVE")
            profiles.add("OB56_BAK")
        }
        winVariantByReg[regUpper]?.let { wv ->
            if (wv in profiles) {
                profiles.remove(wv)
                profiles.add(0, wv)
            }
        }

        val loginServers = ArrayList<String>()
        winLoginHostByReg[regUpper]?.let { if (it.startsWith("http")) loginServers.add(it) }
        if (isInd) {
            if (vc.serverUrl.startsWith("http") && isIndServer(vc.serverUrl) && vc.serverUrl !in loginServers) {
                loginServers.add(vc.serverUrl)
            }
            for (s in listOf(
                "https://client.ind.freefiremobile.com",
                "https://loginbp.freefireind.in",
                "https://clientbp.freefireind.in"
            )) {
                if (s !in loginServers) loginServers.add(s)
            }
        } else {
            if (vc.serverUrl.startsWith("http") && vc.serverUrl !in loginServers) loginServers.add(vc.serverUrl)
            val cands = if (regUpper in setOf("BR", "SAC", "US", "NA")) {
                listOf("https://loginbp.us.freefiremobile.com", "https://loginbp.ppmainecoonghj.com")
            } else {
                listOf("https://loginbp.ppmainecoonghj.com")
            }
            for (s in cands) {
                if (s !in loginServers) loginServers.add(s)
            }
        }

        val mrDoneHosts = HashSet<String>()
        var lastErr = "act_fail"

        for (variant in profiles) {
            for (loginBase in loginServers) {
                val loginHost = extractHost(loginBase)
                val mrF22 = if (variant.startsWith("OB56_BAK")) OB56_BAK_F108 else OB56_F108

                fun doMajorRegister(): Pair<Int, String> {
                    var stMr = 0
                    var errMr = ""
                    for (attempt in 0 until 3) {
                        val mrTs = System.currentTimeMillis() / 1000L
                        val regFields: Map<Int, Any> = mapOf(
                            1 to nick,
                            2 to accessToken,
                            3 to openId,
                            5 to 102000007,
                            6 to 4,
                            7 to 1,
                            13 to 1,
                            14 to encodeF14(openId),
                            15 to lang,
                            16 to 2,
                            20 to if (variant == "OB56_IND_MAX") "2.133.21" else vc.appVer,
                            21 to 1,
                            22 to mrF22
                        )
                        val bodyEnc = aesEncrypt(ProtoCodec.buildProto(regFields), OB56_AES_KEY, OB56_AES_IV)
                        val req = Request.Builder()
                            .url("$loginBase/MajorRegister")
                            .header("Accept", "*/*")
                            .header("Authorization", "Bearer $accessToken")
                            .header("Content-Type", "application/x-www-form-urlencoded")
                            .header("Host", loginHost)
                            .header("ReleaseVersion", vc.releaseVer)
                            .header("User-Agent", GEN_UA_UNITY)
                            .header("X-GA", "v1 1")
                            .header("X-GA-SV", mrTs.toString())
                            .header("X-Unity-Version", GEN_UVER)
                            .post(bodyEnc.toRequestBody("application/x-www-form-urlencoded".toMediaType()))
                            .build()
                        var retryDirty = false
                        try {
                            client.newCall(req).execute().use { resp ->
                                stMr = resp.code
                                val raw = resp.body?.bytes() ?: ByteArray(0)
                                val decTxt = aesDecrypt(raw, OB56_AES_KEY, OB56_AES_IV)
                                    ?.let { String(it, Charsets.ISO_8859_1) }
                                    ?: String(raw, Charsets.ISO_8859_1)
                                if (stMr in 200..299 && !decTxt.uppercase().contains("DIRTY")) {
                                    mrDoneHosts.add(loginBase)
                                    return Pair(stMr, "OK")
                                }
                                errMr = "HTTP_$stMr"
                                if (stMr in setOf(403, 429, 503)) {
                                    return Pair(stMr, errMr)
                                }
                                retryDirty = true
                            }
                        } catch (e: Exception) {
                            return Pair(0, e.javaClass.simpleName)
                        }
                        if (retryDirty) {
                            nick = "ZX_VIP${1000 + SecureRandom().nextInt(9000)}".take(12)
                        }
                    }
                    return Pair(stMr, errMr)
                }

                val (mrStatus, mrErr) = if (loginBase in mrDoneHosts) Pair(200, "OK") else doMajorRegister()
                if (mrStatus == 0 || mrStatus == 403 || mrStatus == 429) {
                    return GeneratedAccountResult(ok = false, account = accObj, error = "MajReg $mrStatus $mrErr".trim())
                }
                if (mrStatus == 503) {
                    try { Thread.sleep(350L) } catch (_: Exception) {}
                    continue
                }
                if (mrStatus !in 200..299) {
                    lastErr = "MajReg $mrStatus"
                    continue
                }

                try { Thread.sleep(250L) } catch (_: Exception) {}

                var stMl1 = 0
                var ml1Bytes = ByteArray(0)
                for (mlTry in 0 until 3) {
                    val (mlBody, syncTs) = buildMajorLoginPayload(
                        openId = openId,
                        accessToken = accessToken,
                        devUuid = devUuid,
                        stableIp = stableIp,
                        region = regUpper,
                        variant = variant,
                        vercfgSign = vc.sign,
                        appVer = vc.appVer,
                        forGetLogin = false,
                        model = model
                    )
                    val mlReq = Request.Builder()
                        .url("$loginBase/MajorLogin")
                        .header("Accept", "*/*")
                        .header("Authorization", "Bearer")
                        .header("Content-Type", "application/x-www-form-urlencoded")
                        .header("Host", loginHost)
                        .header("ReleaseVersion", vc.releaseVer)
                        .header("User-Agent", GEN_UA_UNITY)
                        .header("X-GA", "v1 1")
                        .header("X-GA-SV", syncTs.toString())
                        .header("X-Unity-Version", GEN_UVER)
                        .post(mlBody.toRequestBody("application/x-www-form-urlencoded".toMediaType()))
                        .build()
                    try {
                        client.newCall(mlReq).execute().use { resp ->
                            stMl1 = resp.code
                            ml1Bytes = resp.body?.bytes() ?: ByteArray(0)
                        }
                    } catch (e: Exception) {
                        lastErr = "MajLogin ${e.javaClass.simpleName}"
                        stMl1 = 0
                        break
                    }
                    if (stMl1 == 404) {
                        if (mlTry == 0) {
                            try { Thread.sleep(450L) } catch (_: Exception) {}
                            continue
                        }
                        if (mlTry == 1) {
                            mrDoneHosts.remove(loginBase)
                            nick = "ZX_PRO${1000 + SecureRandom().nextInt(9000)}".take(12)
                            doMajorRegister()
                            try { Thread.sleep(550L) } catch (_: Exception) {}
                            continue
                        }
                    }
                    if (stMl1 == 503 && mlTry < 2) {
                        try { Thread.sleep(400L) } catch (_: Exception) {}
                        continue
                    }
                    break
                }

                if (stMl1 == 0 || stMl1 == 403 || stMl1 == 429) {
                    return GeneratedAccountResult(ok = false, account = accObj, error = "MajLogin $stMl1")
                }
                if (stMl1 != 200) {
                    lastErr = "MajLogin $stMl1"
                    continue
                }

                val initialMeta = extractMajorLoginMeta(ml1Bytes, regUpper)
                if (initialMeta == null) {
                    lastErr = "MajLogin No JWT"
                    continue
                }
                var meta: ParsedLoginMeta = initialMeta

                val hasValidSrv = meta.serverUrl.startsWith("http")
                val needChoose = if (isInd) {
                    (!hasValidSrv) || (!isIndServer(meta.serverUrl)) || (meta.lockRegion != "IND")
                } else {
                    (!hasValidSrv) || (meta.lockRegion.isNotEmpty() && meta.lockRegion != regUpper)
                }

                if (needChoose) {
                    val regCode = if (regUpper == "CIS") "RU" else regUpper
                    val crBody = aesEncrypt(ProtoCodec.buildProto(mapOf(1 to regCode)), OB56_AES_KEY, OB56_AES_IV)
                    val crReq = Request.Builder()
                        .url("$loginBase/ChooseRegion")
                        .header("Accept", "*/*")
                        .header("Authorization", "Bearer ${meta.jwt}")
                        .header("Content-Type", "application/x-www-form-urlencoded")
                        .header("Host", loginHost)
                        .header("ReleaseVersion", vc.releaseVer)
                        .header("User-Agent", GEN_UA_UNITY)
                        .header("X-GA", "v1 1")
                        .header("X-GA-SV", (System.currentTimeMillis() / 1000L).toString())
                        .header("X-Unity-Version", GEN_UVER)
                        .post(crBody.toRequestBody("application/x-www-form-urlencoded".toMediaType()))
                        .build()
                    try {
                        client.newCall(crReq).execute().use { it.body?.bytes() }
                    } catch (_: Exception) {
                    }
                    try { Thread.sleep(220L) } catch (_: Exception) {}

                    val (ml2Body, syncTs2) = buildMajorLoginPayload(
                        openId = openId,
                        accessToken = accessToken,
                        devUuid = devUuid,
                        stableIp = stableIp,
                        region = regUpper,
                        variant = variant,
                        vercfgSign = vc.sign,
                        appVer = vc.appVer,
                        forGetLogin = false,
                        model = model
                    )
                    val ml2Req = Request.Builder()
                        .url("$loginBase/MajorLogin")
                        .header("Accept", "*/*")
                        .header("Authorization", "Bearer")
                        .header("Content-Type", "application/x-www-form-urlencoded")
                        .header("Host", loginHost)
                        .header("ReleaseVersion", vc.releaseVer)
                        .header("User-Agent", GEN_UA_UNITY)
                        .header("X-GA", "v1 1")
                        .header("X-GA-SV", syncTs2.toString())
                        .header("X-Unity-Version", GEN_UVER)
                        .post(ml2Body.toRequestBody("application/x-www-form-urlencoded".toMediaType()))
                        .build()
                    try {
                        client.newCall(ml2Req).execute().use { r2 ->
                            val b2 = r2.body?.bytes() ?: ByteArray(0)
                            if (r2.code == 200 && b2.isNotEmpty()) {
                                extractMajorLoginMeta(b2, regUpper)?.let { meta = it }
                            }
                        }
                    } catch (_: Exception) {
                    }
                }

                val actualReg = meta.actualRegion
                if (isInd && actualReg != "IND") {
                    return GeneratedAccountResult(
                        ok = false,
                        account = accObj,
                        actualRegion = actualReg,
                        error = "Got $actualReg (Use IND Proxy/VPN)"
                    )
                }

                winVariantByReg[regUpper] = variant
                winLoginHostByReg[regUpper] = loginBase

                val finalSrv = if (isInd && !isIndServer(meta.serverUrl)) {
                    "https://client.ind.freefiremobile.com"
                } else {
                    meta.serverUrl.ifBlank { getServerUrl(actualReg) }
                }

                runPostActivation(client, meta.jwt, finalSrv, vc.releaseVer, openId, accessToken, devUuid, stableIp, actualReg, variant, vc.sign, vc.appVer, meta.city, meta.state, model)

                val finalToken = CachedToken(
                    uid = uid,
                    token = meta.jwt,
                    region = actualReg,
                    serverUrl = finalSrv,
                    updatedAt = System.currentTimeMillis() / 1000L
                )
                return GeneratedAccountResult(
                    ok = true,
                    account = GuestAccount(uid, password, actualReg),
                    token = finalToken,
                    nickname = nick,
                    accountId = meta.accountId.ifBlank { uid },
                    actualRegion = actualReg,
                    error = "OK"
                )
            }
        }
        return GeneratedAccountResult(ok = false, account = accObj, error = lastErr)
    }

    private fun runPostActivation(
        client: OkHttpClient,
        jwt: String,
        srvUrl: String,
        relVer: String,
        openId: String,
        accessToken: String,
        devUuid: String,
        stableIp: String,
        region: String,
        variant: String,
        verSign: String,
        appVer: String,
        city: String,
        state: String,
        model: String
    ) {
        val host = extractHost(srvUrl)
        val (gldBody, gldTs) = buildMajorLoginPayload(
            openId = openId,
            accessToken = accessToken,
            devUuid = devUuid,
            stableIp = stableIp,
            region = region,
            variant = variant,
            vercfgSign = verSign,
            appVer = appVer,
            forGetLogin = true,
            city = city,
            state = state,
            model = model
        )
        fun quickPost(path: String, data: ByteArray, ts: Long) {
            val req = Request.Builder()
                .url("$srvUrl$path")
                .header("Accept", "*/*")
                .header("Authorization", "Bearer $jwt")
                .header("Content-Type", "application/x-www-form-urlencoded")
                .header("Host", host)
                .header("ReleaseVersion", relVer)
                .header("User-Agent", GEN_UA_UNITY)
                .header("X-GA", "v1 1")
                .header("X-GA-SV", ts.toString())
                .header("X-Unity-Version", GEN_UVER)
                .post(data.toRequestBody("application/x-www-form-urlencoded".toMediaType()))
                .build()
            try {
                client.newCall(req).execute().use { it.body?.bytes() }
            } catch (_: Exception) {
            }
        }
        quickPost("/GetLoginData", gldBody, gldTs)
        quickPost("/GiveAccountNewbieRoles", ONBOARD_P1, System.currentTimeMillis() / 1000L)
        quickPost("/ClaimAvatarProficiencyAward", ONBOARD_P2, System.currentTimeMillis() / 1000L)
        quickPost("/ChooseHeadPic", ONBOARD_P3, System.currentTimeMillis() / 1000L)
    }

    suspend fun refreshRegionTokens(
        context: Context,
        region: String,
        force: Boolean,
        concurrency: Int = 8,
        userOwn: Boolean = false,
        onProgress: ((done: Int, total: Int, ok: Int, fail: Int) -> Unit)? = null
    ): LoginBatchSummary = withContext(Dispatchers.IO) {
        val reg = LocalVaultStore.normalizeRegion(region)
        val accounts = LocalVaultStore.loadRegionAccounts(context, reg, userOwn)
        val existing = LocalVaultStore.loadRegionTokens(context, reg, userOwn)
        if (accounts.isEmpty()) {
            return@withContext LoginBatchSummary(0, existing.size, 0, "No accounts in $reg")
        }

        val cacheByUid = LinkedHashMap<String, CachedToken>()
        if (!force) {
            for (t in existing) {
                if (t.uid.isNotBlank() && ProtoCodec.isJwtValid(t.token)) {
                    cacheByUid[t.uid] = t
                }
            }
        }

        val pending = accounts.filter { acc ->
            force || !cacheByUid.containsKey(acc.uid)
        }
        if (pending.isEmpty()) {
            return@withContext LoginBatchSummary(accounts.size, cacheByUid.size, 0, "")
        }

        fetchLiveVercfg(reg)

        val sem = Semaphore(concurrency.coerceIn(1, 12))
        var doneCnt = 0
        var okCnt = 0
        var failCnt = 0
        var lastErr = ""
        val lock = Any()

        coroutineScope {
            pending.map { acc ->
                async(Dispatchers.IO) {
                    sem.withPermit {
                        val (tok, err) = loginSingleAccount(acc)
                        synchronized(lock) {
                            doneCnt++
                            if (tok != null) {
                                cacheByUid[acc.uid] = tok
                                okCnt++
                            } else {
                                failCnt++
                                if (lastErr.isEmpty()) lastErr = err
                            }
                            onProgress?.invoke(doneCnt, pending.size, okCnt, failCnt)
                        }
                    }
                }
            }.awaitAll()
        }

        val allValid = cacheByUid.values.toList()
        if (allValid.isNotEmpty()) {
            LocalVaultStore.saveRegionTokens(context, reg, allValid, merge = !force, userOwn = userOwn)
        }
        LoginBatchSummary(accounts.size, allValid.size, failCnt, lastErr)
    }

    val FORM_MEDIA_TYPE = "application/x-www-form-urlencoded".toMediaType()

    fun buildVisitRequestBody(
        endpointUrl: String,
        host: String,
        token: String,
        body: okhttp3.RequestBody,
        tsSec: Long,
        closeConn: Boolean = false
    ): Request {
        return Request.Builder()
            .url(endpointUrl)
            .header("Accept", "*/*")
            .header("Authorization", "Bearer $token")
            .header("Connection", if (closeConn) "close" else "Keep-Alive")
            .header("Content-Type", "application/x-www-form-urlencoded")
            .header("Host", host)
            .header("ReleaseVersion", RELEASE_VERSION)
            .header("User-Agent", GEN_UA_UNITY)
            .header("X-GA", "v1 1")
            .header("X-GA-SV", tsSec.toString())
            .header("X-Unity-Version", GEN_UVER)
            .post(body)
            .build()
    }

    fun buildVisitRequest(
        endpointUrl: String,
        host: String,
        token: String,
        payload: ByteArray,
        tsSec: Long,
        closeConn: Boolean = false
    ): Request {
        return buildVisitRequestBody(
            endpointUrl,
            host,
            token,
            payload.toRequestBody(FORM_MEDIA_TYPE),
            tsSec,
            closeConn
        )
    }

    fun probeTarget(uid: Long, tokens: List<CachedToken>, preferredRegion: String): ProbeResult {
        if (tokens.isEmpty()) {
            return ProbeResult(ok = false, errorSummary = "No valid JWT tokens loaded")
        }
        val shuffled = tokens.shuffled()
        val tokensByServer = LinkedHashMap<String, MutableList<String>>()
        val regionByServer = HashMap<String, String>()
        val pref = preferredRegion.trim().uppercase().let { if (it == "IN") "IND" else it }

        if (pref == "IND") {
            val indToks = shuffled.filter { it.region.equals("IND", true) || isIndServer(it.serverUrl) }.map { it.token }.take(4).toMutableList()
            val pickToks = if (indToks.isNotEmpty()) indToks else shuffled.take(3).map { it.token }.toMutableList()
            for (srv in listOf("https://client.ind.freefiremobile.com", "https://clientbp.freefireind.in")) {
                tokensByServer[srv] = pickToks.toMutableList()
                regionByServer[srv] = "IND"
            }
        } else if (pref in LocalVaultStore.SUPPORTED_REGIONS) {
            val psrv = getServerUrl(pref)
            val ptoks = shuffled.filter { it.region.equals(pref, true) }.map { it.token }.take(4).toMutableList()
            tokensByServer[psrv] = if (ptoks.isNotEmpty()) ptoks else shuffled.take(3).map { it.token }.toMutableList()
            regionByServer[psrv] = pref
        } else {
            for (entry in shuffled) {
                val srv = getServerUrl(entry.region, entry.serverUrl)
                val list = tokensByServer.getOrPut(srv) { ArrayList() }
                if (list.size < 4 && !list.contains(entry.token)) list.add(entry.token)
                if (!regionByServer.containsKey(srv)) regionByServer[srv] = entry.region
            }
            if (tokensByServer.isEmpty()) {
                for (srv in CLUSTER_SERVERS) {
                    tokensByServer[srv] = shuffled.take(2).map { it.token }.toMutableList()
                    regionByServer[srv] = if (isIndServer(srv)) "IND" else "BD"
                }
            }
        }

        val variants = createUidPayloadVariants(uid)
        val errors = LinkedHashMap<String, String>()
        var fallback: ProbeResult? = null
        var saw429 = false

        for ((modeIdx, pair) in variants.withIndex()) {
            val modeName = pair.first
            val payload = pair.second
            if (modeIdx > 0 && saw429) break

            for ((srv, tokList) in tokensByServer) {
                val url = "$srv/GetPlayerPersonalShow"
                val host = extractHost(srv)
                var rateLimitHits = 0
                for ((tIdx, tok) in tokList.withIndex()) {
                    if (tIdx > 0) {
                        try { Thread.sleep(70L) } catch (_: Exception) {}
                    }
                    val req = buildVisitRequest(url, host, tok, payload, System.currentTimeMillis() / 1000L)
                    var stopServer = false
                    var hit429Now = false
                    try {
                        httpClient.newCall(req).execute().use { resp ->
                            val body = resp.body?.bytes() ?: ByteArray(0)
                            if (resp.code == 429 || resp.code == 503) {
                                errors["$host:$modeName"] = "HTTP_${resp.code}"
                                saw429 = true
                                hit429Now = true
                                rateLimitHits++
                                if (rateLimitHits >= 2) stopServer = true
                            } else if (resp.code != 200) {
                                errors["$host:$modeName"] = "HTTP_${resp.code}"
                                if (resp.code != 401 && resp.code != 403) {
                                    stopServer = true
                                }
                            } else if (body.size < 16) {
                                errors["$host:$modeName"] = "EMPTY_${body.size}B"
                                stopServer = true
                            } else {
                                val prof = extractProfile(body, uid.toString())
                                if (prof != null) {
                                    winPayloadMode = modeName
                                    return ProbeResult(
                                        ok = true,
                                        serverUrl = srv,
                                        profile = prof,
                                        probeToken = tok,
                                        payload = payload,
                                        payloadMode = modeName
                                    )
                                }
                                if (fallback == null && body.size >= 32) {
                                    fallback = ProbeResult(
                                        ok = true,
                                        serverUrl = srv,
                                        profile = PlayerProfile(
                                            uid = uid.toString(),
                                            nickname = "UID $uid",
                                            region = regionByServer[srv] ?: "BD"
                                        ),
                                        probeToken = tok,
                                        payload = payload,
                                        payloadMode = modeName
                                    )
                                }
                            }
                        }
                    } catch (e: Exception) {
                        errors["$host:$modeName"] = e.javaClass.simpleName
                        stopServer = true
                    }
                    if (hit429Now && !stopServer) {
                        try { Thread.sleep(550L) } catch (_: Exception) {}
                    }
                    if (stopServer) break
                }
            }
        }

        val fb = fallback
        if (fb != null) {
            winPayloadMode = fb.payloadMode
            return fb
        }
        val summary = if (saw429) {
            "RATE LIMITED (HTTP 429) - wait 1m or generate accounts"
        } else {
            errors.entries.take(3).joinToString(", ") { "${it.key}=${it.value}" }.ifEmpty { "Server unreachable" }
        }
        return ProbeResult(ok = false, errorSummary = summary)
    }
}
