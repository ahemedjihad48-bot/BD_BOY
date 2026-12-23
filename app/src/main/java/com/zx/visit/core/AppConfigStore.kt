package com.zx.visit.core

import android.content.Context
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest
import java.util.UUID

data class BroadcastMessage(
    val id: String = "",
    val active: Boolean = false,
    val title: String = "",
    val message: String = "",
    val type: String = "INFO",
    val mode: String = "BANNER",
    val btnText: String = "",
    val btnUrl: String = "",
    val createdAt: Long = 0L
)

data class LiveAppConfig(
    val channelUrl: String,
    val channelHandle: String,
    val maxVisits: Int,
    val defaultDelay: Float,
    val defaultConcurrency: Int,
    val cooldownMinutes: Int,
    val allowUserAccounts: Boolean,
    val userOwnBypassCooldown: Boolean,
    val adminLocalBypass: Boolean,
    val maintenance: Boolean,
    val maintenanceMsg: String,
    val cloudRepo: String,
    val cloudBranch: String,
    val cloudPat: String,
    val broadcast: BroadcastMessage
)

object AppConfigStore {
    private const val PREF_NAME = "zx_vip_cloud_v13"
    private const val RL_FILE = ".zx_rl_stamp"

    fun defaultCloudRepo(): String {
        val raw = NativeShield.resolveCloudRepo().trim().trim('/')
        return if (raw.contains("/")) raw else "ahemedjihad48-bot/BD_BOY"
    }

    fun defaultCloudBranch(): String {
        return NativeShield.resolveCloudBranch().trim().ifEmpty { "main" }
    }

    fun getDeviceId(context: Context): String {
        val p = context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
        var id = p.getString("device_uid", "").orEmpty().trim()
        if (id.length < 8) {
            id = UUID.randomUUID().toString().replace("-", "").take(12).lowercase()
            p.edit().putString("device_uid", id).putLong("first_seen_ts", System.currentTimeMillis() / 1000L).apply()
        }
        return id
    }

    fun getFirstSeenTs(context: Context): Long {
        val p = context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
        val ts = p.getLong("first_seen_ts", 0L)
        if (ts > 0L) return ts
        val now = System.currentTimeMillis() / 1000L
        p.edit().putLong("first_seen_ts", now).apply()
        return now
    }

    fun addLocalUserStats(context: Context, visitsDelta: Int, genDelta: Int): Pair<Long, Long> {
        val p = context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
        val v = p.getLong("my_total_visits", 0L) + visitsDelta.coerceAtLeast(0)
        val g = p.getLong("my_total_gen", 0L) + genDelta.coerceAtLeast(0)
        p.edit().putLong("my_total_visits", v).putLong("my_total_gen", g).apply()
        return Pair(v, g)
    }

    fun getLocalUserStats(context: Context): Pair<Long, Long> {
        val p = context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
        return Pair(p.getLong("my_total_visits", 0L), p.getLong("my_total_gen", 0L))
    }

    private fun proxyPrefKey(region: String): String {
        return if (region.trim().uppercase() in setOf("IND", "IN")) "gen_proxies_ind" else "gen_proxies"
    }

    fun normalizeProxyLines(rawText: String): List<String> {
        return rawText.lineSequence()
            .map { it.trim().removePrefix("http://").removePrefix("https://") }
            .filter { it.isNotEmpty() && !it.startsWith("#") && it.contains(":") && !it.contains(" ") }
            .distinct()
            .take(500)
            .toList()
    }

    fun saveGenProxies(context: Context, rawText: String, region: String = "ALL", merge: Boolean = false): Int {
        val incoming = normalizeProxyLines(rawText)
        val combined = if (merge) {
            (loadGenProxies(context, region) + incoming).distinct().take(500)
        } else {
            incoming
        }
        val p = context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
        p.edit().putString(proxyPrefKey(region), combined.joinToString("\n")).apply()
        return combined.size
    }

    fun loadGenProxies(context: Context, region: String = "ALL"): List<String> {
        val p = context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
        return p.getString(proxyPrefKey(region), "").orEmpty()
            .lineSequence()
            .map { it.trim() }
            .filter { it.isNotEmpty() && !it.startsWith("#") && it.contains(":") }
            .toList()
    }

