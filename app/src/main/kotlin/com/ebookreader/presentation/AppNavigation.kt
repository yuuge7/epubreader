package com.ebookreader.presentation

import android.net.Uri
import androidx.compose.animation.*
import androidx.compose.animation.core.tween
import androidx.compose.runtime.*
import androidx.navigation.NavBackStackEntry
import androidx.navigation.NavHostController
import androidx.navigation.NavType
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.navArgument
import com.ebookreader.domain.model.AppSettings
import com.ebookreader.presentation.common.ReaderTheme
import com.ebookreader.presentation.catalog.CatalogScreen
import com.ebookreader.presentation.library.LibraryScreen
import com.ebookreader.presentation.onboarding.OnboardingScreen
import com.ebookreader.presentation.reader.comic.ComicReaderScreen
import com.ebookreader.presentation.reader.epub.EpubReaderScreen
import com.ebookreader.presentation.reader.pdf.PdfReaderScreen
import com.ebookreader.presentation.settings.SettingsScreen
import com.ebookreader.presentation.stats.MonthlyHistoryScreen
import com.ebookreader.presentation.stats.SessionHistoryScreen
import com.ebookreader.presentation.stats.YearlyHistoryScreen
import com.ebookreader.presentation.stats.StatsScreen

@Composable
fun AppNavigation(
    navController: NavHostController,
    startDestination: String,
    settings: AppSettings,
    onEditSettings: ((AppSettings) -> AppSettings) -> Unit,
    pendingImportUri: Uri? = null,
    onPendingImportHandled: () -> Unit = {},
    pendingOpenBook: com.ebookreader.domain.model.Book? = null,
    onPendingOpenHandled: () -> Unit = {},
) {
    // The widget's book opens over the library, so Back from it lands there.
    LaunchedEffect(pendingOpenBook, startDestination) {
        val book = pendingOpenBook ?: return@LaunchedEffect
        if (startDestination != Screen.Library.route) return@LaunchedEffect
        // In place of whatever was open: a reader left underneath would go on reading, and
        // one reused for the new book would keep the old one's state. The book asked for
        // may already be the one open; then there is nothing to do.
        if (!navController.isReading(book)) {
            navController.navigate(readerRoute(book)) { popUpTo(Screen.Library.route) }
        }
        onPendingOpenHandled()
    }
    // A file handed over by another app is imported by the library, so that is where to go.
    LaunchedEffect(pendingImportUri, startDestination) {
        if (pendingImportUri != null && startDestination == Screen.Library.route) {
            navController.popBackStack(Screen.Library.route, inclusive = false)
        }
    }

    // With animations removed in the system settings, screens change without moving.
    val still = com.ebookreader.presentation.reader.rememberReducedMotion()
    NavHost(
        navController = navController,
        startDestination = startDestination,
        enterTransition = {
            if (still) return@NavHost EnterTransition.None
            fadeIn(animationSpec = tween(300)) + slideInHorizontally(
                initialOffsetX = { it / 4 },
                animationSpec = tween(300)
            )
        },
        exitTransition = {
            if (still) return@NavHost ExitTransition.None
            fadeOut(animationSpec = tween(300)) + slideOutHorizontally(
                targetOffsetX = { -it / 4 },
                animationSpec = tween(300)
            )
        },
        popEnterTransition = {
            if (still) return@NavHost EnterTransition.None
            fadeIn(animationSpec = tween(300)) + slideInHorizontally(
                initialOffsetX = { -it / 4 },
                animationSpec = tween(300)
            )
        },
        popExitTransition = {
            if (still) return@NavHost ExitTransition.None
            fadeOut(animationSpec = tween(300)) + slideOutHorizontally(
                targetOffsetX = { it / 4 },
                animationSpec = tween(300)
            )
        }
    ) {
        composable(Screen.Onboarding.route) {
            OnboardingScreen(
                onComplete = {
                    // Skip and Get started can both be tapped (or one twice) before the
                    // screen goes: once is enough. A second call finds onboarding gone.
                    if (navController.currentDestination?.route == Screen.Onboarding.route) {
                        navController.navigate(Screen.Library.route) {
                            popUpTo(Screen.Onboarding.route) { inclusive = true }
                            launchSingleTop = true
                        }
                    }
                }
            )
        }

        composable(Screen.Library.route) { entry ->
            LibraryScreen(
                settings = settings,
                onEditSettings = onEditSettings,
                onNavigateToSettings = { navController.openFrom(entry, Screen.Settings.route) },
                onNavigateToStats = { navController.openFrom(entry, Screen.Stats.route) },
                onNavigateToCatalog = { navController.openFrom(entry, Screen.Catalog.route) },
                pendingImportUri = pendingImportUri,
                onPendingImportHandled = onPendingImportHandled,
                onOpenBook = { book -> navController.openFrom(entry, readerRoute(book)) },
                onOpenBookAt = { book, chapter, query ->
                    navController.openFrom(entry, Screen.EpubReader.createRoute(book.id, chapter, query))
                },
                onOpenBookStats = { book -> navController.openFrom(entry, Screen.BookStats.createRoute(book.id)) },
                onOpenBookDetails = { book -> navController.openFrom(entry, Screen.BookDetail.createRoute(book.id)) },
            )
        }

        composable(
            route = Screen.BookDetail.route,
            arguments = listOf(navArgument("bookId") { type = NavType.LongType })
        ) { entry ->
            com.ebookreader.presentation.library.BookDetailScreen(
                onNavigateBack = { navController.backFrom(entry) },
                onRead = { book -> navController.openFrom(entry, readerRoute(book)) },
                onShowStats = { book -> navController.openFrom(entry, Screen.BookStats.createRoute(book.id)) },
            )
        }

        composable(
            route = Screen.PdfReader.route,
            arguments = listOf(navArgument("bookId") { type = NavType.LongType })
        ) { entry ->
            val bookId = entry.arguments?.getLong("bookId") ?: return@composable
            ReaderTheme(settings.theme, settings.readingTheme) {
                PdfReaderScreen(
                    bookId = bookId,
                    settings = settings,
                    onEditSettings = onEditSettings,
                    onNavigateBack = { navController.backFrom(entry) }
                )
            }
        }

        composable(
            route = Screen.EpubReader.route,
            arguments = listOf(
                navArgument("bookId") { type = NavType.LongType },
                navArgument("chapter") { type = NavType.IntType; defaultValue = -1 },
                navArgument("q") { type = NavType.StringType; defaultValue = "" },
            )
        ) { entry ->
            val args = entry.arguments ?: return@composable
            val bookId = args.getLong("bookId")
            // Sets its own reading theme: a book can keep one of its own.
            EpubReaderScreen(
                bookId = bookId,
                startChapter = args.getInt("chapter", -1),
                searchQuery = args.getString("q")?.takeIf { it.isNotBlank() },
                settings = settings,
                onEditSettings = onEditSettings,
                onNavigateBack = { navController.backFrom(entry) }
            )
        }

        composable(
            route = Screen.ComicReader.route,
            arguments = listOf(navArgument("bookId") { type = NavType.LongType })
        ) { entry ->
            ReaderTheme(settings.theme, settings.readingTheme) {
                ComicReaderScreen(
                    keepScreenOn = settings.keepScreenOn,
                    rightToLeft = settings.comicRightToLeft,
                    onToggleDirection = { onEditSettings { it.copy(comicRightToLeft = !it.comicRightToLeft) } },
                    onNavigateBack = { navController.backFrom(entry) }
                )
            }
        }

        composable(
            route = Screen.BookStats.route,
            arguments = listOf(navArgument("bookId") { type = NavType.LongType })
        ) { entry ->
            com.ebookreader.presentation.stats.BookStatsScreen(onNavigateBack = { navController.backFrom(entry) })
        }

        composable(Screen.Catalog.route) { entry ->
            CatalogScreen(
                onNavigateBack = { navController.backFrom(entry) },
                onOpenBook = { book -> navController.openFrom(entry, readerRoute(book)) },
            )
        }

        composable(Screen.Settings.route) { entry ->
            SettingsScreen(
                onOpenSection = { section -> navController.openFrom(entry, Screen.SettingsSection.createRoute(section.route)) },
                onNavigateBack = { navController.backFrom(entry) }
            )
        }

        composable(
            route = Screen.SettingsSection.route,
            arguments = listOf(navArgument("section") { type = NavType.StringType })
        ) { entry ->
            val section = com.ebookreader.presentation.settings.SettingsSection.of(entry.arguments?.getString("section"))
                ?: return@composable
            com.ebookreader.presentation.settings.SettingsSectionScreen(
                section = section,
                settings = settings,
                onEditSettings = onEditSettings,
                onNavigateBack = { navController.backFrom(entry) }
            )
        }

        composable(Screen.Stats.route) { entry ->
            StatsScreen(
                onNavigateBack = { navController.backFrom(entry) },
                onNavigateToMonthlyHistory = { navController.openFrom(entry, Screen.MonthlyHistory.route) },
                onNavigateToYearlyHistory = { navController.openFrom(entry, Screen.YearlyHistory.route) },
                onNavigateToSessionHistory = { navController.openFrom(entry, Screen.SessionHistory.route) },
                onNavigateToFinished = { navController.openFrom(entry, Screen.FinishedTimeline.route) },
            )
        }

        composable(Screen.FinishedTimeline.route) { entry ->
            com.ebookreader.presentation.stats.FinishedTimelineScreen(
                onNavigateBack = { navController.backFrom(entry) },
                onOpenBook = { book -> navController.openFrom(entry, Screen.BookDetail.createRoute(book.id)) },
            )
        }

        composable(Screen.MonthlyHistory.route) { entry ->
            MonthlyHistoryScreen(
                onNavigateBack = { navController.backFrom(entry) }
            )
        }

        composable(Screen.YearlyHistory.route) { entry ->
            YearlyHistoryScreen(
                onNavigateBack = { navController.backFrom(entry) }
            )
        }

        composable(Screen.SessionHistory.route) { entry ->
            SessionHistoryScreen(
                onNavigateBack = { navController.backFrom(entry) }
            )
        }
    }
}

