package mon.launcher.core

data class InstalledApp(val packageName: String, val label: String)

data class SavedState(
    val dock: List<String> = emptyList(),
    val hidden: Set<String> = emptySet(),
    /** Last app opened from the dock. Pressing Home focuses it. */
    val lastLaunched: String? = null,
    /** Last app opened, and where from. Coming back from it focuses that tile. */
    val lastOpened: String? = null,
    val lastOpenedFrom: Place? = null,
    /**
     * The order of the grid and the hidden page, as package names. Empty means A to Z.
     * Once the user has moved an app, it lists every app, and new installs are added at the end.
     */
    val appOrder: List<String> = emptyList(),
)

/** Logo image names by package name. [custom] wins over [pack]. */
class LogoCatalog(
    private val custom: Map<String, String> = emptyMap(),
    private val pack: Map<String, String> = emptyMap(),
) {
    fun logoFor(app: InstalledApp): Logo {
        val asset = custom[app.packageName] ?: pack[app.packageName]
        return if (asset != null) Logo.Asset(asset) else Logo.AppIcon
    }
}

sealed interface Logo {
    data class Asset(val name: String) : Logo
    /** The app's own banner or icon. */
    data object AppIcon : Logo
}

enum class Place { Dock, Grid, HiddenList }

/** Menu actions. The system handles [AppInfo] and [Uninstall]. */
enum class Action { AddToDock, RemoveFromDock, Move, Hide, Unhide, AppInfo, Uninstall }

/**
 * An app being moved within the dock, the grid or the hidden page. [columns] is 0 for the dock, which is
 * one row. Nothing is saved until [Home.withOrder] is called.
 */
data class TileMove(
    val packageName: String,
    val order: List<String>,
    val place: Place = Place.Dock,
    val columns: Int = 0,
) {
    private val index get() = order.indexOf(packageName)
    val canMoveLeft: Boolean get() = index > 0
    val canMoveRight: Boolean get() = index in 0 until order.lastIndex
    val canMoveUp: Boolean get() = columns > 0 && index >= columns
    val canMoveDown: Boolean get() = columns > 0 && index >= 0 && index / columns < order.lastIndex / columns

    /** Moves one place left (-1) or right (+1). Does nothing at the ends. */
    fun step(by: Int): TileMove = moveTo(index + by)

    /**
     * Moves one row up (-1) or down (+1), keeping the column. Down onto a shorter last row goes to its end.
     * Does nothing on the first or last row. The apps in between shift by one place.
     */
    fun stepRow(by: Int): TileMove = when {
        by < 0 && canMoveUp -> moveTo(index - columns)
        by > 0 && canMoveDown -> moveTo(minOf(index + columns, order.lastIndex))
        else -> this
    }

    private fun moveTo(j: Int): TileMove {
        val i = index
        if (i < 0 || j !in order.indices || i == j) return this
        return copy(order = order.toMutableList().apply { removeAt(i); add(j, packageName) })
    }
}

sealed interface Focus {
    data class Dock(val packageName: String) : Focus
    data class Grid(val packageName: String) : Focus
    data class Hidden(val packageName: String) : Focus
    data object GridStart : Focus
}

data class Change(val home: Home, val focus: Focus)

data class Tile(val packageName: String, val label: String, val logo: Logo)

/** A to Z ignoring case. Apps with the same label keep a fixed order. */
private val byLabel = compareBy<InstalledApp, String>(String.CASE_INSENSITIVE_ORDER) { it.label }.thenBy { it.packageName }

