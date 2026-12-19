package com.limeduke.sleepstream

import android.annotation.SuppressLint
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebStorage
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Switch
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import coil3.compose.AsyncImage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlin.math.roundToInt

// Warm, dark tones: little blue light in a dark bedroom.
private val Bg = Color(0xFF0C0A09)
private val Raised = Color(0xFF1A1614)
private val Ink = Color(0xFFE9DFD4)
private val Muted = Color(0xFF9A8D81)
private val Ember = Color(0xFFE8A46B)

private val Scheme = darkColorScheme(
    primary = Ember, onPrimary = Bg, background = Bg, onBackground = Ink, surface = Bg, onSurface = Ink,
    surfaceVariant = Raised, onSurfaceVariant = Muted, surfaceContainerLow = Raised,
    surfaceContainerHigh = Raised, surfaceContainerHighest = Raised, outline = Muted,
)

private val TIMERS = listOf<Pair<Int?, String>>(0 to "Off", 30 to "30 m", 60 to "1 h", 120 to "2 h", 240 to "4 h", 480 to "8 h")

@Composable
fun SleepApp(batteryExempt: Boolean, onBattery: () -> Unit, controls: Controls) {
    MaterialTheme(colorScheme = Scheme) {
        Surface(Modifier.fillMaxSize(), color = Bg) {
            val state by playback.collectAsStateWithLifecycle()
            var loggedIn by remember { mutableStateOf(Store.token != null) }
            var loggingIn by rememberSaveable { mutableStateOf(false) }
            var playerOpen by rememberSaveable { mutableStateOf(false) }
            val focus = LocalFocusManager.current

            if (loggingIn) {
                Login(
                    onToken = { Store.saveToken(it); loggedIn = true; loggingIn = false },
                    onClose = { loggingIn = false },
                )
                return@Surface
            }

            Home(
                state = state,
                loggedIn = loggedIn,
                batteryExempt = batteryExempt,
                onBattery = onBattery,
                onLogin = { loggingIn = true },
                onLogout = { Store.saveToken(null); loggedIn = false },
                onPlay = { focus.clearFocus(); controls.play(it); playerOpen = true },
                onOpenPlayer = { playerOpen = true },
                onToggle = controls.toggle,
            )

            AnimatedVisibility(
                visible = playerOpen && state.channel != null,
                enter = slideInVertically { it },
                exit = slideOutVertically { it },
            ) {
                PlayerScreen(state, controls) { playerOpen = false }
            }
        }
    }
}

