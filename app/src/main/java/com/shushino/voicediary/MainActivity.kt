package com.shushino.voicediary

import android.os.Bundle
import androidx.appcompat.app.AppCompatActivity
import androidx.activity.compose.setContent
import android.view.WindowManager
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.navigation.NavType
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import androidx.navigation.navArgument
import com.shushino.voicediary.data.manager.AudioImportManager
import com.shushino.voicediary.data.manager.LockManager
import com.shushino.voicediary.presentation.ui.screens.CreateEditScreen
import com.shushino.voicediary.presentation.ui.screens.EntryDetailScreen
import com.shushino.voicediary.presentation.ui.screens.HomeScreen
import com.shushino.voicediary.presentation.ui.screens.LockScreen
import com.shushino.voicediary.presentation.ui.screens.SettingsScreen
import com.shushino.voicediary.presentation.ui.screens.SetupPinScreen
import com.shushino.voicediary.presentation.ui.theme.VoiceDiaryTheme
import dagger.hilt.android.AndroidEntryPoint
import javax.inject.Inject
import android.util.Log
import androidx.compose.animation.*
import androidx.compose.animation.core.tween
import androidx.compose.runtime.collectAsState
import com.shushino.voicediary.data.SettingsDataStore
import com.shushino.voicediary.presentation.ui.screens.*

@AndroidEntryPoint
class MainActivity : AppCompatActivity() {

    @Inject
    lateinit var lockManager: LockManager

    @Inject
    lateinit var audioImportManager: AudioImportManager

    @Inject
    lateinit var settingsDataStore: SettingsDataStore

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        lifecycle.addObserver(AppLifecycleObserver(lockManager))

        setContent {
            val themeMode by settingsDataStore.themeMode.collectAsState(initial = com.shushino.voicediary.data.ThemeMode.SYSTEM)
            val fontSize by settingsDataStore.fontSize.collectAsState(initial = com.shushino.voicediary.data.FontSize.MEDIUM)
            val colorPalette by settingsDataStore.colorPalette.collectAsState(initial = com.shushino.voicediary.data.ColorPalette.DEFAULT)

            VoiceDiaryTheme(themeMode = themeMode, fontSize = fontSize, colorPalette = colorPalette) {
                val navController = rememberNavController()
                val pin by lockManager.isPinSetFlow.collectAsStateWithLifecycle(initialValue = null)
                val unlocked by lockManager.isUnlocked.collectAsStateWithLifecycle()
                val blocked = androidx.compose.runtime.rememberUpdatedState(pin != false && !unlocked)
                DisposableEffect(pin) {
                    if (pin == false) window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
                    else window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
                    onDispose { }
                }

                // A fast second back-tap during the 300ms screen transition used to pop
                // one destination too many, leaving an empty back stack = blank white
                // screen until the app was restarted. Ignore back taps while the current
                // screen is still animating in/out (its lifecycle is below RESUMED).
                val popBackStackSafely: () -> Unit = {
                    val entry = navController.currentBackStackEntry
                    if (entry == null || entry.lifecycle.currentState == Lifecycle.State.RESUMED) {
                        navController.popBackStack()
                    }
                }

                androidx.compose.foundation.layout.Box {
                    NavHost(
                        navController = navController,
                        startDestination = "home",
                        enterTransition = { fadeIn(animationSpec = tween(300)) },
                        exitTransition = { fadeOut(animationSpec = tween(300)) },
                        popEnterTransition = { fadeIn(animationSpec = tween(300)) },
                        popExitTransition = { fadeOut(animationSpec = tween(300)) }
                    ) {
                        composable("home") {
                            if (!blocked.value) HomeScreen(
                                onNavigateToCreate = { navController.navigate("create") },
                                onNavigateToDetail = { entryId -> navController.navigate("detail/$entryId") },
                                onNavigateToSettings = { navController.navigate("settings") }
                            )
                        }
                        composable("settings") {
                            if (!blocked.value) SettingsScreen(
                                onNavigateBack = popBackStackSafely,
                                onNavigateToTrash = { navController.navigate("trash") },
                                onNavigateToChangePin = { navController.navigate("setup_pin") },
                                onNavigateToRemovePin = { navController.navigate("setup_pin?remove=true") }
                            )
                        }
                        composable("trash") {
                            if (!blocked.value) TrashScreen(
                                onNavigateBack = popBackStackSafely
                            )
                        }
                        composable(
                            route = "setup_pin?remove={remove}",
                            arguments = listOf(
                                navArgument("remove") {
                                    type = NavType.BoolType
                                    defaultValue = false
                                }
                            )
                        ) {
                            if (!blocked.value) SetupPinScreen(
                                onSetupSuccess = popBackStackSafely
                            )
                        }
                        composable(
                            route = "create?entryId={entryId}",
                            arguments = listOf(navArgument("entryId") {
                                type = NavType.LongType
                                defaultValue = -1L
                            })
                        ) {
                            // Keep picker registrations stable across relock. The editor
                            // returns before composing any content while locked.
                            CreateEditScreen(
                                locked = blocked.value,
                                onNavigateBack = popBackStackSafely,
                                audioImportManager = audioImportManager
                            )
                        }
                        composable(
                            route = "detail/{entryId}",
                            arguments = listOf(navArgument("entryId") { type = NavType.LongType })
                        ) {
                            if (!blocked.value) EntryDetailScreen(
                                onNavigateBack = popBackStackSafely,
                                onNavigateToEdit = { entryId -> navController.navigate("create?entryId=$entryId") }
                            )
                        }
                    }

                    if (blocked.value && pin == true) {
                        androidx.activity.compose.BackHandler { moveTaskToBack(true) }
                        LockScreen()
                    }
                }
            }
        }
    }
}

class AppLifecycleObserver(
    private val lockManager: LockManager
) : DefaultLifecycleObserver {
    override fun onStop(owner: LifecycleOwner) {
        if ((owner as? android.app.Activity)?.isChangingConfigurations != true) {
            lockManager.backgroundAt = android.os.SystemClock.elapsedRealtime()
        }
    }

    override fun onStart(owner: LifecycleOwner) {
        val previous = lockManager.backgroundAt
        lockManager.backgroundAt = null
        if (previous != null && android.os.SystemClock.elapsedRealtime() - previous >= 30_000L) {
            lockManager.setUnlocked(false)
        }
    }
}
