package com.asteri.wear.ui

import android.net.Uri
import androidx.compose.runtime.Composable
import androidx.navigation.NavType
import androidx.navigation.navArgument
import androidx.wear.compose.material3.AppScaffold
import androidx.wear.compose.material3.MaterialTheme
import androidx.wear.compose.navigation.SwipeDismissableNavHost
import androidx.wear.compose.navigation.composable
import androidx.wear.compose.navigation.rememberSwipeDismissableNavController
import com.asteri.wear.PhoneLink

private const val PLAYER = "player"
private const val QUEUE = "queue"
private const val LIBRARY = "library"
private const val PARENT = "parent"
private const val TITLE = "title"

@Composable
fun WearApp(link: PhoneLink) {
    MaterialTheme {
        AppScaffold {
            val navController = rememberSwipeDismissableNavController()

            fun openLibrary(
                parentId: String?,
                title: String?,
            ) {
                val query = listOfNotNull(parentId?.let { "$PARENT=${Uri.encode(it)}" }, title?.let { "$TITLE=${Uri.encode(it)}" })
                navController.navigate(if (query.isEmpty()) LIBRARY else "$LIBRARY?${query.joinToString("&")}")
            }
            SwipeDismissableNavHost(navController = navController, startDestination = PLAYER) {
                composable(PLAYER) {
                    PlayerScreen(
                        link = link,
                        onOpenQueue = { navController.navigate(QUEUE) },
                        onOpenLibrary = { openLibrary(null, null) },
                    )
                }
                composable(QUEUE) {
                    QueueScreen(link = link, onPlayed = { navController.popBackStack(PLAYER, inclusive = false) })
                }
                composable(
                    route = "$LIBRARY?$PARENT={$PARENT}&$TITLE={$TITLE}",
                    arguments =
                        listOf(PARENT, TITLE).map { name ->
                            navArgument(name) {
                                type = NavType.StringType
                                nullable = true
                                defaultValue = null
                            }
                        },
                ) { entry ->
                    LibraryScreen(
                        link = link,
                        parentId = entry.arguments?.getString(PARENT),
                        title = entry.arguments?.getString(TITLE),
                        onOpen = { item -> openLibrary(item.id, item.title) },
                        onPlayed = { navController.popBackStack(PLAYER, inclusive = false) },
                    )
                }
            }
        }
    }
}
