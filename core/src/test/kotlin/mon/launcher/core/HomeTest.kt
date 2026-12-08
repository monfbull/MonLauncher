package mon.launcher.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertSame

class HomeTest {
    private val manage = listOf(Action.AppInfo, Action.Uninstall)

    private val defaults = listOf("kodi", "jellyfin", "youtube", "plex", "netflix", "hbo")

    private fun app(pkg: String, label: String = pkg) = InstalledApp(pkg, label)

    @Test
    fun `first run seeds dock with default apps in order, skipping ones not installed, then fills from the app list`() {
        val installed = listOf(app("hbo"), app("youtube"), app("kodi"), app("netflix"), app("vlc", "VLC"), app("a", "Arte"))

        val home = Home.start(installed, saved = null, defaultDock = defaults, logos = LogoCatalog())

        assertEquals(listOf("kodi", "youtube", "netflix", "hbo", "a", "vlc"), home.dock.map { it.packageName })
    }

    @Test
    fun `first run dock holds at most six apps`() {
        val installed = (defaults + listOf("x", "y")).map { app(it) }

        val home = Home.start(installed, saved = null, defaultDock = defaults, logos = LogoCatalog())

        assertEquals(defaults.take(6), home.dock.map { it.packageName })
    }

    @Test
    fun `a saved dock is used as is, even when short`() {
        val installed = listOf(app("youtube"), app("netflix"), app("vlc"))

        val home = Home.start(installed, SavedState(dock = listOf("vlc")), defaults, LogoCatalog())

        assertEquals(listOf("vlc"), home.dock.map { it.packageName })
    }

    @Test
    fun `grid lists every app alphabetically ignoring case`() {
        val installed = listOf(app("a", "netflix"), app("b", "Plex"), app("c", "YouTube"), app("d", "kodi"))

        val home = Home.start(installed, saved = SavedState(), defaultDock = defaults, logos = LogoCatalog())

        assertEquals(listOf("kodi", "netflix", "Plex", "YouTube"), home.grid.map { it.label })
    }

    @Test
    fun `hidden apps leave the grid and the hidden-apps entry appears only when something is hidden`() {
        val installed = listOf(app("a", "Arc"), app("b", "Browser"), app("c", "Chrome"))

        val none = Home.start(installed, SavedState(), defaults, LogoCatalog())
        val some = Home.start(installed, SavedState(hidden = setOf("b")), defaults, LogoCatalog())

        assertEquals(false, none.showHiddenEntry)
        assertEquals(listOf("Arc", "Chrome"), some.grid.map { it.label })
        assertEquals(true, some.showHiddenEntry)
        assertEquals(listOf("Browser"), some.hiddenApps.map { it.label })
    }

    @Test
    fun `logo is custom override, then pack logo, then the app's own icon`() {
        val logos = LogoCatalog(
            custom = mapOf("jellyfin" to "custom/jellyfin"),
            pack = mapOf("jellyfin" to "pack/jellyfin_old", "netflix" to "pack/netflix"),
        )
        val installed = listOf(app("jellyfin", "Jellyfin"), app("netflix", "Netflix"), app("vlc", "VLC"))

        val home = Home.start(installed, SavedState(), defaults, logos)
        val logoOf = home.grid.associate { it.packageName to it.logo }

        assertEquals(Logo.Asset("custom/jellyfin"), logoOf["jellyfin"])
        assertEquals(Logo.Asset("pack/netflix"), logoOf["netflix"])
        assertEquals(Logo.AppIcon, logoOf["vlc"])
    }

    private fun homeWithDock(vararg dock: String, extra: List<String> = listOf("vlc")) =
        Home.start((dock.toList() + extra).map { app(it) }, SavedState(dock = dock.toList()), defaults, LogoCatalog())

    @Test
    fun `grid menu offers add or remove depending on whether the app is in the dock`() {
        val home = homeWithDock("netflix")

        assertEquals(listOf(Action.AddToDock, Action.Move, Action.Hide) + manage, home.menu("vlc", Place.Grid))
        assertEquals(listOf(Action.RemoveFromDock, Action.Move, Action.Hide) + manage, home.menu("netflix", Place.Grid))
    }

