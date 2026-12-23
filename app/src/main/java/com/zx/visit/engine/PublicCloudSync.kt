package com.zx.visit.engine

import android.content.Context
import android.os.Build
import android.util.Base64
import com.zx.visit.core.AppConfigStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject

data class CloudOpResult(
    val ok: Boolean,
    val message: String,
    val tokensPulled: Int = 0
)

data class CloudUserRecord(
    val deviceId: String,
    val model: String,
    val androidVer: String,
    val appVer: String,
    val region: String,
    val totalVisits: Long,
    val accountsGen: Long,
    val lastSeenSec: Long
)

data class CloudUsersReport(
    val ok: Boolean,
    val totalUsers: Int = 0,
    val active24h: Int = 0,
    val totalVisitsAll: Long = 0L,
    val totalAccountsGenAll: Long = 0L,
    val users: List<CloudUserRecord> = emptyList(),
    val message: String = ""
)

object PublicCloudSync {

    private const val STATE_PATH = "cloud_data/state.json"

    private val writeMutex = Mutex()

    @Volatile
    private var lastPublicPullMs: Long = 0L

    private fun regionCloudPath(region: String): String {
        val r = LocalVaultStore.normalizeRegion(region).lowercase()
        return "cloud_data/tokens_$r.json"
    }

    fun getPublicStateRawUrl(context: Context): String {
        val cfg = AppConfigStore.load(context)
        return "https://raw.githubusercontent.com/${cfg.cloudRepo}/${cfg.cloudBranch}/$STATE_PATH"
    }

    fun isAdminCloudConfigured(context: Context): Boolean {
        val cfg = AppConfigStore.load(context)
        return cfg.cloudRepo.contains("/") && cfg.cloudPat.length >= 10
    }

    fun isPublicReadConfigured(context: Context): Boolean {
        val cfg = AppConfigStore.load(context)
        return cfg.cloudRepo.contains("/")
    }

    private fun fetchPublicFile(repo: String, branch: String, path: String, pat: String = ""): Pair<String?, String> {
        val ts = System.currentTimeMillis() / 1000L
        val rawUrl = "https://raw.githubusercontent.com/$repo/$branch/$path?t=$ts"
        var lastErr = "NET"

        try {
            val req = Request.Builder()
                .url(rawUrl)
                .header("Cache-Control", "no-cache")
                .header("User-Agent", "ZXVipVisit/7.0")
                .get()
                .build()
            DirectOb56Engine.httpClient.newCall(req).execute().use { resp ->
                if (resp.isSuccessful) {
                    val txt = resp.body?.string()
                    if (!txt.isNullOrBlank()) return Pair(txt, "RAW")
                }
                lastErr = "RAW_${resp.code}"
            }
        } catch (e: Exception) {
            lastErr = "RAW_${e.javaClass.simpleName}"
        }

        val apiUrl = "https://api.github.com/repos/$repo/contents/$path?ref=$branch"
        try {
            val builder = Request.Builder()
                .url(apiUrl)
                .header("Accept", "application/vnd.github.raw+json")
                .header("Cache-Control", "no-cache")
                .header("User-Agent", "ZXVipVisit/7.0")
            if (pat.isNotBlank()) {
                builder.header("Authorization", "Bearer $pat")
            }
            DirectOb56Engine.httpClient.newCall(builder.get().build()).execute().use { resp ->
                if (resp.isSuccessful) {
                    val txt = resp.body?.string()
                    if (!txt.isNullOrBlank()) return Pair(txt, "API")
                }
                lastErr = "$lastErr|API_${resp.code}"
            }
        } catch (e: Exception) {
            lastErr = "$lastErr|API_${e.javaClass.simpleName}"
        }

        val cdnUrl = "https://cdn.jsdelivr.net/gh/$repo@$branch/$path"
        try {
            val req = Request.Builder()
                .url(cdnUrl)
                .header("User-Agent", "ZXVipVisit/7.0")
                .get()
                .build()
            DirectOb56Engine.httpClient.newCall(req).execute().use { resp ->
                if (resp.isSuccessful) {
                    val txt = resp.body?.string()
                    if (!txt.isNullOrBlank()) return Pair(txt, "CDN")
                }
                lastErr = "$lastErr|CDN_${resp.code}"
            }
        } catch (e: Exception) {
            lastErr = "$lastErr|CDN_${e.javaClass.simpleName}"
        }

        return Pair(null, lastErr)
    }

