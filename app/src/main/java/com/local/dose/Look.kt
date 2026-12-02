package com.local.dose

import android.content.Context
import android.content.res.Configuration
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.toArgb

/**
 * The two looks this app can wear, and how a choice turns into one of them.
 *
 * Both schemes are Material's own, untouched. That is a decision, not an oversight: this app's colours
 * were never invented by this app, and adding a dark mode is a reason to answer what the dark version of
 * each colour is - it is not a reason to repaint the light one somebody uses every morning and has
 * learned the shape of. The colours here that *mean* something are fixed by hand and sit outside all of
 * this: see [LogColor], and the day's verdict sheet in `Screens.kt`, for why those refuse to move.
 *
 * The point of the file is `wantsDark` and `looksDark`: one place that answers "dark or light?", so the
 * setting in Setup, the window's first frame, and the cards on it cannot each hold their own opinion of
 * what the screen looks like.
 */
internal object Look {

    /**
     * What the app draws on a light screen, unchanged: Material's defaults, no overrides. If a colour is
     * ever chosen deliberately, it is chosen here, and chosen for both looks in the same edit.
     */
    fun light(): ColorScheme = lightColorScheme()

    /**
     * The same colours in their dark versions, taken from the same source so the two cannot drift apart:
     * every role this app reads - text, disabled text, the red of a warning, the grey of a footnote -
     * already has a dark counterpart that has been worked out somewhere, and none of it is invented here.
     */
    fun dark(): ColorScheme = darkColorScheme()

    /**
     * The background behind each scheme, for the one frame this app does not draw.
     *
     * The system paints the window before Compose has produced anything, and until now it always painted
     * the pale one, because that is what the app's theme in `values/` says. Choose night on a phone that
     * stays pale and the app would open as a pale rectangle for a beat before turning dark - a light
     * switched on in the doorway of the very room this setting exists to protect. The colour is read out of
     * the two schemes above rather than written down again, so the frame the system paints and the frame
     * Compose paints cannot drift apart, not even when Compose changes its mind about what those
     * backgrounds are.
     */
    fun windowBackground(dark: Boolean): Int =
        (if (dark) dark() else light()).background.toArgb()

    /** Whether the phone itself is set dark. Consulted only ever to obey choice 0. */
    fun systemIsDark(context: Context): Boolean =
        context.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK ==
            Configuration.UI_MODE_NIGHT_YES

    /**
     * Dark or light, for callers standing outside a composition - the window's background, the colour of
     * the icons along the top. Inside a composition, ask `isSystemInDarkTheme()` for the phone's half of
     * the answer instead: that one is watched by Compose and redraws when the phone turns night; this one
     * is a reading of a configuration, which is exactly right for a window that is being built.
     */
    fun wantsDark(context: Context, mode: Int): Boolean = when (mode) {
        Engine.THEME_LIGHT -> false
        Engine.THEME_DARK -> true
        else -> systemIsDark(context)
    }

    /**
     * The choice in words, for the log and nowhere else. A line about this setting has to be readable
     * from a terminal without knowing that 2 means dark, and "drawing dark, because it was asked to"
     * also answers the next question the reader has, which is whether the phone was overruled.
     */
    fun name(mode: Int): String = when (mode) {
        Engine.THEME_LIGHT -> "light, because it was asked to"
        Engine.THEME_DARK -> "dark, because it was asked to"
        else -> "what the phone is doing"
    }
}

/**
 * Whether the screen as drawn is a dark one, for the handful of colours this app fixes by hand instead of
 * taking from the theme.
 *
 * That used to ask the phone. Asking the phone was harmless while the app could only ever be light, and
 * became a bug the moment it could be told to be dark on a pale phone: the verdict sheet would have kept
 * its pale green while its own words went the colour of a night sheet. The scheme actually being drawn
 * cannot disagree with the screen the way two sources of truth can, so that is what gets asked.
 */
internal fun ColorScheme.looksDark(): Boolean = background.luminance() < 0.5f