    @Test
    fun `dock menu offers move only when there's another app to move past`() {
        val home = homeWithDock("a", "b", "c")

        assertEquals(listOf(Action.Move, Action.RemoveFromDock) + manage, home.menu("a", Place.Dock))
        assertEquals(listOf(Action.Move, Action.RemoveFromDock) + manage, home.menu("c", Place.Dock))
        assertEquals(listOf(Action.RemoveFromDock) + manage, homeWithDock("solo").menu("solo", Place.Dock))
    }

    @Test
    fun `grid and hidden menus offer move only when there's another app on the page`() {
        val solo = Home.start(listOf(app("a"), app("h")), SavedState(hidden = setOf("h")), defaults, LogoCatalog())
        val two = Home.start(listOf(app("a"), app("h1"), app("h2")), SavedState(hidden = setOf("h1", "h2")), defaults, LogoCatalog())

        assertEquals(listOf(Action.AddToDock, Action.Hide) + manage, solo.menu("a", Place.Grid))
        assertEquals(listOf(Action.Unhide, Action.Move) + manage, two.menu("h1", Place.HiddenList))
    }

    @Test
    fun `hidden apps list offers unhide`() {
        val home = Home.start(listOf(app("x")), SavedState(hidden = setOf("x")), defaults, LogoCatalog())

        assertEquals(listOf(Action.Unhide) + manage, home.menu("x", Place.HiddenList))
    }

    @Test
    fun `adding to the dock puts the app at the end and keeps focus on it in the grid`() {
        val change = homeWithDock("a", "b").perform(Action.AddToDock, "vlc", Place.Grid)

        assertEquals(listOf("a", "b", "vlc"), change.home.dock.map { it.packageName })
        assertEquals(Focus.Grid("vlc"), change.focus)
    }

    @Test
    fun `removing from the dock moves focus to the next app, or the previous one at the end`() {
        val home = homeWithDock("a", "b", "c")

        val middle = home.perform(Action.RemoveFromDock, "b", Place.Dock)
        val last = home.perform(Action.RemoveFromDock, "c", Place.Dock)

        assertEquals(listOf("a", "c"), middle.home.dock.map { it.packageName })
        assertEquals(Focus.Dock("c"), middle.focus)
        assertEquals(Focus.Dock("b"), last.focus)
    }

    @Test
    fun `removing the only dock app sends focus to the grid`() {
        val change = homeWithDock("solo").perform(Action.RemoveFromDock, "solo", Place.Dock)

        assertEquals(emptyList(), change.home.dock)
        assertEquals(Focus.GridStart, change.focus)
    }

    @Test
    fun `removing from the dock via the grid keeps focus on the grid app`() {
        val change = homeWithDock("a", "b").perform(Action.RemoveFromDock, "a", Place.Grid)

        assertEquals(listOf("b"), change.home.dock.map { it.packageName })
        assertEquals(Focus.Grid("a"), change.focus)
    }

    @Test
    fun `each step swaps the moving app with its neighbour`() {
        val move = homeWithDock("a", "b", "c").startMove("b")

        assertEquals(listOf("b", "a", "c"), move.step(-1).order)
        assertEquals(listOf("a", "c", "b"), move.step(+1).order)
        assertEquals(listOf("b", "c", "a"), homeWithDock("a", "b", "c").startMove("a").step(1).step(1).order)
    }

    @Test
    fun `a move only offers the directions it can go, and stops at the ends`() {
        val move = homeWithDock("a", "b").startMove("a")

        assertEquals(false, move.canMoveLeft)
        assertEquals(true, move.canMoveRight)
        assertEquals(move, move.step(-1))
        assertEquals(true, move.step(1).canMoveLeft)
        assertEquals(false, move.step(1).canMoveRight)
    }