    private fun detectRepoBranch(repo: String, pat: String, fallback: String): String {
        return try {
            val req = Request.Builder()
                .url("https://api.github.com/repos/$repo")
                .header("Authorization", "Bearer $pat")
                .header("Accept", "application/vnd.github+json")
                .header("User-Agent", "ZXVipVisit-Admin/10.0")
                .get()
                .build()
            DirectOb56Engine.httpClient.newCall(req).execute().use { r ->
                if (r.code == 200) {
                    val b = JSONObject(r.body?.string().orEmpty()).optString("default_branch", "")
                    if (b.isNotBlank()) b else fallback
                } else {
                    fallback
                }
            }
        } catch (_: Exception) {
            fallback
        }
    }

    private fun pushFileToGitHub(
        repo: String,
        branch: String,
        pat: String,
        filePath: String,
        contentText: String,
        commitMsg: String
    ): Pair<Boolean, String> {
        val cleanRepo = repo.trim().removePrefix("https://github.com/").removePrefix("http://github.com/").removeSuffix(".git").trim('/')
        if (!cleanRepo.contains("/") || pat.isBlank()) {
            return Pair(false, "Cloud Repo or GitHub Token not set")
        }
        val apiUrl = "https://api.github.com/repos/$cleanRepo/contents/$filePath"
        var activeBranch = branch.trim().ifEmpty { "main" }
        val b64 = Base64.encodeToString(contentText.toByteArray(Charsets.UTF_8), Base64.NO_WRAP)

        var lastErr = "Cloud push failed"
        for (attempt in 0 until 3) {
            var sha = ""
            try {
                val getReq = Request.Builder()
                    .url("$apiUrl?ref=$activeBranch")
                    .header("Authorization", "Bearer $pat")
                    .header("Accept", "application/vnd.github+json")
                    .header("User-Agent", "ZXVipVisit-Admin/10.0")
                    .get()
                    .build()
                DirectOb56Engine.httpClient.newCall(getReq).execute().use { r ->
                    if (r.code == 200) {
                        val txt = r.body?.string().orEmpty()
                        sha = JSONObject(txt).optString("sha", "")
                    }
                }
            } catch (_: Exception) {
            }

            val payload = JSONObject()
                .put("message", commitMsg)
                .put("content", b64)
                .put("branch", activeBranch)
            if (sha.isNotEmpty()) {
                payload.put("sha", sha)
            }

            try {
                val putReq = Request.Builder()
                    .url(apiUrl)
                    .header("Authorization", "Bearer $pat")
                    .header("Accept", "application/vnd.github+json")
                    .header("User-Agent", "ZXVipVisit-Admin/10.0")
                    .put(payload.toString().toRequestBody("application/json; charset=utf-8".toMediaType()))
                    .build()
                DirectOb56Engine.httpClient.newCall(putReq).execute().use { resp ->
                    if (resp.code == 200 || resp.code == 201) {
                        return Pair(true, "PUBLIC SYNCED")
                    }
                    val err = resp.body?.string().orEmpty().take(100)
                    lastErr = "GitHub HTTP ${resp.code}: $err"
                    if (attempt < 2 && (resp.code == 409 || resp.code == 422)) {
                        try { Thread.sleep(300L) } catch (_: Exception) {}
                    } else if (attempt == 0 && resp.code == 404) {
                        val detected = detectRepoBranch(cleanRepo, pat, activeBranch)
                        if (detected != activeBranch) {
                            activeBranch = detected
                        } else {
                            return Pair(false, lastErr)
                        }
                    } else {
                        return Pair(false, lastErr)
                    }
                }
            } catch (e: Exception) {
                return Pair(false, "Cloud err: ${e.javaClass.simpleName}")
            }
        }
        return Pair(false, lastErr)
    }

    suspend fun testCloudConnection(context: Context): CloudOpResult = withContext(Dispatchers.IO) {
        val cfg = AppConfigStore.load(context)
        if (!cfg.cloudRepo.contains("/")) {
            return@withContext CloudOpResult(false, "Invalid repo format (use owner/repo)")
        }
        val (pubTxt, pubSrc) = fetchPublicFile(cfg.cloudRepo, cfg.cloudBranch, STATE_PATH, "")
        val pubStatus = if (pubTxt != null) "PUBLIC READ OK ($pubSrc)" else "PUBLIC READ FAIL ($pubSrc)"

        var writeStatus = "PAT NOT SET"
        var writeOk = false
        if (cfg.cloudPat.isNotBlank()) {
            try {
                val req = Request.Builder()
                    .url("https://api.github.com/repos/${cfg.cloudRepo}")
                    .header("Authorization", "Bearer ${cfg.cloudPat}")
                    .header("Accept", "application/vnd.github+json")
                    .header("User-Agent", "ZXVipVisit-Admin/7.0")
                    .get()
                    .build()
                DirectOb56Engine.httpClient.newCall(req).execute().use { resp ->
                    if (resp.code == 200) {
                        val j = JSONObject(resp.body?.string().orEmpty())
                        val isPriv = j.optBoolean("private", false)
                        val canPush = j.optJSONObject("permissions")?.optBoolean("push", false) ?: false
                        writeOk = canPush
                        val vis = if (isPriv) "PRIVATE (MAKE PUBLIC!)" else "PUBLIC"
                        writeStatus = "REPO:$vis | WRITE:${if (canPush) "OK" else "NO"}"
                    } else {
                        writeStatus = "PAT HTTP ${resp.code}"
                    }
                }
            } catch (e: Exception) {
                writeStatus = "PAT ${e.javaClass.simpleName}"
            }
        }
        CloudOpResult(pubTxt != null && (cfg.cloudPat.isBlank() || writeOk), "$pubStatus • $writeStatus")
    }

