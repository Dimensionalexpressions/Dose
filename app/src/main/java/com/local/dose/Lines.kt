package com.local.dose

/**
 * The voice of the app, escalating with the retry ladder.
 *
 *   tier 1  the scheduled knock (wake + an hour)
 *   tier 2  retry 1
 *   tier 3  retry 2
 *   tier 4+ annoying mode, once per nag interval, and it does not stop there: the ladder keeps going
 *           until something is answered, so tiers 5 and 6 exist to keep the chase rising instead of
 *           repeating one sentence all afternoon
 *
 * Tone is a setting: 0 clean (what it ships as), 1 smart-arse, 2 asshole. Every tone escalates,
 * because a tenth ask in the same gentle sentence is not a tenth ask - but only tone 2 swears, and
 * only from the third ask on, so the swearing still means "you are being chased" rather than
 * "this app is always like this". The tier 3 lines in tone 2 are the words the owner asked for;
 * everything above them is written to land at the same height.
 *
 * Above [MAX_TIER] the last pool keeps rotating rather than running dry. Asking more times than that
 * is not something language can escalate past; the interval and the fact that it is still arriving
 * are the message.
 */
class Lines {

    fun body(tier: Int, tone: Int, seed: Int): String {
        val pool = POOL[clampTone(tone)][tier.coerceIn(1, MAX_TIER) - 1]
        return pool[pick(pool.size, seed)]
    }

    /**
     * The first line a tier would ever show, for the Setup screen to print beside a tone's name.
     * Not rotated: someone choosing a voice should be reading the same sentence every time, and a
     * sample that changes each redraw is an advert, not a sample.
     */
    fun sample(tone: Int, tier: Int): String =
        POOL[clampTone(tone)][tier.coerceIn(1, MAX_TIER) - 1][0]

    /** How many distinct rungs there are. Setup and the debug hook print up to this, no further. */
    fun maxTier(): Int = MAX_TIER

    fun title(pendingCount: Int, discreet: Boolean): String = when {
        discreet && pendingCount <= 1 -> "1 thing due"
        discreet -> "$pendingCount things due"
        pendingCount <= 1 -> "1 med due"
        else -> "$pendingCount meds due"
    }

    /**
     * The names on an ask, one per dose, each with the minute it was due beside it.
     *
     * Until 2026-11-29 the ask said only what was waiting: "1 med due" over a creative line over
     * "Metformin 500". That leaves out the one number the person cannot get from anywhere else while the
     * card is in front of them. A card at 09:14 for a dose scheduled at 08:00 reads exactly like a card at
     * 14:14 for a dose scheduled at 14:00 - and they are opposite situations: one is a knock arriving on
     * time, the other is six hours of not taking something. With several medicines the card is worse,
     * because a list of names at several different times says nothing about which of them is overdue and
     * which is about to come. The status-bar clock is not the answer either: it says when this card
     * arrived, and the ladder changes that every time it climbs.
     *
     * [items] is each name paired with the moment its dose was due, in the order the names are listed, and
     * 0 for a dose with no minute of its own - which is what a wake dose is before anybody has woken up.
     * [timeOf] turns a moment into words in the phone's own 12/24-hour style; it is passed in rather than
     * called here because this file is the one place the app's wording can be read without a phone, and
     * that is worth keeping.
     *
     * The list stays one entry per dose - the card counts doses by counting entries, and a minute is not a
     * medicine. So when every dose shares one minute, which is the ordinary morning bundle, the minute is
     * stated once at the end of the list rather than shouted beside every name. Separate minutes are
     * stated beside each name, because then the times are the news. And if any dose has no minute to show,
     * no dose gets one: a list where three entries carry a time and the fourth does not invites the
     * reading that the fourth has none, which is a guess about someone's medication.
     */
    fun askNames(items: List<Pair<String, Long>>, timeOf: (Long) -> String): List<String> {
        if (items.isEmpty()) return emptyList()
        val minutes = items.map { (name, at) ->
            if (at > 0L) timeOf(at).takeIf { it.isNotBlank() } else null
        }
        if (minutes.any { it == null }) return items.map { it.first }
        val distinct = minutes.filterNotNull().distinct()
        if (distinct.size > 1) return items.mapIndexed { i, (name, _) -> "$name (due ${minutes[i]})" }
        val one = distinct[0]
        val last = items.size - 1
        return items.mapIndexed { i, (name, _) ->
            when {
                items.size == 1 -> "$name  (due $one)"
                i == last -> "$name  (all due $one)"
                else -> name
            }
        }
    }

