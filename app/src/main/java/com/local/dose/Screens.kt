package com.local.dose

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Info
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import android.os.SystemClock
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp

/**
 * Every screen in the app lives in this file: lock gate, today, meds, history, settings. There is no
 * navigation graph and no viewmodel layer - the state is one SQLite row set and the actions are
 * direct calls into [Engine], so a screen is a function of (rows, callbacks) and nothing else.
 */

@Composable
fun LockCard(message: String, onUnlock: () -> Unit) {
    val context = LocalContext.current
    Column(
        modifier = Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(28.dp),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text("Dose", style = MaterialTheme.typography.headlineMedium)
        Spacer(Modifier.height(6.dp))
        Text(
            "Your medication log is encrypted. Nothing in it is readable until you authenticate.",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        if (message.isNotBlank()) {
            Spacer(Modifier.height(18.dp))
            Text(message, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.error)
        }
        Spacer(Modifier.height(26.dp))
        Button(onClick = onUnlock, modifier = Modifier.fillMaxWidth()) { Text("Unlock") }
        Spacer(Modifier.height(6.dp))
        TextButton(onClick = { context.startActivity(securitySettingsIntent()) }) {
            Text("Security settings")
        }
    }
}

/**
 * Today. The only screen that has to be usable while half-awake, so the whole answer is reachable
 * with two taps and no keyboard: the medications are listed with their state, and "Taken all" is one
 * button. A reason is optional and asked for afterwards, never before - a prompt that needs typing at
 * 07:15 is a prompt that gets ignored.
 */
@Composable
fun TodayScreen(
    rows: List<DueRow>,
    carried: List<DueRow>,
    nextAlarm: Long,
    ladderAt: Long,
    onAnswer: (DueRow, State) -> Unit,
    onUndo: (DueRow) -> Unit,
    onTakenAll: () -> Unit,
    onSkipAll: () -> Unit,
) {
    Column(
        modifier = Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Text(
            fmtDayHeading(System.currentTimeMillis()),
            style = MaterialTheme.typography.titleLarge,
            fontWeight = FontWeight.SemiBold,
        )
        val pending = rows.count { it.state == State.PENDING }
        val taken = rows.filter { it.state == State.TAKEN }
        val skipped = rows.filter { it.state == State.SKIPPED }
        // Both of these are stored as MISSED and they are not the same fact: a dose the person said
        // they did not take is an answer, a dose the app stopped asking about is the absence of one.
        // Only the first may be shown as settled, so the day-end's own rows carry NO_ANSWER_NOTE and
        // are counted separately all the way down to the card that goes green.
        val notTaken = rows.filter { it.state == State.MISSED && it.reason != NO_ANSWER_NOTE }
        val unanswered = rows.filter { it.state == State.MISSED && it.reason == NO_ANSWER_NOTE }
        // Nothing left asking, which is not the same claim as "the day has closed" - with the day ending
        // at the next wake-up, 16:45 is well inside today and will see more doses before it ends.
        val nothingLeftAsking = rows.isNotEmpty() && pending == 0

        if (nothingLeftAsking) {
            DayVerdictCard(taken, skipped, notTaken, unanswered)
        } else {
            Text(
                when {
                    rows.isEmpty() -> "Nothing scheduled today."
                    unanswered.isNotEmpty() ->
                        "${unanswered.size} ${if (unanswered.size == 1) "dose has" else "doses have"} gone " +
                        "by with no answer. If you took ${if (unanswered.size == 1) "it" else "them"}, put " +
                        "that on the list below - nothing will ask about them again today."
                    else -> "$pending still waiting."
                },
                style = MaterialTheme.typography.bodyMedium,
                color = if (pending > 0 || unanswered.isNotEmpty()) MaterialTheme.colorScheme.error
                else MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }

        // Hidden once nothing is waiting: the store only answers slots that are still waiting, so past
        // that point these are controls that can do nothing, and a control that can do nothing on the
        // one screen a person reads half-awake is a trap rather than a shortcut.
        if (pending > 0) {
            BulkAnswer(pending, onTakenAll, onSkipAll)
        }

        HorizontalDivider(Modifier.padding(vertical = 4.dp))

        if (rows.isEmpty()) {
            Text(
                "Add a medication on the Meds tab. Everything you add is due by default when you " +
                    "unlock in the morning - you only touch the schedule if a pill needs a clock time " +
                    "or certain weekdays.",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        rows.forEach { row -> RowCard(row, onAnswer, onUndo) }

        // In the "close my day when I next wake up" mode a dose belonging to yesterday is still being
        // asked about, and its notification opens this screen. Answering it has to be possible here:
        // a reminder with nowhere on the Today list to put its answer is a dead end, and the person
        // would have to find the calendar mid-nag to make the noise stop.
        if (carried.isNotEmpty()) {
            Spacer(Modifier.height(10.dp))
            Text(
                "From before today - still asking",
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.error,
            )
            Text(
                "These belong to an earlier day and are still waiting on you. Answer them the same " +
                    "way as the rest, or fix them later in History.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            carried.forEach { row -> RowCard(row, onAnswer, onUndo) }
        }

        Spacer(Modifier.height(8.dp))
        Text(
            listOfNotNull(
                if (nextAlarm > 0) "Next alarm: ${fmtWhen(nextAlarm)}" else "No alarm armed",
                // A nag exists to chase a dose that has not been answered, so once the day is answered
                // there is no honest nag to report - and the ladder's stored next moment is not cleared
                // by the last tap, only by the next time it fires. Printing it anyway would put
                // "Next nag: 8:40 pm" directly under a card saying the day is finished.
                if (ladderAt > 0 && pending > 0 && ladderAt > System.currentTimeMillis())
                    "Next nag: ${fmtWhen(ladderAt)}" else null,
            ).joinToString("   ·   "),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}
/**
 * An answer that has been tapped but not yet written.
 *
 * `at` is not decoration: it is stamped when the answer button is hit, and the confirm below refuses
 * to do anything until [CONFIRM_HOLD_MS] later. A mis-tap is nearly always two impacts from one
 * finger, and the second of them is exactly the tap a confirmation exists to catch - a person who
 * means it takes far longer than that to move to a button and press it again.
 */
private class Arm(val state: State, val undo: Boolean, val at: Long = SystemClock.elapsedRealtime())

/** How long the confirm holds off after its answer button was tapped. */
private const val CONFIRM_HOLD_MS = 300L

/** True while a confirm tap is being refused. */
private fun tooFast(a: Arm): Boolean = SystemClock.elapsedRealtime() - a.at < CONFIRM_HOLD_MS

/** The word this app puts on a state. `MISSED` is called "not taken" here because that is what the
 *  person means when they press it; the internal name only survives where it is a machine's guess. */
private fun word(state: State): String = when (state) {
    State.TAKEN -> "taken"
    State.SKIPPED -> "skipped"
    State.MISSED -> "not taken"
    State.PENDING -> "waiting"
}

/**
 * Whether the state on this row was said by a person. The day-end marking a dose off is not an answer,
 * and treating it as one would hide the three buttons on the rows that most need them: a dose the app
 * guessed at has to stay editable, including so it can be agreed with.
 */
private fun answered(row: DueRow): Boolean =
    row.state != State.PENDING && !(row.state == State.MISSED && row.reason == NO_ANSWER_NOTE)

/**
 * One line saying what is on the record for this dose right now.
 *
 * A dose somebody has said they did not take gets the two words and nothing else. It used to read
 * "not taken - due 3:43 am", and the time did more harm than good: "due" pointed at an hour that
 * passed hours ago, and a wake dose's slot is the moment the phone happened to unlock - so the line
 * offered a number that was neither when the dose was due in any useful sense nor when the answer was
 * given, and it read as an accusation instead of a fact. The taken and skipped lines keep their
 * clocks because "when did I take it" is a question a person actually asks.
 *
 * A line the day-close wrote must not say "not taken" either. That sentence belongs to the person - it
 * is what they mean when they press the button - and the app putting it on a dose silently turns a
 * blank into a statement about a pill, which is the one thing this log exists to avoid. It says who
 * wrote the line instead, which is also the hint that the buttons below can still change it.
 */
private fun stateLine(row: DueRow): String = when (row.state) {
    State.PENDING -> fmtClock(row.dueAt)
    State.TAKEN -> "taken ${fmtClock(row.answeredAt ?: row.dueAt)}"
    State.SKIPPED -> "skipped ${fmtClock(row.answeredAt ?: row.dueAt)}"
    State.MISSED -> if (row.reason == NO_ANSWER_NOTE)
        "nobody answered? the app wrote this, not you"
    else "not taken"
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun RowCard(
    row: DueRow,
    onAnswer: (DueRow, State) -> Unit,
    onUndo: (DueRow) -> Unit,
) {
    // Nothing in this card writes to the log any more. Tapping an answer arms it, and only a second,
    // deliberate tap on the strip below writes it. Before this, the first tap committed: an elbow, a
    // pocket, or a thumb that landed on the wrong row recorded a dose that was never taken - and the
    // dose the person actually took went unrecorded, which is the same mistake wearing the opposite
    // face. Keyed on the row's own state, so if anything else changes the row underneath (a reload,
    // another device's sync) the armed question cannot survive to be confirmed against it.
    var arm by remember(row.medId, row.dueAt, row.state) { mutableStateOf<Arm?>(null) }
    val current = if (answered(row)) row.state else null
    val offered = listOf(State.TAKEN, State.SKIPPED, State.MISSED).filter { it != current }

    Column(
        modifier = Modifier.fillMaxWidth().padding(vertical = 6.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            // The photograph of these particular pills, at the moment the person is being asked about
            // them. This is the whole reason the feature exists: "Metformin 500" is a thing you have to
            // read and recognise, and a picture of a white oval is a thing you just look at. Draws
            // nothing when no picture was taken, so nothing on this screen moves.
            PillPhotoForDose(row = row, size = 44.dp)
            Text(
                row.medName,
                style = MaterialTheme.typography.bodyLarge,
                modifier = Modifier.weight(1f, fill = false),
            )
            Text(
                stateLine(row),
                style = MaterialTheme.typography.bodySmall,
                color = when {
                    row.state == State.PENDING -> MaterialTheme.colorScheme.error
                    // A dose the person said they did not take is an answer, not a fault. Only the
                    // ones nobody ever answered get shouted at.
                    row.reason == NO_ANSWER_NOTE -> MaterialTheme.colorScheme.error
                    else -> MaterialTheme.colorScheme.primary
                },
            )
        }
        if (row.reason?.isNotBlank() == true && row.reason != NO_ANSWER_NOTE) {
            Text(
                "\u201c${row.reason}\u201d",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }

        // All three answers, always. Two buttons cannot record "not taken", and a row that has already
        // been answered used to have no way back at all - which is precisely the complaint that sent a
        // mis-tap to the log permanently. Anything already said by the person is dropped from the row
        // (it is on the line above) and offered as a change below it.
        // FlowRow rather than a plain Row: on a narrow phone three labelled buttons do not fit side by
        // side, and a clipped "Not take…" on the one control that must be read correctly is worse than
        // the second line it costs.
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            offered.forEach { s ->
                val label = when (s) {
                    State.TAKEN -> "Taken"
                    State.SKIPPED -> "Skipped"
                    else -> "Not taken"
                }
                // The ordinary answer on an open dose is "Taken", so it keeps the solid button; once
                // something is logged every remaining option is a correction and looks like one.
                when {
                    current == null && s == State.TAKEN ->
                        Button(onClick = { arm = Arm(s, false) }) { Text(label) }
                    current == null ->
                        OutlinedButton(onClick = { arm = Arm(s, false) }) { Text(label) }
                    else ->
                        TextButton(onClick = { arm = Arm(s, false) }) { Text(label) }
                }
            }
            if (row.state != State.PENDING) {
                // The way back from an accidental answer. It goes to waiting rather than to any of the
                // three words, because "I have not taken it yet, it is still in the bottle" is not the
                // same statement as "I am not taking it" - and only waiting keeps the alarm honest
                // about asking again.
                TextButton(onClick = { arm = Arm(row.state, true) }) { Text("Back to waiting") }
            }
        }

        arm?.let { a ->
            Spacer(Modifier.height(4.dp))
            val ask = if (a.undo) {
                "Take the answer off ${row.medName}? It goes back to waiting, and the log stops saying " +
                    "${stateLine(row)}."
            } else if (answered(row)) {
                "${row.medName} is logged as ${word(row.state)}. Change it to ${word(a.state)}?"
            } else {
                "Log ${row.medName} as ${word(a.state)}, for the ${fmtClock(row.dueAt)} dose?"
            }
            ConfirmBar(
                ask = ask,
                yes = if (a.undo) "Yes, take it back" else "Yes, ${word(a.state)}",
                onYes = {
                    if (tooFast(a)) return@ConfirmBar
                    arm = null
                    if (a.undo) onUndo(row) else onAnswer(row, a.state)
                },
                onCancel = { arm = null },
            )
        }
    }
}

/**
 * The question an armed answer becomes, with the two ways out of it.
 *
 * The strip repeats the word being recorded instead of a bare "Confirm": two taps later, half-asleep,
 * "Yes" does not tell anyone what they are agreeing to. Cancel sits on the left because the strip is
 * always below the button that armed it, and a finger that slides off "Taken" travels down and to the
 * left.
 */
@Composable
private fun ConfirmBar(ask: String, yes: String, onYes: () -> Unit, onCancel: () -> Unit) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .background(MaterialTheme.colorScheme.surfaceVariant)
            .padding(10.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Text(ask, style = MaterialTheme.typography.bodyMedium)
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            TextButton(onClick = onCancel) { Text("Cancel") }
            Button(onClick = onYes) { Text(yes) }
        }
    }
}

/**
 * "Taken all" and "Skip all" and the confirmation each one needs.
 *
 * A single tap here records every dose still waiting today, which makes it the most destructive
 * control in the app - an elbow on a table can log a whole day of pills nobody swallowed. It carries
 * the count and the word so the confirm says what it will do rather than just asking. There is
 * deliberately no "not taken all": that phrase would mark a day of doses as missed in one press, and
 * the three answer buttons on each row already do it one honest decision at a time.
 */
@Composable
private fun BulkAnswer(pending: Int, onTakenAll: () -> Unit, onSkipAll: () -> Unit) {
    var arm by remember(pending) { mutableStateOf<Arm?>(null) }
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Button(onClick = { arm = Arm(State.TAKEN, false) }, modifier = Modifier.weight(1f)) {
            Text("Taken all")
        }
        OutlinedButton(
            onClick = { arm = Arm(State.SKIPPED, false) },
            modifier = Modifier.weight(1f),
        ) { Text("Skip all") }
    }
    arm?.let { a ->
        Spacer(Modifier.height(4.dp))
        ConfirmBar(
            ask = "Mark all $pending ${if (pending == 1) "dose" else "doses"} still waiting today as " +
                "${word(a.state)}? They are logged now, at ${fmtClock(System.currentTimeMillis())}.",
            yes = "Yes, all of them",
            onYes = {
                if (tooFast(a)) return@ConfirmBar
                arm = null
                if (a.state == State.TAKEN) onTakenAll() else onSkipAll()
            },
            onCancel = { arm = null },
        )
    }
}

/**
 * The card that replaces the summary line once nothing is left waiting.
 *
 * It used to be impossible to see at a glance that the day was finished, and every attempt at fixing
 * that had the same failure mode: a dose the day-end marked off is not an answer, it is the app giving
 * up, so a green tick on a day containing one would claim something the app does not know.
 *
 * It then got caught claiming something else. Somebody who pressed "Not taken" watched the row change
 * under their finger, and the card above it stayed green with its tick and said "All done for today",
 * because the only thing that could take the tick away was a dose nobody had answered. But nothing was
 * left to ask, sure - that is not what a tick on a medication list means. It means nothing was missed.
 * So a dose a person has just said they did not take pulls the tick away as hard as an unanswered one
 * does, and the card is amber for both, with different words: only a day where every dose was taken or
 * deliberately skipped gets the green.
 */
@Composable
private fun DayVerdictCard(
    taken: List<DueRow>,
    skipped: List<DueRow>,
    notTaken: List<DueRow>,
    unanswered: List<DueRow>,
) {
    val clear = unanswered.isEmpty() && notTaken.isEmpty()
    // Which set of hand-picked greens to use. Asked of the colours actually being drawn rather than of
    // the phone: since Setup can be told to stay dark on a phone set light, the two can now disagree, and
    // this sheet would be a pale green carrying the ink mixed for a night screen. What does not come from
    // the theme is the pair of colours itself - the verdict is carried by the sheet, so it is fixed by
    // hand for each look instead of riding along with one; see [Look].
    val dark = MaterialTheme.colorScheme.looksDark()
    // Dark greens/hazels, then the light-theme equivalents; the sheet colour carries the verdict and
    // the text on it stays readable in both, which is what "at a glance" has to be made of.
    val sheet = if (clear) (if (dark) Color(0xFF0F3A21) else Color(0xFFE6F6EA))
    else (if (dark) Color(0xFF3A3110) else Color(0xFFFBF2DC))
    val ink = if (clear) (if (dark) Color(0xFFBCE9C6) else Color(0xFF13472A))
    else (if (dark) Color(0xFFEAD9A8) else Color(0xFF4B3A0F))
    val inkSoft = if (clear) (if (dark) Color(0xFF92CBA3) else Color(0xFF3F6B51))
    else (if (dark) Color(0xFFC4B487) else Color(0xFF6E5C33))
    // An unanswered dose is the louder fact, so when the day has both it is the unanswered one that
    // gets explained. What is listed underneath carries the rest.
    // Never a word about deadlines or times that ran out. The green means what a tick on a medication
    // list means; the amber says which kind of not-clear this is, in the same number of lines.
    val head = when {
        clear -> "All done for today"
        unanswered.isNotEmpty() -> "Questions nobody answered today"
        else -> "Today is answered, not clear"
    }
    val sub = when {
        clear -> "Nothing more is scheduled for today."
        unanswered.isNotEmpty() ->
            "Nobody said anything about these. That is not the same as not taking them - put it " +
            "right below if it is wrong."
        else -> "Every dose has an answer, but not every dose happened."
    }

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(16.dp))
            .background(sheet)
            .semantics {
                contentDescription = head +
                    when {
                        unanswered.isNotEmpty() -> ", ${unanswered.size} never answered"
                        notTaken.isNotEmpty() -> ", ${notTaken.size} not taken"
                        else -> ""
                    }
            }
            .padding(14.dp),
        verticalAlignment = Alignment.Top,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        // A checkmark on the amber card would be read as a tick even by someone not reading the words,
        // and the whole point of the card is what is readable without reading.
        Icon(if (clear) Icons.Default.Check else Icons.Default.Info, null, tint = ink)
        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(
                head,
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold,
                color = ink,
            )
            Text(sub, style = MaterialTheme.typography.bodySmall, color = inkSoft)
            if (taken.isNotEmpty()) {
                Spacer(Modifier.height(4.dp))
                Text("Taken: " + taken.joinToString { "${it.medName} ${fmtClock(it.answeredAt ?: it.dueAt)}" },
                    style = MaterialTheme.typography.bodyMedium, color = ink)
            }
            if (skipped.isNotEmpty()) {
                Text("Skipped: " + skipped.joinToString { "${it.medName} ${fmtClock(it.answeredAt ?: it.dueAt)}" },
                    style = MaterialTheme.typography.bodyMedium, color = ink)
            }
            if (notTaken.isNotEmpty()) {
                // Names, no clock. The line beside it prints the moment a dose was taken and the one
                // below prints the slot nobody answered, so a time here would be read either as when
                // somebody decided or as a deadline - and a dose that did not happen has neither.
                Text("Not taken: " + notTaken.joinToString { it.medName },
                    style = MaterialTheme.typography.bodyMedium, color = ink)
            }
            if (unanswered.isNotEmpty()) {
                // Named and timed, because the only useful reaction is knowing which pill it was.
                Text("Never answered: " + unanswered.joinToString { "${it.medName} ${fmtClock(it.dueAt)}" },
                    style = MaterialTheme.typography.bodyMedium, color = ink)
            }
            Spacer(Modifier.height(4.dp))
            Text(
                "Wrong about one of these? Put it right on the list below.",  // corrections live there
                style = MaterialTheme.typography.bodySmall,
                color = inkSoft,
            )
        }
    }
}
