@file:OptIn(ExperimentalMaterial3Api::class)

package com.example.smbsync

import android.Manifest
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.Environment
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {
    private var hasStorage by mutableStateOf(true)
    private var hasLan by mutableStateOf(true)

    private val askPerms = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { checkPerms() }

    /** Android 17+ blocks connections to devices on the local network until this is granted. */
    private fun checkPerms() {
        hasStorage = Environment.isExternalStorageManager()
        hasLan = android.os.Build.VERSION.SDK_INT < 37 ||
            checkSelfPermission(LAN_PERMISSION) == android.content.pm.PackageManager.PERMISSION_GRANTED
    }

    private fun grantLan() {
        if (shouldShowRequestPermissionRationale(LAN_PERMISSION) || !askedLan) {
            askedLan = true
            askPerms.launch(arrayOf(LAN_PERMISSION))
        } else {
            startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName")))
        }
    }

    private var askedLan = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        PairStore.init(this)
        SettingsStore.init(this)
        if (savedInstanceState == null) askPerms.launch(arrayOf(Manifest.permission.POST_NOTIFICATIONS, LAN_PERMISSION))
        setContent {
            val dark = isSystemInDarkTheme()
            val scheme = if (android.os.Build.VERSION.SDK_INT >= 31) {
                if (dark) dynamicDarkColorScheme(this) else dynamicLightColorScheme(this)
            } else if (dark) darkColorScheme() else lightColorScheme()
            MaterialTheme(colorScheme = scheme) { App(hasStorage, ::openStorageSettings, hasLan, ::grantLan) }
        }
    }

    override fun onResume() {
        super.onResume()
        checkPerms()
    }

    private fun openStorageSettings() {
        try {
            startActivity(Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, Uri.parse("package:$packageName")))
        } catch (_: Exception) {
            startActivity(Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION))
        }
    }
}

private const val LAN_PERMISSION = "android.permission.ACCESS_LOCAL_NETWORK"

private sealed interface Screen {
    data object Home : Screen
    data class Edit(val id: String?) : Screen
    /** id == null shows the combined log of every pair. */
    data class Log(val id: String?) : Screen
}

private enum class Tab(val label: String, val icon: ImageVector) {
    PHOTOS("Photos", Ic.photoNav),
    FOLDERS("Folders", Ic.folderNav),
    SETTINGS("Settings", Icons.Filled.Settings),
}

@Composable
private fun App(hasStorage: Boolean, grantStorage: () -> Unit, hasLan: Boolean, grantLan: () -> Unit) {
    // Photos opens first; the page survives opening an edit or log screen and coming back.
    var page by rememberSaveable { mutableStateOf(Tab.PHOTOS.ordinal) }
    var screen by remember { mutableStateOf<Screen>(Screen.Home) }
    BackHandler(screen != Screen.Home) { screen = Screen.Home }
    // The tabs keep their scroll position while another page is open.
    val keep = androidx.compose.runtime.saveable.rememberSaveableStateHolder()
    PageSwitch(screen, forward = screen != Screen.Home) { s ->
        when (s) {
            is Screen.Edit -> PairScreen(s.id) { screen = Screen.Home }
            is Screen.Log -> LogScreen(s.id) { screen = Screen.Home }
            Screen.Home -> keep.SaveableStateProvider("home") { Tabs(page, { page = it }, hasStorage, grantStorage, hasLan, grantLan) { screen = it } }
        }
    }
}

@Composable
private fun Tabs(
    page: Int, onPage: (Int) -> Unit, hasStorage: Boolean, grantStorage: () -> Unit, hasLan: Boolean, grantLan: () -> Unit, open: (Screen) -> Unit,
) {
    val pager = rememberPagerState(initialPage = page) { Tab.entries.size }
    val scope = rememberCoroutineScope()
    val problems by ProblemStore.all.collectAsState()
    fun count(l: List<Problem>?) = l?.count { !it.ignored } ?: 0
    LaunchedEffect(pager.currentPage) { onPage(pager.currentPage) }
    // Live readings from the PC only while the app is in front.
    val lifecycle = androidx.lifecycle.compose.LocalLifecycleOwner.current.lifecycle
    val resumed = lifecycle.currentStateFlow.collectAsState().value.isAtLeast(androidx.lifecycle.Lifecycle.State.RESUMED)
    Scaffold(
        bottomBar = {
            NavigationBar {
                Tab.entries.forEach { t ->
                    NavigationBarItem(
                        selected = pager.currentPage == t.ordinal,
                        onClick = { scope.launch { pager.animateScrollToPage(t.ordinal) } },
                        icon = {
                            // How many problems need a look on that tab.
                            val n = when (t) {
                                Tab.PHOTOS -> count(problems[PHOTOS_ID])
                                Tab.FOLDERS -> problems.filterKeys { it != PHOTOS_ID }.values.sumOf { count(it) }
                                Tab.SETTINGS -> 0
                            }
                            BadgedBox({ if (n > 0) Badge { Text(if (n > 99) "99+" else "$n") } }) { Icon(t.icon, null) }
                        },
                        label = { Text(t.label) },
                    )
                }
            }
        },
        contentWindowInsets = WindowInsets(0),
    ) { pad ->
        // Swipe left and right between the tabs.
        HorizontalPager(
            pager, Modifier.fillMaxSize().padding(pad).consumeWindowInsets(pad), beyondViewportPageCount = 1,
        ) { i ->
            when (Tab.entries[i]) {
                Tab.PHOTOS -> PhotosScreen(
                    hasStorage, grantStorage, { scope.launch { pager.animateScrollToPage(Tab.SETTINGS.ordinal) } },
                    { open(Screen.Log(PHOTOS_ID)) }, visible = resumed && pager.currentPage == Tab.PHOTOS.ordinal,
                )
                Tab.FOLDERS -> FoldersScreen(hasStorage, grantStorage, hasLan, grantLan, { open(Screen.Edit(it)) }, { open(Screen.Log(it)) })
                Tab.SETTINGS -> SettingsScreen()
            }
        }
    }
}
