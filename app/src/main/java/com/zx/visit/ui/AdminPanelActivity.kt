package com.zx.visit.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Color
import android.net.Uri
import android.os.Bundle
import android.provider.OpenableColumns
import android.text.Editable
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.TextWatcher
import android.text.style.ForegroundColorSpan
import android.view.LayoutInflater
import android.view.View
import android.view.WindowManager
import android.view.animation.DecelerateInterpolator
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.zx.visit.R
import com.zx.visit.core.AppConfigStore
import com.zx.visit.core.BroadcastMessage
import com.zx.visit.core.NativeShield
import com.zx.visit.databinding.ActivityAdminPanelBinding
import com.zx.visit.engine.DirectOb56Engine
import com.zx.visit.engine.LocalVaultStore
import com.zx.visit.engine.ProxyPoolEngine
import com.zx.visit.engine.PublicCloudSync
import com.zx.visit.model.RegionCatalog
import com.zx.visit.model.RegionItem
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class AdminPanelActivity : AppCompatActivity() {

    private lateinit var binding: ActivityAdminPanelBinding
    private var selectedRegion: RegionItem = RegionCatalog.serverRegions.first()
    private var replaceMode: Boolean = false
    private var proxyScope: String = "ALL"
    private var bcStyle: String = "INFO"
    private var bcMode: String = "BANNER"
    private var loadedFileText: String = ""
    private var busy: Boolean = false
    private val adminLogs = ArrayList<Triple<String, String, String>>()
    private val timeFmt = SimpleDateFormat("HH:mm:ss", Locale.US)

    private val filePickerLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri: Uri? ->
        if (uri != null) {
            loadPickedFile(uri)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.setFlags(WindowManager.LayoutParams.FLAG_SECURE, WindowManager.LayoutParams.FLAG_SECURE)
        NativeShield.enforce(applicationContext)

        binding = ActivityAdminPanelBinding.inflate(layoutInflater)
        setContentView(binding.root)

        setupLockScreen()
        setupTabs()
        setupAdminControls()
        populateAllFields()
        binding.adminConsoleScroll.setOnTouchListener { v, _ ->
            v.parent?.requestDisallowInterceptTouchEvent(true)
            false
        }
    }

    private fun setupLockScreen() {
        binding.btnCloseLock.setOnClickListener { finish() }
        binding.btnBackMain.setOnClickListener { finish() }

        binding.btnUnlock.setOnClickListener {
            val entered = binding.etAdminPass.text?.toString()?.trim().orEmpty()
            if (entered.isEmpty()) {
                showLockError("PASSWORD REQUIRED")
                return@setOnClickListener
            }
            if (!AppConfigStore.verifyAdminPassword(this, entered)) {
                showLockError("WRONG PASSWORD")
                return@setOnClickListener
            }
            binding.tvLockError.visibility = View.GONE
            openPanelSmooth()
            renderDashboardStats()
            loadCloudUsers()
            addAdminLog("OK", "Admin Center unlocked • Repo: ${AppConfigStore.load(this).cloudRepo}")
        }
    }

    private fun showLockError(msg: String) {
        binding.tvLockError.text = msg
        binding.tvLockError.visibility = View.VISIBLE
    }

    private fun openPanelSmooth() {
        binding.lockScreen.visibility = View.GONE
        binding.adminContent.alpha = 0f
        binding.adminContent.translationY = 18f
        binding.adminContent.visibility = View.VISIBLE
        binding.adminContent.animate()
            .alpha(1f)
            .translationY(0f)
            .setDuration(260L)
            .setInterpolator(DecelerateInterpolator())
            .start()
    }

    private fun selectTab(index: Int) {
        val tabs = listOf(
            binding.tabDashboard,
            binding.tabUsers,
            binding.tabAccounts,
            binding.tabProxies,
            binding.tabBroadcast,
            binding.tabCloud,
            binding.tabSettings,
            binding.tabSecurity
        )
        val panes = listOf(
            binding.paneDashboard,
            binding.paneUsers,
            binding.paneAccounts,
            binding.paneProxies,
            binding.paneBroadcast,
            binding.paneCloud,
            binding.paneSettings,
            binding.paneSecurity
        )
        tabs.forEachIndexed { i, tv ->
            val active = i == index
            tv.setBackgroundResource(if (active) R.drawable.bg_chip_selected else R.drawable.bg_chip_idle)
            tv.setTextColor(
                ContextCompat.getColor(
                    this,
                    if (active) R.color.text_primary else R.color.text_secondary
                )
            )
        }
        panes.forEachIndexed { i, pane ->
            pane.visibility = if (i == index) View.VISIBLE else View.GONE
        }
    }

    private fun setupTabs() {
        binding.tabDashboard.setOnClickListener { selectTab(0) }
        binding.tabUsers.setOnClickListener {
            selectTab(1)
            loadCloudUsers()
        }
        binding.tabAccounts.setOnClickListener { selectTab(2) }
        binding.tabProxies.setOnClickListener {
            selectTab(3)
            refreshAdminProxyUi()
        }
        binding.tabBroadcast.setOnClickListener { selectTab(4) }
        binding.tabCloud.setOnClickListener { selectTab(5) }
        binding.tabSettings.setOnClickListener { selectTab(6) }
        binding.tabSecurity.setOnClickListener { selectTab(7) }
    }

    private fun populateAllFields() {
        val cfg = AppConfigStore.load(this)
        binding.etCfgChannelUrl.setText(cfg.channelUrl)
        binding.etCfgChannelHandle.setText(cfg.channelHandle)
        binding.etCfgMaxVisits.setText(cfg.maxVisits.toString())
        binding.etCfgDelay.setText(cfg.defaultDelay.toString())
        binding.etCfgConcurrency.setText(cfg.defaultConcurrency.toString())
        binding.etCfgCooldownMin.setText(cfg.cooldownMinutes.toString())
        binding.swAllowUserAcc.isChecked = cfg.allowUserAccounts
        binding.swOwnBypassCd.isChecked = cfg.userOwnBypassCooldown
        binding.swAdminBypassCd.isChecked = cfg.adminLocalBypass
        binding.swMaintenance.isChecked = cfg.maintenance
        binding.etCfgMaintMsg.setText(cfg.maintenanceMsg)

        binding.etCloudRepo.setText(cfg.cloudRepo)
        binding.etCloudBranch.setText(cfg.cloudBranch)
        binding.etCloudPat.setText(cfg.cloudPat)
        binding.tvPublicUrlBox.text = PublicCloudSync.getPublicStateRawUrl(this)

        bcStyle = cfg.broadcast.type.uppercase().ifBlank { "INFO" }
        bcMode = cfg.broadcast.mode.uppercase().ifBlank { "BANNER" }
        binding.etBcTitle.setText(cfg.broadcast.title)
        binding.etBcBody.setText(cfg.broadcast.message)
        binding.etBcBtnText.setText(cfg.broadcast.btnText)
        binding.etBcBtnUrl.setText(cfg.broadcast.btnUrl)
        highlightBroadcastChips()
        updateBroadcastPreview()
    }

    private fun highlightBroadcastChips() {
        val styleChips = listOf(
            binding.chipBcInfo to "INFO",
            binding.chipBcVip to "VIP",
            binding.chipBcAlert to "ALERT"
        )
        styleChips.forEach { (v, s) ->
            val active = s == bcStyle
            v.setBackgroundResource(if (active) R.drawable.bg_chip_selected else R.drawable.bg_chip_idle)
            v.setTextColor(ContextCompat.getColor(this, if (active) R.color.text_primary else R.color.text_secondary))
        }

        val modeChips = listOf(
            binding.chipBcBanner to "BANNER",
            binding.chipBcPopup to "POPUP"
        )
        modeChips.forEach { (v, m) ->
            val active = m == bcMode
            v.setBackgroundResource(if (active) R.drawable.bg_chip_selected else R.drawable.bg_chip_idle)
            v.setTextColor(ContextCompat.getColor(this, if (active) R.color.text_primary else R.color.text_secondary))
        }
    }

    private fun updateBroadcastPreview() {
        val t = binding.etBcTitle.text?.toString()?.trim().orEmpty().ifBlank { "LIVE PREVIEW" }
        val m = binding.etBcBody.text?.toString()?.trim().orEmpty().ifBlank { "Type below to preview how users will see your broadcast." }
        binding.tvPrevTitle.text = t
        binding.tvPrevMsg.text = m
        binding.tvPrevBadge.text = bcStyle
        when (bcStyle) {
            "VIP" -> {
                binding.cardBcPreview.setBackgroundResource(R.drawable.bg_broadcast_vip)
                binding.tvPrevBadge.setTextColor(ContextCompat.getColor(this, R.color.accent_gold))
            }
            "ALERT" -> {
                binding.cardBcPreview.setBackgroundResource(R.drawable.bg_broadcast_alert)
                binding.tvPrevBadge.setTextColor(ContextCompat.getColor(this, R.color.accent_red))
            }
            else -> {
                binding.cardBcPreview.setBackgroundResource(R.drawable.bg_broadcast_info)
                binding.tvPrevBadge.setTextColor(ContextCompat.getColor(this, R.color.accent_cyan))
            }
        }
    }

    private fun setupAdminControls() {
        binding.btnQuickPublish.setOnClickListener { if (!busy) publishAllToCloud() }
        binding.btnQuickPull.setOnClickListener { if (!busy) pullFromCloud() }
        binding.btnRefreshUsers.setOnClickListener { if (!busy) loadCloudUsers() }
        binding.btnQuickTestCloud.setOnClickListener { if (!busy) runCloudDiagnostic() }
        binding.btnQuickRefreshAll.setOnClickListener { if (!busy) triggerCloud4HWorkflow() }
        binding.swAdminBypassCd.setOnCheckedChangeListener { _, isChecked ->
            AppConfigStore.setAdminLocalBypass(this, isChecked)
            addAdminLog("INFO", "Admin cooldown bypass (this phone): ${if (isChecked) "ON" else "OFF"}")
        }
        binding.btnResetMyCooldown.setOnClickListener {
            AppConfigStore.clearLocalCooldown(this)
            Toast.makeText(this, "Cooldown reset on this phone", Toast.LENGTH_SHORT).show()
            addAdminLog("OK", "Cooldown timer reset on this phone")
        }

        binding.btnAdminRegion.setOnClickListener { openServerRegionPicker() }
        binding.chipModeAppend.setOnClickListener { setMode(false) }
        binding.chipModeReplace.setOnClickListener { setMode(true) }

        binding.btnPickTxt.setOnClickListener {
            filePickerLauncher.launch(arrayOf("text/plain", "application/json", "text/*", "*/*"))
        }

        binding.btnPasteAccounts.setOnClickListener {
            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
            val raw = cm?.primaryClip?.getItemAt(0)?.coerceToText(this)?.toString().orEmpty()
            if (raw.isBlank()) {
                Toast.makeText(this, "Clipboard is empty", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            loadedFileText = raw
            binding.etAccountsInput.setText(if (raw.length <= 25000) raw else raw.take(25000))
            val tokCnt = LocalVaultStore.parseImportedTokensJson(raw, selectedRegion.code).size
            val accCnt = LocalVaultStore.parseAccountLines(raw, selectedRegion.code).size
            binding.tvFileBadge.text = if (tokCnt > 0) "Clipboard • $tokCnt valid JWT tokens" else "Clipboard • $accCnt accounts"
            binding.tvFileBadge.visibility = View.VISIBLE
            addAdminLog("INFO", "Pasted from clipboard: ${if (tokCnt > 0) "$tokCnt JWT" else "$accCnt accounts"}")
        }

        binding.btnUploadAccounts.setOnClickListener { if (!busy) saveLoginAndPublishRegion() }
        binding.btnSyncTokens.setOnClickListener { if (!busy) refreshAndPublishRegion(force = true) }
        binding.btnExportTokens.setOnClickListener { copyRegionTokensJson() }
        binding.btnClearRegion.setOnClickListener { if (!busy) clearRegionEverywhere() }

        binding.chipPxGlobal.setOnClickListener { setProxyScope("ALL") }
        binding.chipPxInd.setOnClickListener { setProxyScope("IND") }
        binding.btnAdminGenProxies.setOnClickListener { if (!busy) adminAutoGenerateProxies() }
        binding.btnAdminPublishProxies.setOnClickListener { if (!busy) adminSaveAndPublishProxies() }
        binding.btnAdminPullProxies.setOnClickListener { if (!busy) adminPullProxiesFromCloud() }
        binding.btnAdminCopyProxies.setOnClickListener {
            val txt = AppConfigStore.loadGenProxies(this, proxyScope).joinToString("\n")
            if (txt.isBlank()) {
                Toast.makeText(this, "No proxies saved", Toast.LENGTH_SHORT).show()
            } else {
                val cm = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                cm?.setPrimaryClip(ClipData.newPlainText("ZX Proxies", txt))
                Toast.makeText(this, "Proxies copied", Toast.LENGTH_SHORT).show()
            }
        }
        binding.btnAdminClearProxies.setOnClickListener {
            if (!busy) {
                AppConfigStore.saveGenProxies(this, "", region = proxyScope, merge = false)
                refreshAdminProxyUi()
                addAdminLog("WARN", "Cleared $proxyScope proxies locally")
            }
        }

        val previewWatcher = object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: Editable?) { updateBroadcastPreview() }
        }
        binding.etBcTitle.addTextChangedListener(previewWatcher)
        binding.etBcBody.addTextChangedListener(previewWatcher)

        binding.chipBcInfo.setOnClickListener { bcStyle = "INFO"; highlightBroadcastChips(); updateBroadcastPreview() }
        binding.chipBcVip.setOnClickListener { bcStyle = "VIP"; highlightBroadcastChips(); updateBroadcastPreview() }
        binding.chipBcAlert.setOnClickListener { bcStyle = "ALERT"; highlightBroadcastChips(); updateBroadcastPreview() }
        binding.chipBcBanner.setOnClickListener { bcMode = "BANNER"; highlightBroadcastChips() }
        binding.chipBcPopup.setOnClickListener { bcMode = "POPUP"; highlightBroadcastChips() }

        binding.btnSendBroadcast.setOnClickListener { if (!busy) publishBroadcast(clear = false) }
        binding.btnClearBroadcast.setOnClickListener { if (!busy) publishBroadcast(clear = true) }
        binding.btnResetBcSeen.setOnClickListener {
            AppConfigStore.resetBroadcastUiCache(this)
            Toast.makeText(this, "Broadcast cache reset on this phone", Toast.LENGTH_SHORT).show()
            addAdminLog("INFO", "Broadcast dismiss/popup cache cleared locally")
        }

        binding.tvPublicUrlBox.setOnClickListener {
            val url = PublicCloudSync.getPublicStateRawUrl(this)
            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
            cm?.setPrimaryClip(ClipData.newPlainText("Public State URL", url))
            Toast.makeText(this, "Public URL copied", Toast.LENGTH_SHORT).show()
        }

        binding.btnSaveCloud.setOnClickListener {
            val repo = binding.etCloudRepo.text?.toString()?.trim().orEmpty()
            val branch = binding.etCloudBranch.text?.toString()?.trim().orEmpty().ifEmpty { "main" }
            val pat = binding.etCloudPat.text?.toString()?.trim().orEmpty()
            val clean = repo.removePrefix("https://github.com/").removePrefix("http://github.com/").removeSuffix(".git").trim('/')
            if (!clean.contains("/")) {
                Toast.makeText(this, "Enter owner/repo format", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            AppConfigStore.saveCloudCredentials(this, clean, branch, pat)
            binding.etCloudRepo.setText(clean)
            binding.tvPublicUrlBox.text = PublicCloudSync.getPublicStateRawUrl(this)
            renderDashboardStats()
            addAdminLog("OK", "Cloud saved: $clean ($branch) • PAT ${if (AppConfigStore.load(this).cloudPat.isNotEmpty()) "SET" else "MISSING"}")
        }

        binding.btnResetCloudRepo.setOnClickListener {
            AppConfigStore.resetCloudToDefault(this)
            populateAllFields()
            renderDashboardStats()
            addAdminLog("INFO", "Reset cloud repo to default: ${AppConfigStore.load(this).cloudRepo}")
        }

        binding.btnTestCloud.setOnClickListener { if (!busy) runCloudDiagnostic() }
        binding.btnPublishAllCloud.setOnClickListener { if (!busy) publishAllToCloud() }
        binding.btnPullCloud.setOnClickListener { if (!busy) pullFromCloud() }

        binding.btnSaveSettings.setOnClickListener { if (!busy) saveAndSyncSettings() }
        binding.btnChangePass.setOnClickListener { if (!busy) updateAdminPassword() }
        binding.btnResetPassDefault.setOnClickListener {
            AppConfigStore.resetAdminPasswordToDefault(this)
            addAdminLog("WARN", "Admin password reset to default built-in password")
        }
        binding.btnPingServer.setOnClickListener { if (!busy) pingAllServers() }

        binding.btnCopyAdminLog.setOnClickListener {
            val txt = adminLogs.joinToString("\n") { "[${it.first}] [${it.second}] ${it.third}" }
                .ifBlank { binding.tvAdminLog.text.toString() }
            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
            cm?.setPrimaryClip(ClipData.newPlainText("ZX Admin Console", txt))
            Toast.makeText(this, "Console copied", Toast.LENGTH_SHORT).show()
        }

        binding.btnClearAdminLog.setOnClickListener {
            adminLogs.clear()
            binding.tvAdminLog.text = "Console cleared."
        }
    }

    private fun copyRegionTokensJson() {
        val reg = selectedRegion.code
        val tokens = LocalVaultStore.loadRegionTokens(this, reg)
        if (tokens.isEmpty()) {
            Toast.makeText(this, "No valid JWTs in $reg", Toast.LENGTH_SHORT).show()
            return
        }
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
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
        cm?.setPrimaryClip(ClipData.newPlainText("ZX $reg Tokens", arr.toString()))
        Toast.makeText(this, "Copied ${tokens.size} $reg JWTs", Toast.LENGTH_SHORT).show()
        addAdminLog("OK", "Exported ${tokens.size} $reg JWTs to clipboard")
    }

    private fun runCloudDiagnostic() {
        setBusy(true, "VERIFYING...")
        addAdminLog("INFO", "Testing public raw read + PAT write access...")
        lifecycleScope.launch {
            val res = PublicCloudSync.testCloudConnection(applicationContext)
            setBusy(false, "UPLOAD ACCOUNT.TXT (4H AUTO)")
            addAdminLog(if (res.ok) "OK" else "ERR", res.message)
        }
    }

    private fun publishAllToCloud() {
        setBusy(true, "PUBLISHING ALL...")
        addAdminLog("INFO", "Publishing all regions + state.json to public cloud...")
        lifecycleScope.launch {
            val res = PublicCloudSync.publishAllRegionsToPublic(applicationContext)
            setBusy(false, "UPLOAD ACCOUNT.TXT (4H AUTO)")
            renderDashboardStats()
            addAdminLog(if (res.ok) "OK" else "ERR", res.message)
        }
    }

    private fun pullFromCloud() {
        setBusy(true, "PULLING CLOUD...")
        addAdminLog("INFO", "Pulling latest public state & tokens from cloud...")
        lifecycleScope.launch {
            val res = PublicCloudSync.pullPublicCloudAll(applicationContext, force = true)
            val accRes = PublicCloudSync.pullCloudAccountsAll(applicationContext)
            if (accRes.ok) addAdminLog("OK", accRes.message)
            setBusy(false, "UPLOAD ACCOUNT.TXT (4H AUTO)")
            populateAllFields()
            renderDashboardStats()
            addAdminLog(if (res.ok) "OK" else "ERR", res.message)
        }
    }

    private fun refreshAllRegionsWithAccounts() {
        val activeRegs = LocalVaultStore.SUPPORTED_REGIONS.filter {
            LocalVaultStore.loadRegionAccounts(this, it).isNotEmpty()
        }
        if (activeRegs.isEmpty()) {
            addAdminLog("WARN", "No saved uid:pass accounts found in any region")
            return
        }
        setBusy(true, "RE-LOGIN ALL...")
        lifecycleScope.launch {
            var totalOk = 0
            for (r in activeRegs) {
                addAdminLog("INFO", "Refreshing $r accounts...")
                val summary = DirectOb56Engine.refreshRegionTokens(applicationContext, r, force = true, concurrency = 8)
                totalOk += summary.valid
                addAdminLog(if (summary.valid > 0) "OK" else "ERR", "[$r] Valid JWT: ${summary.valid}/${summary.loaded} (Fail:${summary.failed})")
            }
            if (totalOk > 0 && PublicCloudSync.isAdminCloudConfigured(applicationContext)) {
                val pub = PublicCloudSync.publishAllRegionsToPublic(applicationContext)
                addAdminLog(if (pub.ok) "OK" else "ERR", pub.message)
            }
            setBusy(false, "UPLOAD ACCOUNT.TXT (4H AUTO)")
            renderDashboardStats()
        }
    }

    private fun uploadAccountFileAndSync(reg: String, totalAcc: Int) {
        if (!PublicCloudSync.isAdminCloudConfigured(this)) {
            addAdminLog("WARN", "[$reg] Saved $totalAcc accounts locally. Set PAT in CLOUD SYNC to upload for 4H auto-gen.")
            refreshAndPublishRegion(force = false)
            return
        }
        setBusy(true, "UPLOADING ACCOUNT.TXT...")
        addAdminLog("INFO", "[$reg] Uploading $totalAcc accounts to BD_BOY/cloud_data/accounts_${reg.lowercase()}.txt...")
        lifecycleScope.launch {
            val up = PublicCloudSync.publishRegionAccountsToCloud(applicationContext, reg)
            addAdminLog(if (up.ok) "OK" else "ERR", up.message)
            setBusy(false, "UPLOAD ACCOUNT.TXT (4H AUTO)")
            if (up.ok) {
                addAdminLog("INFO", "GitHub 4H Auto-Gen workflow triggered automatically! Running quick local sync too...")
                refreshAndPublishRegion(force = false)
            }
        }
    }

    private fun triggerCloud4HWorkflow() {
        if (!PublicCloudSync.isAdminCloudConfigured(this)) {
            addAdminLog("WARN", "Set Repo & GitHub Token (workflow scope) in CLOUD SYNC tab first")
            return
        }
        setBusy(true, "TRIGGERING 4H...")
        addAdminLog("INFO", "Dispatching GitHub 4H Auto Token Generator workflow...")
        lifecycleScope.launch {
            val res = PublicCloudSync.triggerAutoTokenWorkflow(applicationContext, force = true)
            setBusy(false, "UPLOAD ACCOUNT.TXT (4H AUTO)")
            addAdminLog(if (res.ok) "OK" else "ERR", res.message)
        }
    }

    private fun loadCloudUsers() {
        lifecycleScope.launch {
            val report = PublicCloudSync.fetchCloudUsersReport(applicationContext)
            if (!report.ok) {
                addAdminLog("WARN", report.message)
                return@launch
            }
            binding.tvDashUsers.text = report.totalUsers.toString()
            binding.tvUsersTotal.text = report.totalUsers.toString()
            binding.tvUsersActive.text = report.active24h.toString()
            binding.tvUsersVisits.text = formatCompactLong(report.totalVisitsAll)

            binding.usersListContainer.removeAllViews()
            val nowSec = System.currentTimeMillis() / 1000L
            for (u in report.users) {
                val row = LayoutInflater.from(this@AdminPanelActivity).inflate(R.layout.item_admin_user_row, binding.usersListContainer, false)
                row.findViewById<TextView>(R.id.tvUsrModel).text = "${u.model} (v${u.appVer})"
                row.findViewById<TextView>(R.id.tvUsrMeta).text = "ID:${u.deviceId} • Android ${u.androidVer} • ${u.region}"
                row.findViewById<TextView>(R.id.tvUsrStats).text = "${formatCompactLong(u.totalVisits)} V • ${u.accountsGen} GEN"
                val ago = maxOf(0L, nowSec - u.lastSeenSec)
                val seenTxt = when {
                    ago < 60L -> "just now"
                    ago < 3600L -> "${ago / 60L}m ago"
                    ago < 86400L -> "${ago / 3600L}h ago"
                    else -> "${ago / 86400L}d ago"
                }
                row.findViewById<TextView>(R.id.tvUsrSeen).text = seenTxt
                binding.usersListContainer.addView(row)
            }
            addAdminLog("OK", report.message)
        }
    }

    private fun formatCompactLong(v: Long): String = when {
        v >= 1_000_000L -> String.format(Locale.US, "%.1fM", v / 1_000_000f)
        v >= 1_000L -> String.format(Locale.US, "%.1fK", v / 1_000f)
        else -> v.toString()
    }

    private fun setProxyScope(scope: String) {
        proxyScope = scope
        val isGlobal = scope == "ALL"
        binding.chipPxGlobal.setBackgroundResource(if (isGlobal) R.drawable.bg_chip_selected else R.drawable.bg_chip_idle)
        binding.chipPxInd.setBackgroundResource(if (!isGlobal) R.drawable.bg_chip_selected else R.drawable.bg_chip_idle)
        binding.chipPxGlobal.setTextColor(ContextCompat.getColor(this, if (isGlobal) R.color.text_primary else R.color.text_secondary))
        binding.chipPxInd.setTextColor(ContextCompat.getColor(this, if (!isGlobal) R.color.text_primary else R.color.text_secondary))
        refreshAdminProxyUi()
    }

    private fun refreshAdminProxyUi() {
        val list = AppConfigStore.loadGenProxies(this, proxyScope)
        binding.tvAdminProxyCount.text = "${list.size} LIVE"
        binding.etAdminProxies.setText(list.joinToString("\n"))
    }

    private fun adminAutoGenerateProxies() {
        val scope = proxyScope
        setBusy(true, "GEN PROXIES...")
        binding.btnAdminGenProxies.text = "SCRAPING & TESTING ($scope)..."
        binding.adminProxyProgress.visibility = View.VISIBLE
        binding.adminProxyProgress.progress = 0
        addAdminLog("INFO", "Scraping & live-checking $scope proxies...")

        lifecycleScope.launch {
            val summary = ProxyPoolEngine.scrapeAndValidateProxies(
                context = applicationContext,
                region = scope,
                desiredLive = 50,
                maxTestPool = 220
            ) { chk, tot, live ->
                runOnUiThread {
                    val pct = if (tot > 0) (chk * 100) / tot else 100
                    binding.adminProxyProgress.progress = pct
                    binding.tvAdminProxyCount.text = "$live LIVE"
                    binding.btnAdminGenProxies.text = "CHECKING $chk/$tot (LIVE:$live)"
                }
            }
            binding.adminProxyProgress.visibility = View.GONE
            binding.btnAdminGenProxies.text = "AUTO GENERATE & CHECK PROXIES"
            setBusy(false, "UPLOAD ACCOUNT.TXT (4H AUTO)")
            refreshAdminProxyUi()
            addAdminLog(
                if (summary.liveCount > 0) "OK" else "WARN",
                "Proxy Gen [$scope]: ${summary.liveCount} LIVE (from ${summary.scraped} scraped)"
            )
            if (summary.liveCount > 0 && PublicCloudSync.isAdminCloudConfigured(applicationContext)) {
                val pub = PublicCloudSync.publishProxiesToCloud(applicationContext, scope)
                addAdminLog(if (pub.ok) "OK" else "ERR", pub.message)
            }
        }
    }

    private fun adminSaveAndPublishProxies() {
        val raw = binding.etAdminProxies.text?.toString().orEmpty()
        val savedCnt = AppConfigStore.saveGenProxies(this, raw, region = proxyScope, merge = false)
        refreshAdminProxyUi()
        if (!PublicCloudSync.isAdminCloudConfigured(this)) {
            addAdminLog("WARN", "Saved $savedCnt $proxyScope proxies locally (Set Cloud PAT to publish)")
            return
        }
        setBusy(true, "PUBLISHING PROXIES...")
        lifecycleScope.launch {
            val pub = PublicCloudSync.publishProxiesToCloud(applicationContext, proxyScope)
            setBusy(false, "UPLOAD ACCOUNT.TXT (4H AUTO)")
            addAdminLog(if (pub.ok) "OK" else "ERR", pub.message)
        }
    }

    private fun adminPullProxiesFromCloud() {
        setBusy(true, "PULLING PROXIES...")
        lifecycleScope.launch {
            val res = PublicCloudSync.pullProxiesFromCloud(applicationContext)
            setBusy(false, "UPLOAD ACCOUNT.TXT (4H AUTO)")
            refreshAdminProxyUi()
            addAdminLog(if (res.ok) "OK" else "WARN", res.message)
        }
    }

    private fun setMode(replace: Boolean) {
        replaceMode = replace
        binding.chipModeAppend.setBackgroundResource(if (!replace) R.drawable.bg_chip_selected else R.drawable.bg_chip_idle)
        binding.chipModeReplace.setBackgroundResource(if (replace) R.drawable.bg_chip_selected else R.drawable.bg_chip_idle)
        binding.chipModeAppend.setTextColor(
            ContextCompat.getColor(this, if (!replace) R.color.text_primary else R.color.text_secondary)
        )
        binding.chipModeReplace.setTextColor(
            ContextCompat.getColor(this, if (replace) R.color.text_primary else R.color.text_secondary)
        )
    }

    private fun applySelectedRegion(item: RegionItem) {
        selectedRegion = item
        binding.tvAdminFlag.text = item.flag
        binding.tvAdminRegionName.text = item.name.uppercase(Locale.US)
        binding.tvAdminRegionCode.text = "${item.code} ▾"
    }

    private fun openServerRegionPicker() {
        val dialog = BottomSheetDialog(this)
        val sheetView = LayoutInflater.from(this).inflate(R.layout.sheet_region_picker, null)
        val listContainer = sheetView.findViewById<LinearLayout>(R.id.regionListContainer)

        RegionCatalog.serverRegions.forEach { item ->
            val row = LayoutInflater.from(this).inflate(R.layout.item_region_row, listContainer, false)
            val tvFlag = row.findViewById<TextView>(R.id.tvRowFlag)
            val tvName = row.findViewById<TextView>(R.id.tvRowName)
            val tvCode = row.findViewById<TextView>(R.id.tvRowCode)

            tvFlag.text = item.flag
            tvName.text = item.name
            tvCode.text = item.code

            if (item.code == selectedRegion.code) {
                row.setBackgroundResource(R.drawable.bg_chip_selected)
            }

            row.setOnClickListener {
                applySelectedRegion(item)
                dialog.dismiss()
            }
            listContainer.addView(row)
        }

        dialog.setContentView(sheetView)
        dialog.window?.findViewById<View>(com.google.android.material.R.id.design_bottom_sheet)
            ?.setBackgroundColor(Color.TRANSPARENT)
        dialog.show()
    }

    private fun loadPickedFile(uri: Uri) {
        try {
            val fileName = resolveFileName(uri)
            val text = contentResolver.openInputStream(uri)?.bufferedReader()?.use { it.readText() }.orEmpty()
            loadedFileText = text
            val tokCount = LocalVaultStore.parseImportedTokensJson(text, selectedRegion.code).size
            val accCount = LocalVaultStore.parseAccountLines(text, selectedRegion.code).size
            binding.etAccountsInput.setText(if (text.length <= 25000) text else text.take(25000))
            binding.tvFileBadge.text = if (tokCount > 0) {
                "$fileName • $tokCount valid JWT tokens ready"
            } else {
                "$fileName • $accCount accounts ready"
            }
            binding.tvFileBadge.visibility = View.VISIBLE
            addAdminLog("INFO", "Loaded $fileName (${if (tokCount > 0) "$tokCount JWT" else "$accCount acc"})")
        } catch (_: Exception) {
            Toast.makeText(this, "Could not read file", Toast.LENGTH_SHORT).show()
        }
    }

    private fun resolveFileName(uri: Uri): String {
        var name = "account.txt"
        contentResolver.query(uri, null, null, null, null)?.use { cursor ->
            val idx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
            if (idx >= 0 && cursor.moveToFirst()) {
                name = cursor.getString(idx) ?: name
            }
        }
        return name
    }

    private fun saveLoginAndPublishRegion() {
        val raw = if (loadedFileText.isNotBlank()) loadedFileText else binding.etAccountsInput.text?.toString()?.trim().orEmpty()
        if (raw.isBlank()) {
            Toast.makeText(this, "Pick file or paste uid:pass / token JSON", Toast.LENGTH_SHORT).show()
            return
        }

        val reg = selectedRegion.code
        val importedTokens = LocalVaultStore.parseImportedTokensJson(raw, reg)
        if (importedTokens.isNotEmpty()) {
            val savedTok = LocalVaultStore.saveRegionTokens(this, reg, importedTokens, merge = !replaceMode)
            loadedFileText = ""
            binding.etAccountsInput.setText("")
            binding.tvFileBadge.visibility = View.GONE
            renderDashboardStats()
            pushRegionNow(reg, "Imported $savedTok JWTs")
            return
        }

        val parsedAccounts = LocalVaultStore.parseAccountLines(raw, reg)
        if (parsedAccounts.isEmpty()) {
            Toast.makeText(this, "No valid uid:pass or JWT JSON found", Toast.LENGTH_SHORT).show()
            return
        }

        val totalAcc = LocalVaultStore.saveRegionAccounts(this, reg, parsedAccounts, replace = replaceMode)
        loadedFileText = ""
        binding.etAccountsInput.setText("")
        binding.tvFileBadge.visibility = View.GONE
        renderDashboardStats()
        uploadAccountFileAndSync(reg, totalAcc)
    }

    private fun pushRegionNow(reg: String, localNote: String) {
        if (!PublicCloudSync.isAdminCloudConfigured(this)) {
            addAdminLog("WARN", "[$reg] $localNote • LOCAL ONLY (Add PAT in CLOUD SYNC tab)")
            return
        }
        setBusy(true, "PUBLISHING $reg...")
        lifecycleScope.launch {
            val pub = PublicCloudSync.publishRegionTokensToPublic(applicationContext, reg)
            setBusy(false, "UPLOAD ACCOUNT.TXT (4H AUTO)")
            renderDashboardStats()
            addAdminLog(if (pub.ok) "OK" else "ERR", "[$reg] $localNote • ${pub.message}")
        }
    }

    private fun refreshAndPublishRegion(force: Boolean) {
        val reg = selectedRegion.code
        setBusy(true, "LOGIN $reg...")
        binding.adminLoginProgress.visibility = View.VISIBLE
        binding.adminLoginProgress.progress = 0

        lifecycleScope.launch {
            val summary = DirectOb56Engine.refreshRegionTokens(
                context = applicationContext,
                region = reg,
                force = force,
                concurrency = 8
            ) { done, total, ok, fail ->
                runOnUiThread {
                    val pct = if (total > 0) (done * 100) / total else 100
                    binding.adminLoginProgress.progress = pct
                    binding.btnUploadAccounts.text = "LOGIN $done/$total (OK:$ok)"
                    if (done == total || done % 10 == 0) {
                        addAdminLog("INFO", "[$reg] Login $done/$total • OK:$ok FAIL:$fail")
                    }
                }
            }
            binding.adminLoginProgress.visibility = View.GONE

            var cloudMsg = "LOCAL ONLY (Set PAT in CLOUD SYNC)"
            var okAll = summary.valid > 0
            if (summary.valid > 0 && PublicCloudSync.isAdminCloudConfigured(applicationContext)) {
                binding.btnUploadAccounts.text = "PUBLISHING $reg..."
                val pub = PublicCloudSync.publishRegionTokensToPublic(applicationContext, reg)
                cloudMsg = pub.message
                if (!pub.ok) okAll = false
            }

            setBusy(false, "UPLOAD ACCOUNT.TXT (4H AUTO)")
            renderDashboardStats()
            val errPart = if (summary.lastError.isNotBlank() && summary.valid == 0) " • ${summary.lastError}" else ""
            addAdminLog(if (okAll) "OK" else "ERR", "[$reg] JWT: ${summary.valid}/${summary.loaded} (Fail:${summary.failed})$errPart | $cloudMsg")
        }
    }

    private fun clearRegionEverywhere() {
        val reg = selectedRegion.code
        LocalVaultStore.clearRegion(this, reg)
        renderDashboardStats()
        if (PublicCloudSync.isAdminCloudConfigured(this)) {
            setBusy(true, "CLEARING $reg...")
            lifecycleScope.launch {
                val pub = PublicCloudSync.publishRegionTokensToPublic(applicationContext, reg)
                setBusy(false, "UPLOAD ACCOUNT.TXT (4H AUTO)")
                renderDashboardStats()
                addAdminLog(if (pub.ok) "OK" else "ERR", "[$reg] Cleared local & cloud (${pub.message})")
            }
        } else {
            addAdminLog("WARN", "[$reg] Cleared locally (Cloud PAT not set)")
        }
    }

    private fun publishBroadcast(clear: Boolean) {
        val bc = if (clear) {
            BroadcastMessage(id = "bc_clear_${System.currentTimeMillis()}", active = false)
        } else {
            val title = binding.etBcTitle.text?.toString()?.trim().orEmpty()
            val body = binding.etBcBody.text?.toString()?.trim().orEmpty()
            if (title.isBlank() && body.isBlank()) {
                Toast.makeText(this, "Enter broadcast title or message", Toast.LENGTH_SHORT).show()
                return
            }
            BroadcastMessage(
                id = "bc_${System.currentTimeMillis()}",
                active = true,
                title = title.ifBlank { "ANNOUNCEMENT" },
                message = body,
                type = bcStyle,
                mode = bcMode,
                btnText = binding.etBcBtnText.text?.toString()?.trim().orEmpty(),
                btnUrl = binding.etBcBtnUrl.text?.toString()?.trim().orEmpty(),
                createdAt = System.currentTimeMillis() / 1000L
            )
        }
        AppConfigStore.saveBroadcast(this, bc)
        renderDashboardStats()

        if (!PublicCloudSync.isAdminCloudConfigured(this)) {
            addAdminLog("WARN", if (clear) "Broadcast cleared locally (Add PAT for public)" else "Broadcast saved locally (Add PAT in CLOUD SYNC for all users)")
            return
        }

        setBusy(true, "PUBLISHING...")
        lifecycleScope.launch {
            val res = PublicCloudSync.publishStateToPublic(
                applicationContext,
                if (clear) "Admin cleared broadcast" else "Admin broadcast: ${bc.title}"
            )
            setBusy(false, "UPLOAD ACCOUNT.TXT (4H AUTO)")
            renderDashboardStats()
            addAdminLog(if (res.ok) "OK" else "ERR", if (res.ok) (if (clear) "Broadcast cleared for ALL users" else "Broadcast LIVE for ALL users (${bc.mode})") else res.message)
        }
    }

    private fun saveAndSyncSettings() {
        val chUrl = binding.etCfgChannelUrl.text?.toString()?.trim().orEmpty()
        val chHandle = binding.etCfgChannelHandle.text?.toString()?.trim().orEmpty()
        val maxV = binding.etCfgMaxVisits.text?.toString()?.trim()?.toIntOrNull()?.coerceIn(1000, 100000) ?: 100000
        val delayV = binding.etCfgDelay.text?.toString()?.trim()?.toFloatOrNull()?.coerceIn(0.08f, 3.0f) ?: 0.12f
        val workersV = binding.etCfgConcurrency.text?.toString()?.trim()?.toIntOrNull()?.coerceIn(10, 350) ?: 180
        val cdMin = binding.etCfgCooldownMin.text?.toString()?.trim()?.toIntOrNull()?.coerceIn(0, 1440) ?: 60
        val allowUser = binding.swAllowUserAcc.isChecked
        val ownBypass = binding.swOwnBypassCd.isChecked
        val maintV = binding.swMaintenance.isChecked
        val maintMsg = binding.etCfgMaintMsg.text?.toString()?.trim().orEmpty()

        AppConfigStore.saveSettings(
            context = this,
            channelUrl = chUrl,
            channelHandle = chHandle,
            maxVisits = maxV,
            defaultDelay = delayV,
            defaultConcurrency = workersV,
            cooldownMinutes = cdMin,
            allowUserAccounts = allowUser,
            userOwnBypassCooldown = ownBypass,
            maintenance = maintV,
            maintenanceMsg = maintMsg
        )
        renderDashboardStats()

        if (!PublicCloudSync.isAdminCloudConfigured(this)) {
            addAdminLog("OK", "Settings saved locally • Max:$maxV Delay:${delayV}s Workers:$workersV")
            return
        }

        setBusy(true, "SYNCING...")
        lifecycleScope.launch {
            val res = PublicCloudSync.publishStateToPublic(applicationContext, "Admin updated global settings")
            setBusy(false, "UPLOAD ACCOUNT.TXT (4H AUTO)")
            addAdminLog(if (res.ok) "OK" else "ERR", if (res.ok) "Global settings LIVE • Max:$maxV Delay:${delayV}s Maint:$maintV" else res.message)
        }
    }

    private fun updateAdminPassword() {
        val newPass = binding.etNewAdminPass.text?.toString()?.trim().orEmpty()
        val confirmPass = binding.etConfirmAdminPass.text?.toString()?.trim().orEmpty()
        if (newPass.length < 6) {
            Toast.makeText(this, "Min 6 characters required", Toast.LENGTH_SHORT).show()
            return
        }
        if (newPass != confirmPass) {
            Toast.makeText(this, "Passwords do not match", Toast.LENGTH_SHORT).show()
            return
        }
        AppConfigStore.updateAdminPassword(this, newPass)
        binding.etNewAdminPass.setText("")
        binding.etConfirmAdminPass.setText("")
        addAdminLog("OK", "Admin password updated successfully")
    }

    private fun pingAllServers() {
        setBusy(true, "PINGING...")
        addAdminLog("INFO", "Pinging Garena clusters + GitHub Cloud...")
        lifecycleScope.launch {
            val targets = listOf(
                "GARENA VER" to "https://version.ggwhitehawk.com/live/ver.php?version=1.135.3&lang=en&device=android&channel=android&appstore=googleplay&region=BD",
                "BD/SG" to "https://clientbp.ppmainecoonghj.com",
                "IND" to "https://clientbp.freefireind.in",
                "BR/US" to "https://client.us.freefiremobile.com",
                "CLOUD" to PublicCloudSync.getPublicStateRawUrl(applicationContext)
            )
            val lines = withContext(Dispatchers.IO) {
                targets.map { (label, url) ->
                    val t0 = System.currentTimeMillis()
                    try {
                        val req = Request.Builder().url(url).get().build()
                        DirectOb56Engine.httpClient.newCall(req).execute().use { r ->
                            val ms = System.currentTimeMillis() - t0
                            Triple(label, r.code, ms)
                        }
                    } catch (_: Exception) {
                        val ms = System.currentTimeMillis() - t0
                        Triple(label, 0, ms)
                    }
                }
            }
            setBusy(false, "UPLOAD ACCOUNT.TXT (4H AUTO)")
            lines.forEach { (label, code, ms) ->
                val ok = code in 200..499
                addAdminLog(if (ok) "OK" else "ERR", "PING $label -> HTTP $code (${ms}ms)")
            }
        }
    }

    private fun renderDashboardStats() {
        val counts = LocalVaultStore.getRegionCounts(this)
        val totalAcc = counts.values.sumOf { it.first }
        val totalTok = counts.values.sumOf { it.second }
        val activeRegs = counts.values.count { it.second > 0 }
        val cfg = AppConfigStore.load(this)
        val cloudReady = PublicCloudSync.isAdminCloudConfigured(this)

        binding.tvDashAcc.text = totalAcc.toString()
        binding.tvDashJwt.text = totalTok.toString()
        binding.tvDashReg.text = "$activeRegs / ${RegionCatalog.serverRegions.size}"

        binding.tvDashCloud.text = if (cloudReady) "LIVE" else "SETUP"
        binding.tvDashCloud.setTextColor(
            ContextCompat.getColor(this, if (cloudReady) R.color.accent_green else R.color.accent_amber)
        )

        binding.tvDashBc.text = if (cfg.broadcast.active) "ON" else "OFF"
        binding.tvDashBc.setTextColor(
            ContextCompat.getColor(this, if (cfg.broadcast.active) R.color.accent_cyan else R.color.text_secondary)
        )

        binding.tvDashUsers.setTextColor(ContextCompat.getColor(this, R.color.accent_cyan))

        binding.tvStorageBadge.text = if (cloudReady) "CLOUD LIVE: ${cfg.cloudRepo}" else "REPO: ${cfg.cloudRepo} (SET PAT TO PUBLISH)"

        binding.regionMatrixContainer.removeAllViews()
        binding.statsChipsRow.removeAllViews()

        RegionCatalog.serverRegions.forEach { item ->
            val pair = counts[item.code] ?: Pair(0, 0)
            val acc = pair.first
            val tok = pair.second

            val row = LayoutInflater.from(this).inflate(R.layout.item_admin_region_stat, binding.regionMatrixContainer, false)
            row.findViewById<TextView>(R.id.tvStatFlag).text = item.flag
            row.findViewById<TextView>(R.id.tvStatName).text = "${item.name} (${item.code})"
            row.findViewById<TextView>(R.id.tvStatSub).text = DirectOb56Engine.extractHost(DirectOb56Engine.getServerUrl(item.code))
            row.findViewById<TextView>(R.id.tvStatAcc).text = "$acc ACC"
            val tvJwt = row.findViewById<TextView>(R.id.tvStatJwt)
            tvJwt.text = "$tok JWT"
            tvJwt.setTextColor(ContextCompat.getColor(this, if (tok > 0) R.color.accent_green else R.color.text_muted))
            if (tok > 0) {
                row.setBackgroundResource(R.drawable.bg_chip_selected)
            }
            row.setOnClickListener {
                applySelectedRegion(item)
                selectTab(2)
            }
            binding.regionMatrixContainer.addView(row)

            val chip = TextView(this).apply {
                text = "${item.flag} ${item.code}  $acc/$tok"
                textSize = 11f
                setTypeface(android.graphics.Typeface.MONOSPACE, android.graphics.Typeface.BOLD)
                setTextColor(
                    ContextCompat.getColor(
                        this@AdminPanelActivity,
                        if (tok > 0 || acc > 0) R.color.text_primary else R.color.text_muted
                    )
                )
                setBackgroundResource(if (tok > 0) R.drawable.bg_chip_selected else R.drawable.bg_chip_idle)
                setPadding(24, 13, 24, 13)
                val lp = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                )
                lp.marginEnd = 12
                layoutParams = lp
                setOnClickListener { applySelectedRegion(item) }
            }
            binding.statsChipsRow.addView(chip)
        }
    }

    private fun addAdminLog(level: String, msg: String) {
        val ts = timeFmt.format(Date())
        if (adminLogs.size >= 80) adminLogs.removeAt(0)
        adminLogs.add(Triple(ts, level, msg))

        val sb = SpannableStringBuilder()
        val cTime = ContextCompat.getColor(this, R.color.text_muted)
        val cInfo = ContextCompat.getColor(this, R.color.accent_cyan)
        val cOk = ContextCompat.getColor(this, R.color.accent_green)
        val cWarn = ContextCompat.getColor(this, R.color.accent_amber)
        val cErr = ContextCompat.getColor(this, R.color.accent_red)

        adminLogs.forEachIndexed { idx, (t, lv, m) ->
            val tStart = sb.length
            sb.append("[$t] ")
            sb.setSpan(ForegroundColorSpan(cTime), tStart, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            val mStart = sb.length
            sb.append(m)
            val col = when (lv) {
                "OK" -> cOk
                "WARN" -> cWarn
                "ERR" -> cErr
                else -> cInfo
            }
            sb.setSpan(ForegroundColorSpan(col), mStart, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            if (idx < adminLogs.lastIndex) sb.append("\n")
        }
        binding.tvAdminLog.text = sb
        binding.adminConsoleScroll.post { binding.adminConsoleScroll.fullScroll(View.FOCUS_DOWN) }
    }

    private fun setBusy(isBusy: Boolean, label: String) {
        busy = isBusy
        binding.btnQuickPublish.isEnabled = !isBusy
        binding.btnQuickPull.isEnabled = !isBusy
        binding.btnQuickTestCloud.isEnabled = !isBusy
        binding.btnQuickRefreshAll.isEnabled = !isBusy
        binding.btnUploadAccounts.isEnabled = !isBusy
        binding.btnAdminGenProxies.isEnabled = !isBusy
        binding.btnAdminPublishProxies.isEnabled = !isBusy
        binding.btnAdminPullProxies.isEnabled = !isBusy
        binding.btnSyncTokens.isEnabled = !isBusy
        binding.btnClearRegion.isEnabled = !isBusy
        binding.btnSendBroadcast.isEnabled = !isBusy
        binding.btnClearBroadcast.isEnabled = !isBusy
        binding.btnTestCloud.isEnabled = !isBusy
        binding.btnPublishAllCloud.isEnabled = !isBusy
        binding.btnPullCloud.isEnabled = !isBusy
        binding.btnSaveSettings.isEnabled = !isBusy
        binding.btnChangePass.isEnabled = !isBusy
        binding.btnPingServer.isEnabled = !isBusy
        binding.btnUploadAccounts.text = label
    }
}
