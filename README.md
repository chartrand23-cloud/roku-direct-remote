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
- **Voice from the lock screen** — add the 2×2 **Direct Remote Voice** mic widget and tap it to talk to your TV without unlocking your phone or opening the app. On Samsung phones, Samsung's free **Good Lock** app (LockStar module) is what lets you put widgets on the lock screen: install Good Lock from the Galaxy Store, open LockStar, and add the Direct Remote Voice widget there. The widget also works on the home screen on any Android phone.
- **On-screen keyboard** — type into the TV's search and text
  fields from your phone.
- **Home screen & lock screen widget** — the full sunset remote
  as a widget, no need to open the app. On Samsung phones, Good
  Lock can put the widget on the lock screen, and there are
  lock-screen play/pause controls too.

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

Download the latest release — no GitHub account needed:

**https://github.com/chartrand23-cloud/roku-direct-remote/releases/tag/v3.51**

1. Download **app-release.apk** from that page. (If you have the
   debug build installed, uninstall it first — the release build
   is signed with a different key, so it cannot install over the
   debug one. After that, updates install over it normally.)
2. On your phone, open the downloaded file. Allow **Install
   unknown apps** for the app opening it (Files / Chrome) if
   asked, then Install.
3. Open **Direct Remote for Roku TV**, grant the nearby-devices
   permission, tap **Find Rokus**, tap your TV in the list, and
   try **Vol +**. Allow notifications when asked, or the
   lock-screen controls will not show.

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
