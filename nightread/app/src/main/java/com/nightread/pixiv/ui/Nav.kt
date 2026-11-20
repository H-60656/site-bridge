package com.nightread.pixiv.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Bookmarks
import androidx.compose.material.icons.outlined.Explore
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.navigation.NavHostController
import androidx.navigation.NavType
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import androidx.navigation.navArgument

private data class Tab(val route: String, val label: String, val icon: ImageVector)

private val tabs = listOf(
    Tab("shelf", "书架", Icons.Outlined.Bookmarks),
    Tab("discover", "发现", Icons.Outlined.Explore),
    Tab("search", "搜索", Icons.Outlined.Search),
    Tab("settings", "设置", Icons.Outlined.Settings),
)

@Composable
fun NightReadApp(navController: NavHostController = rememberNavController()) {
    val backStack by navController.currentBackStackEntryAsState()
    val route = backStack?.destination?.route.orEmpty()
    val showTabs = tabs.any { route == it.route }

    Scaffold(
        bottomBar = {
            if (showTabs) {
                NavigationBar(containerColor = MaterialTheme.colorScheme.surface) {
                    tabs.forEach { tab ->
                        NavigationBarItem(
                            selected = route == tab.route,
                            onClick = {
                                if (route != tab.route) {
                                    navController.navigate(tab.route) {
                                        popUpTo("shelf") { inclusive = false }
                                        launchSingleTop = true
                                    }
                                }
                            },
                            icon = { Icon(tab.icon, contentDescription = tab.label) },
                            label = { Text(tab.label) },
                        )
                    }
                }
            }
        },
    ) { padding ->
        Column(Modifier.fillMaxSize().padding(bottom = padding.calculateBottomPadding())) {
            NavHost(navController = navController, startDestination = "shelf") {
                composable("shelf") { ShelfScreen(navController) }
                composable("discover") { DiscoverScreen(navController) }
                composable("search") { SearchScreen(navController) }
                composable("settings") { SettingsScreen(navController) }
                composable("downloads") { DownloadsScreen(navController) }
                composable("advanced") { AdvancedSettingsScreen(navController) }
                composable("login") { LoginScreen(navController) }
                composable(
                    "author/{userId}?name={name}",
                    arguments = listOf(
                        navArgument("userId") { type = NavType.LongType },
                        navArgument("name") { type = NavType.StringType; defaultValue = "" },
                    ),
                ) { entry ->
                    AuthorScreen(
                        navController,
                        entry.arguments?.getLong("userId") ?: 0L,
                        android.net.Uri.decode(entry.arguments?.getString("name") ?: ""),
                    )
                }
                composable(
                    "series/{seriesId}?title={title}",
                    arguments = listOf(
                        navArgument("seriesId") { type = NavType.LongType },
                        navArgument("title") { type = NavType.StringType; defaultValue = "" },
                    ),
                ) { entry ->
                    SeriesScreen(
                        navController,
                        entry.arguments?.getLong("seriesId") ?: 0L,
                        android.net.Uri.decode(entry.arguments?.getString("title") ?: ""),
                    )
                }
                composable("detail/{id}", arguments = listOf(navArgument("id") { type = NavType.LongType })) { entry ->
                    val id = entry.arguments?.getLong("id") ?: 0L
                    DetailScreen(navController, id)
                }
                composable(
                    "reader/{id}?seriesId={seriesId}&index={index}",
                    arguments = listOf(
                        navArgument("id") { type = NavType.LongType },
                        navArgument("seriesId") { type = NavType.LongType; defaultValue = 0L },
                        navArgument("index") { type = NavType.IntType; defaultValue = 0 },
                    ),
                ) { entry ->
                    val id = entry.arguments?.getLong("id") ?: 0L
                    val seriesId = entry.arguments?.getLong("seriesId") ?: 0L
                    val index = entry.arguments?.getInt("index") ?: 0
                    ReaderScreen(navController, id, seriesId, index)
                }
            }
        }
    }
}
