package app.etv.launcher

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

    val size = Cast.subtitleSize(this)
    row("cast_subs", "Subtitles", Cast.subtitleSizes[size], detail = "Their size on the TV", opens = true, rerender = false) {
        menu(
            "Subtitles",
            Cast.subtitleSizes,
            note = "How large subtitles are on the TV. Yellow on the remote switches them, during a video.",
            current = size,
        ) { which ->
            Cast.prefs(this).edit().putInt(Cast.SUBTITLE_SIZE, which).apply()
            focusKey = "cast_subs"
            render()
        }
    }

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
        "A film you stop part-way carries on from there next time you send it. During the athan it pauses " +
            "like everything else, and carries on afterwards.",
    )
    note("Like AirPlay without a code, anyone on your Wi-Fi can send a video to the TV.")
}
