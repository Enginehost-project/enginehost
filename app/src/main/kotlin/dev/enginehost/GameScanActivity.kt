package dev.enginehost

import android.content.Intent
import android.os.Bundle
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.GridView
import android.widget.TextView
import android.widget.Toast
import dev.droidtop.shared.launchcontract.EnginehostIntents
import java.io.File

/**
 * Bulk library building: walk a chosen folder, find every game tree and
 * archive in it, and let the person filter what was found and add the
 * games they want. The results are the shared filterable list
 * ([LibraryBrowser]) over what [ScanController] stores, so a large library
 * is browsed, not scrolled through, and a rescan only revisits what changed.
 *
 * Exported as `dev.enginehost.SCAN` (optional "path" extra) so callers such
 * as droidtop can open a scan rooted at a folder they already know about.
 */
class GameScanActivity : EnginehostActivity() {
    /** The first result once there is one; otherwise the available scan control. */
    override fun primaryAction(): View? =
        findViewById<View>(R.id.gameGrid)?.takeIf { ::browser.isInitialized && browser.shownRows().isNotEmpty() }
            ?: findViewById<View>(R.id.retryLibraryLoad)?.takeIf { it.isShown && it.isEnabled }
            ?: findViewById<View>(R.id.clearLibrarySearchAndFilters)?.takeIf { it.isShown }
            ?: findViewById<View>(R.id.cancelScanButton)?.takeIf { it.isShown && it.isEnabled }
            ?: findViewById<View>(R.id.chooseScanFolderButton)?.takeIf { it.isShown && it.isEnabled }

    private lateinit var library: GameLibraryStore
    private lateinit var browser: LibraryBrowser
    private lateinit var chooseButton: Button
    private lateinit var rootLabel: TextView
    private lateinit var statusText: TextView
    private lateinit var progress: View
    private lateinit var cancelButton: Button
    private lateinit var addAllButton: Button

    private var root: String? = null
    private var restoreFolderError: CharSequence? = null
    private var lastPhase = ScanController.Phase.IDLE
    private var lastSettledScan: ScanController.State? = null
    private var addingGames = false
    private var recentlyAddedPaths = emptySet<String>()

    private val observer = ScanController.Observer { state -> onScanState(state) }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        title = getString(R.string.scan_title)
        library = GameLibraryStore(this)
        setContentView(R.layout.activity_game_scan)
        wireBackButton()
        chooseButton = findViewById(R.id.chooseScanFolderButton)
        rootLabel = findViewById(R.id.scanRoot)
        statusText = findViewById(R.id.scanStatus)
        progress = findViewById(R.id.scanProgress)
        cancelButton = findViewById(R.id.cancelScanButton)
        addAllButton = findViewById(R.id.addAllButton)
        val restoredRoot = savedInstanceState?.getString(STATE_SCAN_ROOT)
        browser = LibraryBrowser(
            activity = this,
            library = library,
            grid = findViewById<GridView>(R.id.gameGrid),
            searchField = findViewById<EditText>(R.id.gameSearch),
            filterButton = findViewById<Button>(R.id.gameFilterButton),
            summary = findViewById<TextView>(R.id.gameSummary),
            empty = findViewById<TextView>(R.id.gameEmpty),
            initial = LibraryFilter(scope = LibraryScope.UNDER_ROOT, sort = SortOrder.NAME, root = restoredRoot),
            emptyText = R.string.scan_empty,
            onReload = { if (::browser.isInitialized) updateAddAll() },
            rowMark = { row ->
                when {
                    row.kind == FindingKind.ARCHIVE -> 0
                    row.added || row.path in recentlyAddedPaths -> R.string.scan_added
                    else -> R.string.scan_add
                }
            },
            onLoaded = {
                if (recentlyAddedPaths.isNotEmpty()) {
                    recentlyAddedPaths = recentlyAddedPaths - browser.shownRows()
                        .asSequence()
                        .filter { it.added && it.path in recentlyAddedPaths }
                        .map { it.path }
                        .toSet()
                }
                updateAddAll()
                selectPrimaryAction()
                refreshHints()
            },
            onOpen = { row -> openRow(row) },
        )
        savedInstanceState?.let { browser.restoreState(it) }

