# eTV — a calm Sidi Bou Said launcher for Android TV

A home screen with arched-door app tiles, a quiet clock and greeting, today's prayer times, and nothing that
moves on its own. No ads, no autoplaying previews, and no libraries in the launcher itself. It connects to this
repository on GitHub to look for a new version of itself (you can switch that off), and, for the athan, to the
prayer-time source you choose and the Internet Archive for the recordings you pick. It's also an AirPlay
receiver: your iPhone, iPad or Mac can show its screen, a video or music on the TV whenever you like. And
with **eTV Cast**, a film from a website in Safari plays on the TV by itself: the phone only sends the link.

## Themes

Customise → Theme switches the whole home screen, not just its colours. Each has its own highlight colours;
your apps, home row and settings stay the same.

| Theme | What it's like |
|---|---|
| **Classic** | Today's eTV: the arched doors in a row, greeting and clock above, the dock at the bottom |
| **Doorway** | Calmer: the prayer times down one top corner and Search / Inputs / All apps / Settings as round buttons down the other, framing the greeting and clock; the selected app named under the doors, Now playing at the foot |
| **Riad** | Daylight: blue doors with brass studs on a whitewashed wall, tabs along the top, an **Inputs** row (Live TV, HDMI) on the home screen, a band of blue-and-white tiles |
| **Cartouche** | Pharaonic: lapis and gold, apps as cartouches, the clock in a cartouche, a side rail for the sections, a papyrus frieze (Reem Kufi type) |
| **Lantern** | One door at a time: the selected app large and lit in the middle, its neighbours fading away; along the top, the clock and the buttons mirror each other on either side of the prayer times, which show one at a time the same way (the next prayer large, its neighbours fading); the prayer names, the clock and the buttons all start on one top line |

The remote works the same everywhere: arrows move within the doors, buttons, inputs or Now playing, stop at the
ends of a row, and moving back into the doors returns to the app you were on.

## Using it with the remote

Made with the Philips remote in mind (works with any Android TV remote).

| On the home screen | What it does |
|---|---|
| Left / Right | Move between apps (the selected arch fills with your highlight colour). The app in the middle of the row is selected when you arrive |
| OK | Open the app |
| Hold OK, or Options / Info | Options for the selected app: Open, Move, Remove from home, App info |
| Move → Left / Right → OK | Re-order the home row |
| 1 – 9 | Open the app in that spot on the home row |
| 0 or Red | All apps |
| Green or Sources | Inputs (HDMI etc.) |
| During the athan | Nothing, until it and the dua are over (only the private code ends it early) |
| Yellow | Search |
| Blue, or Options with nothing selected | Customise |
| Down | Dock: Search, Inputs, All apps, Settings |
| Home, from another app | Back to exactly where you were: the same app on the row, dock button, or place in All apps |
| Home again (already in eTV), or Back | The app in the middle of the row |

Left / Right stop at the ends of the home row and the dock, and Up from the dock returns to the app you were on.

In **All apps**: hold OK or press Options on an app to add it to home, hide it, open its info or uninstall it.
Channel + / − (or Page Up / Down) jump a screen at a time.

