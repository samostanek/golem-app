package app.golem

import android.appwidget.AppWidgetManager
import android.content.ComponentName
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.launch
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.List
import androidx.compose.material.icons.filled.Bolt
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.Icon
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.navigation.NavDestination.Companion.hierarchy
import androidx.navigation.NavGraph.Companion.findStartDestination
import androidx.navigation.NavHostController
import androidx.navigation.NavType
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import androidx.navigation.navArgument
import androidx.navigation.navDeepLink
import app.golem.core.FileKind
import app.golem.data.AppGraph
import app.golem.ui.FolderScreen
import app.golem.ui.GolemTheme
import app.golem.ui.LatestScreen
import app.golem.ui.ModuleScreen
import app.golem.ui.Nav
import app.golem.ui.ShotScreen
import app.golem.ui.ShotsScreen
import app.golem.ui.HtmlScreen
import app.golem.ui.ImageScreen
import app.golem.ui.NotebookScreen
import app.golem.ui.PdfScreen
import app.golem.ui.PlotScreen
import app.golem.ui.SettingsScreen
import app.golem.ui.LiveScreen
import app.golem.ui.SshSettingsScreen
import app.golem.ui.TextScreen
import app.golem.ui.openInBrowser
import app.golem.widget.GolemWidgetReceiver
import app.golem.widget.RefreshWorker

class MainActivity : ComponentActivity() {
    private var navController: NavHostController? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        RefreshWorker.schedulePeriodic(this)
        app.golem.notify.Notifier.createChannels(this)
        askForNotificationsOnce()
        val graph = AppGraph.get(this)
        coil.Coil.setImageLoader(graph.imageLoader)
        val repo = graph.shots
        val awm = getSystemService(AppWidgetManager::class.java)
        val addWidget = if (awm?.isRequestPinAppWidgetSupported == true) {
            { awm.requestPinAppWidget(ComponentName(this, GolemWidgetReceiver::class.java), null, null); Unit }
        } else null
        setContent {
            GolemTheme {
                val nav = rememberNavController().also { navController = it }
                AppNav(nav, repo, addWidget)
            }
        }
    }

    private val notificationPermission =
        registerForActivityResult(androidx.activity.result.contract.ActivityResultContracts.RequestPermission()) { granted ->
            // Now that notifications may be posted, start watching if a session is open.
            if (granted) lifecycleScope.launch { app.golem.notify.Watcher.periodic(this@MainActivity) }
        }

    /** Notifications are on by default; Android 13+ needs the user's permission once. */
    private fun askForNotificationsOnce() {
        if (android.os.Build.VERSION.SDK_INT < 33 || app.golem.notify.Notifier.canPost(this)) return
        val prefs = getSharedPreferences("app", MODE_PRIVATE)
        if (prefs.getBoolean("asked_notifications", false)) return
        prefs.edit().putBoolean("asked_notifications", true).apply()
        notificationPermission.launch(android.Manifest.permission.POST_NOTIFICATIONS)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        navController?.handleDeepLink(intent) // widget tap while the app is open
    }

    companion object {
        /** golem://shot/N opens a shot (used by the widget and notifications). */
        fun shotUri(n: Int): Uri = Uri.parse("golem://shot/$n")

        /** golem://live opens the live monitor. */
        fun liveUri(): Uri = Uri.parse("golem://live")
    }
}

private object Routes {
    const val LATEST = "latest"
    const val SHOTS = "shots"
    const val SHOT = "shot/{n}"
    const val MODULE = "module/{n}/{id}"
    const val FOLDER = "folder?path={path}"
    const val TEXT = "text?path={path}"
    const val PLOT = "plot?paths={paths}"
    const val SERIES = "series?n={n}&module={module}&id={id}"
    const val IMAGE = "image?path={path}"
    const val HTML = "html?path={path}"
    const val NOTEBOOK = "notebook?path={path}"
    const val PDF = "pdf?path={path}"
    const val SETTINGS = "settings"
    const val LIVE = "live"
    const val SSH = "ssh"
}

