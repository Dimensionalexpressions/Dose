package com.local.dose

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.material3.Surface
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.platform.LocalContext
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Everything the person can do, in four tabs. Reads go straight to the store on the calling thread:
 * this database holds one person's handful of rows and answers in well under a frame - a coroutine
 * layer and a flow would only add ways for a screen to be stale at the moment of an answer.
 */
@Composable
fun DoseRoot(revision: Int, focus: Int = 0) {
    var tab by rememberSaveable { mutableIntStateOf(0) }
    var stamp by remember { mutableIntStateOf(0) }
    val reload: () -> Unit = { stamp = stamp + 1 }
    // "One by one" on the notification means: show me today's doses so I can answer each one.
    LaunchedEffect(focus) { if (focus > 0) { tab = 0; reload() } }
    val data = remember(stamp + revision * 1000) { Data.load() }

    LaunchedEffect(tab) { App.engine.flushIfOpen() }

    Scaffold(
        bottomBar = {
            NavigationBar {
                TABS.forEachIndexed { index, label ->
                    NavigationBarItem(
                        selected = tab == index,
                        onClick = { tab = index; reload() },
                        icon = {},
                        label = { Text(label) },
                    )
                }
            }
        }
    ) { inset ->
        Column(modifier = Modifier.padding(inset).fillMaxSize()) {
            when (tab) {
                0 -> TodayScreen(
                    rows = data.rows,
                    carried = data.carried,
                    nextAlarm = data.nextAlarm,
                    ladderAt = data.ladderAt,
                    // One callback for all three answers, and it picks the write path by whether the
                    // slot is still open: the store refuses to answer a dose that is not pending, and
                    // that refusal is what keeps a notification left in the shade from overwriting an
                    // answer given on purpose. Only a tap confirmed on this screen may write over an
                    // answer, which is why the correction path is reachable from here and nowhere else.
                    onAnswer = { row, state ->
                        if (row.state == State.PENDING) App.engine.answer(row.medId, row.dueAt, state)
                        else App.engine.correct(row.medId, row.dueAt, state)
                        reload()
                    },
                    onUndo = { row -> App.engine.unanswer(row.medId, row.dueAt); reload() },
                    onTakenAll = { App.engine.answerDay(dayKeyOf(System.currentTimeMillis()), State.TAKEN); reload() },
                    onSkipAll = { App.engine.answerDay(dayKeyOf(System.currentTimeMillis()), State.SKIPPED); reload() },
                )
                1 -> MedsScreen(data.meds, data.schedules, reload)
                2 -> HistoryScreen(revision)
                else -> SettingsScreen(data, reload)
            }
        }
    }
}

private val TABS = listOf("Today", "Meds", "History", "Setup")

/** One immutable snapshot of everything any tab displays. */
data class Data(
    val rows: List<DueRow>,
    val carried: List<DueRow>,
    val meds: List<Med>,
    val schedules: List<Schedule>,
    val timing: Timing,
    val tone: Int,
    val discreet: Boolean,
    val nextAlarm: Long,
    val ladderAt: Long,
    val error: String?,
    val notifierBlocked: Boolean,
    // The five settings below are not Timing fields, which is why they used to sit unread here: the
    // screen called the engine inline while composing, and Compose had no reason to recompose it, so
    // tapping "24-hour" wrote the setting and left the tick on the row it was already on. Reading them
    // into the snapshot means the tap changes the snapshot, which is the only thing Compose watches.
    val clockMode: Int,
    val alertsOnQuietDays: Boolean,
    val dayEnd: Int,
    val soundUri: String,
    val knock: Int,
    // And this one joins them for the same reason: the Setup row that shows this tick is the row that
    // changes it, and a switch reading the store inline is a switch that snaps back. The phone's side
    // of this setting - the Do-Not-Disturb-access grant - is deliberately not in the snapshot: it is
    // asked of the system when the row is drawn, because it can change while nobody is in the app.
    val dndLift: Boolean,
    // Same reason as the five above, and a sharper one: this one cannot be repainted by this snapshot at
    // all, because it decides the colours the snapshot is drawn in, which are above it in the tree. The
    // Setup row writes it and then asks the window to recolour; see MainActivity.recolour.
    val theme: Int,
) {
    companion object {
        fun load(): Data {
            val engine = App.engine
            return Data(
                rows = engine.rowsToday(),
                carried = engine.rowsCarry(),
                meds = App.vault.meds(includeArchived = true),
                schedules = App.vault.schedules(),
                timing = engine.timing(),
                tone = engine.tone(),
                discreet = engine.discreet(),
                nextAlarm = engine.nextAlarmAt(),
                ladderAt = engine.ladderAt(),
                error = engine.lastFailure(),
                notifierBlocked = Notifier.blocked(),
                clockMode = engine.clockMode(),
                alertsOnQuietDays = engine.alertQuietDays(),
                dayEnd = engine.dayEndMode(),
                soundUri = engine.soundUri(),
                knock = engine.knockLevel(),
                dndLift = engine.dndLift(),
                theme = engine.themeMode(),
            )
        }
    }
}

/**
 * Meds. The default matters more than the flexibility here: a new medication joins the morning bundle
 * the moment it is created, because the failure mode this app exists for is "meant to set it up and
 * never did". Narrowing a medication to specific days or clock times is the exception: you open the
 * card, change what you want, and press Save. The card itself is read-only, so reading the list
 * cannot alter it.
 */