    suspend fun pullPublicCloudAll(context: Context, force: Boolean = false): CloudOpResult = withContext(Dispatchers.IO) {
        val now = System.currentTimeMillis()
        if (!force && lastPublicPullMs > 0L && (now - lastPublicPullMs) < 15_000L) {
            val existingTotal = LocalVaultStore.getRegionCounts(context).values.sumOf { it.second }
            return@withContext CloudOpResult(true, "Synced ($existingTotal JWT)", existingTotal)
        }

        val cfg = AppConfigStore.load(context)
        if (!cfg.cloudRepo.contains("/")) {
            return@withContext CloudOpResult(false, "Cloud repo not configured")
        }

        val (stateTxt, stateErr) = fetchPublicFile(cfg.cloudRepo, cfg.cloudBranch, STATE_PATH, cfg.cloudPat)
        val regionsInCloud = HashSet<String>()
        var stateParsed = false
        var bcTitle = ""

        if (!stateTxt.isNullOrBlank() && stateTxt.trim().startsWith("{")) {
            try {
                val root = JSONObject(stateTxt)
                AppConfigStore.applyCloudStateJson(context, root)
                stateParsed = true
                val bcObj = root.optJSONObject("broadcast")
                if (bcObj != null && bcObj.optBoolean("active", false)) {
                    bcTitle = bcObj.optString("title", "").trim()
                }
                val regObj = root.optJSONObject("regions")
                if (regObj != null) {
                    val keys = regObj.keys()
                    while (keys.hasNext()) {
                        val k = keys.next()
                        if (regObj.optInt(k, 0) > 0) {
                            regionsInCloud.add(LocalVaultStore.normalizeRegion(k))
                        }
                    }
                }
            } catch (_: Exception) {
            }
        }

        val regionsToPull = if (regionsInCloud.isNotEmpty()) {
            regionsInCloud.toList()
        } else {
            listOf("BD", "IND")
        }

        var pulledTotal = 0
        for (reg in regionsToPull) {
            val (tokTxt, _) = fetchPublicFile(cfg.cloudRepo, cfg.cloudBranch, regionCloudPath(reg), cfg.cloudPat)
            if (!tokTxt.isNullOrBlank()) {
                val trimmed = tokTxt.trim()
                if (trimmed.startsWith("[") || trimmed.startsWith("{")) {
                    val parsed = LocalVaultStore.parseImportedTokensJson(trimmed, reg)
                    val hasLocalAccounts = LocalVaultStore.loadRegionAccounts(context, reg).isNotEmpty()
                    LocalVaultStore.saveRegionTokens(context, reg, parsed, merge = hasLocalAccounts)
                    pulledTotal += parsed.size
                }
            }
        }

        if (stateParsed && !isAdminCloudConfigured(context)) {
            for (reg in LocalVaultStore.SUPPORTED_REGIONS) {
                if (reg !in regionsInCloud && LocalVaultStore.loadRegionAccounts(context, reg).isEmpty()) {
                    LocalVaultStore.saveRegionTokens(context, reg, emptyList(), merge = false)
                }
            }
        }

        for (pReg in listOf("ALL", "IND")) {
            val (pTxt, _) = fetchPublicFile(cfg.cloudRepo, cfg.cloudBranch, proxyCloudPath(pReg), cfg.cloudPat)
            if (!pTxt.isNullOrBlank()) {
                AppConfigStore.saveGenProxies(context, pTxt, region = pReg, merge = true)
            }
        }
        val success = stateParsed || pulledTotal > 0
        if (success) {
            lastPublicPullMs = System.currentTimeMillis()
        }
        val bcPart = if (bcTitle.isNotBlank()) " + BC:$bcTitle" else ""
        val msg = if (success) {
            "Synced $pulledTotal public JWT$bcPart"
        } else {
            "Sync failed (${cfg.cloudRepo}): $stateErr"
        }
        CloudOpResult(ok = success, message = msg, tokensPulled = pulledTotal)
    }