@Composable
private fun AppNav(nav: NavHostController, repo: app.golem.data.ShotRepository, addWidget: (() -> Unit)?) {
    val entry by nav.currentBackStackEntryAsState()
    val context = androidx.compose.ui.platform.LocalContext.current
    val actions = remember(nav) {
        Nav(
            back = { if (!nav.popBackStack()) nav.navigate(Routes.LATEST) },
            shot = { n -> nav.navigate("shot/$n") },
            replaceShot = { n -> if (n > 0) nav.navigate("shot/$n") { popUpTo(Routes.SHOT) { inclusive = true } } },
            module = { n, id -> nav.navigate("module/$n/${Uri.encode(id)}") },
            folder = { path -> nav.navigate("folder?path=${Uri.encode(path)}") },
            plot = { paths -> nav.navigate("plot?paths=${Uri.encode(paths.joinToString("|"))}") },
            series = { n, module, id -> nav.navigate("series?n=$n&module=${Uri.encode(module)}&id=${Uri.encode(id)}") },
            live = { nav.navigate(Routes.LIVE) },
            sshSettings = { nav.navigate(Routes.SSH) },
            file = { f ->
                fun open(route: String) = nav.navigate("$route?path=${Uri.encode(f.path)}")
                when (f.kind) {
                    FileKind.DIRECTORY -> open("folder")
                    FileKind.CSV -> nav.navigate("plot?paths=${Uri.encode(f.path)}")
                    FileKind.IMAGE -> open("image")
                    FileKind.HTML -> open("html")
                    FileKind.NOTEBOOK -> open("notebook")
                    FileKind.PDF -> open("pdf")
                    else -> if (f.kind.isText && (f.sizeBytes ?: 0) < 8L * 1024 * 1024) open("text") else openInBrowser(context, f.url)
                }
            },
        )
    }
    val topLevel = entry?.destination?.route in setOf(Routes.LATEST, Routes.SHOTS, Routes.SETTINGS)
    Scaffold(
        bottomBar = {
            if (topLevel) NavigationBar {
                listOf(
                    Triple(Routes.LATEST, "Latest", Icons.Filled.Bolt),
                    Triple(Routes.SHOTS, "Shots", Icons.AutoMirrored.Filled.List),
                    Triple(Routes.SETTINGS, "Settings", Icons.Filled.Settings),
                )
                    .forEach { (route, label, icon) ->
                        NavigationBarItem(
                            selected = entry?.destination?.hierarchy?.any { it.route == route } == true,
                            onClick = {
                                nav.navigate(route) {
                                    popUpTo(nav.graph.findStartDestination().id) { saveState = true }
                                    launchSingleTop = true
                                    restoreState = true
                                }
                            },
                            icon = { Icon(icon, null) },
                            label = { Text(label) },
                        )
                    }
            }
        },
    ) { padding ->
        // The bottom buttons already cover the system navigation bar: mark that space as used, or
        // each screen's own Scaffold pads for it again (a blank strip above the buttons).
        val bottom = androidx.compose.foundation.layout.PaddingValues(
            bottom = if (topLevel) padding.calculateBottomPadding() else androidx.compose.ui.unit.Dp(0f),
        )
        Box(Modifier.fillMaxSize().padding(bottom).consumeWindowInsets(bottom)) {
            NavHost(nav, startDestination = Routes.LATEST) {
                composable(Routes.LATEST) { LatestScreen(repo, actions) }
                composable(Routes.SETTINGS) { SettingsScreen(addWidget, actions) }
                composable(Routes.LIVE, deepLinks = listOf(navDeepLink { uriPattern = "golem://live" })) { LiveScreen(actions, actions.sshSettings) }
                composable(Routes.SSH) { SshSettingsScreen(actions) }
                composable(Routes.SHOTS) { ShotsScreen(repo, actions) }
                composable(
                    Routes.SHOT,
                    arguments = listOf(navArgument("n") { type = NavType.IntType }),
                    deepLinks = listOf(navDeepLink { uriPattern = "golem://shot/{n}" }),
                ) { ShotScreen(it.arguments!!.getInt("n"), repo, actions) }
                composable(Routes.MODULE, arguments = listOf(navArgument("n") { type = NavType.IntType })) {
                    ModuleScreen(it.arguments!!.getInt("n"), it.arguments!!.getString("id")!!, repo, actions)
                }
                composable(Routes.FOLDER) { FolderScreen(it.arguments?.getString("path").orEmpty(), repo, actions) }
                composable(Routes.TEXT) { TextScreen(it.arguments?.getString("path").orEmpty(), repo, actions) }
                composable(Routes.PLOT) { PlotScreen(it.arguments?.getString("paths").orEmpty().split('|').filter(String::isNotEmpty), repo, actions) }
                composable(Routes.SERIES) {
                    val a = it.arguments
                    app.golem.ui.SeriesPlotScreen(
                        a?.getString("n")?.toIntOrNull() ?: 0, a?.getString("module").orEmpty(), a?.getString("id").orEmpty(), repo, actions,
                    )
                }
                composable(Routes.IMAGE) { ImageScreen(it.arguments?.getString("path").orEmpty(), actions) }
                composable(Routes.HTML) { HtmlScreen(it.arguments?.getString("path").orEmpty(), actions) }
                composable(Routes.NOTEBOOK) { NotebookScreen(it.arguments?.getString("path").orEmpty(), repo, actions) }
                composable(Routes.PDF) { PdfScreen(it.arguments?.getString("path").orEmpty(), actions) }
            }
        }
    }
}
