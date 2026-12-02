package com.local.dose

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp

/**
 * The behaviour written down, because three of its rules are surprising and one of them depends on a
 * guess this app cannot do better than: it cannot tell when you are asleep.
 *
 * This is a screen, not a paragraph in Setup, because somebody who has just been asked four times at
 * 14:00 is not going to read a paragraph - they are going to look for the thing that explains it and
 * the switch that stops it. Every rule here is stated the way the engine actually applies it, with the
 * exception of anything this build has not been checked against on a real phone yet.
 */
@Composable
internal fun HowItWorks(onBack: () -> Unit) {
    val t = App.engine.timing()
    val onWake = App.engine.dayEndMode() == Engine.DAY_END_ON_WAKE
    val quiet = if (t.quietFromHour == t.quietToHour) {
        "off - you have both hours on the same number"
    } else {
        "between ${fmtHour(t.quietFromHour)} and ${fmtHour(t.quietToHour)}"
    }

    Column(
        modifier = Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Text("How all of this works", style = MaterialTheme.typography.titleLarge,
            fontWeight = FontWeight.SemiBold)
        Text(
            "What follows is what the app actually does, in the order it does it. Nothing here is a " +
                "promise about your sleep - the one thing it cannot know is whether you are asleep, so " +
                "it guesses from the phone being untouched, and the guess is adjustable.",
            style = MaterialTheme.typography.bodyMedium,
        )

        HorizontalDivider()
        Section(
            "When it asks",
            "It does not sit on a fixed alarm clock. It works out that you are awake - the phone has " +
                "been untouched for ${t.wakeGapHours} hours and then you used it - and asks ${t.leadMinutes} " +
                "minutes after that, so the first thing in the morning is not a notification. " +
                "If you used the phone at 3am for no reason, that gap resets and nothing counts as morning " +
                "until you have been still again.",
        )

        Section(
            "It asks until you answer - nothing times out",
            "If nothing is answered, it keeps asking. The wait between asks starts at ${t.retryMinutes} " +
                "minutes and then drops to nagging every ${t.nagMinutes} minutes, and the words get harder " +
                "with each ask (Setup shows the first line of each voice before you pick one). There is " +
                "no point at which it decides it has asked enough, because the aim is the dose, not the " +
                "notification count. Answering anything stops the asking. Wanting quiet without " +
                "answering is a different thing, and it has its own button - see just below.",
        )

        Section(
            "Silencing a reminder without answering it",
            "The reminder has three buttons and only two of them write anything down. \"Not now\" stops " +
                "the sound and takes the reminder off your screen, and records nothing: not taken, not " +
                "refused, nothing at all - no dose line changes and nothing goes into your history. It " +
                "exists because the alternative is worse. When the biggest thing on the screen at 1.40am " +
                "says \"Taken\", a reminder gets answered falsely by a half-asleep thumb, and a history " +
                "full of doses you never took tells a doctor less than no history does. It is also the " +
                "button that works with the app closed and the vault locked, because it has to prove " +
                "nothing to nobody. Afterwards it asks again at the same rung of the ladder - later, " +
                "never sooner than it was going to, and never into quiet hours - and leaves a silent " +
                "note in the shade saying how many are still owed. Nothing is ever taken off the list " +
                "for not being answered. To deal with the doses themselves, tap the reminder rather than " +
                "any button on it: that opens the app, where you can answer them one at a time.",
        )
        Section(
            "What the reminder sounds like",
            "Two kinds of sound, and which one you hear depends on how long the dose has been owed. The " +
                "first ask and the two after it knock: raps on the back of the phone, the last one the " +
                "heaviest, done in about a second. How hard it knocks is yours to choose in Setup - " +
                "Soft, Firm or Insistent - and tapping a level plays it right there, so nobody has to " +
                "learn what their reminders sound like at 07:40. It is three recordings rather than a " +
                "volume dial, and that is not a shortcut: a phone loudspeaker cannot reproduce the low " +
                "end of a knock at all, so turning a file up mostly moves air - which is how a knock that " +
                "measured loud on paper came out of a bedside phone as nothing. Each of these three was " +
                "written, measured, and kept only if the sound landed somewhere a phone can actually " +
                "throw. The knock is also deliberately not the tone you chose: a reminder that plays a " +
                "whole tune of an alarm at you is one you answer fast and wrongly just to make it stop, " +
                "and a dose logged as taken that you never took is worse than no entry at all. Your own " +
                "sound is held back for the upper rungs: once knocking has gone unanswered several times, " +
                "the ask stops being polite, uses the alarm sound you picked, and buzzes for five seconds " +
                "instead of tapping. Neither one rides the notification stream, so vibrate, silent mode " +
                "and Do Not Disturb cannot hush a dose by accident. Both of them play on the phone's " +
                "alarm volume, and an ask now turns that volume up to its top for the seconds of its own " +
                "sound and puts it back where it was when the sound has finished - that slider and no " +
                "other, so a film nobody paused, a telephone ringing and the satnav stay exactly as loud " +
                "as you left them, and your own alarm clock keeps the volume you set for it. The previews " +
                "in Setup do the same, so what you hear there is what a reminder actually sounds like " +
                "rather than what the phone happens to be set to at the time. Setup still shows you where " +
                "that volume sits, and says in as many words when it is low enough to sleep through, " +
                "rather than staying quiet and letting you believe you had been reminded. " +
                "In the phone's own settings for this app there is a row for each knock and one more, " +
                "\"Med reminders - the loud ask\", for your tone. Only the knock you chose in Setup ever " +
                "makes a sound, and every one of those rows says so on it. There is one more way to be " +
                "reached, and it is left off unless it is switched on in Setup: \"Ring through Do Not " +
                "Disturb\" lets an ask lift the phone's silence for the seconds of its own sound and " +
                "hand it straight back afterwards, the same borrowed-and-returned shape as the volume - " +
                "it never edits a schedule, and if the phone has not been made to allow it on its own " +
                "page, the switch simply does nothing at all.",
        )

        Section(
            "The one thing that holds it back: quiet hours",
            "Quiet hours are $quiet. In them, nothing buzzes and a reminder that would land there waits " +
                "until the window ends. If a prompt has to be shown inside quiet hours anyway - which " +
                "happens when the day closes before the window ends - it goes up on the screen with no " +
                "sound and says so, rather than silently never appearing. Set both hours to the same " +
                "number to turn the window off, or move them to when you actually sleep.",
        )

        Section(
            "How a day closes",
            if (onWake) {
                "Right now: at your next detected wake-up. A dose nobody answered stays open across " +
                    "midnight - your day is whatever you say it is, not what the wall clock says - and " +
                    "when you wake and start the next day, whatever from before has not been answered " +
                    "is written as missed, meaning never answered. You get told once, and it does not " +
                    "buzz you at midnight."
            } else {
                "Right now: at midnight. Whatever has not been answered by then is written as missed, " +
                    "meaning nobody said anything - not that you refused it, and not that you took it. " +
                    "You get told once that a day closed with questions left. If your pills belong to " +
                    "the small hours of your own day, this rule will write them off while you are still " +
                    "awake: switch to closing at your next wake-up instead."
            },
        )

        Section(
            "If you work nights, or sleep through midnight",
            "Two switches are for you, both in Setup. \"When I next wake up\" makes the idle-hours guess " +
                "the thing that ends a day, so a dose due at 2am is still yours to answer at 11am. And " +
                "quiet hours set to when you actually sleep, so the phone does not go off into the room " +
                "while your partner sleeps, or does not stay silent through your evening.",
        )

        Section(
            "A whole day with nothing scheduled",
            "A day only counts as skipped when you switched that weekday off in the day picker. A day " +
                "an \"every 2 days\" or \"Mondays and Thursdays\" pattern happens to leave empty was " +
                "nobody's decision, so by ${fmtHour(t.askByHour)} Dose asks anyway - once. That hour is a " +
                "floor, not a limit: nothing had asked by then because the phone never unlocked, and " +
                "after that prompt it keeps going like any other day.",
        )

        Section(
            "Missed is a record, not a verdict",
            "A dose left unanswered is stored as missed, and shown as \"never answered?\" - with the " +
                "question mark, because it is something the app does not know rather than something it " +
                "decided. A dose you said \"not taken\" about is stored the same way but keeps the reason " +
                "you said it, and the two are never mixed up in the log or in the exported file: one is a " +
                "fact about a person, the other is a fact about the app. Nothing in the share of your " +
                "month is ever calculated off a line you were never able to answer - the blanks are " +
                "reported beside the numbers, never inside them. And the question mark is an invitation: " +
                "the line is left open for you to go back and correct, whenever you notice it.",
        )

        Section(
            "Fixing the record later",
            "History opens any day, and any line on it can be answered after the fact - including one " +
                "the day-close wrote as missed. Say so and it becomes what you say, with the moment you " +
                "made the correction kept alongside it. That is what makes a late \"yes I took it at " +
                "11.40\" worth typing; a day you got wrong stays correctable, and the exported file " +
                "carries the correction rather than the argument.",
        )

        Section(
            "Photographs of your pills",
            "Any medication can carry a picture of the actual thing, taken with the camera from inside " +
                "Edit. It shows beside the medication wherever it is written down, and beside the " +
                "reminder asking about it once the phone is unlocked - a white oval is recognised at a " +
                "glance in a half-asleep way that " +
                "\"Metformin 500\" is not. A time of day can have its own photo as well, for when the " +
                "8am tablet looks different from the 8pm one; a time without one just uses the " +
                "medication's picture. Pictures are entirely optional, and moving a time takes its " +
                "photo with it. Changing or removing a photo never touches a time, and removing a time " +
                "leaves its photo where it was, ready for whenever that hour comes back.",
        )

        Section(
            "What happens to a photo you take",
            "The camera hands the picture over and this app redraws it smaller, which drops everything " +
                "the camera had written into it: no location, no date, no phone model. What is kept is " +
                "just the picture, in the same encrypted store on this phone as the rest of the app. It " +
                "is not in the spreadsheet that History exports, and like everything else here it has " +
                "nowhere to go - there is no network permission to have. Only the camera is offered, " +
                "never your photo library, so a picture can only ever be one you chose to take just " +
                "now. Deleting a medication takes its photos with it. Asking for the camera means " +
                "leaving the app for a moment, so the log stays open through that one step - two " +
                "minutes, and no longer than the camera is in front of you - rather than making you " +
                "prove who you are to come back to a screen that has forgotten what you were doing. " +
                "Any other time you put this app away, it locks, as always.",
        )

        Section(
            "A photo of your pills and a locked phone",
            "When a reminder goes off about one dose that has a picture, the picture goes with it, " +
                "beside the words asking whether you took it. It is shown that way only once the phone " +
                "is unlocked. A locked screen never carries a photograph of anyone's medication - not " +
                "on the cover screen, not on a watch, not on the car display - whatever the discretion " +
                "setting says; that setting only ever decides whether the names are shown while locked, " +
                "and a locked reminder always keeps the words in place of the picture. Unlocked is the " +
                "phone's own lock, which is the only lock anything can see from out here: this app asks " +
                "your fingerprint to open its history, and that has nothing to do with whether a " +
                "reminder that went off while you were asleep shows its picture. One more thing is " +
                "deliberate rather than missing: a reminder about several doses at once stays in words. " +
                "A single picture beside a list of three medications answers none of them and hints at " +
                "the wrong one, and a hint about which tablet to swallow is the last place this app is " +
                "willing to be clever.",
        )

        Section(
            "Getting the record out, and what that costs",
            "The history screen has two doors, and they are different errands. Export writes a CSV into " +
                "a folder or a provider that you name yourself, on this phone; nothing else on the " +
                "phone sees it, and it stays where you put it. Send writes the same CSV and puts it in " +
                "front of an app you pick - mail, a messenger, a drive - which is the one thing that " +
                "can carry your medication history off this device, and the page says so before it " +
                "lets you: what the file covers, how many doses are in it, that it is personal and " +
                "health information, and that a mail or messenger app usually keeps its own copy on " +
                "its own servers and in its own backups, readable by anyone who can read that " +
                "conversation. From the moment you choose the app, where the copy goes is your " +
                "decision and this app has no way to follow it or take it back. Both doors ask for " +
                "your fingerprint or PIN first, every time: the log is only readable when it is " +
                "unlocked anyway, so the check is the closest thing here to a signature proving that " +
                "the person who exported it was you. Nothing in the filename but dates, never the name " +
                "of a medicine. And the copy this app made on the way out is deleted from its own " +
                "private storage at the next start, so a sent file does not linger here as a second " +
                "copy nobody remembers.",
        )

        Section(
            "Starting over",
            "At the bottom of Setup there is one button that destroys everything: the medications, " +
                "every dose you have ever answered, the photographs, and every setting, including the " +
                "ones about times and sounds. It is placed last and it asks three times, because the " +
                "point of the asking is not to stop you - it is to be able to say afterwards that you " +
                "authorised it. First it tells you in numbers what is about to go. Then it makes you " +
                "type the words delete everything and press enter. Then it asks for your fingerprint or " +
                "PIN, the same check as an export, and nothing is deleted until that passes. After it " +
                "runs there is no backup to restore from: this app has never kept one, and the " +
                "encrypted files are destroyed rather than cleared, so the words cannot be undone. The " +
                "screen then says plainly that everything is gone, admits anything that failed to go, " +
                "and closes the app - a running app holding keys to files that no longer exist would " +
                "read as an empty log and write errors that are not errors. Starting it again is a new " +
                "app: it asks you to read the alpha terms, and your first answered dose is the start " +
                "of the record. That is also the honest way to begin again on a chosen day.",
        )

        Section(
            "What it deliberately does not do",
            "It never marks a dose taken for you. It has no network permission, so nothing you answer " +
                "leaves the phone on its own; the only door out is the Send button, which you have to " +
                "press, read a warning about, and authenticate for, and which hands the file to an app " +
                "you pick in front of you. The history lives in a database whose key only exists after " +
                "you unlock the app. And it is still an alpha: it can be wrong about when your day " +
                "started, and the record is worth checking against what you actually did.",
        )

        Button(onClick = onBack, modifier = Modifier.fillMaxWidth().padding(top = 8.dp)) {
            Text("Back to Setup")
        }
        Text(
            "Every number quoted above is the one currently set on this phone, so this page is true for " +
                "your setup and changes when you change Timings.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
private fun Section(head: String, body: String) {
    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        Text(head, style = MaterialTheme.typography.titleSmall)
        Text(body, style = MaterialTheme.typography.bodyMedium)
    }
}

/** An hour on its own, the way this phone writes a time of day: 0 -> "00:00" or "12 AM". */
private fun fmtHour(hour: Int): String =
    fmtClock(java.time.LocalDate.now().atStartOfDay(java.time.ZoneId.systemDefault())
        .plusHours(hour.toLong()).toInstant().toEpochMilli())
