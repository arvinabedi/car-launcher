# Handoff: Dash and the car head unit

You're taking over from a Claude session on a Windows PC. You may be on the user's Mac in the car, but ADB to the
head unit does not work (see below): Dash's check screen replaces it, and the user photographs it. Read this, then
`README.md`, then the code. Keep replies short; the user prefers results over narration.

## The setup

- **Head unit:** a cheap, generic "basic" Android head unit. The vendor UI is bad, and maps take about 2 minutes
  to open and then stutter (no maps app since a factory reset in December 2026). It has its own Bluetooth app that music plays through; that app shows the song and
  artist but never the cover. From the check screen (2026-12-08): a **Topway** ("TW") unit, Allwinner T3 p1
  (`sun8iw11p1`, board `exdroid`). It claims Android 12 but is **SDK 27, really Android 8.1**. Screen **1024×600 at
  160 dpi**, **983 MB RAM**. Vendor apps: `com.tw.bt` (Bluetooth, the Bluetooth button's app), `com.tw.music`,
  `com.tw.service`, `com.tw.core`, `com.dofun.variety` (a theme switcher with an ongoing notification). The same
  unit is reported in [TheCarLauncher#110](https://github.com/LazarC11/TheCarLauncher/issues/110).
- **Phone:** Android. Android Auto runs on the phone.
- **Mac:** has Homebrew, `android-platform-tools` (adb) and `scrcpy`. The head unit and the Mac are on the same
  WiFi.
- **2026-12-05, first try in the car:** adb would not connect to the unit however hard the user tried, so they
  installed Dash 1.3 without it. Two findings: the Android Auto card was useless (removed in 1.4), and the music card
  said "Nothing playing" while the vendor's Bluetooth app showed the song. "Nothing playing" (not "Music info is
  off") means notification access was granted, so the Bluetooth app had no media session with a song and no
  notification Dash accepted. 1.4 adds more ways in and the check screen (hold the music card) to find out which.
- **2026-12-08, check-screen photo with 1.4:** still "Nothing playing". No media session, no Bluetooth media
  service, no song notification, no broadcast heard. The Bluetooth app's code only named
  `com.txznet.launcher.btmusic.action.recv/send` (TXZ voice assistant). The fix came from
  [DriveDeck](https://github.com/unofficialmohit/drive-deck-car-launcher-app), tested on a Topway unit: Topway's
  Bluetooth stack sends `com.android.getelementattrrsp` with the phone's title/artist/album on every song change.
  Dash 1.5 reads it. **ADB:** `init.svc.adbd` stopped, `ro.adb.secure=1`, no `*.adb.tcp.port`, and Android 8.1 has
  no wireless debugging, which explains why `adb connect` never worked. Don't plan on adb.
- **2026-12-09, photos with 1.5 and 1.6:** still no song. 1.6 heard `com.txznet.launcher.call.action.recv`
  (contacts) and `com.unisound.intent.action.SYNC_CONTACTS` from the Bluetooth app, so it does speak the voice
  assistants' broadcast protocols, but never `getelementattrrsp`. The stock home screen (`com.dofun.variety`) showed
  no names or marks in its code. The answer came from the Sandero launcher for a Topway TW11
  ([TiTooom/Topway-TW11-1280-480](https://github.com/TiTooom/Topway-TW11-1280-480), `.claude/skills/topway-bluetooth`),
  checked in a car: `com.tw.bt` sends the song **only when asked**. `com.unisound.intent.action.GET_ID3_INFO` →
  `SEND_ID3_INFO` (`musicTitle`, `musicArtist`, "Not Provided" when none); `GET_PAIR_INFO` → `SEND_PAIR_INFO`
  (`pairName`, empty when the phone is gone). Dash 1.7 asks every 3 s while it is in front. Same source: media keys
  did **not** reach `com.tw.bt` on that unit; it took commands only over TWUtil (`write(0x9e08, 1/3/4/5/6)` on the
  main channel; never open channel 8, it broke pairing there). Dash doesn't touch TWUtil without the user's yes.

## Ground rules from the user

- **No flashing**, no custom ROM, no factory/MCU settings.
- **Debloat only with `pm disable-user --user 0 <pkg>`**, which `pm enable <pkg>` reverses. Show the list and
  get a yes before disabling. Never disable the vendor's Bluetooth app, radio, reverse camera, CAN/MCU/canbus
  services, SystemUI, settings, or the stock launcher until Dash is set as home and working.
- **The look:** classy over flashy. The user picked the calm "v3 classic" design over a showier one. The app must
  stay light and lagless: plain Android views, no AndroidX or Compose, nothing redrawn every frame.
- **Ask first** before anything paid (e.g. buying Headunit Reloaded).
- **Topway's MCU channel (TWUtil) is allowed** since 2026-12-09 ("You may use whatever channel necessary"). Dash
  opens only the main channel. Channel 8 (the Bluetooth module's own line) stays shut: opening it broke pairing on a
  Topway TW11 until it was closed again, and nothing needs it. Dash writes only on a button press or auto-play.
- **Don't build a demo music-player app** for screenshots; the user turned that down.
- **Git:** this repo is the user's personal repo `arvinabedi/car-launcher`, public (so its releases page is too). Commit to `main` and push
  once a change works on the unit, and only when the user says so (2026-12-08: "Don't push it till i tell you
  to"). Never push it anywhere company-related.

## What exists: Dash (this repo)

A home-screen app (`app.dash.home`), about 410 KB. Since 2.0 it is designed at the unit's own 1024×600 and scaled
to other screens with `s = min(w/1024, h/600)`; checked on the emulator with `wm size 1024x600`.

- **Home, "Big type"** (2.0, 2026-12-09; the user picked it from three directions on the canvas below, then
  items 1-5 of its improvements plus the gestures and the slide): top left the time, then "Wed 9 Dec · 3° clear";
  top right the speed (tap: drive view, hold: speed alert). In the middle a small label (source and state,
  "BLUETOOTH · PLAYING" / "PAUSED"), the song's title as large as it fits (`BigTitle`: 200 px down to 64 px, one or
  two lines, never broken inside a word) and the artist. Bottom left, nearest the driver: previous, play (96 px,
  the accent colour), next. Bottom right: four round icon buttons, Bluetooth, Phone, Apps, Settings. With nothing
  playing the clock takes the title's place ("NOTHING PLAYING", the full date under it) and the header hides its
  time. Paused: the title dims to 55 % toward the background. Tap the title for play/pause (it pulses), swipe it
  for next/previous, hold it for the check screen; a new song slides in the way the last swipe went (left when no
  swipe in the last 4 s). Fonts are the system's Roboto (Black for the title, nothing bundled); the check screen,
  drawer and pickers keep Barlow.
- **Colours** (2.2, `Looks.kt`, `HomeUi.lookFor`): hold the time/date (top left) for the Colours panel. Auto, Day
  or Night (prefs `look_mode`), a day set (Bone, White, Sand, Mist; `look_day`) and a night set (Navy, Black,
  Graphite, Forest, Wine, Ember = red text for unlit roads; `look_night`). Tapping a set shows it at once, a day set
  in day colours even at night; closing the panel goes back to what the time calls for. Auto: `Sky.dayness` is 1
  with the sun 10°+ up, 0 below 6°, eased between: about 20 minutes at sunrise and sunset (Tehran, 11 Dec:
  15:47-16:12), one small step a minute. In between the background moves while the text keeps its colour: the day
  background darkens up to 16 % toward the night one, at the halfway point the text flips and the background goes
  on from the night one lifted 15 % toward day, so text is never grey on grey (contrast checked for every pair,
  ≥ 4.5:1 for grey text, Ember aside). Headlights on = night at once. The cover no longer colours anything (the
  user, 2026-12-11: covers will never work on this unit; `CoverColor` deleted). Check-screen line "Colours:" with
  the day share. Changes ease over 600 ms. Grey text is a plain per-channel mix, never
  `ArgbEvaluator`: since Android 8 that blends in linear light and made day text 2.2:1. The painted landscape,
  moon, shooting stars and cover glow of 1.x are gone (`SceneView`, `StreakView`, `GlowView`, `SwipeRow` deleted);
  `Sky.kt` still decides day or night and keeps the 1.9 wrong-time-zone guard (`Sky.sunTime`, the check screen's
  "Sky:" line).
- **Position** (`Place` in `Speed.kt`): stored rounded to ~100 m in the app's prefs, updated after 5 km, seeded
  from the last known location. Used for the sky and the weather only.
- **Weather** (`Weather.kt`): Open-Meteo, free, no key, position rounded to ~1 km, checked at most every 30
  minutes while Dash shows. Needs internet; the last reading stays when offline.
- **Trip** (`Trip` in `Speed.kt`): starts when the car moves after 30+ minutes parked. Distance is summed fix by
  fix while Dash is on screen; time spent in another app is bridged as a straight line (Android limits GPS for
  apps in the background, and a foreground service isn't worth it). Heading comes from the GPS bearing above
  8 km/h. Neither has been tried with a real GPS: the emulator always reports bearing 0.
- **Drive view:** tap the speed. Huge speed on the screen's colour, heading and trip under it, clock in the corner.
  Tap anywhere, Back or Home to leave.
- **Speed alert:** on at 120 km/h by default (the user's choice). Hold the speed to change it: OFF, 50, 80, 100,
  120, 140 (prefs key `speed_limit`).
  The limit shows as an amber tick on the drive view's bar; above it the speed and the bar turn amber. It turns back
  only below the limit, so a speed sitting on it doesn't flicker. Back or Home close the panel.
- **Start-up moment** (`HomeUi.intro`, triggered in `MainActivity`): the screen fades up from dark, then the
  top, the title and the buttons rise into place (about 1.5 s). It plays when Dash starts within 10 minutes
  of boot, or when the screen wakes after 60+ seconds off (most units sleep with the ignition). A minute into
  screen-off a dark curtain goes up, so the screen wakes to dark rather than the old frame. Tested on the
  emulator with a reboot and with KEYCODE_SLEEP / KEYCODE_WAKEUP; how the real unit sleeps is not known yet.
- **No Android Auto card** since 1.4: the user said it doesn't work and isn't needed. Open Headunit, if installed,
  is in Apps.
- **Headlights** (2.1, `Lights.kt`): night colours whenever the unit says the lights are on, whatever the sun.
  Two sources, listened to only: the MCU's 0x0204 (arg1 1 on, 0 off; sent on change, so lights already on at boot
  aren't known from it) and com.tw.service's message to ZLink, `com.zjinnova.zlink.action.OUT_DARK_START` (heard on
  the unit after dark; the day counterpart's name is guessed: any zlink …DARK_END/STOP/EXIT or …LIGHT_START). No
  state request is written (`write(0x0204, 0xff)` was never tried anywhere). Check-screen line "Headlights:".
- **Calls** (2.1, `Calls.kt`): from `action.bt.AIOS_{INCOMING,OUTGOING}_{RINGING,OFFHOOK,IDLE}` (in com.tw.bt's code)
  and Unisound's `SEND_CALL_INFO`/`2`; name and number from any extra named like name / num|phone|tel, else the name
  from the contacts the phone syncs (TXZ `call.action.recv`, `action=bluetooth.contact`, JSON list; memory only).
  The hero shows "INCOMING CALL" / "CALLING" / "ON A CALL · 0:42" over the caller's name in the plain colours, and
  the music buttons give way to one "Open call" button (the Bluetooth app, where answering happens: no answer
  command is known). Ringing or calling clears itself after 2 minutes without news. None of this has been seen
  with a real call: the check screen's "Calls:" line and "Broadcasts heard" show what the unit sends.
- **Cover** (2.0): a 48 px thumbnail beside the label when there is one (no colours from it since 2.2).
  When the playing app sends no cover, Dash looks one up online by artist and title: Deezer first, then iTunes
  (title-only rules in `ArtLookup`, below).
- **Where the song comes from** (`MediaHub.publish`, first with a song wins, playing before paused):
  1. every active media session (needs notification access, `MediaListener` shown as "Dash music info"); each
     session is watched, not only the first one (1.3 looked only at the first, a bug if the radio came first);
  2. the media browser service of Bluetooth-looking apps (`Browsers`), which needs no permission: Android's own
     AVRCP Bluetooth music offers one;
  3. a notification: from the Bluetooth button's app, any Bluetooth-looking app (ongoing), or any playback/media
     notification. Title = song, text = artist; if the title is just the app's name, text = song and subtext =
     artist; "Connected to …" lines are skipped (`MediaHub.songFrom`);
  4. broadcasts (`Casts` in `MusicCheck.kt`): Topway's `com.android.getelementattrrsp` (1.5), the common
     `…metachanged` names, Android 6-7's AVRCP `TRACK_EVENT`, and names found by scanning the Bluetooth-looking
     apps' code (classes*.dex, else oat/<isa>/*.vdex|odex) for dotted strings with music words, cached until the
     app updates. A song is read from a MediaMetadata in the extras or keys like title/track/song + artist/singer.
     Topway specifics: an empty answer (right after the phone connects) is ignored. There is no play state, so it
     is read from `AudioManager.isMusicActive` once a second while a Topway song shows (also from
     `a2dp-sink…PLAYING_STATE_CHANGED`, 10 = playing). The last Topway song is saved (prefs `tw_title`/`tw_artist`)
     and shown after a Dash restart once music plays, for up to 10 minutes, until the unit names a song. The
     name may first appear only after a song change.
     Since 1.7, Topway's Bluetooth app is also asked (`Casts.asker`, every 3 s while the home screen is in front, the
     phone every 15 s) and its `SEND_ID3_INFO` answer shown; two empty answers in a row or an empty `pairName`
     clear the song. On some units the Bluetooth sound bypasses Android, so `isMusicActive` never turns true: until
     it has once with a Topway song showing (prefs `bt_audio_seen`), such a song counts as playing and play/pause
     toggles.
     1.7 on the unit (2026-12-09): 7 asks, 0 answers, no phone name; this unit's `com.tw.bt` has no `GET_ID3_INFO` in
     its code, so the asking only runs when the MCU channel can't open. Since 1.8 the song title comes from
     Topway's MCU channel (`Mcu.kt`): `com.tw.bt` writes it to the unit's display message 0x9f00 (arg1 = 8, obj =
     title, "Not Provided" when none, which clears the song after 3 s), on the main channel, as on the TW11. No
     artist comes this way, so the cover lookup takes a result only when its title matches exactly. 1.8 on the
     unit (2026-12-09): title shown, buttons work, no artist or cover. 1.10-1.11 listened to 0x9e00-0x9e1f and 0x9f00-0x9f1f
     too, in case the artist traveled on one (undone in 1.12, see below); and from 1.10 on, with a title alone (`ArtLookup`), Dash takes a cover and an artist only when Deezer's and Apple's first song with that
     title name the same artist, or the one service that answers has the title by one artist only ("Delam Tange":
     Majid Razavi vs Ashvan, none shown; "Blinding Lights": The Weeknd). The check screen's "Cover lookup" line
     shows each service's answer, which tells whether the unit can reach them from its network.
     1.9 on the unit (2026-12-09, "Khaak"): the stock home screen shows the title alone too ("KHAAK"), so the
     artist never reaches the main channel; only channel 8 has it, which stays shut. Online, "Khaak" tops both
     Deezer and Apple as Fereidoon Foroughi, but Behzad Leito, Sattar and Ziba Shirazi have songs by that name:
     the agreement rule can still name the wrong singer (asked the user which it was). Last real path: com.tw.bt's
     TXZ music pair (`com.txznet.launcher.btmusic.action.send/recv`), never heard unasked; 1.11 lists the short
     lowercase names in com.tw.bt's code (like `bluetooth.contact`, the `action` value of its contacts message) to
     find the request it answers with the song.
     1.12 (2026-12-09): after a Telegram voice message the card stuck on its sender ("Dad") through restarts, and
     on 1.11 the buttons stopped working. The phone side was ruled out (music app played, Telegram's player closed).
     Likely cause: 1.10/1.11's wide listening (0x9e00-0x9e1f, 0x9f00-0x9f1f) took the Bluetooth app's commands
     (0x9e08) from it or made opening fail, leaving the channel shut while the saved title came back on each start.
     So: back to 1.9's four ids (never listen to 0x9e08); the open is retried after one unfinished try and shut
     after two (prefs `mcu_tries_<version>`); titles are no longer kept across restarts (`tw_title` removed);
     a Bluetooth title clears after 60 s without sound (only where `bt_audio_seen`) and returns after 3 s of sound
     unless a new title comes first. Not yet confirmed on the unit which cause it was. The first title
     is also a sign of the phone for auto-play, as are its contacts syncing (`com.unisound.intent.action.SYNC_CONTACTS`,
     `com.aispeech.action.CONTACTS_SYNC_SUCCESS`, `com.txznet.launcher.call.action.recv`, all heard on the unit) and
     `com.android.bt.connected`; `com.android.bt.disconnected` clears the song. The channel is opened behind a
     crash mark (prefs `mcu_opening` = version): if opening it ever stops Dash, it stays shut until Dash updates.
  Since 1.8, with the Bluetooth app's song showing (or no song and no media session) and the MCU channel open, the
  buttons write 0x9e08 there: 1 play/pause, 3 next, 4 previous; auto-play sends 1 when nothing is heard. Media
  keys never reached `com.tw.bt` on the unit (user, 2026-12-09: "Nothing happens"). No source request (0x9e11) is
  sent yet: on this unit the phone's sound already plays through Android (`isMusicActive` was true with music on),
  and the check screen shows the MCU's source (0x0301) to decide whether one is needed.
  Otherwise, with 3 and 4 the buttons send media keys, as a steering wheel would. For a broadcast song, play/pause sends an
  explicit PLAY or PAUSE chosen by `isMusicActive`, never a blind toggle. Whether `com.tw.bt` takes media keys is
  not known yet; DriveDeck says it works.
- **Check screen** (hold the title since 2.0, the music card before; `MusicCheck.build`): song now and its source, access state, media
  sessions, media services, notifications showing, broadcasts heard, since 1.8 the MCU channel's state, its last
  messages and the commands sent (right under the song), unit model/Android/RAM/low-memory flag, ADB
  state and IP, Bluetooth-looking and music-looking apps, their widgets, broadcast names found in their code,
  Settings and system properties with music words; since 1.5 also phone-link apps, USB host/accessory, free
  storage, and the apps that start with the unit (BOOT_COMPLETED receivers). Buttons: allow music info, app info (Android 13+: ⋮ → Allow
  restricted settings for apps installed from a file), choose the Bluetooth app. The user photographs it.
- **Music when the car starts** (1.5, `AutoPlay.kt`): on boot (first 10 minutes) or a wake after 60+ s off,
  Dash watches for the phone for 2 minutes. On the first sign of it (Topway's song broadcast, even an empty one,
  `ACL_CONNECTED`, or A2DP sink connected), it waits 5 s, then presses play once unless `isMusicActive`. Without a
  sign nothing is pressed, so the radio or a USB player never starts by surprise. On by default; hold the play
  button to toggle it (prefs `auto_play`; the label above the title says which for 2.6 s). The check screen logs the last
  steps. Tested on the emulator (sleep 63 s, wake, Topway broadcast → "pressed play"); not yet on the unit.
- **App buttons:** Bluetooth, Phone, Apps, Settings, round icons bottom right since 2.0 (the user had Maps and
  Music removed on 2026-12-09; the unit has no maps app since its factory reset). Hold Bluetooth or Phone to choose
  their app. Bluetooth falls back to the installed app whose name looks like Bluetooth or "BT". Hold Settings to
  open the home-app chooser. With nothing playing, tapping the clock sends play (to the phone over the MCU channel).
- **Dropped on 2026-12-09, at the user's word:** a next-turn line from navigation notifications and a Home/Work
  "take me" panel ("Forget nav"). Don't bring them back unasked.
- **Code:** `Theme.kt` (palette, fonts, scenes, small view helpers), `HomeUi.kt` (layout, colours, ticking),
  `BigTitle.kt` (the fitting title),
  `Apps.kt` (slots, launching, app list), `Media.kt` (media sessions and cover lookup), `MusicCheck.kt`
  (broadcasts and the check screen), `Mcu.kt` (Topway's MCU channel), `AutoPlay.kt`, `Speed.kt` (GPS), `AppDrawer.kt` (app grid and chooser),
  `MainActivity.kt`.
- **Design reference:** since 2.0 the canvas "Dash: new look" https://claude.ai/artifact/BZ6UFkrd9GjcesktGieD8q:
  row "Big type, improved" (C2 boards) is what was built, minus the Persian-title board (not picked). The 1.x look
  ("MainV3") is on https://claude.ai/artifact/5DEMwhX7roFDckGvqjPJJy.
- **Tested on the emulator** at 1280×720 and 1024×600, Topway song via `am broadcast -a
  com.android.getelementattrrsp --es title … --es artist …`. The unit ran 1.3 and 1.4. On 1.5 these are still
  untested: the Topway song on the real unit, the media keys reaching `com.tw.bt`, and the restore of the saved
  song (the emulator runs without audio, so `isMusicActive` stays false). 1.7 tested on the emulator with
  `adb shell "am broadcast -a com.unisound.intent.action.SEND_ID3_INFO --es musicTitle 'A B' --es musicArtist 'C'"`
  (quote inside the shell string, or the remote shell splits the title and treats the rest as a package).
  1.8: debug builds carry a stand-in `android.tw.john.TWUtil` (`app/src/debug`; on the unit the framework's own class
  is found first, and release builds don't have it). Send a message in with
  `adb shell "am broadcast -n app.dash.home/.FakeTwReceiver --es what 9f00 --ei arg1 8 --es text 'A song'"`;
  writes show in `adb logcat -s FakeTW`. The debug build is signed with the debug key: uninstall the release one
  on the emulator first.

## Installing on the unit

No adb (see above). The user installs the APK from the repo's latest release on the unit itself (or from a USB
stick), over the old one; it's signed with the same key. Then: press Home → Dash → Always, tap the title (or, before 2.0, the music card) to
allow music info, and allow location.

The releases page also holds one release that isn't Dash: `ccloud-hu-2.0.0`, a head-unit build of the
open-source movie app CCloud (source: `arvinabedi/ccloud-hu`, private, branch `main`). It is marked not
latest, so "latest release" still means Dash.

## Open work, in the user's order of interest

1. **Song from the Bluetooth app.** 1.8 (2026-12-09) reads the title from Topway's MCU channel and sends the
   buttons there (see "Where the song comes from"). Not yet seen on the unit. From its check screen, read the
   "Topway MCU channel" lines: whether it opened, which 0x9f00 messages arrive with which arg1, the source (0x0301)
   while the phone plays, and whether the commands sent move the phone. If the phone plays but no sound comes
   while the source isn't 8, try `write(0x9e11, 0xc0, 8)` before play, as the Sandero launcher does. Earlier:
   1.5 on the unit (2026-12-09): nothing heard at all, neither Topway's
   `com.android.getelementattrrsp` nor the two `com.txznet.launcher.btmusic.action.*` names in `com.tw.bt`'s code.
   Six reports of this same unit (Allwinner T3 p1, `init.svc.gocsdk` running, `/dev/tw`, `/dev/zj_bt_serial`) in
   LazarC11/TheCarLauncher's issues show no launcher getting the song there yet. 1.6 casts a wide net: it reads the
   code of the Bluetooth app, the unit's own home screen and the `com.tw.*` apps (up to 10), listens for every
   broadcast name in them (a found name counts only with a title/song/track/id3 key, never a bare "name"), polls
   any property in their code named like a song title, and lists what their code uses (TWUtil, TWClient, a
   messenger service, gocsdk, zj_bt), the properties with their values, content addresses and the /dev ports.
   The unit's stock home screen does show the song (user, 2026-12-09), so the path is in its code: 1.6 lists the
   home screen's music/Bluetooth names first and which found names its manifest (and com.tw.bt's) takes in.
   Never read the serial ports: the vendor app owns them and loses every byte read. If 1.6 still hears nothing,
   the next step is the user's photo of those lines (and whether the stock home screen shows the song); the song
   may travel over TWUtil or com.tw.core's exported MessengerService, whose message codes are unknown. Adjust
   `Casts.songOf` to whatever keys show up. Also check that the cover lookup runs (it needs
   internet, e.g. a phone hotspot), that play/pause/next reach `com.tw.bt` as media keys, and that the play icon
   follows the music. If media keys don't reach it: `com.tw.bt` has an exported `.ATBluetoothReceiver`, but its
   actions aren't known.
2. **Android Auto** (low priority: the user dropped the card). Open Headunit failed for the user over both USB
   and WiFi, reason unknown. Start from the 1.5 check screen's "Phone-link apps" and "USB" lines.
   - Get Open Headunit's log: Settings → Advanced → Debug → Verbose, reproduce, then Export.
   - On the phone, Android Auto 17.4+ needs Android Auto's developer settings (tap the version 10 times) →
     "Start head unit server" for wireless.
   - Headunit Reloaded is the paid alternative (it has a trial); ask before buying it.
   - Once one works, it opens from Apps (the user wants no big card back).
3. **A slow unit.** Maps took about 2 minutes to open before the factory reset; the likely cause is 983 MB of RAM.
   There is no maps app now. If the user wants it snappier, start from the 1.5 check screen's "Start with the
   unit" list and free storage, then propose a disable list for the user to approve. Without adb they disable by
   hand in Settings → Apps → Disable, which is reversible like `pm disable-user`; the never-disable list above
   still applies. `com.dofun.variety` (theme switcher, ongoing) is a likely candidate once Dash is home. The user
   can set the animation scales to 0.5 in Developer options. If a maps app comes back, Organic Maps runs on
   Android 5+ without Google services; Google Maps stopped releasing for Android 8.1 in August 2025.
4. **Not picked** (offered 2026-12-08/09; don't push them): volume by swiping the card (Topway takes
   `Intent("com.unisound.unicar.broadcast.action").setPackage("com.tw.service").putExtra("type",
   "volumeup"|"volumedown")`, 3 MCU steps per press, from DriveDeck's `TopwayVolume.kt`), and weather drawn
   into the sky.
5. **GPS extras on a real drive:** check the heading follows the road, the trip distance looks right, and the
   sky switches near the real sunrise and sunset.
6. **Start-up moment on the unit:** find out whether the unit powers down or sleeps with the ignition (without adb:
   does the fade play when the car starts?), and check it plays only once.

## Building on the Mac

You need JDK 17 and the Android SDK, with `local.properties` containing `sdk.dir=...`. Then run
`./gradlew assembleRelease`.

The release signing key (`app/dash.jks` plus `keystore.properties`) is **only on the Windows PC**, not in git.
Without it, builds are signed with the debug key and can't install over the released APK. Uninstall Dash on the
unit first; this loses the chosen apps. If the user wants Mac builds to update the
installed app, ask them to copy those two files over from the PC.
