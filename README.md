# Dash

A light home screen for a cheap Android car head unit (1280×720): big clock, GPS speed, what's playing
with its cover on a card across the right side, and a dock for Maps, Music, Bluetooth, Phone, Apps and Settings.
Plain Android views, no libraries, about 390 KB.

## Install from a Mac

```sh
brew install android-platform-tools
adb connect <head-unit-ip>:5555
adb install -r app-release.apk
```

The APK is on the Releases page. Then on the unit:

1. Press Home, pick **Dash**, then **Always**.
2. Tap the music card and allow **Dash** under Notification access (song, artist, cover).
3. Allow location (speed).
4. Hold Maps, Music, Bluetooth or Phone to choose the app it opens. Hold Settings for the home-app chooser.

Swipe the music card left or right to skip tracks. Covers the Bluetooth app doesn't pass on are looked up online
(Deezer, then Apple) from the song name. Dash takes the song from any app's media session, from the Bluetooth
app's own media service, from its notification, or from the broadcasts it sends (names Dash finds in that app's
code). The card takes the cover's colour, with a soft light in the cover's colours behind it.

If the song doesn't show, hold the music card: the check screen lists everything Dash can see of the music and the
unit. Take a photo of it.

The sky follows the real sunrise and sunset where you are, with tonight's moon, a dimmer screen at night and the
odd shooting star. The date line shows the weather (Open-Meteo, when online), the line above the speed shows
heading and trip, and tapping the speed opens a full-screen drive view. Hold the speed to set a speed alert
(120 km/h at first; 50 to 140 or off): above it the speed turns amber. When the unit starts, or wakes after a minute or more off, the
screen fades up from dark and the clock, cards and dock rise into place.

## Build

Needs JDK 17 and the Android SDK (`local.properties` with `sdk.dir=...`).

```sh
./gradlew assembleRelease
```

The signing key is not in git. With `app/dash.jks` and `keystore.properties` in place, builds are signed
with it and update the installed app; without them they use the debug key, so uninstall Dash before
installing such a build over the released one.

Fonts: Barlow, under the SIL Open Font License (`FONT-LICENSE-OFL.txt`).
