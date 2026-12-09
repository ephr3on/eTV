package app.etv.launcher

import app.etv.cast.CastService
import app.etv.cast.SubtitleSearch

/**
 * Customise → Cast: on / off, where phones find the TV, and the subtitles' size.
 */
internal fun SettingsActivity.castPane() {
    val on = Cast.enabled(this)

    row(
        "cast", "Cast",
        detail = if (on) Cast.status(this) else "Off. Phones can't send videos to this TV.",
        toggle = on,
    ) {
        Cast.setEnabled(this, !on)
        // It takes a moment to start: show how it went.
        pane.postDelayed({ if (!isFinishing) render() }, 1_500L)
    }
    if (!on) return

    val quality = Cast.prefs(this).getInt(CastService.KEY_QUALITY, 0)
    val qualities = listOf(0, 2160, 1080, 720, 480, 360)
    val qualityNames = listOf("Automatic", "4K", "1080p", "720p", "480p", "360p")
    row(
        "cast_quality", "Quality", qualityNames[qualities.indexOf(quality).coerceAtLeast(0)],
        detail = "For videos that come in several", opens = true, rerender = false,
    ) {
        menu(
            "Quality",
            qualityNames,
            note = "Automatic follows the connection. A chosen quality is the most the TV plays (or the " +
                "nearest below it); Green on the remote changes it during a video.",
            current = qualities.indexOf(quality).coerceAtLeast(0),
        ) { which ->
            Cast.prefs(this).edit().putInt(CastService.KEY_QUALITY, qualities[which]).commit()
            focusKey = "cast_quality"
            render()
        }
    }

    val autoplay = Cast.prefs(this).getBoolean(CastService.KEY_AUTOPLAY, true)
    row(
        "cast_next", "Play the queue",
        detail = if (autoplay) "The next film starts by itself" else "One film at a time",
        toggle = autoplay,
    ) {
        Cast.prefs(this).edit().putBoolean(CastService.KEY_AUTOPLAY, !autoplay).commit()
    }

    val size = Cast.subtitleSize(this)
    row("cast_subs", "Subtitles", Cast.subtitleSizes[size], detail = "Their size on the TV", opens = true, rerender = false) {
        menu(
            "Subtitles",
            Cast.subtitleSizes,
            note = "How large subtitles are on the TV. Yellow on the remote shows the subtitles list, during a video.",
            current = size,
        ) { which ->
            Cast.prefs(this).edit().putInt(Cast.SUBTITLE_SIZE, which).apply()
            focusKey = "cast_subs"
            render()
        }
    }

    // The languages the TV looks for online, in order.
    val langCodes = SubtitleSearch.choices.map { it.first }
    val langNames = SubtitleSearch.choices.map { it.second }
    for ((n, key) in listOf(1 to CastService.KEY_SUB_LANG_1, 2 to CastService.KEY_SUB_LANG_2)) {
        val def = if (n == 1) "ar" else "en"
        val code = Cast.prefs(this).getString(key, def) ?: def
        val names = if (n == 1) langNames else listOf("None") + langNames
        val codes = if (n == 1) langCodes else listOf("none") + langCodes
        val current = codes.indexOf(code).coerceAtLeast(0)
        row(
            "cast_lang_$n", if (n == 1) "Subtitle language" else "Second subtitle language", names[current],
            detail = if (n == 1) "Looked for online first" else "Looked for next",
            opens = true, rerender = false,
        ) {
            menu(
                if (n == 1) "Subtitle language" else "Second subtitle language",
                names,
                note = "The TV looks for subtitles online for each film (no account needed): these languages " +
                    "come first. Yellow on the remote shows what it found.",
                current = current,
            ) { which ->
                Cast.prefs(this).edit().putString(key, codes[which]).apply()
                focusKey = "cast_lang_$n"
                render()
            }
        }
    }

    group("On the remote, during a video")
    note(
        "OK pauses · Left / Right skip 10 seconds · Green: quality · Yellow: the subtitles list (choose, " +
            "change the timing, or take one found online) · Red: the queue · ⏭ ⏮ the next or previous film · " +
            "Blue: sound track.",
    )

    group("How to")
    note(
        "In Safari on your iPhone, the Castify button on a video sends it here. The TV then plays it by " +
            "itself: you can lock the phone or close Safari, and use the remote. The name phones see is " +
            "the same as AirPlay's (“${Cast.name(this)}”).",
    )
    Cast.address(this)?.let { where ->
        note("If Castify doesn't find the TV by itself, type this address into it: $where")
    }
    note(
        "A film you stop part-way carries on from there next time you send it. Films added to the queue play " +
            "one after the other; one that won't play (its link expired) is skipped, and sending it again " +
            "from the same page fixes it. During the athan it pauses, and carries on afterwards.",
    )
    note("Like AirPlay without a code, anyone on your Wi-Fi can send a video to the TV.")
}
