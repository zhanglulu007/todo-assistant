package com.todoassistant

import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.todoassistant.data.preferences.DevicePreferencesRepository
import com.todoassistant.ui.navigation.LaunchRequest
import com.todoassistant.ui.navigation.TodoAssistantRoot
import com.todoassistant.ui.theme.TodoAssistantTheme
import com.todoassistant.ui.theme.resolveDarkTheme
import dagger.hilt.android.AndroidEntryPoint
import javax.inject.Inject

@AndroidEntryPoint
class MainActivity : ComponentActivity() {

    @Inject
    lateinit var preferencesRepository: DevicePreferencesRepository

    private var pendingLaunchRequest by mutableStateOf<LaunchRequest?>(null)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // U-14: Only parse initial Intent on fresh launch (savedInstanceState == null);
        // LaunchRequest.parseAndConsume clears intent.data & extras so recreate never replays.
        if (savedInstanceState == null) {
            pendingLaunchRequest = LaunchRequest.parseAndConsume(intent)
        }
        enableEdgeToEdge()
        setContent {
            // X-06: Use synchronous SharedPreferences cachedThemeMode as initialValue to avoid dark/light flicker.
            val themeMode by preferencesRepository.themeModeFlow.collectAsStateWithLifecycle(
                initialValue = preferencesRepository.cachedThemeMode,
            )
            val hapticsEnabled by preferencesRepository.hapticsEnabledFlow.collectAsStateWithLifecycle(
                initialValue = true,
            )
            TodoAssistantTheme(
                darkTheme = resolveDarkTheme(themeMode),
                hapticsEnabled = hapticsEnabled,
            ) {
                TodoAssistantRoot(
                    launchRequest = pendingLaunchRequest,
                    onConsumeLaunchRequest = { pendingLaunchRequest = null },
                )
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        LaunchRequest.parseAndConsume(intent)?.let { req ->
            pendingLaunchRequest = req
        }
    }

    companion object {
        const val EXTRA_OPEN_TAB = "extra_open_tab"
        const val TAB_TODAY = "today"
        const val TAB_PLAN = "plan"
        const val TAB_ALL = "all"
        const val TAB_TIMER = "timer"
        const val TAB_AI = "ai"
        const val TAB_SETTINGS = "settings"
    }
}