        chooseButton.setOnClickListener { openFolderPickerWhenAllowed() }
        addAllButton.setOnClickListener { addShown() }

        val requested = intent.getStringExtra(EXTRA_PATH)?.takeIf(String::isNotBlank)?.let { File(it).absoluteFile }
        val activeRoot = ScanController.state.root
        when {
            requested != null && savedInstanceState == null -> scanRequested(requested)
            activeRoot != null -> showRoot(activeRoot)
            restoredRoot != null -> showRoot(restoredRoot)
            else -> Async.load(this, work = { library.lastScanRoot() }, failed = { error ->
                if (root == null) {
                    restoreFolderError = ErrorText.of(this, error, R.string.scan_restore_folder_failed)
                    statusText.text = restoreFolderError
                    statusText.visibility = View.VISIBLE
                }
            }) { last ->
                if (last != null && root == null) showRoot(last)
            }
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString(STATE_SCAN_ROOT, root)
        browser.saveState(outState)
    }

    override fun onResume() {
        super.onResume()
        ScanController.observe(observer)
    }

    /**
     * Only another app starts this screen with a folder (`dev.enginehost.SCAN`).
     * It scanned at once, whoever asked (review, 2026-10-16). Now the person's
     * decision for that caller as a `LAUNCH` caller applies here too: allowed
     * scans at once, blocked (by the person or the default blocklist) does
     * not, and otherwise the person is asked first, with the folder named.
     * droidtop is a caller like any other (owner, 2026-10-17).
     */
    private fun scanRequested(folder: File) {
        val caller = LaunchCaller.of(this)
        when (EffectiveAccess.forCaller(CallerAccessStore(this), packageManager, caller.storeKey)) {
            EffectiveAccess.Allow -> startScan(folder, full = false)
            is EffectiveAccess.Block -> Unit
            EffectiveAccess.Ask -> {
                val name = CallerLabels.of(this, caller.storeKey)
                Sheet(this)
                    .title(R.string.scan_request_title)
                    .message(getString(R.string.scan_request_message, name, folder.absolutePath))
                    .choice(R.string.not_now) {}
                    .choice(R.string.scan_request_scan) { startScan(folder, full = false) }
                    .show()
            }
        }
    }

    override fun onPause() {
        ScanController.unobserve(observer)
        super.onPause()
    }

    override fun onDestroy() {
        // The scan belongs to the process, not to this screen: it carries on, and the screen reattaches.
        if (::browser.isInitialized) browser.destroy()
        super.onDestroy()
    }

    override fun hints(): List<Hint> {
        // The base class draws the hint row while the content is being set, before the list exists.
        if (!::browser.isInitialized) return super.hints()
        return super.hints() +
            Hint("X", R.string.hint_filters) { browser.showFilters() } +
            // The scan menu has no button on the screen: the hint is its touch route, so it stays on a touch-first window.
            Hint("Y", R.string.hint_scan_menu, touchRoute = true) { showScanMenu() }
    }

    private fun showRoot(path: String) {
        if (restoreFolderError != null) {
            restoreFolderError = null
            statusText.visibility = View.GONE
        }
        root = path
        rootLabel.text = path
        rootLabel.visibility = View.VISIBLE
        browser.showRoot(path)
        updateAddAll()
    }

    private fun startScan(folder: File, full: Boolean) {
        if (ScanController.start(this, folder, full)) {
            showRoot(folder.path)
        } else {
            Toast.makeText(this, R.string.scan_already_running, Toast.LENGTH_SHORT).show()
        }
    }

