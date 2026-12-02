package local.voicechat.android.chat

import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.horizontalScroll
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.Image
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.text.BasicTextField
import android.graphics.BitmapFactory
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import android.content.res.Configuration
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.delay
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.BlurredEdgeTreatment
import androidx.compose.ui.draw.blur
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.onLongClick
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import local.voicechat.android.R
import local.voicechat.android.speech.VoiceJobStatus
import java.time.Month
import java.time.MonthDay
import kotlin.math.PI
import kotlin.math.sin

@Composable
private fun GameIcon(symbol: String, description: String, enabled: Boolean = true, action: () -> Unit) {
    val landscape = LocalConfiguration.current.orientation == Configuration.ORIENTATION_LANDSCAPE
    GameControl(symbol, description, enabled, Modifier.size(if (landscape) 28.dp else 40.dp), action)
}

@Composable
private fun GameControl(symbol: String, description: String, enabled: Boolean = true,
    modifier: Modifier = Modifier, action: () -> Unit) {
    GameControl(description, enabled, modifier, action) { Text(symbol, fontSize = 20.sp) }
}

@Composable
private fun GameControl(description: String, enabled: Boolean, modifier: Modifier, action: () -> Unit,
    content: @Composable () -> Unit) {
    CompositionLocalProvider(LocalMinimumInteractiveComponentSize provides Dp.Unspecified) {
        FilledTonalIconButton(onClick = action, enabled = enabled, shape = MaterialTheme.shapes.small,
            modifier = modifier.semantics { contentDescription = description }, content = content)
    }
}

@Composable
private fun FullscreenControl(modifier: Modifier, onFullscreen: () -> Unit) {
    Surface(color = MaterialTheme.colorScheme.secondaryContainer, shape = MaterialTheme.shapes.small,
        modifier = modifier.semantics { contentDescription = "切换全屏" }
            .clickable(onClick = onFullscreen)) {
        Box(contentAlignment = Alignment.Center) { Text("⛶", color = MaterialTheme.colorScheme.onSecondaryContainer, fontSize = 20.sp) }
    }
}

@Composable
private fun StopGenerationControl(modifier: Modifier, action: () -> Unit) {
    GameControl("停止生成", true, modifier, action) {
        Box(Modifier.size(13.dp).background(LocalContentColor.current))
    }
}

