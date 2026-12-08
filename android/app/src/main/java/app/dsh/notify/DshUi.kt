package app.dsh.notify

import android.webkit.WebView
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.isSystemInDarkTheme
import kotlin.math.roundToInt

enum class Panel { None, Setup, Error, Gear }

enum class StatusTone { OK, WARN, BAD }

data class UiState(
    val progress: Int? = null,
    val panel: Panel = Panel.None,
    val setupPrefill: String = "",
    val errorMessage: String? = null,
    val errorOfferSettings: Boolean = false,
    val gearTopDp: Int = 56,
    val gearEndDp: Int = 10,
    val statusTone: StatusTone = StatusTone.BAD,
    val statusText: String = "",
    val keepAwake: Boolean = false,
    val versionName: String = "",
    val updateText: String? = null,
    val updateDownloadUrl: String? = null,
    val notificationsAllowed: Boolean = true,
    val pushConnected: Boolean = false,
)

private val LightColors = lightColorScheme(
    primary = Color(0xFF2F6FD0),
    onPrimary = Color.White,
    background = Color(0xFFF6F7FA),
    onBackground = Color(0xFF12161F),
    surface = Color(0xFFFDFDFE),
    onSurface = Color(0xFF12161F),
    surfaceVariant = Color(0xFFEDF0F5),
    onSurfaceVariant = Color(0xFF6A7180),
)

private val DarkColors = darkColorScheme(
    primary = Color(0xFF7FB3FF),
    onPrimary = Color(0xFF0B1220),
    background = Color(0xFF10141A),
    onBackground = Color(0xFFE7ECF4),
    surface = Color(0xFF1A2029),
    onSurface = Color(0xFFE7ECF4),
    surfaceVariant = Color(0xFF242C38),
    onSurfaceVariant = Color(0xFF9AA6B8),
)

val OkGreen = Color(0xFF2E9E62)
val OkGreenDark = Color(0xFF45C97E)
val WarnAmber = Color(0xFFC48A1A)
val WarnAmberDark = Color(0xFFE0AD4A)
val BadRed = Color(0xFFC43A3A)
val BadRedDark = Color(0xFFFF6B6B)

@Composable
fun DshTheme(content: @Composable () -> Unit) {
    MaterialTheme(colorScheme = if (isSystemInDarkTheme()) DarkColors else LightColors, content = content)
}

private fun toneColor(tone: StatusTone, dark: Boolean): Color = when (tone) {
    StatusTone.OK -> if (dark) OkGreenDark else OkGreen
    StatusTone.WARN -> if (dark) WarnAmberDark else WarnAmber
    StatusTone.BAD -> if (dark) BadRedDark else BadRed
}

