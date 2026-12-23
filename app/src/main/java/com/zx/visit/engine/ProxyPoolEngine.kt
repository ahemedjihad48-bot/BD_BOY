package com.zx.visit.engine

import android.content.Context
import com.zx.visit.core.AppConfigStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import okhttp3.Request
import org.json.JSONObject
import java.net.InetSocketAddress
import java.net.Proxy
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

data class ProxyGenSummary(
    val scraped: Int,
    val checked: Int,
    val liveCount: Int,
    val liveProxies: List<String>
)

object ProxyPoolEngine {

    private val IP_PORT_RE = Regex("\\b(?:\\d{1,3}\\.){3}\\d{1,3}:\\d{2,5}\\b")

    private fun sourcesForRegion(region: String): List<String> {
        val isInd = region.trim().uppercase() in setOf("IND", "IN")
        if (isInd) {
            return listOf(
                "https://api.proxyscrape.com/v2/?request=displayproxies&protocol=http&timeout=7000&country=IN&ssl=all&anonymity=all",
                "https://api.proxyscrape.com/v4/free-proxy-list/get?request=display_proxies&protocol=http&country=IN&timeout=7000&proxy_format=ipport&format=text",
                "https://proxylist.geonode.com/api/proxy-list?limit=120&page=1&sort_by=lastChecked&sort_type=desc&country=IN&protocols=http",
                "https://raw.githubusercontent.com/TheSpeedX/PROXY-List/master/http.txt",
                "https://raw.githubusercontent.com/monosans/proxy-list/main/proxies/http.txt"
            )
        }
        return listOf(
            "https://api.proxyscrape.com/v2/?request=displayproxies&protocol=http&timeout=5000&country=all&ssl=all&anonymity=all",
            "https://api.proxyscrape.com/v4/free-proxy-list/get?request=display_proxies&protocol=http&timeout=5000&proxy_format=ipport&format=text",
            "https://raw.githubusercontent.com/TheSpeedX/PROXY-List/master/http.txt",
            "https://raw.githubusercontent.com/monosans/proxy-list/main/proxies/http.txt",
            "https://raw.githubusercontent.com/clarketm/proxy-list/master/proxy-list-raw.txt",
            "https://proxylist.geonode.com/api/proxy-list?limit=150&page=1&sort_by=lastChecked&sort_type=desc&protocols=http"
        )
    }

    private fun fetchSourceText(url: String): String {
        return try {
            val req = Request.Builder()
                .url(url)
                .header("User-Agent", "ZXVipVisit/13.0")
                .header("Accept", "*/*")
                .get()
                .build()
            DirectOb56Engine.httpClient.newCall(req).execute().use { resp ->
                if (resp.isSuccessful) resp.body?.string().orEmpty() else ""
            }
        } catch (_: Exception) {
            ""
        }
    }

    private fun parseCandidates(raw: String): List<String> {
        if (raw.isBlank()) return emptyList()
        val out = LinkedHashSet<String>()
        val trimmed = raw.trim()
        if (trimmed.startsWith("{")) {
            try {
                val arr = JSONObject(trimmed).optJSONArray("data")
                if (arr != null) {
                    for (i in 0 until arr.length()) {
                        val obj = arr.optJSONObject(i)
                        if (obj != null) {
                            val ip = obj.optString("ip", "").trim()
                            val port = obj.optString("port", "").trim()
                            if (ip.isNotEmpty() && port.isNotEmpty()) out.add("$ip:$port")
                        }
                    }
                }
            } catch (_: Exception) {
            }
        }
        IP_PORT_RE.findAll(raw).forEach { m ->
            out.add(m.value)
        }
        return out.toList()
    }

    private fun isProxyAlive(ipPort: String): Boolean {
        val parts = ipPort.split(":")
        if (parts.size < 2) return false
        val host = parts[0].trim()
        val port = parts[1].trim().toIntOrNull() ?: return false
        if (host.isEmpty() || port !in 1..65535) return false

        val testClient = DirectOb56Engine.httpClient.newBuilder()
            .proxy(Proxy(Proxy.Type.HTTP, InetSocketAddress(host, port)))
            .connectTimeout(3200, TimeUnit.MILLISECONDS)
            .readTimeout(3500, TimeUnit.MILLISECONDS)
            .writeTimeout(3000, TimeUnit.MILLISECONDS)
            .retryOnConnectionFailure(false)
            .build()

        val req = Request.Builder()
            .url("https://100067.connect.garena.com/")
            .header("User-Agent", "GarenaMSDK/4.0.44")
            .head()
            .build()

        return try {
            testClient.newCall(req).execute().use { resp ->
                resp.code in 200..499
            }
        } catch (_: Exception) {
            false
        }
    }

    suspend fun scrapeAndValidateProxies(
        context: Context,
        region: String = "ALL",
        desiredLive: Int = 35,
        maxTestPool: Int = 180,
        onProgress: ((checked: Int, total: Int, live: Int) -> Unit)? = null
    ): ProxyGenSummary = withContext(Dispatchers.IO) {
        val sources = sourcesForRegion(region)
        val rawSet = LinkedHashSet<String>()

        coroutineScope {
            sources.map { url ->
                async(Dispatchers.IO) {
                    val txt = fetchSourceText(url)
                    parseCandidates(txt)
                }
            }.awaitAll().forEach { list ->
                rawSet.addAll(list)
            }
        }

        val candidates = rawSet.toList().shuffled().take(maxTestPool)
        if (candidates.isEmpty()) {
            return@withContext ProxyGenSummary(0, 0, 0, emptyList())
        }

        val sem = Semaphore(28)
        val checkedCnt = AtomicInteger(0)
        val liveList = ArrayList<String>()
        val lock = Any()
        val total = candidates.size

        coroutineScope {
            candidates.map { cand ->
                async(Dispatchers.IO) {
                    val alreadyEnough = synchronized(lock) { liveList.size >= desiredLive }
                    if (alreadyEnough) return@async
                    sem.withPermit {
                        val stopNow = synchronized(lock) { liveList.size >= desiredLive }
                        if (stopNow) return@withPermit
                        val ok = isProxyAlive(cand)
                        val chk = checkedCnt.incrementAndGet()
                        val liveNow = synchronized(lock) {
                            if (ok && !liveList.contains(cand)) liveList.add(cand)
                            liveList.size
                        }
                        if (chk % 8 == 0 || chk == total || liveNow >= desiredLive) {
                            onProgress?.invoke(chk, total, liveNow)
                        }
                    }
                }
            }.awaitAll()
        }

        val finalLive = synchronized(lock) { liveList.toList() }
        if (finalLive.isNotEmpty()) {
            val saveRegion = if (region.trim().uppercase() in setOf("IND", "IN")) "IND" else "ALL"
            AppConfigStore.saveGenProxies(context, finalLive.joinToString("\n"), region = saveRegion, merge = true)
        }
        ProxyGenSummary(rawSet.size, checkedCnt.get(), finalLive.size, finalLive)
    }
}