@Composable
private fun MedsScreen(meds: List<Med>, schedules: List<Schedule>, reload: () -> Unit) {
    // Which card is open, by id rather than by object; whether the sheet for a new medication is
    // standing; and the unsaved copy of its schedules.
    // None of these is a plain `remember`: rotating the phone, or the theme or font size changing,
    // rebuilds this screen without the person putting the app away, and throwing away a half-finished
    // edit - or a half-typed new medication, form and all - for turning the phone sideways is how a
    // needed change gets abandoned. Nothing here reaches the database until Save - see MedEditor for
    // why that became the whole design of this screen.
    var addingMed by rememberSaveable { mutableStateOf(false) }
    var editingId by rememberSaveable { mutableStateOf(0L) }
    var draft by rememberSaveable(stateSaver = DraftSaver) { mutableStateOf<List<Schedule>>(emptyList()) }
    val editingMed = meds.firstOrNull { it.id == editingId }
    // Deleting a medication is the one thing on this screen that cannot be undone by pressing
    // Cancel afterwards, so it asks first. A chip is small, but a chip is also what a thumb lands on.
    var confirmDelete by remember { mutableStateOf<Med?>(null) }

    Column(
        modifier = Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Text("Medications", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold)
            Button(onClick = { addingMed = true }) { Text("Add") }
        }
        Text(
            "New medications are due the morning after you unlock, one hour later, every day. " +
                "Change that only where a pill genuinely needs a clock time.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )

        // A swipe used to be enough to change a dose. The day letters, the repeat buttons and the
        // time steps sat live on the card, so flicking past a card switched Wednesday off and the row
        // looked exactly as it had before. The card now states what is set and offers one way in; the
        // controls live behind "Edit days & times", and nothing reaches the database until Save.
        meds.forEach { med ->
            val own = schedules.filter { it.medId == med.id }
            val open = editingMed?.id == med.id
            Column(
                modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                if (!open) {
                    MedSummary(med = med, own = own)
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(onClick = {
                            draft = own.map { it.copy() }
                            editingId = med.id
                        }) { Text("Edit days & times") }
                        AssistChip(
                            onClick = { confirmDelete = med },
                            label = { Text("Delete") },
                        )
                    }
                } else {
                    MedEditor(
                        med = med,
                        start = draft,
                        onCancel = { editingId = 0L; draft = emptyList() },
                        onSave = { name, note, rows, removed, photos ->
                            App.vault.updateMed(
                                med.id, name.trim().ifBlank { med.name }, note, med.archived
                            )
                            removed.forEach { App.vault.deleteSchedule(it) }
                            rows.forEach { s ->
                                if (s.id == 0L) {
                                    App.vault.addSchedule(
                                        med.id, s.kind, s.hour, s.minute, s.weekdays, s.everyDays,
                                        s.anchorDay,
                                    )
                                } else {
                                    // The draft carries the day this reminder was first written down, and
                                    // saving that as it stands claims that every minute of it today was a
                                    // minute this reminder was already around for. Move a reminder to a
                                    // minute that has already gone and that claim puts a dose on today's
                                    // list which no alarm can ever reach, to be closed tonight as
                                    // `never answered` - a missed dose of a time of day that did not exist
                                    // until this edit. Schedule.anchorDayAfterEdit is the rule.
                                    val stored = own.firstOrNull { it.id == s.id }
                                    App.vault.updateSchedule(
                                        s.copy(anchorDay = Schedule.anchorDayAfterEdit(stored, s, today())),
                                    )
                                }
                            }
                            // Pictures are written by this same button, and they go into the other
                            // database, on purpose: a reminder is put together out of active.db, the one
                            // store that opens without a fingerprint, because an alarm goes off at 07:52
                            // with nobody's thumb on it. See Active and Schema.PHOTO.
                            photos.apply(med.id)
                            App.engine.reArmAll()
                            reload()
                            editingId = 0L
                            draft = emptyList()
                        },
                    )
                }
                HorizontalDivider(Modifier.padding(top = 6.dp))
            }
        }

        // One line, once, about the whole setup: which day next makes no noise and why. The safety
        // net is the thing that used to be invisible, and a day can only be argued about if the app
        // says out loud that it intends to be quiet.
        App.engine.quietDayNotice()?.let { notice ->
            Text(
                notice,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }

        if (addingMed) {
            ScheduleDialog(
                title = "New medication",
                askName = true,
                medName = "",
                onDismiss = { addingMed = false },
            ) { name, note, kind, days, every, hour, minute ->
                addingMed = false
                val id = App.vault.addMed(name, note)
                App.vault.addSchedule(id, kind, hour, minute, days, every, today().toEpochDay())
                App.engine.reArmAll()
                reload()
            }
        }
        confirmDelete?.let { med ->
            val n = schedules.count { it.medId == med.id }
            AlertDialog(
                onDismissRequest = { confirmDelete = null },
                title = { Text("Delete ${med.name}?") },
                text = {
                    Text(
                        "Its ${if (n == 1) "1 time" else "$n times"} and the days you chose go with " +
                            "it, and so does anything today has not asked about yet. Any photo of " +
                            "its pills goes too. What you actually took stays in History - each " +
                            "entry carries the name written into it, so deleting the medication " +
                            "cannot rewrite the record."
                    )
                },
                confirmButton = {
                    TextButton(onClick = {
                        confirmDelete = null
                        if (editingId == med.id) {
                            editingId = 0L
                            draft = emptyList()
                        }
                        App.vault.deleteMed(med.id)
                        App.engine.reArmAll()
                        reload()
                    }) { Text("Delete") }
                },
                dismissButton = {
                    TextButton(onClick = { confirmDelete = null }) { Text("Keep it") }
                },
            )
        }
        Spacer(Modifier.height(24.dp))
    }
}