// --- Home -------------------------------------------------------------------

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun Home(
    state: Playback,
    loggedIn: Boolean,
    batteryExempt: Boolean,
    onBattery: () -> Unit,
    onLogin: () -> Unit,
    onLogout: () -> Unit,
    onPlay: (Channel) -> Unit,
    onOpenPlayer: () -> Unit,
    onToggle: () -> Unit,
) {
    var query by rememberSaveable { mutableStateOf("") }
    var channels by remember { mutableStateOf<List<Channel>?>(null) }
    var message by remember { mutableStateOf<String?>(null) }
    var refreshing by remember { mutableStateOf(false) }
    var refresh by remember { mutableIntStateOf(0) }
    var settingsOpen by remember { mutableStateOf(false) }
    val searching = query.isNotBlank()
    val favorites by Store.favorites.collectAsStateWithLifecycle()
    val excluded by Store.excluded.collectAsStateWithLifecycle()

    LifecycleResumeEffect(Unit) {
        refresh++
        onPauseOrDispose { }
    }

    LaunchedEffect(query, loggedIn, refresh) {
        message = null
        if (!searching && !loggedIn) {
            channels = null
            refreshing = false
            return@LaunchedEffect
        }
        if (searching) delay(350)
        try {
            channels = if (searching) Api.search(query.trim()) else Api.followedLive()
            if (channels.isNullOrEmpty()) {
                message = if (searching) "No results" else "Nobody is live"
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: LoginExpiredException) {
            channels = null
            message = "Log in again"
        } catch (_: ApiException) {
            channels = null
            message = "Couldn't load channels"
        } catch (_: Exception) {
            channels = null
            message = "No connection"
        }
        refreshing = false
    }

    Column(Modifier.fillMaxSize().systemBarsPadding().imePadding()) {
        Row(
            Modifier.fillMaxWidth().padding(start = 24.dp, end = 12.dp, top = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            SearchField(query, { query = it }, Modifier.weight(1f))
            IconButton(onClick = { settingsOpen = true }) {
                Icon(painterResource(R.drawable.ic_tune), "Settings", tint = Muted)
            }
        }

        PullToRefreshBox(
            isRefreshing = refreshing,
            onRefresh = { refreshing = true; refresh++ },
            modifier = Modifier.weight(1f).fillMaxWidth(),
        ) {
            LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(vertical = 16.dp)) {
                if (!batteryExempt) item { BatteryNotice(onBattery) }
                if (!loggedIn && !searching) item { Welcome(onLogin) }
                message?.let { item { Text(it, Modifier.padding(24.dp), color = Muted, fontSize = 16.sp) } }
                items(channels.orEmpty(), key = { it.login }) { ChannelRow(it, it.login in excluded, it.login in favorites) { onPlay(it) } }
            }
        }

        if (state.channel != null) MiniPlayer(state, onOpenPlayer, onToggle)
    }

    if (settingsOpen) {
        SettingsSheet(
            loggedIn, batteryExempt, onBattery,
            onLogin = { settingsOpen = false; onLogin() },
            onLogout = { settingsOpen = false; onLogout() },
            onClose = { settingsOpen = false },
        )
    }
}

@Composable
private fun SearchField(value: String, onChange: (String) -> Unit, modifier: Modifier) {
    BasicTextField(
        value, onChange, modifier,
        singleLine = true,
        textStyle = TextStyle(color = Ink, fontSize = 26.sp, fontWeight = FontWeight.Light),
        cursorBrush = SolidColor(Ember),
        keyboardOptions = KeyboardOptions(
            capitalization = KeyboardCapitalization.None, autoCorrectEnabled = false, imeAction = ImeAction.Search,
        ),
        decorationBox = { field ->
            Row(Modifier.height(48.dp), verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.weight(1f)) {
                    if (value.isEmpty()) Text("Search channels", color = Muted, fontSize = 26.sp, fontWeight = FontWeight.Light)
                    field()
                }
                if (value.isNotEmpty()) {
                    IconButton(onClick = { onChange("") }) {
                        Icon(painterResource(R.drawable.ic_close), "Clear search", tint = Muted)
                    }
                }
            }
        },
    )
}

@Composable
private fun Welcome(onLogin: () -> Unit) {
    Column(Modifier.padding(horizontal = 24.dp, vertical = 32.dp)) {
        Text("Fall asleep to a stream", color = Ink, fontSize = 32.sp, lineHeight = 38.sp, fontWeight = FontWeight.Light)
        Spacer(Modifier.height(24.dp))
        Button(onClick = onLogin) { Text("Log in", fontSize = 16.sp) }
    }
}

@Composable
private fun BatteryNotice(onBattery: () -> Unit) {
    Column(
        Modifier.padding(horizontal = 24.dp, vertical = 8.dp).fillMaxWidth()
            .clip(RoundedCornerShape(16.dp)).background(Raised).padding(16.dp)
    ) {
        Text(
            "Battery optimization is on",
            color = Ink, fontSize = 15.sp, lineHeight = 21.sp,
        )
        TextButton(onClick = onBattery, contentPadding = PaddingValues(0.dp)) { Text("Turn off") }
    }
}

