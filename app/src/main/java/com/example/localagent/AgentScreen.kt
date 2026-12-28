package com.example.localagent

import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.calculateEndPadding
import androidx.compose.foundation.layout.calculateStartPadding
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** 状態を持たない画面本体。値と動作はすべて [MainActivity] から受け取る。 */
@Composable
fun AgentScreen(
    state: AgentUiState,
    goal: String,
    onGoalChange: (String) -> Unit,
    mode: ModelMode,
    onModeChange: (ModelMode) -> Unit,
    models: List<ModelFile>,
    selectedModelPath: String?,
    onModelSelect: (String?) -> Unit,
    accessibilityEnabled: Boolean,
    canReadFiles: Boolean,
    isAssistant: Boolean,
    onRun: () -> Unit,
    onStop: () -> Unit,
    onClearLogs: () -> Unit,
    onOpenAccessibility: () -> Unit,
    onOpenAppInfo: () -> Unit,
    onOpenFileAccess: () -> Unit,
    onOpenAssistantSettings: () -> Unit,
    onReset: () -> Unit,
) {
    val insets = WindowInsets.safeDrawing.asPaddingValues()
    val direction = LocalLayoutDirection.current
    Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
        LazyColumn(
            modifier = Modifier.fillMaxSize().imePadding(),
            contentPadding = PaddingValues(
                start = insets.calculateStartPadding(direction) + 16.dp,
                end = insets.calculateEndPadding(direction) + 16.dp,
                top = insets.calculateTopPadding() + 16.dp,
                bottom = insets.calculateBottomPadding() + 24.dp,
            ),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            item(key = "title") {
                Text("Local Agent", style = MaterialTheme.typography.headlineMedium)
            }
            if (!accessibilityEnabled) {
                item(key = "accessibility") {
                    SetupCard(
                        modifier = Modifier.animateItem(),
                        title = "ユーザー補助をオンにする",
                        body = "画面の読み取りと操作に必要です。「インストール済みアプリ」から Local Agent 自律操作 を選びます。" +
                            "灰色で押せないときは、アプリ情報の右上のメニューで「制限付き設定を許可」を選んでください。",
                        action = "設定を開く",
                        onAction = onOpenAccessibility,
                        secondary = "アプリ情報",
                        onSecondary = onOpenAppInfo,
                    )
                }
            }
            if (!canReadFiles) {
                item(key = "files") {
                    SetupCard(
                        modifier = Modifier.animateItem(),
                        title = "モデルの読み込みを許可する",
                        body = "Downloadフォルダに置いた .litertlm モデルを読むために使います。AICoreだけで試すなら後でもかまいません。",
                        action = "設定を開く",
                        onAction = onOpenFileAccess,
                    )
                }
            }
            item(key = "goal") {
                GoalInput(state, goal, onGoalChange, accessibilityEnabled, onRun, onStop, Modifier.animateItem())
            }
            item(key = "model") {
                ModelPicker(state.running, mode, onModeChange, models, selectedModelPath, onModelSelect, canReadFiles, Modifier.animateItem())
            }
            item(key = "assistant") {
                AssistantRow(isAssistant, onOpenAssistantSettings, Modifier.animateItem())
            }
            item(key = "logHeader") {
                Row(Modifier.animateItem().fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text("実行ログ", Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
                    TextButton(onClick = onClearLogs, enabled = state.logs.isNotEmpty() && !state.running) {
                        Text("消去")
                    }
                }
            }
            if (state.logs.isEmpty()) {
                item(key = "logEmpty") {
                    Text(
                        "実行すると、AIの考えと押した座標がここに出ます。",
                        modifier = Modifier.animateItem(),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            } else {
                // 新しいものを上に置き、スクロールしなくても今の動きが見えるようにする
                items(state.logs.asReversed(), key = { it.id }) { LogRow(it, Modifier.animateItem()) }
            }
            item(key = "reset") {
                ResetButton(onReset, Modifier.animateItem())
            }
        }
    }
}

@Composable
private fun SetupCard(
    modifier: Modifier,
    title: String,
    body: String,
    action: String,
    onAction: () -> Unit,
    secondary: String? = null,
    onSecondary: () -> Unit = {},
) {
    Card(
        modifier = modifier,
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.secondaryContainer,
            contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
        ),
    ) {
        Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(title, style = MaterialTheme.typography.titleMedium)
            Text(body, style = MaterialTheme.typography.bodyMedium)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = onAction) { Text(action) }
                if (secondary != null) TextButton(onClick = onSecondary) { Text(secondary) }
            }
        }
    }
}

@Composable
private fun AssistantRow(isAssistant: Boolean, onOpen: () -> Unit, modifier: Modifier) {
    Row(modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text("デジタルアシスタント", style = MaterialTheme.typography.titleMedium)
            Text(
                if (isAssistant) {
                    "Local Agent が選ばれています。どの画面からでも呼び出せます。"
                } else {
                    "「デジタルアシスタントアプリ」で Local Agent を選ぶと、どの画面からでも呼び出せます。"
                },
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        TextButton(onClick = onOpen) { Text(if (isAssistant) "変更" else "設定を開く") }
    }
}

@Composable
private fun ResetButton(onReset: () -> Unit, modifier: Modifier) {
    var asking by rememberSaveable { mutableStateOf(false) }
    TextButton(
        onClick = { asking = true },
        modifier = modifier,
        colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error),
    ) { Text("初期化") }
    if (asking) {
        AlertDialog(
            onDismissRequest = { asking = false },
            title = { Text("初期化しますか？") },
            text = {
                Text(
                    "実行中なら止め、入力、モデルの選択、ログ、読み込んだAIを最初の状態に戻します。" +
                        "Downloadフォルダのモデルと、端末の許可はそのまま残ります。",
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        asking = false
                        onReset()
                    },
                    colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error),
                ) { Text("初期化する") }
            },
            dismissButton = { TextButton(onClick = { asking = false }) { Text("キャンセル") } },
        )
    }
}