    suspend fun pullSingleRegionFromCloud(context: Context, region: String): Int = withContext(Dispatchers.IO) {
        val cfg = AppConfigStore.load(context)
        if (!cfg.cloudRepo.contains("/")) return@withContext 0
        val targets = if (region.equals("AUTO", true)) {
            listOf("BD", "IND", "SG", "ID", "PK", "BR")
        } else {
            listOf(LocalVaultStore.normalizeRegion(region))
        }
        var total = 0
        for (r in targets) {
            val (txt, _) = fetchPublicFile(cfg.cloudRepo, cfg.cloudBranch, regionCloudPath(r), cfg.cloudPat)
            if (!txt.isNullOrBlank()) {
                val trimmed = txt.trim()
                if (trimmed.startsWith("[") || trimmed.startsWith("{")) {
                    val parsed = LocalVaultStore.parseImportedTokensJson(trimmed, r)
                    val hasLocal = LocalVaultStore.loadRegionAccounts(context, r).isNotEmpty()
                    LocalVaultStore.saveRegionTokens(context, r, parsed, merge = hasLocal)
                    total += parsed.size
                }
            }
        }
        total
    }

    private fun buildStateJson(context: Context): String {
        val cfg = AppConfigStore.load(context)
        val counts = LocalVaultStore.getRegionCounts(context)
        val regObj = JSONObject()
        for ((r, pair) in counts) {
            if (pair.second > 0) {
                regObj.put(r, pair.second)
            }
        }
        val cfgObj = JSONObject()
            .put("channel_url", cfg.channelUrl)
            .put("channel_handle", cfg.channelHandle)
            .put("max_visits", cfg.maxVisits)
            .put("default_delay", cfg.defaultDelay.toDouble())
            .put("default_concurrency", cfg.defaultConcurrency)
            .put("cooldown_minutes", cfg.cooldownMinutes)
            .put("allow_user_accounts", cfg.allowUserAccounts)
            .put("user_own_bypass_cooldown", cfg.userOwnBypassCooldown)
            .put("maintenance", cfg.maintenance)
            .put("maintenance_msg", cfg.maintenanceMsg)

        val bc = cfg.broadcast
        val bcObj = JSONObject()
            .put("id", bc.id)
            .put("active", bc.active)
            .put("title", bc.title)
            .put("message", bc.message)
            .put("type", bc.type)
            .put("mode", bc.mode)
            .put("btn_text", bc.btnText)
            .put("btn_url", bc.btnUrl)
            .put("created_at", bc.createdAt)

        return JSONObject()
            .put("updated_at", System.currentTimeMillis() / 1000L)
            .put("config", cfgObj)
            .put("broadcast", bcObj)
            .put("regions", regObj)
            .toString(2)
    }

    suspend fun publishStateToPublic(context: Context, commitMsg: String): CloudOpResult = withContext(Dispatchers.IO) {
        val cfg = AppConfigStore.load(context)
        val stateJson = buildStateJson(context)
        val (ok, msg) = pushFileToGitHub(cfg.cloudRepo, cfg.cloudBranch, cfg.cloudPat, STATE_PATH, stateJson, commitMsg)
        CloudOpResult(ok, msg)
    }

    suspend fun publishRegionTokensToPublic(context: Context, region: String): CloudOpResult = withContext(Dispatchers.IO) {
        val cfg = AppConfigStore.load(context)
        val reg = LocalVaultStore.normalizeRegion(region)
        val tokens = LocalVaultStore.loadRegionTokens(context, reg)
        val arr = JSONArray()
        for (t in tokens) {
            arr.put(
                JSONObject()
                    .put("uid", t.uid)
                    .put("token", t.token)
                    .put("region", t.region)
                    .put("server_url", t.serverUrl)
                    .put("updated_at", t.updatedAt)
            )
        }
        val (okTok, msgTok) = pushFileToGitHub(
            cfg.cloudRepo,
            cfg.cloudBranch,
            cfg.cloudPat,
            regionCloudPath(reg),
            arr.toString(),
            "Publish public $reg tokens (${tokens.size})"
        )
        if (!okTok) {
            return@withContext CloudOpResult(false, msgTok)
        }
        val (okSt, msgSt) = pushFileToGitHub(
            cfg.cloudRepo,
            cfg.cloudBranch,
            cfg.cloudPat,
            STATE_PATH,
            buildStateJson(context),
            "Update public cloud state [$reg:${tokens.size}]"
        )
        CloudOpResult(okSt, if (okSt) "PUBLIC LIVE ($reg: ${tokens.size} JWT)" else msgSt, tokens.size)
    }