@Composable
private fun ChannelRow(channel: Channel, excluded: Boolean, favorite: Boolean, onClick: () -> Unit) {
    var menu by remember { mutableStateOf(false) }
    Row(
        Modifier.fillMaxWidth()
            .combinedClickable(
                onLongClickLabel = "Prioritize or exclude",
                onLongClick = { menu = true },
                onClick = { if (channel.live) onClick() },
            )
            .alpha(if (channel.live) 1f else 0.45f).padding(horizontal = 24.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box {
            Avatar(channel, 48)
            DropdownMenu(menu, { menu = false }) {
                DropdownMenuItem(
                    text = { Text(if (favorite) "Remove priority" else "Prioritize") },
                    onClick = { menu = false; Store.toggleFavorite(channel.login) },
                )
                DropdownMenuItem(
                    text = { Text(if (excluded) "Remove exclusion" else "Exclude") },
                    onClick = { menu = false; Store.toggleExcluded(channel.login) },
                )
            }
        }
        Spacer(Modifier.width(16.dp))
        Column(Modifier.weight(1f)) {
            Text(channel.name, color = if (favorite) Ember else Ink, fontSize = 17.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(
                if (excluded) "Excluded" else if (!channel.live) "Offline" else channel.title.ifEmpty { channel.game },
                color = Muted, fontSize = 14.sp, maxLines = 1, overflow = TextOverflow.Ellipsis,
            )
        }
        channel.startedAt?.let {
            Text(uptime(it, rememberNow()), Modifier.padding(start = 16.dp), color = Ink, fontSize = 14.sp, maxLines = 1)
        }
    }
}

@Composable
private fun Avatar(channel: Channel, size: Int) {
    AsyncImage(channel.avatar, null, Modifier.size(size.dp).clip(CircleShape).background(Raised))
}

@Composable
private fun MiniPlayer(state: Playback, onOpen: () -> Unit, onToggle: () -> Unit) {
    val channel = state.channel ?: return
    Row(
        Modifier.fillMaxWidth().padding(12.dp).clip(RoundedCornerShape(20.dp)).background(Raised)
            .clickable(onClickLabel = "Open player", onClick = onOpen).padding(12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Avatar(channel, 40)
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f)) {
            Text(channel.name, color = Ink, fontSize = 16.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(statusText(state), color = Muted, fontSize = 13.sp, maxLines = 1)
        }
        IconButton(onClick = onToggle) { PlayPauseIcon(state, 24) }
    }
}

@Composable
private fun PlayPauseIcon(state: Playback, size: Int, tint: Color = Ink) {
    val paused = state.status == Status.PAUSED
    Icon(
        painterResource(if (paused) R.drawable.ic_play else R.drawable.ic_pause),
        if (paused) "Play" else "Pause", Modifier.size(size.dp), tint = tint,
    )
}

@Composable
private fun rememberNow(): Long {
    var now by remember { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(Unit) {
        while (true) {
            delay(30_000)
            now = System.currentTimeMillis()
        }
    }
    return now
}

/** How long the stream has been live. */
private fun uptime(startedAt: Long, now: Long): String {
    val minutes = ((now - startedAt) / 60_000).coerceAtLeast(0)
    return if (minutes >= 60) "${minutes / 60} h ${minutes % 60} m" else "$minutes m"
}

@Composable
private fun statusText(state: Playback) = when (state.status) {
    Status.IDLE -> ""
    Status.CONNECTING -> "Connecting"
    Status.PLAYING -> state.channel?.startedAt?.let { "Live for ${uptime(it, rememberNow())}" } ?: "Playing"
    Status.PAUSED -> "Paused"
    Status.RECONNECTING -> "Reconnecting"
    Status.NO_NETWORK -> "No network"
    Status.OFFLINE -> "Offline"
    Status.NO_HEADPHONES -> "Connect headphones"
}

// --- Player -----------------------------------------------------------------

@Composable
private fun PlayerScreen(state: Playback, controls: Controls, onClose: () -> Unit) {
    BackHandler(onBack = onClose)
    // Keep the channel during the closing animation, when it's already gone from state.
    var channel by remember { mutableStateOf(state.channel) }
    if (state.channel != null) channel = state.channel
    val shown = channel ?: return

    var now by remember { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(state.timerEndsAt) {
        while (state.timerEndsAt != null) {
            now = System.currentTimeMillis()
            delay(1000)
        }
    }
    val left = state.timerEndsAt?.let { (it - now).coerceAtLeast(0) }
    val total = state.timerMinutes?.let { it * 60_000f }
    val progress by animateFloatAsState(
        if (left != null && total != null) (left / total).coerceIn(0f, 1f) else 0f, label = "timer",
    )

    Column(
        Modifier.fillMaxSize().background(Bg)
            .clickable(remember { MutableInteractionSource() }, indication = null) { }
            .systemBarsPadding(),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Row(Modifier.fillMaxWidth().padding(8.dp), horizontalArrangement = Arrangement.SpaceBetween) {
            IconButton(onClick = onClose) { Icon(painterResource(R.drawable.ic_down), "Minimize", tint = Muted) }
            TextButton(onClick = { controls.end(); onClose() }) { Text("Stop", color = Muted) }
        }

        Spacer(Modifier.weight(1f))

        // The ring around the channel is the sleep timer: it shrinks until the audio fades out.
        Box(contentAlignment = Alignment.Center) {
            Canvas(Modifier.size(236.dp)) {
                val w = 3.dp.toPx()
                val arc = Size(size.width - w, size.height - w)
                drawArc(Raised, 0f, 360f, false, Offset(w / 2, w / 2), arc, style = Stroke(w))
                if (progress > 0f) {
                    drawArc(Ember, -90f, 360f * progress, false, Offset(w / 2, w / 2), arc, style = Stroke(w, cap = StrokeCap.Round))
                }
            }
            Box(Modifier.alpha(if (state.status == Status.PLAYING) 0.85f else 0.4f)) { Avatar(shown, 200) }
        }

        Spacer(Modifier.height(32.dp))
        Text(
            shown.name, Modifier.padding(horizontal = 24.dp), color = Ink, fontSize = 30.sp,
            fontWeight = FontWeight.Light, maxLines = 1, overflow = TextOverflow.Ellipsis,
        )
        Spacer(Modifier.height(6.dp))
        Text(statusText(state), color = Muted, fontSize = 15.sp)
        val excluded by Store.excluded.collectAsStateWithLifecycle()
        val favorites by Store.favorites.collectAsStateWithLifecycle()
        Row {
            TextButton(onClick = { Store.toggleFavorite(shown.login) }) {
                Text("Priority", color = if (shown.login in favorites) Ember else Muted)
            }
            TextButton(onClick = { Store.toggleExcluded(shown.login) }) {
                if (shown.login in excluded) Text("Excluded", color = Ember) else Text("Exclude", color = Muted)
            }
        }

        Spacer(Modifier.weight(1f))

        Box(
            Modifier.size(80.dp).clip(CircleShape).background(Ember).clickable(onClick = controls.toggle),
            contentAlignment = Alignment.Center,
        ) { PlayPauseIcon(state, 34, Bg) }

        Spacer(Modifier.weight(1f))
        AppVolume()
        Spacer(Modifier.height(16.dp))

        Text(
            if (left == null) "Sleep timer" else "Stops in ${formatLeft(left)}",
            color = Muted, fontSize = 15.sp, textAlign = TextAlign.Center,
        )
        Box(Modifier.padding(16.dp)) {
            val selected = if (state.timerEndsAt == null) 0 else state.timerMinutes
            Choices(TIMERS, selected, Raised) { it?.let(controls.timer) }
        }
    }
}

private fun formatLeft(ms: Long): String {
    val minutes = (ms + 59_999) / 60_000
    return if (minutes >= 60) "${minutes / 60} h ${minutes % 60} min" else "$minutes min"
}

// --- Settings ---------------------------------------------------------------

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun SettingsSheet(
    loggedIn: Boolean,
    batteryExempt: Boolean,
    onBattery: () -> Unit,
    onLogin: () -> Unit,
    onLogout: () -> Unit,
    onClose: () -> Unit,
) {
    var whenOffline by remember { mutableStateOf(Store.whenOffline) }
    var minutes by remember { mutableIntStateOf(Store.offlineMinutes) }
    var name by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(loggedIn) {
        name = if (loggedIn) runCatching { Api.displayName() }.getOrNull() else null
    }
    ModalBottomSheet(onDismissRequest = onClose, containerColor = Raised) {
        Column(Modifier.verticalScroll(rememberScrollState()).padding(horizontal = 24.dp).navigationBarsPadding()) {
            Text("When the stream goes offline", Modifier.padding(vertical = 8.dp), color = Ink, fontSize = 17.sp)
            Choices(
                listOf(WhenOffline.NEXT to "Next stream", WhenOffline.WAIT to "Wait", WhenOffline.STOP to "Stop"),
                whenOffline, Bg,
            ) { whenOffline = it; Store.whenOffline = it }
            if (whenOffline != WhenOffline.WAIT) {
                Text("After", Modifier.padding(top = 12.dp, bottom = 8.dp), color = Ink, fontSize = 17.sp)
                Choices(listOf(1, 2, 5, 10, 15, 30).map { it to "$it m" }, minutes, Bg) {
                    minutes = it
                    Store.offlineMinutes = it
                }
            }
            Spacer(Modifier.height(12.dp))
            var requireHeadphones by remember { mutableStateOf(Store.requireHeadphones) }
            SettingRow("Headphones only", "Never play through the speaker") {
                Switch(requireHeadphones, { requireHeadphones = it; Store.requireHeadphones = it })
            }
            SettingRow(
                "Battery optimization",
                if (batteryExempt) "Off" else "On",
            ) { if (!batteryExempt) TextButton(onClick = onBattery) { Text("Turn off") } }
            SettingRow("Account", if (!loggedIn) "Logged out" else name ?: "Logged in") {
                if (loggedIn) {
                    TextButton(onClick = onLogout, colors = ButtonDefaults.textButtonColors(contentColor = Muted)) {
                        Text("Log out")
                    }
                } else {
                    TextButton(onClick = onLogin) { Text("Log in") }
                }
            }
            val favorites by Store.favorites.collectAsStateWithLifecycle()
            if (favorites.isNotEmpty()) {
                Text("Priority", Modifier.padding(top = 12.dp), color = Ink, fontSize = 17.sp)
                favorites.forEachIndexed { i, login ->
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Text("${i + 1}. $login", Modifier.weight(1f), color = Muted, fontSize = 15.sp)
                        if (i > 0) {
                            IconButton(onClick = { Store.raiseFavorite(login) }) {
                                Icon(painterResource(R.drawable.ic_down), "Move up", Modifier.rotate(180f), tint = Muted)
                            }
                        }
                        TextButton(onClick = { Store.toggleFavorite(login) }) { Text("Remove") }
                    }
                }
            }
            val excluded by Store.excluded.collectAsStateWithLifecycle()
            if (excluded.isNotEmpty()) {
                Text("Excluded", Modifier.padding(top = 12.dp), color = Ink, fontSize = 17.sp)
                excluded.sorted().forEach { login ->
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Text(login, Modifier.weight(1f), color = Muted, fontSize = 15.sp)
                        TextButton(onClick = { Store.toggleExcluded(login) }) { Text("Remove") }
                    }
                }
            }
            Spacer(Modifier.height(24.dp))
        }
    }
}

@Composable
private fun <T> Choices(options: List<Pair<T, String>>, selected: T, highlight: Color, onSelect: (T) -> Unit) {
    Row(Modifier.fillMaxWidth()) {
        options.forEach { (option, label) ->
            Box(
                Modifier.weight(1f).height(48.dp).clip(RoundedCornerShape(24.dp))
                    .background(if (option == selected) highlight else Color.Transparent)
                    .clickable { onSelect(option) },
                contentAlignment = Alignment.Center,
            ) { Text(label, color = if (option == selected) Ember else Muted, fontSize = 15.sp, maxLines = 1) }
        }
    }
}

@Composable
private fun AppVolume() {
    val volume by appVolume.collectAsStateWithLifecycle()
    Column(Modifier.padding(horizontal = 32.dp)) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            Text("App volume", color = Muted, fontSize = 15.sp)
            Text("${(volume * 100).roundToInt()} %", color = Muted, fontSize = 15.sp)
        }
        Slider(
            value = volume,
            onValueChange = { appVolume.value = it },
            onValueChangeFinished = { Store.volume = appVolume.value },
            valueRange = 0.01f..1f,
            colors = SliderDefaults.colors(inactiveTrackColor = Raised),
        )
    }
}

