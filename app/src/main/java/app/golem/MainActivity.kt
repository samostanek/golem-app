package app.golem

import android.appwidget.AppWidgetManager
import android.content.ComponentName
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.List
import androidx.compose.material.icons.filled.Bolt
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
import app.golem.ui.SignalScreen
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
        val repo = AppGraph.get(this).shots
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

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        navController?.handleDeepLink(intent) // widget tap while the app is open
    }

    companion object {
        /** golem://shot/N opens a shot (used by the widget). */
        fun shotUri(n: Int): Uri = Uri.parse("golem://shot/$n")
    }
}

private object Routes {
    const val LATEST = "latest"
    const val SHOTS = "shots"
    const val SHOT = "shot/{n}"
    const val MODULE = "module/{n}/{id}"
    const val FOLDER = "folder?path={path}"
    const val TEXT = "text?path={path}"
    const val SIGNAL = "signal?path={path}"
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
            file = { f ->
                when {
                    f.kind == FileKind.DIRECTORY -> nav.navigate("folder?path=${Uri.encode(f.path)}")
                    f.kind == FileKind.CSV -> nav.navigate("signal?path=${Uri.encode(f.path)}")
                    f.kind.isText && (f.sizeBytes ?: 0) < 8L * 1024 * 1024 -> nav.navigate("text?path=${Uri.encode(f.path)}")
                    else -> openInBrowser(context, f.url)
                }
            },
        )
    }
    val topLevel = entry?.destination?.route in setOf(Routes.LATEST, Routes.SHOTS)
    Scaffold(
        bottomBar = {
            if (topLevel) NavigationBar {
                listOf(Triple(Routes.LATEST, "Latest", Icons.Filled.Bolt), Triple(Routes.SHOTS, "Shots", Icons.AutoMirrored.Filled.List))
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
        Box(Modifier.fillMaxSize().padding(bottom = if (topLevel) padding.calculateBottomPadding() else androidx.compose.ui.unit.Dp(0f))) {
            NavHost(nav, startDestination = Routes.LATEST) {
                composable(Routes.LATEST) { LatestScreen(repo, actions, addWidget) }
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
                composable(Routes.SIGNAL) { SignalScreen(it.arguments?.getString("path").orEmpty(), repo, actions) }
            }
        }
    }
}