    /**
     * The quiet note a day-end leaves behind. It says "left unanswered" instead of "marked missed",
     * because the day-end genuinely does not know: it knows nobody said anything. A person can put the
     * words "not taken" on a dose themselves, and the app's own guess should not wear the same sentence
     * as something they said. It also names where the day closed, because in the shift-work mode the day
     * ends at a wake-up and "at midnight" would be a lie.
     */
    fun dayClosed(count: Int, atWake: Boolean): String {
        val where = if (atWake) "when your day closed at your wake-up" else "when the day closed at midnight"
        return "$count ${pl(count, "dose", "doses")} left unanswered $where. Nobody said anything, " +
            "which is not the same as not taking them - if one was taken, put it right in History."
    }

    fun reasonChips(): List<String> = listOf(
        "ran out",
        "threw it up",
        "took it later",
        "doctor said stop",
        "forgot",
        "didn't want to",
    )

    private fun pl(n: Int, one: String, many: String) = if (n == 1) one else many

    /** Rotation instead of randomness: the same seed always gives the same line, so a re-posted
     *  notification never changes text underneath someone who already read it. */
    private fun pick(size: Int, seed: Int): Int {
        val a = floorMod(seed, size)
        val b = floorMod(seed / 7, size)
        return if (a == b) floorMod(a + 1, size) else a
    }

    private fun floorMod(value: Int, size: Int): Int {
        val m = value % size
        return if (m < 0) m + size else m
    }

    private fun clampTone(tone: Int): Int = when (tone) {
        0 -> 0
        1 -> 1
        else -> 2
    }