@Composable
fun DshApp(
    state: UiState,
    webView: WebView,
    onConnect: (String) -> Unit,
    onClosePanel: () -> Unit,
    onReconnect: () -> Unit,
    onTestNotification: () -> Unit,
    onKeepAwake: (Boolean) -> Unit,
    onBatterySettings: () -> Unit,
    onNotificationSettings: () -> Unit,
    onCheckUpdates: () -> Unit,
    onOpenUpdate: () -> Unit,
    onRetry: () -> Unit,
    onEditUrl: () -> Unit,
    onOpenAppSettings: () -> Unit,
    onQuit: () -> Unit,
    onGearMoved: (Int, Int) -> Unit,
    onOpenGear: () -> Unit,
) {
    val dark = isSystemInDarkTheme()
    Box(
        Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background),
    ) {
        BoxWithConstraints(
            Modifier
                .fillMaxSize()
                .windowInsetsPadding(WindowInsets.safeDrawing),
        ) {
            AndroidView(factory = { webView }, modifier = Modifier.fillMaxSize())
            val density = LocalDensity.current
            val gearPx = with(density) { 40.dp.toPx() }
            var topPx by remember(state.gearTopDp) {
                mutableFloatStateOf(with(density) { state.gearTopDp.dp.toPx() })
            }
            var endPx by remember(state.gearEndDp) {
                mutableFloatStateOf(with(density) { state.gearEndDp.dp.toPx() })
            }
            Box(
                Modifier
                    .offset {
                        IntOffset(
                            x = (constraints.maxWidth.toFloat() - gearPx - endPx).roundToInt(),
                            y = topPx.roundToInt(),
                        )
                    }
                    .size(40.dp)
                    .clip(CircleShape)
                    .background(if (dark) Color(0xE61C2330) else Color(0xE6FFFFFF))
                    .pointerInput(Unit) {
                        awaitEachGesture {
                            val down = awaitFirstDown(requireUnconsumed = false)
                            var last = down.position
                            var total = 0f
                            var dragged = false
                            while (true) {
                                val event = awaitPointerEvent()
                                val change = event.changes.firstOrNull { it.id == down.id } ?: break
                                if (!change.pressed) break
                                val delta = change.position - last
                                last = change.position
                                total += kotlin.math.abs(delta.x) + kotlin.math.abs(delta.y)
                                if (!dragged && total > viewConfiguration.touchSlop) dragged = true
                                if (dragged) {
                                    change.consume()
                                    topPx = (topPx + delta.y)
                                        .coerceIn(0f, (constraints.maxHeight.toFloat() - gearPx).coerceAtLeast(0f))
                                    endPx = (endPx - delta.x)
                                        .coerceIn(0f, (constraints.maxWidth.toFloat() - gearPx).coerceAtLeast(0f))
                                }
                            }
                            if (dragged) {
                                onGearMoved(
                                    (topPx / density.density).roundToInt(),
                                    (endPx / density.density).roundToInt(),
                                )
                            } else {
                                onOpenGear()
                            }
                        }
                    },
                contentAlignment = Alignment.Center,
            ) {
                Image(
                    painter = painterResource(R.drawable.ic_gear),
                    contentDescription = stringResource(R.string.open_settings),
                    modifier = Modifier.size(20.dp),
                )
            }
            state.progress?.let { value ->
                LinearProgressIndicator(
                    progress = { value / 100f },
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(3.dp)
                        .align(Alignment.TopCenter),
                )
            }
        }

        if (state.panel != Panel.None) {
            Box(
                Modifier
                    .fillMaxSize()
                    .background(Color(0xC0000000))
                    .clickable(onClick = onClosePanel),
                contentAlignment = Alignment.Center,
            ) {
                Box(
                    Modifier
                        .fillMaxSize()
                        .padding(horizontal = 20.dp, vertical = 24.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Surface(
                        shape = RoundedCornerShape(18.dp),
                        color = MaterialTheme.colorScheme.surface,
                        tonalElevation = 2.dp,
                        shadowElevation = 8.dp,
                    ) {
                        Column(
                            Modifier
                                .padding(horizontal = 20.dp, vertical = 18.dp)
                                .verticalScroll(rememberScrollState()),
                        ) {
                            when (state.panel) {
                                Panel.Setup -> SetupPanel(
                                    prefill = state.setupPrefill,
                                    onConnect = onConnect,
                                    onDismiss = onClosePanel,
                                )
                                Panel.Error -> ErrorPanel(
                                    message = state.errorMessage.orEmpty(),
                                    offerSettings = state.errorOfferSettings,
                                    onRetry = onRetry,
                                    onEditUrl = onEditUrl,
                                    onOpenAppSettings = onOpenAppSettings,
                                    onDismiss = onClosePanel,
                                )
                                Panel.Gear -> GearPanel(
                                    state = state,
                                    dark = dark,
                                    onReconnect = onReconnect,
                                    onTestNotification = onTestNotification,
                                    onKeepAwake = onKeepAwake,
                                    onBatterySettings = onBatterySettings,
                                    onNotificationSettings = onNotificationSettings,
                                    onCheckUpdates = onCheckUpdates,
                                    onOpenUpdate = onOpenUpdate,
                                    onDismiss = onClosePanel,
                                    onQuit = onQuit,
                                )
                                Panel.None -> Unit
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun SetupPanel(prefill: String, onConnect: (String) -> Unit, onDismiss: () -> Unit) {
    val badUrl = stringResource(R.string.bad_url)
    var value by remember { mutableStateOf(prefill) }
    var hint by remember { mutableStateOf("") }
    PanelTitle(stringResource(R.string.setup_title))
    PanelBody(stringResource(R.string.setup_body))
    OutlinedTextField(
        value = value,
        onValueChange = { value = it },
        singleLine = true,
        placeholder = { Text(stringResource(R.string.url_hint)) },
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
        modifier = Modifier.fillMaxWidth(),
    )
    if (hint.isNotEmpty()) {
        Text(
            text = hint,
            color = MaterialTheme.colorScheme.primary,
            fontSize = 13.sp,
            modifier = Modifier.padding(top = 6.dp),
        )
    }
    Spacer(Modifier.height(12.dp))
    Button(
        onClick = {
            val normalized = Settings.normalize(value)
            if (normalized == null) hint = badUrl else onConnect(value)
        },
        modifier = Modifier.fillMaxWidth(),
    ) { Text(stringResource(R.string.connect)) }
    PanelBody(stringResource(R.string.setup_hint))
    TextButton(onClick = onDismiss, modifier = Modifier.fillMaxWidth()) {
        Text(stringResource(R.string.skip))
    }
}

@Composable
private fun ErrorPanel(
    message: String,
    offerSettings: Boolean,
    onRetry: () -> Unit,
    onEditUrl: () -> Unit,
    onOpenAppSettings: () -> Unit,
    onDismiss: () -> Unit,
) {
    PanelTitle(stringResource(R.string.error_title))
    PanelBody(message)
    Button(onClick = onRetry, modifier = Modifier.fillMaxWidth()) { Text(stringResource(R.string.retry)) }
    Spacer(Modifier.height(6.dp))
    OutlinedButton(onClick = onEditUrl, modifier = Modifier.fillMaxWidth()) { Text(stringResource(R.string.edit_url)) }
    if (offerSettings) {
        Spacer(Modifier.height(6.dp))
        OutlinedButton(onClick = onOpenAppSettings, modifier = Modifier.fillMaxWidth()) {
            Text(stringResource(R.string.grant_local_network))
        }
    }
    TextButton(onClick = onDismiss, modifier = Modifier.fillMaxWidth()) { Text(stringResource(R.string.exit)) }
}

@Composable
private fun GearPanel(
    state: UiState,
    dark: Boolean,
    onReconnect: () -> Unit,
    onTestNotification: () -> Unit,
    onKeepAwake: (Boolean) -> Unit,
    onBatterySettings: () -> Unit,
    onNotificationSettings: () -> Unit,
    onCheckUpdates: () -> Unit,
    onOpenUpdate: () -> Unit,
    onDismiss: () -> Unit,
    onQuit: () -> Unit,
) {
    PanelTitle(stringResource(R.string.panel_title))
    Row(verticalAlignment = Alignment.CenterVertically) {
        Box(
            Modifier
                .size(10.dp)
                .clip(CircleShape)
                .background(toneColor(state.statusTone, dark)),
        )
        Spacer(Modifier.width(8.dp))
        Text(state.statusText, fontSize = 14.sp, color = MaterialTheme.colorScheme.onSurface)
    }
    if (!state.notificationsAllowed) {
        PanelBody(stringResource(R.string.notice_denied))
    }
    Spacer(Modifier.height(10.dp))
    Button(onClick = onReconnect, modifier = Modifier.fillMaxWidth()) { Text(stringResource(R.string.reconnect)) }
    Spacer(Modifier.height(6.dp))
    OutlinedButton(onClick = onTestNotification, modifier = Modifier.fillMaxWidth()) {
        Text(stringResource(R.string.test_notification))
    }
    Spacer(Modifier.height(8.dp))
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(
            stringResource(R.string.keep_awake),
            fontSize = 14.sp,
            color = MaterialTheme.colorScheme.onSurface,
            modifier = Modifier.weight(1f),
        )
        Switch(checked = state.keepAwake, onCheckedChange = onKeepAwake)
    }
    TextButton(onClick = onBatterySettings, modifier = Modifier.fillMaxWidth()) {
        Text(stringResource(R.string.battery_settings))
    }
    TextButton(onClick = onNotificationSettings, modifier = Modifier.fillMaxWidth()) {
        Text(stringResource(R.string.notification_settings))
    }
    Spacer(Modifier.height(4.dp))
    Text(
        stringResource(R.string.version_label, state.versionName),
        fontSize = 13.sp,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
    Row(verticalAlignment = Alignment.CenterVertically) {
        TextButton(onClick = onCheckUpdates) { Text(stringResource(R.string.check_updates)) }
        state.updateText?.let { text ->
            Text(text, fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
    if (state.updateDownloadUrl != null) {
        Button(onClick = onOpenUpdate, modifier = Modifier.fillMaxWidth()) {
            Text(stringResource(R.string.update_download))
        }
    }
    PanelBody(stringResource(R.string.panel_note))
    Spacer(Modifier.height(8.dp))
    OutlinedButton(onClick = onDismiss, modifier = Modifier.fillMaxWidth()) { Text(stringResource(R.string.exit)) }
    Spacer(Modifier.height(6.dp))
    TextButton(onClick = onQuit, modifier = Modifier.fillMaxWidth()) { Text(stringResource(R.string.quit)) }
}

@Composable
private fun PanelTitle(text: String) {
    Text(text, fontSize = 20.sp, fontWeight = FontWeight.Bold, color = MaterialTheme.colorScheme.onSurface)
}

@Composable
private fun PanelBody(text: String) {
    Text(
        text,
        fontSize = 14.sp,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(top = 8.dp, bottom = 10.dp),
    )
}
