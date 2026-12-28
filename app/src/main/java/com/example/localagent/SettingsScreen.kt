package com.example.localagent

import androidx.compose.animation.AnimatedVisibility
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
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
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
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** 本人が設定画面で渡す許可。 */
enum class Access(val title: String, val use: String) {
    CONTROL("画面の操作", "ほかのアプリのタップ、入力、読み取り"),
    WRITE("設定の書き換え", "明るさ、自動回転、文字の大きさなど"),
    POLICY("サイレントとおやすみモード", "着信モードの切り替え"),
    FILES("ファイル", "Downloadに置いたモデルの読み込み"),
    ASSISTANT("デジタルアシスタント", "電源ボタンの長押しなどで呼び出す"),
}

class SettingsActions(
    val onBack: () -> Unit,
    val onModeChange: (ModelMode) -> Unit,
    val onModelSelect: (String?) -> Unit,
    val online: OnlineActions,
    val onOpenAccess: (Access) -> Unit,
    val onOpenAppInfo: () -> Unit,
    val onClearLogs: () -> Unit,
    val onReset: () -> Unit,
)

class OnlineActions(
    val onProvider: (OnlineProvider) -> Unit,
    val onModel: (OnlineModel) -> Unit,
    val onOpenKeyPage: () -> Unit,
    /** 保存できない形なら false。 */
    val onSaveKey: (String) -> Boolean,
    val onDeleteKey: () -> Unit,
    val onCheck: () -> Unit,
)

/** 設定画面に出す、オンラインAIの今の状態。キーそのものは入れない。 */
data class OnlineSetup(
    val provider: OnlineProvider,
    val model: OnlineModel,
    val hasKey: Boolean,
    val rejected: Boolean = false,
    val checking: Boolean = false,
    val result: String? = null,
)

@Composable
internal fun SettingsScreen(
    mode: ModelMode,
    /** 「端末の中」に戻したときの選び方。 */
    localMode: ModelMode,
    online: OnlineSetup,
    models: List<ModelFile>,
    selectedModel: String?,
    access: Set<Access>,
    logs: List<LogEntry>,
    /** 「考えるモデル」のところから見せる。 */
    startAtModel: Boolean,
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
            Modifier.fillMaxSize().imePadding(),
            state = rememberLazyListState(if (startAtModel) MODEL_SECTION else 0),
            contentPadding = PaddingValues(start = 20.dp, end = 20.dp, top = 12.dp, bottom = bottom + 32.dp),
        ) {
            item { SectionTitle("できること") }
            item { AccessCard(access, actions) }
            item { SectionTitle("考えるモデル") }
            item {
                Panel {
                    Segments(
                        listOf(false to "端末の中", true to "オンライン"),
                        selected = mode == ModelMode.ONLINE,
                        MaterialTheme.colorScheme.primary,
                        MaterialTheme.colorScheme.onPrimary,
                    ) { actions.onModeChange(if (it) ModelMode.ONLINE else localMode) }
                    if (mode == ModelMode.ONLINE) {
                        OnlinePart(online, actions.online)
                    } else {
                        LocalPart(mode, models, selectedModel, Access.FILES in access, actions)
                    }
                }
            }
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

/** 設定の一覧の中で、「考えるモデル」の見出しが何番目か。 */
private const val MODEL_SECTION = 2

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

/** 横に並べて1つだけ選ぶ部品。 */
@Composable
private fun <T> Segments(options: List<Pair<T, String>>, selected: T, back: Color, front: Color, onPick: (T) -> Unit) {
    Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 6.dp)) {
        options.forEach { (option, label) ->
            val on = option == selected
            val fill by animateColorAsState(if (on) back else back.copy(alpha = 0f), label = "segment")
            Pressable(onClick = { onPick(option) }, modifier = Modifier.weight(1f).semantics { this.selected = on }) {
                Text(
                    label,
                    Modifier.fillMaxWidth().clip(RoundedCornerShape(22.dp)).background(fill).padding(vertical = 13.dp),
                    style = MaterialTheme.typography.labelLarge,
                    color = if (on) front else MaterialTheme.colorScheme.onSurface,
                    textAlign = TextAlign.Center,
                )
            }
        }
    }
}

@Composable
private fun Note(text: String) = Text(
    text,
    Modifier.padding(horizontal = 20.dp, vertical = 6.dp),
    style = MaterialTheme.typography.bodySmall,
    color = MaterialTheme.colorScheme.onSurfaceVariant,
)

@Composable
private fun OnlinePart(setup: OnlineSetup, actions: OnlineActions) {
    val provider = setup.provider
    Note(
        "オンラインの間は、この会話のやりとり、日時、電池の残り、操作中の画面の文字、アプリの名前の一部を" +
            "${provider.company}へ送ります。パスワード欄の中身と、画面の画像は送りません。",
    )
    Segments(
        OnlineProvider.entries.map { it to it.label },
        provider,
        MaterialTheme.colorScheme.primaryContainer,
        MaterialTheme.colorScheme.onPrimaryContainer,
        actions.onProvider,
    )
    provider.models.forEach { model ->
        ModelRow(model.label, model.note, model == setup.model) { actions.onModel(model) }
    }
    Note("${provider.caution}料金は100万トークンあたりの目安で、2026年12月に公式ページで確かめたものです。")
    KeyPart(setup, actions)
}

