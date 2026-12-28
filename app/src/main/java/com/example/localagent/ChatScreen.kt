package com.example.localagent

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.exclude
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import java.time.LocalTime
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first

/** 会話の画面から起きること。 */
class ChatActions(
    val onSend: (String, Ask) -> Unit,
    val onStop: () -> Unit,
    val onNewChat: () -> Unit,
    val onOpenSettings: () -> Unit,
    val onOpenModels: () -> Unit,
    val onGrant: (Need) -> Unit,
    val onRetry: (ChatItem.Missing) -> Unit,
)

private class Idea(val icon: ImageVector, val text: String, val prompt: String = text)

private val ideas = listOf(
    Idea(Glyph.Sound, "音量を半分にして"),
    Idea(Glyph.Pen, "お礼のメッセージを考えて", "手伝ってくれた友だちに送る、短いお礼のメッセージを考えて"),
    Idea(Glyph.Lamp, "ライトをつけて"),
    Idea(Glyph.Bag, "Spotifyをインストールして"),
)

/**
 * キーボードの分の余白。別のアプリのキーボードが閉じきる前に開くと、最初だけその高さが届いて
 * 入力欄が画面の中ほどに出てしまうので、一度閉じたのを見てから従う。
 */
@Composable
private fun keyboardInsets(): WindowInsets {
    val ime = WindowInsets.ime
    val density = LocalDensity.current
    val windowFocused = LocalWindowInfo.current.isWindowFocused
    var ours by rememberSaveable { mutableStateOf(false) }
    LaunchedEffect(ime, density, windowFocused) {
        if (ours || !windowFocused) return@LaunchedEffect
        snapshotFlow { ime.getBottom(density) }.first { it == 0 }
        ours = true
    }
    return if (ours) ime else NoInsets
}

private val NoInsets = WindowInsets(0, 0, 0, 0)

@Composable
internal fun ChatScreen(
    state: ChatUiState,
    draft: String,
    onDraftChange: (String) -> Unit,
    ask: Ask,
    onAskChange: (Ask) -> Unit,
    /** オンラインAIを使っているときの、そのモデルの名前。 */
    onlineModel: String?,
    granted: (Need) -> Boolean,
    actions: ChatActions,
) {
    val send = { text: String ->
        onDraftChange("")
        actions.onSend(text, ask)
    }
    Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background)) {
        AnimatedContent(
            targetState = state.items.isEmpty(),
            transitionSpec = {
                (fadeIn(tween(260, 60)) + scaleIn(settle(), initialScale = 0.96f)) togetherWith
                    (fadeOut(tween(140)) + scaleOut(settle(), targetScale = 1.03f))
            },
            label = "home",
        ) { empty ->
            if (empty) {
                Welcome(onPick = send)
            } else {
                Conversation(state, granted, actions)
            }
        }
        TopBar(showNew = state.items.isNotEmpty(), onlineModel, actions)
        // 文字が入力欄の後ろへ入るときに、背景へ溶けるようにする
        val base = MaterialTheme.colorScheme.background
        Box(
            Modifier
                .align(Alignment.BottomCenter)
                .fillMaxWidth()
                .background(Brush.verticalGradient(0f to base.copy(alpha = 0f), 0.35f to base))
                .windowInsetsPadding(keyboardInsets().union(WindowInsets.navigationBars))
                .padding(top = 20.dp),
            contentAlignment = Alignment.BottomCenter,
        ) {
            Composer(draft, onDraftChange, ask, onAskChange, state.busy, onSend = { send(draft) }, onStop = actions.onStop)
        }
    }
}