    @Test
    fun `nothing changes until a move is committed`() {
        val home = homeWithDock("a", "b", "c")
        val move = home.startMove("a").step(1).step(1)

        assertEquals(listOf("a", "b", "c"), home.dock.map { it.packageName })
        assertEquals(listOf("b", "c", "a"), home.withDockOrder(move.order).dock.map { it.packageName })
        assertEquals(Change(home, Focus.Dock("a")).focus, home.perform(Action.Move, "a", Place.Dock).focus)
    }

    @Test
    fun `a committed order that no longer matches the dock is ignored`() {
        val home = homeWithDock("a", "b", "c")

        assertEquals(listOf("a", "b", "c"), home.withDockOrder(listOf("c", "a")).dock.map { it.packageName })
        assertEquals(listOf("a", "b", "c"), home.withDockOrder(listOf("c", "a", "vlc")).dock.map { it.packageName })
    }

    @Test
    fun `hiding an app removes it from the dock and grid and focuses the next grid app`() {
        val installed = listOf(app("a", "Alpha"), app("b", "Beta"), app("c", "Gamma"))
        val home = Home.start(installed, SavedState(dock = listOf("b", "c")), defaults, LogoCatalog())

        val change = home.perform(Action.Hide, "b", Place.Grid)

        assertEquals(listOf("c"), change.home.dock.map { it.packageName })
        assertEquals(listOf("Alpha", "Gamma"), change.home.grid.map { it.label })
        assertEquals(listOf("Beta"), change.home.hiddenApps.map { it.label })
        assertEquals(Focus.Grid("c"), change.focus)
    }

    @Test
    fun `unhiding brings the app back to the grid without adding it to the dock`() {
        val installed = listOf(app("a", "Alpha"), app("b", "Beta"))
        val home = Home.start(installed, SavedState(hidden = setOf("b")), defaults, LogoCatalog())

        val change = home.perform(Action.Unhide, "b", Place.HiddenList)

        assertEquals(listOf("Alpha", "Beta"), change.home.grid.map { it.label })
        assertEquals(false, change.home.showHiddenEntry)
        assertEquals(emptyList(), change.home.dock)
        assertEquals(Focus.Grid("b"), change.focus)
    }

    @Test
    fun `home lands on the app last launched from the dock`() {
        val home = homeWithDock("a", "b", "c").launched("b", Place.Dock).launched("vlc", Place.Grid)

        assertEquals(Focus.Dock("b"), home.homeFocus)
    }

    @Test
    fun `launching an app keeps the same tile lists, so the UI has nothing to redraw`() {
        val home = homeWithDock("a", "b")
        val launched = home.launched("b", Place.Dock).launched("vlc", Place.Grid)

        assertSame(home.dock, launched.dock)
        assertSame(home.grid, launched.grid)
        assertSame(home.hiddenApps, launched.hiddenApps)
    }

    @Test
    fun `changing the dock after a launch still rebuilds the tiles`() {
        val launched = homeWithDock("a", "b").launched("b", Place.Dock)
        val changed = launched.perform(Action.RemoveFromDock, "a", Place.Dock).home

        assertEquals(listOf("b"), changed.dock.map { it.packageName })
        assertEquals(Focus.Dock("b"), changed.homeFocus)
    }

    @Test
    fun `coming back from an app returns to the tile it was opened from`() {
        val fromGrid = homeWithDock("a", "b").launched("b", Place.Dock).launched("vlc", Place.Grid)
        val fromDock = homeWithDock("a", "b").launched("vlc", Place.Grid).launched("b", Place.Dock)

        assertEquals(Focus.Grid("vlc"), fromGrid.returnFocus)
        assertEquals(Focus.Dock("b"), fromDock.returnFocus)
        // Pressing Home on the launcher still focuses the dock.
        assertEquals(Focus.Dock("b"), fromGrid.homeFocus)
    }

    @Test
    fun `coming back to an app opened from the hidden list returns to the hidden list`() {
        val home = homeWithDock("a").perform(Action.Hide, "vlc", Place.Grid).home.launched("vlc", Place.HiddenList)

        assertEquals(Focus.Hidden("vlc"), home.returnFocus)
    }

