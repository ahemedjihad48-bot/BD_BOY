package com.zx.visit.ui

import android.Manifest
import android.animation.ObjectAnimator
import android.app.Dialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.Editable
import android.text.TextWatcher
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.view.animation.DecelerateInterpolator
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.AppCompatButton
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.zx.visit.R
import com.zx.visit.core.AppConfigStore
import com.zx.visit.core.BroadcastMessage
import com.zx.visit.core.NativeShield
import com.zx.visit.databinding.ActivityMainBinding
import com.zx.visit.engine.AccountGenManager
import com.zx.visit.engine.DirectOb56Engine
import com.zx.visit.engine.GenUiState
import com.zx.visit.engine.LocalVaultStore
import com.zx.visit.engine.PublicCloudSync
import com.zx.visit.model.RegionCatalog
import com.zx.visit.model.RegionItem
import com.zx.visit.service.LogLine
import com.zx.visit.service.PlayerProfile
import com.zx.visit.service.VisitForegroundService
import com.zx.visit.service.VisitStateBus
import com.zx.visit.service.VisitUiState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.NumberFormat
import java.util.Locale

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private val logAdapter = LogListAdapter()
    private val genAdapter = GenListAdapter()

    private var activePage: Int = 0
    private var selectedRegion: RegionItem = RegionCatalog.items.first()
    private var genRegion: RegionItem = RegionCatalog.serverRegions.first()
    private var selectedCount: Int = 10000
    private var maxLimit: Int = 100000
    private var logFilter: String = "ALL"
    private var lastLogSignature: String = ""
    private var lastGenSignature: String = ""
    private var userDraggingLogs: Boolean = false
    private var logsPinnedBottom: Boolean = true
    private var isRunning: Boolean = false
    private var checkingInfo: Boolean = false
    private var pendingUid: String? = null
    private var pendingRegion: String = "AUTO"
    private var pendingTarget: Int = 10000
    private var sheetEditRef: EditText? = null

    private val cooldownHandler = Handler(Looper.getMainLooper())
    private val cooldownTicker = object : Runnable {
        override fun run() {
            refreshActionButton()
            cooldownHandler.postDelayed(this, 1000L)
        }
    }

    private val notificationPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) {
        val uid = pendingUid
        pendingUid = null
        if (!uid.isNullOrEmpty()) {
            launchVisitService(uid, pendingRegion, pendingTarget)
        }
    }

    private val importFileLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri: Uri? ->
        if (uri != null) {
            try {
                val txt = contentResolver.openInputStream(uri)?.bufferedReader()?.use { it.readText() }.orEmpty()
                sheetEditRef?.setText(if (txt.length <= 25000) txt else txt.take(25000))
                if (sheetEditRef == null && txt.isNotBlank()) {
                    importRawAccounts(txt)
                }
            } catch (_: Exception) {
                Toast.makeText(this, "Cannot read file", Toast.LENGTH_SHORT).show()
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        NativeShield.enforce(applicationContext)

        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        setupRecyclerViews()
        setupBottomNav()
        setupVisitPage()
        setupGenPage()
        setupLogsPage()
        applySavedConfigToUi()
        renderRecentUids()
        observeStates()
        syncCloudSilently()
    }

    override fun onResume() {
        super.onResume()
        applySavedConfigToUi()
        updateAccountCounts()
        cooldownHandler.removeCallbacks(cooldownTicker)
        cooldownHandler.post(cooldownTicker)
    }

    override fun onPause() {
        cooldownHandler.removeCallbacks(cooldownTicker)
        super.onPause()
    }

    private fun setupRecyclerViews() {
        val logLm = LinearLayoutManager(this).apply { stackFromEnd = true }
        binding.rvLogs.layoutManager = logLm
        binding.rvLogs.adapter = logAdapter
        binding.rvLogs.itemAnimator = null
        binding.rvLogs.addOnScrollListener(object : androidx.recyclerview.widget.RecyclerView.OnScrollListener() {
            override fun onScrollStateChanged(rv: androidx.recyclerview.widget.RecyclerView, newState: Int) {
                userDraggingLogs = (newState == androidx.recyclerview.widget.RecyclerView.SCROLL_STATE_DRAGGING)
                if (newState == androidx.recyclerview.widget.RecyclerView.SCROLL_STATE_IDLE) {
                    logsPinnedBottom = !rv.canScrollVertically(1)
                }
            }

            override fun onScrolled(rv: androidx.recyclerview.widget.RecyclerView, dx: Int, dy: Int) {
                if (dy < 0) {
                    logsPinnedBottom = false
                } else if (!rv.canScrollVertically(1)) {
                    logsPinnedBottom = true
                }
            }
        })

        binding.rvGenList.layoutManager = LinearLayoutManager(this)
        binding.rvGenList.adapter = genAdapter
        binding.rvGenList.itemAnimator = null
    }

    private fun setupBottomNav() {
        binding.navVisit.setOnClickListener { switchPage(0) }
        binding.navGen.setOnClickListener { switchPage(1) }
        binding.navLogs.setOnClickListener { switchPage(2) }
    }

    private fun switchPage(index: Int) {
        if (activePage == index) return
        activePage = index
        val pages = listOf(binding.pageVisit, binding.pageGen, binding.pageLogs)
        val navs = listOf(binding.navVisit, binding.navGen, binding.navLogs)

        pages.forEachIndexed { i, p ->
            if (i == index) {
                p.alpha = 0f
                p.translationY = 14f
                p.visibility = View.VISIBLE
                p.animate().alpha(1f).translationY(0f).setDuration(200L).setInterpolator(DecelerateInterpolator()).start()
            } else {
                p.visibility = View.GONE
            }
        }
        navs.forEachIndexed { i, tv ->
            val on = i == index
            if (on) {
                tv.setBackgroundResource(R.drawable.bg_nav_active)
                tv.setTextColor(ContextCompat.getColor(this, R.color.accent_black))
            } else {
                tv.background = null
                tv.setTextColor(ContextCompat.getColor(this, R.color.text_secondary))
            }
        }
        if (index == 2) {
            scrollLogsBottom()
        }
    }

    private fun hasOwnPool(): Boolean {
        val own = LocalVaultStore.getRegionCounts(this, userOwn = true)
        return own.values.sumOf { it.first + it.second } > 0
    }

    private fun updateAccountCounts() {
        val ownTok = LocalVaultStore.getRegionCounts(this, userOwn = true).values.sumOf { it.second }
        val pubTok = LocalVaultStore.getRegionCounts(this, userOwn = false).values.sumOf { it.second }
        val total = ownTok + pubTok
        val pxN = AppConfigStore.loadProxiesForRegionGen(this, genRegion.code).size
        binding.tvPoolPill.text = "$total JWT"
        binding.btnGenProxy.text = if (pxN > 0) "PX ($pxN)" else "PROXY"
        binding.tvGenOwnCount.text = "$ownTok JWT"
        binding.btnUseGenVisit.visibility = if (ownTok > 0 && !AccountGenManager.state.value.running) View.VISIBLE else View.GONE
    }

    private fun syncCloudSilently() {
        lifecycleScope.launch {
            PublicCloudSync.sendUserHeartbeat(applicationContext, region = selectedRegion.code)
            val res = PublicCloudSync.pullPublicCloudAll(applicationContext, force = false)
            applySavedConfigToUi()
            updateAccountCounts()
            if (res.ok && res.tokensPulled > 0) {
                VisitStateBus.log("OK", "Synced ${res.tokensPulled} tokens")
            }
        }
    }

    private fun applySavedConfigToUi() {
        val cfg = AppConfigStore.load(this)
        maxLimit = cfg.maxVisits.coerceIn(1000, 100000)
        binding.tvChannelLink.text = cfg.channelHandle
        if (cfg.maintenance) {
            binding.tvNoticeBanner.text = cfg.maintenanceMsg.ifBlank { "Maintenance active" }
            binding.tvNoticeBanner.visibility = View.VISIBLE
        } else {
            binding.tvNoticeBanner.visibility = View.GONE
        }
        renderBroadcast(cfg.broadcast)
        updateAccountCounts()
        refreshActionButton()
    }

    private fun refreshActionButton() {
        if (isRunning) return
        val useOwn = hasOwnPool()
        val remSec = AppConfigStore.getCooldownRemainingSec(this, useOwn)
        if (remSec > 0L) {
            val m = remSec / 60L
            val s = remSec % 60L
            binding.btnAction.text = String.format(Locale.US, "WAIT %02d:%02d", m, s)
            binding.btnAction.setBackgroundResource(R.drawable.bg_btn_vercel_ghost)
            binding.btnAction.setTextColor(ContextCompat.getColor(this, R.color.accent_amber))
        } else {
            binding.btnAction.text = "START"
            binding.btnAction.setBackgroundResource(R.drawable.bg_btn_vercel_white)
            binding.btnAction.setTextColor(ContextCompat.getColor(this, R.color.accent_black))
        }
    }

    private fun setupVisitPage() {
        binding.tvChannelLink.setOnClickListener {
            val url = AppConfigStore.load(this).channelUrl
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
        }

        binding.btnOpenAdmin.setOnClickListener {
            startActivity(Intent(this, AdminPanelActivity::class.java))
            overridePendingTransition(android.R.anim.fade_in, android.R.anim.fade_out)
        }

        binding.btnRegionSelector.setOnClickListener { openRegionPicker(forGen = false) }

        binding.btnPasteUid.setOnClickListener {
            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
            val digits = cm?.primaryClip?.getItemAt(0)?.coerceToText(this)?.toString().orEmpty().filter { it.isDigit() }
            if (digits.length >= 5) {
                binding.etUid.setText(digits)
                binding.etUid.setSelection(digits.length)
            } else {
                Toast.makeText(this, "No UID in clipboard", Toast.LENGTH_SHORT).show()
            }
        }

        binding.btnCheckInfo.setOnClickListener {
            if (!checkingInfo) fetchAccountInfoDirect()
        }

        val countChips = listOf(
            binding.chip1k to 1000,
            binding.chip5k to 5000,
            binding.chip10k to 10000,
            binding.chip50k to 50000,
            binding.chip100k to 100000
        )

        countChips.forEach { (chipView, countVal) ->
            chipView.setOnClickListener {
                val clamped = countVal.coerceAtMost(maxLimit)
                selectedCount = clamped
                binding.etCustomCount.setText(clamped.toString())
                highlightChips(countChips, clamped)
                if (!isRunning) binding.tvVisitCounter.text = "0 / ${formatNum(selectedCount)}"
            }
        }

        binding.etCustomCount.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: Editable?) {
                val v = s?.toString()?.trim()?.toIntOrNull() ?: return
                val clamped = v.coerceIn(1, maxLimit)
                selectedCount = clamped
                highlightChips(countChips, clamped)
                if (!isRunning) binding.tvVisitCounter.text = "0 / ${formatNum(selectedCount)}"
            }
        })

        binding.btnAction.setOnClickListener { view ->
            bounce(view)
            if (isRunning) {
                startService(Intent(this, VisitForegroundService::class.java).apply {
                    action = VisitForegroundService.ACTION_STOP
                })
                return@setOnClickListener
            }

            val cfg = AppConfigStore.load(this)
            if (cfg.maintenance) {
                Toast.makeText(this, cfg.maintenanceMsg.ifBlank { "Maintenance" }, Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            val useOwn = hasOwnPool()
            val remCd = AppConfigStore.getCooldownRemainingSec(this, useOwn)
            if (remCd > 0L) {
                Toast.makeText(this, "Cooldown active — generate accounts in GEN tab", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            val uid = binding.etUid.text?.toString()?.trim().orEmpty()
            if (uid.length < 5 || !uid.all { it.isDigit() }) {
                Toast.makeText(this, "Enter valid UID", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            val totalPool = LocalVaultStore.getRegionCounts(this, userOwn = true).values.sumOf { it.first + it.second } +
                LocalVaultStore.getRegionCounts(this, userOwn = false).values.sumOf { it.first + it.second }
            if (totalPool == 0) {
                Toast.makeText(this, "Generate accounts in GEN tab first", Toast.LENGTH_SHORT).show()
                switchPage(1)
                return@setOnClickListener
            }

            val rawCount = binding.etCustomCount.text?.toString()?.trim()?.toIntOrNull() ?: selectedCount
            val finalCount = rawCount.coerceIn(1, maxLimit)
            selectedCount = finalCount
            AppConfigStore.addRecentUid(this, uid)
            renderRecentUids()
            startVisitWithPermission(uid, selectedRegion.code, finalCount)
        }
    }

    private fun setupGenPage() {
        binding.btnGenRegion.setOnClickListener { openRegionPicker(forGen = true) }

        val genChips = listOf(
            binding.chipGen10 to 10,
            binding.chipGen25 to 25,
            binding.chipGen50 to 50,
            binding.chipGen100 to 100
        )
        genChips.forEach { (chip, num) ->
            chip.setOnClickListener {
                binding.etGenCount.setText(num.toString())
                highlightChips(genChips, num)
            }
        }
        binding.etGenCount.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: Editable?) {
                val n = s?.toString()?.trim()?.toIntOrNull() ?: return
                highlightChips(genChips, n.coerceIn(1, AccountGenManager.MAX_GEN_LIMIT))
            }
        })

        binding.btnGenStart.setOnClickListener { view ->
            bounce(view)
            if (AccountGenManager.state.value.running) {
                AccountGenManager.stop()
            } else {
                val reqCount = (binding.etGenCount.text?.toString()?.trim()?.toIntOrNull() ?: 100)
                    .coerceIn(1, AccountGenManager.MAX_GEN_LIMIT)
                binding.etGenCount.setText(reqCount.toString())
                AccountGenManager.start(applicationContext, genRegion.code, reqCount)
            }
        }

        binding.btnGenImport.setOnClickListener { openImportSheet() }
        binding.btnGenProxy.setOnClickListener { openProxySheet() }

        binding.btnGenCopy.setOnClickListener {
            val txt = LocalVaultStore.readRegionAccountsText(this, genRegion.code, userOwn = true)
            if (txt.isBlank()) {
                Toast.makeText(this, "No ${genRegion.code} accounts yet", Toast.LENGTH_SHORT).show()
            } else {
                val cm = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                cm?.setPrimaryClip(ClipData.newPlainText("ZX Accounts", txt))
                val cnt = txt.lineSequence().count { it.isNotBlank() }
                Toast.makeText(this, "Copied $cnt ${genRegion.code} accounts", Toast.LENGTH_SHORT).show()
            }
        }

        binding.btnGenClear.setOnClickListener {
            if (!AccountGenManager.state.value.running) {
                LocalVaultStore.clearRegion(this, genRegion.code, userOwn = true)
                genAdapter.submit(emptyList())
                updateAccountCounts()
                Toast.makeText(this, "Cleared ${genRegion.code}", Toast.LENGTH_SHORT).show()
            }
        }

        binding.btnUseGenVisit.setOnClickListener { view ->
            bounce(view)
            selectedRegion = genRegion
            binding.tvSelectedFlag.text = genRegion.flag
            binding.tvSelectedRegion.text = genRegion.code
            switchPage(0)
            val uid = binding.etUid.text?.toString()?.trim().orEmpty()
            if (uid.length >= 5 && uid.all { it.isDigit() } && !isRunning) {
                startVisitWithPermission(uid, genRegion.code, selectedCount)
            }
        }
    }

    private fun openProxySheet() {
        val dialog = BottomSheetDialog(this)
        val view = LayoutInflater.from(this).inflate(R.layout.sheet_import_accounts, null)
        val et = view.findViewById<EditText>(R.id.etSheetImport)
        val btnPick = view.findViewById<AppCompatButton>(R.id.btnSheetPickFile)
        val btnSave = view.findViewById<AppCompatButton>(R.id.btnSheetSave)
        et.hint = "ip:port or ip:port:user:pass\n(optional for IND gen)"
        et.setText(AppConfigStore.loadProxiesForRegionGen(this, genRegion.code).joinToString("\n"))
        btnPick.text = "CLEAR"
        btnSave.text = "SAVE PROXIES"

        btnPick.text = "AUTO GEN"
        btnPick.setOnClickListener {
            dialog.dismiss()
            Toast.makeText(this, "Auto-generating live ${genRegion.code} proxies...", Toast.LENGTH_SHORT).show()
            lifecycleScope.launch {
                val sum = com.zx.visit.engine.ProxyPoolEngine.scrapeAndValidateProxies(
                    applicationContext,
                    region = if (genRegion.code == "IND") "IND" else "ALL",
                    desiredLive = 30,
                    maxTestPool = 140
                )
                updateAccountCounts()
                VisitStateBus.log(if (sum.liveCount > 0) "OK" else "WARN", "Auto-Proxy: ${sum.liveCount} live ready")
                Toast.makeText(this@MainActivity, "Ready: ${sum.liveCount} live proxies", Toast.LENGTH_SHORT).show()
            }
        }
        btnSave.setOnClickListener {
            val scope = if (genRegion.code == "IND") "IND" else "ALL"
            val n = AppConfigStore.saveGenProxies(this, et.text?.toString().orEmpty(), region = scope, merge = false)
            updateAccountCounts()
            Toast.makeText(this, "Saved $n $scope proxies", Toast.LENGTH_SHORT).show()
            dialog.dismiss()
        }
        dialog.setContentView(view)
        dialog.window?.findViewById<View>(com.google.android.material.R.id.design_bottom_sheet)
            ?.setBackgroundColor(Color.TRANSPARENT)
        dialog.show()
    }

    private fun openImportSheet() {
        val dialog = BottomSheetDialog(this)
        val view = LayoutInflater.from(this).inflate(R.layout.sheet_import_accounts, null)
        val et = view.findViewById<EditText>(R.id.etSheetImport)
        val btnPick = view.findViewById<AppCompatButton>(R.id.btnSheetPickFile)
        val btnSave = view.findViewById<AppCompatButton>(R.id.btnSheetSave)
        sheetEditRef = et

        btnPick.setOnClickListener {
            importFileLauncher.launch(arrayOf("text/plain", "application/json", "text/*", "*/*"))
        }
        btnSave.setOnClickListener {
            val raw = et.text?.toString()?.trim().orEmpty()
            if (raw.isBlank()) {
                Toast.makeText(this, "Paste uid:pass or pick file", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            dialog.dismiss()
            importRawAccounts(raw)
        }
        dialog.setOnDismissListener { sheetEditRef = null }
        dialog.setContentView(view)
        dialog.window?.findViewById<View>(com.google.android.material.R.id.design_bottom_sheet)
            ?.setBackgroundColor(Color.TRANSPARENT)
        dialog.show()
    }

    private fun importRawAccounts(raw: String) {
        val reg = genRegion.code
        val tokList = LocalVaultStore.parseImportedTokensJson(raw, reg)
        if (tokList.isNotEmpty()) {
            val saved = LocalVaultStore.saveRegionTokens(this, reg, tokList, merge = true, userOwn = true)
            updateAccountCounts()
            VisitStateBus.log("OK", "Imported $saved $reg JWTs")
            Toast.makeText(this, "Imported $saved JWT", Toast.LENGTH_SHORT).show()
            return
        }
        val accList = LocalVaultStore.parseAccountLines(raw, reg)
        if (accList.isEmpty()) {
            Toast.makeText(this, "Use uid:password format", Toast.LENGTH_SHORT).show()
            return
        }
        val total = LocalVaultStore.saveRegionAccounts(this, reg, accList, replace = false, userOwn = true)
        VisitStateBus.log("INFO", "Saved $total $reg accounts • logging in...")
        lifecycleScope.launch {
            val sum = DirectOb56Engine.refreshRegionTokens(applicationContext, reg, force = false, concurrency = 6, userOwn = true)
            updateAccountCounts()
            VisitStateBus.log(if (sum.valid > 0) "OK" else "ERR", "Import login [$reg]: ${sum.valid}/${sum.loaded} JWT")
            Toast.makeText(this@MainActivity, "Ready: ${sum.valid} JWT", Toast.LENGTH_SHORT).show()
        }
    }

    private fun setupLogsPage() {
        val filterChips = listOf(
            binding.chipLogAll to "ALL",
            binding.chipLogOk to "OK",
            binding.chipLogErr to "ERR"
        )
        filterChips.forEach { (chip, code) ->
            chip.setOnClickListener {
                logFilter = code
                filterChips.forEach { (v, c) ->
                    val on = c == code
                    v.setBackgroundResource(if (on) R.drawable.bg_chip_selected else R.drawable.bg_chip_idle)
                    v.setTextColor(ContextCompat.getColor(this, if (on) R.color.text_primary else R.color.text_secondary))
                }
                logsPinnedBottom = true
                applyLogFilter(VisitStateBus.state.value.logs, force = true)
            }
        }

        binding.btnCopyLogs.setOnClickListener {
            val list = VisitStateBus.state.value.logs
            val allText = list.joinToString("\n") { "[${it.time}] [${it.level}] ${it.text}" }
            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
            cm?.setPrimaryClip(ClipData.newPlainText("ZX Logs", allText))
            Toast.makeText(this, "Copied ${list.size} lines", Toast.LENGTH_SHORT).show()
        }

        binding.btnClearLogs.setOnClickListener {
            VisitStateBus.clearLogs()
        }
    }

    private fun applyLogFilter(logs: List<LogLine>, force: Boolean = false) {
        val lastItem = logs.lastOrNull()
        val sig = "$logFilter:${logs.size}:${lastItem?.time.orEmpty()}:${lastItem?.text.orEmpty()}"
        if (!force && sig == lastLogSignature) return
        lastLogSignature = sig

        val filtered = when (logFilter) {
            "OK" -> logs.filter { it.level == "OK" }
            "ERR" -> logs.filter { it.level == "ERR" || it.level == "WARN" }
            else -> logs
        }
        logAdapter.submit(filtered)
        if (!userDraggingLogs && logsPinnedBottom && filtered.isNotEmpty()) {
            binding.rvLogs.scrollToPosition(filtered.lastIndex)
        }
    }

    private fun scrollLogsBottom() {
        val n = logAdapter.itemCount
        if (n > 0) binding.rvLogs.scrollToPosition(n - 1)
    }

    private fun observeStates() {
        lifecycleScope.launch {
            VisitStateBus.state.collect { s ->
                renderVisitState(s)
            }
        }
        lifecycleScope.launch {
            AccountGenManager.state.collect { g ->
                renderGenState(g)
            }
        }
    }

    private fun renderVisitState(s: VisitUiState) {
        isRunning = s.running
        if (s.running) {
            binding.btnAction.text = "STOP"
            binding.btnAction.setBackgroundResource(R.drawable.bg_btn_stop)
            binding.btnAction.setTextColor(ContextCompat.getColor(this, R.color.accent_red))
        } else {
            refreshActionButton()
        }

        val target = if (s.target > 0) s.target else selectedCount
        val pct = if (target > 0) ((s.sent.toLong() * 100L) / target.toLong()).toInt().coerceIn(0, 100) else 0
        val prog = if (target > 0) ((s.sent.toLong() * 1000L) / target.toLong()).toInt().coerceIn(0, 1000) else 0

        binding.tvPlayerName.text = if (s.error.isNotEmpty()) s.error else if (s.running) s.nickname else s.statusText
        binding.tvPlayerName.setTextColor(
            ContextCompat.getColor(this, if (s.error.isNotEmpty()) R.color.accent_red else R.color.text_secondary)
        )
        binding.tvPercent.text = "$pct%"
        binding.tvVisitCounter.text = "${formatNum(s.sent)} / ${formatNum(target)}"
        binding.tvMetaSpeed.text = "${String.format(Locale.US, "%.0f", s.speedPerSec)}/s"
        binding.tvMetaWorkers.text = "${s.workers} JWT"
        binding.tvMetaEta.text = if (s.running && s.etaSec > 0) "ETA ${formatEta(s.etaSec)}" else "ETA --"

        if (s.deliveryBanner.isNotBlank()) {
            binding.tvDeliveryBanner.text = s.deliveryBanner
            binding.tvDeliveryBanner.visibility = View.VISIBLE
        } else {
            binding.tvDeliveryBanner.visibility = View.GONE
        }

        ObjectAnimator.ofInt(binding.progressBar, "progress", binding.progressBar.progress, prog).apply {
            duration = 240L
            interpolator = DecelerateInterpolator()
            start()
        }

        renderProfileCard(s.profile)
        applyLogFilter(s.logs)
    }

    private fun renderGenState(g: GenUiState) {
        val pct = if (g.target > 0) ((g.done * 100) / g.target).coerceIn(0, 100) else 0
        binding.genProgressBar.progress = pct
        binding.tvGenRatio.text = "${g.done} / ${g.target}"
        binding.tvGenStatus.text = if (g.running) {
            "GEN • OK:${g.jwtReady} FAIL:${g.failed}"
        } else {
            "${g.status} • OK:${g.jwtReady} FAIL:${g.failed}"
        }

        if (g.running) {
            binding.btnGenStart.text = "STOP GEN"
            binding.btnGenStart.setBackgroundResource(R.drawable.bg_btn_stop)
            binding.btnGenStart.setTextColor(ContextCompat.getColor(this, R.color.accent_red))
        } else {
            binding.btnGenStart.text = "GENERATE ACCOUNTS"
            binding.btnGenStart.setBackgroundResource(R.drawable.bg_btn_vercel_white)
            binding.btnGenStart.setTextColor(ContextCompat.getColor(this, R.color.accent_black))
        }

        val genSig = "${g.recentAccounts.size}:${g.recentAccounts.firstOrNull().orEmpty()}"
        if (genSig != lastGenSignature) {
            lastGenSignature = genSig
            genAdapter.submit(g.recentAccounts)
        }
        updateAccountCounts()
    }

    private fun renderProfileCard(p: PlayerProfile?) {
        if (p == null) {
            binding.cardAccountInfo.visibility = View.GONE
            return
        }
        binding.cardAccountInfo.visibility = View.VISIBLE
        binding.tvInfoNick.text = p.nickname.ifBlank { "UID ${p.uid}" }
        binding.tvInfoRegion.text = p.region.ifBlank { "AUTO" }
        val clanPart = if (p.clan.isNotBlank()) " • ${p.clan}" else ""
        binding.tvInfoSub.text = "UID ${p.uid}$clanPart"
        binding.tvInfoLevel.text = if (p.level > 0) "LV ${p.level}" else "LV --"
        binding.tvInfoLikes.text = if (p.likes > 0) "♥ ${formatNum(p.likes)}" else "♥ --"
        binding.tvInfoExp.text = if (p.exp > 0) "XP ${formatCompact(p.exp)}" else "XP --"
    }

    private fun fetchAccountInfoDirect() {
        val uidStr = binding.etUid.text?.toString()?.trim().orEmpty()
        val uidLong = uidStr.toLongOrNull()
        if (uidLong == null || uidStr.length < 5) {
            Toast.makeText(this, "Enter valid UID", Toast.LENGTH_SHORT).show()
            return
        }
        checkingInfo = true
        binding.btnCheckInfo.text = "..."
        val useOwn = hasOwnPool()

        lifecycleScope.launch {
            val result = withContext(Dispatchers.IO) {
                var tokens = LocalVaultStore.loadTokensForVisit(applicationContext, selectedRegion.code, userOwn = useOwn)
                if (tokens.isEmpty() && useOwn) {
                    tokens = LocalVaultStore.loadTokensForVisit(applicationContext, selectedRegion.code, userOwn = false)
                }
                if (tokens.isEmpty()) {
                    return@withContext Pair<PlayerProfile?, String>(null, "No accounts yet — open GEN tab")
                }
                val probe = DirectOb56Engine.probeTarget(uidLong, tokens, selectedRegion.code)
                val profFound = probe.profile
                if (probe.ok && profFound != null) Pair(profFound, "OK") else Pair(null, probe.errorSummary)
            }
            checkingInfo = false
            binding.btnCheckInfo.text = "INFO"

            val prof = result.first
            if (prof != null) {
                VisitStateBus.update { it.copy(profile = prof) }
                AppConfigStore.addRecentUid(this@MainActivity, uidStr)
                renderRecentUids()
                VisitStateBus.log("OK", "INFO: ${prof.nickname} [${prof.region} | LV:${prof.level}]")
            } else {
                VisitStateBus.log("ERR", "INFO: ${result.second}")
                Toast.makeText(this@MainActivity, result.second, Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun startVisitWithPermission(uid: String, region: String, target: Int) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
            != PackageManager.PERMISSION_GRANTED
        ) {
            pendingUid = uid
            pendingRegion = region
            pendingTarget = target
            notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            return
        }
        launchVisitService(uid, region, target)
    }

    private fun launchVisitService(uid: String, region: String, target: Int) {
        val startIntent = Intent(this, VisitForegroundService::class.java).apply {
            action = VisitForegroundService.ACTION_START
            putExtra(VisitForegroundService.EXTRA_UID, uid)
            putExtra(VisitForegroundService.EXTRA_REGION, region)
            putExtra(VisitForegroundService.EXTRA_TARGET, target)
            putExtra(VisitForegroundService.EXTRA_USE_OWN, hasOwnPool())
        }
        ContextCompat.startForegroundService(this, startIntent)
    }

    private fun openRegionPicker(forGen: Boolean) {
        val dialog = BottomSheetDialog(this)
        val sheetView = LayoutInflater.from(this).inflate(R.layout.sheet_region_picker, null)
        val listContainer = sheetView.findViewById<LinearLayout>(R.id.regionListContainer)
        val list = if (forGen) RegionCatalog.serverRegions else RegionCatalog.items
        val curCode = if (forGen) genRegion.code else selectedRegion.code

        list.forEach { item ->
            val row = LayoutInflater.from(this).inflate(R.layout.item_region_row, listContainer, false)
            row.findViewById<TextView>(R.id.tvRowFlag).text = item.flag
            row.findViewById<TextView>(R.id.tvRowName).text = item.name
            row.findViewById<TextView>(R.id.tvRowCode).text = item.code
            if (item.code == curCode) row.setBackgroundResource(R.drawable.bg_chip_selected)
            row.setOnClickListener {
                if (forGen) {
                    genRegion = item
                    binding.tvGenFlag.text = item.flag
                    binding.tvGenRegionCode.text = item.code
                } else {
                    selectedRegion = item
                    binding.tvSelectedFlag.text = item.flag
                    binding.tvSelectedRegion.text = item.code
                }
                dialog.dismiss()
            }
            listContainer.addView(row)
        }

        dialog.setContentView(sheetView)
        dialog.window?.findViewById<View>(com.google.android.material.R.id.design_bottom_sheet)
            ?.setBackgroundColor(Color.TRANSPARENT)
        dialog.show()
    }

    private fun renderRecentUids() {
        val recents = AppConfigStore.getRecentUids(this)
        if (recents.isEmpty()) {
            binding.recentScroll.visibility = View.GONE
            return
        }
        binding.recentScroll.visibility = View.VISIBLE
        binding.recentUidRow.removeAllViews()
        recents.forEach { uid ->
            val chip = TextView(this).apply {
                text = uid
                textSize = 10.5f
                setTypeface(android.graphics.Typeface.MONOSPACE, android.graphics.Typeface.NORMAL)
                setTextColor(ContextCompat.getColor(this@MainActivity, R.color.text_secondary))
                setBackgroundResource(R.drawable.bg_chip_idle)
                setPadding(22, 9, 22, 9)
                val lp = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                )
                lp.marginEnd = 10
                layoutParams = lp
                setOnClickListener {
                    binding.etUid.setText(uid)
                    binding.etUid.setSelection(uid.length)
                }
            }
            binding.recentUidRow.addView(chip)
        }
    }

    private fun renderBroadcast(bc: BroadcastMessage) {
        if (!bc.active || (bc.title.isBlank() && bc.message.isBlank())) {
            binding.cardBroadcast.visibility = View.GONE
            return
        }
        if (!AppConfigStore.isBroadcastDismissed(this, bc.id)) {
            binding.cardBroadcast.visibility = View.VISIBLE
            binding.tvBcTitle.text = bc.title.ifBlank { "NOTICE" }
            binding.tvBcMessage.text = bc.message
            when (bc.type.uppercase()) {
                "VIP" -> {
                    binding.cardBroadcast.setBackgroundResource(R.drawable.bg_broadcast_vip)
                    binding.tvBcBadge.text = "VIP"
                    binding.tvBcBadge.setTextColor(ContextCompat.getColor(this, R.color.accent_gold))
                }
                "ALERT" -> {
                    binding.cardBroadcast.setBackgroundResource(R.drawable.bg_broadcast_alert)
                    binding.tvBcBadge.text = "ALERT"
                    binding.tvBcBadge.setTextColor(ContextCompat.getColor(this, R.color.accent_red))
                }
                else -> {
                    binding.cardBroadcast.setBackgroundResource(R.drawable.bg_broadcast_info)
                    binding.tvBcBadge.text = "INFO"
                    binding.tvBcBadge.setTextColor(ContextCompat.getColor(this, R.color.accent_cyan))
                }
            }
            if (bc.btnText.isNotBlank() && bc.btnUrl.startsWith("http")) {
                binding.btnBcAction.visibility = View.VISIBLE
                binding.btnBcAction.text = bc.btnText
                binding.btnBcAction.setOnClickListener {
                    startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(bc.btnUrl)))
                }
            } else {
                binding.btnBcAction.visibility = View.GONE
            }
            binding.btnDismissBc.setOnClickListener {
                AppConfigStore.markBroadcastDismissed(this, bc.id)
                binding.cardBroadcast.visibility = View.GONE
            }
        } else {
            binding.cardBroadcast.visibility = View.GONE
        }

        if (bc.mode.equals("POPUP", true) && !AppConfigStore.isPopupShown(this, bc.id)) {
            AppConfigStore.markPopupShown(this, bc.id)
            showBroadcastPopup(bc)
        }
    }

    private fun showBroadcastPopup(bc: BroadcastMessage) {
        val dlg = Dialog(this)
        dlg.requestWindowFeature(Window.FEATURE_NO_TITLE)
        val view = LayoutInflater.from(this).inflate(R.layout.dialog_broadcast, null)
        dlg.setContentView(view)
        dlg.window?.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
        dlg.window?.setLayout(
            (resources.displayMetrics.widthPixels * 0.90f).toInt(),
            ViewGroup.LayoutParams.WRAP_CONTENT
        )
        view.findViewById<TextView>(R.id.tvDlgBcTag).text = bc.type.uppercase()
        view.findViewById<TextView>(R.id.tvDlgBcTitle).text = bc.title.ifBlank { "NOTICE" }
        view.findViewById<TextView>(R.id.tvDlgBcMsg).text = bc.message
        view.findViewById<AppCompatButton>(R.id.btnDlgBcClose).setOnClickListener { dlg.dismiss() }
        val btnAction = view.findViewById<AppCompatButton>(R.id.btnDlgBcAction)
        if (bc.btnText.isNotBlank() && bc.btnUrl.startsWith("http")) {
            btnAction.visibility = View.VISIBLE
            btnAction.text = bc.btnText
            btnAction.setOnClickListener {
                dlg.dismiss()
                startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(bc.btnUrl)))
            }
        }
        dlg.show()
    }

    private fun highlightChips(chips: List<Pair<TextView, Int>>, activeVal: Int) {
        chips.forEach { (v, n) ->
            val on = n == activeVal
            v.setBackgroundResource(if (on) R.drawable.bg_chip_selected else R.drawable.bg_chip_idle)
            v.setTextColor(ContextCompat.getColor(this, if (on) R.color.text_primary else R.color.text_secondary))
        }
    }

    private fun bounce(view: View) {
        view.animate().scaleX(0.97f).scaleY(0.97f).setDuration(65).withEndAction {
            view.animate().scaleX(1f).scaleY(1f).setDuration(65).start()
        }.start()
    }

    private fun formatEta(sec: Int): String = String.format(Locale.US, "%02d:%02d", sec / 60, sec % 60)

    private fun formatCompact(v: Int): String = when {
        v >= 1_000_000 -> String.format(Locale.US, "%.1fM", v / 1_000_000f)
        v >= 1_000 -> String.format(Locale.US, "%.1fK", v / 1_000f)
        else -> v.toString()
    }

    private fun formatNum(v: Int): String = NumberFormat.getNumberInstance(Locale.US).format(v)
}