@Composable
private fun DayPicker(weekdays: Int, onChange: (Int) -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        // Seven fixed-width cells do not fit inside a dialog on a narrow phone - Sunday sat outside
        // the window and there was no way to know it was there. The row divides the width it is given,
        // so all seven days are always on screen, and DayFace shrinks to fit rather than overflow.
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            Schedule.weekdayShortLabels().forEachIndexed { index, label ->
                val bit = 1 shl index
                DayCell(
                    label = label,
                    dayName = Schedule.weekdayNames()[index],
                    modifier = Modifier.weight(1f),
                    picked = weekdays and bit != 0,
                    onClick = {
                        onChange(if (weekdays and bit != 0) weekdays and bit.inv() else weekdays or bit)
                    },
                )
            }
        }
        // The key is drawn by the same composable as the days, so it cannot drift into describing a
        // look the picker no longer has - the old sentence said "filled circle", which was true of
        // one state and of no colour at all.
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            DayFace(label = "M", picked = true, size = 22.dp)
            Text("= take it", style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
            DayFace(label = "M", picked = false, size = 22.dp)
            Text("= no dose", style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        val chosen = (0..6).count { weekdays and (1 shl it) != 0 }
        Text(
            when (chosen) {
                0 -> "No days chosen - this will never ask. Tap \"every day\"."
                7 -> "Every day."
                else -> "$chosen of 7 days."
            },
            style = MaterialTheme.typography.bodySmall,
            fontWeight = if (chosen == 0) FontWeight.Bold else FontWeight.Normal,
            color = if (chosen == 0) MaterialTheme.colorScheme.error
            else MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Text(
            "Tap a day to switch it. Mo is Monday, Su is Sunday.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Row(
            modifier = Modifier.horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            TextButton(onClick = { onChange(Schedule.ALL_DAYS) }) { Text("every day") }
            TextButton(onClick = { onChange(0b0001111) }) { Text("Mon-Fri") }
            TextButton(onClick = { onChange(0b1100000) }) { Text("weekend") }
            TextButton(onClick = { onChange(0) }) { Text("no days") }
        }
    }
}

/**
 * The repeat, sitting on the card with the day circles - not only in the dialog that appeared once,
 * weeks ago, on the day the med was made.
 *
 * An "every 2 days" med is anchored to its creation day, which quietly makes every other day a rest
 * day. A choice nobody can find again is a choice nobody can undo, and "which days am I covered on?"
 * has to be answerable from the very screen that shows the days.
 */
@Composable
private fun RepeatPicker(everyDays: Int, onChange: (Int) -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text("Repeat", style = MaterialTheme.typography.titleSmall)
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            listOf(1, 2, 3).forEach { n ->
                val label = if (n == 1) "every day" else "every $n days"
                if (everyDays.coerceAtLeast(1) == n) {
                    Button(onClick = { }) { Text(label) }
                } else {
                    OutlinedButton(onClick = { onChange(n) }) { Text(label) }
                }
            }
        }
        Text(
            "Picking a repeat starts it again from today, so the days it lands on move to line up " +
                "from now on.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

/**
 * What a day looks like, picked or not. Three channels say "on", so it survives a colour-blind eye, a
 * screen in sunlight and a glance: a round filled disc, a letter that is not struck through, and the
 * strong accent colour. Off is the opposite on all three - a square with a hard corner, an outlined
 * letter with a line through it, grey.
 *
 * The old version differed in nothing but size, which meant the picker could be read two ways and
 * the wrong reading was "the app never asked me". Size stays fixed, so the row cannot jump about.
 */
@Composable
private fun DayFace(label: String, picked: Boolean, size: Dp) {
    val scheme = MaterialTheme.colorScheme
    val shape = if (picked) CircleShape else RoundedCornerShape(4.dp)
    Box(
        modifier = Modifier
            .size(size)
            .clip(shape)
            .background(if (picked) scheme.primary else scheme.surfaceVariant.copy(alpha = 0.5f))
            .border(if (picked) 0.dp else 1.dp, scheme.outline, shape),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            label,
            style = if (picked) MaterialTheme.typography.titleSmall else MaterialTheme.typography.labelMedium,
            fontWeight = FontWeight.Bold,
            textDecoration = if (picked) TextDecoration.None else TextDecoration.LineThrough,
            color = if (picked) scheme.onPrimary else scheme.outline,
        )
    }
}

/**
 * A day you can read at a glance, and the same size whether it is picked or not - the old picker
 * grew when you tapped a letter, so the row jumped about and the only signal was "bigger".
 */
@Composable
private fun DayCell(
    label: String,
    dayName: String,
    picked: Boolean,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    Box(
        modifier = modifier
            .height(46.dp)
            .clickable(onClick = onClick)
            .semantics {
                contentDescription = "$dayName ${if (picked) "on - dose that day" else "off - no dose"}"
            },
        contentAlignment = Alignment.Center,
    ) {
        // The face takes the width of its cell when that is narrower than 40dp, so a narrow screen
        // squeezes a smaller letter instead of pushing Sunday off the edge of the window.
        BoxWithConstraints {
            DayFace(label = label, picked = picked, size = maxWidth.coerceAtMost(40.dp))
        }
    }
}

/** "+1h", "-15m". A button labelled "+15h" that means fifteen minutes is a lie about time. */
private fun stepLabel(step: Int): String {
    val abs = if (step < 0) -step else step
    return (if (step > 0) "+" else "-") + if (abs % 60 == 0) "${abs / 60}h" else "${abs}m"
}

@Composable
private fun TimeStepper(hour: Int, minute: Int, onChange: (Int, Int) -> Unit) {
    // Two rows on purpose. Five controls in one line - the time, morning-or-evening, and four steps -
    // do not fit the width a dialog gets on a phone, and Material's answer was to squeeze every button
    // to its floor and let the time itself wrap unreadably. The number you are setting is the last
    // thing that should be crushed.
    //
    // The steps reach :00, :15, :30 and :45 and nothing else, which is a promise about the clock that
    // a prescription does not always keep: a note reading "take at 9:20 pm" simply could not be written
    // down here at all. "Type the exact time" is the door for the minutes the steps cannot reach. Which
    // half of the day is not typed - the two keys beside the boxes already say that, so 9 typed into a
    // pm time is 9:00 pm and not morning.
    var typed by rememberSaveable { mutableStateOf(false) }
    var hourText by rememberSaveable { mutableStateOf("") }
    var minuteText by rememberSaveable { mutableStateOf("") }
    // Which half of the day the numbers being written belong to. It starts wherever the written-down
    // time already is and has its own key, so that key can move the preview without touching what is
    // written down - the same rule the numbers follow.
    var pm by rememberSaveable { mutableStateOf(false) }
    val twelve = !twentyFour()
    val typedHour = hourText.toIntOrNull()
        ?.takeIf { h -> if (twelve) h in 1..12 else h in 0..23 }
    val typedMinute = minuteText.toIntOrNull()?.takeIf { m -> m in 0..59 }
    // Only ever built once both numbers make a time. Until then the number on the screen is the time
    // that was already written down, so a half-typed clock can never be read as a dose time.
    val typedTime = if (typedHour != null && typedMinute != null)
        Pair(if (twelve) typedHour % 12 + (if (pm) 12 else 0) else typedHour, typedMinute) else null
    val set = typedTime?.let { fmtHourMinute(it.first, it.second) }

    // The typed numbers commit the moment they make a valid time. Waiting for a separate "use it"
    // press was a bug, measured with the owner on 2026-11-27: 6 / 44 / pm were written into the boxes,
    // Save was pressed, and the dose landed at 8:00 am - the numbers on the screen had never reached
    // the time being written down, and nothing said so. A half-typed clock still changes nothing,
    // because typedTime is null until both numbers are real.
    LaunchedEffect(typedTime) { typedTime?.let { onChange(it.first, it.second) } }

    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        if (!typed) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Text(fmtHourMinute(hour, minute), style = MaterialTheme.typography.headlineSmall)
                Spacer(modifier = Modifier.weight(1f))
                if (twelve) {
                    // Two keys, one per half of the day, and the one you are in is the filled one. A
                    // single key that reads "am" and silently means "become pm" makes you guess which
                    // direction it moves: it says where you are, not what pressing it does.
                    HalfOfDayButton("am", !pmOf(hour)) { onChange(hour % 12, minute) }
                    HalfOfDayButton("pm", pmOf(hour)) { onChange(if (hour < 12) hour + 12 else hour, minute) }
                }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                listOf(-60, -15, 15, 60).forEach { step ->
                    OutlinedButton(onClick = {
                        val total = (((hour * 60 + minute + step) % 1440) + 1440) % 1440
                        onChange(total / 60, total % 60)
                    }) { Text(stepLabel(step)) }
                }
            }
            // A button, not a sentence that happens to be clickable. Measured with the owner on
            // 2026-11-27: the line "type the exact time" was drawn as plain text with no border, and
            // nobody found it - the steps only reach quarter hours, so a prescription at 6:32 looked
            // unwritable.
            OutlinedButton(onClick = {
                // Empty on purpose. Pre-filling the boxes with the time already set meant typing a new
                // minute landed beside the old one (6 32 became 6 3232 or needed deleting first), which
                // is the opposite of what a box for typing is for. What is currently set is said in
                // words below the boxes instead, so clearing them loses nothing.
                hourText = ""
                minuteText = ""
                pm = hour >= 12
                typed = true
            }) { Text("Type the exact time") }
            Text(
                if (twelve) "Write the hour and the minutes, then press am or pm - the time changes as " +
                    "soon as both numbers are right. The steps only reach :00, :15, :30 and :45." else
                    "Write the hour and the minutes, 0 to 23 - the time changes as soon as both numbers " +
                    "are right. The steps only reach :00, :15, :30 and :45.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        } else {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(
                    value = hourText,
                    onValueChange = { hourText = it.filter { c -> c.isDigit() }.take(2) },
                    label = { Text(if (twelve) "hour, 1 to 12" else "hour, 0 to 23") },
                    placeholder = { Text("hour") },
                    // Both boxes are required before `use it` can be pressed; saying it here is the
                    // only thing that explains why that key is grey.
                    supportingText = { Text("required", style = MaterialTheme.typography.labelSmall) },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    modifier = Modifier.width(88.dp),
                )
                OutlinedTextField(
                    value = minuteText,
                    onValueChange = { minuteText = it.filter { c -> c.isDigit() }.take(2) },
                    label = { Text("minutes, 0 to 59") },
                    placeholder = { Text("minutes") },
                    supportingText = { Text("required", style = MaterialTheme.typography.labelSmall) },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    modifier = Modifier.width(96.dp),
                )
                if (twelve) {
                    // Same two keys as above, next to the boxes being typed. They move the numbers
                    // between morning and evening without committing them, so the sentence below about
                    // nothing being changed stays true.
                    HalfOfDayButton("am", !pm) { pm = false }
                    HalfOfDayButton("pm", pm) { pm = true }
                } else {
                    Spacer(modifier = Modifier.weight(1f))
                }
            }
            Text(
                set ?: "Set now: ${fmtHourMinute(hour, minute)} - write both numbers, and the time moves " +
                    "as soon as they are right.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            // One way out of the boxes. It reads as the time it is leaving behind, so pressing it
            // cannot be mistaken for throwing the numbers away; with numbers that do not make a time
            // yet it says what it actually does - go back, changing nothing.
            TextButton(onClick = { typed = false }) {
                Text(if (set == null) "back to the steps" else "done typing - keeping $set")
            }
        }
    }
}

