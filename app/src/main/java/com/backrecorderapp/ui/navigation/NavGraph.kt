package com.backrecorderapp.ui.navigation

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import com.backrecorderapp.ui.disclaimer.DisclaimerScreen
import com.backrecorderapp.ui.disclaimer.DisclaimerViewModel
import com.backrecorderapp.ui.keepalive.KeepAliveScreen
import com.backrecorderapp.ui.main.MainScreen
import com.backrecorderapp.ui.privacy.PrivacyConsentScreen
import com.backrecorderapp.ui.settings.SettingsScreen

object Routes {
    const val DISCLAIMER = "disclaimer"
    const val DISCLAIMER_REVIEW = "disclaimer_review"
    const val PRIVACY_CONSENT = "privacy_consent"
    const val MAIN = "main"
    const val SETTINGS = "settings"
    const val KEEP_ALIVE = "keep_alive"
}

@Composable
fun NavGraph(mainScreenRequest: MainScreenRequest) {
    val navController = rememberNavController()
    val disclaimerViewModel: DisclaimerViewModel = hiltViewModel()
    val disclaimerAccepted by disclaimerViewModel.disclaimerAccepted.collectAsState()
    val privacyChoicesMade by disclaimerViewModel.privacyChoicesMade.collectAsState()

    // Wait for DataStore to load before choosing start destination
    val accepted = disclaimerAccepted
    val choicesMade = privacyChoicesMade
    if (accepted == null || choicesMade == null) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(MaterialTheme.colorScheme.background),
            contentAlignment = Alignment.Center
        ) {
            CircularProgressIndicator(
                modifier = Modifier.size(48.dp),
                color = MaterialTheme.colorScheme.primary
            )
        }
        return
    }

    // Users who accepted the disclaimer before #129 have never been asked, so they get the
    // privacy step once on their next launch.
    //
    // Latched: a preferences file that becomes readable again late (#213) would otherwise change
    // the start destination, and NavHost would drop the back stack under a user already past it.
    val startDestination = rememberSaveable {
        when {
            !accepted -> Routes.DISCLAIMER
            !choicesMade -> Routes.PRIVACY_CONSENT
            else -> Routes.MAIN
        }
    }

    NavHost(navController = navController, startDestination = startDestination) {
        composable(Routes.DISCLAIMER) {
            DisclaimerScreen(
                onAccepted = {
                    // A second tap before the next screen is drawn would stack that screen twice.
                    if (navController.currentDestination?.route == Routes.DISCLAIMER) {
                        val next = if (choicesMade) Routes.MAIN else Routes.PRIVACY_CONSENT
                        navController.navigate(next) {
                            popUpTo(Routes.DISCLAIMER) { inclusive = true }
                        }
                    }
                },
                onDeclined = {
                    android.os.Process.killProcess(android.os.Process.myPid())
                }
            )
        }

        composable(Routes.PRIVACY_CONSENT) {
            PrivacyConsentScreen(
                onDone = {
                    // A repeat call once this step has been left would stack a second MAIN.
                    if (navController.currentDestination?.route == Routes.PRIVACY_CONSENT) {
                        navController.navigate(Routes.MAIN) {
                            popUpTo(Routes.PRIVACY_CONSENT) { inclusive = true }
                        }
                    }
                }
            )
        }

        composable(Routes.DISCLAIMER_REVIEW) {
            DisclaimerScreen(
                onAccepted = {},
                onDeclined = { navController.popBackStack() },
                readOnly = true
            )
        }

        composable(Routes.MAIN) {
            MainScreen(
                onNavigateToSettings = {
                    navController.navigate(Routes.SETTINGS)
                },
                onOpenKeepAliveGuide = {
                    // The tip card and the Settings row stay tappable until this lands; without
                    // singleTop a double tap stacks two guides and Back opens the second copy.
                    navController.navigate(Routes.KEEP_ALIVE) { launchSingleTop = true }
                }
            )
        }

        composable(Routes.SETTINGS) {
            SettingsScreen(
                onNavigateBack = { navController.popBackStack() },
                onShowDisclaimer = {
                    navController.navigate(Routes.DISCLAIMER_REVIEW)
                },
                onOpenKeepAliveGuide = {
                    navController.navigate(Routes.KEEP_ALIVE) { launchSingleTop = true }
                }
            )
        }

        composable(Routes.KEEP_ALIVE) {
            KeepAliveScreen(onNavigateBack = { navController.popBackStack() })
        }
    }

    // After NavHost, which gives the controller its graph and its restored back stack.
    LaunchedEffect(navController, mainScreenRequest) {
        mainScreenRequest.pending.collect { requested ->
            if (!requested) return@collect
            mainScreenRequest.consume()
            // A pop, never a navigate: during the first-launch steps MAIN is not on the back
            // stack, so this does nothing and a tap cannot skip them.
            navController.popBackStack(Routes.MAIN, inclusive = false)
        }
    }
}