    private fun openFolderPickerWhenAllowed() {
        if (StorageFolder.hasNativePathAccess()) {
            startActivityForResult(
                StorageFolder.pickerIntent(GameBrowserStartStore(this).initialUri()),
                REQUEST_SCAN_FOLDER,
            )
        } else {
            StorageFolder.requestNativePathAccess(this, REQUEST_NATIVE_FILES)
        }
    }

    @Deprecated("Uses the platform folder picker result API available at the app's minimum SDK")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQUEST_NATIVE_FILES) {
            if (StorageFolder.hasNativePathAccess()) openFolderPickerWhenAllowed()
            else Toast.makeText(this, R.string.needs_native_access, Toast.LENGTH_LONG).show()
            return
        }
        if (requestCode != REQUEST_SCAN_FOLDER || resultCode != RESULT_OK) return
        val uri = data?.data ?: return
        val folder = StorageFolder.absolutePath(uri)
        if (folder == null) {
            Toast.makeText(this, R.string.choose_shared_storage_folder, Toast.LENGTH_LONG).show()
            return
        }
        startScan(folder, full = false)
    }

    /** Everything the pad can do here that is not a row: the scan's own controls, all in one sheet. */
    private fun showScanMenu() {
        val sheet = Sheet(this).title(R.string.scan_menu_title)
        val state = ScanController.state
        if (state.stopping) {
            sheet.message(R.string.scan_stopping)
        } else if (state.phase != ScanController.Phase.IDLE) {
            sheet.choice(getString(R.string.scan_cancel), tone = Sheet.Tone.DANGER) {
                ScanController.stop(state.scanId)
            }
        } else {
            sheet.choice(getString(R.string.scan_menu_choose)) { openFolderPickerWhenAllowed() }
            root?.let { current ->
                val folder = File(current)
                sheet.choice(getString(R.string.scan_menu_rescan), getString(R.string.scan_menu_rescan_detail)) {
                    startScan(folder, full = false)
                }
                sheet.choice(getString(R.string.scan_menu_rescan_all), getString(R.string.scan_menu_rescan_all_detail)) {
                    startScan(folder, full = true)
                }
            }
        }
        val addable = addableRows()
        if (!addingGames && addable.isNotEmpty()) {
            val shownPaths = addable.map { it.path }.toSet()
            val shownRoot = root
            sheet.choice(getString(R.string.scan_add_shown, shownPaths.size)) {
                if (root == shownRoot) addShown(shownPaths)
            }
        }
        sheet.show()
    }

    private fun onScanState(state: ScanController.State) {
        val changedRoot = state.root != null && state.root != root
        if (changedRoot) state.root?.let(::showRoot)
        val running = state.phase != ScanController.Phase.IDLE
        chooseButton.isEnabled = !running
        cancelButton.visibility = if (running) View.VISIBLE else View.GONE
        cancelButton.isEnabled = !state.stopping
        cancelButton.setOnClickListener { ScanController.stop(state.scanId) }
        progress.visibility = if (running) View.VISIBLE else View.GONE
        val summary = state.summary
        val text = when {
            state.stopping -> getString(R.string.scan_stopping)
            state.rootUnavailable -> getString(R.string.scan_failed)
            state.scanFailed -> getString(R.string.scan_run_failed)
            state.measurementFailed -> getString(R.string.scan_measurement_failed)
            state.measurementStopped -> getString(R.string.scan_measurement_stopped, state.found, state.measured)
            state.phase == ScanController.Phase.SCANNING ->
                getString(R.string.scan_running, state.directoriesExamined, state.found)
            state.phase == ScanController.Phase.MEASURING -> getString(R.string.scan_measuring, state.measured)
            summary == null -> restoreFolderError
            summary.limitReached -> getString(R.string.scan_limit_reached, summary.directoriesExamined, summary.found)
            summary.stoppedEarly -> getString(R.string.scan_stopped, summary.directoriesExamined, summary.found)
            summary.directoriesExamined == 1 && summary.unreadable > 0 -> getString(R.string.scan_failed)
            summary.unreadable > 0 ->
                getString(R.string.scan_finished_skipped, summary.directoriesExamined, summary.found, summary.unreadable)
            summary.unchanged > 0 ->
                getString(R.string.scan_finished_unchanged, summary.directoriesExamined, summary.found, summary.unchanged)
            else -> getString(R.string.scan_finished, summary.directoriesExamined, summary.found)
        }
        statusText.visibility = if (text == null) View.GONE else View.VISIBLE
        if (statusText.text.toString() != text?.toString().orEmpty()) {
            // Announce phase changes and results without reading every progress count.
            statusText.accessibilityLiveRegion = if (!running || state.stopping || state.phase != lastPhase) {
                View.ACCESSIBILITY_LIVE_REGION_POLITE
            } else {
                View.ACCESSIBILITY_LIVE_REGION_NONE
            }
            statusText.text = text
        }
        // Results arrive as the scan goes; a settled phase gets one exact reload.
        if (running) {
            browser.reloadSoon()
        } else if (state.root != null && state !== lastSettledScan) {
            lastSettledScan = state
            if (!changedRoot) browser.reload()
        }
        if (state.phase != lastPhase && !window.decorView.isInTouchMode) selectPrimaryAction()
        lastPhase = state.phase
    }

    private fun addableRows(): List<GameRow> = browser.rowsForCurrentFilter().filter {
        it.kind == FindingKind.FOLDER && !it.added && it.path !in recentlyAddedPaths
    }

    private fun updateAddAll() {
        val addable = addableRows()
        addAllButton.visibility = if (addable.isEmpty()) View.GONE else View.VISIBLE
        addAllButton.isEnabled = !addingGames
        addAllButton.text = if (addingGames) getString(R.string.scan_adding_games)
        else getString(R.string.scan_add_shown, addable.size)
    }

    private fun addShown(shownPaths: Set<String>? = null) {
        val paths = addableRows().map { it.path }.filter { shownPaths == null || it in shownPaths }
        if (paths.isEmpty()) return
        addGames(paths, showConfirmation = true)
    }

    /** A row adds its game; one already added opens its own screen. An archive has nothing to add yet. */
    private fun openRow(row: GameRow) {
        when {
            row.kind == FindingKind.ARCHIVE -> Toast.makeText(this, R.string.archive_needs_unpack, Toast.LENGTH_LONG).show()
            row.added || row.path in recentlyAddedPaths -> startActivity(GameActivity.intent(this, File(row.path)))
            else -> addGames(listOf(row.path))
        }
    }

    private fun addGames(paths: List<String>, showConfirmation: Boolean = false) {
        if (addingGames) return
        addingGames = true
        updateAddAll()
        Async.load(this, work = {
            paths.filter { File(it).isDirectory }.also(library::addPaths)
        }, failed = { error ->
            addingGames = false
            updateAddAll()
            Toast.makeText(this, ErrorText.of(this, error, R.string.scan_add_failed), Toast.LENGTH_LONG).show()
        }) { added ->
            addingGames = false
            recentlyAddedPaths = recentlyAddedPaths + added
            updateAddAll()
            val skipped = paths.size - added.size
            val message = when {
                skipped > 0 && added.isNotEmpty() -> getString(R.string.scan_add_partial, added.size, skipped)
                skipped > 0 -> resources.getQuantityString(R.plurals.scan_add_unavailable, skipped, skipped)
                showConfirmation -> resources.getQuantityString(R.plurals.scan_added_count, added.size, added.size)
                else -> null
            }
            if (message != null) {
                Toast.makeText(this, message, if (skipped > 0) Toast.LENGTH_LONG else Toast.LENGTH_SHORT).show()
            }
            browser.reload()
        }
    }

    companion object {
        const val ACTION_SCAN = EnginehostIntents.ACTION_SCAN
        const val EXTRA_PATH = EnginehostIntents.EXTRA_PATH
        private const val REQUEST_SCAN_FOLDER = 40
        private const val STATE_SCAN_ROOT = "scan.root"
        private const val REQUEST_NATIVE_FILES = 41
    }
}