/**
 * Opens [route] from the screen at [entry], if that is still the one on top. The second of
 * two quick taps arrives when it no longer is, and would open the same screen twice.
 */
private fun NavHostController.openFrom(entry: NavBackStackEntry, route: String) {
    if (currentBackStackEntry?.id == entry.id) navigate(route)
}

/** Closes the screen at [entry]; a second tap on Back must not close the one below as well. */
private fun NavHostController.backFrom(entry: NavBackStackEntry) {
    if (currentBackStackEntry?.id == entry.id) popBackStack()
}

/** Whether the screen on top is the reader with [book] in it. */
private fun NavHostController.isReading(book: com.ebookreader.domain.model.Book): Boolean {
    val entry = currentBackStackEntry ?: return false
    val readers = setOf(Screen.PdfReader.route, Screen.EpubReader.route, Screen.ComicReader.route)
    return entry.destination.route in readers && entry.arguments?.getLong("bookId") == book.id
}

/** Each kind of book has its own reader. */
private fun readerRoute(book: com.ebookreader.domain.model.Book): String = when (book.format) {
    com.ebookreader.domain.model.BookFormat.PDF -> Screen.PdfReader.createRoute(book.id)
    com.ebookreader.domain.model.BookFormat.COMIC -> Screen.ComicReader.createRoute(book.id)
    com.ebookreader.domain.model.BookFormat.EPUB -> Screen.EpubReader.createRoute(book.id)
}