@Composable
private fun GoalInput(
    state: AgentUiState,
    goal: String,
    onGoalChange: (String) -> Unit,
    accessibilityEnabled: Boolean,
    onRun: () -> Unit,
    onStop: () -> Unit,
    modifier: Modifier,
) {
    val progress by animateFloatAsState(state.step / AgentLoopManager.MAX_STEPS.toFloat(), label = "progress")
    Column(modifier.animateContentSize(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        OutlinedTextField(
            value = goal,
            onValueChange = onGoalChange,
            modifier = Modifier.fillMaxWidth(),
            enabled = !state.running,
            label = { Text("ゴール") },
            placeholder = { Text("例: 設定アプリを開いてWi-Fiをオフにして") },
            minLines = 2,
            maxLines = 5,
        )
        if (state.running) {
            Button(
                onClick = onStop,
                modifier = Modifier.fillMaxWidth().heightIn(min = 52.dp),
                colors = ButtonDefaults.buttonColors(
                    containerColor = MaterialTheme.colorScheme.error,
                    contentColor = MaterialTheme.colorScheme.onError,
                ),
            ) { Text("停止") }
            LinearProgressIndicator(
                progress = { progress },
                modifier = Modifier.fillMaxWidth(),
            )
        } else {
            Button(
                onClick = onRun,
                enabled = accessibilityEnabled && goal.isNotBlank(),
                modifier = Modifier.fillMaxWidth().heightIn(min = 52.dp),
            ) { Text("実行") }
        }
        val status = if (state.step > 0) "${state.step}/${AgentLoopManager.MAX_STEPS}  ${state.status}" else state.status
        Text(status, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
private fun ModelPicker(
    running: Boolean,
    mode: ModelMode,
    onModeChange: (ModelMode) -> Unit,
    models: List<ModelFile>,
    selectedPath: String?,
    onSelect: (String?) -> Unit,
    canReadFiles: Boolean,
    modifier: Modifier,
) {
    Column(modifier.animateContentSize(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text("使用モデル", style = MaterialTheme.typography.titleMedium)
        SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
            ModelMode.entries.forEachIndexed { index, item ->
                SegmentedButton(
                    selected = item == mode,
                    onClick = { onModeChange(item) },
                    enabled = !running,
                    shape = SegmentedButtonDefaults.itemShape(index, ModelMode.entries.size),
                    icon = {},
                ) { Text(item.label, maxLines = 1, style = MaterialTheme.typography.labelMedium) }
            }
        }
        val explanation = when (mode) {
            ModelMode.AUTO -> "最初の計画はAICore、ほかのアプリの操作中はLiteRT-LMが考えます。"
            ModelMode.AICORE -> "AICoreはこのアプリが前に出ている間しか動かないため、操作中はLiteRT-LMに切り替わります。"
            ModelMode.LITERT_NPU -> "計画から操作まで、すべてHexagon NPUのLiteRT-LMが考えます。"
        }
        Text(
            explanation,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        if (models.isEmpty()) {
            if (canReadFiles) {
                Text(
                    "Downloadフォルダに .litertlm モデルがありません。sm8750 と名前に入ったものを置いてください。",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.error,
                )
            }
        } else {
            models.forEachIndexed { index, model ->
                val selected = selectedPath == model.path || (index == 0 && models.none { it.path == selectedPath })
                Row(
                    Modifier
                        .fillMaxWidth()
                        .heightIn(min = 48.dp)
                        .selectable(selected, enabled = !running, role = Role.RadioButton) { onSelect(model.path) },
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    RadioButton(selected = selected, onClick = null, enabled = !running)
                    Spacer(Modifier.width(12.dp))
                    Column(Modifier.weight(1f)) {
                        Text(
                            model.name,
                            maxLines = 1,
                            overflow = TextOverflow.MiddleEllipsis,
                            style = MaterialTheme.typography.bodyMedium,
                        )
                        Text(
                            describe(model),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
        }
    }
}

private fun describe(model: ModelFile): String {
    val size = String.format(Locale.US, "%.2f GB", model.sizeBytes / 1_000_000_000.0)
    val target = when {
        model.isForThisPhone -> "NPU用（Snapdragon 8 Elite）"
        model.isGeneric -> "汎用（GPUかCPUで動作）"
        else -> "この端末のNPUには合いません"
    }
    return "$size・$target"
}

@Composable
private fun LogRow(entry: LogEntry, modifier: Modifier) {
    val color = when (entry.kind) {
        LogKind.ERROR -> MaterialTheme.colorScheme.error
        LogKind.ACTION -> MaterialTheme.colorScheme.primary
        LogKind.THOUGHT -> MaterialTheme.colorScheme.tertiary
        LogKind.INFO, LogKind.RESULT -> MaterialTheme.colorScheme.onSurfaceVariant
    }
    Column(modifier, verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                entry.kind.label,
                color = color,
                style = MaterialTheme.typography.labelLarge,
                fontWeight = FontWeight.SemiBold,
            )
            Spacer(Modifier.width(8.dp))
            val time = SimpleDateFormat("HH:mm:ss", Locale.JAPAN).format(Date(entry.timeMillis))
            Text(
                if (entry.step > 0) "手順${entry.step}・$time" else time,
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        SelectionContainer { Text(entry.text, style = MaterialTheme.typography.bodyMedium) }
        HorizontalDivider(Modifier.padding(top = 8.dp))
    }
}