    @Test
    fun `coming back falls back to the dock when the opened app has moved or gone`() {
        val hiddenSince = homeWithDock("a").launched("vlc", Place.Grid).perform(Action.Hide, "vlc", Place.Grid).home
        val uninstalled = homeWithDock("a").launched("vlc", Place.Grid).reconcile(listOf(app("a")))

        assertEquals(Focus.Dock("a"), hiddenSince.returnFocus)
        assertEquals(Focus.Dock("a"), uninstalled.returnFocus)
        assertEquals(null, uninstalled.saved.lastOpened)
    }

    @Test
    fun `home falls back to the first dock app, or the grid when the dock is empty`() {
        val neverLaunched = homeWithDock("a", "b")
        val launchedThenRemoved = homeWithDock("a", "b").launched("b", Place.Dock)
            .perform(Action.RemoveFromDock, "b", Place.Dock).home

        assertEquals(Focus.Dock("a"), neverLaunched.homeFocus)
        assertEquals(Focus.Dock("a"), launchedThenRemoved.homeFocus)
        assertEquals(Focus.GridStart, homeWithDock().homeFocus)
    }

    @Test
    fun `missing apps drop out of the dock, grid and hidden list but keep their saved places`() {
        val home = Home.start(
            listOf(app("a"), app("b"), app("h")),
            SavedState(dock = listOf("a", "b"), hidden = setOf("h")),
            defaults, LogoCatalog(),
        )

        val after = home.reconcile(listOf(app("a")))

        assertEquals(listOf("a"), after.dock.map { it.packageName })
        assertEquals(listOf("a"), after.grid.map { it.packageName })
        assertEquals(false, after.showHiddenEntry)
        assertEquals(SavedState(dock = listOf("a", "b"), hidden = setOf("h")), after.saved)
        assertEquals(setOf("b", "h"), after.missing)
    }

    @Test
    fun `an app that comes back gets its dock place and hidden flag back`() {
        val home = Home.start(
            listOf(app("a"), app("b"), app("c"), app("h")),
            SavedState(dock = listOf("a", "b", "c"), hidden = setOf("h")),
            defaults, LogoCatalog(),
        )

        val back = home.reconcile(listOf(app("a"), app("c"))).reconcile(listOf(app("a"), app("b"), app("c"), app("h")))

        assertEquals(listOf("a", "b", "c"), back.dock.map { it.packageName })
        assertEquals(listOf("h"), back.hiddenApps.map { it.packageName })
        assertEquals(listOf("a", "b", "c"), back.grid.map { it.packageName })
    }

    @Test
    fun `forgotten apps come back in the grid but never in the dock`() {
        val home = Home.start(
            listOf(app("a"), app("b"), app("h")),
            SavedState(dock = listOf("a", "b"), hidden = setOf("h")),
            defaults, LogoCatalog(),
        )

        val removed = home.reconcile(listOf(app("a"))).forget(setOf("b", "h"))
        val reinstalled = removed.reconcile(listOf(app("a"), app("b"), app("h"), app("new")))

        assertEquals(SavedState(dock = listOf("a")), removed.saved)
        assertEquals(listOf("a"), reinstalled.dock.map { it.packageName })
        assertEquals(listOf("a", "b", "h", "new"), reinstalled.grid.map { it.packageName })
    }

    @Test
    fun `forgetting an app that is installed, or not saved, changes nothing`() {
        val home = homeWithDock("a", "b")

        assertSame(home, home.forget(setOf("a")))
        assertSame(home, home.forget(setOf("never-seen")))
    }

