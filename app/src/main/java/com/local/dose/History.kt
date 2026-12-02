package com.local.dose

import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLocale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import java.time.DayOfWeek
import java.time.LocalDate
import java.time.YearMonth
import java.time.format.DateTimeFormatter
import java.time.format.TextStyle
import java.util.Locale

/**
 * History as a calendar.
 *
 * A list of answers answers "what happened". A grid answers the question that actually matters when
 * you are bad at taking your meds: *what is the shape of this?* Two seconds of looking at a month
 * shows whether the misses are scattered or whether every Thursday is a miss because Thursday is
 * when you sleep in. Colour carries the state so it can be read without moving the eyes across
 * words; the numbers underneath carry the timestamps when a state needs to be proved to somebody.
 *
 * Everything here reads the vault, which is open only because getting to this tab meant unlocking.
 * Export goes through the document picker - see [Export] for why it does not touch public storage.
 */

/**
 * Fixed colours rather than theme colours: this is a medical record, the meaning of a colour has to
 * survive a light/dark switch and a phone-screenshot forwarded to a doctor. Mid-tones so they read
 * on both backgrounds.
 */
internal object LogColor {
    val taken = Color(0xFF4CAF50)
    val skipped = Color(0xFFFFB300)
    val missed = Color(0xFFEF5350)
    val open = Color(0xFF9E9E9E)

    fun of(state: State): Color = when (state) {
        State.TAKEN -> taken
        State.SKIPPED -> skipped
        State.MISSED -> missed
        State.PENDING -> open
    }
}

/**
 * A MISSED line that the closing of a day wrote, because nobody said anything about it - as opposed to
 * a MISSED line where the person pressed "not taken". Both are MISSED in the record and both stay
 * correctable; [NO_ANSWER_NOTE] in `reason` is the only thing that tells them apart.
 *
 * Every place this screen shows a state has to ask this first. A word that describes a person's
 * decision must never be printed on a line the app closed by itself, and the month tally must never
 * count the two together - that is how a log ends up blaming someone for a prompt that woke nobody.
 */
internal fun neverAnswered(row: DueRow): Boolean =
    row.state == State.MISSED && row.reason == NO_ANSWER_NOTE

/**
 * The mark for one dose. Anything the person answered is a filled dot; a line the app closed with
 * nobody answering is a ring. The ring is the whole point of the design: a hole in the record must not
 * look like a decision, and it must not be invisible either - the owner's words for it are that it
 * "leaves it to the human to go back and fix".
 */
@Composable
internal fun StateDot(row: DueRow, size: Dp) {
    val c = LogColor.of(row.state)
    if (neverAnswered(row)) Box(Modifier.size(size).border(1.2.dp, c, CircleShape))
    else Box(Modifier.size(size).background(c, CircleShape))
}

