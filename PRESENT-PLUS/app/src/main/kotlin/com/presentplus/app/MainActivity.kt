package com.presentplus.app

import android.os.Bundle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.AddCircle
import androidx.compose.material.icons.rounded.Explore
import androidx.compose.material.icons.rounded.Home
import androidx.compose.material.icons.rounded.Insights
import androidx.compose.material.icons.rounded.Person
import androidx.compose.material3.Icon
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.fragment.app.FragmentActivity
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.navigation.NavGraph.Companion.findStartDestination
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import com.presentplus.app.core.datastore.AppPreferences
import com.presentplus.app.core.datastore.PresentPreferencesDataSource
import com.presentplus.app.core.designsystem.theme.PresentMotion
import com.presentplus.app.core.designsystem.theme.PresentPlusTheme
import com.presentplus.app.core.designsystem.theme.PresentTheme
import com.presentplus.app.core.designsystem.theme.PresentThemeMode
import com.presentplus.app.feature.achievements.AchievementsScreen
import com.presentplus.app.feature.automation.AutomationScreen
import com.presentplus.app.feature.device.DeviceScreen
import com.presentplus.app.feature.explore.ExploreScreen
import com.presentplus.app.feature.files.FilesScreen
import com.presentplus.app.feature.finance.FinanceScreen
import com.presentplus.app.feature.focus.FocusScreen
import com.presentplus.app.feature.gallery.GalleryScreen
import com.presentplus.app.feature.habits.HabitsScreen
import com.presentplus.app.feature.health.HealthScreen
import com.presentplus.app.feature.home.HomeScreen
import com.presentplus.app.feature.insights.InsightsScreen
import com.presentplus.app.feature.knowledge.KnowledgeScreen
import com.presentplus.app.feature.planner.PlannerScreen
import com.presentplus.app.feature.reminders.RemindersScreen
import com.presentplus.app.feature.sharing.SharingScreen
import com.presentplus.app.feature.study.StudyScreen
import com.presentplus.app.feature.travel.TravelScreen
import com.presentplus.app.feature.utilities.UtilitiesScreen
import com.presentplus.app.feature.vault.VaultScreen
import com.presentplus.app.feature.wellbeing.WellbeingScreen
import com.presentplus.app.ui.CreateBottomSheet
import com.presentplus.app.ui.OnboardingScreen
import com.presentplus.app.ui.UpdateCenterScreen
import com.presentplus.app.ui.YouScreen
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.launch
import javax.inject.Inject

@AndroidEntryPoint
class MainActivity : FragmentActivity() {

    @Inject
    lateinit var prefsDataSource: PresentPreferencesDataSource

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            val prefs by prefsDataSource.preferences.collectAsStateWithLifecycle(initialValue = AppPreferences())
            val scope = rememberCoroutineScope()
            val themeMode = when (prefs.themeMode) {
                "LIGHT" -> PresentThemeMode.LIGHT
                "DARK" -> PresentThemeMode.DARK
                "AMOLED" -> PresentThemeMode.AMOLED
                else -> PresentThemeMode.SYSTEM
            }

            PresentPlusTheme(themeMode = themeMode) {
                if (!prefs.onboardingCompleted) {
                    OnboardingScreen(
                        onComplete = { name ->
                            scope.launch {
                                prefsDataSource.setDisplayName(name)
                                prefsDataSource.setOnboardingCompleted(true)
                            }
                        }
                    )
                } else {
                    PresentMainShell()
                }
            }
        }
    }
}