**Customise** (the Settings button) changes, instantly: highlight colour (Whitewash, Sand, Bougainvillea, Sea glass),
background (Sea blue, Night, Dusk), background arches, greeting (Arabic and English / Arabic / English / off),
12- or 24-hour clock, date, arch size, app icon or letter inside each arch, when app names show, hidden apps,
which of the buttons show (Search, Inputs, All apps; Settings is always there, and the remote's shortcuts work either way), and resetting the home row. It also lists the remote shortcuts and opens the Home button setup.

Options that are simply on or off have a switch; a line under each option says what it does; options with a
**›** open a panel at the right edge, in the theme's colours, where the current choice has a filled doorway.
Up / Down stop at the ends, **OK** chooses, **Back** closes. Going back into a category returns to the option you
were on.

## Now playing

When another app plays in the background (say you press Home while a SmartTube video is running), a slim bar
fades in between the doors and the dock buttons: the artwork in a small arched window, the app
and title, the time, and round previous / play-pause / next studs. The door studs under the date light up one
by one as it plays. Press **Down** from the apps (or **Up** from the dock) to reach it, **Left / Right** to move along it (**OK** on
the artwork opens the app on its player), **Up** for the apps and **Down** for the dock.

It stays while something plays, and for 2 minutes after you pause (15 seconds after it stops), so you can
still resume from home. Then it fades away, and it disappears as soon as the app closes its player.

Android only shares what other apps are playing with apps that have *notification access*. eTV uses it for
nothing else: it ignores every notification and keeps nothing. TVs often hide that switch, so give it once
from your Mac (`make-default.sh` does this too):

```sh
adb shell cmd notification allow_listener app.etv.launcher/app.etv.launcher.MediaListener
```

Customise → Now playing shows whether it's set up, and turns the card off.

## Athan

The five prayer times (and sunrise) are on the home screen in every theme, the next prayer marked with how
long until it, and the Hijri date sits under the date. When a prayer's time comes, the athan plays:

- whatever is playing on the TV (YouTube, SmartTube, music, a film) pauses, and the athan screen comes up;
- after the athan, Sheikh al-Sha'rawi's dua after the athan (دعاء الشعراوي بعد الأذان);
- then the athan screen closes and what was playing carries on.

Nothing on the remote ends it early: OK, Back, Stop and Pause do nothing, and if Home or an app's button hides
the athan screen it comes straight back, with anything that started playing paused again. Only the code, typed
on the number keys, ends it before the athan and the dua are over. eTV comes with one built in (the owner knows it;
this repository only holds a salted hash of it), and Settings → Athan → Code to end the athan early can replace it
with your own. Volume works as always. Afterwards the TV's volume and mute are put back exactly, and what was
playing carries on by itself.

Everything is in **Settings → Athan**. Under the switch, today's times show in a small frame with the next one
lit, so every change to the city, the method or a prayer shows straight away. With the athan off, only the
options for the times on the home screen remain.

**Hearing a recording before you choose it.** In the Fajr athan, the other prayers' athan, a single prayer's
recording or the dua, moving onto a recording plays it (after a moment, so passing over one stays quiet), fading
in from the start, with the time under it. **OK** chooses it, **Play / Pause** pauses it or plays it again, moving
on stops it. A recording that isn't on the TV yet is fetched first, once, and kept. This is only a preview: it
doesn't lock the remote or change the volume, unlike *Listen now*.


| Option | What it does |
|---|---|
| Athan at prayer times | On / off for all of it (the times still show on the home screen) |
| City | Search for your city, or let the TV find it from its internet connection |
| Prayer times from | **aladhan.com** (worked out online for your city; the default), **a mosque** (the times it publishes on mawaqit.net: mosques near your city, or search by name), or **on the TV** (no internet) |
| Calculation method, Asr, Fajr and Isha in summer | How the times are worked out (Muslim World League, Egyptian, Umm al-Qura, Diyanet, ...) |
| Fajr athan / Athan for the other prayers | Makkah's Fajr athan and Makkah's athan by default; also Ali Mulla, Al-Aqsa, Cairo (Abdul Basit, Al-Husary, ...), Tunisia, or your own recording from a link. Each one plays as you move onto it |
| After the athan | Sheikh al-Sha'rawi's dua, your own recording from a link, or no dua |
| Each prayer | A panel that stays open: its athan on / off, its own recording, **Left / Right** to move it a minute at a time (OK puts it back), or a fixed time (OK, then Left / Right five minutes at a time); the time it will be today follows each change |
| What's playing on the TV | Pause, then carry on (default) / Pause / Keep playing |
| Athan volume | As the TV is, or a set level (it un-mutes the TV and puts the volume back afterwards) |
| Code to end the athan early | The built-in code, or your own 4–12 digit one (asks for the current code first); typed on the remote's number keys during the athan, it ends it |
| Listen now | Plays the next athan and the dua straight away (to the end, like the real one) |
| On the home screen | Prayer times, sunrise, Hijri date (and a ±day adjustment for the month's start) |
| In Lantern | One at a time (the next prayer large, its neighbours fading; the default), a line through the day, the sun's path over the lit door, or at the foot of the screen |

The times from aladhan.com or the mosque are kept on the TV, so they work without internet; whenever they're
missing, the TV works them out itself with the same method. Makkah's athan and Makkah's Fajr athan are inside eTV;
the other recordings and the dua are fetched once when you choose them and kept on the TV (until then Makkah's athan
plays). The built-in recordings are from *Azaan of World Mosques* on the Internet Archive, marked public domain.

The athan only plays while the TV is on (not in standby). To pause other apps most reliably eTV uses the same
permission as *Now playing*; to bring the athan screen up over any app it uses the Home button helper or the
"display over other apps" permission, which `make-default.sh` gives:

```sh
adb shell appops set app.etv.launcher SYSTEM_ALERT_WINDOW allow
```

## AirPlay

eTV is always ready for AirPlay, like an Apple TV: an iPhone, iPad or Mac on the same Wi-Fi sees the TV as
**eTV** (you can rename it) and can play on it at any time, whatever is on screen.

- **Your whole screen:** Control Centre → Screen Mirroring → eTV.
- **A video** (Photos, Safari, YouTube and other apps with the AirPlay icon): the AirPlay icon → eTV. The TV
  plays the video itself, so your phone stays free.
- **Music and podcasts:** the AirPlay icon in Music, Spotify, Podcasts → eTV. The artwork shows in an arched
  window, with the song and how far along it is.

When something starts, the AirPlay screen comes up by itself over whatever was on; when it ends (or you
press **Back**), you're back where you were. Nothing comes up just because a device looked at the TV.

| On the AirPlay screen | What it does |
|---|---|
| Back | Ends a mirrored screen or a video (the video's bar goes first). With music: back to where you were, and the music carries on |
| OK, Play / Pause | Pause / play |
| Left / Right | A video: 10 seconds back / on. Music: the previous / next song |
| Up / Down | A video: shows its bar (time, how far along) |
| Stop | Ends it |

Music, and a video you leave with Home, carry on and show in **Now playing** on the home screen (play / pause,
previous / next; OK on the artwork opens the AirPlay screen again). A mirrored screen ends when you leave it.

**During the athan** AirPlay is quiet like everything else: a video on the TV pauses, music on the phone pauses,
a mirrored screen goes silent behind the athan screen, and nothing sent meanwhile is heard or shown. Afterwards
the sound comes back and what was playing carries on (if *What's playing on the TV* is set to carry on).

**Customise → AirPlay**: on / off, the name your devices see, *Ask for a code* (the TV shows a code to type
on a device before it can play; off by default, so anyone on your Wi-Fi can play), the largest size for
mirrored screens, and H.265 (switch it off if a mirrored screen stays black).

The receiver is [flymop/airplay-tv](https://github.com/flymop/airplay-tv)'s engine (UxPlay, OpenSSL, FFmpeg's
ALAC decoder, Oboe, Media3), in `airplay/`. It runs in a process of its own, so nothing in it can take the home
screen down; if it ever stops, going Home starts it again. It keeps the TV awake only while a device is
connected. It needs Android 8 or newer (older TVs still run eTV, without AirPlay). See `airplay/NOTICE.md`.

## eTV Cast

A film or video from a website, sent from the **Castify** app on your iPhone or from Safari (Castify's
extension), and then played by the TV itself. Unlike AirPlay, the phone isn't part of it once the film
starts: lock it, close Safari, leave the house; the film plays on, and the remote does everything.

**One TV, three ways, one queue.** The TV is found once, however many ways it answers (eTV, its Chromecast
built-in, its AirPlay). Each film goes one of three ways, chosen on the phone (with a default you set):

- **eTV**: eTV's own player, with the website's headers. Plays the most sites. The default.
- **Chromecast**: eTV hands the link to the TV's own Chromecast built-in (Google's player), the way a phone
  would, and follows it to the end.
- **AirPlay**: eTV hands the link to its own AirPlay receiver, the way an iPhone would, and hears when it ends.

Whichever way a film goes, it's in the same queue, the remote on the phone works the same, and the next film
starts by itself, its own way. Chromecast and AirPlay get only the link (no headers), and choose subtitles
and quality themselves.

**Private.** A film sent from a private tab (Safari's, or Castify's) leaves no trace on the TV: it isn't
saved in the queue or in where you got to, phones in ordinary tabs see it as "Private video", and it's gone
when the private session ends (when the last private tab closes, from the phone, or after half an hour with
nothing private playing). The TV shows a small mark next to its title.

**Always in step.** The TV keeps what plays, the queue and the settings (your subtitle languages, their look,
the default way) for every phone: the Castify app, Safari's Castify and the TV's own screen always show the
same, and a change on one shows on the others in a second or two.

The phone sends the video's link together with the headers the website's own player used (Referer, Origin,
the browser's name, cookies), so the video's server answers the TV like it answers the website. Subtitle
files the website uses (WebVTT, SubRip, ASS) come along too.

The Cast screen is WanaSi's player in eTV's colours: the film, and when you ask for them, the controls over
it — Back and the title at the top (the **Queue** at the end), ⏮ −10 ⏯ +10 ⏭ in the middle, and at the
bottom **Subtitles**, **Sound**, **Quality**, the **Sleep timer** and the **speed** over the progress bar. A
white ring shows where the remote is; the highlight colour shows progress and what's switched on. Subtitles,
Sound, Quality and the Queue have a coloured dot: the remote's key that opens them straight away. Each opens
eTV's side panel, like Customise's.

| Just the film | What it does |
|---|---|
| OK, Play / Pause | Pause / play, and shows the controls |
| Left / Right, ◀◀ / ▶▶ | Skips at once: only the bar shows, with a bubble saying where it lands. 10 seconds, then 30, 1 minute, 2 minutes the longer you go; it jumps a moment after the last press (OK: now) |
| Up / Down, Info | Shows the controls |
| P+ / P− (Page up / down) | 5 minutes on / back |
| ⏭ / ⏮ | The next / previous film in the queue (without a queue: half a minute) |
| 1 – 9 | 10 % – 90 % of the way through; **0** starts from the beginning |
| Yellow, Subtitles | **Subtitles**: Off, the film's subtitles, their timing (Left / Right on that line), and subtitles **found online** (OK downloads one and shows it) |
| Green | **Quality**: automatic, or one of the video's qualities (it carries over to the next films) |
| Blue, Audio | **Sound**: the video's sound tracks, when there are several |
| Red | **Queue**: OK plays a film; "Play the queue" on or off |
| Back | Leaves the film (where you got to is remembered) |
| Home | Leaves it playing: it's in **Now playing** on the home screen |

| With the controls up | What it does |
|---|---|
| (they open on the progress bar) | Left / Right skip, OK pauses / plays (or jumps now) |
| Up / Down | The buttons over the bar, then ⏮ −10 ⏯ +10 ⏭, then Back and the Queue |
| Left / Right, OK | Move along a row; OK presses |
| Back | Hides the controls |

They go away by themselves after 5 seconds of playing (paused, they stay). A film that won't play says why,
with **Try again**, **Next film** and **Close**; at the end of a film in the queue, **Up next** counts down
(**Play now** or **Cancel**). The **sleep timer** (at the end of this film, or in 15 minutes to 2 hours)
pauses the film and lets the TV go to sleep; in its last minute OK gives 15 more. Paused, the TV's own
screen saver may come on.

- **Carrying on.** A film you stop part-way carries on from there the next time you send it (from the same
  page), a few seconds early so you find your place. **0** starts it from the beginning instead.
- **The queue.** Films added from the phone play one after the other ("Up next" shows for a few seconds; OK
  plays it at once). It's kept when the TV is switched off. A film is never in it twice: sending one again
  (from the same page, the same stream, or with the same name on the same site) renews its link instead, or
  says it's playing already. A film whose link has expired by its turn is skipped; sending it again fixes it
  in place. A film's subtitles are kept on the TV as soon as it's queued, so they don't expire.
- **Quality.** For streams that come in several (most HLS and DASH): automatic, or one chosen with Green or
  from the phone, which then holds for the next films too (Customise → Cast sets the usual one). Every
  quality the stream has is listed, also 1080p and 4K where the TV's decoder is cautious about them; Castify
  sends the stream's master playlist (every quality), not the one quality the website's player was on.
- **Subtitles.** eTV draws them itself: the website's, files sent from the phone, and ones it **finds online
  by itself**. A few seconds after a film starts, the TV looks up its name (from the website's title, or the
  page's address) and lists the subtitles OpenSubtitles has for it. No account or key is needed: it goes
  through Stremio's free OpenSubtitles service. **Your languages** (up to three, in order; Arabic and English
  to start with) are set on the TV (Yellow → Settings → Languages) or in Castify, and with **Show by
  themselves** on, the first of them the film has shows by itself: the website's, or the best one found
  online. A language you add while a film plays shows at once. The panel lists yours first; every other
  language found is under "Other languages". If the website's title doesn't
  say which film it is, type its name in Castify on the phone. SubRip, WebVTT and ASS, in any text encoding
  (old Arabic, Cyrillic and other files read right), and their timing can be moved while the film plays.
  Subtitles inside the stream work too.
- **Streams made for one player only.** Some websites add a token to every request their own player makes,
  or put a picture in front of each piece of the film (".jpg" pieces). The TV does the same as their player,
  so these play too.
- **Every kind of stream:** HLS, DASH, Smooth Streaming, RTSP, live streams, and files: MP4, MKV, WebM, TS,
  FLV, and sound only (MP3, AAC, M4A, OGG, FLAC, WAV: the TV shows a calm screen).
- **Smooth on slow servers.** It keeps up to a minute and a half ahead (80 MB at most), and the last 15
  seconds behind, so going back is instant. It waits longer than usual for a slow server and, when the
  network hiccups, tries again by itself from the same moment.
- **When a link expires** (the website's links often only last a few hours), the TV says so; sending it
  again from the phone carries on where it stopped.
- **During the athan** it pauses like everything else, and carries on afterwards.
- **Copy-protected (DRM) videos** (Netflix, Disney+, ...) can't be sent this way; the TV says so.
- **Players that scramble their video** (XtremeStream, which Perverzija uses): they unscramble every piece
  of the film inside their own page, so there's no link any player could open. Castify sends their page
  instead, and eTV opens it full screen in its own web view, where the website's player plays the film
  itself, as in a browser (nothing is copied or unscrambled). It opens the player's own frame with the
  Referer the film site gave it, presses Play the way you would, fills the screen with the film and hides
  the rest of the page; if the player won't start that way, it opens the film site's page with the player
  in it. Pop-ups and pages jumping to other sites (ads) are stopped. It's in the queue like any film, the
  phone's remote works, it carries on where you were (on the phone, or before) and it waits for the athan.
  On the TV: OK pauses, Left / Right skip 10 seconds, P+ / P− 5 minutes, Up / Down say where you are,
  0 – 9 jump, ⏮ ⏭ the queue, Back leaves (where you got to is remembered). Subtitles and quality are the
  website player's own then.

**Customise → Cast**: on / off, the usual quality, playing the queue, subtitle size, the two subtitle
languages to look for online, and the TV's address for setting up Castify by hand.

What the phone does (subtitles sent, one chosen, quality changed) shows for a moment on the TV too.

### For senders: the little web API

The TV listens on port **7171** and announces itself on the home network as `_etvcast._tcp` (Bonjour),
with the same name as AirPlay. Anything that can send JSON can use it, so you can try it from a Mac:

```sh
curl -X POST http://<TV-IP>:7171/cast -H 'Content-Type: application/json' -d '{
  "url": "https://test-streams.mux.dev/x36xhzz/x36xhzz.m3u8",
  "title": "Big Buck Bunny",
  "headers": { "Referer": "https://example.com/" }
}'
```

| Request | What it does |
|---|---|
| `POST /cast` | Plays a video now (the queue follows): `url` (required), `type` (`hls`, `dash`, `smooth`, `rtsp`, `mp4`, `mkv`, `ts`, `mp3`, ...; guessed otherwise; `page`: `url` is a web page whose own player plays the film, opened in eTV's web view, with `page` the film site's page to fall back on and only the `Referer` header), `title`, `page` (the page it came from, for carrying on), `headers`, `subtitles` (`[{url, label, lang, type}]`), `start` (seconds; leave it out to carry on), `poster`, `via` (`etv`, `chromecast`, `airplay`), `private` |
| `POST /queue` | The same, added at the end of the queue (it plays at once if nothing does). `how`: `new`, `renewed` (it was waiting), `playing` (it's the one playing), `again` (it had played: it waits again, at the end) |
| `GET /queue` | The queue: `items` (`id`, `title`, `site`, `state`, `current`, `via`, `private`), `rev` |
| `GET /prefs`, `POST /prefs` | The settings phones share: `languages` (up to three), `auto` (show them by themselves), `look` (`size`, `color`, `box`, `edge`), `way` (the default), and the `choices` |
| `POST /private/end` | Ends the private session: its films leave the queue |
| `POST /queue/play`, `/queue/remove`, `/queue/move`, `/queue/clear`, `/queue/next`, `/queue/previous` | `{"id": ...}` (and `"to"` for move: 0 is next) |
| `POST /subtitles` | Subtitles for what's playing: `url`, `content` (text) or `base64` (the file, up to 8 MB), with `name`, `label`, `lang`, `type` |
| `GET /subtitles/online` | Subtitles found online for what's playing (it starts looking if it hasn't): `state` (`searching`, `done`, `notfound`, `needname`, `error`), `message`, `query`, `match`, `candidates`, `results` (`id`, `label`, `downloaded`, `showing`) |
| `POST /subtitles/online/search` | Look again: `name` (and `year`, `season`, `episode`); no name: from the website's title |
| `POST /subtitles/online/match` | `{"id": "tt..."}`: it's this one of the `candidates` |
| `POST /subtitles/online/use` | `{"id": ...}`: downloads one of the `results` and shows it |
| `GET /status` | What's playing: `state`, `title`, `position`, `duration`, `quality`, `qualities`, `subtitles`, `subtitle`, `subtitleDelay`, `queue`, `error`, `via` (the way it plays), `page` (a website's own player plays it, in eTV's web view), `private`, `privateSession`, `rev` (goes up whenever the queue or the settings change: read them again) |
| `POST /control` | `{"action": ..., "value": ...}`: `play`, `pause`, `toggle`, `seek` / `seekBy` (seconds), `stop`, `next`, `previous`, `quality` (a height, 0 = automatic), `subtitles` (the next), `subtitle` (with `"id"`; `"off"`), `subtitleDelay` (seconds added; 0 resets), `audio` |
| `POST /stop` | Ends it (the queue stays) |
| `GET /` | Who's there: `{"app": "eTV", "name": ..., "api": 2, "ip": ..., "ways": {"etv", "chromecast", "airplay"}, "way": ..., "names": {"airplay", "chromecast"}, "pages": true}` (`pages`: it plays `"type": "page"`, from eTV 2.7) |

Add `?private=1` to `/status`, `/queue` and `/control` to see private films by name. The Bonjour record also
carries the TV's IPv4 address (`ip`), so phones reach it even where the name resolves to IPv6 only.

Like AirPlay without a code, anyone on the home Wi-Fi can send a video to the TV.

## Making the Home button open eTV

Philips and many other TVs open their own home screen when you press Home, even after you choose another
one. eTV handles this three ways; any one is enough.

**1. The Home button helper (on the TV, no computer).**
The first time eTV opens, it shows the **Home button** screen (later: Settings → Home button).
Choose *Turn on the Home button helper*, pick **eTV Home button** in the Accessibility list that opens
(on Philips usually under Accessibility → Services), switch it on and confirm.

From then on, whenever the TV opens its own home screen, eTV switches straight back. It can show for a
moment first. The helper only sees which app is opening, never what's on screen or which buttons you press,
and it keeps and sends nothing. You can pause it from the same screen.

(Version 1.2 caught the Home button itself, but on Android TV that stops held Volume up / down from
repeating, so 1.3 went back to this. For no flash at all, use option 2 with `--replace`.)

If Home still lands somewhere else, choose *Teach eTV your TV's home screen* and press Home within 45 seconds.
eTV remembers that screen and switches away from it from then on.

**2. With a computer (one command).** With the TV's debugging on (see below):

```sh
bash make-default.sh <TV-IP>
```

It sets eTV as the Home app and turns the helper on. `bash make-default.sh <TV-IP> --undo` turns the helper off again.

For no flash at all: `bash make-default.sh <TV-IP> --replace` also switches the TV's own home screen off, so Home
can only go to eTV. Things that live in that screen (its recommendations and its settings panel) are gone while
it's off. `--undo` switches it back on.
`install.sh` runs this automatically after installing.

**3. If the TV asks** which app to use for Home, choose **eTV → Always**.

eTV also opens by itself when the TV starts.

## Getting the APK

Every push to `main` builds eTV and, once the signing key below is set up, publishes it as a
[GitHub release](../../releases) named `build-<number>` with `eTV.apk` attached. The TV updates itself from these
(see *Updates*). Builds of other branches are under the **Actions** tab, as the **eTV-apk** artifact.

Or open this folder in Android Studio and run `./gradlew assembleRelease`
(the APK is in `app/build/outputs/apk/release/`). AirPlay's native sources are git submodules, so clone with
`git clone --recursive` (or run `git submodule update --init --recursive`), and the build needs the NDK
(27.0.12077973) and CMake 3.22.1 from Android Studio's SDK Manager. `ETV_ABIS=arm64-v8a ./gradlew assembleRelease`
builds the AirPlay engine for one processor only, which is quicker.

### The signing key

Builds are signed with one fixed key, so a new version installs over the old one and keeps your settings.
Android refuses an update signed with a different key, so without it there are no updates.
The key is never stored in the repository. GitHub reads it from two repository secrets
(Settings → Secrets and variables → Actions → New repository secret):

- `ETV_KEYSTORE_BASE64`: the key file in base64 (`base64 -i etv-release.jks | pbcopy` on a Mac)
- `ETV_KEYSTORE_PASSWORD`: its password

Keep a copy of `etv-release.jks` and its password somewhere safe: losing them means uninstalling eTV once to
move to a new key. To build on your Mac with the same key, put `etv-release.jks` in `app/` (git ignores it) and
`install.sh` asks for the password. Without the key, builds fall back to a temporary one and aren't published.

## Updates

eTV looks for a new release on GitHub twice a day. When there is one, the Settings button on the home screen
says **Settings · Update**. Open it and choose **New version from GitHub → Install**: eTV downloads it, Android
asks you to confirm, and eTV comes back as the new version with all your settings. You can also check by hand
there, or turn the automatic check off.

The first time, Android asks whether eTV may install apps (on Philips: allow eTV under Unknown sources). eTV
opens that switch for you; turn it on, press Back and choose Install again.

The repository has to be public for the TV to see the releases.

## Installing on the TV

1. On the TV: turn on Developer options. Philips / Android TV: Settings → Device Preferences → About → click
   **Build** 7 times (Google TV: Settings → System → About → **Android TV OS build**). Then turn on
   **USB debugging** (and **Network debugging** if listed) in Developer options. Note the TV's IP address.
2. Easiest, from this folder on your Mac: `bash install.sh <TV-IP>`. It builds, installs and runs
   `make-default.sh`. Accept the "Allow debugging?" prompt on the TV.
3. Or by hand with the APK from GitHub: `adb connect <TV-IP>`, then `adb install -r app-release.apk`.

Moving to the fixed key: builds made before the signing key was set up (everything up to 1.3.1) used a
temporary key, so uninstall eTV once before installing the first signed release. From then on it updates itself.

## Last resort: switching off the stock launcher

Only if nothing above works. This disables the TV's own home screen over adb so Home has nowhere else to go.
Some features that live in it (recommendations, its settings panel) are gone while it's off.

```sh
adb shell pm list packages | grep -i launcher                     # find its name first
adb shell pm disable-user --user 0 com.google.android.tvlauncher   # Philips / Android TV
adb shell pm enable com.google.android.tvlauncher                  # undo
```

On Google TV the stock launcher is `com.google.android.apps.tv.launcherx`.

## Project layout

```
app/src/main/java/app/etv/launcher/
  MainActivity.kt       home screen: greeting, clock, arch row, dock, move mode, remote keys, inputs, search
  AppsActivity.kt       All apps grid with add/hide/info/uninstall
  SettingsActivity.kt   Customise
  Sheet.kt              the panels Customise opens at the right edge
  AthanPreview.kt       hearing a recording in Customise before choosing it
  SetupActivity.kt      Home button setup with live status
  HomeButtonService.kt  the Home button helper (accessibility service)
  HomeSetup.kt          who answers Home, and whether eTV is in charge
  Nav.kt                where you were, so Home can bring you back there
  NowPlaying.kt         the Now playing card and how it picks what to show
  Updater.kt            checks GitHub releases, downloads and installs new versions
  PrayerTimes.kt        prayers, calculation methods, the TV's own calculation, Hijri dates, the stored times
  PrayerSources.kt      aladhan.com, Mawaqit mosques, city search, keeping the times fresh
  PrayerStrip.kt        the prayer times on the home screen: a line through the day, styled for each theme
  AthanSounds.kt        the athan recordings and the dua: built in, or fetched once
  AthanService.kt       the athan alarm, and playing the athan and dua while pausing the rest of the TV
  AthanActivity.kt      the athan screen
  AthanSettings.kt      Customise → Athan
  AirPlay.kt            AirPlay on eTV's side: starting the receiver, the athan, its status
  AirPlayActivity.kt    the AirPlay screen: a mirrored screen, a video and its bar, music, the code
  AirPlaySettings.kt    Customise → AirPlay
  Cast.kt               eTV Cast on eTV's side: starting it, the athan, its status
  CastActivity.kt       the Cast screen: WanaSi's player (controls, pickers, skip bar, error / up-next cards)
  PlayerViews.kt        its controls: round icons, buttons, the progress bar with the skip bubble
  CastSettings.kt       Customise → Cast
fakeplayer/                  a stand-in film app, only for the athan rehearsal on an emulator
scripts/athan-e2e.sh         that rehearsal (.github/workflows/e2e.yml, for branches e2e*)
  BootReceiver.kt       opens eTV when the TV starts
  Views.kt              arch shape, arch tile, background arches, door studs, rows, focus helpers
  AppRepo.kt            lists, caches and launches apps
  Look.kt               colour palettes and fonts
  Prefs.kt              all saved options
app/src/main/assets/fonts/   El Messiri, Reem Kufi and Readex Pro (SIL Open Font License, see OFL files)
app/src/main/assets/athan/   Makkah's athan and Fajr athan (public domain, see CREDITS.txt)
app/src/main/res/raw/        Let's Encrypt's root certificates: older TVs don't know the newer ones archive.org uses
app/src/test/                HomeShots: pictures of the home screen in every theme, without a TV
scripts/check-sounds.sh      fetches every downloadable recording and says what it is
.github/workflows/shots.yml  runs both for branches named shots*, and puts the results on the branch shots-out
install.sh, make-default.sh  one-command install and Home setup from a Mac
scripts/airplay-e2e.sh       AirPlay on the emulator: starts, answers, announces, survives (after the athan rehearsal)
airplay/                     the AirPlay receiver (GPLv3, from flymop/airplay-tv; see airplay/NOTICE.md)
  src/main/kotlin/           the service, the native bridge, video and sound, Bonjour, the sender's remote control
  src/main/cpp/              the JNI bridge and sound engine; third_party/ (submodules) and patches/ for them
cast/                        eTV Cast (Media3): the web API, the player, the media session, carrying on
  CastService.kt             always listening on port 7171 (_etvcast._tcp), the session, the athan
  CastPlayer.kt              the player: the website's headers on every request, buffering, retries, tracks
  CastServer.kt              a very small web server (no libraries)
  CastRequest.kt             what a phone sends
  CastQueue.kt               the queue: playing now, up next, never the same film twice, private films
  Ways.kt                    the three ways: the TV's Chromecast built-in (Cast V2) and eTV's AirPlay, as players eTV hands films to
  Subtitles.kt               eTV's own subtitles: SRT, VTT, ASS, old text encodings, what shows when
  SubtitleSearch.kt          finding subtitles online without an account (the film's name → IMDb → OpenSubtitles)
  StreamFixes.kt             streams made for one player: tokens on every request, pictures before the video
  ResumeStore.kt             where each film got to
  PagePlayer.kt              a website's own player, as one more way a film plays (pages: scrambled players)
  PageActivity.kt            its screen: the page in a web view, full screen, with the remote
  assets/etv-page.js         in every frame of that page: finds the film, fills the screen, plays, reports
```

minSdk 21 (Android TV 5.0+; AirPlay from Android 8), targetSdk 35.

## Licence

eTV includes the AirPlay receiver from flymop/airplay-tv, which is under the GNU General Public License v3.0,
so eTV is distributed under the GPLv3 too: see [LICENSE](LICENSE). The fonts keep their own SIL Open Font
License, and the athan recordings are public domain (see their CREDITS.txt).