@Composable
private fun TopBar(showNew: Boolean, onlineModel: String?, actions: ChatActions) {
    val base = MaterialTheme.colorScheme.background
    Row(
        Modifier
            .fillMaxWidth()
            .background(Brush.verticalGradient(0.4f to base, 1f to base.copy(alpha = 0f)))
            .statusBarsPadding()
            .padding(start = 12.dp, end = 12.dp, top = 6.dp, bottom = 18.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        RoundButton(Glyph.Tune, "設定", onClick = actions.onOpenSettings)
        // 端末の外へ送る状態だと、会話の画面だけでも分かるようにする
        Box(Modifier.weight(1f)) {
            if (onlineModel != null) {
                Pressable(onClick = actions.onOpenModels) {
                    Row(
                        Modifier
                            .background(MaterialTheme.colorScheme.surfaceContainer.copy(alpha = 0.92f), CircleShape)
                            .padding(horizontal = 14.dp, vertical = 9.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Box(Modifier.size(8.dp).background(MaterialTheme.colorScheme.secondary, CircleShape))
                        Text(
                            "オンライン  $onlineModel",
                            style = MaterialTheme.typography.labelMedium,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }
        }
        AnimatedVisibility(showNew, enter = fadeIn() + scaleIn(pop()), exit = fadeOut() + scaleOut()) {
            RoundButton(Glyph.New, "新しい会話", onClick = actions.onNewChat)
        }
    }
}

// region 最初の画面

@Composable
private fun Welcome(onPick: (String) -> Unit) {
    val hello = remember {
        when (LocalTime.now().hour) {
            in 4..10 -> "おはようございます"
            in 11..17 -> "こんにちは"
            else -> "こんばんは"
        }
    }
    val insets = keyboardInsets()
    val density = LocalDensity.current
    val typing by remember(insets, density) { derivedStateOf { insets.getBottom(density) > 0 } }
    val dropSize by animateDpAsState(if (typing) 128.dp else 232.dp, settle(), label = "drop")
    Column(
        Modifier
            .fillMaxSize()
            .windowInsetsPadding(keyboardInsets().exclude(WindowInsets.navigationBars))
            .verticalScroll(rememberScrollState())
            .statusBarsPadding()
            .windowInsetsPadding(WindowInsets.navigationBars)
            .padding(start = 24.dp, end = 24.dp, top = 56.dp, bottom = COMPOSER_SPACE),
    ) {
        Drop(if (typing) Mood.THINKING else Mood.CALM, dropSize, Modifier.align(Alignment.CenterHorizontally))
        Spacer(Modifier.height(20.dp))
        Text(hello, style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Text("聞くのも、操作も、\nここからどうぞ", style = MaterialTheme.typography.displaySmall)
        Spacer(Modifier.height(20.dp))
        ideas.forEachIndexed { index, idea ->
            Arriving(delayMs = 90L + index * 45L) { IdeaRow(idea) { onPick(idea.prompt) } }
        }
    }
}

@Composable
private fun IdeaRow(idea: Idea, onClick: () -> Unit) {
    Pressable(onClick, Modifier.fillMaxWidth()) {
        Row(
            Modifier.fillMaxWidth().heightIn(min = 52.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            Icon(idea.icon, null, Modifier.size(22.dp), tint = MaterialTheme.colorScheme.secondary)
            Text(idea.text, Modifier.weight(1f), style = MaterialTheme.typography.bodyLarge)
        }
    }
}

/** 下から少し持ち上がって現れる。1度だけ動く。 */
@Composable
private fun Arriving(delayMs: Long = 0, content: @Composable () -> Unit) {
    var arrived by rememberSaveable { mutableStateOf(false) }
    LaunchedEffect(Unit) {
        if (!arrived) delay(delayMs)
        arrived = true
    }
    val shown by animateFloatAsState(if (arrived) 1f else 0f, settle(), label = "arrive")
    Box(
        Modifier.graphicsLayer {
            alpha = shown.coerceIn(0f, 1f)
            translationY = (1f - shown) * 22.dp.toPx()
        },
    ) { content() }
}

// endregion

// region 会話

@Composable
private fun Conversation(state: ChatUiState, granted: (Need) -> Boolean, actions: ChatActions) {
    val list = rememberLazyListState()
    val newest = state.items.asReversed()
    // 開き直したときや、さかのぼったときに、前からある項目まで現れる動きをしないようにする
    val seen = rememberSaveable { state.items.dropLast(if (state.busy) 1 else 0).lastOrNull()?.id ?: 0L }
    // 自分が送ったときは、必ずいちばん新しいところへ戻る
    val sent = state.items.count { it is ChatItem.User }
    var scrolledFor by remember { mutableStateOf(sent) }
    LaunchedEffect(sent) {
        if (sent != scrolledFor) list.animateScrollToItem(0)
        scrolledFor = sent
    }
    LazyColumn(
        modifier = Modifier
            .fillMaxSize()
            .windowInsetsPadding(keyboardInsets().union(WindowInsets.navigationBars)),
        state = list,
        reverseLayout = true,
        verticalArrangement = Arrangement.spacedBy(18.dp, Alignment.Bottom),
        contentPadding = PaddingValues(
            start = 20.dp,
            end = 20.dp,
            top = 112.dp,
            bottom = COMPOSER_SPACE,
        ),
    ) {
        items(newest, key = { it.id }, contentType = { it::class }) { item ->
            Box(
                Modifier.fillMaxWidth().animateItem(
                    fadeInSpec = tween(220),
                    placementSpec = settle(),
                    fadeOutSpec = tween(120),
                ),
            ) {
                when (item) {
                    is ChatItem.User -> UserBubble(item.text)
                    is ChatItem.Answer -> AnswerText(item)
                    is ChatItem.Changed -> ChangedLine(item, fresh = item.id > seen)
                    is ChatItem.Run -> RunCard(item, actions.onStop)
                    is ChatItem.Missing -> MissingCard(item, granted(item.need), actions)
                }
            }
        }
    }
}

@Composable
internal fun UserBubble(text: String) {
    Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.CenterEnd) {
        Text(
            text,
            Modifier
                .padding(start = 48.dp)
                .clip(RoundedCornerShape(24.dp, 24.dp, 8.dp, 24.dp))
                .background(MaterialTheme.colorScheme.primaryContainer)
                .padding(horizontal = 18.dp, vertical = 12.dp),
            style = MaterialTheme.typography.bodyLarge,
            color = MaterialTheme.colorScheme.onPrimaryContainer,
        )
    }
}

@Composable
internal fun AnswerText(item: ChatItem.Answer, showCopy: Boolean = true) {
    Column(Modifier.fillMaxWidth()) {
        if (item.writing && item.text.isEmpty()) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Drop(Mood.THINKING, 52.dp)
                Text(
                    item.status,
                    Modifier.padding(start = 8.dp),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        } else {
            SelectionContainer { RichText(item.text) }
            AnimatedVisibility(!item.writing && showCopy, enter = fadeIn(tween(240))) { CopyRow(item) }
        }
    }
}

@Composable
private fun CopyRow(item: ChatItem.Answer) {
    @Suppress("DEPRECATION")
    val clipboard = LocalClipboardManager.current
    var copied by remember { mutableStateOf(false) }
    LaunchedEffect(copied) {
        if (copied) {
            delay(1_600)
            copied = false
        }
    }
    val color = MaterialTheme.colorScheme.onSurfaceVariant
    Pressable(
        onClick = {
            clipboard.setText(AnnotatedString(item.text))
            copied = true
        },
        modifier = Modifier.padding(top = 2.dp).semantics { contentDescription = "コピー" },
    ) {
        Row(
            Modifier.heightIn(min = 44.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            AnimatedContent(copied, label = "copy") { done ->
                Icon(if (done) Glyph.Check else Glyph.Copy, null, Modifier.size(18.dp), tint = color)
            }
            if (item.engine.isNotEmpty()) Text(item.engine, style = MaterialTheme.typography.bodySmall, color = color)
        }
    }
}

@Composable
internal fun ChangedLine(item: ChatItem.Changed, fresh: Boolean = true) {
    val color = if (item.success) MaterialTheme.colorScheme.secondary else MaterialTheme.colorScheme.error
    val size = remember { Animatable(if (fresh) 0.4f else 1f) }
    LaunchedEffect(item.id) { size.animateTo(1f, pop()) }
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Box(
            Modifier
                .graphicsLayer {
                    scaleX = size.value
                    scaleY = size.value
                }
                .size(28.dp)
                .background(color, CircleShape),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                if (item.success) Glyph.Check else Glyph.Cross,
                null,
                Modifier.size(18.dp),
                tint = MaterialTheme.colorScheme.background,
            )
        }
        Text(item.text, style = MaterialTheme.typography.bodyLarge)
    }
}

/** 操作のようす。15目盛りの輪が1手ごとに埋まり、終わると結果だけにたたまれる。 */
@Composable
internal fun RunCard(item: ChatItem.Run, onStop: () -> Unit) {
    var open by rememberSaveable(item.id) { mutableStateOf(false) }
    val expanded = item.running || open
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(28.dp),
        color = MaterialTheme.colorScheme.surfaceContainer,
    ) {
        Column(Modifier.animateContentSize(settle()).padding(20.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                StepRing(item)
                Column(Modifier.weight(1f)) {
                    AnimatedContent(
                        targetState = item.status,
                        transitionSpec = { fadeIn(tween(200, 60)) togetherWith fadeOut(tween(90)) },
                        label = "status",
                    ) { Text(it, style = MaterialTheme.typography.titleMedium) }
                    Text(
                        when {
                            !item.running -> when (item.outcome) {
                                Outcome.DONE -> "${item.steps.size}手で完了"
                                Outcome.HANDED -> "アプリからはスイッチが見えませんでした"
                                else -> "${item.steps.size}手で終了"
                            }
                            item.step == 0 -> "操作中"
                            else -> "操作中 ${item.step}/${AgentLoopManager.MAX_STEPS}"
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            if (expanded && item.steps.isNotEmpty()) StepList(item.steps, item.running)
            if (item.running) {
                Spacer(Modifier.height(16.dp))
                WideButton("停止", MaterialTheme.colorScheme.error, MaterialTheme.colorScheme.onError, onStop)
            } else if (item.steps.isNotEmpty()) {
                Pressable(onClick = { open = !open }, modifier = Modifier.padding(top = 8.dp)) {
                    Row(Modifier.heightIn(min = 44.dp), verticalAlignment = Alignment.CenterVertically) {
                        val turn by animateFloatAsState(if (open) 180f else 0f, settle(), label = "turn")
                        Text(
                            if (open) "手順を閉じる" else "手順を見る",
                            style = MaterialTheme.typography.labelLarge,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Icon(
                            Glyph.Down,
                            null,
                            Modifier.padding(start = 4.dp).size(18.dp).graphicsLayer { rotationZ = turn },
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun StepRing(item: ChatItem.Run) {
    val total = AgentLoopManager.MAX_STEPS
    val filled by animateFloatAsState(
        if (item.outcome == Outcome.DONE || item.outcome == Outcome.HANDED) total.toFloat() else item.step.toFloat(),
        settle(),
        label = "ring",
    )
    val on by animateColorAsState(
        when (item.outcome) {
            Outcome.FAILED -> MaterialTheme.colorScheme.error
            Outcome.STOPPED -> MaterialTheme.colorScheme.onSurfaceVariant
            else -> MaterialTheme.colorScheme.secondary
        },
        label = "ringColor",
    )
    val off = MaterialTheme.colorScheme.outlineVariant
    Box(Modifier.size(60.dp), contentAlignment = Alignment.Center) {
        Canvas(Modifier.fillMaxSize()) {
            val stroke = 3.5.dp.toPx()
            val slot = 360f / total
            val inset = stroke / 2
            repeat(total) { i ->
                val part = (filled - i).coerceIn(0f, 1f)
                fun arc(color: Color, sweep: Float) = drawArc(
                    color, -90f + i * slot + 5f, sweep, false,
                    Offset(inset, inset), Size(size.width - stroke, size.height - stroke),
                    style = Stroke(stroke, cap = StrokeCap.Round),
                )
                arc(off, slot - 10f)
                if (part > 0f) arc(on, (slot - 10f) * part)
            }
        }
        AnimatedContent(
            targetState = item.outcome,
            transitionSpec = { (fadeIn() + scaleIn(pop(), 0.4f)) togetherWith (fadeOut() + scaleOut()) },
            label = "mark",
        ) { outcome ->
            when (outcome) {
                Outcome.NONE -> Drop(Mood.ACTING, 44.dp)
                Outcome.DONE -> Icon(Glyph.Check, null, Modifier.size(26.dp), tint = on)
                Outcome.HANDED -> Icon(Glyph.Press, null, Modifier.size(28.dp), tint = on)
                Outcome.STOPPED -> Icon(Glyph.Stop, null, Modifier.size(24.dp), tint = on)
                Outcome.FAILED -> Icon(Glyph.Cross, null, Modifier.size(26.dp), tint = on)
            }
        }
    }
}

@Composable
private fun StepList(steps: List<String>, running: Boolean) {
    Column(Modifier.padding(top = 14.dp)) {
        steps.forEachIndexed { index, step ->
            Arriving {
                Row(Modifier.padding(vertical = 5.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    val current = running && index == steps.lastIndex
                    val color by animateColorAsState(
                        if (current) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant,
                        label = "step",
                    )
                    Text("${index + 1}", Modifier.widthIn(min = 20.dp), style = MaterialTheme.typography.bodyMedium, color = color)
                    Text(step, Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium, color = color)
                }
            }
        }
    }
}

@Composable
internal fun MissingCard(item: ChatItem.Missing, ready: Boolean, actions: ChatActions) {
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(28.dp),
        color = MaterialTheme.colorScheme.surfaceContainer,
    ) {
        Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(
                if (ready) "準備ができました" else item.need.title,
                style = MaterialTheme.typography.titleMedium,
            )
            if (!ready && item.detail.isNotBlank()) {
                Text(
                    item.detail,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Spacer(Modifier.height(4.dp))
            if (ready) {
                WideButton("続ける", MaterialTheme.colorScheme.primary, MaterialTheme.colorScheme.onPrimary) { actions.onRetry(item) }
            } else {
                WideButton(item.need.button, MaterialTheme.colorScheme.primary, MaterialTheme.colorScheme.onPrimary) {
                    if (item.need == Need.MODEL_FAILED) actions.onRetry(item) else actions.onGrant(item.need)
                }
            }
        }
    }
}

// endregion

// region 入力欄

@Composable
internal fun Composer(
    draft: String,
    onDraftChange: (String) -> Unit,
    ask: Ask,
    onAskChange: (Ask) -> Unit,
    busy: Boolean,
    onSend: () -> Unit,
    onStop: () -> Unit,
    modifier: Modifier = Modifier,
    focus: FocusRequester = remember { FocusRequester() },
) {
    val keyboard = LocalSoftwareKeyboardController.current
    var choosing by rememberSaveable { mutableStateOf(false) }
    Surface(
        modifier = modifier.widthIn(max = 640.dp).fillMaxWidth().padding(horizontal = 12.dp, vertical = 10.dp),
        shape = RoundedCornerShape(30.dp),
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        shadowElevation = 10.dp,
    ) {
        Column(Modifier.animateContentSize(settle()).padding(8.dp)) {
            AnimatedVisibility(
                choosing,
                enter = fadeIn() + expandVertically(settle()),
                exit = fadeOut() + shrinkVertically(settle()),
            ) {
                Column(Modifier.padding(bottom = 4.dp)) {
                    Ask.entries.forEach { option ->
                        AskRow(option, option == ask) {
                            onAskChange(option)
                            choosing = false
                        }
                    }
                }
            }
            // 文字のないところを触っても入力を始められる
            Box(
                Modifier
                    .fillMaxWidth()
                    .clickable(remember { MutableInteractionSource() }, indication = null) {
                        focus.requestFocus()
                        keyboard?.show()
                    }
                    .padding(start = 14.dp, end = 14.dp, top = 10.dp, bottom = 6.dp),
            ) {
                if (draft.isEmpty()) {
                    Text(
                        "何をしますか？",
                        style = MaterialTheme.typography.bodyLarge,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                BasicTextField(
                    value = draft,
                    onValueChange = onDraftChange,
                    modifier = Modifier.focusRequester(focus).fillMaxWidth().semantics { contentDescription = "入力欄" },
                    textStyle = MaterialTheme.typography.bodyLarge.copy(color = MaterialTheme.colorScheme.onSurface),
                    cursorBrush = SolidColor(MaterialTheme.colorScheme.secondary),
                    maxLines = 6,
                )
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Pressable(onClick = { choosing = !choosing }) {
                    Row(
                        Modifier.heightIn(min = 44.dp).padding(horizontal = 14.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        val turn by animateFloatAsState(if (choosing) 0f else 180f, settle(), label = "turn")
                        Text(ask.label, style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        Icon(
                            Glyph.Down,
                            null,
                            Modifier.padding(start = 4.dp).size(16.dp).graphicsLayer { rotationZ = turn },
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
                Spacer(Modifier.weight(1f))
                SendButton(busy, draft.isNotBlank(), onSend, onStop)
            }
        }
    }
}

@Composable
private fun AskRow(option: Ask, selected: Boolean, onClick: () -> Unit) {
    val back by animateColorAsState(
        if (selected) MaterialTheme.colorScheme.primaryContainer else Color.Transparent,
        label = "ask",
    )
    Pressable(onClick, Modifier.fillMaxWidth()) {
        Column(
            Modifier.fillMaxWidth().clip(RoundedCornerShape(22.dp)).background(back).padding(horizontal = 14.dp, vertical = 10.dp),
        ) {
            Text(option.label, style = MaterialTheme.typography.labelLarge)
            Text(
                option.description,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun SendButton(busy: Boolean, ready: Boolean, onSend: () -> Unit, onStop: () -> Unit) {
    val back by animateColorAsState(
        when {
            busy -> MaterialTheme.colorScheme.error
            ready -> MaterialTheme.colorScheme.primary
            else -> MaterialTheme.colorScheme.outlineVariant
        },
        label = "send",
    )
    val corner by animateDpAsState(if (busy) 16.dp else 24.dp, settle(), label = "corner")
    Pressable(
        onClick = { if (busy) onStop() else if (ready) onSend() },
        modifier = Modifier.semantics { contentDescription = if (busy) "停止" else "送信" },
    ) {
        Box(Modifier.size(48.dp).clip(RoundedCornerShape(corner)).background(back), contentAlignment = Alignment.Center) {
            AnimatedContent(
                targetState = busy,
                transitionSpec = { (fadeIn() + scaleIn(pop(), 0.5f)) togetherWith (fadeOut() + scaleOut(targetScale = 0.5f)) },
                label = "sendIcon",
            ) {
                Icon(
                    if (it) Glyph.Stop else Glyph.Up,
                    null,
                    Modifier.size(24.dp),
                    tint = when {
                        it -> MaterialTheme.colorScheme.onError
                        ready -> MaterialTheme.colorScheme.onPrimary
                        else -> MaterialTheme.colorScheme.onSurfaceVariant
                    },
                )
            }
        }
    }
}

// endregion

// region 共通の部品

/** 押している間だけ少し沈む。 */
@Composable
internal fun Pressable(onClick: () -> Unit, modifier: Modifier = Modifier, content: @Composable () -> Unit) {
    val touches = remember { MutableInteractionSource() }
    val pressed by touches.collectIsPressedAsState()
    val scale by animateFloatAsState(if (pressed) 0.955f else 1f, pop(), label = "press")
    Box(
        modifier
            .graphicsLayer {
                scaleX = scale
                scaleY = scale
            }
            .clickable(touches, indication = null, role = Role.Button, onClick = onClick),
    ) { content() }
}

@Composable
internal fun RoundButton(icon: ImageVector, label: String, size: Dp = 48.dp, onClick: () -> Unit) {
    Pressable(onClick, Modifier.semantics { contentDescription = label }) {
        Box(
            Modifier.size(size).background(MaterialTheme.colorScheme.surfaceContainer.copy(alpha = 0.92f), CircleShape),
            contentAlignment = Alignment.Center,
        ) { Icon(icon, null, Modifier.size(22.dp), tint = LocalContentColor.current) }
    }
}

@Composable
internal fun WideButton(text: String, back: Color, front: Color, onClick: () -> Unit) {
    Pressable(onClick, Modifier.fillMaxWidth()) {
        Text(
            text,
            Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(26.dp))
                .background(back)
                .padding(horizontal = 16.dp, vertical = 15.dp),
            style = MaterialTheme.typography.labelLarge,
            color = front,
            textAlign = TextAlign.Center,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

/** 入力欄に隠れない高さ。 */
private val COMPOSER_SPACE = 148.dp

// endregion
