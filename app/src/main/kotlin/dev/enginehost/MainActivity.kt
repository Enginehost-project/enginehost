package dev.enginehost

import android.content.Intent
import android.os.Bundle
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.GridView
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import java.io.File

/**
 * Home, the Library destination: every game played here and the one way to
 * add more. The other destinations are the tab bar along the top ([DestinationBar]).
 * The library is the shared filterable list
 * ([LibraryBrowser]); a game's card opens that game's own screen
 * ([GameActivity]), Y on a card plays it straight away, and X opens the
 * filters.
 */
class MainActivity : EnginehostActivity() {
    override val destination = Destination.LIBRARY

    /** The first game in the library; the first step while there is none. */
    override fun primaryAction(): View? =
        findViewById<View>(R.id.gameGrid)?.takeIf { ::browser.isInitialized && browser.shownRows().isNotEmpty() }
            ?: findViewById<View>(R.id.retryLibraryLoad)?.takeIf { it.isShown && it.isEnabled }
            ?: findViewById<View>(R.id.clearLibrarySearchAndFilters)?.takeIf { it.isShown }
            ?: findViewById<View>(R.id.emptyAddFolderButton)?.takeIf { it.isShown }
            ?: findViewById(R.id.addGamesButton)

    private lateinit var library: GameLibraryStore
    private lateinit var browser: LibraryBrowser
    private lateinit var grid: GridView
    private var emptyStateGeneration = 0
    private val favouriteWrites = mutableSetOf<String>()
    private var shortShelfKey: String? = null
    private var shelfRenderVersion = 0L
    private var observingDroidtopLibrary = false
    private val droidtopLibraryChanged: () -> Unit = {
        Async.onMain(this) {
            if (observingDroidtopLibrary) {
                browser.reload()
                refreshGamePane()
                classifyWaitingGames(syncDroidtop = false)
            }
        }
    }

    /** The game page in the pane beside the list, on a window wide enough for both; null on a narrow one. */
    private var page: GamePage? = null
    private var pageView: View? = null
    private var paneBack: OnBackPressedCallback? = null
    private var libraryFocusBeforePane: View? = null
    private var restoredPaneGame: String? = null
    private var paneGeneration = 0
    private var paneRefreshGeneration = 0

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        shortShelfKey = savedInstanceState?.getString("home.shortShelf")
        setContentView(R.layout.activity_main)
        library = GameLibraryStore(this)
        grid = findViewById(R.id.gameGrid)
        browser = LibraryBrowser(
            activity = this,
            library = library,
            grid = grid,
            searchField = findViewById<EditText>(R.id.gameSearch),
            filterButton = findViewById<Button>(R.id.gameFilterButton),
            summary = findViewById<TextView>(R.id.gameSummary),
            empty = findViewById<TextView>(R.id.gameEmpty),
            initial = LibraryFilter(sort = SortOrder.NAME),
            emptyText = R.string.games_empty,
            onLoaded = {
                showEmptyState()
                showShelves()
                if (grid.hasFocus() && !grid.isInTouchMode && browser.shownRows().isEmpty()) {
                    primaryAction()?.requestFocus()
                } else {
                    selectPrimaryAction()
                }
                refreshHints()
            },
            onOpen = { row -> withLibraryGame(row, ::openGame) },
        )
        grid.setOnItemLongClickListener { _, _, position, _ ->
            val game = browser.shownRows().getOrNull(position) ?: return@setOnItemLongClickListener false
            showFavouriteAction(game)
            true
        }
        savedInstanceState?.let { browser.restoreState(it) }
        restoredPaneGame = savedInstanceState?.getString(STATE_PANE_GAME)
        val windowSize = resources.configuration
        if (SizeClass.gamePane(windowSize.screenWidthDp, windowSize.screenHeightDp)) setUpPane()