@Composable
fun GameChatScreen(model: ChatViewModel, onSettings: () -> Unit, onFullscreen: () -> Unit, onExit: () -> Unit) {
    val state by model.state.collectAsState()
    val failedTurn = state.messages.lastOrNull()?.takeIf { it.role == "user" && it.delivery in setOf(Delivery.FAILED, Delivery.CANCELLED) }
    val canRetry = state.draft.isBlank() && failedTurn != null
    val sendAction = { if (canRetry) model.retry(failedTurn!!.id) else model.send() }
    val landscape = LocalConfiguration.current.orientation == Configuration.ORIENTATION_LANDSCAPE
    val context = LocalContext.current
    var uiVisible by rememberSaveable { mutableStateOf(true) }
    val focus = LocalFocusManager.current
    val keyboard = LocalSoftwareKeyboardController.current
    val hideUi = {
        focus.clearFocus()
        keyboard?.hide()
        uiVisible = false
    }
    var background by remember { mutableStateOf<ImageBitmap?>(null) }
    var portrait by remember { mutableStateOf<ImageBitmap?>(null) }
    val latestReply = state.messages.lastOrNull { it.role == "assistant" }
    val mood = SceneArt.expression(context, state.characterId)
    var portraitCharacter by remember { mutableStateOf("") }
    var displayedReply by remember { mutableStateOf<Long?>(null) }
    var lastPortraitChange by remember { mutableStateOf(0L) }
    LaunchedEffect(state.characterId, mood, latestReply?.id, state.backgroundRevision, state.portraitEnabled, state.appearanceDay) {
        if (!state.portraitEnabled) { portrait = null; return@LaunchedEffect }
        if (portraitCharacter != state.characterId) { portrait = null; lastPortraitChange = 0 }
        if (displayedReply != latestReply?.id && lastPortraitChange > 0)
            delay((2500 - (android.os.SystemClock.elapsedRealtime() - lastPortraitChange)).coerceAtLeast(0))
        portrait = withContext(Dispatchers.IO) { SceneArt.portrait(context, state.characterId, mood, state.appearanceDay) }
        portraitCharacter = state.characterId
        displayedReply = latestReply?.id
        lastPortraitChange = android.os.SystemClock.elapsedRealtime()
    }
    LaunchedEffect(state.backgroundRevision) {
        background = withContext(Dispatchers.IO) {
            val custom = context.getSharedPreferences("scene-art", 0).getBoolean("custom", false)
            if (custom) BitmapFactory.decodeFile(SceneBackground.file(context).absolutePath)?.asImageBitmap()
            else SceneArt.background(context, model.sceneSession)
                ?: BitmapFactory.decodeFile(SceneBackground.file(context).absolutePath)?.asImageBitmap()
        }
    }
    var history by rememberSaveable { mutableStateOf(false) }
    var storyPanel by rememberSaveable { mutableStateOf("") }
    val keyboardOpen = WindowInsets.ime.getBottom(LocalDensity.current) > 0
    val letterPopup = state.letter?.let { it.day == state.appearanceDay && !it.opened } == true &&
        uiVisible && !history && storyPanel.isEmpty() && !state.busy && !keyboardOpen
    val closePopup = { model.acknowledgeLetter() }
    LaunchedEffect(state.characterId, state.model) {
        while (true) {
            model.requestLetter()
            delay(30_000)
        }
    }
    LaunchedEffect(storyPanel, history, uiVisible, keyboardOpen, state.letterAutoplay, state.letterAudio?.status) {
        model.finishLetterAutoplay(uiVisible && !history && storyPanel.isEmpty() && !keyboardOpen)
    }
    val openHistory = { focus.clearFocus(); keyboard?.hide(); history = true }
    val openLetter = {
        focus.clearFocus()
        keyboard?.hide()
        storyPanel = "letter"
        model.requestLetter()
    }
    BackHandler(history) { history = false }
    BackHandler(storyPanel.isNotEmpty()) { storyPanel = "" }
    BackHandler(letterPopup, onBack = closePopup)
    BackHandler(!uiVisible) { uiVisible = true }
    Box(Modifier.fillMaxSize().background(Brush.verticalGradient(listOf(Color(0xFFF0E3D3), Color(0xFFFFF9ED))))) {
        background?.let { Image(it, contentDescription = null, modifier = Modifier.fillMaxSize(), contentScale = ContentScale.Crop, alignment = Alignment.Center) }
        BoxWithConstraints(Modifier.fillMaxSize().clipToBounds()) {
            if (state.portraitEnabled) portrait?.let {
                val height = maxHeight * if (landscape) 1.22f else 1.20f
                val width = height * (it.width.toFloat() / it.height)
                Image(it, contentDescription = "角色立绘", contentScale = ContentScale.Fit,
                    modifier = Modifier.align(Alignment.BottomCenter).wrapContentSize(Alignment.BottomCenter, unbounded = true).requiredSize(width, height)
                        .offset(y = maxHeight * if (landscape) .14f else .19f).testTag("character-portrait"))
            }
        }
        if (uiVisible && !history && storyPanel.isEmpty() && !letterPopup) {
            val hide by rememberUpdatedState(hideUi)
            Box(Modifier.matchParentSize().testTag("scene-blank-area")
                .semantics { onLongClick(label = "隐藏界面") { hide(); true } }
                .pointerInput(Unit) { detectTapGestures(onLongPress = { hide() }) })
        }
        if (uiVisible && !history && storyPanel.isEmpty()) Box(Modifier.fillMaxSize().safeDrawingPadding().imePadding()) {
        Row(Modifier.align(Alignment.TopEnd).padding(if (landscape) 10.dp else 16.dp).pointerInput(Unit) {},
            horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
            val buttonSize = Modifier.size(if (landscape) 28.dp else 40.dp)
            Box(buttonSize) {
                GameControl("今日来信", true, Modifier.matchParentSize(), openLetter) {
                    Icon(painterResource(R.drawable.ic_daily_letter), null, Modifier.size(21.dp))
                }
                if (state.letter?.opened == false) Badge(Modifier.align(Alignment.TopEnd).offset(x = (-3).dp, y = 3.dp))
            }
            Box(buttonSize) {
                GameControl("关系手账", true, Modifier.matchParentSize(), { focus.clearFocus(); keyboard?.hide(); storyPanel = "bond" }) {
                    Icon(painterResource(R.drawable.ic_bond_journal), null, Modifier.size(21.dp))
                }
            }
        }
        // Treat the entire control area as foreground, including the gaps between controls.
        Column(Modifier.align(Alignment.BottomCenter).padding(if (landscape) 10.dp else 16.dp).pointerInput(Unit) {},
            verticalArrangement = Arrangement.spacedBy(if (landscape) 4.dp else 8.dp)) {
            if (state.letterTalk != null || state.relationshipTalk) {
                AssistChip(onClick = model::endStoryTalk, label = {
                    Text(if (state.relationshipTalk) "关系话题 ×" else "今日来信 · ${state.letter?.title.orEmpty()} ×")
                })
            }
            Row(modifier = if (landscape) Modifier.height(IntrinsicSize.Min) else Modifier,
                verticalAlignment = Alignment.Bottom, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Surface(color = Color(0xFFFDF5E8).copy(alpha = 1 - state.dialogueTransparency / 100f), shape = MaterialTheme.shapes.large,
                    modifier = Modifier.weight(1f).then(if (landscape) Modifier.fillMaxHeight() else Modifier).testTag("dialogue-panel")) {
                    Column(Modifier.padding(if (landscape) 9.dp else 12.dp).heightIn(max = if (landscape) 105.dp else 220.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(if (landscape) 3.dp else 6.dp)) {
                        val pending = state.pendingVoiceReply
                        val live = state.busy && state.outgoingVoicePrompt == null && state.partialJa.isNotBlank()
                        val waitingPrompt = if (live || letterPopup) null else state.outgoingVoicePrompt ?: pending?.prompt
                        Text(if (waitingPrompt.isNullOrBlank()) state.name else "你", color = MaterialTheme.colorScheme.primary,
                            fontSize = if (landscape) 12.sp else 14.sp, lineHeight = if (landscape) 16.sp else 20.sp)
                        val intro = state.letter?.takeIf { letterPopup || it.day == state.letterIntro }
                        if (waitingPrompt != null) {
                            if (waitingPrompt.isNotBlank()) Text(waitingPrompt, fontSize = if (landscape) 14.sp else 17.sp,
                                lineHeight = if (landscape) 19.sp else 25.sp, maxLines = if (landscape) 2 else 3,
                                overflow = TextOverflow.Ellipsis)
                            val undelivered = !state.busy && pending != null && pending.id == state.voiceRetryId
                            Text(if (undelivered) "回复未送达" else "等待回复…", color = Color(0xFF897568),
                                fontSize = if (landscape) 11.sp else 13.sp, lineHeight = if (landscape) 16.sp else 20.sp)
                        } else {
                            val ja = if (live) state.partialJa else intro?.ja ?: latestReply?.text
                                ?: if (state.busy || state.voiceBusy) "" else "配置API并导入角色设定后，就可以开始聊天。"
                            val zh = if (live) state.partialZh else intro?.zh ?: latestReply?.translation.orEmpty()
                            Text(ja, fontSize = if (landscape) 14.sp else 17.sp, lineHeight = if (landscape) 19.sp else 25.sp)
                            if (zh.isNotBlank()) Text(zh, color = Color(0xFF897568), fontSize = if (landscape) 11.sp else 13.sp, lineHeight = if (landscape) 16.sp else 20.sp)
                        }
                    }
                }
                if (landscape) Column(Modifier.width(98.dp).fillMaxHeight(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Row(Modifier.weight(1f).fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        GameControl("≡", "历史记录", modifier = Modifier.weight(1f).fillMaxHeight(), action = openHistory)
                        GameControl("⚙", "设置", !state.busy, Modifier.weight(1f).fillMaxHeight(), onSettings)
                    }
                    Row(Modifier.weight(1f).fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        if (state.busy || state.voiceBusy) StopGenerationControl(Modifier.weight(1f).fillMaxHeight(), model::cancel)
                        else FullscreenControl(Modifier.weight(1f).fillMaxHeight(), onFullscreen)
                        GameControl("×", "退出", modifier = Modifier.weight(1f).fillMaxHeight(), action = onExit)
                    }
                } else Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        GameIcon("≡", "历史记录", action = openHistory)
                        GameIcon("⚙", "设置", !state.busy, onSettings)
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        if (state.busy || state.voiceBusy) StopGenerationControl(Modifier.size(40.dp), model::cancel)
                        else FullscreenControl(Modifier.size(40.dp), onFullscreen)
                        GameIcon("×", "退出", action = onExit)
                    }
                }
            }
            Row(modifier = if (landscape) Modifier.height(IntrinsicSize.Min) else Modifier,
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(if (landscape) 12.dp else 8.dp)) {
                if (landscape) Surface(modifier = Modifier.weight(1f).fillMaxHeight().testTag("chat-input"), color = Color(0xFFFFFAF1).copy(alpha = 1 - state.inputTransparency / 100f),
                    shape = MaterialTheme.shapes.medium, border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline)) {
                    BasicTextField(value = state.draft, onValueChange = model::edit, singleLine = true,
                        textStyle = LocalTextStyle.current.copy(fontSize = 12.sp, lineHeight = 16.sp, color = Color(0xFF513E2E)),
                        modifier = Modifier.heightIn(min = 32.dp).padding(horizontal = 10.dp, vertical = 7.dp),
                        decorationBox = { field -> Box { if (state.draft.isEmpty()) Text("输入中文…", fontSize = 12.sp, lineHeight = 16.sp, color = Color(0xFF897568)); field() } })
                } else {
                OutlinedTextField(value = state.draft, onValueChange = model::edit, modifier = Modifier.weight(1f),
                    textStyle = LocalTextStyle.current.copy(fontSize = if (landscape) 12.sp else 15.sp),
                    maxLines = if (landscape) 1 else 3, placeholder = { Text("输入中文…", fontSize = if (landscape) 12.sp else 15.sp) }, shape = MaterialTheme.shapes.medium,
                    colors = OutlinedTextFieldDefaults.colors(unfocusedContainerColor = Color(0xFFFFFAF1).copy(alpha = 1 - state.inputTransparency / 100f), focusedContainerColor = Color(0xFFFFFAF1).copy(alpha = 1 - state.inputTransparency / 100f)))
                }
                if (landscape) GameControl(if (canRetry) "↻" else "▷", if (canRetry) "重试回复" else "发送", !state.busy && (canRetry || state.draft.isNotBlank()), Modifier.width(98.dp).fillMaxHeight(), sendAction)
                else GameIcon(if (canRetry) "↻" else "▷", if (canRetry) "重试回复" else "发送", !state.busy && (canRetry || state.draft.isNotBlank()), sendAction)
            }
            if (state.status.isNotBlank()) Text(state.status, fontSize = if (landscape) 10.sp else 11.sp, lineHeight = if (landscape) 14.sp else 16.sp, color = Color(0xFF665348))
            if (!state.busy && state.voiceRetryId != null) TextButton(onClick = model::retryVoiceReply) { Text("重试语音") }
        }
        }
        if (!uiVisible) Box(Modifier.fillMaxSize().testTag("show-ui-overlay")
            .semantics { contentDescription = "点击屏幕恢复界面" }
            .clickable(interactionSource = remember { MutableInteractionSource() }, indication = null) { uiVisible = true })
        if (history && uiVisible) {
            val scroll = rememberLazyListState()
            LaunchedEffect(state.messages.size) { if (state.messages.isNotEmpty()) scroll.scrollToItem(state.messages.lastIndex) }
            Column(Modifier.fillMaxSize().background(Color(0xFFFFFAF1).copy(alpha = 1 - state.historyTransparency / 100f)).testTag("history-overlay").safeDrawingPadding().padding(20.dp)) {
                Text("对话记录", style = MaterialTheme.typography.headlineSmall)
                Spacer(Modifier.height(16.dp))
                LazyColumn(state = scroll, modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(24.dp)) {
                    items(state.messages, key = { it.id }) { row ->
                        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                            if (row.role == "assistant") GameIcon("▷", "播放这条语音") { model.speak(row.id) }
                            else Spacer(Modifier.width(48.dp))
                            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                Text(if (row.role == "user") "你" else state.name, color = MaterialTheme.colorScheme.primary)
                                Text(row.text, fontSize = 19.sp)
                                if (row.translation.isNotBlank()) Text(row.translation, color = Color(0xFF897568))
                                if (row.role == "user" && row.delivery == Delivery.PENDING) Text("正在回复…", style = MaterialTheme.typography.bodySmall)
                                if (row.role == "user" && row.delivery in setOf(Delivery.FAILED, Delivery.CANCELLED)) {
                                    Text(row.deliveryError, style = MaterialTheme.typography.bodySmall)
                                    TextButton(enabled = !state.busy, onClick = { model.retry(row.id) }) { Text("重试回复") }
                                }
                            }
                        }
                    }
                }
                if (state.playbackStatus.isNotBlank()) Text(state.playbackStatus, style = MaterialTheme.typography.bodySmall)
                Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.CenterEnd) { GameIcon("‹", "返回对话") { history = false } }
            }
        }
        if (storyPanel.isNotEmpty() && uiVisible) {
            StoryPanel(state, storyPanel, model, close = { storyPanel = "" })
        }
        if (letterPopup) DailyLetterPopup(closePopup)
    }
}