    suspend fun publishAllRegionsToPublic(context: Context): CloudOpResult = withContext(Dispatchers.IO) {
        val cfg = AppConfigStore.load(context)
        if (!cfg.cloudRepo.contains("/") || cfg.cloudPat.isBlank()) {
            return@withContext CloudOpResult(false, "Set Repo & GitHub Token in CLOUD SYNC tab")
        }
        var totalPub = 0
        var lastErr = ""
        for (reg in LocalVaultStore.SUPPORTED_REGIONS) {
            val toks = LocalVaultStore.loadRegionTokens(context, reg)
            if (toks.isEmpty()) continue
            val arr = JSONArray()
            for (t in toks) {
                arr.put(
                    JSONObject()
                        .put("uid", t.uid)
                        .put("token", t.token)
                        .put("region", t.region)
                        .put("server_url", t.serverUrl)
                        .put("updated_at", t.updatedAt)
                )
            }
            val (ok, msg) = pushFileToGitHub(
                cfg.cloudRepo,
                cfg.cloudBranch,
                cfg.cloudPat,
                regionCloudPath(reg),
                arr.toString(),
                "Publish public $reg tokens (${toks.size})"
            )
            if (ok) totalPub += toks.size else lastErr = msg
        }
        val (okSt, msgSt) = pushFileToGitHub(
            cfg.cloudRepo,
            cfg.cloudBranch,
            cfg.cloudPat,
            STATE_PATH,
            buildStateJson(context),
            "Publish public state ($totalPub JWT)"
        )
        if (okSt) {
            CloudOpResult(true, "PUBLISHED $totalPub PUBLIC JWT + STATE", totalPub)
        } else {
            CloudOpResult(false, lastErr.ifEmpty { msgSt })
        }
    }

    suspend fun publishRegionAccountsToCloud(context: Context, region: String): CloudOpResult = withContext(Dispatchers.IO) {
        val cfg = AppConfigStore.load(context)
        if (!cfg.cloudRepo.contains("/") || cfg.cloudPat.isBlank()) {
            return@withContext CloudOpResult(false, "Set Repo & GitHub Token in CLOUD SYNC tab")
        }
        val reg = LocalVaultStore.normalizeRegion(region)
        val txt = LocalVaultStore.readRegionAccountsText(context, reg, userOwn = false)
        val path = "cloud_data/accounts_${reg.lowercase()}.txt"
        val cnt = LocalVaultStore.loadRegionAccounts(context, reg, userOwn = false).size
        val (ok, msg) = pushFileToGitHub(
            cfg.cloudRepo,
            cfg.cloudBranch,
            cfg.cloudPat,
            path,
            txt,
            "Admin upload $path ($cnt accounts)"
        )
        CloudOpResult(ok, if (ok) "UPLOADED $path ($cnt acc) • 4H AUTO-GEN ACTIVE" else msg, cnt)
    }

    suspend fun triggerAutoTokenWorkflow(context: Context, force: Boolean = true): CloudOpResult = withContext(Dispatchers.IO) {
        val cfg = AppConfigStore.load(context)
        if (!cfg.cloudRepo.contains("/") || cfg.cloudPat.isBlank()) {
            return@withContext CloudOpResult(false, "Set Repo & GitHub Token in CLOUD SYNC tab")
        }
        val url = "https://api.github.com/repos/${cfg.cloudRepo}/actions/workflows/auto_refresh_tokens.yml/dispatches"
        val payload = JSONObject()
            .put("ref", cfg.cloudBranch)
            .put("inputs", JSONObject().put("force", force.toString()))
        try {
            val req = Request.Builder()
                .url(url)
                .header("Authorization", "Bearer ${cfg.cloudPat}")
                .header("Accept", "application/vnd.github+json")
                .header("User-Agent", "ZXVipVisit-Admin/8.0")
                .post(payload.toString().toRequestBody("application/json; charset=utf-8".toMediaType()))
                .build()
            DirectOb56Engine.httpClient.newCall(req).execute().use { resp ->
                if (resp.code == 204 || resp.code == 200) {
                    CloudOpResult(true, "4H AUTO-GEN WORKFLOW TRIGGERED ON GITHUB!")
                } else {
                    val err = resp.body?.string().orEmpty().take(90)
                    CloudOpResult(false, "Workflow HTTP ${resp.code}: $err")
                }
            }
        } catch (e: Exception) {
            CloudOpResult(false, "Workflow err: ${e.javaClass.simpleName}")
        }
    }

