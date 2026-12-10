# Direct Remote for Roku TV

An Android remote for Roku TVs and sticks that works **without home
Wi-Fi**. Your phone's hotspot is the network: turn the hotspot on,
connect the TV to it, and this app finds the TV and controls it —
no router, no home internet needed.

## What it does

- **Full remote** — power, volume, mute, home, back, D-pad,
  play/pause, rewind, fast-forward, instant replay, plus one-tap
  shortcuts for Netflix, Disney+, YouTube, Paramount+ and Live TV.
- **Find Rokus** — auto-discovery scans your Wi-Fi / hotspot for
  Roku TVs and sticks (SSDP, remembered devices, and a subnet
  sweep as a fallback). No need to type an IP.
- **Play Movie** — play movies stored on your phone directly on
  the TV, with no internet and no screen mirroring. The phone runs
  a small DLNA media server over the hotspot; open Roku Media
  Player on the TV, pick "Roku Direct Remote Media Server", and
  play. MP4 with H.264 works best.
- **Private listening** — hear the TV through your phone's
  headphones, so you can watch without waking anyone. Keeps
  playing with the screen off, and pauses for phone calls.
- **Voice control** — tap the mic and say what you want, including
  opening apps and setting the volume by number.
- **On-screen keyboard** — type into the TV's search and text
  fields from your phone.

## How it works

The app talks to the TV with Roku's ECP interface (plain HTTP on
port 8060), so the phone and the TV just need to be on the same
network — your phone's hotspot counts. The official Roku app does
not work from the phone that is hosting the hotspot; this one does.

Note: a TV that was never connected to any network cannot be
reached by any phone app — there is nothing for the app to find.
For a lost or broken remote and a never-networked TV, a cheap
universal IR remote (about $5–10) is the answer, not an app.

## Get the app

No computer or Android Studio needed — GitHub builds it for you.

1. Go to the **Actions** tab, open the latest green **Build APK**
   run, and download the artifact you want from **Artifacts**:
   - `roku-direct-remote-apk` — debug build, for testing.
   - `roku-direct-remote-apk-release` — signed release build.
     This is the one to keep. (If you have the debug build
     installed, uninstall it first — the release build is signed
     with a different key, so it cannot install over the debug
     one. After that, updates install over it normally.)
2. On your phone, open the downloaded file. Allow **Install
   unknown apps** for the app opening it (Files / Chrome) if
   asked, then Install.
3. Open **Direct Remote for Roku TV**, grant the nearby-devices
   permission, tap **Find Rokus**, tap your TV in the list, and
   try **Vol +**.

Release builds are signed with a private key that lives outside
this repo (GitHub Actions secrets). The keystore file itself is
never committed.

## Support this app

This app is built and kept up by one person. If it helped you —
especially if it saved you from buying a new remote — a small tip
keeps it going:

**[Buy me a coffee on Ko-fi](https://ko-fi.com/louischartrand)**

Tips also go toward the $25 Google Play developer fee, so the app
can be published on the Play Store.

## Sources

- Roku ECP: https://developer.roku.com/dev/docs/external-control-api
- Android Wi-Fi Direct: https://developer.android.com/develop/connectivity/wifi/wifi-direct