    fun loadProxiesForRegionGen(context: Context, region: String): List<String> {
        val isInd = region.trim().uppercase() in setOf("IND", "IN")
        val indList = loadGenProxies(context, "IND")
        val globalList = loadGenProxies(context, "ALL")
        return if (isInd) {
            if (indList.isNotEmpty()) indList else globalList
        } else {
            (globalList + indList).distinct()
        }
    }

    fun load(context: Context): LiveAppConfig {
        val p = context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
        val nativeCh = NativeShield.resolveChannel()
        val nativeRepo = defaultCloudRepo()
        val nativeBranch = defaultCloudBranch()
        val builtInPat = try { NativeShield.resolveBuiltInPat().trim() } catch (_: Exception) { "" }

        val bc = BroadcastMessage(
            id = p.getString("bc_id", "").orEmpty(),
            active = p.getBoolean("bc_active", false),
            title = p.getString("bc_title", "").orEmpty(),
            message = p.getString("bc_message", "").orEmpty(),
            type = p.getString("bc_type", "INFO").orEmpty().ifBlank { "INFO" },
            mode = p.getString("bc_mode", "BANNER").orEmpty().ifBlank { "BANNER" },
            btnText = p.getString("bc_btn_text", "").orEmpty(),
            btnUrl = p.getString("bc_btn_url", "").orEmpty(),
            createdAt = p.getLong("bc_created", 0L)
        )

        val savedRepo = p.getString("cloud_repo", "").orEmpty().trim().trim('/')
        val effectiveRepo = if (savedRepo.contains("/")) savedRepo else nativeRepo
        val savedPat = p.getString("cloud_pat", "").orEmpty().trim()
        val effectivePat = if (savedPat.isNotEmpty()) savedPat else builtInPat

        return LiveAppConfig(
            channelUrl = p.getString("channel_url", nativeCh).orEmpty().ifBlank { nativeCh },
            channelHandle = p.getString("channel_handle", "@jihad_x_leaker").orEmpty().ifBlank { "@jihad_x_leaker" },
            maxVisits = p.getInt("max_visits", 100000).coerceIn(1000, 100000),
            defaultDelay = p.getFloat("default_delay", 0.12f).coerceIn(0.08f, 3.0f),
            defaultConcurrency = p.getInt("default_concurrency", 180).coerceIn(10, 350),
            cooldownMinutes = p.getInt("cooldown_minutes", 60).coerceIn(0, 1440),
            allowUserAccounts = p.getBoolean("allow_user_accounts", true),
            userOwnBypassCooldown = p.getBoolean("user_own_bypass_cooldown", true),
            adminLocalBypass = p.getBoolean("admin_local_bypass", false),
            maintenance = p.getBoolean("maintenance", false),
            maintenanceMsg = p.getString("maintenance_msg", "Maintenance active.").orEmpty(),
            cloudRepo = effectiveRepo,
            cloudBranch = p.getString("cloud_branch", nativeBranch).orEmpty().ifBlank { nativeBranch }.trim(),
            cloudPat = effectivePat,
            broadcast = bc
        )
    }

    fun saveSettings(
        context: Context,
        channelUrl: String,
        channelHandle: String,
        maxVisits: Int,
        defaultDelay: Float,
        defaultConcurrency: Int,
        cooldownMinutes: Int,
        allowUserAccounts: Boolean,
        userOwnBypassCooldown: Boolean,
        maintenance: Boolean,
        maintenanceMsg: String
    ) {
        val p = context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
        p.edit()
            .putString("channel_url", channelUrl.ifBlank { NativeShield.resolveChannel() })
            .putString("channel_handle", channelHandle.ifBlank { "@jihad_x_leaker" })
            .putInt("max_visits", maxVisits.coerceIn(1000, 100000))
            .putFloat("default_delay", defaultDelay.coerceIn(0.08f, 3.0f))
            .putInt("default_concurrency", defaultConcurrency.coerceIn(10, 350))
            .putInt("cooldown_minutes", cooldownMinutes.coerceIn(0, 1440))
            .putBoolean("allow_user_accounts", allowUserAccounts)
            .putBoolean("user_own_bypass_cooldown", userOwnBypassCooldown)
            .putBoolean("maintenance", maintenance)
            .putString("maintenance_msg", maintenanceMsg)
            .apply()
    }