    private companion object {
        fun arr(vararg lines: String): Array<String> = arrayOf(*lines)

        /** Rungs in the ladder. Higher tiers are never invented on the fly: past this, tier 6 repeats. */
        const val MAX_TIER = 6

        private val POOL: Array<Array<Array<String>>> = arrayOf(
            // tone 0 - clean. The default, and the one that can be on a shared lock screen.
            arrayOf(
                arr(
                    "Breakfast is done. Meds next - tap Taken when they're down.",
                    "Time for your meds. It's one tap, then nothing else today.",
                    "Meds. Then you're free of this until tomorrow.",
                ),
                arr(
                    "Still waiting on your meds. They won't take themselves.",
                    "Second ask. Tap Taken or Skip and I'll leave it there.",
                    "Still on the list. Two taps and it's off your plate.",
                ),
                arr(
                    "Third ask. Please take them and I'll stop.",
                    "They're still sitting there. One tap fixes this.",
                    "Third ask, still kindly. Take them when you can - then tell me you did.",
                ),
                arr(
                    "Checking in again. Take them and I'll be quiet until tomorrow.",
                    "Last kind way I know how to ask: take the meds.",
                    "One more knock. Take them, tell me, and go back to your day.",
                ),
                arr(
                    "It's been a while now. The meds are still the one thing standing between you and " +
                        "a quiet phone.",
                    "This is the point where a dose usually gets forgotten and then resented later. " +
                        "Take it now and it's just a pill.",
                    "No judgement, still asking. Water, pill, tap Taken. Then you're done with me.",
                    "If something is wrong - ran out, felt sick, don't want it - say Skip and tell me " +
                        "why. That's a real answer too.",
                ),
                arr(
                    "I'll keep asking until one of the buttons gets a tap. Taken, Skip or Not now - all " +
                        "three shut me up, and the first two finish it.",
                    "Still here. Nothing is missed yet, because nothing is finished until you say " +
                        "something. Take them, or tell me you didn't.",
                    "This is the long part of the day. It ends the moment you answer; it doesn't end on " +
                        "its own.",
                    "Whatever the reason is, it fits on a button. Say what happened and I'll drop " +
                        "it for good.",
                ),
            ),
            // tone 1 - smart-arse. Pushes, needles, never swears: that is what tone 2 is for.
            arrayOf(
                arr(
                    "An hour up. Meds. One tap.",
                    "Up, ate, alive. Now the meds.",
                    "Coffee's in. Pills next. Not a difficult sequence.",
                ),
                arr(
                    "Second knock. Meds, now.",
                    "An hour gone. Tap Taken or Skip.",
                    "Round two. You know what round two is for.",
                ),
                arr(
                    "Third time. Just take them.",
                    "This is the last quiet ask.",
                    "Third ask. Take them so we can both get on with the day.",
                ),
                arr(
                    "Still nothing. Taken or Skip - pick one and I shut up.",
                    "Every knock is 10 seconds. You're choosing not to spend 10 seconds.",
                    "You've scrolled past harder things than a pill. Go do the pill.",
                ),
                arr(
                    "We're well past the point where this is forgetfulness. It's a stance. Take the " +
                        "pill or state the stance.",
                    "The pill is on the counter. You are not. One of you should be.",
                    "I've asked enough times that the phone must feel like a parent. Fine - swallow.",
                    "Sixth idea, same one: meds. Not clever, just correct.",
                ),
                arr(
                    "I'm not going to stop, and we both know the only thing that stops me is a button.",
                    "Every buzz is me being right and you being busy. Take them and win the argument.",
                    "You can ignore me. You can't ignore the prescription. One of us is going to be " +
                        "tired today.",
                    "Last kind phrasing left: do the thing, tap the thing, we never speak of it again.",
                ),
            ),
            // tone 2 - asshole. Chosen, never shipped. Tier 3 is where the boots come off; those lines
            // are the owner's own words, plus more at the same height. Mean about the avoiding, never
            // about whether they deserve to be here: the point is to get the pill swallowed.
            arrayOf(
                arr(
                    "You're awake and you've eaten. Take the pills before the nagging starts.",
                    "One hour done. Meds. Don't make this a thing.",
                    "Pills. Now. Before I start getting creative with the wording.",
                ),
                arr(
                    "An hour wasted. Take them before I get creative.",
                    "Second knock. The pills aren't going to take themselves out of spite.",
                    "You forgot again, didn't you. That is exactly why I'm here.",
                ),
                arr(
                    "Take your fucking meds, stupid.",
                    "Did your stupid ass take your meds?",
                    "This is the third reminder. TAKE YOUR MEDS, STUPID.",
                    "Third ask. You have time to breathe but not to swallow?",
                    "Stop putting it off. It is one pill, not a life project.",
                ),
                arr(
                    "Your family would like you to take your meds. Do it for them.",
                    "Take your fucking meds, stupid.",
                    "You woke up. You ate. Now stay alive for another 24 hours - pills.",
                    "The pills know what you're doing. Take them.",
                    "Do it for them. Then go back to bed.",
                    "Four asks. My patience left an hour ago; the pills are still sitting there.",
                    "You would rather be insulted than take a pill. Fine. I'll keep going.",
                    "Take them, then go back to whatever you were avoiding.",
                ),
                arr(
                    "Fifth time. At this point you're not forgetting, you're negotiating with a pill.",
                    "The whole house of cards here is one swallow and you're stalling it on purpose.",
                    "Take the fucking meds and I'll go back to being a normal app. That's the whole deal.",
                    "I could be funnier about this, but you keep making the same joke twice a day.",
                    "Water. Mouth. Swallow. It's not a ritual, it's Tuesday.",
                ),
                arr(
                    "Six asks. I'll outlast you - I don't sleep, you do, and you're still not medicated.",
                    "This is the part where you take them just to shut me up. Take them. Either reason " +
                        "works. Just take the fucking things.",
                    "You can beat me or medicate yourself. One of those makes your afternoon better.",
                    "Not taking them? Say Skip and I'll drop it like a bad habit. Silence is not an " +
                        "answer, it's just louder.",
                    "Still my favourite project. Swallow something, prove to me there's hope.",
                ),
            ),
        )
    }
}