@Composable
private fun DailyLetterPopup(close: () -> Unit) {
    val flight = remember { Animatable(1f) }
    LaunchedEffect(Unit) {
        flight.animateTo(0f, tween(1050, easing = CubicBezierEasing(0.22f, 0.7f, 0.3f, 1f)))
    }
    BoxWithConstraints(Modifier.fillMaxSize().clipToBounds().testTag("daily-letter-popup")
        .clickable(interactionSource = remember { MutableInteractionSource() }, indication = null,
            onClickLabel = "收下来信", onClick = close),
        contentAlignment = Alignment.Center) {
        val envelopeWidth = minOf(maxWidth * 0.62f, maxHeight * 0.88f, 280.dp)
        val travel = (maxWidth + envelopeWidth) / 2 + 24.dp
        val envelope = painterResource(R.drawable.daily_letter_watercolor)
        Box(Modifier.width(envelopeWidth).aspectRatio(1.5f).graphicsLayer {
            val remaining = flight.value
            val drift = sin((1f - remaining) * 2f * PI).toFloat() * remaining
            translationX = -travel.toPx() * remaining
            translationY = (-48.dp).toPx() * remaining + 28.dp.toPx() * drift
            rotationZ = -13f * remaining + 12f * drift
        }) {
            Image(envelope, contentDescription = null, alpha = 0.34f,
                colorFilter = ColorFilter.tint(Color(0xFF38291E)),
                modifier = Modifier.matchParentSize().offset(x = 2.dp, y = 7.dp)
                    .blur(8.dp, edgeTreatment = BlurredEdgeTreatment.Unbounded))
            Image(envelope, contentDescription = "今日来信", modifier = Modifier.matchParentSize())
        }
    }
}