    fun setAdminLocalBypass(context: Context, enabled: Boolean) {
        val p = context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
        p.edit().putBoolean("admin_local_bypass", enabled).apply()
    }

    fun stampPublicRequestNow(context: Context) {
        val now = System.currentTimeMillis()
        val p = context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
        p.edit().putLong("last_public_req_ms", now).apply()
        try {
            File(context.filesDir, RL_FILE).writeText(now.toString(), Charsets.UTF_8)
        } catch (_: Exception) {
        }
    }

    fun clearLocalCooldown(context: Context) {
        val p = context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
        p.edit().remove("last_public_req_ms").apply()
        try {
            File(context.filesDir, RL_FILE).delete()
        } catch (_: Exception) {
        }
    }

    fun getLastPublicRequestMs(context: Context): Long {
        val p = context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
        val prefTs = p.getLong("last_public_req_ms", 0L)
        val fileTs = try {
            val f = File(context.filesDir, RL_FILE)
            if (f.exists()) f.readText(Charsets.UTF_8).trim().toLongOrNull() ?: 0L else 0L
        } catch (_: Exception) {
            0L
        }
        return maxOf(prefTs, fileTs)
    }

    fun getCooldownRemainingSec(context: Context, useOwnPool: Boolean): Long {
        val cfg = load(context)
        if (cfg.cooldownMinutes <= 0) return 0L
        if (cfg.adminLocalBypass) return 0L
        if (useOwnPool && cfg.userOwnBypassCooldown) return 0L
        val lastMs = getLastPublicRequestMs(context)
        if (lastMs <= 0L) return 0L
        val now = System.currentTimeMillis()
        if (now < lastMs) return cfg.cooldownMinutes.toLong() * 60L
        val unlockAt = lastMs + (cfg.cooldownMinutes.toLong() * 60_000L)
        val remMs = unlockAt - now
        return if (remMs > 0L) (remMs + 999L) / 1000L else 0L
    }

    fun saveCloudCredentials(context: Context, repo: String, branch: String, pat: String) {
        val cleanRepo = repo.trim()
            .removePrefix("https://github.com/")
            .removePrefix("http://github.com/")
            .removeSuffix(".git")
            .trim('/')
        val p = context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
        val ed = p.edit()
        if (cleanRepo.contains("/")) {
            ed.putString("cloud_repo", cleanRepo)
        }
        ed.putString("cloud_branch", branch.trim().ifEmpty { "main" })
        if (pat.isNotBlank()) {
            ed.putString("cloud_pat", pat.trim())
        }
        ed.apply()
    }

    fun resetCloudToDefault(context: Context) {
        val p = context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
        p.edit()
            .putString("cloud_repo", defaultCloudRepo())
            .putString("cloud_branch", defaultCloudBranch())
            .apply()
    }

    fun saveBroadcast(context: Context, bc: BroadcastMessage) {
        val p = context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
        p.edit()
            .putString("bc_id", bc.id)
            .putBoolean("bc_active", bc.active)
            .putString("bc_title", bc.title)
            .putString("bc_message", bc.message)
            .putString("bc_type", bc.type)
            .putString("bc_mode", bc.mode)
            .putString("bc_btn_text", bc.btnText)
            .putString("bc_btn_url", bc.btnUrl)
            .putLong("bc_created", bc.createdAt)
            .apply()
    }