        findViewById<Button>(R.id.addGamesButton).setOnClickListener { chooseHowToAdd() }
        findViewById<Button>(R.id.playlistsButton).setOnClickListener { showPlaylists() }
        findViewById<Button>(R.id.emptyAddFolderButton).setOnClickListener {
            startActivity(Intent(this, GameScanActivity::class.java))
        }
        findViewById<Button>(R.id.emptyInstallCoreButton).setOnClickListener {
            startActivity(Intent(this, PluginCatalogActivity::class.java))
        }
        // Y is "play this game" only while a game has focus, so the hint
        // row follows focus.
        window.decorView.viewTreeObserver.addOnGlobalFocusChangeListener { _, _ -> refreshHints() }
    }

    /** Turning the device or resizing the window recreates Home; the search, filters, sort and place in the list stay. */
    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString("home.shortShelf", shortShelfKey)
        if (::browser.isInitialized) browser.saveState(outState)
        (page?.game?.absolutePath ?: restoredPaneGame)?.let { outState.putString(STATE_PANE_GAME, it) }
    }

    /**
     * A wide and tall window can show the selected game beside the library. A short handheld
     * opens the same [GamePage] in [GameActivity], using the full window for both library and details.
     * Even an expanded library fills its window until a game is chosen.
     */
    private fun setUpPane() {
        val pane = findViewById<FrameLayout>(R.id.gamePane)
        pane.visibility = View.GONE
        val view = layoutInflater.inflate(R.layout.activity_game, pane, false)
        // The same visible Back action closes the pane; hardware Back/B does so too.
        view.findViewById<View>(R.id.backButton).setOnClickListener { closePane() }
        paneBack = object : OnBackPressedCallback(false) {
            override fun handleOnBackPressed() = closePane()
        }.also { onBackPressedDispatcher.addCallback(this, it) }
        view.visibility = View.GONE
        pane.addView(view)
        pageView = view
        page = GamePage(
            this,
            view,
            onRemoved = {
                closePane()
                browser.reload()
            },
            onLibraryChanged = { browser.reloadSoon() },
        )
        restoredPaneGame?.let { showInPane(File(it), focus = false) }
    }

    private fun showInPane(game: File, focus: Boolean) {
        val shown = page ?: return
        val generation = ++paneGeneration
        val pane = findViewById<View>(R.id.gamePane)
        if (pane.visibility != View.VISIBLE) {
            libraryFocusBeforePane = currentFocus
        } else if (currentFocus?.let { focus -> !isInsidePane(focus, pane) } == true) {
            libraryFocusBeforePane = currentFocus
        }
        shown.show(game)
        restoredPaneGame = null
        pageView?.visibility = View.VISIBLE
        pane.visibility = View.VISIBLE
        paneBack?.isEnabled = true
        if (focus) shown.playButton.post {
            if (generation == paneGeneration && pageView?.isShown == true) shown.focusTarget().requestFocus()
        }
    }

    private fun isInsidePane(view: View, pane: View): Boolean {
        var current: View? = view
        while (current != null) {
            if (current === pane) return true
            current = current.parent as? View
        }
        return false
    }

    private fun closePane() {
        val generation = ++paneGeneration
        restoredPaneGame = null
        paneBack?.isEnabled = false
        page?.clear()
        pageView?.visibility = View.GONE
        val pane = findViewById<View>(R.id.gamePane)
        pane.visibility = View.GONE
        val prior = libraryFocusBeforePane
        libraryFocusBeforePane = null
        if (!grid.isInTouchMode) grid.post {
            // A shelf may have been rebuilt, or a game removed. Never focus a detached view.
            if (generation == paneGeneration && pane.visibility != View.VISIBLE) {
                val target = PanePolicy.returnFocus(
                    prior,
                    usable = { it.isAttachedToWindow && it.isShown && it.isFocusable },
                    fallback = ::primaryAction,
                )
                if (target?.requestFocus() != true) primaryAction()?.requestFocus()
            }
        }
    }

    /** A game chosen from the list or a shelf: its page in the pane when there is one, else its own screen. */
    private fun openGame(game: File) {
        if (page != null) showInPane(game, focus = true) else {
            restoredPaneGame = null
            startActivity(GameActivity.intent(this, game))
        }
    }

    private fun showFavouriteAction(game: GameRow) {
        val label = if (game.favourite) R.string.action_remove_favourite else R.string.action_add_favourite
        Sheet(this).title(game.name).choice(label) { writeFavourite(game, !game.favourite) }.show()
    }

    private fun writeFavourite(game: GameRow, favourite: Boolean) {
        if (!favouriteWrites.add(game.path)) return
        Async.load(this, work = { library.setFavourite(File(game.path), favourite) }, failed = {
            favouriteWrites.remove(game.path)
            Toast.makeText(this, R.string.favourite_write_failed, Toast.LENGTH_SHORT).show()
        }) {
            favouriteWrites.remove(game.path)
            browser.reload()
            refreshGamePane()
        }
    }

    private fun withLibraryGame(row: GameRow, action: (File) -> Unit) {
        val game = File(row.path)
        if (!row.favourite) {
            action(game)
            return
        }
        Async.load(this, work = { if (row.kind == FindingKind.FOLDER) game.isDirectory else game.isFile },
            failed = { Toast.makeText(this, R.string.game_folder_unavailable, Toast.LENGTH_SHORT).show() }) { available ->
            if (available) {
                action(game)
            } else {
                Sheet(this).title(row.name)
                    .message(R.string.favourite_folder_missing)
                    .choice(android.R.string.cancel) {}
                    .choice(R.string.action_remove_favourite) { writeFavourite(row, false) }.show()
            }
        }
    }

    override fun onDestroy() {
        if (::browser.isInitialized) browser.destroy()
        super.onDestroy()
    }

    override fun hints(): List<Hint> {
        // The base class draws the hint row while the content is being set, before the list exists.
        if (!::browser.isInitialized) return super.hints()
        val hints = super.hints() + Hint("X", R.string.hint_filters) { browser.showFilters() } +
            Hint(START, R.string.add_games) { chooseHowToAdd() }
        val focusedGame = (currentFocus?.tag as? ShelfGame)?.game
            ?: browser.takeIf { currentFocus === grid }?.selectedRow()
            ?: return hints
        // A opens the game's own screen; Y skips it and plays.
        val gameHints = hints + Hint(SELECT, R.string.hint_game_options) { showFavouriteAction(focusedGame) }
        return if (focusedGame.kind == FindingKind.FOLDER || currentFocus?.tag is ShelfGame) {
            gameHints + Hint("Y", R.string.hint_play) { withLibraryGame(focusedGame, ::launchGame) }
        } else gameHints
    }

    override fun onStart() {
        super.onStart()
        observingDroidtopLibrary = true
        DroidtopLibrary.observeChanges(droidtopLibraryChanged)
    }

    override fun onStop() {
        observingDroidtopLibrary = false
        DroidtopLibrary.unobserveChanges(droidtopLibraryChanged)
        super.onStop()
    }

    private fun refreshGamePane() {
        page?.game?.let { game ->
            val selection = paneGeneration
            val refresh = ++paneRefreshGeneration
            fun isCurrent() = selection == paneGeneration && refresh == paneRefreshGeneration
            Async.load(this, work = { library.isAdded(game) }, failed = {
                if (isCurrent()) page?.refresh()
            }) { added ->
                if (!isCurrent()) return@load
                if (added) page?.refresh() else {
                    closePane()
                    selectPrimaryAction()
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        refreshGamePane()
        if (::browser.isInitialized) {
            browser.forgetSupport()
            browser.reload()
            classifyWaitingGames()
        }
        val check = PluginUpdateCheck(this)
        check.maybeRun { pending ->
            Async.onMain(this) {
                val appUpdate = check.newerAppVersionName()
                // Core updates and Enginehost's own update are two short notices, each
                // opening where it is dealt with (#620 E2: one long blue line read as an
                // empty button).
                val cores = findViewById<TextView>(R.id.updateNotice)
                val app = findViewById<TextView>(R.id.appUpdateNotice)
                val wasShowing = cores.visibility == View.VISIBLE || app.visibility == View.VISIBLE
                cores.visibility = if (pending.isEmpty()) View.GONE else View.VISIBLE
                if (pending.isNotEmpty()) {
                    cores.text = resources.getQuantityString(R.plurals.plugin_updates_available, pending.size, pending.size)
                    cores.setOnClickListener {
                        startActivity(
                            Intent(this@MainActivity, PluginTrustActivity::class.java)
                                .putExtra(PluginTrustActivity.EXTRA_UPDATES, true),
                        )
                    }
                }
                app.visibility = if (appUpdate == null) View.GONE else View.VISIBLE
                appUpdate?.let { version ->
                    app.text = getString(R.string.app_update_available, version)
                    app.setOnClickListener {
                        startActivity(
                            Intent(this@MainActivity, EnginehostSettingsActivity::class.java)
                                .putExtra(EnginehostSettingsActivity.EXTRA_APP_UPDATE, true),
                        )
                    }
                }
                if (findViewById<View>(R.id.shelfScroll).visibility != View.VISIBLE) grid.nextFocusUpId = upFromList()
                // The first pad stop when it appears on a Home the pad has not moved on yet (#620 E2).
                val notice = firstNotice()
                if (!wasShowing && notice != null && !padMoved) findViewById<View>(notice).requestFocus()
            }
        }
    }

    /** Whether the pad has moved focus on Home since it opened; a notice then never takes focus from it. */
    private var padMoved = false

    override fun dispatchKeyEvent(event: android.view.KeyEvent): Boolean {
        if (event.action == android.view.KeyEvent.ACTION_DOWN && event.keyCode in DPAD_KEYS) padMoved = true
        return super.dispatchKeyEvent(event)
    }

    /** The first update notice showing, if any. */
    private fun firstNotice(): Int? = listOf(R.id.updateNotice, R.id.appUpdateNotice)
        .firstOrNull { findViewById<View>(it).visibility == View.VISIBLE }

    /**
     * Where Up from the list goes when no shelf is above it: the update
     * notice while it shows, else Add games. It pointed at the list itself,
     * so with no shelf the pad could not leave the list upwards (review,
     * 2026-10-16).
     */
    private fun upFromList(): Int = firstNotice() ?: R.id.addGamesButton

    /** The game a shelf card stands for, held as the card's tag so Y can play it. */
    private data class ShelfGame(val shelfKey: String, val game: GameRow)
    private data class HomeShelf(val key: String, val title: String, val games: List<GameRow>)

    /**
     * Home's shelves (tracker#236): Continue playing, Favourites, Recently added, and engine lines, above
     * the list while nothing narrows it. A window under 600dp tall (a handheld held sideways) has
     * room for one, so the heading lets the user select which shelf to show. The pad reaches a shelf by pressing up
     * from the list.
     */
    private fun showShelves() {
        // A library a shelf could hold whole would show every game twice, on the shelf and in the
        // list under it (owner's test, 2026-10-24): it is the list alone until it outgrows a shelf.
        if (!browser.filter.unfiltered || browser.total <= LibraryBrowser.SHELF_SIZE) {
            drawShelves(null)
            return
        }
        browser.loadShelves { loaded -> drawShelves(loaded) }
    }

    private fun drawShelves(loaded: LibraryBrowser.Shelves?) {
        val rendered = ++shelfRenderVersion
        val scroll = findViewById<View>(R.id.shelfScroll)
        val container = findViewById<LinearLayout>(R.id.shelves)
        val focused = currentFocus
        val previousCard = focused?.tag as? ShelfGame
        val pickerHadFocus = focused is Button && focused.parent == container
        container.removeAllViews()
        grid.nextFocusUpId = upFromList()
        val short = resources.configuration.screenHeightDp < SizeClass.SHORT_HEIGHT_DP
        val shelves = if (loaded != null && browser.filter.unfiltered) {
            listOf(
                HomeShelf("continue", getString(R.string.shelf_continue), loaded.continuePlaying),
                HomeShelf("favourites", getString(R.string.shelf_favourites), loaded.favourites),
                HomeShelf("recent", getString(R.string.sort_added), loaded.recentlyAdded),
            )
                .plus(loaded.playlists.map { (playlist, games) -> HomeShelf("playlist:${playlist.id}", playlist.name, games) })
                .plus(loaded.engineLines.map { (engine, games) -> HomeShelf("engine:$engine", engine, games) })
                .filter { it.games.isNotEmpty() }
        } else {
            emptyList()
        }
        var matchingCard: View? = null
        var shelfPicker: Button? = null
        var previousStrip: LinearLayout? = null
        val visibleShelves = if (short) listOfNotNull(shelves.firstOrNull { it.key == shortShelfKey } ?: shelves.firstOrNull()) else shelves
        visibleShelves.forEach { (key, title, games) ->
            if (short && shelves.size > 1) {
                val picker = Button(this, null, 0, R.style.Widget_Enginehost_Button_Tonal).apply {
                    id = View.generateViewId()
                    text = getString(R.string.shelf_choose, title)
                    setOnClickListener {
                        Sheet(this@MainActivity).title(R.string.shelf_choose_title).apply {
                            shelves.forEach { shelf ->
                                choice(shelf.title, current = shelf.key == key) {
                                    shortShelfKey = shelf.key
                                    if (rendered == shelfRenderVersion) {
                                        drawShelves(loaded)
                                        container.getChildAt(0)?.requestFocus()
                                    } else {
                                        showShelves()
                                    }
                                }
                            }
                        }.show()
                    }
                }
                shelfPicker = picker
                container.addView(picker)
            } else {
                container.addView(
                    (layoutInflater.inflate(R.layout.item_group_heading, container, false) as TextView).apply { text = title },
                )
            }
            val strip = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
            games.forEach { game ->
                val card = shelfCard(game, strip, key)
                if (previousCard?.shelfKey == key && previousCard?.game?.path == game.path) matchingCard = card
                strip.addView(card)
            }
            if (short && shelves.size > 1) {
                val picker = container.getChildAt(0)
                picker.nextFocusDownId = strip.getChildAt(0).id
                for (index in 0 until strip.childCount) {
                    strip.getChildAt(index).nextFocusUpId = picker.id
                }
            }
            previousStrip?.let { above ->
                for (index in 0 until strip.childCount) {
                    strip.getChildAt(index).nextFocusUpId = above.getChildAt(index.coerceAtMost(above.childCount - 1)).id
                }
                for (index in 0 until above.childCount) {
                    above.getChildAt(index).nextFocusDownId = strip.getChildAt(index.coerceAtMost(strip.childCount - 1)).id
                }
            }
            container.addView(
                HorizontalScrollView(this).apply {
                    isHorizontalScrollBarEnabled = false
                    addView(strip)
                },
            )
            // Up from the list lands on the last shelf's first card.
            grid.nextFocusUpId = strip.getChildAt(0).id
            previousStrip = strip
        }
        previousStrip?.let { strip ->
            for (index in 0 until strip.childCount) {
                strip.getChildAt(index).nextFocusDownId = grid.id
            }
        }
        scroll.visibility = if (visibleShelves.isEmpty()) View.GONE else View.VISIBLE
        val shelfHeight = if (short || visibleShelves.size > 2) {
            (resources.configuration.screenHeightDp * resources.displayMetrics.density / 3).toInt()
        } else ViewGroup.LayoutParams.WRAP_CONTENT
        if (scroll.layoutParams.height != shelfHeight) {
            scroll.layoutParams = scroll.layoutParams.apply { height = shelfHeight }
        }
        if (!container.isInTouchMode && (previousCard != null || pickerHadFocus)) {
            val restore = if (pickerHadFocus) shelfPicker ?: previousStrip?.getChildAt(0) else matchingCard
            (restore ?: primaryAction())?.requestFocus()
        }
    }

    private fun shelfCard(game: GameRow, parent: ViewGroup, shelfKey: String): View {
        val card = layoutInflater.inflate(R.layout.item_shelf_card, parent, false)
        card.id = View.generateViewId()
        card.tag = ShelfGame(shelfKey, game)
        card.contentDescription = getString(R.string.open_game_description, game.name)
        card.findViewById<TextView>(R.id.shelfTitle).text = game.name
        GameArt.bind(card.findViewById(R.id.shelfArt), game)
        card.findViewById<TextView>(R.id.shelfEngine).apply {
            val engine = game.engine
            visibility = if (engine == null) View.GONE else View.VISIBLE
            if (engine != null) {
                text = EngineNames.line(engine, game.engineContext)
                EngineHues.paintChip(this, engine)
            }
        }
        card.setOnClickListener { withLibraryGame(game, ::openGame) }
        card.setOnLongClickListener {
            showFavouriteAction(game)
            true
        }
        return card
    }

    /**
     * A library with no games at all leads to the next step instead of a blank list (tracker#241):
     * add a folder of games, and install a core when none is installed. The installed cores are
     * read off the main thread, so the line and the second button appear a moment after the first.
     */
    private fun showEmptyState() {
        val generation = ++emptyStateGeneration
        val firstRun = browser.total == 0
        findViewById<View>(R.id.emptyActions).visibility = if (firstRun) View.VISIBLE else View.GONE
        val coresLine = findViewById<TextView>(R.id.emptyCoresLine)
        val droidtopLine = findViewById<View>(R.id.emptyDroidtopLine)
        val droidtopButton = findViewById<Button>(R.id.emptyDroidtopButton)
        if (!firstRun) {
            coresLine.visibility = View.GONE
            findViewById<View>(R.id.emptyInstallCoreButton).visibility = View.GONE
            droidtopLine.visibility = View.GONE
            droidtopButton.visibility = View.GONE
            return
        }
        Async.load(this, work = {
            val cores = runCatching { PluginRegistry.discover(applicationContext).size }.getOrNull()
            cores to DroidtopOffer.offer(applicationContext)
        }) { (cores, offer) ->
            if (generation != emptyStateGeneration) return@load
            coresLine.visibility = View.VISIBLE
            coresLine.text = when (cores) {
                null -> getString(R.string.plugin_installed_load_failed)
                0 -> getString(R.string.empty_no_cores)
                else -> resources.getQuantityString(R.plurals.empty_cores_installed, cores, cores)
            }
            findViewById<View>(R.id.emptyInstallCoreButton).visibility =
                if (cores == null || cores == 0) View.VISIBLE else View.GONE
            val offered = offer != DroidtopOffer.Offer.NONE
            droidtopLine.visibility = if (offered) View.VISIBLE else View.GONE
            droidtopButton.visibility = if (offered) View.VISIBLE else View.GONE
            droidtopButton.text = DroidtopOffer.label(this, offer)
            droidtopButton.setOnClickListener { DroidtopOffer.act(this, offer) }
        }
    }

    private var classifyingGames = false
    private var classificationQueued = false

    /** Coalesce library notifications into one follow-up sweep after the active sweep. */
    private fun classifyWaitingGames(syncDroidtop: Boolean = true) {
        if (syncDroidtop) DroidtopLibrary.requestIfDue(applicationContext)
        if (classifyingGames) {
            classificationQueued = true
            return
        }
        classifyingGames = true
        classifyBatch(after = null)
    }

    private fun classifyBatch(after: String?) {
        Async.load(this, work = {
            LibraryClassifier.classifyPending(applicationContext, after)
        }, failed = { error ->
            android.util.Log.w("Enginehost", "Could not classify pending games", error)
            finishClassification()
        }) { pass ->
            if (pass.changed) browser.reload()
            val next = pass.nextAfter
            if (next == null) finishClassification() else classifyBatch(after = next)
        }
    }

    private fun finishClassification() {
        classifyingGames = false
        if (!classificationQueued) return
        classificationQueued = false
        classifyWaitingGames(syncDroidtop = false)
    }

    @Deprecated("Uses the platform folder picker result API available at the app's minimum SDK")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQUEST_NATIVE_FILES) {
            if (StorageFolder.hasNativePathAccess()) {
                startActivityForResult(gamePickerIntent(), REQUEST_GAME_FOLDER)
            } else {
                Toast.makeText(this, R.string.needs_native_access, Toast.LENGTH_LONG).show()
            }
            return
        }
        if (requestCode != REQUEST_GAME_FOLDER || resultCode != RESULT_OK) return
        val uri = data?.data ?: return
        val flags = data.flags and (
            Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
            )
        runCatching { contentResolver.takePersistableUriPermission(uri, flags) }
        val folder = StorageFolder.absolutePath(uri)
        if (folder == null) {
            Toast.makeText(this, R.string.choose_shared_storage_folder, Toast.LENGTH_LONG).show()
            return
        }
        Async.load(this, work = { library.remember(folder) }) {
            browser.reload()
            launchGame(folder)
        }
    }

    /**
     * The one way to add games (UI assessment 2026-09-24, H9): one game by
     * its folder, or every game found inside a folder. Both end on Home's
     * list; a single game also starts, as it always has.
     */
    private fun chooseHowToAdd() {
        Sheet(this)
            .title(R.string.add_games)
            .choice(getString(R.string.add_one_game), getString(R.string.add_one_game_detail)) {
                openGamePickerWhenAllowed()
            }
            .choice(getString(R.string.add_folder_of_games), getString(R.string.add_folder_of_games_detail)) {
                startActivity(Intent(this, GameScanActivity::class.java))
            }
            .show()
    }

    private fun showPlaylists() {
        Async.load(this, work = library::playlists, failed = { playlistError() }) { playlists ->
            Sheet(this).title(R.string.playlists).apply {
                choice(R.string.playlist_create) { editPlaylistName(null) }
                playlists.forEach { playlist ->
                    choice(playlist.name) {
                        Sheet(this@MainActivity).title(playlist.name)
                            .choice(R.string.playlist_view_games) { showPlaylistGames(playlist) }
                            .choice(R.string.playlist_rename) { editPlaylistName(playlist) }
                            .choice(R.string.playlist_delete, tone = Sheet.Tone.DANGER) {
                                Sheet(this@MainActivity).title(R.string.playlist_delete)
                                    .message(getString(R.string.playlist_delete_message, playlist.name))
                                    .choice(R.string.cancel) { showPlaylists() }
                                    .choice(R.string.playlist_delete, tone = Sheet.Tone.DANGER) {
                                        changePlaylist { library.deletePlaylist(playlist.id) }
                                    }.show()
                            }.show()
                    }
                }
            }.show()
        }
    }

    private fun showPlaylistGames(playlist: GameLibraryStore.Playlist, offset: Int = 0) {
        val pageSize = 30
        Async.load(this, work = { library.playlistGames(playlist.id, offset, pageSize + 1) },
            failed = { playlistError() }) { games ->
            if (games.isEmpty() && offset > 0) {
                showPlaylistGames(playlist, offset - pageSize)
                return@load
            }
            Sheet(this).title(playlist.name).apply {
                if (games.isEmpty()) message(R.string.playlist_empty)
                if (offset > 0) choice(R.string.playlist_previous_page) { showPlaylistGames(playlist, offset - pageSize) }
                games.take(pageSize).forEach { entry ->
                    val game = File(entry.path)
                    val name = entry.name ?: game.name.ifBlank { entry.path }
                    choice(name, detail = entry.path) {
                        Sheet(this@MainActivity).title(name)
                            .choice(R.string.playlist_open_game) { openGame(game) }
                            .choice(R.string.playlist_remove_game) {
                                Async.load(this@MainActivity, work = { library.removePlaylistGame(playlist.id, entry.path) },
                                    failed = { playlistError() }) {
                                    browser.reloadSoon()
                                    showPlaylistGames(playlist, offset)
                                }
                            }.show()
                    }
                }
                if (games.size > pageSize) choice(R.string.playlist_next_page) { showPlaylistGames(playlist, offset + pageSize) }
            }.show()
        }
    }

    private fun editPlaylistName(playlist: GameLibraryStore.Playlist?, value: String = playlist?.name.orEmpty()) {
        val input = EditText(this).apply {
            setSingleLine()
            setText(value)
            hint = getString(R.string.playlist_name)
        }
        Sheet(this).title(if (playlist == null) R.string.playlist_create else R.string.playlist_rename)
            .content(input)
            .choice(android.R.string.ok) {
                val name = input.text.toString().trim()
                if (name.isBlank()) {
                    Toast.makeText(this, R.string.playlist_name_required, Toast.LENGTH_SHORT).show()
                    editPlaylistName(playlist, name)
                } else {
                    changePlaylist {
                        if (playlist == null) library.createPlaylist(name) else library.renamePlaylist(playlist.id, name)
                    }
                }
            }.show()
    }

    private fun changePlaylist(work: () -> Unit) {
        Async.load(this, work = work, failed = { playlistError() }) {
            browser.reloadSoon()
            showPlaylists()
        }
    }

    private fun playlistError() {
        Toast.makeText(this, R.string.playlist_operation_failed, Toast.LENGTH_SHORT).show()
    }

    private fun openGamePickerWhenAllowed() {
        if (StorageFolder.hasNativePathAccess()) {
            startActivityForResult(gamePickerIntent(), REQUEST_GAME_FOLDER)
        } else {
            StorageFolder.requestNativePathAccess(this, REQUEST_NATIVE_FILES)
        }
    }

    private fun gamePickerIntent(): Intent = StorageFolder.pickerIntent(
        GameBrowserStartStore(this).initialUri(),
    )

    private fun launchGame(folder: File) {
        if (!folder.isDirectory) {
            Toast.makeText(this, R.string.game_folder_unavailable, Toast.LENGTH_LONG).show()
            return
        }
        GameRunner.run(this, folder)
    }

    private companion object {
        val DPAD_KEYS = setOf(
            android.view.KeyEvent.KEYCODE_DPAD_UP, android.view.KeyEvent.KEYCODE_DPAD_DOWN,
            android.view.KeyEvent.KEYCODE_DPAD_LEFT, android.view.KeyEvent.KEYCODE_DPAD_RIGHT,
        )
        const val STATE_PANE_GAME = "pane.game"
        const val REQUEST_GAME_FOLDER = 10
        const val REQUEST_NATIVE_FILES = 11
    }
}