    @Test
    fun `losing the focused app focuses the next shown app, else the previous one`() {
        val before = Home.start(listOf(app("a"), app("b"), app("c"), app("d")), SavedState(dock = listOf("a", "b", "c")), defaults, LogoCatalog())

        val withoutB = before.reconcile(listOf(app("a"), app("c"), app("d")))
        val withoutBC = before.reconcile(listOf(app("a"), app("d")))
        val withoutD = before.reconcile(listOf(app("a"), app("b"), app("c")))

        assertEquals(Focus.Dock("c"), withoutB.focusAfterLosing("b", Place.Dock, before))
        assertEquals(Focus.Grid("c"), withoutB.focusAfterLosing("b", Place.Grid, before))
        assertEquals(Focus.Dock("a"), withoutBC.focusAfterLosing("b", Place.Dock, before))
        assertEquals(Focus.Grid("c"), withoutD.focusAfterLosing("d", Place.Grid, before))
    }

    @Test
    fun `losing the focused app does nothing while it is still shown`() {
        val before = homeWithDock("a", "b")

        assertEquals(null, before.reconcile(listOf(app("a"), app("b"), app("vlc"))).focusAfterLosing("a", Place.Dock, before))
    }

    @Test
    fun `losing the last app on a page falls back to the grid start, or home focus for the dock`() {
        val before = Home.start(listOf(app("a"), app("h")), SavedState(dock = listOf("a"), hidden = setOf("h")), defaults, LogoCatalog())
        val after = before.reconcile(emptyList())

        assertEquals(Focus.GridStart, after.focusAfterLosing("a", Place.Dock, before))
        assertEquals(Focus.GridStart, after.focusAfterLosing("a", Place.Grid, before))
        assertEquals(Focus.GridStart, after.focusAfterLosing("h", Place.HiddenList, before))
    }

    @Test
    fun `losing a hidden app focuses its hidden neighbour`() {
        val before = Home.start(listOf(app("a"), app("h1"), app("h2")), SavedState(hidden = setOf("h1", "h2")), defaults, LogoCatalog())

        assertEquals(Focus.Hidden("h2"), before.reconcile(listOf(app("a"), app("h2"))).focusAfterLosing("h1", Place.HiddenList, before))
    }

    @Test
    fun `moving on the grid saves an order, and the grid keeps it`() {
        val home = Home.start(listOf(app("a"), app("b"), app("c"), app("d")), SavedState(), defaults, LogoCatalog())
        val move = home.startMove("d", Place.Grid, columns = 2).step(-1).step(-1)

        val moved = home.withOrder(move)

        assertEquals(false, home.hasCustomOrder)
        assertEquals(listOf("a", "d", "b", "c"), moved.grid.map { it.packageName })
        assertEquals(true, moved.hasCustomOrder)
        assertEquals(listOf("a", "d", "b", "c"), moved.saved.appOrder)
    }

    @Test
    fun `moving a row up or down keeps the column, and the apps between shift by one`() {
        val move = TileMove("e", listOf("a", "b", "c", "d", "e", "f", "g"), Place.Grid, columns = 3)

        assertEquals(listOf("a", "e", "b", "c", "d", "f", "g"), move.stepRow(-1).order)
        assertEquals(listOf("a", "b", "c", "d", "f", "g", "e"), move.stepRow(1).order)
        assertEquals(true, move.canMoveUp)
        assertEquals(false, move.stepRow(-1).canMoveUp)
        assertEquals(false, move.stepRow(1).canMoveDown)
        assertEquals(move.stepRow(-1), move.stepRow(-1).stepRow(-1))
    }

    @Test
    fun `the dock only moves sideways`() {
        val move = homeWithDock("a", "b", "c").startMove("b")

        assertEquals(false, move.canMoveUp)
        assertEquals(false, move.canMoveDown)
        assertEquals(move, move.stepRow(1))
    }

    @Test
    fun `moving on the hidden page leaves the grid order alone, and unhiding returns an app to its place`() {
        val home = Home.start(
            listOf(app("a"), app("b"), app("h1"), app("h2")),
            SavedState(hidden = setOf("h1", "h2"), appOrder = listOf("h1", "b", "h2", "a")),
            defaults, LogoCatalog(),
        )

        val moved = home.withOrder(home.startMove("h2", Place.HiddenList, columns = 5).step(-1))

        assertEquals(listOf("h2", "h1"), moved.hiddenApps.map { it.packageName })
        assertEquals(listOf("b", "a"), moved.grid.map { it.packageName })
        assertEquals(listOf("h2", "b", "h1", "a"), moved.saved.appOrder)
        assertEquals(listOf("b", "h1", "a"), moved.perform(Action.Unhide, "h1", Place.HiddenList).home.grid.map { it.packageName })
    }

