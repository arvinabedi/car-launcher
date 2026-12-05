# Handoff: Dash and the car head unit

You're taking over from a Claude session on a Windows PC. You're now on the user's Mac, in the car, with the
head unit reachable over ADB. Read this, then `README.md`, then the code. Keep replies short; the user prefers
results over narration.

## The setup

- **Head unit:** a cheap, generic "basic" Android head unit. The vendor UI is bad, and maps take about 2 minutes
  to open and then stutter. It has its own Bluetooth app that music plays through; that app shows the song and
  artist but never the cover. The model, chipset, real Android version and screen size are **not known yet**.
  Find them first (see "First steps").
- **Phone:** Android. Android Auto runs on the phone.
- **Mac:** has Homebrew, `android-platform-tools` (adb) and `scrcpy`. The head unit and the Mac are on the same
  WiFi.
- **2026-12-05, first try in the car:** adb would not connect to the unit however hard the user tried, so they
  installed Dash 1.3 without it. Two findings: the Android Auto card was useless (removed in 1.4), and the music card
  said "Nothing playing" while the vendor's Bluetooth app showed the song. "Nothing playing" (not "Music info is
  off") means notification access was granted, so the Bluetooth app had no media session with a song and no
  notification Dash accepted. 1.4 adds more ways in and the check screen (hold the music card) to find out which.

## Ground rules from the user

- **No flashing**, no custom ROM, no factory/MCU settings.
- **Debloat only with `pm disable-user --user 0 <pkg>`**, which `pm enable <pkg>` reverses. Show the list and
  get a yes before disabling. Never disable the vendor's Bluetooth app, radio, reverse camera, CAN/MCU/canbus
  services, SystemUI, settings, or the stock launcher until Dash is set as home and working.
- **The look:** classy over flashy. The user picked the calm "v3 classic" design over a showier one. The app must
  stay light and lagless: plain Android views, no AndroidX or Compose, nothing redrawn every frame.
- **Ask first** before anything paid (e.g. buying Headunit Reloaded).
- **Don't build a demo music-player app** for screenshots; the user turned that down.
- **Git:** this repo is the user's personal private repo `arvinabedi/car-launcher`. Commit to `main` and push
  once a change works on the unit. Never push it anywhere company-related.

## What exists: Dash (this repo)

A home-screen app (`app.dash.home`), about 390 KB, designed at 1280×720 and scaled to the screen with
`s = min(w/1280, h/720)`.

- **Home:** date with the weather beside it, a big thin clock with a seconds line, a line with heading and trip
  (`NE 42°  ·  12.4 KM  ·  0:23`), and GPS speed in km/h with a 0–180 bar ("—" until GPS has a fix).
- **Sky:** night, dawn, day and dusk follow the real sun for the car's position (`Sky.kt`, worked out offline;
  night once the sun is 6° under, day once it's 8° up). The moon shows tonight's real phase. Before the first
  position it falls back to fixed hours. The sky is drawn once into a cached bitmap and repainted only when the
  scene or the moon changes. At night a 22 % dark layer sits over the home screen (`Palette.NIGHT_DIM`), and every
  3–8 minutes a faint shooting star crosses the upper sky (`StreakView`, under a second, only while Dash shows).
- **Position** (`Place` in `Speed.kt`): stored rounded to ~100 m in the app's prefs, updated after 5 km, seeded
  from the last known location. Used for the sky and the weather only.
- **Weather** (`Weather.kt`): Open-Meteo, free, no key, position rounded to ~1 km, checked at most every 30
  minutes while Dash shows. Needs internet; the last reading stays when offline.