@Composable
private fun StoryPanel(state: ChatState, panel: String, model: ChatViewModel, close: () -> Unit) {
    Column(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.surface).safeDrawingPadding().padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text(if (panel == "letter") "今日来信" else "关系手账", Modifier.weight(1f), style = MaterialTheme.typography.titleLarge)
            GameIcon("‹", "返回对话", action = close)
        }
        Column(Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(10.dp)) {
            if (panel == "letter") {
                val letter = state.letter
                if (letter != null) {
                    Text("${letter.day} · ${state.name}" + if (letter.episode > 1) " · 续篇 ${letter.episode}/3" else "",
                        style = MaterialTheme.typography.bodySmall)
                    if (letter.title != letter.zh) Text(letter.title, style = MaterialTheme.typography.titleMedium)
                    Text(letter.ja)
                    Text(letter.zh, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    val audio = state.letterAudio
                    val waiting = audio?.status in setOf(VoiceJobStatus.QUEUED, VoiceJobStatus.RUNNING)
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                        if (audio?.status == VoiceJobStatus.READY) OutlinedButton(onClick = { model.playLetter() }) { Text("播放来信") }
                        else if (waiting) Text("语音生成中", style = MaterialTheme.typography.bodySmall)
                        Button(enabled = !state.busy, onClick = { model.talkAboutLetter(); close() }) { Text("聊这件事") }
                    }
                    if (audio?.status in setOf(VoiceJobStatus.FAILED, VoiceJobStatus.CANCELLED)) {
                        Text("语音未完成，可在设置的「语音文件」中继续。", style = MaterialTheme.typography.bodySmall)
                    }
                    if (state.status.contains("声音包") || state.status.contains("来信语音")) {
                        Text(state.status, style = MaterialTheme.typography.bodySmall)
                    }
                } else if (state.letterLoading) {
                    Text("正在写今天的来信…")
                } else {
                    Text(state.letterError.ifBlank { "今天的来信还没生成。" })
                    OutlinedButton(onClick = { model.requestLetter(retry = true) }) { Text("生成今日来信") }
                }
            } else {
                val bond = state.bond
                Text("${state.name} · ${bond.stage.label}", style = MaterialTheme.typography.titleMedium)
                Text("好感度 ${bond.score} / 1000")
                LinearProgressIndicator(progress = { bond.score / 1000f }, modifier = Modifier.fillMaxWidth())
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("允许关系成长", Modifier.weight(1f))
                    Switch(bond.growth, model::relationshipGrowth, enabled = !state.busy)
                }
                val next = bond.candidate
                if (next != null) {
                    if (bond.deferred) {
                        TextButton(enabled = !state.busy, onClick = { model.deferRelationship(false) }) { Text("重新考虑关系话题") }
                    } else {
                        Text(if (next == BondStage.PARTNER) "可以聊聊彼此的心意。" else "可以聊聊你们现在的相处方式。")
                        OutlinedButton(enabled = !state.busy, onClick = { model.talkAboutRelationship(); close() }) { Text("聊聊关系") }
                        if (bond.discussed) {
                            Button(enabled = !state.busy, onClick = { model.acceptRelationship(next) }) {
                                Text(if (next == BondStage.PARTNER) "确认成为恋人" else "确认进入${next.label}阶段")
                            }
                        }
                        TextButton(enabled = !state.busy, onClick = { model.deferRelationship(true) }) {
                            Text(if (next == BondStage.PARTNER) "继续做朋友" else "以后再聊")
                        }
                    }
                }
                if (bond.memories.isNotEmpty()) {
                    Text("共同经历", style = MaterialTheme.typography.titleMedium)
                    for (memory in bond.memories) {
                        Text("${memory.day} · ${memory.title}", style = MaterialTheme.typography.bodySmall)
                    }
                }
            }
        }
    }
}

