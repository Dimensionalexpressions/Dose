package com.local.dose

import android.content.Context
import android.content.Intent
import android.media.AudioAttributes
import android.media.AudioManager
import android.media.Ringtone
import android.media.RingtoneManager
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.provider.Settings
import android.util.Log
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Switch
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.core.content.getSystemService
import kotlinx.coroutines.delay
import java.time.LocalDate

/**
 * Setup, deliberately last and deliberately boring. The defaults are the design; this screen exists
 * so the defaults can be questioned, and so the two things that silently kill reminders on GrapheneOS
 * - notifications turned off, and battery optimisation putting the app to sleep - are visible here
 * rather than discovered at 07:40 when nothing buzzed.
 */
@Composable
internal fun SettingsScreen(data: Data, reload: () -> Unit) {
    val context = LocalContext.current
    // Not a plain `remember`: the timings panel is open because somebody went looking for it, and a
    // phone turning sideways in their hand is not them deciding to stop looking. Everything behind it
    // writes as it is changed, so this only carries the panel open.
    var edit by rememberSaveable { mutableStateOf(false) }
    // Same reasoning as `edit`: someone reading how the app decides things is not done reading because
    // the phone went sideways.
    var how by rememberSaveable { mutableStateOf(false) }

    // The system's own picker, so the list is the phone's real list of sounds rather than whatever
    // this app could guess at. "Silent" is not offered: the person choosing has already said they do
    // not trust themselves to hear a silent reminder.
    val pick = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        @Suppress("DEPRECATION")
        // The typed variable does the work the old `as? Uri` was doing: this overload of
        // getParcelableExtra is generic, so stating the type is enough - and the cast was never
        // checking anything, since a wrong type there would throw inside the cast, not be caught by it.
        val uri: Uri? = result.data?.getParcelableExtra(RingtoneManager.EXTRA_RINGTONE_PICKED_URI)
        if (uri != null) {
            // Best-effort: MediaStore sounds accept a persistable read grant, the system sounds in
            // content://settings do not need one and refuse it. Either way the sound stays playable.
            runCatching {
                context.contentResolver.takePersistableUriPermission(
                    uri, Intent.FLAG_GRANT_READ_URI_PERMISSION,
                )
            }
            App.engine.setSoundUri(uri.toString())
            reload()
        }
    }

    // The system Back used to fall straight through this screen and out of the app, which locks the
    // vault on the way out. A page that explains the app has to give people the way back, not the door.
    BackHandler(enabled = how) { how = false }

    // After every `remember` above, before anything that remembers: the screen is either the list or
    // the explanation, and Compose must not see a different set of remembered slots between the two.
    if (how) {
        HowItWorks(onBack = { how = false })
        return
    }

    Column(
        modifier = Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Text("Setup", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold)

        if (data.notifierBlocked) {
            Warning(
                "Notifications are off. The alarms still fire and the phone still vibrates, but " +
                    "nothing will appear or make a sound you can read.",
            )
            Button(onClick = { context.startActivity(Notifier.notificationSettingsIntent(context)) }) {
                Text("Notification settings")
            }
        }
        if (!ignoringBattery(context)) {
            Warning(
                "Battery optimisation is on for Dose. GrapheneOS is aggressive: an optimised app can " +
                    "have its alarms deferred. This app uses the alarm-clock path, which is the one " +
                    "that survives, but excluding it is the belt to that brace.",
            )
            OutlinedButton(onClick = {
                runCatching {
                    context.startActivity(
                        android.content.Intent(
                            Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS
                        ).addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
                    )
                }
            }) { Text("Battery settings") }
        }

        data.error?.let {
            Warning("Something failed earlier and the app recorded it instead of shrugging:\n$it")
            TextButton(onClick = { App.engine.acknowledgeFailure(); reload() }) { Text("Clear") }
        }

        HorizontalDivider()
        Text(
            "Next alarm: " + (if (data.nextAlarm > 0) fmtStamp(data.nextAlarm) else "none armed"),
            style = MaterialTheme.typography.bodyMedium,
        )
        Text(
            "Next nag: " + (if (data.ladderAt > System.currentTimeMillis()) fmtStamp(data.ladderAt)
            else "waiting for a wake event"),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Text(
            "The status-bar alarm mark is what keeps these exact - it is the price of an alarm that " +
                "Doze cannot move, and it is worth paying.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Text(
            "No day goes by silent unless you said so. If nothing has asked you by the hour set under " +
                "Timings, Dose asks anyway - and then it keeps asking until you answer something. A day " +
                "only counts as one you chose to skip when you switched that weekday off in the day " +
                "picker; a day an \"every 2 days\" pattern happens to leave out was nobody's decision, " +
                "so that day gets an alert too.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Text("Ask even on a quiet day", style = MaterialTheme.typography.bodyMedium)
            // Read from the snapshot, not from the store inline. While it read the store this switch
            // moved and snapped straight back: nothing told Compose the value under it had changed, so
            // it kept showing the frame it had already drawn.
            Switch(
                checked = data.alertsOnQuietDays,
                onCheckedChange = { App.engine.setAlertQuietDays(it); reload() },
            )
        }
        if (!data.alertsOnQuietDays) {
            Text(
                "Off: a day with nothing scheduled for it makes no noise at all, and a day missed on " +
                    "such a day will look exactly like a phone that never went off.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error,
            )
        }
        Text(
            "A prompt that has not been answered cannot be swiped away, and the mark in the status " +
                "bar is the record of what made the noise.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        OutlinedButton(onClick = { how = true }, modifier = Modifier.fillMaxWidth()) {
            Text("How all of this works")
        }

        HorizontalDivider()
        Text("Clock", style = MaterialTheme.typography.titleSmall)
        Text(
            "How Dose writes a time. A dose is due at the same moment whichever way it is written - " +
                "this changes the words, never the alarm. Every line below writes the minute you are " +
                "reading it in its own way, so the one that matches your phone is the one to pick.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        // The example instant is the phone's own clock, kept live to the minute. It used to be a
        // hardcoded 20:30: someone whose status bar read 5:24 was told "Follow the phone - right now
        // that means 8:30 pm", which reads as a lie about the time of day rather than a demo of a
        // format. Nothing in the app can now show a time that the phone itself would not show.
        val sample = rememberThisMinute()
        listOf(
            CLOCK_FOLLOW_PHONE to "Follow the phone - right now that means " +
                clockSample(CLOCK_FOLLOW_PHONE, sample),
            CLOCK_24 to "24-hour - right now that would read " + clockSample(CLOCK_24, sample),
            CLOCK_12 to "12-hour - right now that would read " + clockSample(CLOCK_12, sample),
        ).forEach { (value, label) ->
            PickRow(label, data.clockMode == value) {
                App.engine.setClockMode(value); reload()
            }
        }

        HorizontalDivider()
        Text("When your day ends", style = MaterialTheme.typography.titleSmall)
        Text(
            "A dose nobody answered cannot stay open for ever, so at some point the day closes and " +
                "what is left is written as missed - never answered, not refused, and you can put any " +
                "of it right in History afterwards. When that happens is your choice.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        listOf(
            Engine.DAY_END_MIDNIGHT to "At midnight - a new day is a clean slate",
            Engine.DAY_END_ON_WAKE to "When I next wake up - my day crosses midnight",
        ).forEach { (value, label) ->
            PickRow(label, data.dayEnd == value) {
                App.engine.setDayEndMode(value); reload()
            }
        }
        Text(
            if (data.dayEnd == Engine.DAY_END_ON_WAKE)
                "Then no clock on the wall decides anything about your day: the hours idle are what " +
                    "end one day and start the next. A dose that was due before midnight keeps asking " +
                    "until you wake up and answer it, and midnight never calls you missed while you " +
                    "are lying awake taking yours."
            else
                "Midnight closes the day whether you are asleep or not. If your pills belong to the " +
                    "small hours of your own day, choose the other line: on this one those doses are " +
                    "written off as missed while you are still awake and still meaning to take them.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )

        HorizontalDivider()
        Text("How it talks to you", style = MaterialTheme.typography.titleSmall)
        Text(
            "It asks again until you answer, and the words get harder with each ask - past the sixth " +
                "ask the last set of words just keeps coming, because by then the sentence is not the " +
                "point. None of this changes when it asks or what gets recorded - it is the wording on " +
                "the screen and nothing else.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        listOf(
            0 to "Clean - a reminder, nothing more",
            1 to "Smart-arse - it pushes, and needles you a bit",
            2 to "Asshole - rude, and it stops pretending from the third ask on",
        ).forEach { (value, label) ->
            // The first line it would ever send in that voice, printed under its name: nobody should
            // find out what they opted into from a notification on a crowded bus.
            val sample = "\"" + App.engine.toneSample(value, 1) + "\"" +
                if (value == 2)
                    "\nAnd from the third ask, because by then you are being chased: \"" +
                        App.engine.toneSample(2, 3) + "\""
                else ""
            PickRow(label, data.tone == value, detail = sample,
                // Only the voice already chosen offers to be heard - hearing it means wearing it.
                action = if (data.tone == value) {
                    {
                        AssistChip(onClick = { App.engine.preview(3); reload() },
                            label = { Text("hear the third ask") })
                    }
                } else null,
            ) { App.engine.setTone(value); reload() }
        }
        Text(
            "These words go on your notifications, so whoever can see your screen can read them. " +
                "It is a setting, not a mood - it stays until you change it, and your log does not " +
                "record that you ever had it on.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )

        HorizontalDivider()
        Text("Sound", style = MaterialTheme.typography.titleSmall)
        Text(
            "The first asks knock: two, four or six raps, the last one the heaviest, and over in a " +
                "little over a second at most. It is not a tune and not a hum, because the person " +
                "answering a dose reminder is usually half asleep next to somebody - and a sound that " +
                "has to be silenced before it can be answered has already asked for too much. Tap one " +
                "and it plays, here, now, so nobody has to wait until 07:40 to find out.",
            style = MaterialTheme.typography.bodyMedium,
        )
        KNOCK_LEVELS.forEach { (value, name, detail) ->
            PickRow(name, data.knock == value, detail = detail,
                action = if (data.knock == value) {
                    {
                        AssistChip(onClick = { hearKnock(context, value) }, label = { Text("hear it") })
                    }
                } else null,
            ) {
                // Choosing it plays it, without a second press: this is the one setting on this screen
                // whose only honest test is listening, and the row is what they aimed at.
                App.engine.setKnockLevel(value)
                hearKnock(context, value)
                reload()
            }
        }
        Text(
            "Both of them play on the alarm stream, the one that vibrate, silent mode and Do Not Disturb " +
                "do not hush - which is why a reminder still arrives at 07:40 with the phone face down " +
                "and the ring switch off. That stream has a volume of its own, and a reminder used to be " +
                "played at whatever it happened to be: one knock of under a second, at a low setting, " +
                "behind a closed door, was not heard. So an " +
                "ask now turns the alarm volume up to the top for the seconds of its own sound and puts it " +
                "back where it was when the sound ends - that slider and no other, so media, ring and the " +
                "satnav stay exactly as you left them. This preview does the same, which is the point of " +
                "it: what you hear here is the loudness a reminder will have, not the phone's current " +
                "setting. Turning the volume up is not the same as overriding Do Not Disturb, and it does " +
                "not: a schedule you have switched on yourself still decides what the phone is allowed to " +
                "make noise for, and Dose says so instead of pretending otherwise. The one exception is " +
                "the switch a little below this block, off by default and yours to touch.",
            style = MaterialTheme.typography.bodyMedium,
        )
        val alarm = alarmVolume(context)
        val tooQuiet = alarm != null && alarm.first * 2 < alarm.second
        Text(
            if (alarm == null) {
                "Phone alarm volume: this phone would not say, so judge it by what you just heard"
            } else {
                "Phone alarm volume: ${alarm.first} of ${alarm.second}"
            },
            style = MaterialTheme.typography.bodySmall,
            color = if (tooQuiet) MaterialTheme.colorScheme.error
            else MaterialTheme.colorScheme.onSurfaceVariant,
        )
        if (alarm != null && tooQuiet) {
            Text(
                "Low enough to sleep through, and it is the volume your own alarm clock is stuck at. A " +
                    "Dose ask is no longer stuck at it: it turns this up to ${alarm.second} of " +
                    "${alarm.second} for the seconds of its own sound and puts it back afterwards, which " +
                    "is the fix for a knock nobody in the next room heard. Raising it here is still worth " +
                    "doing, because nothing can do that for your own alarm clock.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error,
            )
        }
        OutlinedButton(onClick = { openSoundSettings(context) }) { Text("Sound settings") }
        // Whether an ignored ask is allowed to light the whole screen. Asked of the system every time this
        // screen is drawn, because the phone's own records do not settle it: `cmd appops get com.local.dose
        // USE_FULL_SCREEN_INTENT` answers "No operations. Default mode: default", which is the phone
        // declining to say. canUseFullScreenIntent() is the only question that gets an answer.
        val fullScreen = Notifier.fullScreenAlertsAllowed()
        Text(
            if (fullScreen) {
                "Full-screen alerts: allowed. An ask that has been ignored twice or more lights the " +
                    "screen and puts Yes and No on it, so the answer is one thumb away."
            } else {
                "Full-screen alerts: not allowed on this phone, so an ignored ask makes a notification and " +
                    "never takes over the screen - it will not wake the screen and will not put Yes and No " +
                    "in front of you. The knock and the alarm sound are unaffected. This is the one thing " +
                    "about a dose ask that needs a decision from you rather than a setting inside Dose."
            },
            style = MaterialTheme.typography.bodySmall,
            color = if (fullScreen) MaterialTheme.colorScheme.onSurfaceVariant
            else MaterialTheme.colorScheme.error,
        )
        if (!fullScreen) {
            OutlinedButton(onClick = { openFullScreenAlertSettings(context) }) {
                Text("Full-screen alert settings")
            }
            Text(
                "That button opens Dose in the phone's own notification settings, where the row is called " +
                    "Full-screen alerts. Nothing inside Dose can grant it; only this phone can.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Text(
                "A Do Not Disturb schedule you switched on decides for itself what it hides, and Dose " +
                    "follows it instead of fighting it: alarms are normally let through, a screen lit up " +
                    "by an app normally is not. If you keep one, check its own exceptions - and if you " +
                    "would rather asks reached you through that silence, there is a switch for it just " +
                    "below.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        // Whether an ask may step over the phone's silence. The switch reads the snapshot like every
        // other switch here, because a switch that reads the store while composing snaps back; the
        // phone's half of the bargain - the grant - is asked of the system every time this screen is
        // drawn, because it can be withdrawn at any moment and a row that showed yesterday's answer
        // would be a row that lies. Engine.dndLift holds the whole promise; this is its control.
        val dndGranted = Notifier.dndAccessGranted(context)
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text("Ring through Do Not Disturb", style = MaterialTheme.typography.bodyMedium)
            Switch(
                checked = data.dndLift,
                onCheckedChange = { App.engine.setDndLift(it); reload() },
            )
        }
        Text(
            "Off by default, and off is a real answer: an ask makes exactly the noise your own rules " +
                "allow it, which for most schedules is enough, because alarms are normally let through. " +
                "On, an ask that is about to make a noise lifts Do Not Disturb for the seconds of its " +
                "own sound and hands the silence straight back when the sound ends - the same " +
                "borrowed-and-returned shape as the alarm volume above. It never edits your schedules: a " +
                "rule you set is back in charge the second the noise is over, and while the phone is " +
                "already loud nothing is borrowed at all.",
            style = MaterialTheme.typography.bodyMedium,
        )
        Text(
            when {
                !dndGranted && data.dndLift ->
                    "Switched on, but this phone has never given Dose the access to do it, so today " +
                        "nothing changes about any ask. The button below opens the phone's own page, " +
                        "where it can be given."
                !dndGranted ->
                    "This one needs a decision from this phone, not a setting inside Dose - nothing " +
                        "inside an app can grant it. Switch it on when you want it, and the phone's " +
                        "page will be one button away."
                data.dndLift && Notifier.dndQuietNow(context) ->
                    "Phone's access: given - and the phone is holding its noise back right now, so the " +
                        "next ask is exactly the test of this."
                data.dndLift ->
                    "Phone's access: given. The phone is loud right now, so there is nothing to borrow " +
                        "until one of your own rules goes quiet."
                else ->
                    "Phone's access: given, so the switch above means what it says whenever you move " +
                        "it. Take the access back on the phone's page and every later ask obeys, from " +
                        "the very next one."
            },
            style = MaterialTheme.typography.bodySmall,
            color = if (!dndGranted && data.dndLift) MaterialTheme.colorScheme.error
            else MaterialTheme.colorScheme.onSurfaceVariant,
        )
        if (!dndGranted) {
            OutlinedButton(onClick = { openDndAccessSettings(context) }) {
                Text("Do Not Disturb access settings")
            }
            Text(
                "That button opens the phone’s own “Do Not Disturb access” page - a list of apps, not a " +
                    "page of Dose’s, because Android hands this grant out only there. Find Dose in the " +
                    "list and allow it; until you do, the switch above stays an honest no-op.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Text(
            "The sound you choose is kept for the loud asks: once knocking has been ignored a few " +
                "times, the reminder stops being polite and uses yours.",
            style = MaterialTheme.typography.bodyMedium,
        )
        Text(
            soundTitle(context, data.soundUri),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(onClick = { pick.launch(ringtonePickerIntent(data.soundUri)) }) {
                Text("Choose a sound")
            }
            OutlinedButton(onClick = {
                Notifier.previewToneAtAskVolume(context)
                playSound(context, data.soundUri, Notifier.previewClipMs(data.soundUri))
            }) { Text("Hear it") }
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Text("Hide the content on the lock screen", style = MaterialTheme.typography.bodyMedium)
            Switch(checked = data.discreet, onCheckedChange = { App.engine.setDiscreet(it); reload() })
        }

        HorizontalDivider()
        Text("Theme", style = MaterialTheme.typography.titleSmall)
        Text(
            "Whether the screens of this app are light or dark. It changes nothing about the phone and " +
                "nothing about what you take or when you are asked - it is only ever a colour.",
            style = MaterialTheme.typography.bodyMedium,
        )
        THEME_LOOKS.forEach { (value, name, detail) ->
            PickRow(name, data.theme == value, detail = detail) {
                App.engine.setThemeMode(value)
                // The one setting on this screen that has to be reported outside the list: it changes the
                // colour of the screen the list is sitting on, and `reload` can only redraw what is on it.
                context.doseActivity()?.recolour()
                reload()
            }
        }
        Text(
            "Where this stops, said plainly so it is not a surprise afterwards: the shade you pull down, " +
                "the box that asks for your finger, and every other app on the phone go on wearing " +
                "whatever the phone itself is set to. This app can repaint the screens it draws, and it " +
                "is not going to ask permission to repaint the rest of your phone.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )

        HorizontalDivider()
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(onClick = { edit = !edit }) { Text(if (edit) "Done" else "Timings") }
            OutlinedButton(onClick = { App.engine.preview(1); reload() }) { Text("Preview nudge") }
        }
        if (edit) {
            val t = data.timing
            // Every range comes from TimingLimits, the table the engine clamps with. They used to be
            // typed out again here, and drifted: this screen offered a 2-minute nag the engine refused.
            Stepper("Hours idle before a wake counts", t.wakeGapHours, TimingLimits.wakeGapHours) {
                save(t.copy(wakeGapHours = it)); reload()
            }
            Stepper("Minutes after unlocking before the prompt", t.leadMinutes, TimingLimits.leadMinutes) {
                save(t.copy(leadMinutes = it)); reload()
            }
            Stepper("Minutes between reminders", t.retryMinutes, TimingLimits.retryMinutes) {
                save(t.copy(retryMinutes = it)); reload()
            }
            Stepper("After twice, nag every how many minutes", t.nagMinutes, TimingLimits.nagMinutes) {
                save(t.copy(nagMinutes = it)); reload()
            }
            Stepper("Make sure it has asked by (hour)", t.askByHour, TimingLimits.askByHour) {
                save(t.copy(askByHour = it)); reload()
            }
            Text(
                "That hour is the floor under a day, not a limit on it: nothing having asked by then " +
                    "means the phone never unlocked all morning, so a prompt goes out anyway. After " +
                    "that it asks until something is answered, whatever the clock says.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Stepper("Quiet starts (hour)", t.quietFromHour, TimingLimits.quietFromHour) {
                save(t.copy(quietFromHour = it)); reload()
            }
            Stepper("Quiet ends (hour)", t.quietToHour, TimingLimits.quietToHour) {
                save(t.copy(quietToHour = it)); reload()
            }
            Text(
                "Between the quiet hours nothing buzzes: a reminder that would land there waits for " +
                    "the window to end. Those hours are the only thing that holds the asking back " +
                    "besides answering - in them, the reminder is on the screen but silent.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }

        HorizontalDivider()
        Text(
            "Two databases. The morning answer is logged in one that is open without asking, because " +
                "being asked to authenticate at 07:15 is how people stop answering. The history and " +
                "the notes live in a second one whose key only exists after you unlock - so the part " +
                "worth reading about is not on the phone while the phone is in your pocket unlocked.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        DisclaimerSection(App.engine.disclaimerAck())
        // The build number, on a screen that is not the first-run gate. It was on the gate and nowhere
        // else, so once a person was in the app there was nothing on the screen that said which build
        // they were holding - and on 2026-11-28, with a second copy of the app installed beside the
        // first, that was the difference between knowing which one was open and guessing at it.
        Text(
            "Dose " + Disclaimer.version(context) + " - a personal alpha, not a product",
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        // Last thing in the screen, and deliberately not a link in a row of them: the only way out of
        // this app that destroys something. It asks three times and the settings screen it sits on is
        // the one place a person is not in a hurry.
        StartOverSection { failures -> context.doseActivity()?.cleared(failures) }
        Spacer(Modifier.height(30.dp))
    }
}

private fun save(t: Timing) = App.engine.setTiming(t)

private fun ignoringBattery(context: Context): Boolean = runCatching {
    context.getSystemService<PowerManager>()?.isIgnoringBatteryOptimizations(context.packageName) ?: true
}.getOrDefault(true)

@Composable
private fun Warning(text: String) {
    Text(
        text,
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.error,
        modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
    )
}

/**
 * One number, typed by hand, that can only ever end up on a value the app will keep.
 *
 * It used to be the opposite. `onValueChange` called `onChange` only when the typed number was
 * already inside range, so anything outside it was thrown away in silence: the box kept showing
 * `25`, `setTiming` was never called, and the setting looked changed when nothing had changed. That
 * is the worst failure this app can carry, because the product is a person believing a number.
 * `TimingRangesTest` has it as the machine reported it on 2026-11-29.
 *
 * Now: the box holds what is typed while it is being typed, so `60` can be entered into a field that
 * says `7` without the field fighting every keystroke; the commit happens when typing stops, on the
 * keyboard's Done key or when focus leaves the box. A number outside range is moved onto the nearest
 * edge instead of discarded, and the box is then rewritten to the number that was actually kept.
 * So what this screen shows is always what the app is running on.
 *
 * The range comes in as one [IntRange] from [TimingLimits], not as two loose numbers, so this screen
 * and `Engine.setTiming` cannot end up holding different copies of the truth again.
 */
@Composable
private fun Stepper(label: String, value: Int, range: IntRange, onChange: (Int) -> Unit) {
    var draft by remember(value) { mutableStateOf(value.toString()) }
    // Three digits is more than any of these settings can use, so that is all the box accepts.
    // Committing is idempotent, which is what lets both the Done key and focus loss use it.
    val commit = {
        val kept = TimingLimits.accept(range, draft.toIntOrNull() ?: value)
        if (draft != kept.toString()) draft = kept.toString()
        if (kept != value) onChange(kept)
    }
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Text(label, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
        OutlinedTextField(
            value = draft,
            onValueChange = { raw -> draft = raw.filter { it.isDigit() }.take(3) },
            keyboardOptions = KeyboardOptions(
                keyboardType = KeyboardType.Number,
                imeAction = ImeAction.Done,
            ),
            keyboardActions = KeyboardActions(onDone = { commit() }),
            // The Done key is not enough on its own: closing the keyboard with the back gesture, or
            // tapping anywhere else, ends the typing without it, and that has to commit too.
            modifier = Modifier.width(90.dp).onFocusChanged { state -> if (!state.hasFocus) commit() },
            singleLine = true,
        )
    }
}

/**
 * One choice in a list of them, with the whole line as the control.
 *
 * These rows used to answer only inside the small button at the right edge, so tapping the words - what
 * a person aims at, and the only part that looked like a control - did nothing at all, and "clock
 * options don't work" was a fair summary of a working setting behind a 19dp dead target. A radio dot
 * also says "one of these, not these" better than the words `set` and `on` ever did.
 */
@Composable
internal fun PickRow(
    label: String,
    selected: Boolean,
    detail: String? = null,
    action: (@Composable () -> Unit)? = null,
    onPick: () -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth()
            .selectable(selected = selected, role = Role.RadioButton, onClick = onPick)
            .padding(vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        // The dot is an indicator; the row is the button, so the two cannot disagree about what was hit.
        RadioButton(selected = selected, onClick = null)
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(
                label,
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
            )
            if (detail != null) {
                Text(detail, style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        action?.invoke()
    }
}

/**
 * The minute being lived through, as an instant, recomposed when the minute turns over. Any line
 * that says "right now" has to stay true while it is being read: the clock examples used to be fixed
 * strings, so the sentence was a falsehood on arrival. Sleeping to the next minute boundary costs one
 * repaint a minute, only while this screen is open.
 */
@Composable
private fun rememberThisMinute(): Long {
    val minute = remember { mutableLongStateOf(System.currentTimeMillis() / MINUTE_MS) }
    LaunchedEffect(Unit) {
        while (true) {
            delay(MINUTE_MS - System.currentTimeMillis() % MINUTE_MS)
            minute.longValue = System.currentTimeMillis() / MINUTE_MS
        }
    }
    return minute.longValue * MINUTE_MS
}

private const val MINUTE_MS = 60_000L

/** What the picked sound is called, in the phone's own words. */
private fun soundTitle(context: Context, uri: String): String {
    if (uri.isBlank()) return "Loud-ask sound: the phone's own alarm sound"
    val title = runCatching { RingtoneManager.getRingtone(context, Uri.parse(uri))?.getTitle(context) }.getOrNull()
    return "Loud-ask sound: " +
        (title ?: "a sound that is no longer on this phone - choose again")
}

/**
 * The three knocks on offer, in the order they are shown: the engine's level, the word for it, and the
 * one fact about it that decides the choice.
 *
 * There is no slider here, and the absence is the design. A number cannot make a knock audible on a
 * loudspeaker that will not reproduce the bottom of its own range - the previous knock failed at full
 * scale and nobody heard it - so each level is a separate recording that was written, measured and kept
 * only if it passed, and the setting picks between three sounds rather than between 0 and 100.
 */
private val KNOCK_LEVELS = listOf(
    Triple(
        Engine.KNOCK_SOFT, "Soft",
        "Two taps, and it is done. For a phone on the bedside table and somebody else asleep there.",
    ),
    Triple(
        Engine.KNOCK_FIRM, "Firm",
        "Four raps, the last one heavier. The default, and the one to leave it on unless you have " +
            "heard the others and want different.",
    ),
    Triple(
        Engine.KNOCK_INSISTENT, "Insistent",
        "Six raps that repeat the pattern once and let go. Still about a second: it is meant to be " +
            "impossible to sleep through, not to be unpleasant.",
    ),
)

/**
 * The three answers about colour, in the order they are offered, in the same Triple shape as
 * [KNOCK_LEVELS]: the engine's value, the words for it, the one fact that decides the choice.
 *
 * `Follow the phone` is first because it is the default, and it is the default because it is what the app
 * did before there was a choice here: it is not this app's opinion about when a screen should be dark, it
 * is the person's own answer to that question, taken from wherever on the phone they keep it. It is also
 * why nobody is flashed on the way in - a phone set dark has never opened this app to a white screen, and
 * does not start to now.
 */
private val THEME_LOOKS = listOf(
    Triple(
        Engine.THEME_PHONE, "Follow the phone",
        "Light while the phone is light, dark while the phone is dark. What this app did before there " +
            "was a choice here.",
    ),
    Triple(
        Engine.THEME_LIGHT, "Always light",
        "Stays this colour at 3 am, even on a phone set dark.",
    ),
    Triple(
        Engine.THEME_DARK, "Always dark",
        "Stays dark at midday, even on a phone set light. For a screen that is too bright to look at " +
            "next to somebody asleep.",
    ),
)

/**
 * The knock played for real: this app's own file, on the alarm stream, at the volume an ask will play it
 * at - the top of that stream, turned up for the length of the preview and put straight back. See
 * [Notifier.previewKnockAtAskVolume]: a preview played at whatever level the phone happens to be on is a
 * preview of the phone's slider, not of the ask.
 */
private fun hearKnock(context: Context, level: Int) {
    Notifier.previewKnockAtAskVolume(context)
    val uri = Notifier.knockSoundUri(context, level).toString()
    playSound(context, uri, Notifier.previewClipMs(uri))
}

/**
 * Where the alarm volume sits right now, as `current of max`, or null if the phone would not say.
 *
 * Read here so this screen can say where the phone stands and open the settings where it is changed. It
 * is not the whole story any more: an ask turns this up to the top for the seconds of its own sound and
 * puts it back (Notifier.raiseAlarmVolume), which is what the paragraph above this row now promises.
 * Saying the number out loud is still the point of the row - a reminder nobody heard is bad enough
 * without also being a lie about having been delivered, and his own alarm clock is still bound by it.
 */
private fun alarmVolume(context: Context): Pair<Int, Int>? = runCatching {
    val audio = context.getSystemService<AudioManager>() ?: return null
    val max = audio.getStreamMaxVolume(AudioManager.STREAM_ALARM)
    if (max <= 0) return null
    audio.getStreamVolume(AudioManager.STREAM_ALARM) to max
}.onFailure { Log.w(TAG, "could not read the alarm volume", it) }.getOrNull()

/** The phone's own sound settings, which is where the alarm volume actually lives. */
private fun openSoundSettings(context: Context) {
    listOf(Settings.ACTION_SOUND_SETTINGS, Settings.ACTION_SETTINGS).forEach { action ->
        if (runCatching {
                context.startActivity(Intent(action).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            }.isSuccess
        ) {
            return
        }
    }
    // No settings screen on this phone would open. Logged rather than swallowed quietly: a button that
    // appears to do nothing is the one failure this screen has already promised not to repeat.
    Log.w(TAG, "no sound settings screen could be opened")
}

/**
 * The phone's page where its owner decides whether Dose may light the screen up.
 *
 * Not the page Android documents for exactly this (`MANAGE_APP_USE_FULL_SCREEN_INTENT`): measured on this
 * phone with `cmd package resolve-activity`, that action has no activity at all, so a button aiming at it
 * would appear to do nothing - the failure this screen has already promised not to repeat. The app's own
 * notification settings do resolve (com.android.settings/.Settings$AppNotificationSettingsActivity) and
 * carry the full-screen row; the app info page resolves too and is the last way there.
 */
private fun openFullScreenAlertSettings(context: Context) {
    val candidates = listOf(
        Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
            .putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName),
        Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:${context.packageName}")),
    )
    candidates.forEach { intent ->
        if (runCatching {
                context.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            }.isSuccess
        ) {
            return
        }
    }
    Log.w(TAG, "no settings screen for full-screen alerts could be opened")
}

/**
 * The phone's Do Not Disturb access page - a list of apps, and the only place Android hands this grant
 * out. Which action opens it is one this app measured rather than trusted, because on this phone on
 * 2026-11-28 `pm dump com.android.settings` has no intent filter at all for the spelling Android
 * documents (`Settings.ACTION_NOTIFICATION_POLICY_ACCESS_SETTINGS`, lowercase - `resolve-activity`
 * answers "No activity found"), and two filters for the uppercase one, resolving to
 * com.android.settings/.Settings$NotificationAccessSettingsActivity. So both spellings get their turn,
 * the documented first in case a future or different phone keeps AOSP's, and the app-info page is last
 * for any phone that drops both. The button's words promise the list and ask the person to find Dose in
 * it, because there is no per-app spelling this app would dare aim at.
 */
private fun openDndAccessSettings(context: Context) {
    val candidates = listOf(
        Intent(Settings.ACTION_NOTIFICATION_POLICY_ACCESS_SETTINGS),
        Intent("android.settings.NOTIFICATION_POLICY_ACCESS_SETTINGS"),
        Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:${context.packageName}")),
    )
    candidates.forEach { intent ->
        if (runCatching {
                context.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            }.isSuccess
        ) {
            return
        }
    }
    Log.w(TAG, "no Do Not Disturb access settings screen could be opened")
}

private const val TAG = "dose.settings"
private fun ringtonePickerIntent(current: String): Intent =
    Intent(RingtoneManager.ACTION_RINGTONE_PICKER).apply {
        putExtra(RingtoneManager.EXTRA_RINGTONE_TYPE, RingtoneManager.TYPE_ALL)
        putExtra(RingtoneManager.EXTRA_RINGTONE_SHOW_SILENT, false)
        putExtra(RingtoneManager.EXTRA_RINGTONE_SHOW_DEFAULT, true)
        putExtra(RingtoneManager.EXTRA_RINGTONE_TITLE, "Sound of the loud asks")
        Settings.System.DEFAULT_ALARM_ALERT_URI?.let {
            putExtra(RingtoneManager.EXTRA_RINGTONE_DEFAULT_URI, it.toString())
        }
        if (current.isNotBlank()) {
            runCatching { putExtra(RingtoneManager.EXTRA_RINGTONE_EXISTING_URI, Uri.parse(current)) }
        }
    }

/**
 * The preview this app can honestly offer: the real sound, on the real stream, at that stream's volume.
 *
 * [stopAfterMs] is how long the sound is allowed to play before this function stops it. That stop exists
 * so a second tap cannot stack a second sound on top of the first; it is not supposed to be the reason a
 * sound ends. Right now it is, for every sound, at a length [AskSound.clipMs] decides without asking the
 * sound how long it is - which is one of the two things the owner's phone caught on 2026-11-28.
 */
private fun playSound(context: Context, uri: String, stopAfterMs: Long) {
    val tone = runCatching { RingtoneManager.getRingtone(context, Uri.parse(uri)) }.getOrNull() ?: return
    runCatching {
        tone.audioAttributes = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_ALARM)
            .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
            .build()
    }
    running?.stop()
    running = tone
    runCatching { tone.play() }
    Handler(Looper.getMainLooper()).postDelayed({ running = null; runCatching { tone.stop() } }, stopAfterMs)
}

private var running: Ringtone? = null