/**
 * One half of the day, as a key that says which half it is and whether you are already in it: filled
 * when selected, outlined when not. A toggle whose label describes the current state is a coin flip
 * you have to reason about; two labelled keys are not.
 */
@Composable
private fun HalfOfDayButton(label: String, selected: Boolean, onSelect: () -> Unit) {
    val which = if (label == "pm") "evening" else "morning"
    if (selected) {
        Button(
            onClick = onSelect,
            modifier = Modifier.semantics {
                contentDescription = "$which half, selected"
                role = Role.RadioButton
            },
        ) { Text(label) }
    } else {
        OutlinedButton(
            onClick = onSelect,
            modifier = Modifier.semantics {
                contentDescription = "$which half"
                role = Role.RadioButton
            },
        ) { Text(label) }
    }
}

private fun pmOf(hour: Int): Boolean = hour >= 12

/**
 * Plain words about when a time will actually ask, worked out by the engine's own arithmetic
 * [Engine.firstAskAt] rather than by what the boxes on screen say. Shared by the New-medication sheet
 * and by every row of the Edit screen, because both of them can write down a minute that today has no
 * use for, and until now only the first of the two admitted it.
 *
 * The second half of the pair is whether the sentence is bad news worth putting in red.
 */
private fun firstAskWords(s: Schedule): Pair<String, Boolean> {
    if (!s.enabled) {
        return "This time is switched off - nothing will ask until it is switched back on." to false
    }
    val first = App.engine.firstAskAt(s) ?: return (
        "No day in the next month is switched on for this time - choose a day under Days, or this " +
            "will never ask."
        ) to true
    val tail = if (s.dosingOn(today()) && s.atInstant(today()) <= System.currentTimeMillis()) {
        " - ${fmtHourMinute(s.hour, s.minute)} today has already gone by."
    } else {
        "."
    }
    return "First ask ${relativeDay(dayOf(first))} at ${fmtClock(first)}$tail" to false
}

/**
 * The whole question, asked where it should be asked: when creating the schedule, not afterwards in
 * a list where it is hidden. Which days, how often, and when - with the one case that matters for
 * tablets that upset an empty stomach spelled out in words instead of left as a kind constant.
 */