@Composable
fun ChatSettingsScreen(model: ChatViewModel, onBack: () -> Unit, onVoice: () -> Unit, fullscreen: Boolean, onFullscreen: () -> Unit,
    onFiles: () -> Unit = {}) {
    val state by model.state.collectAsState()
    LaunchedEffect(Unit) { model.refreshResources() }
    var settingsPage by rememberSaveable { mutableStateOf(0) }
    val settingsContext = LocalContext.current
    var outfits by remember(state.characterId) { mutableStateOf(emptyList<Pair<String, String>>()) }
    var expressions by remember(state.characterId) { mutableStateOf(emptyList<Pair<String, String>>()) }
    LaunchedEffect(state.characterId) {
        val available = withContext(Dispatchers.IO) {
            SceneArt.outfits(settingsContext, state.characterId) to SceneArt.expressions(settingsContext, state.characterId)
        }
        outfits = available.first
        expressions = available.second
    }
    var selectedOutfit by remember(state.characterId) { mutableStateOf(SceneArt.outfit(settingsContext, state.characterId)) }
    var selectedExpression by remember(state.characterId) { mutableStateOf(SceneArt.manualExpression(settingsContext, state.characterId)) }
    var showRules by rememberSaveable { mutableStateOf(false) }
    var config by remember { mutableStateOf(model.config()) }
    var modelsMenu by remember { mutableStateOf(false) }
    var notes by remember { mutableStateOf(model.notes()) }
    LaunchedEffect(state.dataRevision, state.notesText) { notes = model.notes() }
    var reset by remember { mutableStateOf(false) }
    var renamingVoice by rememberSaveable { mutableStateOf("") }
    var voiceName by rememberSaveable { mutableStateOf("") }
    if (renamingVoice.isNotEmpty()) AlertDialog(onDismissRequest = { if (!state.busy) renamingVoice = "" },
        title = { Text("声音名称") },
        text = { OutlinedTextField(value = voiceName, onValueChange = { voiceName = it.take(80) }, label = { Text("输入方便辨认的名称") }, singleLine = true) },
        confirmButton = { TextButton(enabled = !state.busy && voiceName.isNotBlank(), onClick = { model.renameVoice(renamingVoice, voiceName); renamingVoice = "" }) { Text("保存") } },
        dismissButton = { TextButton(enabled = !state.busy, onClick = { renamingVoice = "" }) { Text("取消") } })
    val importer = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri -> uri?.let(model::importCharacter) }
    val backgroundPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri -> uri?.let(model::importBackground) }
    val backupExporter = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/zip")) { uri -> uri?.let { model.exportBackup(it) } }
    val previousExporter = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/zip")) { uri -> uri?.let { model.exportBackup(it, previous = true) } }
    val backupImporter = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri -> uri?.let(model::prepareRestore) }
    BackHandler(state.busy) { }
    state.backupPreview?.let { preview ->
        AlertDialog(onDismissRequest = { if (!state.busy) model.cancelRestore() }, title = { Text("恢复当前角色的聊天？") },
            text = { Text("$preview\n将替换当前角色的聊天、自动记忆和备注，其他角色不变。旧录音会保留在语音文件页；恢复前会自动保存一份备份。") },
            confirmButton = { TextButton(enabled = !state.busy && !state.voiceBusy, onClick = model::restoreBackup) { Text("确认恢复") } },
            dismissButton = { TextButton(enabled = !state.busy, onClick = model::cancelRestore) { Text("取消") } })
    }
    Column(Modifier.fillMaxSize().safeDrawingPadding().imePadding().padding(20.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            TextButton(enabled = !state.busy, onClick = onBack) { Text("‹ 返回") }
            Text("设置", style = MaterialTheme.typography.headlineSmall)
        }
        val pages = listOf("API", "角色", "语音", "显示", "数据")
        Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            pages.forEachIndexed { index, label -> FilterChip(selected = settingsPage == index, onClick = { settingsPage = index }, label = { Text(label) }) }
        }
        key(settingsPage) {
        Column(Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState()).testTag("settings-page"), verticalArrangement = Arrangement.spacedBy(14.dp)) {
        when (settingsPage) {
            0 -> {
        Text("聊天API", style = MaterialTheme.typography.titleMedium)
        for (row in ApiProvider.entries.chunked(2)) Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            for (provider in row) FilterChip(selected = config.provider == provider, onClick = { config = model.config(provider); modelsMenu = false }, label = { Text(provider.label) })
        }
        if (config.provider == ApiProvider.CHATGPT) {
            Text(if (state.subscriptionEmail.isBlank()) "未登录ChatGPT订阅账号" else "已登录：${state.subscriptionEmail}")
            Text("通过官方浏览器登录并授权订阅额度；与电脑版独立登录，不需要API Key。")
            if (state.loginBusy) OutlinedButton(onClick = model::cancelSignIn) { Text("取消登录") }
            else Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick = model::signIn) { Text(if (state.subscriptionEmail.isBlank()) "登录ChatGPT" else "重新登录") }
                if (state.subscriptionEmail.isNotBlank()) TextButton(enabled = !state.busy, onClick = model::signOut) { Text("退出ChatGPT登录") }
            }
        } else {
            OutlinedTextField(value = config.baseUrl, onValueChange = { config = config.copy(baseUrl = it) }, label = { Text("Base URL / API Host") }, modifier = Modifier.fillMaxWidth(), singleLine = true)
            OutlinedTextField(value = config.key, onValueChange = { config = config.copy(key = it) }, label = { Text("API Key") }, visualTransformation = PasswordVisualTransformation(), modifier = Modifier.fillMaxWidth(), singleLine = true)
        }
        OutlinedTextField(value = config.model, onValueChange = { config = config.copy(model = it, effort = "auto", supportedEfforts = model.capabilities(config.provider, it)) }, label = { Text("模型ID（可手动填写）") }, modifier = Modifier.fillMaxWidth(), singleLine = true)
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            OutlinedButton(enabled = !state.loadingModels, onClick = { model.fetchModels(config); modelsMenu = true }) { Text(if (state.loadingModels) "读取中…" else "读取模型列表") }
            Box {
                TextButton(onClick = { modelsMenu = true }) { Text("选择模型") }
                DropdownMenu(expanded = modelsMenu && !state.loadingModels && state.models.isNotEmpty() && state.catalogProvider == config.provider, onDismissRequest = { modelsMenu = false }, modifier = Modifier.heightIn(max = 280.dp)) {
                    for (id in state.models) DropdownMenuItem(text = { Text(id) }, onClick = { config = config.copy(model = id, effort = "auto", supportedEfforts = model.capabilities(config.provider, id)); modelsMenu = false })
                }
            }
        }
        Text("推理强度")
        val labels = mapOf("auto" to "自动", "none" to "关闭思考", "enabled" to "开启思考", "low" to "低", "medium" to "中", "high" to "高", "xhigh" to "极高", "max" to "最高")
        for (row in config.efforts().chunked(3)) Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            for (effort in row) FilterChip(selected = config.effort == effort, onClick = { config = config.copy(effort = effort) }, label = { Text(labels[effort] ?: effort) })
        }
        Button(onClick = { model.saveConfig(config) }) { Text("保存API设置") }
            }
            1 -> {
        Text("角色与记忆", style = MaterialTheme.typography.titleMedium)
        Text("${state.name} · ${state.stage}")
        BirthdaySettings(state.birthday, !state.busy, model::saveBirthday)
        for (character in state.characters) {
            FilterChip(selected = character.id == state.characterId,
                enabled = !state.busy, onClick = { model.selectCharacter(character.id) }, label = { Text(character.name) })
            Text("${character.stage} · ${character.bytes / 1024}KB · ${character.version}", style = MaterialTheme.typography.bodySmall)
        }
        OutlinedButton(enabled = !state.voiceBusy && !state.busy, onClick = { importer.launch(arrayOf("application/zip", "application/octet-stream")) }) { Text("导入角色设定包") }
        OutlinedTextField(value = notes, onValueChange = { notes = it }, label = { Text("本地备注") }, modifier = Modifier.fillMaxWidth(), maxLines = 5)
        TextButton(enabled = !state.busy, onClick = { model.saveNotes(notes) }) { Text("保存备注") }
        OutlinedButton(enabled = !state.busy, onClick = { reset = !reset }) { Text("清除自动记忆") }
        if (reset) {
            Text("聊天记录会保留，旧轮次不再自动用于后续回复。")
            TextButton(enabled = !state.busy, onClick = { model.resetMemory(); reset = false }) { Text("确认清除自动记忆") }
        }
            }
            2 -> {
        Text("角色声音", style = MaterialTheme.typography.titleMedium)
        Text("选择声音后绑定当前角色；切换角色时自动读取其绑定。")
        if (state.resourcesLoading) Text("正在读取角色与声音…")
        else if (state.voiceId.isBlank()) Text("当前角色尚未选择声音，可在语音测试页导入声音包。")
        for (voice in state.voices) {
            FilterChip(selected = voice.id == state.voiceId, enabled = !state.busy,
                onClick = { model.selectVoice(voice.id) }, label = { Text(voice.name) })
            Text("${voice.format} · ${voice.bytes / (1024 * 1024)}MB · ${voice.id.take(8)}", style = MaterialTheme.typography.bodySmall)
            TextButton(enabled = !state.busy, onClick = { renamingVoice = voice.id; voiceName = voice.name }) { Text("修改声音名称") }
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("回复后自动朗读", modifier = Modifier.weight(1f))
            Switch(checked = state.autoSpeak, onCheckedChange = { model.options(it, state.steps) })
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            for (steps in listOf(8, 40)) FilterChip(selected = state.steps == steps,
                onClick = { model.options(state.autoSpeak, steps) }, label = { Text(if (steps == 8) "快速8步" else "标准40步") })
        }
        Text("采样步数影响合成速度和音质。标准为40步，快速8步可缩短等待，音质可能降低。")
        OutlinedButton(enabled = !state.busy, onClick = onFiles) { Text("语音文件 · 播放与删除") }
        OutlinedButton(enabled = !state.busy, onClick = onVoice) { Text("语音测试与模型导入") }
            }
            3 -> {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("显示角色立绘", modifier = Modifier.weight(1f))
            Switch(checked = state.portraitEnabled, onCheckedChange = model::portraitEnabled, modifier = Modifier.testTag("portrait-toggle"))
        }
        Text("面板背景透明度", style = MaterialTheme.typography.titleMedium)
        Text("0% 完全不透明 · 100% 完全透明；文字和按钮不受影响。", style = MaterialTheme.typography.bodySmall)
        TransparencyControl("对话框", "dialogue", state.dialogueTransparency) { model.transparency("dialogue", it) }
        TransparencyControl("输入框", "input", state.inputTransparency) { model.transparency("input", it) }
        TransparencyControl("聊天记录", "history", state.historyTransparency) { model.transparency("history", it) }
        if (outfits.isNotEmpty()) {
            Text("立绘服装", style = MaterialTheme.typography.titleMedium)
            AppearancePicker("服装", outfits, selectedOutfit) { model.selectOutfit(it); selectedOutfit = it }
            AppearancePicker("表情", expressions, selectedExpression) { model.selectExpression(it); selectedExpression = it }
            Text("自动服装随场景和季节选择。同类有多套时跨天轮换；手动选择后固定。")
        }
        TextButton(onClick = { showRules = !showRules }) { Text(if (showRules) "收起换装与表情规则" else "查看换装与表情规则") }
        if (showRules) Text("服装只随明确的当前场景变化；回忆、假设和随口提及不触发。学校用校服，寒冷户外用外套，准备睡觉用睡衣，游泳用泳装，祭典用浴衣，明确在店里工作时用店员制服。\n特殊服装仅手动选择；旋转保留，重启或切换角色恢复普通装。外观不改变剧情和关系阶段。\n自动表情按她自己本句的主要情绪，在完整回复后更新，至少保持约2.5秒；不随每个字跳变。鼓腮永久排除；亲吻等特殊表情保留手动选择。")
        OutlinedButton(onClick = onFullscreen) { Text(if (fullscreen) "退出全屏" else "进入全屏") }
        OutlinedButton(onClick = { backgroundPicker.launch(arrayOf("image/*")) }) { Text("选择背景图片") }
        TextButton(onClick = model::clearBackground) { Text("恢复默认背景") }
            }
            else -> {
        Text("聊天备份", style = MaterialTheme.typography.titleMedium)
        Text("包含当前角色的聊天、自动记忆和备注。恢复需要相同角色与阶段；来信、关系手账、角色包、API配置、声音模型、背景和语音文件另存在本机。")
        OutlinedButton(enabled = !state.busy, onClick = { backupExporter.launch("voicechat-chat-backup.zip") }) { Text("导出聊天备份") }
        OutlinedButton(enabled = !state.busy && !state.voiceBusy, onClick = { backupImporter.launch(arrayOf("application/zip", "application/octet-stream")) }) { Text("导入聊天备份") }
        if (state.hasRestorePoint) TextButton(enabled = !state.busy, onClick = { previousExporter.launch("voicechat-before-restore.zip") }) { Text("导出恢复前备份") }
            }
        }
        Text(state.status, color = MaterialTheme.colorScheme.primary)
        Spacer(Modifier.height(20.dp))
        }
        }
    }
}

