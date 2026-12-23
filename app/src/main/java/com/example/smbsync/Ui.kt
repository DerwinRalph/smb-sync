@file:OptIn(ExperimentalMaterial3Api::class)

package com.example.smbsync

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.text.format.DateUtils
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.materialIcon
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.addPathNodes
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import java.io.File

// ---------------------------------------------------------------- colors and icons

/** Cards and rows sit on this; the page behind them is the plain surface color. */
val ColorScheme.card: Color get() = surfaceContainer
val ColorScheme.problemCard: Color get() = lerp(surfaceContainer, error, 0.18f)
val ColorScheme.line: Color get() = outlineVariant.copy(alpha = 0.6f)

fun filledIcon(name: String, d: String) = materialIcon(name) { addPath(addPathNodes(d), fill = SolidColor(Color.Black)) }

private fun lineIcon(name: String, d: String) = materialIcon(name) {
    addPath(
        addPathNodes(d), stroke = SolidColor(Color.Black), strokeLineWidth = 1.8f,
        strokeLineCap = StrokeCap.Round, strokeLineJoin = StrokeJoin.Round,
    )
}

private const val CIRCLE = "M3,12a9,9 0 1,0 18,0a9,9 0 1,0 -18,0"

object Ic {
    val chevron = lineIcon("Chevron", "M9,6l6,6l-6,6")
    val alert = lineIcon("Alert", "$CIRCLE M12,7.5v5.5M12,16.4v0.1")
    val check = lineIcon("Check", "M5,12.5l4.5,4.5L19,7.5")
    val clock = lineIcon("Clock", "$CIRCLE M12,7v5l3,2")
    val minus = lineIcon("Minus", "M7,12h10")
    val phone = lineIcon("Phone", "M9.5,3h5a2.5,2.5 0 0 1 2.5,2.5v13a2.5,2.5 0 0 1 -2.5,2.5h-5a2.5,2.5 0 0 1 -2.5,-2.5v-13a2.5,2.5 0 0 1 2.5,-2.5zM11,18h2")
    val pc = lineIcon("Pc", "M5,4h14a2,2 0 0 1 2,2v8a2,2 0 0 1 -2,2h-14a2,2 0 0 1 -2,-2v-8a2,2 0 0 1 2,-2zM8,20h8M12,16v4")
    val both = lineIcon("Both", "M8,4v16M8,20l-3,-3M8,20l3,-3M16,20V4M16,4l-3,3M16,4l3,3")
    val down = lineIcon("Down", "M12,4v16M12,20l-5,-5M12,20l5,-5")
    val up = lineIcon("Up", "M12,20V4M12,4l-5,5M12,4l5,5")
    val name = lineIcon("Name", "M5,6h14M12,6v13M9,19h6")
    val close = lineIcon("Close", "M7,7l10,10M17,7L7,17")
    val folder = lineIcon("FolderLine", "M3,7a2,2 0 0 1 2,-2h4l2,2h8a2,2 0 0 1 2,2v8a2,2 0 0 1 -2,2H5a2,2 0 0 1 -2,-2z")
    val folderNav = filledIcon("Folder", "M10,4H4c-1.1,0 -1.99,0.9 -1.99,2L2,18c0,1.1 0.9,2 2,2h16c1.1,0 2,-0.9 2,-2V8c0,-1.1 -0.9,-2 -2,-2h-8l-2,-2z")
    val photoNav = filledIcon("Photo", "M21,19V5c0,-1.1 -0.9,-2 -2,-2H5c-1.1,0 -2,0.9 -2,2v14c0,1.1 0.9,2 2,2h14c1.1,0 2,-0.9 2,-2zM8.5,13.5l2.5,3.01L14.5,12l4.5,6H5l3.5,-4.5z")
}

fun modeIcon(m: SyncMode) = when (m) { SyncMode.TWO_WAY -> Ic.both; SyncMode.TO_PC -> Ic.down; SyncMode.TO_PHONE -> Ic.up }

// ---------------------------------------------------------------- page layout

