package com.asmr.player.ui.nav

import android.content.Intent
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Home
import androidx.compose.material.icons.rounded.LibraryMusic
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.navigation.NavType
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import androidx.navigation.navArgument
import com.asmr.player.AsmrApp
import com.asmr.player.data.prefs.AppSettings
import com.asmr.player.data.translate.TranslationProvider
import com.asmr.player.data.remote.BaseUrl
import com.asmr.player.data.remote.SourceMode
import com.asmr.player.player.PlayerConnection
import com.asmr.player.ui.LocalApp
import com.asmr.player.ui.VmFactory
import com.asmr.player.ui.components.LocalCoverResolver
import com.asmr.player.ui.components.LocalMetaTranslations
import com.asmr.player.ui.components.resolveCoverWithCache
import com.asmr.player.ui.components.MiniPlayer
import com.asmr.player.ui.screens.detail.DetailScreen
import com.asmr.player.ui.screens.home.HomeScreen
import com.asmr.player.ui.screens.library.LibraryScreen
import com.asmr.player.ui.screens.moon.MoonVerifyActivity
import com.asmr.player.ui.screens.player.PlayerScreen
import com.asmr.player.ui.screens.search.SearchScreen
import com.asmr.player.ui.screens.settings.SettingsScreen
import com.asmr.player.ui.theme.Coral
import com.asmr.player.ui.theme.Ink
import com.asmr.player.ui.theme.InkRaised
import com.asmr.player.ui.theme.TextSecondary
import kotlinx.coroutines.launch

object Routes {
    const val HOME = "home"
    const val SEARCH = "search"
    const val SEARCH_TAG = "search/{keyword}"
    const val LIBRARY = "library"
    const val SETTINGS = "settings"
    const val PLAYER = "player"
    const val DETAIL = "work/{workId}"

    fun detail(workId: Long): String = "work/$workId"

    fun search(keyword: String): String = "search/${java.net.URLEncoder.encode(keyword, "UTF-8").replace("+", "%20")}"
}

