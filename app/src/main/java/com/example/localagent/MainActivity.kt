package com.example.localagent

import android.content.ActivityNotFoundException
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class MainActivity : ComponentActivity() {

    private var canReadFiles by mutableStateOf(false)
    private var models by mutableStateOf<List<ModelFile>>(emptyList())

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        val loop = (application as AgentApplication).loopManager
        val settings = AgentSettings(this)
        setContent {
            AgentTheme {
                val state by loop.state.collectAsStateWithLifecycle()
                val service by AgentAccessibilityService.connected.collectAsStateWithLifecycle()
                var goal by rememberSaveable { mutableStateOf("") }
                var mode by rememberSaveable { mutableStateOf(settings.mode) }
                var modelPath by rememberSaveable { mutableStateOf(settings.modelPath) }

                AgentScreen(
                    state = state,
                    goal = goal,
                    onGoalChange = { goal = it },
                    mode = mode,
                    onModeChange = {
                        mode = it
                        settings.mode = it
                    },
                    models = models,
                    selectedModelPath = modelPath,
                    onModelSelect = {
                        modelPath = it
                        settings.modelPath = it
                    },
                    accessibilityEnabled = service != null,
                    canReadFiles = canReadFiles,
                    onRun = {
                        // 消されたモデルを指したままにならないよう、今あるものだけを渡す
                        val path = modelPath?.takeIf { selected -> models.any { it.path == selected } }
                        service?.let { loop.start(goal, mode, path, it) }
                    },
                    onStop = { loop.stop("アプリの停止ボタン") },
                    onClearLogs = loop::clearLogs,
                    onOpenAccessibility = {
                        open(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
                    },
                    onOpenAppInfo = {
                        open(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, packageUri()))
                    },
                    onOpenFileAccess = ::openFileAccess,
                )
            }
        }
    }

    /** 設定画面から戻ったときに、許可とモデルの一覧を読み直す。 */
    override fun onResume() {
        super.onResume()
        canReadFiles = Environment.isExternalStorageManager()
        lifecycleScope.launch {
            models = withContext(Dispatchers.IO) { ModelCatalog.find(applicationContext) }
        }
    }

    private fun packageUri(): Uri = Uri.fromParts("package", packageName, null)

    private fun openFileAccess() {
        if (!open(Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, packageUri()))) {
            open(Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION))
        }
    }

    private fun open(intent: Intent): Boolean = try {
        startActivity(intent)
        true
    } catch (e: ActivityNotFoundException) {
        false
    }
}

@Composable
internal fun AgentTheme(content: @Composable () -> Unit) {
    val dark = isSystemInDarkTheme()
    val context = LocalContext.current
    val colors = when {
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.S ->
            if (dark) dynamicDarkColorScheme(context) else dynamicLightColorScheme(context)

        dark -> darkColorScheme()
        else -> lightColorScheme()
    }
    MaterialTheme(colorScheme = colors, content = content)
}