@Composable
private fun BirthdaySettings(saved: String, enabled: Boolean, save: (MonthDay?) -> Unit) {
    val current = remember(saved) { runCatching { MonthDay.parse("--$saved") }.getOrNull() }
    var month by rememberSaveable(saved) { mutableStateOf(current?.monthValue ?: 0) }
    var day by rememberSaveable(saved) { mutableStateOf(current?.dayOfMonth ?: 0) }
    Text("生日来信", style = MaterialTheme.typography.titleMedium)
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        BirthdayNumber(if (month == 0) "选择月份" else "${month}月", 12, enabled, "月") {
            month = it
            if (day > Month.of(it).maxLength()) day = 0
        }
        BirthdayNumber(if (day == 0) "选择日期" else "${day}日",
            if (month > 0) Month.of(month).maxLength() else 0, enabled && month > 0, "日") { day = it }
    }
    val selected = if (month > 0 && day > 0) MonthDay.of(month, day) else null
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
        Button(enabled = enabled && selected != null && selected != current,
            onClick = { save(selected) }) { Text("保存生日") }
        if (current != null) TextButton(enabled = enabled, onClick = { save(null) }) { Text("清除生日") }
    }
    Text(if (current == null) "尚未设置生日" else "已保存：${current.monthValue}月${current.dayOfMonth}日",
        style = MaterialTheme.typography.bodySmall, modifier = Modifier.testTag("saved-birthday"))
}

