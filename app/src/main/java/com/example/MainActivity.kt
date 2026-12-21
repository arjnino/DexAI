package com.example

import android.content.Intent
import android.os.Bundle
import android.view.KeyEvent
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.dexai.ui.DexAIAppShell
import com.example.dexai.ui.DexAIViewModel
import com.example.ui.theme.DexAITheme

class MainActivity : ComponentActivity() {

    private val viewModel: DexAIViewModel by viewModels()
    private val volDownTimestamps = ArrayDeque<Long>()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        handleOAuthIntent(intent)
        enableEdgeToEdge()
        setContent {
            val prefs by viewModel.prefs.collectAsStateWithLifecycle()
            LaunchedEffect(prefs.darkTheme) {
                val style = if (prefs.darkTheme) {
                    SystemBarStyle.dark(android.graphics.Color.TRANSPARENT)
                } else {
                    SystemBarStyle.light(
                        android.graphics.Color.TRANSPARENT,
                        android.graphics.Color.TRANSPARENT
                    )
                }
                enableEdgeToEdge(statusBarStyle = style, navigationBarStyle = style)
            }
            DexAITheme(darkTheme = prefs.darkTheme) {
                DexAIAppShell(viewModel = viewModel)
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleOAuthIntent(intent)
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        // Foreground fallback for triple-Volume-Down kill switch (global handled by AccessibilityService)
        if (keyCode == KeyEvent.KEYCODE_VOLUME_DOWN && viewModel.prefs.value.volumeKillSwitchEnabled) {
            val now = System.currentTimeMillis()
            volDownTimestamps.addLast(now)
            while (volDownTimestamps.isNotEmpty() && now - volDownTimestamps.first() > 1200L) {
                volDownTimestamps.removeFirst()
            }
            if (volDownTimestamps.size >= 3) {
                volDownTimestamps.clear()
                viewModel.emergencyStop()
                return true
            }
        }
        return super.onKeyDown(keyCode, event)
    }

    private fun handleOAuthIntent(intent: Intent?) {
        val data = intent?.data ?: return
        if (data.scheme == "dexai" && data.host == "oauth") {
            val code = data.getQueryParameter("code")
            val state = data.getQueryParameter("state")
            (application as DexAIApplication).emitOAuthCallback(code, state)
        }
    }
}
