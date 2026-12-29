package dev.enginehost

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.os.Bundle
import android.text.format.DateUtils
import android.view.LayoutInflater
import android.view.View
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.widget.SwitchCompat
import androidx.activity.OnBackPressedCallback
import androidx.lifecycle.ViewModelProvider
import java.io.File

/**
 * Global Enginehost configuration as a list of rows: where saves go (shared,
 * with per-engine exceptions), where the game browser starts, how updates
 * arrive, and the app itself. Each row shows its current value; a tap offers
 * the choices in a [Sheet], so the screen reads as settings, not as a form.
 */
class EnginehostSettingsActivity : EnginehostActivity() {
    override val destination = Destination.SETTINGS

    /** The first setting. */
    private lateinit var sections: SettingsSectionHost

    override fun primaryAction(): View? =
        if (::sections.isInitialized) sections.activeGroup?.let(::firstSelectable) ?: sections.activeCategory else null

    private lateinit var store: SaveLocationStore
    private lateinit var location: TextView
    private lateinit var engineSaveRows: LinearLayout
    private lateinit var browserStartStore: GameBrowserStartStore
    private lateinit var browserStartLocation: TextView
    private lateinit var updateCheck: PluginUpdateCheck
    private lateinit var tokenStore: GithubTokenStore

    /** The app-update check's state, kept over rotation by [AppUpdateCheckViewModel]. */
    private val checks by lazy { ViewModelProvider(this)[AppUpdateCheckViewModel::class.java].model }
    private val appUpdateObserver: (CheckStatus<AppUpdate.Info>) -> Unit = { renderAppUpdate(it) }

    /** Engine families with an installed plugin, in the order their rows are shown. */
    private var engines: List<String> = emptyList()
    private var engineFolderTarget: String? = null