@Composable
fun AppRoot(app: AsmrApp) {
    val settings by app.settings.settings.collectAsStateWithLifecycle(initialValue = AppSettings())
    val playerState by PlayerConnection.state.collectAsStateWithLifecycle()
    val navController = rememberNavController()
    val backStackEntry by navController.currentBackStackEntryAsState()
    val route = backStackEntry?.destination?.route
    val scope = rememberCoroutineScope()
    val mode by app.asmr.mode.collectAsStateWithLifecycle(initialValue = SourceMode.DIRECT)
    val metaTranslations by app.library.metaTranslations.collectAsStateWithLifecycle(initialValue = emptyMap())
    val baseUrl = BaseUrl.normalize(settings.baseUrl)
    val context = LocalContext.current
    val resolveCover = remember(mode, baseUrl, context) {
        { path: String? -> resolveCoverWithCache(context, path, baseUrl, mode) }
    }

    LaunchedEffect(settings.translationProvider) {
        if (settings.translationProvider == TranslationProvider.FIREFOX.id && !settings.autoTranslateJapanese) {
            app.settings.setAutoTranslateJapanese(true)
        }
    }

    CompositionLocalProvider(
        LocalApp provides app,
        LocalCoverResolver provides resolveCover,
        LocalMetaTranslations provides metaTranslations,
    ) {
        Scaffold(
                containerColor = Ink,
                contentWindowInsets = WindowInsets(0, 0, 0, 0),
                bottomBar = {
                    if (route != Routes.PLAYER) {
                        Column(modifier = Modifier.background(InkRaised)) {
                            MiniPlayer(
                                state = playerState,
                                onOpen = {
                                    navController.navigate(Routes.PLAYER) { launchSingleTop = true }
                                },
                                onToggle = { scope.launch { PlayerConnection.togglePlay() } },
                                onNext = { scope.launch { PlayerConnection.next() } },
                                maskSensitive = settings.blurNsfw,
                            )
                            BottomBar(
                                currentRoute = route,
                                onSelect = { destination ->
                                    navController.navigate(destination) {
                                        popUpTo(Routes.HOME) { saveState = true }
                                        launchSingleTop = true
                                        restoreState = true
                                    }
                                },
                            )
                        }
                    }
                },
            ) { innerPadding ->
                val contentPadding = PaddingValues(bottom = innerPadding.calculateBottomPadding())
                NavHost(
                    navController = navController,
                    startDestination = Routes.HOME,
                    modifier = Modifier.statusBarsPadding(),
                ) {
                    composable(Routes.HOME) {
                        HomeScreen(
                            viewModel = viewModel(factory = VmFactory.home(app)),
                            blurNsfw = settings.blurNsfw,
                            onOpenWork = { navController.navigate(Routes.detail(it)) },
                            onOpenSettings = { navController.navigate(Routes.SETTINGS) { launchSingleTop = true } },
                            onOpenMoonVerify = {
                                context.startActivity(Intent(context, MoonVerifyActivity::class.java))
                            },
                            contentPadding = contentPadding,
                        )
                    }
                    composable(Routes.SEARCH) {
                        SearchScreen(
                            viewModel = viewModel(factory = VmFactory.search(app)),
                            blurNsfw = settings.blurNsfw,
                            onOpenWork = { navController.navigate(Routes.detail(it)) },
                            contentPadding = contentPadding,
                        )
                    }
                    composable(Routes.LIBRARY) {
                        LibraryScreen(
                            viewModel = viewModel(factory = VmFactory.library(app)),
                            contentPadding = contentPadding,
                            onOpenWork = { navController.navigate(Routes.detail(it)) },
                            onOpenPlayer = { navController.navigate(Routes.PLAYER) { launchSingleTop = true } },
                            blurNsfw = settings.blurNsfw,
                        )
                    }
                    composable(Routes.SETTINGS) {
                        SettingsScreen(
                            viewModel = viewModel(factory = VmFactory.settings(app)),
                            onOpenMoonVerify = {
                                context.startActivity(Intent(context, MoonVerifyActivity::class.java))
                            },
                            contentPadding = contentPadding,
                            onBack = {
                                if (!navController.popBackStack()) {
                                    navController.navigate(Routes.HOME) { launchSingleTop = true }
                                }
                            },
                        )
                    }
                    composable(
                        route = Routes.DETAIL,
                        arguments = listOf(navArgument("workId") { type = NavType.LongType }),
                    ) { entry ->
                        val workId = entry.arguments?.getLong("workId") ?: 0L
                        DetailScreen(
                            viewModel = viewModel(
                                key = "detail-$workId",
                                factory = VmFactory.detail(app, workId),
                            ),
                            blurNsfw = settings.blurNsfw,
                            onBack = { navController.popBackStack() },
                            onTagClick = { tag -> navController.navigate(Routes.search(tag)) },
                            contentPadding = contentPadding,
                        )
                    }
                    composable(
                        route = Routes.SEARCH_TAG,
                        arguments = listOf(navArgument("keyword") { type = NavType.StringType }),
                    ) { entry ->
                        SearchScreen(
                            viewModel = viewModel(factory = VmFactory.search(app)),
                            blurNsfw = settings.blurNsfw,
                            onOpenWork = { navController.navigate(Routes.detail(it)) },
                            contentPadding = contentPadding,
                            initialQuery = entry.arguments?.getString("keyword").orEmpty(),
                        )
                    }
                    composable(Routes.PLAYER) {
                        PlayerScreen(
                            viewModel = viewModel(factory = VmFactory.player(app)),
                            sleepFade = settings.sleepFade,
                            floatingLyrics = settings.floatingLyrics,
                            subtitleSize = settings.subtitleSize,
                            subtitleAlpha = settings.subtitleAlpha,
                            subtitleColor = settings.subtitleColor,
                            maskSensitive = settings.blurNsfw,
                            onBack = { navController.popBackStack() },
                            onOpenWork = { navController.navigate(Routes.detail(it)) },
                            onSearch = { navController.navigate(Routes.search(it)) },
                        )
                    }
                }
            }
        }
    }

private data class NavItem(
    val route: String,
    val label: String,
    val icon: ImageVector,
)

@Composable
private fun BottomBar(currentRoute: String?, onSelect: (String) -> Unit) {
    val items = listOf(
        NavItem(Routes.HOME, "首页", Icons.Rounded.Home),
        NavItem(Routes.SEARCH, "搜索", Icons.Rounded.Search),
        NavItem(Routes.LIBRARY, "音乐库", Icons.Rounded.LibraryMusic),
        NavItem(Routes.SETTINGS, "设置", Icons.Rounded.Settings),
    )
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .navigationBarsPadding()
            .padding(horizontal = 10.dp, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        items.forEach { item ->
            // search/{keyword} 也应高亮搜索页；其余 tab 仍按完整 route 精确匹配。
            val selected = if (item.route == Routes.SEARCH) {
                currentRoute?.startsWith(Routes.SEARCH) == true
            } else {
                currentRoute == item.route
            }
            Column(
                modifier = Modifier
                    .weight(1f)
                    .clip(RoundedCornerShape(14.dp))
                    .clickable { onSelect(item.route) }
                    .padding(vertical = 6.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Icon(
                    imageVector = item.icon,
                    contentDescription = item.label,
                    tint = if (selected) Coral else TextSecondary,
                    modifier = Modifier.size(22.dp),
                )
                Spacer(Modifier.height(3.dp))
                Text(
                    text = item.label,
                    style = MaterialTheme.typography.labelSmall,
                    color = if (selected) Coral else TextSecondary,
                )
            }
        }
    }
}