@Composable
private fun ScheduleDialog(
    title: String,
    askName: Boolean,
    medName: String,
    onDismiss: () -> Unit,
    onSave: (String, String, Kind, Int, Int, Int, Int) -> Unit,
) {
    // Written into the saved-state bundle, like the editor's draft. This is the form where somebody
    // writes down what the pill is and what it is for; losing it because the phone was turned over,
    // or because the display size changed, is how a medication ends up never being added at all. It is
    // fresh every time the sheet is opened - the sheet leaves the composition on Save and on Cancel,
    // and the bundle goes with it - so what survives a rebuild is the draft, never the last answer.
    var name by rememberSaveable { mutableStateOf(medName) }
    var note by rememberSaveable { mutableStateOf("") }
    var withMeal by rememberSaveable { mutableStateOf(true) }
    var days by rememberSaveable { mutableStateOf(Schedule.ALL_DAYS) }
    var every by rememberSaveable { mutableStateOf(1) }
    var hour by rememberSaveable { mutableStateOf(8) }
    var minute by rememberSaveable { mutableStateOf(0) }

    // Not an AlertDialog. This form holds a name, a note, two questions about when, a whole week of
    // days and a clock, and an AlertDialog gives all of that a window no taller than it is wide - so
    // the week ran off the bottom edge, with nothing saying there was more below, and on a phone held
    // sideways the buttons were crushed to nothing. A sheet that owns the screen scrolls instead, and
    // the title and the buttons sit outside the scrolling part: Save is always where you left it.
    Dialog(
        onDismissRequest = onDismiss,
        // The platform default leaves this window as wrap-content, which is how a form of this size
        // ended up measured against a width of its own making. Asking for the full width explicitly is
        // the only way to be sure the fields get the width of the phone.
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        Surface(
            modifier = Modifier.fillMaxSize(),
            color = MaterialTheme.colorScheme.surface,
        ) {
            Column(modifier = Modifier.fillMaxSize().padding(16.dp)) {
                Text(
                    title,
                    style = MaterialTheme.typography.headlineSmall,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.padding(bottom = 12.dp),
                )
                Column(
                    modifier = Modifier.weight(1f).verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    if (askName) {
                        OutlinedTextField(
                            value = name,
                            onValueChange = { name = it },
                            label = { Text("Name") },
                            // Small text under the box, always visible, saying what the box must have.
                            // A grey Save with no reason attached is how this form used to lose a
                            // medication: the owner wrote a time, could not press Save, and read the
                            // time as the problem.
                            supportingText = { Text("required", style = MaterialTheme.typography.labelSmall) },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth(),
                        )
                        OutlinedTextField(
                            value = note,
                            onValueChange = { note = it },
                            label = { Text("Note (dose, what it is for)") },
                            supportingText = { Text("optional", style = MaterialTheme.typography.labelSmall) },
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                    Text("When", style = MaterialTheme.typography.titleSmall)
                    // The whole line is the button, not the small circle at its head. Measured on
                    // 2026-11-25: tapping the words `At a time I choose` did nothing at all - the only
                    // thing that answered was the circle itself, a target under 5 mm across, and a tap
                    // beside the words was silently thrown away with nothing on screen to say so. A
                    // selectable row also says, to anyone using a screen reader, which words belong to
                    // which choice; two bare radio circles and two loose lines of text say nothing.
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .selectable(
                                selected = withMeal,
                                role = Role.RadioButton,
                                onClick = { withMeal = true },
                            )
                            .padding(vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        RadioButton(selected = withMeal, onClick = null)
                        Text(
                            "An hour after I first unlock my phone",
                            modifier = Modifier.padding(start = 8.dp),
                            style = MaterialTheme.typography.bodyMedium,
                        )
                    }
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .selectable(
                                selected = !withMeal,
                                role = Role.RadioButton,
                                onClick = { withMeal = false },
                            )
                            .padding(vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        RadioButton(selected = !withMeal, onClick = null)
                        Text(
                            "At a time I choose",
                            modifier = Modifier.padding(start = 8.dp),
                            style = MaterialTheme.typography.bodyMedium,
                        )
                    }
                    if (withMeal) {
                        Text(
                            "It waits the hour so there is food in you first, then asks. Nothing is " +
                                "asked for in the hour before that.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    // The clock comes before the calendar. Measured on 2026-11-27 with the keyboard
                    // open: the time boxes sat below Days and Repeat, so the keyboard covered them and
                    // the only way to reach them was to scroll blind. The time is the reason a clock
                    // time is being written down at all, so it gets the first room the keyboard leaves.
                    if (!withMeal) {
                        Text("Time", style = MaterialTheme.typography.titleSmall)
                        TimeStepper(hour, minute) { h, m -> hour = h; minute = m }
                    }
                    Text("Days", style = MaterialTheme.typography.titleSmall)
                    DayPicker(days) { days = it }
                    RepeatPicker(everyDays = every) { every = it }
                    // Room so the last control can be scrolled clear of the buttons below it.
                    Spacer(modifier = Modifier.height(24.dp))
                }
                // Why a grey Save is grey. Measured with the owner on 2026-11-27: a time was written
                // down, Save could not be pressed, and nothing on the screen said what was missing -
                // the reason was the empty name box far above. Saying it in words is the whole fix.
                if (askName && name.isBlank()) {
                    Text(
                        "Save stays grey until Name - the box marked required - has something in it.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                }
                // The time Save is about to write, spelled out where the button is. On 2026-11-27 the
                // owner typed a clock into the boxes, pressed Save, and got a dose at 8:00 am: the
                // number they had read was nowhere near the button that decided the time.
                //
                // It is the *first ask*, worked out by the engine's own arithmetic [Engine.firstAskAt],
                // not what the boxes say. Writing "7:05 pm" down at 19:20 means the first ask is
                // tomorrow - and the first version of this line promised "Save will ask for this at
                // 7:05 pm" on a day that minute had already left, which is the same lie in smaller print.
                if (!withMeal) {
                    val (words, bad) = firstAskWords(
                        Schedule(
                            id = -1L, medId = -1L, kind = Kind.TIMED,
                            hour = hour, minute = minute, weekdays = days,
                            everyDays = every.coerceAtLeast(1),
                            anchorDay = today().toEpochDay(),
                        ),
                    )
                    Text(
                        words,
                        style = MaterialTheme.typography.bodySmall,
                        color = if (bad) MaterialTheme.colorScheme.error
                        else MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(
                        onClick = {
                            if (!askName || name.isNotBlank()) {
                                onSave(
                                    name.trim(), note.trim(),
                                    if (withMeal) Kind.WAKE else Kind.TIMED,
                                    days, every, if (withMeal) 8 else hour, if (withMeal) 0 else minute,
                                )
                            }
                        },
                        enabled = !askName || name.isNotBlank(),
                    ) { Text("Save") }
                    OutlinedButton(onClick = onDismiss) { Text("Cancel") }
                }
            }
        }
    }
}

// ==== the medication card: first what is set, then the controls, then a deliberate Save ============

/**
 * What is set, and nothing a swipe can touch: no switch, no tappable day letter, no step button.
 * Everything on this part of the card is a statement. It used to be the control panel, and a card
 * flick was enough to switch a day off - the row looked untouched afterwards, so the only way to find
 * out was to miss a dose.
 */
@Composable
private fun MedSummary(med: Med, own: List<Schedule>) {
    val scheme = MaterialTheme.colorScheme
    val wake = own.firstOrNull { it.kind == Kind.WAKE }
    val timed = own.filter { it.kind == Kind.TIMED }
    val anyOn = wake?.enabled == true || timed.any { it.enabled }
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        // A photograph of the pills, when there is one. This is the quickest way the app can say that
        // this is the right medication: a picture is understood without reading a label, which is the
        // whole point for someone taking four things at once in a dim kitchen. It draws nothing at all
        // when no picture was ever taken, so a medication without one looks exactly as it always did.
        PillPhoto(
            medId = med.id,
            slot = PillPhotos.MED_SLOT,
            size = 44.dp,
            modifier = Modifier.padding(end = 10.dp),
            contentDescription = "a photo of ${med.name}",
        )
        Text(
            med.name,
            modifier = Modifier.weight(1f),
            style = MaterialTheme.typography.titleMedium,
            fontWeight = if (med.archived) FontWeight.Normal else FontWeight.SemiBold,
            color = if (med.archived) scheme.outline else scheme.onSurface,
        )
        Text(
            if (anyOn) "On" else "Off",
            style = MaterialTheme.typography.labelLarge,
            fontWeight = FontWeight.Bold,
            color = if (anyOn) scheme.primary else scheme.error,
        )
    }
    if (med.note.isNotBlank()) {
        Text(med.note, style = MaterialTheme.typography.bodySmall, color = scheme.onSurfaceVariant)
    }
    val when_ = listOfNotNull(
        wake?.let { "one hour after you unlock, " + dayPhrase(it) },
        timed.takeIf { it.isNotEmpty() }?.let { ts ->
            val phrases = ts.map { dayPhrase(it) }.distinct()
            val hours = ts.sortedBy { it.hour * 60 + it.minute }
                .joinToString(" and ") { fmtHourMinute(it.hour, it.minute) }
            if (phrases.size == 1) "$hours, ${phrases.first()}"
            else ts.joinToString("; ") { "${fmtHourMinute(it.hour, it.minute)} ${dayPhrase(it)}" }
        },
    )
    Text(
        if (when_.isEmpty()) "Nothing scheduled yet."
        else when_.joinToString(" · ").replaceFirstChar { it.uppercase() },
        style = MaterialTheme.typography.bodyMedium,
    )
    if (own.any { it.enabled && it.weekdays == 0 }) {
        Text(
            "No days are chosen - this reminder will never ask. Open \"Edit days & times\" and tap " +
                "\"every day\" to put the days back.",
            style = MaterialTheme.typography.bodySmall,
            fontWeight = FontWeight.Bold,
            color = scheme.error,
        )
    }
    if (own.any { !it.enabled }) {
        Text(
            "Part of this is switched off - the line above is what is actually armed.",
            style = MaterialTheme.typography.bodySmall,
            color = scheme.error,
        )
    }
    // The same faces as the picker, small and untappable, so the pattern is readable at a glance
    // without being one tap away from a swipe.
    wake?.let { DayStrip(it.weekdays) }
}

/** "every day", "4 of 7 days", "no days" - plus the repeat when it is not every day. */
private fun dayPhrase(s: Schedule): String {
    val days = when ((0..6).count { s.weekdays and (1 shl it) != 0 }) {
        0 -> "no days"
        7 -> "every day"
        else -> "${(0..6).count { s.weekdays and (1 shl it) != 0 }} of 7 days"
    }
    val step = s.everyDays.coerceAtLeast(1)
    return if (step > 1) "$days, every $step days" else days
}

@Composable
private fun DayStrip(weekdays: Int) {
    Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
        Schedule.weekdayShortLabels().forEachIndexed { index, label ->
            DayFace(label = label, picked = weekdays and (1 shl index) != 0, size = 26.dp)
        }
    }
}

/**
 * Carries the unsaved edit across a rebuild of this screen. Rotating the phone, switching to dark
 * mode, or changing the system font size are not the person putting the app away - they are the
 * system rebuilding the view underneath them - and a half-finished schedule thrown away at that
 * moment is a change that does not get made. So the draft is written into the saved-state bundle.
 *
 * The encoding is nine numbers per row, because nine numbers is all a [Schedule] is; the alternative
 * was adding a parceling plugin to the build for the sake of one screen. Rows are separated by `;` and
 * fields by `,`, which no user text can reach, since no strings are stored. Anything malformed on the
 * way back is dropped rather than trusted: a draft that cannot be read is a draft that was never
 * made, and Save would have had to be pressed again anyway.
 */
private val DraftSaver = Saver<List<Schedule>, String>(
    save = { rows ->
        rows.joinToString(";") {
            "${it.id},${it.medId},${it.kind.code},${it.hour},${it.minute},${it.weekdays}," +
                "${it.everyDays},${it.anchorDay},${if (it.enabled) 1 else 0}"
        }
    },
    restore = { text ->
        if (text.isEmpty()) emptyList() else text.split(";").mapNotNull { row ->
            val f = row.split(",").map { it.toLongOrNull() }
            if (f.size < 9 || f.any { it == null }) return@mapNotNull null
            Schedule(
                id = f[0]!!, medId = f[1]!!, kind = Kind.of(f[2]!!.toInt()),
                hour = f[3]!!.toInt(), minute = f[4]!!.toInt(), weekdays = f[5]!!.toInt(),
                everyDays = f[6]!!.toInt(), anchorDay = f[7]!!, enabled = f[8]!! != 0L,
            )
        }
    },
)

/**
 * The ids of schedules the person deleted in the editor but has not committed yet. It travels in the
 * same saved-state bundle as [DraftSaver] for the same reason: losing it while the phone turns would
 * quietly bring back rows that were deliberately removed, and the person would press Save believing
 * the list they had just cut down was still cut down. It is encoded as digits and commas rather than
 * handed to the default saver, which takes whatever it is given and fails later in the system, with
 * nothing naming this screen in the stack.
 */
private val IdListSaver = Saver<List<Long>, String>(
    save = { ids -> ids.joinToString(",") },
    restore = { text ->
        if (text.isEmpty()) emptyList() else text.split(",").mapNotNull { it.toLongOrNull() }
    },
)

/**
 * The card with the controls out. Every tap lands in a copy of the schedules; the database is not
 * touched until the person presses Save, and Cancel walks away with nothing written. That is the
 * whole point of the button: it is the line between "I was looking" and "I changed my dose", and it
 * gives the change a moment to be read before it takes effect.
 */
@Composable
private fun MedEditor(
    med: Med,
    start: List<Schedule>,
    onCancel: () -> Unit,
    onSave:
        (name: String, note: String, rows: List<Schedule>, removed: List<Long>, photos: PhotoEdit) -> Unit,
) {
    // Keyed by the medication and written into the saved-state bundle, not plain `remember`. The
    // screen is rebuilt under the person whenever the phone turns, the theme flips, or the system font
    // size changes; a name retyped from scratch after that is a change that does not get finished. The
    // key is what keeps this honest across two cards in a row: open the editor on one medication and
    // then another, and the second must not inherit the first one's half-typed text.
    var name by rememberSaveable(med.id) { mutableStateOf(med.name) }
    var note by rememberSaveable(med.id) { mutableStateOf(med.note) }
    var rows by rememberSaveable(med.id, stateSaver = DraftSaver) { mutableStateOf(start) }
    var removed by rememberSaveable(med.id, stateSaver = IdListSaver) {
        mutableStateOf<List<Long>>(emptyList())
    }

    // ---- photographs ---------------------------------------------------------------------
    //
    // The same promise the rest of this sheet makes: nothing is on the phone until Save. A picture
    // taken here therefore waits as a file in the app's private cache, and only its path is kept across
    // a rebuild of this screen. That matters more for a photograph than for a name: a half-typed name
    // lost is annoying, while a picture of a new bottle of pills lost means walking back to the bottle,
    // and nobody makes that trip twice.
    //
    // One picture can be waiting at a time. That is not a shortcut - the camera is a full-screen
    // visitor from another app, and nobody is photographing two things at once.
    var shotPath by rememberSaveable(med.id) { mutableStateOf<String?>(null) }
    var shotSlot by rememberSaveable(med.id) { mutableIntStateOf(-1) }
    var clearedShots by rememberSaveable(med.id, stateSaver = IdListSaver) {
        mutableStateOf<List<Long>>(emptyList())
    }
    val clearedSlots = clearedShots.map { it.toInt() }
    var photoMessage by remember { mutableStateOf<String?>(null) }

    // Which pictures already exist, so each one can be offered as "take another" instead of pretending
    // to be empty. Read from the store, and looked at again whenever a picture changes anywhere.
    val pictureRevision = PillPhotos.revision.intValue
    var kept by remember(med.id) { mutableStateOf<List<Int>>(emptyList()) }
    LaunchedEffect(med.id, pictureRevision) {
        kept = withContext(Dispatchers.IO) { App.active.photoSlots(med.id) }
    }

    val context = LocalContext.current

    val camera = rememberLauncherForActivityResult(ActivityResultContracts.TakePicture()) { taken ->
        // The camera has answered, so the pass on the lock is withdrawn: from here on, putting the app
        // away shuts the log again the way it always did.
        App.endCameraTrip()
        val path = shotPath
        val slot = shotSlot
        if (path == null || slot < 0) return@rememberLauncherForActivityResult
        if (!taken || File(path).length() <= 0L) {
            // The back button, or a shutter that was never pressed. Nothing is saved, and the empty
            // frame goes with the visit that came to nothing.
            PillPhotos.discardDraft(path)
            shotPath = null
            shotSlot = -1
            photoMessage = if (taken)
                "The camera closed without handing anything over. Nothing was saved." else null
            return@rememberLauncherForActivityResult
        }
        // Otherwise the camera's frame is now in the draft file, and nothing else happens here. Turning
        // it into the picture this app keeps belongs to the effect below: this answer arrives once, on
        // the way back from another app, while the screen it was delivered to can be rebuilt after it -
        // a rotation, or the phone putting this away and bringing it back. Work tied to this callback
        // could be cancelled by exactly that, leaving a draft holding the camera's own file, several
        // megabytes of it with the coordinates still written in, and nothing left intending to fix it.
    }

    // Shrinking the frame and dropping the camera's metadata is real work, so it happens away from the UI
    // thread, and what is left in the draft file afterwards is this app's own small picture rather than
    // the camera's original. Keyed on the draft path, so it runs once per picture - and runs again, on
    // purpose, after this screen is rebuilt over a draft that never got finished with.
    LaunchedEffect(shotPath) {
        val path = shotPath ?: return@LaunchedEffect
        if (PillPhotos.isReady(path)) return@LaunchedEffect
        val ready = withContext(Dispatchers.IO) { PillPhotos.writePrepared(File(path)) }
        if (ready == null) {
            PillPhotos.discardDraft(path)
            shotPath = null
            shotSlot = -1
            photoMessage = "That was not something this phone could read as a picture. " +
                "Nothing was saved."
        } else {
            photoMessage = null
        }
    }

    fun askCamera(slot: Int) {
        // A second shot replaces whatever was waiting; a picture nobody pressed Save on has no business
        // sitting in the cache until the sweep gets round to it.
        shotPath?.let { PillPhotos.discardDraft(it) }
        val draft = runCatching { PillPhotos.newDraft(context) }.getOrNull()
        if (draft == null) {
            photoMessage = "This phone would not say where to put a picture. Nothing was saved."
            return
        }
        shotSlot = slot
        shotPath = draft.path
        // Handing the phone to the camera app stops this window, and re-locking the log at that moment
        // meant coming back through a fingerprint prompt to an empty screen: the lock card replaces the
        // editor, so the times being typed and the picture that was just taken went missing together.
        // Nobody is safer for that - it is a camera that swallows photographs - so the log is told to
        // stay open for the trip, and the trip is over the moment the camera answers.
        App.expectCameraTrip()
        if (runCatching { camera.launch(draft.uri) }.isFailure) {
            App.endCameraTrip()
            draft.discard()
            shotPath = null
            shotSlot = -1
            photoMessage = "There is no camera app on this phone to ask."
        }
    }

    // Index-patched, not id-patched: a time added in this panel has no id yet, and several of them
    // would otherwise share the placeholder and be edited together.
    fun patchAt(index: Int, f: (Schedule) -> Schedule) {
        rows = rows.mapIndexed { i, s -> if (i == index) f(s) else s }
    }

    // A photograph filed under a time has to be asked to come along when that time is moved, or the
    // eight o'clock pills would be left sitting in a drawer labelled nine and the nine o'clock reminder
    // would show nothing at all.
    val moved = rows.mapNotNull { s ->
        if (s.id == 0L || s.kind != Kind.TIMED) return@mapNotNull null
        val before = start.firstOrNull { it.id == s.id } ?: return@mapNotNull null
        val from = PillPhotos.slotOf(before.hour * 60 + before.minute)
        val to = PillPhotos.slotOf(s.hour * 60 + s.minute)
        if (from == to) null else Pair(from, to)
    }

    val dirty = rows != start || removed.isNotEmpty() || name != med.name || note != med.note ||
        shotPath != null || clearedShots.isNotEmpty() || moved.isNotEmpty()

    // Whether a picture that is waiting here is still the camera's own frame rather than a picture this
    // app has made. While that is being put right, Save is held: it is the one button that would have
    // committed the frame as it stands, and what it promises to keep is the small plain picture, not
    // several megabytes with the camera's notes - including where the photo was taken - still attached.
    val photoSettled = shotPath?.let { PillPhotos.isReady(it) } ?: true

    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Text(
            "Editing",
            style = MaterialTheme.typography.labelLarge,
            fontWeight = FontWeight.Bold,
            color = MaterialTheme.colorScheme.primary,
        )
        OutlinedTextField(
            value = name,
            onValueChange = { name = it },
            label = { Text("Name") },
            // Not required here: the medication already has a name, and an empty box keeps it. That
            // difference is worth writing down, because the add form does require one.
            supportingText = { Text("optional - blank keeps the name you have", style = MaterialTheme.typography.labelSmall) },
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
        )
        OutlinedTextField(
            value = note,
            onValueChange = { note = it },
            label = { Text("Note") },
            supportingText = { Text("optional", style = MaterialTheme.typography.labelSmall) },
            modifier = Modifier.fillMaxWidth(),
        )

        // One photograph for the medication as a whole. This is the one every reminder for it can show,
        // and the one a person takes when there is only ever one thing in the bottle.
        PhotoEditor(
            medId = med.id,
            slot = PillPhotos.MED_SLOT,
            title = "Photo of these pills",
            caption = "Optional. Shown beside this medication wherever it is written down, and beside " +
                "any of its times that has no photo of its own.",
            kept = PillPhotos.MED_SLOT in kept,
            waiting = shotPath,
            waitingFor = shotSlot,
            removed = PillPhotos.MED_SLOT in clearedShots.map { it.toInt() },
            onTake = { askCamera(PillPhotos.MED_SLOT) },
            onRemove = {
                clearedShots = (clearedShots + PillPhotos.MED_SLOT.toLong()).distinct()
                shotPath = null
                shotSlot = -1
            },
            onUndoRemove = { clearedShots = clearedShots.filter { it != PillPhotos.MED_SLOT.toLong() } },
        )
        Text(
            "A photo stays on this phone, in the same locked place as the rest of this app. It is not " +
                "in the spreadsheet History exports, and it goes away when the medication does.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )

        if (rows.isEmpty()) {
            Text(
                "Nothing on this medication yet. Add a time below.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        rows.forEachIndexed { index, s ->
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                HorizontalDivider()
                Text(
                    if (s.kind == Kind.WAKE) "One hour after you unlock"
                    else fmtHourMinute(s.hour, s.minute),
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                )
                if (s.kind == Kind.TIMED) {
                    TimeStepper(hour = s.hour, minute = s.minute) { h, m ->
                        patchAt(index) { it.copy(hour = h, minute = m) }
                    }
                }
                DayPicker(weekdays = s.weekdays) { days -> patchAt(index) { it.copy(weekdays = days) } }
                RepeatPicker(everyDays = s.everyDays) { n ->
                    patchAt(index) {
                        it.copy(everyDays = n, anchorDay = today().toEpochDay())
                    }
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        if (s.enabled) "On" else "Off",
                        style = MaterialTheme.typography.bodyMedium,
                        color = if (s.enabled) MaterialTheme.colorScheme.onSurface
                        else MaterialTheme.colorScheme.error,
                    )
                    Switch(
                        checked = s.enabled,
                        onCheckedChange = { on -> patchAt(index) { it.copy(enabled = on) } },
                    )
                    Spacer(modifier = Modifier.weight(1f))
                    TextButton(onClick = {
                        if (s.id != 0L) removed = removed + s.id
                        rows = rows.filterIndexed { i, _ -> i != index }
                    }) { Text("remove") }
                }
                // When this row will actually ask, in words, under the row that decides it. This screen is
                // the one people use - a time being moved, a day being turned off - and it used to say
                // nothing at all: writing 6:44 pm at 19:20 here promised a moment that today could no
                // longer deliver, the day closed with that time logged as never answered, and the only
                // proof had been a log line nobody reads. The New-medication sheet has said it out loud
                // since 0.1.4-alpha; a half-truth in one of the two places is still a half-truth.
                if (s.kind == Kind.TIMED) {
                    val (askWords, askBad) = firstAskWords(s)
                    Text(
                        askWords,
                        style = MaterialTheme.typography.bodySmall,
                        color = if (askBad) MaterialTheme.colorScheme.error
                        else MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                // A photo of one time's pills is offered once that time exists, because a picture is
                // filed under the time of day and a time still being typed has nothing to be filed
                // under yet. The after-wake bundle never gets one of its own: its minute is whatever
                // the phone did when it was first picked up, so it always wears the medication's photo.
                //
                // Taking a time away deliberately leaves its picture alone. It is a photograph of pills,
                // not of a line in a schedule: if that hour is put back - and a prescription being
                // changed back is the most likely reason of all - the picture is simply there again,
                // where it belongs.
                if (s.kind == Kind.TIMED) {
                    val slot = PillPhotos.slotOf(s.hour * 60 + s.minute)
                    if (s.id != 0L) {
                        PhotoEditor(
                            medId = med.id,
                            slot = slot,
                            title = "Photo for ${fmtHourMinute(s.hour, s.minute)}",
                            caption = "Only if the pills at this time look different from the others.",
                            kept = slot in kept,
                            waiting = shotPath,
                            waitingFor = shotSlot,
                            removed = slot in clearedSlots,
                            onTake = { askCamera(slot) },
                            onRemove = {
                                clearedShots = (clearedShots + slot.toLong()).distinct()
                                shotPath = null
                                shotSlot = -1
                            },
                            onUndoRemove = { clearedShots = clearedShots.filter { it != slot.toLong() } },
                        )
                    } else if (slot in kept) {
                        Text(
                            "There is a photo on this time.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
        }
        TextButton(onClick = {
            rows = rows + Schedule(
                id = 0L,
                medId = med.id,
                kind = Kind.TIMED,
                hour = 8,
                minute = 0,
                weekdays = Schedule.ALL_DAYS,
                everyDays = 1,
                anchorDay = today().toEpochDay(),
            )
        }) { Text("Add a time") }
        photoMessage?.let {
            Text(
                it,
                style = MaterialTheme.typography.bodySmall,
                fontWeight = FontWeight.Bold,
                color = MaterialTheme.colorScheme.error,
            )
        }
        if (moved.any { it.first in kept }) {
            Text(
                "Moving a time takes its photo with it.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Text(
            when {
                !photoSettled -> "Getting that photo ready. Nothing has changed on the phone yet."
                dirty -> "Not saved yet. Nothing has changed on the phone until you press Save."
                else -> "Nothing changed."
            },
            style = MaterialTheme.typography.bodySmall,
            fontWeight = if (dirty || !photoSettled) FontWeight.Bold else FontWeight.Normal,
            color = if (dirty) MaterialTheme.colorScheme.error
            else MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(
                onClick = {
                    onSave(
                        name, note, rows, removed,
                        // A time being moved and a photo being removed from that same time in the same
                        // Save is a rare pair of intentions; the removal was the later thought, so it
                        // wins and nothing is carried across to the new hour.
                        PhotoEdit(shotSlot, shotPath, clearedSlots, moved.filterNot { it.first in clearedSlots }),
                    )
                },
                enabled = dirty && photoSettled,
            ) {
                Text("Save")
            }
            OutlinedButton(onClick = {
                // Cancel means cancel for a photograph too: the draft is thrown away rather than left
                // sitting in a corner of this phone with nothing pointing at it.
                PillPhotos.discardDraft(shotPath)
                onCancel()
            }) { Text("Cancel") }
        }
    }
}

/**
 * The controls for one photograph: a medication's own, or one time of day's.
 *
 * Kept small and dull on purpose. One button opens the camera and the picture it hands back is shown
 * straight away, because somebody photographing a blister pack at a kitchen counter is not going to
 * remember whether the app accepted it. What appears here is a *draft* and says so in the same words as
 * the rest of the sheet - nothing at all is on the phone until Save, which is what makes Cancel mean
 * something.
 */
@Composable
private fun PhotoEditor(
    medId: Long,
    slot: Int,
    title: String,
    caption: String,
    kept: Boolean,
    waiting: String?,
    waitingFor: Int,
    removed: Boolean,
    onTake: () -> Unit,
    onRemove: () -> Unit,
    onUndoRemove: () -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    val revision = PillPhotos.revision.intValue

    // A picture that has been taken but not saved is read back out of the draft file, so what is shown
    // here is exactly the bytes Save would keep - including the fact that the camera's copy, with its
    // full size and its metadata, has already been thrown away.
    var draft by remember(waiting) { mutableStateOf<ImageBitmap?>(null) }
    LaunchedEffect(waiting, revision) { draft = waiting?.let { PillPhotos.imageOfDraft(it) } }
    val pending = waiting != null && waitingFor == slot

    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(title, style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.Bold)
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            val taken = draft
            when {
                pending && taken != null -> Image(
                    bitmap = taken,
                    contentDescription = "the photo you have just taken",
                    modifier = Modifier.size(64.dp).clip(RoundedCornerShape(10.dp)),
                )
                pending -> Box(
                    modifier = Modifier.size(64.dp).clip(RoundedCornerShape(10.dp))
                        .background(scheme.surfaceVariant),
                    contentAlignment = Alignment.Center,
                ) { Text("…", style = MaterialTheme.typography.titleMedium) }
                removed -> Box(
                    modifier = Modifier.size(64.dp).clip(RoundedCornerShape(10.dp))
                        .background(scheme.surfaceVariant),
                    contentAlignment = Alignment.Center,
                ) { Text("gone", style = MaterialTheme.typography.labelSmall) }
                kept -> PillPhoto(
                    medId = medId,
                    slot = slot,
                    size = 64.dp,
                    contentDescription = "the photo kept on this phone",
                )
                else -> Box(
                    modifier = Modifier.size(64.dp).clip(RoundedCornerShape(10.dp))
                        .background(scheme.surfaceVariant)
                        .border(1.dp, scheme.outlineVariant, RoundedCornerShape(10.dp)),
                )
            }
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    when {
                        pending -> "Taken, and not saved yet."
                        removed -> "Photo removed. The times are untouched - this only ever changes " +
                            "the picture. Press Save to finish."
                        kept -> "Kept on this phone. Taking another replaces it."
                        else -> caption
                    },
                    style = MaterialTheme.typography.bodySmall,
                    fontWeight = if (pending || removed) FontWeight.Bold else FontWeight.Normal,
                    color = if (pending || removed) scheme.error else scheme.onSurfaceVariant,
                )
                Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    AssistChip(onClick = onTake, label = {
                        Text(
                            when {
                                pending || removed -> "Take it again"
                                kept -> "Another photo"
                                else -> "Take a photo"
                            },
                        )
                    })
                    // Wording matters more here than anywhere else on this screen: "remove" sits inside
                    // a card that is otherwise full of times you can remove. It says what it removes.
                    if (kept && !removed) {
                        TextButton(onClick = onRemove) { Text("remove photo") }
                    }
                    if (removed) {
                        TextButton(onClick = onUndoRemove) { Text("put the photo back") }
                    }
                }
            }
        }
    }
}