    /**
     * Set while an app update is with the Android installer: ends the
     * hand-over (the button can be pressed again). A successful install
     * replaces this process, so coming back to this screen, or a minute
     * passing with the screen in front, means it did not happen.
     */
    private var endHandOver: (() -> Unit)? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        engineFolderTarget = savedInstanceState?.getString(STATE_ENGINE_FOLDER_TARGET)
        title = getString(R.string.settings_title)
        store = SaveLocationStore(this)
        browserStartStore = GameBrowserStartStore(this)
        updateCheck = PluginUpdateCheck(this)
        tokenStore = GithubTokenStore(this)
        val content = layoutInflater.inflate(R.layout.activity_settings, null) as android.widget.ScrollView
        val initialSection = savedInstanceState?.getString("settings-section")
            ?: if (intent.getBooleanExtra(EXTRA_APP_UPDATE, false)) "about" else "storage"
        val initiallyDetail = savedInstanceState?.getBoolean("settings-detail")
            ?: (SizeClass.settingsCategories(resources.configuration.screenWidthDp) ||
                intent.getBooleanExtra(EXTRA_APP_UPDATE, false) ||
                intent.action == "dev.enginehost.CONFIGURE_SAVES")
        sections = SettingsSectionHost(this, content, initialSection, initiallyDetail, SharedStats.enabled())
        setContentView(sections.root)
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (!sections.back()) {
                    isEnabled = false
                    try { onBackPressedDispatcher.onBackPressed() } finally { isEnabled = true }
                }
            }
        })
        location = findViewById(R.id.saveLocationValue)
        engineSaveRows = findViewById(R.id.engineSaveRows)
        browserStartLocation = findViewById(R.id.browserStartValue)

        wireStorageRows()
        wireUpdateRows()
        wireTextRows()
        wireRatingRows()
        wireAppRows()
        // Home's notice of a newer Enginehost opens this screen to install it:
        // check at once, so the Install button is there (review, 2026-10-16).
        if (savedInstanceState == null && intent.getBooleanExtra(EXTRA_APP_UPDATE, false)) checkAppUpdate()
        // onResume, which always follows, draws the rows: drawing them here
        // too read the installed cores twice on every opening.
    }

    /** Where saves go, and where the game browser starts. */
    private fun wireStorageRows() {
        findViewById<View>(R.id.saveRootRow).setOnClickListener {
            if (migrating.get()) {
                showMoveProgress()
                return@setOnClickListener
            }
            choose(
                R.string.settings_save_folder,
                listOf(
                    getString(R.string.choose_folder) to { startActivityForResult(StorageFolder.pickerIntent(), REQUEST_FOLDER) },
                    getString(R.string.use_default_internal) to { changeRoot(store.defaultRoot()) },
                    getString(R.string.migrate_saves) to { migrateLegacySaves() },
                ),
            )
        }
        findViewById<View>(R.id.browserStartRow).setOnClickListener {
            choose(
                R.string.browser_start,
                listOf(
                    getString(R.string.choose_folder) to {
                        startActivityForResult(StorageFolder.pickerIntent(browserStartStore.initialUri()), REQUEST_BROWSER_START)
                    },
                    getString(R.string.use_android_default) to {
                        browserStartStore.clear()
                        refresh()
                    },
                ),
            )
        }
    }

    /** How often cores are checked for updates, on which stream and network, and whether they install themselves. */
    private fun wireUpdateRows() {
        findViewById<View>(R.id.updateFrequencyRow).setOnClickListener {
            val labels = resources.getStringArray(R.array.update_frequency_entries)
            Sheet(this).title(R.string.updates_frequency_label).apply {
                labels.forEachIndexed { index, label ->
                    choice(label, current = index == updateCheck.frequency.ordinal) {
                        updateCheck.frequency = PluginUpdateCheck.Frequency.entries[index]
                        refresh()
                    }
                }
            }.show()
        }
        findViewById<View>(R.id.pluginStreamRow).setOnClickListener {
            showStreamSheet(updateCheck) { refresh() }
        }
        findViewById<SwitchCompat>(R.id.unmeteredOnlySwitch).apply {
            isChecked = updateCheck.unmeteredOnly
            setOnCheckedChangeListener { _, checked -> updateCheck.unmeteredOnly = checked }
        }
        findViewById<SwitchCompat>(R.id.autoInstallPluginsSwitch).apply {
            isChecked = updateCheck.installAutomatically
            setOnCheckedChangeListener { _, checked -> updateCheck.installAutomatically = checked }
        }
    }

    /** Reading lines aloud, translating them, and the voices and translator that do it. */
    private fun wireTextRows() {
        findViewById<SwitchCompat>(R.id.readAloudSwitch).apply {
            val text = TextSettings(this@EnginehostSettingsActivity)
            isChecked = text.readAloud
            setOnCheckedChangeListener { _, checked ->
                text.readAloud = checked
                // Voices set up for the first time: the one moment the ratings are asked about.
                if (checked) stats.askOnce { refreshStats() }
            }
        }
        findViewById<SwitchCompat>(R.id.translateSwitch).apply {
            val text = TextSettings(this@EnginehostSettingsActivity)
            // A stale "on" without a complete translator shows, and counts, as off.
            isChecked = text.translating
            var reverting = false
            setOnCheckedChangeListener { _, checked ->
                if (reverting) return@setOnCheckedChangeListener
                if (!checked || text.translatorReady) {
                    text.translate = checked
                } else {
                    // Not set up yet: stay off until a complete setup is saved.
                    reverting = true
                    isChecked = false
                    reverting = false
                    showTranslatorSheet(enableOnSave = true)
                }
            }
        }
        findViewById<View>(R.id.translatorRow).setOnClickListener { showTranslatorSheet() }
        showTranslatorValue()
        findViewById<View>(R.id.voicesRow).setOnClickListener { voices.choose() }
        findViewById<View>(R.id.characterVoicesRow).setOnClickListener { voices.characters() }
        showVoicesValue()
    }

    /** Rating the voice and translation models, and whether the ratings are shared. */
    private fun wireRatingRows() {
        findViewById<View>(R.id.rateModelsRow).setOnClickListener { stats.rate() }
        findViewById<SwitchCompat>(R.id.shareRatingsSwitch).setOnCheckedChangeListener { _, checked ->
            if (showingStats) return@setOnCheckedChangeListener
            SharedStats.setConsent(this, if (checked) SharedStats.Consent.SHARED else SharedStats.Consent.DECLINED)
            refreshStats()
        }
        findViewById<View>(R.id.sharedLogRow).setOnClickListener { stats.showLog() }
    }

    /** The app itself: its version and update, droidtop, appearance, launch access and the GitHub token. */
    private fun wireAppRows() {
        findViewById<TextView>(R.id.appVersionValue).text = getString(
            R.string.app_version_line,
            packageManager.getPackageInfo(packageName, 0).versionName,
            AppUpdate.installedVersionCode(this),
        )
        findViewById<View>(R.id.appVersionRow).setOnClickListener { checkAppUpdate() }
        findViewById<SwitchCompat>(R.id.droidtopSuggestSwitch).apply {
            isChecked = DroidtopOffer.enabled(this@EnginehostSettingsActivity)
            setOnCheckedChangeListener { _, checked ->
                DroidtopOffer.setEnabled(this@EnginehostSettingsActivity, checked)
                showDroidtop()
            }
        }
        // Which droidtop-platforms commit the bundled engine registry is, so a
        // classification argument between the two apps can be settled by reading
        // the two snapshots rather than guessing. Only for whoever asks: holding
        // the row down (mytop-project/tracker#35). Bug reports carry it too.
        findViewById<View>(R.id.appVersionRow).setOnLongClickListener {
            Sheet(this)
                .title(R.string.build_details_title)
                .message(
                    getString(
                        R.string.build_details_message,
                        PlatformSnapshot.shortCommit(this) ?: getString(R.string.platform_snapshot_unrecorded),
                    ),
                )
                .choice(R.string.ok) {}
                .show()
            true
        }
        findViewById<View>(R.id.appearanceRow).setOnClickListener { chooseAccent() }
        findViewById<View>(R.id.launchAccessRow).setOnClickListener {
            startActivity(Intent(this, CallerAccessSettingsActivity::class.java))
        }
        findViewById<View>(R.id.githubTokenRow).setOnClickListener { showTokenSheet() }
    }

    override fun onResume() {
        super.onResume()
        visibleSettings = this
        showPendingMoveError()
        refresh()
        showDroidtop()
        checks.attach(appUpdateObserver)
        endHandOver?.invoke()
    }

    override fun onPause() {
        if (visibleSettings === this) visibleSettings = null
        checks.detach(appUpdateObserver)
        dismissMoveProgress()
        moveErrorSheet?.dismiss()
        moveErrorSheet = null
        super.onPause()
    }

    /** About's droidtop row: Get or Open droidtop, or gone while "Suggest droidtop" is off. */
    private fun showDroidtop() {
        val row = findViewById<View>(R.id.droidtopRow)
        Async.load(this, work = { DroidtopOffer.offer(applicationContext) }) { offer ->
            row.visibility = if (offer == DroidtopOffer.Offer.NONE) View.GONE else View.VISIBLE
            findViewById<TextView>(R.id.droidtopAction).text = DroidtopOffer.label(this, offer)
            row.setOnClickListener { DroidtopOffer.act(this, offer) }
        }
    }

    /** What the Appearance row says the accent is. */
    private fun showAccent() {
        val chosen = when (Accent.choice(this)) {
            Accent.Choice.ENGINEHOST -> getString(R.string.appearance_enginehost)
            Accent.Choice.DEVICE -> getString(R.string.appearance_device)
            Accent.Choice.PICKED -> getString(R.string.appearance_picked)
        }
        findViewById<TextView>(R.id.appearanceValue).text =
            if (Accent.sessionAccent != null) getString(R.string.appearance_session, chosen) else chosen
    }

    /** Settings > Appearance: Enginehost's blue, the device's colour, or a hue of the person's own. */
    private fun chooseAccent() {
        val current = Accent.choice(this)
        Sheet(this).title(R.string.appearance_accent).apply {
            choice(getString(R.string.appearance_enginehost), current = current == Accent.Choice.ENGINEHOST) {
                Accent.set(this@EnginehostSettingsActivity, Accent.Choice.ENGINEHOST)
                recreate()
            }
            if (Accent.deviceColourAvailable()) {
                choice(getString(R.string.appearance_device), getString(R.string.appearance_device_detail), current = current == Accent.Choice.DEVICE) {
                    Accent.set(this@EnginehostSettingsActivity, Accent.Choice.DEVICE)
                    recreate()
                }
            }
            choice(getString(R.string.appearance_picked), getString(R.string.appearance_picked_detail), current = current == Accent.Choice.PICKED) {
                pickHue()
            }
        }.show()
    }

    /**
     * A hue slider with the colour it comes out as beside it, already through the contrast
     * guard, so what the person sees is what the app will use. The pad moves it with left
     * and right.
     */
    private fun pickHue() {
        val size = resources.getDimensionPixelSize(R.dimen.eh_touch_target)
        val swatch = View(this)
        val slider = android.widget.SeekBar(this).apply {
            max = 359
            progress = Accent.pickedHue(this@EnginehostSettingsActivity).toInt()
            keyProgressIncrement = 5
            // Made in code, so it is painted here as the inflater paints a layout's bars.
            val accent = android.content.res.ColorStateList.valueOf(AccentViewInflater.colour(this@EnginehostSettingsActivity, R.color.eh_accent))
            progressTintList = accent
            thumbTintList = accent
        }
        fun preview(hue: Int) = swatch.setBackgroundColor(Accent.pickedPreview(this, hue.toFloat()))
        preview(slider.progress)
        slider.setOnSeekBarChangeListener(object : android.widget.SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(bar: android.widget.SeekBar, value: Int, fromUser: Boolean) = preview(value)
            override fun onStartTrackingTouch(bar: android.widget.SeekBar) = Unit
            override fun onStopTrackingTouch(bar: android.widget.SeekBar) = Unit
        })
        val content = android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.HORIZONTAL
            gravity = android.view.Gravity.CENTER_VERTICAL
            addView(swatch, android.widget.LinearLayout.LayoutParams(size, size))
            addView(slider, android.widget.LinearLayout.LayoutParams(0, size, 1f))
        }
        Sheet(this).title(R.string.appearance_pick_title).content(content).apply {
            choice(getString(R.string.appearance_use)) {
                Accent.set(this@EnginehostSettingsActivity, Accent.Choice.PICKED, slider.progress.toFloat())
                recreate()
            }
        }.show()
    }

    /** A short list of actions for one row. */
    private fun choose(title: CharSequence, actions: List<Pair<String, () -> Unit>>) {
        Sheet(this).title(title).apply { actions.forEach { (label, pick) -> choice(label, pick = pick) } }.show()
    }

    private fun choose(title: Int, actions: List<Pair<String, () -> Unit>>) = choose(getString(title), actions)

    private fun checkAppUpdate() {
        // One check at a time, and none while an install is with the system.
        if (sessionEnd != null || endHandOver != null) return
        if (!checks.begin()) return
        // "Check now" is the whole pass -- plugins, detection rules and the
        // app -- so the home screen's notice is current afterwards too. The
        // pass reads the newest build first and says it here. It holds the
        // application and the retained model, never this screen, so rotating
        // mid-check loses nothing; the answer lands once, on the main thread.
        val app = applicationContext
        val model = checks
        PluginUpdateCheck(app).run(onApp = { result -> Async.onMain(app) { model.complete(result) } }) { }
    }

    /** The About row's status while a check is pending or ended without a newer build; null when the last attempt time is the status. */
    private fun appUpdateStatus(): Int? = when (val state = checks.state) {
        CheckStatus.Checking -> R.string.app_update_checking
        is CheckStatus.Completed -> state.result.fold(
            onSuccess = { info -> if (info.versionCode > AppUpdate.installedVersionCode(this)) null else R.string.app_update_none },
            onFailure = { R.string.app_update_check_failed },
        )
        CheckStatus.Idle -> null
    }

    /** Draws the check's state into the About row and the Install button; only the resumed screen is attached. */
    private fun renderAppUpdate(state: CheckStatus<AppUpdate.Info>) {
        findViewById<View>(R.id.appVersionRow).isEnabled =
            state !is CheckStatus.Checking && sessionEnd == null && endHandOver == null
        refreshLastChecked()
        val button = findViewById<Button>(R.id.installAppUpdateButton)
        val info = when (state) {
            is CheckStatus.Completed -> state.result.getOrNull()
            else -> null
        }?.takeIf { it.versionCode > AppUpdate.installedVersionCode(this) }
        when {
            info != null -> {
                button.visibility = View.VISIBLE
                button.isEnabled = sessionEnd == null
                button.text = getString(R.string.app_update_install, info.versionName)
                button.setOnClickListener { startAppInstall(info) }
            }
            state == CheckStatus.Idle && sessionEnd != null -> Unit
            else -> button.visibility = View.GONE
        }
    }

    /** Set while an install session is handed over; the installer's failure ends it ([AppUpdate.sessionEnded]). */
    private var sessionEnd: ((String) -> Unit)? = null

    private fun startAppInstall(info: AppUpdate.Info) {
        if (sessionEnd != null || checks.state is CheckStatus.Checking) return
        val installButton = findViewById<Button>(R.id.installAppUpdateButton)
        installButton.isEnabled = false
        val ended: (String) -> Unit = { message ->
            endAppInstall(info)
            Toast.makeText(this, message, Toast.LENGTH_LONG).show()
        }
        sessionEnd = ended
        // The candidate is in use: rotation must not offer Install again for this download.
        checks.clear()
        AppUpdate.addSessionEndListener(ended)
        AppUpdate.downloadAndInstall(
            this,
            info,
            onStatus = { status -> installButton.text = status },
            onError = ended,
            onHandedOver = {
                endHandOver = {
                    endAppInstall(info)
                    Toast.makeText(this, R.string.app_update_not_installed, Toast.LENGTH_LONG).show()
                }
                // With no installer screen in front of this one the
                // system answered without asking; give it a minute.
                installButton.postDelayed({
                    if (hasWindowFocus()) endHandOver?.invoke()
                }, HAND_OVER_TIMEOUT_MS)
            },
        )
    }

    /** The install did not happen: the button offers it again. */
    private fun endAppInstall(info: AppUpdate.Info) {
        sessionEnd?.let(AppUpdate::removeSessionEndListener)
        sessionEnd = null
        endHandOver = null
        checks.restore(info)
    }

    override fun onDestroy() {
        sessionEnd?.let(AppUpdate::removeSessionEndListener)
        super.onDestroy()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString(STATE_ENGINE_FOLDER_TARGET, engineFolderTarget)
        outState.putString("settings-section", sections.selected)
        outState.putBoolean("settings-detail", sections.detailOpen)
    }

    @Deprecated("Uses the platform folder picker result API available at the app's minimum SDK")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        val engineTarget = if (requestCode == REQUEST_ENGINE_FOLDER) {
            engineFolderTarget.also { engineFolderTarget = null }
        } else null
        if (resultCode != RESULT_OK) return
        val uri = data?.data ?: return
        // A voice archive is read once, now: it keeps no grant on the person's file.
        if (requestCode == VoiceSheets.REQUEST_VOICE_FILE) return voices.supplied(uri)
        val flags = data.flags and (Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
        runCatching { contentResolver.takePersistableUriPermission(uri, flags) }
        when {
            requestCode == REQUEST_FOLDER -> {
                val folder = StorageFolder.absolutePath(uri)
                if (folder == null) {
                    Toast.makeText(this, R.string.choose_shared_storage_folder, Toast.LENGTH_LONG).show()
                } else {
                    changeRoot(folder)
                }
            }
            requestCode == REQUEST_BROWSER_START -> runCatching { browserStartStore.select(uri) }
                .onSuccess { refresh() }
                .onFailure { Toast.makeText(this, ErrorText.of(this, it, R.string.folder_unusable_choice), Toast.LENGTH_LONG).show() }
            requestCode == REQUEST_ENGINE_FOLDER -> {
                val engine = engineTarget ?: return
                if (saveMoveInProgress()) return
                val folder = StorageFolder.absolutePath(uri)
                if (folder == null) {
                    Toast.makeText(this, R.string.choose_shared_storage_folder, Toast.LENGTH_LONG).show()
                } else {
                    runCatching { store.selectRootFor(engine, folder) }
                        .onSuccess { refresh() }
                        .onFailure { Toast.makeText(this, ErrorText.of(this, it, R.string.folder_unusable_choice), Toast.LENGTH_LONG).show() }
                }
            }
        }
    }

    private var movePrompt: android.app.Dialog? = null

    private fun saveMoveInProgress(): Boolean {
        if (!migrating.get()) return false
        Toast.makeText(this, R.string.migration_running, Toast.LENGTH_LONG).show()
        return true
    }

    private fun changeRoot(newRoot: File) {
        if (saveMoveInProgress()) return
        val oldRoot = store.root()
        val sources = saveTrees(oldRoot).filter { it.isDirectory && it.list()?.isEmpty() != true }
        runCatching { store.selectRoot(newRoot) }.onFailure {
            Toast.makeText(this, ErrorText.of(this, it, R.string.folder_unusable_choice), Toast.LENGTH_LONG).show()
        }.onSuccess {
            movePrompt?.dismiss()
            movePrompt = null
            refresh()
            if (sources.isEmpty()) return@onSuccess
            val moves = runCatching {
                val destinations = saveTrees(store.root()).associateBy { it.name }
                sources.mapNotNull { folder ->
                    val source = folder.canonicalFile
                    val destination = destinations.getValue(folder.name).canonicalFile
                    SaveMove(source, destination, folder.name).takeIf { source.isDirectory && source != destination }
                }
            }.getOrElse {
                Toast.makeText(this, ErrorText.of(this, it, R.string.folder_unusable_choice), Toast.LENGTH_LONG).show()
                return@onSuccess
            }
            if (moves.isNotEmpty()) {
                val paths = moves.joinToString("\n\n") { (source, destination) ->
                    getString(R.string.move_save_paths, source.absolutePath, destination.absolutePath)
                }
                var prompt: android.app.Dialog? = null
                prompt = Sheet(this)
                    .title(R.string.move_saves_title)
                    .message(getString(R.string.move_saves_message, paths))
                    .choice(R.string.migrate) { migrate(oldRoot, moves) }
                    .choice(R.string.leave_saves_in_place) {}
                    .onDismiss { if (movePrompt === prompt) movePrompt = null }
                    .show()
                movePrompt = prompt
            }
        }
    }

    private data class SaveMove(val source: File, val destination: File, val folderName: String)

    private fun saveTrees(root: File) = listOf(File(root, "saves"), SaveLocationStore.syncedRootIn(root))

    private fun migrateLegacySaves() {
        if (saveMoveInProgress()) return
        runCatching {
            val source = store.legacyRoot().canonicalFile
            SaveMove(source, store.saveRoot().canonicalFile, "saves")
        }.onSuccess { move ->
            migrate(move.source, listOf(move))
        }.onFailure { error ->
            Toast.makeText(this, ErrorText.of(this, error, R.string.folder_unusable_choice), Toast.LENGTH_LONG).show()
        }
    }

    /**
     * Moves the confirmed save folders to the new root on a worker: it copies
     * and verifies the whole tree, which on the main thread froze the
     * screen for as long as that took (review, 2026-10-16). A sheet counts
     * the files; closing it leaves the move running, and its result comes
     * as a message either way.
     */
    private fun migrate(oldRoot: File, moves: List<SaveMove>) {
        if (!migrating.compareAndSet(false, true)) return
        moveProgressCount = 0
        refreshSaveFolderValue()
        showMoveProgress()
        Async.load(applicationContext, work = {
            runCatching {
                val currentDestinations = saveTrees(store.root()).associate { it.name to it.canonicalFile }
                check(moves.all { it.destination == currentDestinations[it.folderName] }) {
                    getString(R.string.migration_destination_changed)
                }
                val sourcePaths = moves.map { (source, _) ->
                    check(source.canonicalFile == source) { getString(R.string.migration_source_changed) }
                    source.toPath()
                }
                val destinationPaths = currentDestinations.values.map { it.toPath() }
                for (paths in listOf(sourcePaths, destinationPaths)) {
                    check(paths.indices.none { i ->
                        paths.take(i).any { other -> paths[i].startsWith(other) || other.startsWith(paths[i]) }
                    }) { getString(R.string.migration_folder_overlap) }
                }
                check(destinationPaths.none { to -> sourcePaths.any { from -> to.startsWith(from) || from.startsWith(to) } }) {
                    getString(R.string.migration_folder_overlap)
                }
                val overlapsEngineFolder = store.overrides().values.any { root ->
                    saveTrees(root).any { folder ->
                        val enginePath = folder.canonicalFile.toPath()
                        sourcePaths.any { enginePath.startsWith(it) || it.startsWith(enginePath) }
                    }
                }
                check(!overlapsEngineFolder) { getString(R.string.migration_engine_folder_overlap) }
                var checked = 0
                moves.map { (source, destination) ->
                    val result = runCatching {
                        store.migrate(source, destination) {
                            val done = checked++
                            if (done == 1 || (done > 0 && done % PROGRESS_EVERY == 0)) {
                                Async.onMain(applicationContext) {
                                    moveProgressCount = done
                                    visibleSettings?.updateMoveProgress()
                                }
                            }
                        }
                    }
                    source to result
                }
            }
        }) { result ->
            migrating.set(false)
            visibleSettings?.dismissMoveProgress()
            visibleSettings?.refreshSaveFolderValue()
            val reports = result.getOrNull()
            val message = if (reports == null) {
                getString(R.string.migration_failed, ErrorText.of(this, result.exceptionOrNull()!!, R.string.folder_unusable_choice))
            } else {
                reports.joinToString("\n\n") { (source, outcome) ->
                    val summary = outcome.fold(
                        { getString(R.string.migration_result, it.copied, it.alreadyPresent, it.conflicts, it.failures) },
                        { getString(R.string.migration_failed, ErrorText.of(this, it, R.string.folder_unusable_choice)) },
                    )
                    if (reports.size == 1) summary else "$source\n$summary"
                }
            }
            if (reports == null || reports.any { (_, outcome) ->
                    outcome.getOrNull()?.let { it.conflicts > 0 || it.failures > 0 } ?: true
                }
            ) {
                pendingMoveError = MoveError(message, moves.singleOrNull()?.source?.absolutePath ?: oldRoot.absolutePath)
                visibleSettings?.showPendingMoveError()
            } else {
                val completed = reports.sumOf { (_, outcome) ->
                    outcome.getOrThrow().let { it.copied + it.alreadyPresent }
                }
                val summary = resources.getQuantityString(R.plurals.migration_success, completed, completed)
                Toast.makeText(applicationContext, summary, Toast.LENGTH_LONG).show()
            }
        }
    }

    private var moveProgressSheet: android.app.Dialog? = null
    private var moveProgressText: TextView? = null

    private fun showMoveProgress() {
        if (!migrating.get() || moveProgressSheet?.isShowing == true) return
        val count = layoutInflater.inflate(R.layout.item_hint, null) as TextView
        count.accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        moveProgressText = count
        val done = moveProgressCount
        count.text = resources.getQuantityString(R.plurals.migration_progress, done, done)
        moveProgressSheet = Sheet(this).title(R.string.moving_saves_title)
            .content(count)
            .choice(R.string.close) {}
            .show()
    }

    private fun updateMoveProgress() {
        if (moveProgressSheet?.isShowing != true) return
        val count = moveProgressCount
        moveProgressText?.text = resources.getQuantityString(R.plurals.migration_progress, count, count)
    }

    private fun dismissMoveProgress() {
        moveProgressSheet?.dismiss()
        moveProgressSheet = null
        moveProgressText = null
    }

    private data class MoveError(val message: String, val sourcePath: String)

    private var moveErrorSheet: android.app.Dialog? = null

    private fun showPendingMoveError() {
        if (!Async.alive(this) || moveErrorSheet?.isShowing == true) return
        val error = pendingMoveError ?: return
        val acknowledge: () -> Unit = {
            if (pendingMoveError === error) pendingMoveError = null
        }
        moveErrorSheet = Sheet(this).title(R.string.save_move_result_title)
            .message(error.message + "\n\n" + getString(R.string.migration_remaining, error.sourcePath))
            .choice(R.string.ok, pick = acknowledge)
            .choice(R.string.copy_save_folder_path) {
                val copied = runCatching {
                    val clipboard = requireNotNull(getSystemService(ClipboardManager::class.java))
                    clipboard.setPrimaryClip(ClipData.newPlainText(getString(R.string.settings_save_folder), error.sourcePath))
                }
                if (copied.isSuccess) {
                    if (android.os.Build.VERSION.SDK_INT < 33) {
                        Toast.makeText(this, R.string.save_folder_path_copied, Toast.LENGTH_SHORT).show()
                    }
                    acknowledge()
                } else {
                    Toast.makeText(this, R.string.save_folder_path_copy_failed, Toast.LENGTH_LONG).show()
                    showPendingMoveError()
                }
            }
            .onCancel(acknowledge)
            .show()
    }

    private fun refreshSaveFolderValue() {
        location.text = if (migrating.get()) getString(R.string.migration_open_progress) else store.root().path
    }

    private fun refresh() {
        showAccent()
        refreshStats()
        val tokenValue = findViewById<TextView>(R.id.githubTokenValue)
        tokenValue.text = if (tokenStore.hasToken) getString(R.string.github_token_masked, tokenStore.masked()) else getString(R.string.github_token_hint)
        refreshSaveFolderValue()
        val tree = browserStartStore.treeUri()
        browserStartLocation.text = if (tree == null) {
            getString(R.string.android_default)
        } else {
            StorageFolder.absolutePath(tree)?.path ?: tree.toString()
        }
        findViewById<TextView>(R.id.updateFrequencyValue).text =
            resources.getStringArray(R.array.update_frequency_entries)[updateCheck.frequency.ordinal]
        findViewById<TextView>(R.id.pluginStreamValue).text =
            resources.getStringArray(R.array.plugin_stream_entries)[updateCheck.stream.ordinal]
        refreshEngineRows()
        refreshLastChecked()
        val decisions = CallerAccessStore(this).all()
        findViewById<TextView>(R.id.launchAccessValue).text = resources.getQuantityString(
            R.plurals.launch_access_summary, decisions.size, decisions.size,
        )
    }

    /** Bumped per refresh so an engine list read for an older one is dropped. */
    private var engineRowsGeneration = 0

    /**
     * One row per engine family that can actually run something here: the
     * installed plugins decide the list, so a person never sees a folder
     * setting for an engine they do not have. A family that lost its last
     * plugin but still has an override keeps its row until the override is
     * cleared, so the setting can always be undone. The installed engines are
     * read off the main thread, where every bundle's manifest is parsed.
     */
    private fun refreshEngineRows() {
        val generation = ++engineRowsGeneration
        Async.load(this, work = {
            runCatching { PluginRegistry.discover(this).map { it.info.engine } }.getOrDefault(emptyList())
        }) { installed ->
            if (generation == engineRowsGeneration) showEngineRows(installed)
        }
    }

    /**
     * One row for every engine's save folder (mytop-project/tracker#620, E9). Fifteen rows that each said
     * "Shared folder" buried the one setting most people change, so the row names only the engines
     * that save somewhere else, and its sheet lists every engine.
     */
    private fun showEngineRows(installed: List<String>) {
        engines = (installed + store.overrides().keys).distinct().sortedBy { EngineNames.family(it) }
        if (engines.isEmpty()) {
            engineSaveRows.removeAllViews()
        } else {
            val row = engineSaveRows.getChildAt(0) ?: LayoutInflater.from(this)
                .inflate(R.layout.item_engine_save, engineSaveRows, false).also {
                    it.findViewById<TextView>(R.id.engineName).setText(R.string.engine_save_elsewhere)
                    it.setOnClickListener { showEngineSheet() }
                    sections.applyDetailFocus(it)
                    engineSaveRows.addView(it)
                }
            val elsewhere = engines.filter { store.overrideFor(it) != null }.map { EngineNames.family(it) }
            row.findViewById<TextView>(R.id.engineSavePath).text =
                if (elsewhere.isEmpty()) getString(R.string.engine_save_elsewhere_none) else elsewhere.joinToString(", ")
        }
        findViewById<TextView>(R.id.engineSaveEmpty).visibility = if (engines.isEmpty()) View.VISIBLE else View.GONE
    }

    private fun showEngineSheet() {
        if (saveMoveInProgress()) return
        val sheet = Sheet(this).title(R.string.engine_save_elsewhere).message(R.string.engine_save_elsewhere_message)
        engines.forEach { engine ->
            val override = store.overrideFor(engine)
            sheet.choice(EngineNames.family(engine), override?.path ?: getString(R.string.engine_save_uses_shared)) {
                val actions = mutableListOf<Pair<String, () -> Unit>>(
                    getString(R.string.choose_folder) to pick@{
                        if (saveMoveInProgress()) return@pick
                        engineFolderTarget = engine
                        startActivityForResult(StorageFolder.pickerIntent(), REQUEST_ENGINE_FOLDER)
                    },
                )
                if (override != null) {
                    actions += getString(R.string.use_shared_save_folder) to clear@{
                        if (saveMoveInProgress()) return@clear
                        store.clearOverride(engine)
                        refresh()
                    }
                }
                choose(EngineNames.family(engine), actions)
            }
        }
        sheet.show()
    }

    private fun refreshLastChecked() {
        val last = updateCheck.lastAttempt
        appUpdateStatus()?.let { status ->
            findViewById<TextView>(R.id.lastCheckedValue).setText(status)
            return
        }
        findViewById<TextView>(R.id.lastCheckedValue).text = if (last == null) {
            getString(R.string.updates_never_checked)
        } else {
            getString(
                R.string.updates_last_checked,
                DateUtils.getRelativeDateTimeString(this, last, DateUtils.MINUTE_IN_MILLIS, DateUtils.WEEK_IN_MILLIS, 0),
            )
        }
    }

    /**
     * What the Translator row says: the service and language, or that none is chosen; and, once the
     * ratings are on and enough people rated the model, how they rated it (docs/stats-schema.md).
     */
    private fun showTranslatorValue() {
        val text = TextSettings(this)
        val endpoint = text.translatorEndpoint
        val value = findViewById<TextView>(R.id.translatorValue)
        val ready = text.translatorReady
        val plain = when {
            endpoint.isBlank() -> getString(R.string.translator_none)
            !ready -> getString(R.string.translator_incomplete)
            else -> getString(R.string.translator_value, runCatching { java.net.URI(endpoint).host }.getOrNull() ?: endpoint, text.translateInto)
        }
        value.text = plain
        if (!ready || !SharedStats.enabled()) return
        val model = text.translatorModel
        val backend = StatsReport.backendOf(endpoint)
        Async.load(this, work = {
            SharedStats.refreshAggregate(applicationContext)
            SharedStats.aggregate(applicationContext).lookup(StatsReport.Kind.TRANSLATION, model, backend)
        }) { entry ->
            if (entry == null) return@load
            var shown = getString(R.string.translator_rated, plain, String.format(java.util.Locale.getDefault(), "%.1f", entry.average), entry.count)
            entry.popularFor?.let { shown = getString(R.string.translator_popular, shown, getString(purposeName(it))) }
            value.text = shown
        }
    }

    private fun purposeName(purpose: StatsReport.Purpose): Int = when (purpose) {
        StatsReport.Purpose.VISUAL_NOVELS -> R.string.purpose_visual_novels
        StatsReport.Purpose.RPG_TEXT -> R.string.purpose_rpg_text
        StatsReport.Purpose.ACCESSIBILITY -> R.string.purpose_accessibility
        StatsReport.Purpose.LANGUAGE_LEARNING -> R.string.purpose_language_learning
        StatsReport.Purpose.OTHER -> R.string.purpose_other
    }

    private val stats by lazy { StatsSheets(this) }

    private val voices by lazy { VoiceSheets(this) { showVoicesValue() } }

    /** What the Voices row says, read off the main thread; Character voices shows once a model reads. */
    private fun showVoicesValue() {
        val model = TextSettings(this).voiceModel
        findViewById<View>(R.id.characterVoicesRow).visibility = if (model.isEmpty()) View.GONE else View.VISIBLE
        Async.load(this, work = { voices.describe() }) { described ->
            findViewById<TextView>(R.id.voicesValue).text = described
        }
    }

    /** Set while [refreshStats] moves the switch, so the move is not taken for the person's. */
    private var showingStats = false

    /**
     * The ratings' rows ([SharedStats]): hidden while the system is off, as it ships; Privacy shows the
     * choice and what was shared, and rating is offered once the person chose to share.
     */
    private fun refreshStats() {
        val enabled = SharedStats.enabled()
        val consent = SharedStats.consent(this)
        findViewById<View>(R.id.privacySection).visibility = if (enabled) View.VISIBLE else View.GONE
        sections.setPrivacyAvailable(enabled)
        findViewById<View>(R.id.rateModelsRow).visibility =
            if (enabled && consent == SharedStats.Consent.SHARED) View.VISIBLE else View.GONE
        showingStats = true
        findViewById<SwitchCompat>(R.id.shareRatingsSwitch).isChecked = consent == SharedStats.Consent.SHARED
        showingStats = false
        // A report the network refused before gets its next try.
        if (enabled && consent == SharedStats.Consent.SHARED) Async.run { SharedStats.deliver(applicationContext) }
    }

    /**
     * The translation service, with the person's own account (docs/text-services.md, "Translating"):
     * an OpenAI-compatible endpoint, its model, the language to translate into, and the key if the
     * service needs one. The key is kept in the Keystore and never shown again whole.
     */
    private fun showTranslatorSheet(enableOnSave: Boolean = false) {
        val text = TextSettings(this)
        val wasOn = text.translating
        fun field(hint: Int, value: String, secret: Boolean = false) = android.widget.EditText(this).apply {
            setHint(hint)
            setSingleLine()
            setText(value)
            if (secret) {
                inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD
                // This is a provider API key, not an account password.
                importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO
            }
        }
        val endpoint = field(R.string.translator_endpoint_hint, text.translatorEndpoint)
        val model = field(R.string.translator_model_hint, text.translatorModel)
        val into = field(R.string.translator_into_hint, text.translateInto)
        val key = field(if (text.translatorKey.isSet) R.string.translator_key_kept else R.string.translator_key_hint, "", secret = true)
        val form = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            listOf(endpoint, model, into, key).forEach { addView(it) }
        }
        Sheet(this).title(R.string.translator_row).message(R.string.translator_message).content(form).apply {
            choice(getString(R.string.translator_save)) {
                if (TranslationRequest.chatUrl(endpoint.text.toString()) == null) {
                    Toast.makeText(this@EnginehostSettingsActivity, R.string.translator_endpoint_invalid, Toast.LENGTH_LONG).show()
                    return@choice
                }
                if (model.text.toString().isBlank() || into.text.toString().isBlank()) {
                    Toast.makeText(this@EnginehostSettingsActivity, R.string.translator_fields_invalid, Toast.LENGTH_LONG).show()
                    return@choice
                }
                text.saveTranslator(endpoint.text.toString(), model.text.toString(), into.text.toString(), enableOnSave || wasOn)
                findViewById<SwitchCompat>(R.id.translateSwitch).isChecked = text.translating
                key.text.toString().trim().takeIf { it.isNotEmpty() }?.let(text.translatorKey::set)
                showTranslatorValue()
                // A translator set up: the one moment the ratings are asked about.
                stats.askOnce { refreshStats() }
            }
            if (text.translatorKey.isSet) {
                choice(getString(R.string.translator_key_remove)) {
                    text.translatorKey.remove()
                    showTranslatorValue()
                }
            }
        }.show()
    }

    private fun showTokenSheet() {
        val actions = mutableListOf<Pair<String, () -> Unit>>()
        if (tokenStore.hasToken) {
            actions += getString(R.string.github_token_edit) to { editToken() }
            actions += getString(R.string.github_token_test) to { testToken() }
            actions += getString(R.string.github_token_remove) to {
                tokenStore.remove()
                refresh()
            }
        } else {
            actions += getString(R.string.github_token_set) to { editToken() }
        }
        choose(R.string.github_token_row, actions)
    }

    private fun editToken() {
        val input = android.widget.EditText(this).apply {
            hint = getString(R.string.github_token_paste_hint)
            inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
        }
        Sheet(this).title(R.string.github_token_row).content(input).apply {
            choice(getString(android.R.string.ok)) {
                val text = input.text.toString().trim()
                if (text.isNotEmpty()) {
                    tokenStore.set(text)
                    refresh()
                }
            }
        }.show()
    }

    private fun testToken() {
        tokenStore.get() ?: return
        Async.load(this, work = {
            // A success is any 2xx; GitHub's 401 for a bad token is an exception, which is the failure.
            runCatching { GithubClients.withToken(this).get("https://api.github.com/user") != null }.getOrDefault(false)
        }) { result ->
            Toast.makeText(
                this,
                if (result) getString(R.string.github_token_test_ok, "user") else getString(R.string.github_token_test_fail),
                Toast.LENGTH_LONG,
            ).show()
        }
    }

    companion object {
        /** Opened from Home's app update notice: check for the update at once. */
        const val EXTRA_APP_UPDATE = "dev.enginehost.settings.APP_UPDATE"
        private const val REQUEST_FOLDER = 30
        private const val REQUEST_BROWSER_START = 31
        private const val REQUEST_ENGINE_FOLDER = 100
        private const val STATE_ENGINE_FOLDER_TARGET = "engineFolderTarget"
        /** How long an app update may sit with the installer, this screen in front, before the button comes back. */
        private const val HAND_OVER_TIMEOUT_MS = 60_000L

        /** How many saved files between two updates of the move's count. */
        private const val PROGRESS_EVERY = 25
        private val migrating = java.util.concurrent.atomic.AtomicBoolean(false)

        // Main-thread state. The activity reference is held only while Settings is resumed.
        private var visibleSettings: EnginehostSettingsActivity? = null
        private var pendingMoveError: MoveError? = null
        private var moveProgressCount = 0
    }
}