    suspend fun sendUserHeartbeat(
        context: Context,
        region: String = "AUTO",
        visitsDelta: Int = 0,
        accountsDelta: Int = 0
    ) = withContext(Dispatchers.IO) {
        val (myVisits, myGen) = AppConfigStore.addLocalUserStats(context, visitsDelta, accountsDelta)
        val cfg = AppConfigStore.load(context)
        if (!cfg.cloudRepo.contains("/") || cfg.cloudPat.length < 10) return@withContext
        val devId = AppConfigStore.getDeviceId(context)
        val nowSec = System.currentTimeMillis() / 1000L
        val modelName = "${Build.MANUFACTURER} ${Build.MODEL}".trim().take(36)
        val body = JSONObject()
            .put("device_id", devId)
            .put("model", modelName)
            .put("android", Build.VERSION.RELEASE ?: "13")
            .put("app_ver", "12.0")
            .put("region", region.ifBlank { "AUTO" })
            .put("total_visits", myVisits)
            .put("accounts_gen", myGen)
            .put("first_seen", AppConfigStore.getFirstSeenTs(context))
            .put("last_seen", nowSec)
            .toString(2)
        pushFileToGitHub(
            cfg.cloudRepo,
            cfg.cloudBranch,
            cfg.cloudPat,
            "cloud_data/users/u_$devId.json",
            body,
            "User sync u_$devId"
        )
    }

    suspend fun fetchCloudUsersReport(context: Context): CloudUsersReport = withContext(Dispatchers.IO) {
        val cfg = AppConfigStore.load(context)
        if (!cfg.cloudRepo.contains("/")) {
            return@withContext CloudUsersReport(ok = false, message = "Cloud repo not configured")
        }
        val listUrl = "https://api.github.com/repos/${cfg.cloudRepo}/contents/cloud_data/users?ref=${cfg.cloudBranch}"
        val builder = Request.Builder()
            .url(listUrl)
            .header("Accept", "application/vnd.github+json")
            .header("User-Agent", "ZXVipVisit-Admin/12.0")
        if (cfg.cloudPat.isNotBlank()) {
            builder.header("Authorization", "Bearer ${cfg.cloudPat}")
        }
        val filesList = ArrayList<String>()
        try {
            DirectOb56Engine.httpClient.newCall(builder.get().build()).execute().use { resp ->
                if (resp.code == 404) {
                    return@withContext CloudUsersReport(ok = true, totalUsers = 0, message = "No user heartbeats yet")
                }
                if (!resp.isSuccessful) {
                    return@withContext CloudUsersReport(ok = false, message = "Users API HTTP ${resp.code}")
                }
                val arr = JSONArray(resp.body?.string().orEmpty())
                for (i in 0 until arr.length()) {
                    val obj = arr.optJSONObject(i)
                    if (obj != null) {
                        val fname = obj.optString("name", "")
                        if (fname.endsWith(".json")) {
                            filesList.add("cloud_data/users/$fname")
                        }
                    }
                }
            }
        } catch (e: Exception) {
            return@withContext CloudUsersReport(ok = false, message = "Users err: ${e.javaClass.simpleName}")
        }

        val totalUsers = filesList.size
        val nowSec = System.currentTimeMillis() / 1000L
        val records = ArrayList<CloudUserRecord>()
        var active24h = 0
        var totalVisitsAll = 0L
        var totalGenAll = 0L

        for (fpath in filesList.take(35)) {
            val (txt, _) = fetchPublicFile(cfg.cloudRepo, cfg.cloudBranch, fpath, cfg.cloudPat)
            if (txt.isNullOrBlank() || !txt.trim().startsWith("{")) continue
            try {
                val j = JSONObject(txt)
                val lastSeen = j.optLong("last_seen", 0L)
                val tv = j.optLong("total_visits", 0L)
                val tg = j.optLong("accounts_gen", 0L)
                if (nowSec - lastSeen <= 86400L) active24h++
                totalVisitsAll += tv
                totalGenAll += tg
                records.add(
                    CloudUserRecord(
                        deviceId = j.optString("device_id", fpath.substringAfterLast("/").removeSuffix(".json")),
                        model = j.optString("model", "Android"),
                        androidVer = j.optString("android", ""),
                        appVer = j.optString("app_ver", "12.0"),
                        region = j.optString("region", "AUTO"),
                        totalVisits = tv,
                        accountsGen = tg,
                        lastSeenSec = lastSeen
                    )
                )
            } catch (_: Exception) {
            }
        }

        records.sortByDescending { it.lastSeenSec }
        CloudUsersReport(
            ok = true,
            totalUsers = totalUsers,
            active24h = active24h,
            totalVisitsAll = totalVisitsAll,
            totalAccountsGenAll = totalGenAll,
            users = records,
            message = "Loaded $totalUsers users ($active24h active 24h)"
        )
    }