    @Test
    fun `with a custom order new installs go at the end, A to Z among themselves`() {
        val home = Home.start(listOf(app("b"), app("a")), SavedState(appOrder = listOf("b", "a")), defaults, LogoCatalog())

        val after = home.reconcile(listOf(app("b"), app("a"), app("zz"), app("c")))

        assertEquals(listOf("b", "a", "c", "zz"), after.grid.map { it.packageName })
        assertEquals(listOf("b", "a", "c", "zz"), after.saved.appOrder)
    }

    @Test
    fun `without a custom order the grid stays A to Z and nothing is saved`() {
        val home = Home.start(listOf(app("b"), app("a")), SavedState(), defaults, LogoCatalog())

        val after = home.reconcile(listOf(app("b"), app("a"), app("c")))

        assertEquals(listOf("a", "b", "c"), after.grid.map { it.packageName })
        assertEquals(emptyList(), after.saved.appOrder)
    }

    @Test
    fun `a missing app keeps its place in the order, and is dropped once forgotten`() {
        val home = Home.start(listOf(app("a"), app("b"), app("c")), SavedState(appOrder = listOf("c", "b", "a")), defaults, LogoCatalog())

        val missing = home.reconcile(listOf(app("a"), app("c")))
        val back = missing.reconcile(listOf(app("a"), app("b"), app("c")))

        assertEquals(setOf("b"), missing.missing)
        assertEquals(listOf("c", "b", "a"), back.grid.map { it.packageName })
        assertEquals(listOf("c", "a"), missing.forget(setOf("b")).saved.appOrder)
    }

    @Test
    fun `a move that leaves the apps A to Z saves no custom order`() {
        val home = Home.start(listOf(app("a"), app("b"), app("c")), SavedState(), defaults, LogoCatalog())

        val unmoved = home.withOrder(home.startMove("b", Place.Grid, columns = 2))
        val moved = home.withOrder(home.startMove("c", Place.Grid, columns = 2).step(-1))
        val movedBack = moved.withOrder(moved.startMove("c", Place.Grid, columns = 2).step(1))

        assertEquals(false, unmoved.hasCustomOrder)
        assertEquals(true, moved.hasCustomOrder)
        assertEquals(false, movedBack.hasCustomOrder)
        assertEquals(listOf("a", "b", "c"), movedBack.grid.map { it.packageName })
    }

    @Test
    fun `a saved order that is A to Z anyway is dropped on start`() {
        val home = Home.start(listOf(app("a"), app("b"), app("c")), SavedState(appOrder = listOf("a", "b", "c")), defaults, LogoCatalog())

        assertEquals(false, home.hasCustomOrder)
        assertEquals(listOf("a", "b", "c"), home.grid.map { it.packageName })
    }

    @Test
    fun `sorting A to Z drops the custom order`() {
        val home = Home.start(listOf(app("a"), app("b")), SavedState(appOrder = listOf("b", "a")), defaults, LogoCatalog())

        val sorted = home.sortedAlphabetically()

        assertEquals(listOf("a", "b"), sorted.grid.map { it.packageName })
        assertEquals(false, sorted.hasCustomOrder)
        assertSame(sorted, sorted.sortedAlphabetically())
    }

    @Test
    fun `a finished move is ignored if the page's apps changed meanwhile`() {
        val home = Home.start(listOf(app("a"), app("b"), app("c")), SavedState(), defaults, LogoCatalog())
        val move = home.startMove("c", Place.Grid, columns = 5).step(-1)

        val changed = home.reconcile(listOf(app("a"), app("b")))

        assertSame(changed, changed.withOrder(move))
    }