/** A full page: title bar with an optional Back, then the content in one scrolling column. */
@Composable
fun Page(
    title: String, onBack: (() -> Unit)? = null, actions: @Composable RowScope.() -> Unit = {},
    bottom: (@Composable () -> Unit)? = null, content: @Composable ColumnScope.() -> Unit,
) {
    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(title, maxLines = 1, overflow = TextOverflow.Ellipsis) }, actions = actions,
                navigationIcon = { if (onBack != null) IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Back") } },
            )
        },
        bottomBar = { bottom?.invoke() },
    ) { pad ->
        Column(
            Modifier.fillMaxSize().padding(pad).imePadding().verticalScroll(rememberScrollState())
                .padding(start = 16.dp, end = 16.dp, top = 4.dp, bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp), content = content,
        )
    }
}

/** Section title between groups. */
@Composable
fun Header(title: String) = Text(
    title, Modifier.padding(start = 4.dp, top = 10.dp),
    style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary,
)

/** Rows in one rounded card with thin lines between them. */
@Composable
fun Group(content: @Composable ColumnScope.() -> Unit) = Column(
    Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp)).background(MaterialTheme.colorScheme.line),
    verticalArrangement = Arrangement.spacedBy(1.dp), content = content,
)

/** A card with free content. */
@Composable
fun CardBox(color: Color = MaterialTheme.colorScheme.card, content: @Composable ColumnScope.() -> Unit) = Column(
    Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp)).background(color), content = content,
)

/**
 * One row in a [Group]: name, current value under it, optional icon on the left and control on the right.
 * Rows that open something show an arrow.
 */
@Composable
fun SettingRow(
    title: String, value: String? = null, enabled: Boolean = true, icon: ImageVector? = null, iconTint: Color? = null,
    danger: Boolean = false, arrow: Boolean = true, trailing: (@Composable () -> Unit)? = null, onClick: () -> Unit,
) {
    val cs = MaterialTheme.colorScheme
    val alpha = if (enabled) 1f else 0.38f
    Row(
        Modifier.fillMaxWidth().background(cs.card).clickable(enabled = enabled, onClick = onClick)
            .heightIn(min = 60.dp).padding(horizontal = 16.dp, vertical = 9.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (icon != null) {
            Icon(icon, null, Modifier.size(24.dp), tint = (iconTint ?: cs.primary).copy(alpha = alpha))
            Spacer(Modifier.width(14.dp))
        }
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.bodyLarge, color = (if (danger) cs.error else cs.onSurface).copy(alpha = alpha))
            if (!value.isNullOrEmpty()) Text(
                value, style = MaterialTheme.typography.bodyMedium, color = cs.onSurfaceVariant.copy(alpha = alpha),
                maxLines = 3, overflow = TextOverflow.Ellipsis,
            )
        }
        Spacer(Modifier.width(12.dp))
        if (trailing != null) trailing()
        else if (arrow) Icon(Ic.chevron, null, Modifier.size(18.dp), tint = cs.onSurfaceVariant.copy(alpha = alpha))
    }
}

/** A row with a switch; tapping anywhere on it flips the switch. */
@Composable
fun SwitchRow(title: String, value: String? = null, checked: Boolean, enabled: Boolean = true, onChange: (Boolean) -> Unit) =
    SettingRow(title, value, enabled, trailing = { Switch(checked, onChange, enabled = enabled) }) { onChange(!checked) }

/** A row whose value is picked from a short list. */
@Composable
fun ChoiceRow(title: String, current: String, options: List<String>, onPick: (Int) -> Unit) {
    var open by remember { mutableStateOf(false) }
    SettingRow(title, current) { open = true }
    if (open) ChoiceDialog(title, options.indexOf(current), options, onDismiss = { open = false }) { onPick(it); open = false }
}

@Composable
fun ChoiceDialog(title: String, selected: Int, options: List<String>, details: List<String>? = null, onDismiss: () -> Unit, onPick: (Int) -> Unit) = AlertDialog(
    onDismissRequest = onDismiss,
    title = { Text(title) },
    text = {
        Column(Modifier.verticalScroll(rememberScrollState())) {
            options.forEachIndexed { i, o -> RadioLine(o, details?.get(i), i == selected) { onPick(i) } }
        }
    },
    confirmButton = {},
    dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
)