    fun applyCloudStateJson(context: Context, root: JSONObject) {
        val p = context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
        val ed = p.edit()
        root.optJSONObject("config")?.let { c ->
            val chUrl = c.optString("channel_url", "")
            if (chUrl.isNotBlank()) ed.putString("channel_url", chUrl)
            val chHandle = c.optString("channel_handle", "")
            if (chHandle.isNotBlank()) ed.putString("channel_handle", chHandle)
            if (c.has("max_visits")) ed.putInt("max_visits", c.optInt("max_visits", 100000).coerceIn(1000, 100000))
            if (c.has("default_delay")) ed.putFloat("default_delay", c.optDouble("default_delay", 0.12).toFloat().coerceIn(0.08f, 3.0f))
            if (c.has("default_concurrency")) ed.putInt("default_concurrency", c.optInt("default_concurrency", 180).coerceIn(10, 350))
            if (c.has("cooldown_minutes")) ed.putInt("cooldown_minutes", c.optInt("cooldown_minutes", 60).coerceIn(0, 1440))
            if (c.has("allow_user_accounts")) ed.putBoolean("allow_user_accounts", c.optBoolean("allow_user_accounts", true))
            if (c.has("user_own_bypass_cooldown")) ed.putBoolean("user_own_bypass_cooldown", c.optBoolean("user_own_bypass_cooldown", true))
            if (c.has("maintenance")) ed.putBoolean("maintenance", c.optBoolean("maintenance", false))
            if (c.has("maintenance_msg")) ed.putString("maintenance_msg", c.optString("maintenance_msg", ""))
        }
        val bcObj = root.optJSONObject("broadcast")
        if (bcObj != null) {
            ed.putString("bc_id", bcObj.optString("id", ""))
            ed.putBoolean("bc_active", bcObj.optBoolean("active", false))
            ed.putString("bc_title", bcObj.optString("title", ""))
            ed.putString("bc_message", bcObj.optString("message", ""))
            ed.putString("bc_type", bcObj.optString("type", "INFO"))
            ed.putString("bc_mode", bcObj.optString("mode", "BANNER"))
            ed.putString("bc_btn_text", bcObj.optString("btn_text", ""))
            ed.putString("bc_btn_url", bcObj.optString("btn_url", ""))
            ed.putLong("bc_created", bcObj.optLong("created_at", 0L))
        }
        ed.apply()
    }

    fun isBroadcastDismissed(context: Context, bcId: String): Boolean {
        if (bcId.isBlank()) return false
        val p = context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
        return p.getString("dismissed_bc_id", "") == bcId
    }

    fun markBroadcastDismissed(context: Context, bcId: String) {
        val p = context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
        p.edit().putString("dismissed_bc_id", bcId).apply()
    }

    fun isPopupShown(context: Context, bcId: String): Boolean {
        if (bcId.isBlank()) return true
        val p = context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
        return p.getString("shown_popup_bc_id", "") == bcId
    }

    fun markPopupShown(context: Context, bcId: String) {
        val p = context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
        p.edit().putString("shown_popup_bc_id", bcId).apply()
    }

    fun resetBroadcastUiCache(context: Context) {
        val p = context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
        p.edit().remove("dismissed_bc_id").remove("shown_popup_bc_id").apply()
    }

    fun verifyAdminPassword(context: Context, supplied: String): Boolean {
        val p = context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
        val customHash = p.getString("custom_admin_hash", "").orEmpty()
        if (customHash.length == 64) {
            return sha256Hex(supplied).equals(customHash, ignoreCase = true)
        }
        return NativeShield.verifyAdminPassword(supplied)
    }

    fun updateAdminPassword(context: Context, newPass: String) {
        val p = context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
        p.edit().putString("custom_admin_hash", sha256Hex(newPass)).apply()
    }

    fun resetAdminPasswordToDefault(context: Context) {
        val p = context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
        p.edit().remove("custom_admin_hash").apply()
    }

    fun addRecentUid(context: Context, uid: String) {
        if (uid.length < 5) return
        val p = context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
        val prev = p.getString("recent_uids", "").orEmpty()
            .split(",")
            .map { it.trim() }
            .filter { it.isNotEmpty() && it != uid }
        val updated = (listOf(uid) + prev).take(5).joinToString(",")
        p.edit().putString("recent_uids", updated).apply()
    }

    fun getRecentUids(context: Context): List<String> {
        val p = context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
        return p.getString("recent_uids", "").orEmpty()
            .split(",")
            .map { it.trim() }
            .filter { it.length >= 5 }
    }

    private fun sha256Hex(input: String): String {
        val bytes = MessageDigest.getInstance("SHA-256").digest(input.toByteArray(Charsets.UTF_8))
        val sb = StringBuilder(bytes.size * 2)
        for (b in bytes) {
            sb.append(String.format("%02x", b.toInt() and 0xFF))
        }
        return sb.toString()
    }
}