    suspend fun mergeAndPushGeneratedAccounts(
        context: Context,
        region: String,
        newAccounts: List<GuestAccount>,
        newTokens: List<CachedToken>
    ): CloudOpResult = withContext(Dispatchers.IO) {
        writeMutex.withLock {
        val cfg = AppConfigStore.load(context)
        if (!cfg.cloudRepo.contains("/") || cfg.cloudPat.length < 10) {
            return@withLock CloudOpResult(false, "Saved locally (set ZX_CLOUD_PAT for auto cloud sync)")
        }
        val reg = LocalVaultStore.normalizeRegion(region)
        val accPath = "cloud_data/accounts_${reg.lowercase()}.txt"
        val tokPath = regionCloudPath(reg)

        val (existingAccTxt, _) = fetchPublicFile(cfg.cloudRepo, cfg.cloudBranch, accPath, cfg.cloudPat)
        val existingAccs = if (!existingAccTxt.isNullOrBlank()) {
            LocalVaultStore.parseAccountLines(existingAccTxt, reg)
        } else {
            emptyList()
        }
        val mergedAccLines = ArrayList<String>()
        val seenUid = HashSet<String>()
        for (a in existingAccs + newAccounts) {
            if (a.uid.isNotBlank() && a.password.isNotBlank() && seenUid.add(a.uid)) {
                mergedAccLines.add("${a.uid}:${a.password}")
            }
        }
        if (mergedAccLines.isNotEmpty()) {
            pushFileToGitHub(
                cfg.cloudRepo,
                cfg.cloudBranch,
                cfg.cloudPat,
                accPath,
                mergedAccLines.joinToString("\n") + "\n",
                "Cloud gen sync $reg (+${newAccounts.size} acc, total:${mergedAccLines.size})"
            )
        }

        val (existingTokTxt, _) = fetchPublicFile(cfg.cloudRepo, cfg.cloudBranch, tokPath, cfg.cloudPat)
        val existingToks = if (!existingTokTxt.isNullOrBlank()) {
            LocalVaultStore.parseImportedTokensJson(existingTokTxt, reg)
        } else {
            emptyList()
        }
        val byKey = LinkedHashMap<String, CachedToken>()
        for (t in existingToks + newTokens) {
            if (t.token.isNotBlank() && ProtoCodec.isJwtValid(t.token)) {
                val k = t.uid.ifBlank { t.token }
                byKey[k] = t.copy(region = reg)
            }
        }
        val arr = JSONArray()
        for (t in byKey.values) {
            arr.put(
                JSONObject()
                    .put("uid", t.uid)
                    .put("token", t.token)
                    .put("region", t.region)
                    .put("server_url", t.serverUrl)
                    .put("updated_at", t.updatedAt)
            )
        }
        val (okTok, msgTok) = pushFileToGitHub(
            cfg.cloudRepo,
            cfg.cloudBranch,
            cfg.cloudPat,
            tokPath,
            arr.toString(),
            "Cloud JWT sync $reg (+${newTokens.size}, total:${byKey.size})"
        )
        if (okTok) {
            LocalVaultStore.saveRegionTokens(context, reg, byKey.values.toList(), merge = true, userOwn = false)
            pushFileToGitHub(
                cfg.cloudRepo,
                cfg.cloudBranch,
                cfg.cloudPat,
                STATE_PATH,
                buildMergedRemoteStateJson(context, reg, byKey.size),
                "Update cloud state [$reg:${byKey.size}]"
            )
        }
            CloudOpResult(okTok, if (okTok) "CLOUD DB +${newTokens.size} JWT ($reg total:${byKey.size})" else msgTok, byKey.size)
        }
    }

    suspend fun pullCloudAccountsAll(context: Context): CloudOpResult = withContext(Dispatchers.IO) {
        val cfg = AppConfigStore.load(context)
        if (!cfg.cloudRepo.contains("/")) return@withContext CloudOpResult(false, "Cloud repo not configured")
        var total = 0
        for (reg in LocalVaultStore.SUPPORTED_REGIONS) {
            val accPath = "cloud_data/accounts_${reg.lowercase()}.txt"
            val (txt, _) = fetchPublicFile(cfg.cloudRepo, cfg.cloudBranch, accPath, cfg.cloudPat)
            if (!txt.isNullOrBlank()) {
                val parsed = LocalVaultStore.parseAccountLines(txt, reg)
                if (parsed.isNotEmpty()) {
                    LocalVaultStore.saveRegionAccounts(context, reg, parsed, replace = false, userOwn = false)
                    total += parsed.size
                }
            }
        }
        CloudOpResult(total > 0, if (total > 0) "Pulled $total cloud accounts" else "No cloud accounts found", total)
    }

    private fun proxyCloudPath(region: String): String {
        return if (region.trim().uppercase() in setOf("IND", "IN")) "cloud_data/proxies_ind.txt" else "cloud_data/proxies.txt"
    }