/** Launcher state and the rules that change it. No UI code. */
class Home private constructor(
    private val installed: Map<String, InstalledApp>,
    val saved: SavedState,
    private val logos: LogoCatalog,
    tiles: Tiles? = null,
) {
    /** Dock apps that are installed now, in dock order. [saved] also keeps apps that are missing for a while. */
    private val visibleDock: List<String> = saved.dock.filter { it in installed }

    /** Every app in grid order: the saved order, or A to Z if there is none. May include missing apps. */
    private val appOrder: List<String> =
        saved.appOrder.ifEmpty { installed.values.sortedWith(byLabel).map { it.packageName } }

    /** True once the user has moved an app on the grid or the hidden page. */
    val hasCustomOrder: Boolean get() = saved.appOrder.isNotEmpty()

    /** Depends only on the installed apps, dock, hidden set and logos, so it can be shared. */
    private class Tiles(val dock: List<Tile>, val grid: List<Tile>, val hidden: List<Tile>)

    private val tiles: Tiles = tiles ?: run {
        fun tile(app: InstalledApp) = Tile(app.packageName, app.label, logos.logoFor(app))
        val ordered = appOrder.mapNotNull { installed[it] }
        Tiles(
            dock = visibleDock.mapNotNull { installed[it]?.let(::tile) },
            grid = ordered.filter { it.packageName !in saved.hidden }.map(::tile),
            hidden = ordered.filter { it.packageName in saved.hidden }.map(::tile),
        )
    }

    val dock: List<Tile> get() = tiles.dock

    val grid: List<Tile> get() = tiles.grid

    val hiddenApps: List<Tile> get() = tiles.hidden

    val showHiddenEntry: Boolean get() = hiddenApps.isNotEmpty()

    /**
     * Shows the apps installed now. Never adds apps to the dock. Dock and hidden apps that are missing
     * keep their place in [saved], because an app can be missing for a moment: while it's disabled, or
     * before the storage it's on is mounted. [forget] drops the ones that are really gone.
     */
    fun reconcile(installed: List<InstalledApp>, logos: LogoCatalog = this.logos): Home = create(installed, saved, logos)

    /** Dock and hidden apps that aren't installed now. */
    val missing: Set<String>
        get() = (saved.dock + saved.hidden + saved.appOrder).filterTo(LinkedHashSet()) { it !in installed }

    /** Drops uninstalled apps from the saved dock and hidden set, so reinstalling them starts afresh. */
    fun forget(packages: Collection<String>): Home {
        val gone = packages.filterTo(HashSet()) { it !in installed }
        if (gone.none { it in saved.dock || it in saved.hidden || it in saved.appOrder }) return this
        return with(dock = saved.dock - gone, hidden = saved.hidden - gone, appOrder = saved.appOrder - gone)
    }

    /** Focus when Home is pressed while the launcher is open. */
    val homeFocus: Focus
        get() = (saved.lastLaunched?.takeIf { it in visibleDock } ?: visibleDock.firstOrNull())
            ?.let { Focus.Dock(it) } ?: Focus.GridStart

    /** Focus when coming back from an app: the tile it was opened from, else [homeFocus]. */
    val returnFocus: Focus
        get() {
            val app = saved.lastOpened ?: return homeFocus
            return when (saved.lastOpenedFrom) {
                Place.Dock -> Focus.Dock(app).takeIf { app in visibleDock }
                Place.Grid -> Focus.Grid(app).takeIf { grid.any { it.packageName == app } }
                Place.HiddenList -> Focus.Hidden(app).takeIf { app in saved.hidden }
                null -> null
            } ?: homeFocus
        }

    /**
     * Remembers what was opened, for focus later. The tiles don't change, so the same lists are kept:
     * the UI sees identical lists and doesn't redraw them while the app is starting.
     */
    fun launched(packageName: String, place: Place): Home {
        val opened = saved.copy(lastOpened = packageName, lastOpenedFrom = place)
        return Home(installed, if (place == Place.Dock) opened.copy(lastLaunched = packageName) else opened, logos, tiles)
    }

    /** In display order. */
    fun menu(packageName: String, place: Place): List<Action> = launcherActions(packageName, place) + manageActions

    private val manageActions = listOf(Action.AppInfo, Action.Uninstall)

    private fun launcherActions(packageName: String, place: Place): List<Action> = when (place) {
        Place.Grid -> listOfNotNull(
            if (packageName in saved.dock) Action.RemoveFromDock else Action.AddToDock,
            Action.Move.takeIf { grid.size > 1 },
            Action.Hide,
        )
        Place.Dock -> listOfNotNull(Action.Move.takeIf { visibleDock.size > 1 }, Action.RemoveFromDock)
        Place.HiddenList -> listOfNotNull(Action.Unhide, Action.Move.takeIf { hiddenApps.size > 1 })
    }

    fun perform(action: Action, packageName: String, place: Place): Change {
        // The app can be uninstalled while its menu is open.
        if (packageName !in installed) return Change(this, homeFocus)
        val dock = saved.dock
        return when (action) {
            Action.AddToDock -> Change(with(dock = dock + packageName), Focus.Grid(packageName))
            Action.RemoveFromDock -> {
                val newDock = dock - packageName
                val focus = if (place == Place.Dock) dockNeighbour(packageName) else Focus.Grid(packageName)
                Change(with(dock = newDock), focus)
            }
            // The UI runs the move. See [startMove].
            Action.Move -> Change(this, focusOn(packageName, place))
            Action.Hide -> Change(with(dock = dock - packageName, hidden = saved.hidden + packageName), gridNeighbour(packageName))
            Action.Unhide -> Change(with(hidden = saved.hidden - packageName), Focus.Grid(packageName))
            Action.AppInfo, Action.Uninstall -> Change(this, if (place == Place.Dock) Focus.Dock(packageName) else Focus.Grid(packageName))
        }
    }

    /** Next app, else previous app, else the grid start. */
    private fun gridNeighbour(packageName: String): Focus {
        val i = grid.indexOfFirst { it.packageName == packageName }
        val neighbour = grid.getOrNull(i + 1) ?: grid.getOrNull(i - 1)
        return neighbour?.let { Focus.Grid(it.packageName) } ?: Focus.GridStart
    }

    /**
     * Where focus goes when the app focused in [place] of [before] isn't shown there in this Home,
     * for example after it was uninstalled. Null if it's still shown.
     * The nearest app that is still shown, the next one first; else the grid start, or [homeFocus] for the dock.
     */
    fun focusAfterLosing(packageName: String, place: Place, before: Home): Focus? {
        val (old, now) = when (place) {
            Place.Dock -> before.dock to dock
            Place.Grid -> before.grid to grid
            Place.HiddenList -> before.hiddenApps to hiddenApps
        }
        val shown = now.mapTo(HashSet()) { it.packageName }
        if (packageName in shown) return null
        val i = old.indexOfFirst { it.packageName == packageName }
        val candidates = old.drop(i + 1) + old.take(maxOf(i, 0)).asReversed()
        val nearest = candidates.firstOrNull { it.packageName in shown }?.packageName
        return when (place) {
            Place.Dock -> nearest?.let { Focus.Dock(it) } ?: homeFocus
            Place.Grid -> nearest?.let { Focus.Grid(it) } ?: Focus.GridStart
            Place.HiddenList -> nearest?.let { Focus.Hidden(it) } ?: Focus.GridStart
        }
    }

    private fun focusOn(packageName: String, place: Place): Focus = when (place) {
        Place.Dock -> Focus.Dock(packageName)
        Place.Grid -> Focus.Grid(packageName)
        Place.HiddenList -> Focus.Hidden(packageName)
    }

    /** [columns] is the grid's width. It doesn't apply to the dock. */
    fun startMove(packageName: String, place: Place = Place.Dock, columns: Int = 0): TileMove = when (place) {
        Place.Dock -> TileMove(packageName, visibleDock)
        Place.Grid -> TileMove(packageName, grid.map { it.packageName }, place, columns)
        Place.HiddenList -> TileMove(packageName, hiddenApps.map { it.packageName }, place, columns)
    }

    /** Saves a finished move. Does nothing if the apps on that page changed meanwhile. */
    fun withOrder(move: TileMove): Home = when (move.place) {
        Place.Dock -> withDockOrder(move.order)
        Place.Grid, Place.HiddenList -> {
            val shown = (if (move.place == Place.Grid) grid else hiddenApps).map { it.packageName }
            if (move.order.sorted() != shown.sorted()) {
                this
            } else {
                // The page's apps fill their own slots in the new order; the other page's apps keep theirs.
                val moved = shown.toHashSet()
                val next = move.order.iterator()
                val order = appOrder.map { if (it in moved) next.next() else it }
                // Back in A to Z order, e.g. a move that ended where it started: no custom order to sort.
                val alphabetical = installed.values.sortedWith(byLabel).map { it.packageName }
                with(appOrder = if (order.filter { it in installed } == alphabetical) emptyList() else order)
            }
        }
    }

    /** Back to A to Z on the grid and the hidden page. */
    fun sortedAlphabetically(): Home = if (hasCustomOrder) with(appOrder = emptyList()) else this

    /**
     * Does nothing unless [order] has exactly the dock apps shown now.
     * Missing dock apps keep their slots, and the shown apps fill the others in the new order.
     */
    fun withDockOrder(order: List<String>): Home {
        if (order.sorted() != visibleDock.sorted()) return this
        val next = order.iterator()
        return with(dock = saved.dock.map { if (it in installed) next.next() else it })
    }

    /** Next app, else previous app, else the grid start. */
    private fun dockNeighbour(packageName: String): Focus {
        val i = visibleDock.indexOf(packageName)
        val neighbour = visibleDock.getOrNull(i + 1) ?: visibleDock.getOrNull(i - 1)
        return neighbour?.let { Focus.Dock(it) } ?: Focus.GridStart
    }

    private fun with(
        dock: List<String> = saved.dock,
        hidden: Set<String> = saved.hidden,
        appOrder: List<String> = saved.appOrder,
    ) = Home(installed, saved.copy(dock = dock, hidden = hidden, appOrder = appOrder), logos)

    companion object {
        const val FIRST_RUN_DOCK_SIZE = 6

        /**
         * [saved] is null on first run.
         * Then the dock gets the installed [defaultDock] apps, then the first apps A to Z.
         * Up to [FIRST_RUN_DOCK_SIZE] apps in total.
         */
        fun start(
            installed: List<InstalledApp>,
            saved: SavedState?,
            defaultDock: List<String>,
            logos: LogoCatalog,
        ): Home {
            val state = saved ?: SavedState(dock = firstRunDock(installed, defaultDock))
            return create(installed, state, logos)
        }

        private fun firstRunDock(installed: List<InstalledApp>, preferred: List<String>): List<String> {
            val packages = installed.map { it.packageName }.toSet()
            val picked = preferred.filter { it in packages }.distinct().take(FIRST_RUN_DOCK_SIZE)
            val rest = installed.sortedWith(byLabel)
                .map { it.packageName }
                .filter { it !in picked }
            return picked + rest.take(FIRST_RUN_DOCK_SIZE - picked.size)
        }

        private fun create(installed: List<InstalledApp>, saved: SavedState, logos: LogoCatalog): Home {
            val byPkg = installed.associateBy { it.packageName }
            // Dock and hidden apps that are missing are kept. See [reconcile].
            val clean = SavedState(
                dock = saved.dock.distinct(),
                hidden = saved.hidden,
                lastLaunched = saved.lastLaunched?.takeIf { it in byPkg },
                lastOpened = saved.lastOpened?.takeIf { it in byPkg },
                lastOpenedFrom = saved.lastOpenedFrom.takeIf { saved.lastOpened in byPkg },
                // A custom order gets new installs at the end, A to Z among themselves.
                appOrder = if (saved.appOrder.isEmpty()) {
                    emptyList()
                } else {
                    val known = saved.appOrder.distinct()
                    val seen = known.toHashSet()
                    val order = known + installed.filter { it.packageName !in seen }.sortedWith(byLabel).map { it.packageName }
                    // An order that is A to Z anyway isn't custom. Older versions saved one for a move that ended where it started.
                    val alphabetical = installed.sortedWith(byLabel).map { it.packageName }
                    if (order.filter { it in byPkg } == alphabetical) emptyList() else order
                },
            )
            return Home(byPkg, clean, logos)
        }
    }
}
