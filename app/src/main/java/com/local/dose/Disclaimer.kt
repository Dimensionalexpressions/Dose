package com.local.dose

import android.content.Context
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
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
 * The terms this app is offered on, written in the same plain language as the rest of it.
 *
 * It belongs in the app rather than in a message that gets lost, for two reasons. The person receiving
 * a copy of the APK needs to be able to see, before they put their medication into it, that this is
 * an unreviewed alpha that is not giving medical advice; and the person who sent it needs the same
 * words on the record inside the thing they sent.
 *
 * So the text is shown once, before the app does anything else, and has to be acknowledged to get
 * past it - and it stays readable in Setup, because a warning that can never be found again is not a
 * warning.
 */
internal object Disclaimer {

    /** Kept as separate paragraphs so the screen can space them instead of rendering a wall. */
    val PARAGRAPHS: List<String> = listOf(
        "Dose is private alpha. It is a reminder app that one person built for their own medication " +
            "and is passing to a few people they know. It has had no outside review, no security " +
            "audit, and no testing on your phone in particular. It will change, and parts of it may " +
            "still be wrong.",

        "It is not medical advice and it is not a medical device. Dose decides nothing about your " +
            "medication: it holds the times you type in and makes noise at them. Nothing in it - not " +
            "the wording, not the schedule, not the calendar - is a recommendation about what to take, " +
            "how much, or when to change anything. Anything worth changing, change it with whoever " +
            "prescribes you.",

        "Do not let it do your remembering for you. Reminders can fail quietly: Android can defer an " +
            "alarm for hours under battery optimisation, an update can revoke a permission, a crash or " +
            "a force-stop can leave a day unasked, and any notification can simply be missed. For " +
            "medication where a missed dose actually matters, keep your own check as well - a box, a " +
            "second alarm, a person.",

        "There is no warranty. To the fullest extent the law allows, this app is provided as it is, " +
            "with no promise that it works, keeps working, or keeps your log intact. Use Export CSV so " +
            "you hold your own copy - do it before a factory reset or before handing the phone to " +
            "anybody.",

        "You are responsible for your own health, including checking what you have actually taken. " +
            "The person who built this app and the person who sent it to you accept no liability for " +
            "any loss, injury or damage arising from using Dose or from relying on it.",

        "Nothing here leaves the phone. Dose holds no network permission at all, so it could not send " +
            "your medication list anywhere even if it tried; the log lives in an encrypted database on " +
            "this device, behind your fingerprint or PIN. There is no account and no server, nobody " +
            "can look at your log, and uninstalling deletes it.",

        "Alpha means you may find something broken. Tell whoever sent you the copy - but treat the app " +
            "as the unreliable party in the arrangement, not yourself.",
    )

    /**
     * What the installed APK calls itself. Read from the package instead of baked in as a constant, so
     * the number on the screen cannot disagree with the number on the file someone is installing.
     */
    @Suppress("DEPRECATION")
    fun version(context: Context): String = runCatching {
        val info = context.packageManager.getPackageInfo(context.packageName, 0)
        "${info.versionName} (${info.versionCode})"
    }.getOrDefault("unknown version")
}

/**
 * The first-run screen: everything above, then one button.
 *
 * There is no "decline" path other than uninstalling, which is honest - an app you cannot use without
 * accepting its terms is not offering a choice you can take. The button is deliberately worded as an
 * acknowledgement of the content rather than as "OK".
 */
@Composable
internal fun DisclaimerGate(context: Context, onAccept: () -> Unit) {
    Column(
        modifier = Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(20.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text(
            "Before you start",
            style = MaterialTheme.typography.headlineSmall,
            fontWeight = FontWeight.SemiBold,
        )
        Text(
            "Dose " + Disclaimer.version(context) + " - a personal alpha, not a product",
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        HorizontalDivider()
        DisclaimerParagraphs()
        Button(
            onClick = onAccept,
            modifier = Modifier.fillMaxWidth().padding(top = 4.dp),
        ) { Text("I have read this - let me in") }
        Text(
            "You can read all of it again any time under Setup. If any of it is a problem for you, " +
                "the honest answer is to not install this build.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(Modifier.height(24.dp))
    }
}

@Composable
private fun DisclaimerParagraphs() {
    Disclaimer.PARAGRAPHS.forEach {
        Text(it, style = MaterialTheme.typography.bodyMedium)
    }
}

/** The same text again, in Setup - the version that is allowed to be boring. */
@Composable
internal fun DisclaimerSection(ackDayKey: String) {
    HorizontalDivider()
    Text("About this build", style = MaterialTheme.typography.titleSmall)
    Text(
        if (ackDayKey.isBlank()) "Not yet acknowledged." else "Acknowledged on " + ackDayKey + ".",
        style = MaterialTheme.typography.labelMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
    DisclaimerParagraphs()
}