@Composable
private fun BirthdayNumber(label: String, count: Int, enabled: Boolean, suffix: String, select: (Int) -> Unit) {
    var expanded by remember { mutableStateOf(false) }
    Box {
        OutlinedButton(enabled = enabled, onClick = { expanded = true }) { Text(label) }
        DropdownMenu(expanded, { expanded = false }, modifier = Modifier.heightIn(max = 280.dp)) {
            for (value in 1..count) DropdownMenuItem(text = { Text("$value$suffix") }, onClick = {
                select(value)
                expanded = false
            })
        }
    }
}

@Composable
private fun TransparencyControl(title: String, panel: String, value: Int, change: (Int) -> Unit) {
    Column {
        Text("$title：$value%")
        Slider(value = value.toFloat(), onValueChange = { change(it.toInt()) }, valueRange = 0f..100f, steps = 99,
            modifier = Modifier.fillMaxWidth().testTag("$panel-transparency-slider"))
    }
}

@Composable
private fun AppearancePicker(title: String, options: List<Pair<String, String>>, selected: String, select: (String) -> Unit) {
    var expanded by remember { mutableStateOf(false) }
    Box {
        OutlinedButton(onClick = { expanded = true }) {
            Text("$title：${options.firstOrNull { it.first == selected }?.second ?: "自动"}")
        }
        DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }, modifier = Modifier.heightIn(max = 280.dp)) {
            DropdownMenuItem(text = { Text("自动") }, onClick = { select(""); expanded = false })
            options.forEach { item -> DropdownMenuItem(text = { Text(item.second) }, onClick = { select(item.first); expanded = false }) }
        }
    }
}