@Composable
@OptIn(ExperimentalLayoutApi::class)
internal fun HistoryScreen(revision: Int) {
    val context = LocalContext.current
    // Not plain `remember`. This is the screen someone leaves to go and answer something on Today, or
    // to let the phone lock on the way to the document picker - and coming back used to put them on the
    // current month with no day open, having lost the line they were about to correct. Both are saved as
    // the strings they already are in the databases, so there is nothing new to bundle.
    var month by rememberSaveable(stateSaver = Saver<YearMonth, String>(
        save = { it.toString() },
        restore = { runCatching { YearMonth.parse(it) }.getOrNull() },
    )) { mutableStateOf(YearMonth.now()) }
    var selected by rememberSaveable(stateSaver = Saver<LocalDate?, String>(
        save = { it?.toString() ?: "" },
        restore = { runCatching { LocalDate.parse(it) }.getOrNull() },
    )) { mutableStateOf(null) }
    var note by remember { mutableStateOf<String?>(null) }
    /*
     * Whether that line is something that went wrong or something that merely happened, said out loud
     * rather than guessed from how the sentence begins. The guess stopped being honest the moment these
     * strings started coming from three places at once - this screen, the export code, and the system's
     * own words about a fingerprint check that did not finish. Backing out of a check is deliberately
     * not red: nobody made a mistake, and a decision does not need alarming.
     */
    var noteIsBad by remember { mutableStateOf(false) }
    val bad: (String) -> Unit = { note = it; noteIsBad = true }
    val plain: (String) -> Unit = { note = it; noteIsBad = false }
    // Bumped by a correction. A plain counter, not a saved value: after a restart the rows are read from
    // the log again anyway, which is where the correction lives.
    var bump by remember { mutableIntStateOf(0) }

    val rows = remember(revision, month, bump) {
        val (from, to) = Export.monthOf(month)
        App.vault.historyBetween(from, to)
    }
    val byDay = remember(rows) { rows.groupBy { it.dayKey } }
    val takenMonth = rows.count { it.state == State.TAKEN }
    val skippedMonth = rows.count { it.state == State.SKIPPED }
    /** Lines where the person said "not taken". */
    val saidMonth = rows.count { it.state == State.MISSED && !neverAnswered(it) }
    /** Lines nobody answered, which the closing of a day wrote. */
    val blanksMonth = rows.count { neverAnswered(it) }
    // Deliberately not `taken + skipped + every MISSED`: a line nobody answered is not an answer, and
    // counting it in the denominator was charging the person with a dose that no prompt ever woke them
    // for. The share is of what they actually said, and the blanks are reported next to it, never inside
    // it - so nothing disappears and nothing is held against anybody twice.
    val answered = takenMonth + skippedMonth + saidMonth
    val share = if (answered == 0) -1 else takenMonth * 100 / answered

    /*
     * The span carried on a trip outside this app - the document picker, or the fingerprint prompt,
     * either of which can outlive the process. Both export doors put it here at the moment of launch and
     * read it back on return, because deriving it from `month` afterwards is how a file named for one
     * month ends up holding the lines of another. One slot, because only one door can be open at a time,
     * and saved as the single string it already is for the same reason as `selected` above.
     */
    var pending by rememberSaveable(stateSaver = RangeSaver) { mutableStateOf(null) }

    /**
     * The return from either export door: one file, written one way, from the span that was promised when
     * the door opened. Kept in a single place so the two doors cannot drift into covering different
     * things under the same words.
     */
    val writeExported: (Uri?) -> Unit = { uri ->
        val range = pending
        pending = null
        when {
            uri == null -> plain("Export cancelled - nothing was written.")
            range == null -> bad("That range could not be found again, so nothing was written.")
            else -> {
                val out = App.vault.historyBetween(range.first, range.second)
                val written = Export.write(context, uri, out)
                if (written == null) plain("${out.size} entries written to the file you chose.")
                else bad(written)
            }
        }
    }

    val exporter = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("text/csv")
    ) { writeExported(it) }
    val exportWide = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("text/csv")
    ) { writeExported(it) }

    /*
     * Sending is the same job with a wider blast radius, so it gets its own two buttons and asks for
     * two things instead of one: a warning read in front of a named span, then the fingerprint or PIN.
     * `warn` says the warning is standing there, and `sendRange` which span it promised - both saved,
     * because the fingerprint prompt can recreate this activity, and a warning that admitted a file
     * covering the wrong months would be worse than one that got lost on the way back.
     */
    var warn by rememberSaveable { mutableStateOf(false) }
    var sendRange by rememberSaveable(stateSaver = RangeSaver) { mutableStateOf<Pair<String, String>?>(null) }
    val host = context.doseActivity()

    /**
     * Runs [action] only once the person has proved who they are, and tells them plainly if that check
     * could not be made. Both doors out of the log come through here.
     *
     * The extra tap is worth it even on the door that writes to a folder of this phone's own choosing:
     * the log can only be read out of an app that is already unlocked, so a fingerprint on the way out
     * is as close as an app like this gets to a signature proving whose hand exported the file. That is
     * also why it is asked for at every export instead of remembered for a while - "the phone was in my
     * pocket" is precisely the excuse a record like this has to be able to answer.
     */
    val authorised: (String, () -> Unit) -> Unit = { why, action ->
        val h = host
        if (h == null) bad("Could not reach the fingerprint prompt, so nothing left this app.")
        else h.reauthorize(
            why = why,
            unavailable = bad,
            refused = { plain(checkNotFinished("sent", it)) },
        ) { action() }
    }

    val saveMonth = {
        authorised("Confirm that you are exporting your medication log") {
            pending = Export.monthOf(month)
            exporter.launch(Export.suggestName(month.atDay(1), month.atEndOfMonth()))
        }
    }

    val saveWide = {
        authorised("Confirm that you are exporting your medication log") {
            val to = today()
            val from = to.minusDays(89)
            pending = from.toString() to to.toString()
            exportWide.launch(Export.suggestName(from, to))
        }
    }

    /**
     * Writes the file and puts it in front of the chooser. The warning has been read and the person has
     * authenticated by the time this runs; what the chosen app does next is deliberately no longer this
     * app's business, and the line it leaves on the screen says so instead of claiming the file was
     * safely "shared".
     */
    val offer: (Pair<String, String>) -> Unit = { range ->
        val out = App.vault.historyBetween(range.first, range.second)
        val name = Export.suggestName(LocalDate.parse(range.first), LocalDate.parse(range.second))
        val offered = Export.share(context, out, name)
        if (offered != null) bad(offered) else plain(
            "${out.size} entries are in the chooser as $name. This app keeps no copy - the file is " +
                "gone from here at the next start, and where it goes from there is your decision and " +
                "not this app's.",
        )
    }

    // The warning names the span and counts the lines in it, because "your medication history" is very
    // easy to skim and somebody agreeing to a leak should be agreeing to a specific one.
    val sendSpan = remember(sendRange) {
        runCatching {
            val r = sendRange ?: return@runCatching null
            val n = App.vault.historyBetween(r.first, r.second).size
            "${relativeDay(LocalDate.parse(r.first))} to ${relativeDay(LocalDate.parse(r.second))}, " +
                if (n == 0) "with nothing logged in it" else "$n doses logged in it"
        }.getOrNull()
    }

    if (warn) {
        AlertDialog(
            onDismissRequest = { warn = false },
            title = { Text("This copy leaves the phone") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        (sendSpan?.let { "The file covers $it. " } ?: "") +
                            "It is your medication log: which medicines, at what times, and what " +
                            "happened on each dose. That is personal information and health " +
                            "information - PII and PHI, the category a clinic keeps under lock.",
                    )
                    Text(
                        "Whichever app you choose next takes its own copy. Mail and messenger apps " +
                            "usually put attachments on their own servers and into their own backups, " +
                            "and anyone who can read that conversation - or who owns the account " +
                            "later - can read the file. This app cannot follow it, unsend it, or " +
                            "delete it once it is there.",
                    )
                    Text(
                        "You are responsible for where this copy ends up, so it is worth deciding how " +
                            "you mean to share it before you tap. Sending it to your own other device, " +
                            "or to a clinician you have chosen, is a different act from putting it in " +
                            "a group chat.",
                    )
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    val range = sendRange
                    warn = false
                    if (range == null) bad("That range could not be found again, so nothing was sent.")
                    else authorised("Confirm that you are sending your medication log out of this phone") {
                        offer(range)
                    }
                }) { Text("Understand - choose an app") }
            },
            dismissButton = {
                TextButton(onClick = { warn = false }) { Text("Cancel") }
            },
        )
    }

    Column(
        modifier = Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        // LocalLocale, not Locale.getDefault(): the month name is the only text in the app that comes
        // from the system's calendar labels rather than from java.time, and reading the default locale
        // directly leaves it in the old language after a language change until the process is killed.
        val locale = uiLocale()
        val monthName = month.month.getDisplayName(TextStyle.FULL, locale)
            .replaceFirstChar { it.uppercase(locale) } + " " + month.year
        // The wide buttons name their span in dates rather than as "90 days", because 90 days is a length
        // and not a span: it says how much without ever saying which part of your life.
        val wideSpan = spanWords(today().minusDays(89), today(), locale)

        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            TextButton(onClick = { month = month.minusMonths(1); selected = null }) { Text("←") }
            Text(
                monthName,
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold,
            )
            TextButton(
                onClick = { month = month.plusMonths(1); selected = null },
                enabled = month.compareTo(YearMonth.now()) < 0,
            ) { Text("→") }
        }

        Text(
            // Zero segments drop out, so a clean month stays one short line instead of a wall of zeros.
            // A month with no answers at all says so plainly rather than showing "0% taken", which would
            // read as a verdict on the person when it is only a month the app never got an answer in.
            run {
                val parts = buildList {
                    if (takenMonth > 0) add("$takenMonth taken")
                    if (skippedMonth > 0) add("$skippedMonth skipped")
                    if (saidMonth > 0) add("$saidMonth not taken")
                    // The question mark is the whole design of this line: it is a state the app is
                    // unsure of and left open for correction, not a finding.
                    if (blanksMonth > 0) add("$blanksMonth never answered?")
                }
                if (parts.isEmpty()) "No doses answered in this month yet."
                else parts.joinToString(" · ") + if (answered == 0) "" else
                    " · $share% taken" +
                        if (blanksMonth == 0) "" else " (of $answered you answered)"
            },
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )

        AdherenceChart(byDay, month)
        Legend()

        WeekdayHeader()
        MonthGrid(month, byDay, selected) { d -> selected = d }

        val day = selected
        if (day != null) {
            HorizontalDivider()
            DayDetail(dayFromKey(day.toString())?.let { relativeDay(it) } ?: "",
                byDay[day.toString()] ?: emptyList()) { medId, dueAt, state ->
                App.engine.correct(medId, dueAt, state, "")
                bump++
                plain(
                    "Changed on the record. The exported file says the same thing, with the moment " +
                        "you corrected it kept as the time answered - so a month the app got wrong is " +
                        "not stuck being wrong."
                )
            }
        }

        HorizontalDivider()
        // Two doors out of the log, headings first, because they are not the same errand: one leaves the
        // file on this phone, the other hands it to an app that may carry it away. Both ask for the
        // fingerprint or PIN. FlowRow rather than Row because these labels do not fit side by side at a
        // large system font, and a clipped button label is worse than a wrap.
        //
        // Every label says which span it takes and where it lands. They used to say "Export month" and
        // "Send month", which left two things out that the person was supposed to be deciding on: *which*
        // month - it was whichever page of the calendar happened to be showing, and the button never said
        // so - and whether the copy stayed on this phone or went out of it.
        Text("Stays on this phone", style = MaterialTheme.typography.titleSmall)
        FlowRow(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            OutlinedButton(onClick = { saveMonth() }) { Text("Keep $monthName on this phone") }
            OutlinedButton(onClick = { saveWide() }) { Text("Keep $wideSpan on this phone") }
        }
        Text("Leaves this phone", style = MaterialTheme.typography.titleSmall)
        FlowRow(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            OutlinedButton(onClick = {
                sendRange = Export.monthOf(month)
                warn = true
            }) { Text("Send $monthName out of the phone") }
            OutlinedButton(onClick = {
                val to = today()
                sendRange = to.minusDays(89).toString() to to.toString()
                warn = true
            }) { Text("Send $wideSpan out of the phone") }
        }
        note?.let {
            Text(
                it,
                style = MaterialTheme.typography.bodySmall,
                color = if (noteIsBad) MaterialTheme.colorScheme.error
                else MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Text(
            "CSV, either door: one line per dose - day, scheduled time, med, state, time answered, " +
                "prompts, reason, and nothing in the filename but dates, never a medicine name. " +
                "Export writes the file somewhere on this phone that you choose, and it stays there. " +
                "Send puts it in front of an app you pick, which is why it warns you first - after that " +
                "choice, where the copy goes is yours and not this app's. Both ask for your fingerprint " +
                "or PIN every time. This app has no network permission: it can put a file in your hand " +
                "and nothing further.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(Modifier.height(24.dp))
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun Legend() {
    // FlowRow, not Row: five keys do not fit on one line at a large system font, and a legend that
    // clips is worse than one that wraps.
    FlowRow(
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
        maxLines = 2,
    ) {
        LegendDot("taken", LogColor.taken)
        LegendDot("skipped", LogColor.skipped)
        LegendDot("not taken", LogColor.missed)
        LegendRing("never answered?", LogColor.missed)
        LegendDot("open", LogColor.open)
    }
}

@Composable
private fun LegendDot(label: String, c: Color) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.size(7.dp).background(c, CircleShape))
        Spacer(Modifier.width(3.dp))
        Text(label, style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

/** The key for a hole in the record. See [StateDot] for why it is not filled. */
@Composable
private fun LegendRing(label: String, c: Color) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.size(7.dp).border(1.2.dp, c, CircleShape))
        Spacer(Modifier.width(3.dp))
        Text(label, style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
private fun WeekdayHeader() {
    val locale = uiLocale()
    val first = firstDayOfWeek(locale)
    Row(Modifier.fillMaxWidth()) {
        for (i in 0..6) {
            val dow = DayOfWeek.of(((first.value + i - 1) % 7) + 1)
            Text(
                dow.getDisplayName(TextStyle.SHORT, locale).take(2),
                modifier = Modifier.weight(1f),
                textAlign = TextAlign.Center,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun MonthGrid(
    month: YearMonth,
    byDay: Map<String, List<DueRow>>,
    selected: LocalDate?,
    onPick: (LocalDate) -> Unit,
) {
    val first = firstDayOfWeek(uiLocale())
    val lead = (month.atDay(1).dayOfWeek.value - first.value + 7) % 7
    val cells: List<LocalDate?> =
        List(lead) { null } + (1..month.lengthOfMonth()).map { month.atDay(it) } +
            List((7 - (lead + month.lengthOfMonth()) % 7) % 7) { null }

    Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
        cells.chunked(7).forEach { week ->
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(3.dp)) {
                week.forEach { d ->
                    Box(
                        modifier = Modifier.weight(1f).aspectRatio(1f),
                        contentAlignment = Alignment.TopCenter,
                    ) {
                        if (d != null) DayCell(d, byDay[d.toString()] ?: emptyList(),
                            selected == d, today() == d) { onPick(d) }
                    }
                }
            }
        }
    }
}

@Composable
private fun DayCell(
    day: LocalDate,
    rows: List<DueRow>,
    isSelected: Boolean,
    isToday: Boolean,
    onPick: () -> Unit,
) {
    val allTaken = rows.isNotEmpty() && rows.all { it.state == State.TAKEN }
    val shape = RoundedCornerShape(6.dp)
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .background(
                if (allTaken) LogColor.taken.copy(alpha = 0.13f) else Color.Transparent, shape)
            .border(
                width = if (isSelected) 1.5.dp else if (isToday) 0.7.dp else 0.dp,
                color = if (isSelected) MaterialTheme.colorScheme.primary
                else MaterialTheme.colorScheme.outlineVariant,
                shape = shape,
            )
            .clickable { onPick() }
            .padding(top = 2.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        Text(
            day.dayOfMonth.toString(),
            fontSize = 12.sp,
            textAlign = TextAlign.Center,
            fontWeight = if (isSelected || isToday) FontWeight.SemiBold else FontWeight.Normal,
            color = if (rows.isEmpty()) MaterialTheme.colorScheme.outline
            else MaterialTheme.colorScheme.onSurface,
        )
        // One mark per dose, worst first: a dose the person refused is the fact worth seeing, so it
        // goes leftmost even when the rest of the day was clean, and a line nobody answered follows it
        // as a ring rather than pretending to be the same kind of thing.
        if (rows.isNotEmpty()) {
            Row(horizontalArrangement = Arrangement.spacedBy(2.dp)) {
                val ordered = rows.sortedBy { severity(it) }
                ordered.take(4).forEach { r -> StateDot(r, 5.dp) }
                if (ordered.size > 4) {
                    Text("+${ordered.size - 4}", fontSize = 8.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }
    }
}

/**
 * How bad a line is, for ordering and for picking the colour that represents a day. Lower is worse.
 *
 * A line the person answered "not taken" is worse than a line nobody answered: one is a fact about a
 * person, the other is a gap in what the app managed to find out, and the day cell should lead with the
 * fact. Both are worse than something still open, because the open one can still be answered properly.
 */
private fun severity(row: DueRow): Int = when {
    row.state == State.MISSED && !neverAnswered(row) -> 0
    neverAnswered(row) -> 1
    row.state == State.PENDING -> 2
    row.state == State.SKIPPED -> 3
    else -> 4
}

/**
 * One day, read from the log, with every line correctable.
 *
 * The reason the correction lives here and not only on Today: a person who took a dose at 11pm and fell
 * asleep has the day close over it while they are unconscious, and by the time they notice it is the
 * next morning, where Today shows a fresh day and the lie is somewhere in the calendar. Being able to
 * say "that was taken" hours or weeks later is the difference between a log that can be trusted and one
 * that records the app's guesswork. The three buttons are the confirmation - picking one of three is a
 * deliberate act, and none of them is a swipe.
 */
@Composable
private fun DayDetail(heading: String, rows: List<DueRow>, onCorrect: (Long, Long, State) -> Unit) {
    // Which line has its answers showing. Not saved: it is an arm, not a record - nothing is lost if a
    // rotation closes it, and nothing should be writable just because a screen came back.
    var open by remember { mutableStateOf<Pair<Long, Long>?>(null) }

    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(heading, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
        if (rows.isEmpty()) {
            Text("Nothing scheduled or answered that day.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        if (rows.any { it.state == State.PENDING }) {
            Text("A line still waiting is answered on Today - today's questions stay in one place.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        if (rows.isNotEmpty()) {
            Text("Any line can be changed. A line with a question mark is one the app closed because " +
                "nobody answered it - the app does not know what happened there. What you say now is " +
                "what the record and the export carry.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        rows.sortedBy { it.dueAt }.forEach { r ->
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    StateDot(r, 7.dp)
                    Spacer(Modifier.width(6.dp))
                    Text(
                        when (r.state) {
                            State.TAKEN -> "${r.medName} — taken ${fmtClock(r.dueAt)}" +
                                (r.answeredAt?.let { "  (answered ${fmtClock(it)})" } ?: "")
                            State.SKIPPED -> "${r.medName} — skipped ${fmtClock(r.dueAt)}" +
                                (r.reason?.let { " · $it" } ?: "")
                            // The day-close's note is what tells these two apart. Printing "never answered"
                            // for both used to tell a person who had said "not taken" that nobody had
                            // ever replied, which is the sort of thing a health log must not do. The
                            // question mark is the other half of it: this line is the app admitting it
                            // does not know, and `change` underneath is there for exactly that reason.
                            State.MISSED -> if (r.reason == NO_ANSWER_NOTE)
                                "${r.medName} — never answered? (due ${fmtClock(r.dueAt)})"
                            else "${r.medName} — not taken (due ${fmtClock(r.dueAt)})"
                            State.PENDING -> "${r.medName} — still open (due ${fmtClock(r.dueAt)})"
                        },
                        modifier = Modifier.weight(1f),
                        style = MaterialTheme.typography.bodySmall,
                        color = if (r.state == State.MISSED) MaterialTheme.colorScheme.error
                        else MaterialTheme.colorScheme.onSurface,
                    )
                    if (r.state != State.PENDING) {
                        // The change control sits on the line it changes, so "change" can never be applied to
                        // the dose above the one being looked at.
                        TextButton(
                            onClick = {
                                val key = r.medId to r.dueAt
                                open = if (open == key) null else key
                            },
                            contentPadding = PaddingValues(
                                horizontal = 8.dp, vertical = 0.dp),
                        ) { Text(if (open == (r.medId to r.dueAt)) "cancel" else "change") }
                    }
                }
            }
            if (open == (r.medId to r.dueAt)) {
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    OutlinedButton(onClick = {
                        open = null; onCorrect(r.medId, r.dueAt, State.TAKEN)
                    }) { Text("taken") }
                    OutlinedButton(onClick = {
                        open = null; onCorrect(r.medId, r.dueAt, State.SKIPPED)
                    }) { Text("skipped") }
                    OutlinedButton(onClick = {
                        open = null; onCorrect(r.medId, r.dueAt, State.MISSED)
                    }) { Text("not taken") }
                }
                Text(
                    "One tap writes it. Choosing not taken here means you are saying it was not taken - " +
                        "it is no longer counted as a question the app never got an answer to.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

/**
 * Taken share per day as bars. The height is the honest number (all taken = full), the colour is the
 * worst thing that happened that day, so a bad day is visible in two independent ways. Days with
 * nothing scheduled stay empty - a gap is not a failure.
 *
 * A bar whose worst line is one nobody answered is drawn as an outline instead of a fill: the day is
 * not clean, but nothing about it has been settled either, and a filled bar in the miss colour would
 * say the person refused something when in fact nobody ever said anything.
 */
private data class DayBar(val day: Int, val share: Float?, val colour: Color?, val settled: Boolean)

@Composable
private fun AdherenceChart(byDay: Map<String, List<DueRow>>, month: YearMonth) {
    val days = (1..month.lengthOfMonth()).map { month.atDay(it) }
    val bars = days.map { d ->
        val rows = byDay[d.toString()] ?: emptyList()
        // `settled`, not `answered`: this counts lines whose state is written down, which includes the
        // ones the closing of a day wrote. A hole lowers the bar - the day genuinely was not complete -
        // but the outline says whose hole it is.
        val settled = rows.count { it.state != State.PENDING }
        val taken = rows.count { it.state == State.TAKEN }
        val worst = rows.minByOrNull { severity(it) }
        DayBar(
            d.dayOfMonth,
            if (settled == 0) null else taken.toFloat() / settled,
            worst?.let { LogColor.of(it.state) },
            worst == null || !neverAnswered(worst),
        )
    }
    val grid = MaterialTheme.colorScheme.outlineVariant
    val surface = MaterialTheme.colorScheme.surfaceVariant

    Canvas(modifier = Modifier.fillMaxWidth().height(56.dp)) {
        val n = bars.size
        if (n == 0 || size.width <= 0f) return@Canvas
        val step = size.width / n
        val w = (step * 0.62f).coerceAtLeast(1f)
        drawRect(
            color = surface,
            topLeft = Offset(0f, size.height - 1.5f),
            size = Size(size.width, 1.5f),
        )
        bars.forEachIndexed { i, bar ->
            val x = i * step + (step - w) / 2f
            if (bar.share == null) {
                drawRect(
                    color = grid.copy(alpha = 0.45f),
                    topLeft = Offset(x, size.height - 3.dp.toPx()),
                    size = Size(w, 3.dp.toPx()),
                )
            } else {
                val h = (bar.share.coerceIn(0f, 1f)) * (size.height - 6.dp.toPx()) + 3.dp.toPx()
                val top = Offset(x, size.height - h)
                val sz = Size(w, h)
                val c = bar.colour ?: LogColor.open
                if (bar.settled) drawRect(color = c, topLeft = top, size = sz)
                else drawRect(color = c, topLeft = top, size = sz, style = Stroke(width = 2.dp.toPx()))
            }
        }
    }
    Text(
        "Share taken, day by day. Gaps are days with nothing scheduled; an outlined bar is a day with " +
            "a line nobody answered, not a dose you refused.",
        style = MaterialTheme.typography.labelSmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}

/**
 * A span in the shortest form that still names it: the year once when both days share one, on both sides
 * when the span crosses a year. Words a person can read out loud, not `2026-08-27..2026-11-25`.
 */
private fun spanWords(from: LocalDate, to: LocalDate, locale: Locale): String {
    val dayMonth = DateTimeFormatter.ofPattern("d MMM", locale)
    return if (from.year == to.year) {
        "${from.format(dayMonth)} to ${to.format(dayMonth)} ${to.year}"
    } else {
        "${from.format(dayMonth)} ${from.year} to ${to.format(dayMonth)} ${to.year}"
    }
}

/**
 * The locale the interface is actually being drawn in, as a `java.util.Locale` for `java.time` calls.
 *
 * `Locale.getDefault()` reads the right value but not *observably*: after a language change the
 * calendar keeps the weekday letters and month name of the previous language until the process is
 * killed, which is the kind of bug nobody notices until they switch language to check something else.
 */
@Composable
private fun uiLocale(): Locale = LocalLocale.current.platformLocale

private fun firstDayOfWeek(locale: Locale): DayOfWeek =
    java.time.temporal.WeekFields.of(locale).firstDayOfWeek

/**
 * A range of day keys, saved as the single string it already is in the databases.
 *
 * Both export routes carry a range on a trip outside this app - the document picker, or the fingerprint
 * prompt, either of which can outlive the process - and a range lost on the way back means an export
 * file quietly covering the wrong months.
 */
private val RangeSaver = Saver<Pair<String, String>?, String>(
    save = { it?.let { (from, to) -> "$from|$to" } ?: "" },
    restore = {
        val cut = it.indexOf('|')
        if (cut < 1) null else it.substring(0, cut) to it.substring(cut + 1)
    },
)
