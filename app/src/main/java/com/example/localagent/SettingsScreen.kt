package com.example.localagent

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.animateContentSize
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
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
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** 本人が設定画面で渡す許可。 */
enum class Access(val title: String, val use: String) {
    CONTROL("画面の操作", "ほかのアプリのタップ、入力、読み取り"),
    WRITE("設定の書き換え", "明るさ、自動回転、消灯時間、文字の大きさ"),
    POLICY("サイレントとおやすみモード", "着信モードの切り替え"),
    FILES("ファイル", "Downloadに置いたモデルの読み込み"),
    ASSISTANT("デジタルアシスタント", "電源ボタンの長押しなどで呼び出す"),
}

class SettingsActions(
    val onBack: () -> Unit,
    val onModeChange: (ModelMode) -> Unit,
    val onModelSelect: (String?) -> Unit,
    val onOpenAccess: (Access) -> Unit,
    val onOpenAppInfo: () -> Unit,
    val onClearLogs: () -> Unit,
    val onReset: () -> Unit,
)

@Composable
internal fun SettingsScreen(
    mode: ModelMode,
    models: List<ModelFile>,
    selectedModel: String?,
    access: Set<Access>,
    logs: List<LogEntry>,
    actions: SettingsActions,
) {
    var showLogs by rememberSaveable { mutableStateOf(false) }
    val bottom = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()
    Column(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background).statusBarsPadding()) {
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            RoundButton(Glyph.Back, "戻る", onClick = actions.onBack)
            Text("設定", style = MaterialTheme.typography.headlineSmall)
        }
        LazyColumn(
            Modifier.fillMaxSize(),
            contentPadding = PaddingValues(start = 20.dp, end = 20.dp, top = 12.dp, bottom = bottom + 32.dp),
        ) {
            item { SectionTitle("できること") }
            item { AccessCard(access, actions) }
            item { SectionTitle("考えるモデル") }
            item { ModelCard(mode, models, selectedModel, Access.FILES in access, actions) }
            item { SectionTitle("記録") }
            item {
                Panel {
                    LinkRow(if (showLogs) "記録を閉じる" else "記録を見る（${logs.size}件）") { showLogs = !showLogs }
                    if (showLogs && logs.isNotEmpty()) LinkRow("記録を消す", onClick = actions.onClearLogs)
                }
            }
            if (showLogs) items(logs.asReversed(), key = { it.id }) { LogRow(it) }
            item { SectionTitle("はじめに戻す") }
            item { ResetRow(actions.onReset) }
        }
    }
}

@Composable
private fun SectionTitle(text: String) = Text(
    text,
    Modifier.padding(start = 6.dp, top = 24.dp, bottom = 10.dp),
    style = MaterialTheme.typography.labelLarge,
    color = MaterialTheme.colorScheme.onSurfaceVariant,
)

@Composable
private fun Panel(content: @Composable () -> Unit) = Surface(
    modifier = Modifier.fillMaxWidth(),
    shape = RoundedCornerShape(28.dp),
    color = MaterialTheme.colorScheme.surfaceContainer,
) { Column(Modifier.animateContentSize(settle()).padding(vertical = 8.dp)) { content() } }