@Composable
private fun SettingRow(title: String, detail: String?, action: @Composable () -> Unit) {
    Row(Modifier.fillMaxWidth().padding(vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f).padding(end = 16.dp)) {
            Text(title, color = Ink, fontSize = 17.sp)
            if (detail != null) Text(detail, color = Muted, fontSize = 14.sp, lineHeight = 20.sp)
        }
        action()
    }
}

// --- Login ------------------------------------------------------------------

/** The service's own login page. The app never sees the password, only the session afterwards. */
@SuppressLint("SetJavaScriptEnabled")
@Composable
private fun Login(onToken: (String) -> Unit, onClose: () -> Unit) {
    BackHandler(onBack = onClose)
    LaunchedEffect(Unit) {
        val cookies = CookieManager.getInstance()
        while (true) {
            delay(700)
            val token = cookies.getCookie("https://www.twitch.tv").orEmpty().split(";")
                .map { it.trim() }.firstOrNull { it.startsWith("auth-token=") }?.substringAfter("=")
            if (!token.isNullOrEmpty()) {
                // The session should only exist encrypted, not linger in the browser.
                cookies.removeAllCookies(null)
                cookies.flush()
                WebStorage.getInstance().deleteAllData()
                onToken(token)
                break
            }
        }
    }
    Column(Modifier.fillMaxSize().systemBarsPadding().imePadding()) {
        IconButton(onClick = onClose, Modifier.padding(8.dp)) {
            Icon(painterResource(R.drawable.ic_close), "Cancel login", tint = Muted)
        }
        AndroidView(
            factory = { context ->
                WebView(context).apply {
                    // Without this the page's 100vh is zero and the page draws nothing.
                    layoutParams = ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
                    settings.javaScriptEnabled = true
                    settings.domStorageEnabled = true
                    webViewClient = object : WebViewClient() {
                        // Without this a dead web view takes the whole app down with it.
                        override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
                            onClose()
                            return true
                        }
                    }
                    loadUrl("https://www.twitch.tv/login")
                }
            },
            onRelease = { it.destroy() },
            modifier = Modifier.fillMaxSize(),
        )
    }
}
