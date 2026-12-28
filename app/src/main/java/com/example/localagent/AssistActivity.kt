package com.example.localagent

import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import java.io.File

/**
 * 「デフォルトのデジタル アシスタント アプリ」として呼び出されたときの画面。
 * 今のアプリの上に入力欄だけを重ね、実行したら自分は閉じて、下にあった画面から操作を始める。
 */
class AssistActivity : ComponentActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        val loop = (application as AgentApplication).loopManager
        val settings = AgentSettings(this)
        setContent {
            AgentTheme {
                val state by loop.state.collectAsStateWithLifecycle()
                val service by AgentAccessibilityService.connected.collectAsStateWithLifecycle()
                AssistPanel(
                    state = state,
                    ready = service != null,
                    onRun = { goal ->
                        val path = settings.modelPath?.takeIf { File(it).isFile }
                        if (service?.let { loop.start(goal, settings.mode, path, it) } == true) finish()
                    },
                    onStop = { loop.stop("アシスタント画面の停止ボタン") },
                    onOpenApp = {
                        startActivity(Intent(this, MainActivity::class.java))
                        finish()
                    },
                    onDismiss = ::finish,
                )
            }
        }
    }
}

@Composable
private fun AssistPanel(
    state: AgentUiState,
    ready: Boolean,
    onRun: (String) -> Unit,
    onStop: () -> Unit,
    onOpenApp: () -> Unit,
    onDismiss: () -> Unit,
) {
    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.BottomCenter) {
        Box(
            Modifier
                .fillMaxSize()
                .background(Color.Black.copy(alpha = 0.32f))
                .clickable(remember { MutableInteractionSource() }, indication = null, onClickLabel = "閉じる", onClick = onDismiss),
        )
        Surface(
            modifier = Modifier.widthIn(max = 640.dp).fillMaxWidth(),
            shape = RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp),
            color = MaterialTheme.colorScheme.surface,
        ) {
            Column(
                Modifier
                    .navigationBarsPadding()
                    .imePadding()
                    .padding(start = 20.dp, end = 20.dp, top = 20.dp, bottom = 16.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                when {
                    state.running -> Running(state, onStop)
                    !ready -> NotReady(onOpenApp)
                    else -> GoalEntry(onRun, onOpenApp)
                }
            }
        }
    }
}

@Composable
private fun GoalEntry(onRun: (String) -> Unit, onOpenApp: () -> Unit) {
    var goal by rememberSaveable { mutableStateOf("") }
    val focus = remember { FocusRequester() }
    LaunchedEffect(Unit) { focus.requestFocus() }
    Text("何をしますか？", style = MaterialTheme.typography.titleLarge)
    OutlinedTextField(
        value = goal,
        onValueChange = { goal = it },
        modifier = Modifier.fillMaxWidth().focusRequester(focus).testTag("assist_goal"),
        placeholder = { Text("例: Wi-Fiをオフにして") },
        maxLines = 4,
        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Go),
        keyboardActions = KeyboardActions(onGo = { if (goal.isNotBlank()) onRun(goal) }),
    )
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
        TextButton(onClick = onOpenApp, modifier = Modifier.heightIn(min = 48.dp)) { Text("アプリを開く") }
        Button(
            onClick = { onRun(goal) },
            enabled = goal.isNotBlank(),
            modifier = Modifier.heightIn(min = 48.dp),
        ) { Text("実行") }
    }
}

@Composable
private fun Running(state: AgentUiState, onStop: () -> Unit) {
    Text("実行中", style = MaterialTheme.typography.titleLarge)
    Text("${state.step}/${AgentLoopManager.MAX_STEPS}  ${state.status}", style = MaterialTheme.typography.bodyLarge)
    Button(
        onClick = onStop,
        modifier = Modifier.fillMaxWidth().heightIn(min = 52.dp),
        colors = ButtonDefaults.buttonColors(
            containerColor = MaterialTheme.colorScheme.error,
            contentColor = MaterialTheme.colorScheme.onError,
        ),
    ) { Text("停止") }
}

@Composable
private fun NotReady(onOpenApp: () -> Unit) {
    Text("ユーザー補助がオフです", style = MaterialTheme.typography.titleLarge)
    Text(
        "画面の操作には、Local Agent のユーザー補助をオンにする必要があります。アプリを開くと手順が出ます。",
        style = MaterialTheme.typography.bodyMedium,
    )
    Button(onClick = onOpenApp, modifier = Modifier.fillMaxWidth().heightIn(min = 52.dp)) { Text("アプリを開く") }
}