@Composable
private fun AccessCard(access: Set<Access>, actions: SettingsActions) = Panel {
    Access.entries.forEach { item ->
        val on = item in access
        Pressable(onClick = { actions.onOpenAccess(item) }, modifier = Modifier.fillMaxWidth()) {
            Row(
                Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(14.dp),
            ) {
                Column(Modifier.weight(1f)) {
                    Text(item.title, style = MaterialTheme.typography.bodyLarge)
                    Text(
                        item.use,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Text(
                    if (on) "オン" else "オフ",
                    style = MaterialTheme.typography.labelLarge,
                    color = if (on) MaterialTheme.colorScheme.secondary else MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Icon(Glyph.Next, null, Modifier.size(18.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
    if (Access.CONTROL !in access) {
        Text(
            "「制限付き設定」と出てオンにできないときは、下からアプリ情報を開き、右上のメニューで「制限付き設定を許可」を選んでください。",
            Modifier.padding(horizontal = 20.dp, vertical = 8.dp),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        LinkRow("アプリ情報を開く", onClick = actions.onOpenAppInfo)
    }
}

@Composable
private fun ModelCard(
    mode: ModelMode,
    models: List<ModelFile>,
    selectedModel: String?,
    canReadFiles: Boolean,
    actions: SettingsActions,
) = Panel {
    Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 6.dp)) {
        ModelMode.entries.forEach { option ->
            val back by animateColorAsState(
                if (option == mode) MaterialTheme.colorScheme.primary else Color.Transparent,
                label = "mode",
            )
            Pressable(onClick = { actions.onModeChange(option) }, modifier = Modifier.weight(1f)) {
                Text(
                    option.label,
                    Modifier.fillMaxWidth().clip(RoundedCornerShape(22.dp)).background(back).padding(vertical = 13.dp),
                    style = MaterialTheme.typography.labelLarge,
                    color = if (option == mode) MaterialTheme.colorScheme.onPrimary else MaterialTheme.colorScheme.onSurface,
                    textAlign = TextAlign.Center,
                )
            }
        }
    }
    Text(
        when (mode) {
            ModelMode.AUTO -> "Downloadのモデルと、Galaxyに入っているGemini Nanoを使い分けます。"
            ModelMode.AICORE -> "Gemini Nanoを優先します。ほかのアプリを操作している間は、Downloadのモデルに切り替わります。"
            ModelMode.LITERT_NPU -> "DownloadのモデルをNPUで動かします。使えないときはGemini Nanoに切り替わります。"
        },
        Modifier.padding(horizontal = 20.dp, vertical = 6.dp),
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
    when {
        !canReadFiles -> LinkRow("Downloadの読み込みを許可する") { actions.onOpenAccess(Access.FILES) }
        models.isEmpty() -> Text(
            "Downloadに .litertlm ファイルがまだありません。スマホの操作には、名前に sm8750 と入ったモデルが必要です。",
            Modifier.padding(horizontal = 20.dp, vertical = 10.dp),
            style = MaterialTheme.typography.bodyMedium,
        )

        else -> {
            ModelRow("自動で選ぶ", "このスマホに合うものを使います", selectedModel == null) { actions.onModelSelect(null) }
            models.forEach { file ->
                val fit = when {
                    file.isForThisPhone -> "Galaxy S25のNPU用"
                    file.isGeneric -> "汎用（GPUかCPUで動作）"
                    else -> "別のチップ用"
                }
                val size = "%.2f GB".format(Locale.ROOT, file.sizeBytes / 1e9)
                ModelRow(file.name, "$fit、$size", selectedModel == file.path) { actions.onModelSelect(file.path) }
            }
        }
    }
}

@Composable
private fun ModelRow(title: String, detail: String, selected: Boolean, onClick: () -> Unit) {
    Pressable(onClick, Modifier.fillMaxWidth()) {
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            Column(Modifier.weight(1f)) {
                Text(title, style = MaterialTheme.typography.bodyMedium)
                Text(
                    detail,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            val back by animateColorAsState(
                if (selected) MaterialTheme.colorScheme.secondary else MaterialTheme.colorScheme.outlineVariant,
                label = "model",
            )
            Box(Modifier.size(24.dp).background(back, CircleShape), contentAlignment = Alignment.Center) {
                if (selected) Icon(Glyph.Check, null, Modifier.size(16.dp), tint = MaterialTheme.colorScheme.onSecondary)
            }
        }
    }
}

@Composable
private fun LinkRow(text: String, color: Color = MaterialTheme.colorScheme.onSurface, onClick: () -> Unit) {
    Pressable(onClick, Modifier.fillMaxWidth()) {
        Row(
            Modifier.fillMaxWidth().heightIn(min = 52.dp).padding(horizontal = 20.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) { Text(text, style = MaterialTheme.typography.bodyLarge, color = color) }
    }
}

@Composable
private fun LogRow(entry: LogEntry) {
    val time = SimpleDateFormat("HH:mm:ss", Locale.JAPAN).format(Date(entry.timeMillis))
    Column(Modifier.fillMaxWidth().padding(horizontal = 6.dp, vertical = 8.dp)) {
        Text(
            "$time  ${entry.kind.label}${if (entry.step > 0) "  手順${entry.step}" else ""}",
            style = MaterialTheme.typography.bodySmall,
            color = if (entry.kind == LogKind.ERROR) {
                MaterialTheme.colorScheme.error
            } else {
                MaterialTheme.colorScheme.onSurfaceVariant
            },
        )
        Text(entry.text, style = MaterialTheme.typography.bodyMedium)
    }
}

@Composable
private fun ResetRow(onReset: () -> Unit) {
    var asking by rememberSaveable { mutableStateOf(false) }
    Panel { LinkRow("初期化", MaterialTheme.colorScheme.error) { asking = true } }
    if (!asking) return
    AlertDialog(
        onDismissRequest = { asking = false },
        title = { Text("初期化しますか？") },
        text = { Text("会話、記録、モデルの選択を消して、最初の状態に戻します。モデルのファイルと、スマホ側の許可はそのまま残ります。") },
        confirmButton = {
            TextButton(onClick = {
                asking = false
                onReset()
            }) { Text("初期化する", color = MaterialTheme.colorScheme.error) }
        },
        dismissButton = { TextButton(onClick = { asking = false }) { Text("やめる") } },
    )
}