    @Test
    fun `move from the grid or hidden menu keeps focus on that page`() {
        val home = Home.start(listOf(app("a"), app("b"), app("h1"), app("h2")), SavedState(hidden = setOf("h1", "h2")), defaults, LogoCatalog())

        assertEquals(Focus.Grid("a"), home.perform(Action.Move, "a", Place.Grid).focus)
        assertEquals(Focus.Hidden("h1"), home.perform(Action.Move, "h1", Place.HiddenList).focus)
    }

    @Test
    fun `saved state mentioning missing apps keeps them but shows only installed ones`() {
        val home = Home.start(listOf(app("a")), SavedState(dock = listOf("gone", "a"), lastLaunched = "gone"), defaults, LogoCatalog())

        assertEquals(SavedState(dock = listOf("gone", "a")), home.saved)
        assertEquals(listOf("a"), home.dock.map { it.packageName })
        assertEquals(Focus.Dock("a"), home.homeFocus)
        assertEquals(listOf(Action.RemoveFromDock) + manage, home.menu("a", Place.Dock))
    }

    @Test
    fun `moving dock apps leaves a missing app in its slot`() {
        val home = Home.start(listOf(app("a"), app("c")), SavedState(dock = listOf("a", "gone", "c")), defaults, LogoCatalog())
        val move = home.startMove("a").step(1)

        assertEquals(listOf("c", "a"), move.order)
        assertEquals(listOf("c", "gone", "a"), home.withDockOrder(move.order).saved.dock)
    }

    @Test
    fun `removing a dock app focuses its shown neighbour, skipping missing ones`() {
        val home = Home.start(listOf(app("a"), app("c")), SavedState(dock = listOf("a", "gone", "c")), defaults, LogoCatalog())

        assertEquals(Focus.Dock("c"), home.perform(Action.RemoveFromDock, "a", Place.Dock).focus)
    }

    @Test
    fun `an action on an app that is no longer installed changes nothing`() {
        val home = homeWithDock("a", "b")

        val change = home.perform(Action.AddToDock, "gone", Place.Grid)

        assertSame(home, change.home)
        assertEquals(Focus.Dock("a"), change.focus)
    }

    @Test
    fun `a saved dock that lists an app twice shows it once`() {
        val home = Home.start(listOf(app("a"), app("b")), SavedState(dock = listOf("a", "b", "a")), defaults, LogoCatalog())

        assertEquals(listOf("a", "b"), home.dock.map { it.packageName })
    }

    @Test
    fun `apps with the same label are ordered by package name`() {
        val home = Home.start(listOf(app("z", "Settings"), app("a", "Settings")), SavedState(), defaults, LogoCatalog())

        assertEquals(listOf("a", "z"), home.grid.map { it.packageName })
    }

    @Test
    fun `app info and uninstall leave the launcher state and focus untouched`() {
        val home = homeWithDock("a", "b")

        val info = home.perform(Action.AppInfo, "b", Place.Dock)
        val uninstall = home.perform(Action.Uninstall, "vlc", Place.Grid)

        assertEquals(home.saved, info.home.saved)
        assertEquals(Focus.Dock("b"), info.focus)
        assertEquals(home.saved, uninstall.home.saved)
        assertEquals(Focus.Grid("vlc"), uninstall.focus)
    }

    @Test
    fun `switching icon packs changes the logos and nothing else`() {
        val installed = listOf(app("netflix"), app("vlc"))
        val home = Home.start(installed, SavedState(dock = listOf("vlc", "netflix")), defaults, LogoCatalog())

        val withPack = home.reconcile(installed, LogoCatalog(pack = mapOf("netflix" to "netflix_logo")))

        assertEquals(Logo.Asset("netflix_logo"), withPack.dock.single { it.packageName == "netflix" }.logo)
        assertEquals(Logo.AppIcon, withPack.dock.single { it.packageName == "vlc" }.logo)
        assertEquals(home.saved, withPack.saved)
    }
}