- **Trip** (`Trip` in `Speed.kt`): starts when the car moves after 30+ minutes parked. Distance is summed fix by
  fix while Dash is on screen; time spent in another app is bridged as a straight line (Android limits GPS for
  apps in the background, and a foreground service isn't worth it). Heading comes from the GPS bearing above
  8 km/h. Neither has been tried with a real GPS: the emulator always reports bearing 0.
- **Drive view:** tap the speed. Huge speed over a dimmed sky, heading and trip under it, clock in the corner.
  Tap anywhere, Back or Home to leave.
- **Speed alert:** on at 120 km/h by default (the user's choice). Hold the speed to change it: OFF, 50, 80, 100,
  120, 140 (prefs key `speed_limit`).
  The limit shows as an amber tick on both speed bars; above it the speed and bars turn amber. It turns back
  only below the limit, so a speed sitting on it doesn't flicker. Back or Home close the panel.
- **Start-up moment** (`HomeUi.intro`, triggered in `MainActivity`): the screen fades up from dark, then the
  clock side, the cards and the dock rise into place (about 1.5 s). It plays when Dash starts within 10 minutes
  of boot, or when the screen wakes after 60+ seconds off (most units sleep with the ignition). A minute into
  screen-off a dark curtain goes up, so the screen wakes to dark rather than the old frame. Tested on the
  emulator with a reboot and with KEYCODE_SLEEP / KEYCODE_WAKEUP; how the real unit sleeps is not known yet.
- **No Android Auto card** since 1.4: the user said it doesn't work and isn't needed. Open Headunit, if installed,
  is in Apps.
- **Music card** (the whole right side since 1.4): the cover fills the card, the song sits over a dark fade at its
  foot (title up to two lines, artist, progress, prev/play/next in 76×84 touch areas). Without a cover: a thin ring
  with a note. When the playing app sends no cover, Dash looks one up online by artist and title: Deezer first,
  then iTunes. Tap opens the playing app, swipe left/right skips, hold opens the check screen. The label and
  progress bar take the cover's main colour (`CoverColor`), champagne for grey covers. Behind the card, a soft
  oval of light in the cover's colours reaches about 150 past each edge (`GlowView`: 3x3 average colours at an
  even brightness, painted once per song). The user found an early version that hugged the card's edges "fake";
  keep it a wide, soft bloom with no edge.
- **Where the song comes from** (`MediaHub.publish`, first with a song wins, playing before paused):
  1. every active media session (needs notification access, `MediaListener` shown as "Dash music info"); each
     session is watched, not only the first one (1.3 looked only at the first, a bug if the radio came first);
  2. the media browser service of Bluetooth-looking apps (`Browsers`), which needs no permission: Android's own
     AVRCP Bluetooth music offers one;
  3. a notification: from the Bluetooth button's app, any Bluetooth-looking app (ongoing), or any playback/media
     notification. Title = song, text = artist; if the title is just the app's name, text = song and subtext =
     artist; "Connected to …" lines are skipped (`MediaHub.songFrom`);
  4. broadcasts (`Casts` in `MusicCheck.kt`): the common `…metachanged` names, Android 6-7's AVRCP
     `TRACK_EVENT`, and names found by scanning the Bluetooth-looking apps' code (classes*.dex, else
     oat/<isa>/*.vdex|odex) for dotted strings with music words, cached until the app updates. A song is read
     from a MediaMetadata in the extras or keys like title/track/song + artist/singer.
  With 3 and 4 the buttons send media keys, as a steering wheel would.
- **Check screen** (hold the music card, `MusicCheck.build`): song now and its source, access state, media
  sessions, media services, notifications showing, broadcasts heard, unit model/Android/RAM/low-memory flag, ADB
  state and IP, Bluetooth-looking and music-looking apps, their widgets, broadcast names found in their code,
  Settings and system properties with music words. Buttons: allow music info, app info (Android 13+: ⋮ → Allow
  restricted settings for apps installed from a file), choose the Bluetooth app. The user photographs it.
- **Dock:** Maps, Music, Bluetooth, Phone, Apps, Settings. Hold Maps, Music, Bluetooth or Phone to choose their
  app. Bluetooth falls back to the installed app whose name looks like Bluetooth or "BT". Hold Settings to open
  the home-app chooser.
- **Code:** `Theme.kt` (palette, fonts, sky, small view helpers), `HomeUi.kt` (layout and ticking),
  `Apps.kt` (slots, launching, app list), `Media.kt` (media sessions and cover lookup), `Speed.kt` (GPS),
  `AppDrawer.kt` (app grid and chooser), `MainActivity.kt`.
- **Design reference:** the Claude Design canvas https://claude.ai/artifact/5DEMwhX7roFDckGvqjPJJy. Board
  "MainV3" is what was built; "Main" is v1.
- **Tested only on a 1280×720 emulator** on the Windows PC. It has never run on the real unit.

## First steps in the car

```sh
adb connect <unit-ip>:5555        # wireless debugging / ADB over network must be on in the unit's developer options
adb shell getprop ro.product.model; adb shell getprop ro.board.platform
adb shell getprop ro.build.version.release; adb shell getprop ro.build.version.sdk   # cheap units often fake the version; trust sdk
adb shell wm size; adb shell wm density
adb shell cat /proc/meminfo | head -3; adb shell nproc
adb shell pm list packages | grep -iE 'bt|bluetooth|music|link|carplay|autokit|easyconn|launcher|canbus'
```

Install and set up Dash. The APK is on the repo's latest release (`gh release download --repo arvinabedi/car-launcher`):

```sh
adb install -r app-release.apk
adb shell cmd package set-home-activity app.dash.home/.MainActivity     # or press Home and pick Dash → Always
adb shell cmd notification allow_listener app.dash.home/app.dash.home.MediaListener
adb shell pm grant app.dash.home android.permission.ACCESS_FINE_LOCATION
```

Then check the result with `scrcpy` or `adb exec-out screencap -p > shot.png`. Look at it at the unit's real
resolution, not 1280×720.

## Open work, in the user's order of interest

1. **Song and cover from the Bluetooth app.** Start from the user's photo of the check screen (hold the music
   card while music plays). It shows which source has the song, or what the Bluetooth app does instead: a
   notification laid out differently, a broadcast with odd extras, a widget, Settings keys. Wire whichever it is
   into `MediaHub`/`Casts`. If adb works by then, also run `adb shell dumpsys media_session` and
   `adb shell dumpsys notification --noredact | grep -E 'NotificationRecord|android.title|android.text'`.
   - If the Bluetooth app has a media session with the title in its metadata, Dash uses that. Check the cover
     appears; the lookup needs internet, e.g. a phone hotspot.
   - If it has no session but a notification with the song, Dash uses the notification. Check that title and
     artist land the right way round, and that prev/play/next (media keys) reach the Bluetooth app. If the
     notification is laid out differently (e.g. the app's name as title and "Artist - Song" as text), adjust
     `MediaHub.songFrom`.
   - If Dash finds the wrong app, hold the Bluetooth button and choose the right one; the fallback follows it.
   - Tested only on the emulator, with test notifications posted by the shell.
2. **Android Auto** (low priority: the user dropped the card). Open Headunit failed for the user over both USB
   and WiFi, reason unknown.
   - Get its log: Settings → Advanced → Debug → Verbose, reproduce, then Export.
   - On the phone, Android Auto 17.4+ needs Android Auto's developer settings (tap the version 10 times) →
     "Start head unit server" for wireless.
   - Check whether the unit already ships a phone-link app (ZLink, TLink, Carlink, AutoKit, EasyConnection); some
     do wired Android Auto.
   - Headunit Reloaded is the paid alternative; ask before buying it.
   - Once one works, make sure Dash's Android Auto card opens it.
3. **Slow, janky maps.** Measure before changing anything: `dumpsys meminfo`, `top -n 1`, free storage, and what
   runs at boot. Then propose a debloat list for the user to approve. Animation scales can go down
   (`settings put global window_animation_scale 0.5`, same for `transition_animation_scale` and
   `animator_duration_scale`). A lighter maps app is an option if the unit is simply too weak.
4. **Dash on the real screen:** fix anything that looks off at the unit's resolution and density.
5. **GPS extras on a real drive:** check the heading follows the road, the trip distance looks right, and the
   sky switches near the real sunrise and sunset.
6. **Start-up moment on the unit:** find out whether the unit powers down or sleeps with the ignition (does
   `adb shell cat /proc/uptime` reset after a night?), and check the fade plays once when the car starts.

## Building on the Mac

You need JDK 17 and the Android SDK, with `local.properties` containing `sdk.dir=...`. Then run
`./gradlew assembleRelease`.

The release signing key (`app/dash.jks` plus `keystore.properties`) is **only on the Windows PC**, not in git.
Without it, builds are signed with the debug key and can't install over the released APK. Run
`adb uninstall app.dash.home` first; this loses the chosen apps. If the user wants Mac builds to update the
installed app, ask them to copy those two files over from the PC.