    private fun buildMergedRemoteStateJson(context: Context, updatedRegion: String? = null, updatedCount: Int? = null): String {
        val cfg = AppConfigStore.load(context)
        val existingObj = try {
            val (raw, _) = fetchPublicFile(cfg.cloudRepo, cfg.cloudBranch, STATE_PATH, cfg.cloudPat)
            if (!raw.isNullOrBlank() && raw.trim().startsWith("{")) JSONObject(raw) else null
        } catch (_: Exception) {
            null
        }

        val regObj = JSONObject()
        existingObj?.optJSONObject("regions")?.let { oldR ->
            val ks = oldR.keys()
            while (ks.hasNext()) {
                val k = ks.next()
                val v = oldR.optInt(k, 0)
                if (v > 0) regObj.put(k, v)
            }
        }
        val localCounts = LocalVaultStore.getRegionCounts(context, userOwn = false)
        for ((r, pair) in localCounts) {
            if (pair.second > 0) {
                val prev = regObj.optInt(r, 0)
                regObj.put(r, maxOf(prev, pair.second))
            }
        }
        if (updatedRegion != null && updatedCount != null) {
            val nreg = LocalVaultStore.normalizeRegion(updatedRegion)
            if (updatedCount > 0) regObj.put(nreg, updatedCount) else regObj.remove(nreg)
        }

        val cfgObj = existingObj?.optJSONObject("config") ?: JSONObject()
            .put("channel_url", cfg.channelUrl)
            .put("channel_handle", cfg.channelHandle)
            .put("max_visits", cfg.maxVisits)
            .put("default_delay", cfg.defaultDelay.toDouble())
            .put("default_concurrency", cfg.defaultConcurrency)
            .put("cooldown_minutes", cfg.cooldownMinutes)
            .put("allow_user_accounts", cfg.allowUserAccounts)
            .put("user_own_bypass_cooldown", cfg.userOwnBypassCooldown)
            .put("maintenance", cfg.maintenance)
            .put("maintenance_msg", cfg.maintenanceMsg)

        val bcObj = existingObj?.optJSONObject("broadcast") ?: JSONObject()
            .put("id", cfg.broadcast.id)
            .put("active", cfg.broadcast.active)
            .put("title", cfg.broadcast.title)
            .put("message", cfg.broadcast.message)
            .put("type", cfg.broadcast.type)
            .put("mode", cfg.broadcast.mode)
            .put("btn_text", cfg.broadcast.btnText)
            .put("btn_url", cfg.broadcast.btnUrl)
            .put("created_at", cfg.broadcast.createdAt)

        return JSONObject()
            .put("updated_at", System.currentTimeMillis() / 1000L)
            .put("config", cfgObj)
            .put("broadcast", bcObj)
            .put("regions", regObj)
            .toString(2)
    }

    suspend fun publishProxiesToCloud(context: Context, region: String = "ALL"): CloudOpResult = withContext(Dispatchers.IO) {
        writeMutex.withLock {
            val cfg = AppConfigStore.load(context)
            if (!cfg.cloudRepo.contains("/") || cfg.cloudPat.length < 10) {
                return@withLock CloudOpResult(false, "Set Repo & GitHub Token in CLOUD SYNC tab")
            }
            val list = AppConfigStore.loadGenProxies(context, region)
            val path = proxyCloudPath(region)
            val txt = if (list.isEmpty()) "" else list.joinToString("\n") + "\n"
            val (ok, msg) = pushFileToGitHub(
                cfg.cloudRepo,
                cfg.cloudBranch,
                cfg.cloudPat,
                path,
                txt,
                "Admin publish $path (${list.size} proxies)"
            )
            CloudOpResult(ok, if (ok) "PUBLISHED ${list.size} PROXIES ($path)" else msg, list.size)
        }
    }

    suspend fun pullProxiesFromCloud(context: Context): CloudOpResult = withContext(Dispatchers.IO) {
        val cfg = AppConfigStore.load(context)
        if (!cfg.cloudRepo.contains("/")) return@withContext CloudOpResult(false, "Cloud repo not set")
        var total = 0
        for (reg in listOf("ALL", "IND")) {
            val (txt, _) = fetchPublicFile(cfg.cloudRepo, cfg.cloudBranch, proxyCloudPath(reg), cfg.cloudPat)
            if (!txt.isNullOrBlank()) {
                val n = AppConfigStore.saveGenProxies(context, txt, region = reg, merge = true)
                total += n
            }
        }
        CloudOpResult(total > 0, if (total > 0) "Synced $total cloud proxies" else "No cloud proxies yet", total)
    }
}
