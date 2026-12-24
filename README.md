# Halflight

A video camera for Android that gives you a film camera's controls. Free, open source, no ads and no
accounts. It goes online only to look for its own updates here on GitHub, which you can turn off.

It was built for the Poco F6, but it reads what each phone can do and offers only that.

## What it does

- **Exposure:** the shutter stays at natural motion blur and ISO does the work, so clips don't
  jitter. Shutter, ISO, brightness, white balance, tint and focus can all be set by hand.
- **Log:** HalfLog, an open log curve that the camera applies itself, before it reduces the picture
  to 8 bits. The formula is in `core/HalfLog.kt`.
- **Looks:** six colour styles, saved into the clip or only shown on screen. Bring your own `.cube`
  LUT, or export these for an editor.
- **Helpers:** focus outline, zebra stripes, exposure colours, waveform, RGB parade, histogram,
  level, frame guides and focus marks to glide between.
- **Files:** H.265 in 10 bits or 8, or H.264, at up to the phone's top bitrate, with a constant
  frame rate and sound locked to the picture.
- **Sensor direct:** builds the picture from raw sensor frames, past the phone's own processing.
  Still a test.
- **Updates:** looks for a newer version once a day, checks the download, and lets Android ask
  before it installs. Never during a take.
- **Phone check:** records a few seconds in each mode and writes down what the phone really did.

## First things to try

1. Choose **Ready to post** on the first screen, then film ten seconds in daylight at 4K 24.
2. Turn the phone on its side and try the looks (the three circles, top left).
3. Open the light bulb for six shots to practise, each with the camera already set.
4. Run **Settings > Check this phone** and keep the result. It shows what the phone really does.

Clips are saved in the gallery under `DCIM/Halflight`.

## What has been tested

On virtual phones: opening, filming, stopping, both ways up, each lens, log, looks, the raw mode at
a small size, sound that starts with the picture, and the phone check. A virtual phone is slow and
has no 10-bit recording, so these still need a real one: true frame rates, 4K, 10-bit files, 60
frames, lens stabilisation, heat, and how the footage looks.

## Building it

`./gradlew assembleRelease` with Android SDK 36 and Java 17. GitHub Actions does the same on every
push, and films with it on a virtual phone.

`app/trial.jks` signs test builds so that each installs over the last. It is public, so an APK signed
only with it could come from anyone. Releases are signed with a private key that takes over from it
(`tools/make-key.sh`, or `tools/make-key.ps1` on Windows, and
`tools/sign.sh`), and the app takes updates only from that key.

To release: raise the version in `app/build.gradle.kts`, write `notes.txt`, push, wait for the tests
to pass, then push a tag such as `v0.5.0`. If you publish your own version, change the app's id and
point `halflight.updates` in `gradle.properties` at your own releases, or leave it empty.

## Where things are

- `core` colour, exposure and timing maths, with no Android in it
- `camera` reading the phone's cameras and running them
- `gl` the shaders and everything that draws the picture
- `record` video, sound and files
- `ui` the controls

## Licence

GNU General Public License, version 3 or later. See `LICENSE`. All code, looks and artwork here were
made for Halflight. It is not connected to any camera company.
