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
import com.todoassistant.ui.navigation.TodoAssistantRoot
import com.todoassistant.ui.theme.TodoAssistantTheme
import com.todoassistant.ui.theme.resolveDarkTheme
import dagger.hilt.android.AndroidEntryPoint
import javax.inject.Inject

@AndroidEntryPoint
class MainActivity : ComponentActivity() {

    @Inject
    lateinit var preferencesRepository: DevicePreferencesRepository

    private var requestedTab by mutableStateOf<String?>(null)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        requestedTab = intent?.getStringExtra(EXTRA_OPEN_TAB)
        enableEdgeToEdge()
        setContent {
            val themeMode by preferencesRepository.themeModeFlow.collectAsStateWithLifecycle(
                initialValue = DevicePreferencesRepository.THEME_MODE_SYSTEM,
            )
            TodoAssistantTheme(darkTheme = resolveDarkTheme(themeMode)) {
                TodoAssistantRoot(
                    requestedTab = requestedTab,
                    onConsumeRequestedTab = { requestedTab = null },
                )
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        intent.getStringExtra(EXTRA_OPEN_TAB)?.let { tab ->
            requestedTab = tab
        }
    }

    companion object {
        const val EXTRA_OPEN_TAB = "extra_open_tab"
        const val TAB_TODAY = "today"
        const val TAB_ALL = "all"
        const val TAB_TIMER = "timer"
        const val TAB_AI = "ai"
        const val TAB_SETTINGS = "settings"
    }
}
