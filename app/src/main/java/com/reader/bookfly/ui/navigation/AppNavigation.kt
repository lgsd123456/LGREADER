package com.reader.bookfly.ui.navigation

import androidx.compose.runtime.Composable
import androidx.navigation.NavHostController
import androidx.navigation.NavType
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.navArgument
import com.reader.bookfly.ui.screens.bookdetail.BookDetailScreen
import com.reader.bookfly.ui.screens.library.LibraryScreen
import com.reader.bookfly.ui.screens.reader.ReaderScreen

@Composable
fun AppNavigation(navController: NavHostController) {
    NavHost(
        navController = navController,
        startDestination = NavRoutes.Library.route
    ) {
        composable(NavRoutes.Library.route) {
            LibraryScreen(
                onBookClick = { bookId ->
                    navController.navigate(NavRoutes.Reader.createRoute(bookId))
                },
                onBookLongClick = { bookId ->
                    navController.navigate(NavRoutes.BookDetail.createRoute(bookId))
                }
            )
        }

        composable(
            route = NavRoutes.Reader.route,
            arguments = listOf(navArgument("bookId") { type = NavType.LongType })
        ) {
            ReaderScreen(
                onBack = { navController.popBackStack() }
            )
        }

        composable(
            route = NavRoutes.BookDetail.route,
            arguments = listOf(navArgument("bookId") { type = NavType.LongType })
        ) {
            BookDetailScreen(
                onBack = { navController.popBackStack() },
                onReadClick = { bookId ->
                    navController.navigate(NavRoutes.Reader.createRoute(bookId)) {
                        popUpTo(NavRoutes.BookDetail.route) { inclusive = true }
                    }
                }
            )
        }
    }
}