@Composable
private fun KeyPart(setup: OnlineSetup, actions: OnlineActions) {
    // 入力中のキーは、画面の状態としても保存しない
    var typed by remember(setup.provider) { mutableStateOf("") }
    var badShape by remember(setup.provider) { mutableStateOf(false) }
    var focused by remember { mutableStateOf(false) }
    val save = { if (actions.onSaveKey(typed)) typed = "" else badShape = true }
    // キーボードが出ても、欄の下のボタンまで見えるようにする
    val whole = remember { BringIntoViewRequester() }
    val keyboard = WindowInsets.ime.getBottom(LocalDensity.current)
    LaunchedEffect(focused, keyboard, badShape) { if (focused) whole.bringIntoView() }
    Column(
        Modifier.fillMaxWidth().bringIntoViewRequester(whole).padding(horizontal = 20.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Text(
            when {
                setup.rejected -> "${setup.provider.label}のAPIキーを入れ直してください"
                setup.hasKey -> "${setup.provider.label}のAPIキーは保存済みです"
                else -> "${setup.provider.label}のAPIキー"
            },
            style = MaterialTheme.typography.titleMedium,
            color = if (setup.rejected) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface,
        )
        if (!setup.hasKey || setup.rejected) {
            BasicTextField(
                value = typed,
                onValueChange = {
                    typed = it
                    badShape = false
                },
                modifier = Modifier
                    .fillMaxWidth()
                    .onFocusChanged { focused = it.isFocused }
                    .semantics { contentDescription = "APIキー" },
                singleLine = true,
                textStyle = MaterialTheme.typography.bodyLarge.copy(color = MaterialTheme.colorScheme.onSurface),
                cursorBrush = SolidColor(MaterialTheme.colorScheme.secondary),
                visualTransformation = PasswordVisualTransformation(),
                keyboardOptions = KeyboardOptions(
                    autoCorrectEnabled = false,
                    keyboardType = KeyboardType.Password,
                    imeAction = ImeAction.Done,
                ),
                keyboardActions = KeyboardActions(onDone = { save() }),
                decorationBox = { field ->
                    Box(
                        Modifier
                            .fillMaxWidth()
                            .background(MaterialTheme.colorScheme.background, RoundedCornerShape(20.dp))
                            .padding(horizontal = 18.dp, vertical = 14.dp),
                    ) {
                        if (typed.isEmpty()) {
                            Text(
                                "ここに貼り付け",
                                style = MaterialTheme.typography.bodyLarge,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        field()
                    }
                },
            )
            if (badShape) {
                Text(
                    "キーの形ではないようです。全体をコピーして貼り付けてください。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                )
            }
            WideButton("保存して試す", MaterialTheme.colorScheme.primary, MaterialTheme.colorScheme.onPrimary) { save() }
        }
        val status = if (setup.checking) "${setup.model.label}につないでいます" else setup.result
        AnimatedVisibility(status != null) {
            Text(
                status.orEmpty(),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
    if (!setup.hasKey || setup.rejected) {
        LinkRow("${setup.provider.company}のキーを作るページを開く", onClick = actions.onOpenKeyPage)
    } else if (!setup.checking) {
        LinkRow("もう一度試す", onClick = actions.onCheck)
    }
    if (setup.hasKey) LinkRow("キーを消す", MaterialTheme.colorScheme.error, actions.onDeleteKey)
    Note("キーはこのスマホの中で暗号化して保存し、${setup.provider.company}へ頼むときだけ使います。")
}

@Composable
private fun LocalPart(
    mode: ModelMode,
    models: List<ModelFile>,
    selectedModel: String?,
    canReadFiles: Boolean,
    actions: SettingsActions,
) {
    Note("質問も画面の内容も、このスマホの中だけで考えます。")
    Segments(
        ModelMode.entries.filter { it != ModelMode.ONLINE }.map { it to it.label },
        mode,
        MaterialTheme.colorScheme.primaryContainer,
        MaterialTheme.colorScheme.onPrimaryContainer,
        actions.onModeChange,
    )
    Note(
        when (mode) {
            ModelMode.AUTO, ModelMode.ONLINE -> "Downloadのモデルと、Galaxyに入っているGemini Nanoを使い分けます。"
            ModelMode.AICORE -> "Gemini Nanoを優先します。ほかのアプリを操作している間は、Downloadのモデルに切り替わります。"
            ModelMode.LITERT_NPU -> "DownloadのモデルをNPUで動かします。使えないときはGemini Nanoに切り替わります。"
        },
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
        text = { Text("会話、記録、モデルの選択、オンラインAIのキーを消して、最初の状態に戻します。モデルのファイルと、スマホ側の許可はそのまま残ります。") },
        confirmButton = {
            TextButton(onClick = {
                asking = false
                onReset()
            }) { Text("初期化する", color = MaterialTheme.colorScheme.error) }
        },
        dismissButton = { TextButton(onClick = { asking = false }) { Text("やめる") } },
    )
}