@Composable
fun RadioLine(title: String, detail: String? = null, selected: Boolean, onClick: () -> Unit) = Row(
    Modifier.fillMaxWidth().clip(MaterialTheme.shapes.small).clickable(onClick = onClick).heightIn(min = 48.dp).padding(vertical = 4.dp),
    verticalAlignment = Alignment.CenterVertically,
) {
    RadioButton(selected = selected, onClick = onClick)
    Spacer(Modifier.width(4.dp))
    Column {
        Text(title, style = MaterialTheme.typography.bodyLarge)
        if (detail != null) Text(detail, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

/** A yes/no question. */
@Composable
fun ConfirmDialog(title: String, text: String, yes: String, no: String = "Cancel", onNo: () -> Unit, onYes: () -> Unit) = AlertDialog(
    onDismissRequest = onNo, title = { Text(title) }, text = { Text(text) },
    confirmButton = { TextButton(onClick = onYes) { Text(yes) } },
    dismissButton = { TextButton(onClick = onNo) { Text(no) } },
)

/** Edits one line of text. [extra] is a second way to fill it in, such as searching the network. */
@Composable
fun TextDialog(
    title: String, label: String, initial: String, hint: String = "", note: String? = null, yes: String = "OK",
    valid: (String) -> Boolean = { true }, extra: Pair<String, () -> Unit>? = null, onDismiss: () -> Unit, onOk: (String) -> Unit,
) {
    var v by remember { mutableStateOf(initial) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (note != null) Text(note, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Field(label, v, hint) { v = it }
                if (extra != null) TextButton(onClick = extra.second) { Text(extra.first) }
            }
        },
        confirmButton = { TextButton(enabled = valid(v), onClick = { onOk(v.trim()) }) { Text(yes) } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

@Composable
fun Field(label: String, value: String, hint: String, onChange: (String) -> Unit) = OutlinedTextField(
    value, onChange, Modifier.fillMaxWidth(), label = { Text(label) }, placeholder = { Text(hint) }, singleLine = true,
    keyboardOptions = KeyboardOptions(autoCorrectEnabled = false),
)

/** Windows sign-in for a PC. "Guest" clears it; leaving both fields blank also connects as guest. */
@Composable
fun SignInDialog(username: String, password: String, onDismiss: () -> Unit, onOk: (String, String) -> Unit) {
    var guest by remember { mutableStateOf(username.isBlank() && password.isBlank()) }
    var user by remember { mutableStateOf(username) }
    var pw by remember { mutableStateOf(password) }
    var show by remember { mutableStateOf(false) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Sign-in") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(Modifier.fillMaxWidth().clickable { guest = !guest }, verticalAlignment = Alignment.CenterVertically) {
                    Text("Guest (no sign-in)", Modifier.weight(1f), style = MaterialTheme.typography.bodyLarge)
                    Switch(guest, { guest = it })
                }
                if (!guest) {
                    Field("Username", user, "Windows account") { user = it }
                    OutlinedTextField(
                        pw, { pw = it }, Modifier.fillMaxWidth(), label = { Text("Password") }, singleLine = true,
                        visualTransformation = if (show) VisualTransformation.None else PasswordVisualTransformation(),
                        trailingIcon = { TextButton(onClick = { show = !show }) { Text(if (show) "Hide" else "Show") } },
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                    )
                }
            }
        },
        confirmButton = { TextButton(onClick = { if (guest) onOk("", "") else onOk(user.trim(), pw) }) { Text("OK") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

/** Something the app needs before it can work, with the button that fixes it. */
@Composable
fun Notice(title: String, text: String, button: String, onClick: () -> Unit) = CardBox(MaterialTheme.colorScheme.problemCard) {
    Column(Modifier.padding(16.dp)) {
        Text(title, style = MaterialTheme.typography.titleMedium)
        Text(text, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Spacer(Modifier.height(10.dp))
        Button(onClick = onClick) { Text(button) }
    }
}

/** "Today 8:20 AM", in the phone's own clock format. */
fun dayLabel(ctx: Context, time: Long): String {
    val clock = android.text.format.DateFormat.getTimeFormat(ctx).format(java.util.Date(time))
    val day = when {
        DateUtils.isToday(time) -> "Today"
        DateUtils.isToday(time + DateUtils.DAY_IN_MILLIS) -> "Yesterday"
        else -> DateUtils.formatDateTime(ctx, time, DateUtils.FORMAT_SHOW_DATE or DateUtils.FORMAT_ABBREV_MONTH)
    }
    return "$day $clock"
}

/** Moves between pages with a short slide and fade: in from the right, back out to the right. */
@Composable
fun <T> PageSwitch(page: T, forward: Boolean, content: @Composable (T) -> Unit) {
    val dir = if (forward) 1 else -1
    androidx.compose.animation.AnimatedContent(
        page, Modifier.fillMaxSize().background(MaterialTheme.colorScheme.surface), label = "page",
        transitionSpec = {
            val move = androidx.compose.animation.core.tween<androidx.compose.ui.unit.IntOffset>(250)
            (slideInHorizontally(move) { dir * it / 12 } + fadeIn(androidx.compose.animation.core.tween(200, 50))) togetherWith
                (slideOutHorizontally(move) { -dir * it / 12 } + fadeOut(androidx.compose.animation.core.tween(100)))
        },
    ) { content(it) }
}

// ---------------------------------------------------------------- problems

/** One problem: the file and what went wrong, or for the whole run the error and what to do. */
@Composable
fun ProblemRow(p: Problem, onClick: () -> Unit) {
    val cs = MaterialTheme.colorScheme
    Row(
        Modifier.fillMaxWidth().background(cs.problemCard).clickable(onClick = onClick).heightIn(min = 60.dp).padding(horizontal = 16.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(Ic.alert, null, Modifier.size(22.dp), tint = cs.error)
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f)) {
            Text(
                if (p.rel.isEmpty()) p.err.title else p.name, style = MaterialTheme.typography.bodyLarge, fontWeight = FontWeight.Medium,
                maxLines = 1, overflow = TextOverflow.MiddleEllipsis,
            )
            Text(
                if (p.rel.isEmpty()) p.err.hint else p.err.title, style = MaterialTheme.typography.bodyMedium,
                color = if (p.rel.isEmpty()) cs.onSurfaceVariant else cs.error,
            )
        }
        Icon(Ic.chevron, null, Modifier.size(18.dp), tint = cs.onSurfaceVariant)
    }
}

/** Up to three problems, then a way to see the rest. */
@Composable
fun ColumnScope.ProblemRows(problems: List<Problem>, onOpen: (Problem) -> Unit) {
    var all by remember { mutableStateOf(false) }
    val cs = MaterialTheme.colorScheme
    problems.take(if (all) 100 else 3).forEach { p ->
        HorizontalDivider(color = cs.error.copy(alpha = 0.25f))
        ProblemRow(p) { onOpen(p) }
    }
    if (problems.size > 3) TextButton(onClick = { all = !all }, Modifier.padding(horizontal = 4.dp)) {
        Text(if (all) "Show fewer" else "Show all ${problems.size}")
    }
}

/** Everything that is wrong right now, at the top of a tab. */
@Composable
fun ProblemsCard(problems: List<Problem>, busy: Boolean, onRetry: () -> Unit, onOpen: (Problem) -> Unit) {
    if (problems.isEmpty()) return
    val cs = MaterialTheme.colorScheme
    val one = problems.singleOrNull()?.takeIf { it.rel.isEmpty() }
    val canRetry = one?.err !in setOf(Err.HELD, Err.PERMISSION, Err.PC_MOVED, Err.OTHER_PHONE, Err.OVERLAP)
    CardBox(cs.problemCard) {
        Row(Modifier.padding(start = 16.dp, end = 4.dp, top = 4.dp, bottom = 4.dp).heightIn(min = 48.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(one?.err?.title ?: plural(problems.size, "problem"), Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
            if (one != null && !canRetry) TextButton(onClick = { onOpen(one) }) { Text("Review") }
            else TextButton(enabled = !busy, onClick = onRetry) { Text(if (one != null || problems.size == 1) "Retry" else "Retry all") }
        }
        if (one != null) Text(
            one.err.hint + when (one.err) {
                Err.APP_OFF, Err.APP_SILENT, Err.HELD, Err.OTHER_PHONE -> "\n" + one.detail.removeSuffix(" Tap to review.")
                Err.PC_MOVED -> "\nNow at ${one.detail}"
                else -> ""
            },
            Modifier.fillMaxWidth().clickable { onOpen(one) }.padding(start = 16.dp, end = 16.dp, bottom = 14.dp),
            style = MaterialTheme.typography.bodyMedium,
        ) else ProblemRows(problems, onOpen)
    }
}

/** The button for a problem that needs more than trying again: its label and what it does. Null for the others. */
fun problemFix(ctx: Context, owner: String, p: Problem): Pair<String, () -> Unit>? = when (p.err) {
    Err.HELD -> "Delete files" to { Scheduler.syncNow(ctx, owner, allowDeletes = true) }
    Err.OTHER_PHONE -> "Use this phone" to { Scheduler.syncNow(ctx, owner, takeOver = true) }
    Err.PC_MOVED -> "Use ${p.detail}" to {
        val pc = SettingsStore.settings.value.pc.copy(host = p.detail)
        SettingsStore.update { it.copy(pc = pc) }
        PairStore.linkPc(pc, samePc = true)
        ProblemStore.clear(owner)
        Scheduler.syncNow(ctx, owner)
    }
    else -> null
}

/** Everything known about one problem, with what can be done about it. */
@Composable
fun ProblemSheet(
    p: Problem, root: String, where: String, onDismiss: () -> Unit,
    onRetry: (() -> Unit)?, onIgnore: (() -> Unit)?, retryLabel: String = "Retry",
) {
    val ctx = LocalContext.current
    val cs = MaterialTheme.colorScheme
    val size = remember(p) { if (p.rel.isEmpty()) 0L else File(root, p.rel).length() }
    val facts = listOfNotNull(
        ("File" to p.rel).takeIf { p.rel.isNotEmpty() },
        ("Size" to fmtBytes(size)).takeIf { size > 0 },
        "In" to where,
        ("Last seen" to dayLabel(ctx, p.last)).takeIf { p.last > 0 },
        ("First seen" to dayLabel(ctx, p.first)).takeIf { p.first in 1 until p.last },
        "Code" to p.err.code,
    )
    ModalBottomSheet(onDismissRequest = onDismiss, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)) {
        Column(Modifier.verticalScroll(rememberScrollState()).padding(start = 20.dp, end = 20.dp, bottom = 24.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
            Column {
                Text(p.err.title, style = MaterialTheme.typography.titleLarge)
                Text(p.err.hint, style = MaterialTheme.typography.bodyMedium, color = cs.onSurfaceVariant)
            }
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                facts.forEach { (k, v) ->
                    Row {
                        Text(k, Modifier.width(92.dp), style = MaterialTheme.typography.bodyMedium, color = cs.onSurfaceVariant)
                        Text(v, Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
                    }
                }
            }
            if (p.detail.isNotEmpty()) SelectionContainer {
                Text(
                    p.detail, Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).background(cs.surface).padding(horizontal = 14.dp, vertical = 12.dp),
                    style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace, color = cs.onSurfaceVariant,
                )
            }
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                if (onRetry != null) OutlinedButton(onClick = { onRetry(); onDismiss() }) { Text(retryLabel) }
                TextButton(onClick = {
                    val text = (listOf(p.err.title) + facts.map { "${it.first}: ${it.second}" } + p.detail).filter { it.isNotEmpty() }.joinToString("\n")
                    ctx.getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("SMB Sync problem", text))
                }) { Text("Copy details") }
                if (onIgnore != null) TextButton(onClick = { onIgnore(); onDismiss() }) { Text("Ignore", color = cs.onSurfaceVariant) }
            }
        }
    }
}