@Composable
private fun PresentMainShell() {
    val navController = rememberNavController()
    val colors = PresentTheme.colors
    val backStackEntry by navController.currentBackStackEntryAsState()
    val currentRoute = backStackEntry?.destination?.route ?: "home"

    var showCreateSheet by remember { mutableStateOf(false) }
    var createType by remember { mutableStateOf("TASK") }

    val topLevelRoutes = setOf("home", "explore", "insights", "you")

    Scaffold(
        containerColor = colors.background,
        bottomBar = {
            if (currentRoute in topLevelRoutes) {
                NavigationBar(containerColor = colors.surface) {
                    NavigationBarItem(
                        selected = currentRoute == "home",
                        onClick = {
                            navController.navigate("home") {
                                popUpTo(navController.graph.findStartDestination().id) { saveState = true }
                                launchSingleTop = true
                                restoreState = true
                            }
                        },
                        icon = { Icon(Icons.Rounded.Home, contentDescription = "Home") },
                        label = { Text("Home") }
                    )
                    NavigationBarItem(
                        selected = currentRoute == "explore",
                        onClick = {
                            navController.navigate("explore") {
                                popUpTo(navController.graph.findStartDestination().id) { saveState = true }
                                launchSingleTop = true
                                restoreState = true
                            }
                        },
                        icon = { Icon(Icons.Rounded.Explore, contentDescription = "Explore") },
                        label = { Text("Explore") }
                    )
                    NavigationBarItem(
                        selected = false,
                        onClick = {
                            createType = "TASK"
                            showCreateSheet = true
                        },
                        icon = { Icon(Icons.Rounded.AddCircle, contentDescription = "Create", tint = colors.primary) },
                        label = { Text("Create") }
                    )
                    NavigationBarItem(
                        selected = currentRoute == "insights",
                        onClick = {
                            navController.navigate("insights") {
                                popUpTo(navController.graph.findStartDestination().id) { saveState = true }
                                launchSingleTop = true
                                restoreState = true
                            }
                        },
                        icon = { Icon(Icons.Rounded.Insights, contentDescription = "Insights") },
                        label = { Text("Insights") }
                    )
                    NavigationBarItem(
                        selected = currentRoute == "you",
                        onClick = {
                            navController.navigate("you") {
                                popUpTo(navController.graph.findStartDestination().id) { saveState = true }
                                launchSingleTop = true
                                restoreState = true
                            }
                        },
                        icon = { Icon(Icons.Rounded.Person, contentDescription = "You") },
                        label = { Text("You") }
                    )
                }
            }
        }
    ) { padding ->
        NavHost(
            navController = navController,
            startDestination = "home",
            modifier = Modifier.padding(padding),
            enterTransition = { fadeIn(animationSpec = tween(PresentMotion.SCREEN_MS)) },
            exitTransition = { fadeOut(animationSpec = tween(PresentMotion.SCREEN_MS)) }
        ) {
            composable("home") {
                HomeScreen(
                    onNavigateToRoute = { navController.navigate(it) },
                    onOpenQuickCreate = { type ->
                        createType = type
                        showCreateSheet = true
                    }
                )
            }
            composable("explore") {
                ExploreScreen(onNavigateToRoute = { navController.navigate(it) })
            }
            composable("insights") {
                InsightsScreen()
            }
            composable("you") {
                YouScreen(onNavigateToRoute = { navController.navigate(it) })
            }
            composable("wellbeing") { WellbeingScreen(onNavigateBack = { navController.popBackStack() }) }
            composable("focus") { FocusScreen(onNavigateBack = { navController.popBackStack() }) }
            composable("planner") { PlannerScreen(onNavigateBack = { navController.popBackStack() }) }
            composable("habits") { HabitsScreen(onNavigateBack = { navController.popBackStack() }) }
            composable("reminders") { RemindersScreen(onNavigateBack = { navController.popBackStack() }) }
            composable("health") { HealthScreen(onNavigateBack = { navController.popBackStack() }) }
            composable("finance") { FinanceScreen(onNavigateBack = { navController.popBackStack() }) }
            composable("files") { FilesScreen(onNavigateBack = { navController.popBackStack() }) }
            composable("gallery") { GalleryScreen(onNavigateBack = { navController.popBackStack() }) }
            composable("vault") { VaultScreen(onNavigateBack = { navController.popBackStack() }) }
            composable("utilities") { UtilitiesScreen(onNavigateBack = { navController.popBackStack() }) }
            composable("knowledge") { KnowledgeScreen(onNavigateBack = { navController.popBackStack() }) }
            composable("study") { StudyScreen(onNavigateBack = { navController.popBackStack() }) }
            composable("travel") { TravelScreen(onNavigateBack = { navController.popBackStack() }) }
            composable("sharing") { SharingScreen(onNavigateBack = { navController.popBackStack() }) }
            composable("device") { DeviceScreen(onNavigateBack = { navController.popBackStack() }) }
            composable("automation") { AutomationScreen(onNavigateBack = { navController.popBackStack() }) }
            composable("achievements") { AchievementsScreen(onNavigateBack = { navController.popBackStack() }) }
            composable("updates") { UpdateCenterScreen(onNavigateBack = { navController.popBackStack() }) }
        }
    }

    if (showCreateSheet) {
        CreateBottomSheet(
            initialType = createType,
            onDismiss = { showCreateSheet = false }
        )
    }
}
