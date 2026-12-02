# Roku Direct Remote — build the APK on GitHub

Experimental Android app for the Philips 55" Roku TV (55PUL6673/F6).
It tries Wi-Fi Direct to find the TV, then sends Roku ECP commands on
port 8060. It also has a manual-IP fallback (default 10.213.212.221,
the TV's address on the Galaxy S25 FE hotspot).

**v2 adds "Play Movie":** play a movie file stored on the phone
directly on the TV, without screen mirroring. See "Play Movie" below.

> **Warning: this is experimental and probably will not work.**
> Roku does not officially support Wi-Fi Direct phone remote control.
> The TV's DIRECT-Roku presence is for its own physical remote and
> Miracast, not for a phone app. Build it to test it, not because
> success is expected. The manual-IP mode works when phone and TV
> share a hotspot / Wi-Fi network — that proves the buttons work.

## What you need

- A free GitHub account (github.com)
- Your Galaxy S25 FE, to install the finished .apk

No computer, no Android Studio needed — GitHub builds the app for you.

## Steps

1. On github.com, click **+ > New repository**.
   Name it `roku-direct-remote`, leave it Public, tick
   **Add a README file**, then **Create repository**.
2. On the new repo page, click **Add file > Upload files**.
   Upload **everything in this folder** — all files and folders,
   including the hidden `.github` folder (your file picker may hide
   it; if it does, upload `.github/workflows/build-apk.yml` by
   using **Add file > Create new file** and pasting its contents,
   or upload the zip and unzip it in the repo).
   Then click **Commit changes**.
3. Click the **Actions** tab. You should see a run called
   **Build APK** starting. Wait for it to finish — a few minutes.
   If it fails, click the failed run and read the red error at the
   bottom; the usual fix is to re-run it once.
4. When the run is green, click it, scroll to **Artifacts**, and
   download **roku-direct-remote-apk**. Unzip it on your phone —
   inside is `app-debug.apk`.
5. On your S25 FE, open the .apk file. Allow **Install unknown apps**
   for the app opening it (Files / Chrome) if asked, then Install.
6. Open **Roku Direct Remote**, grant the nearby-devices permission,
   tap **1. Discover Wi-Fi Direct peers**, tap the TV in the list,
   then try **Vol +**.
   If Direct fails, test the fallback: join the same hotspot as the
   TV, leave the IP as the TV's current address, tap **2. Probe**,
   then **Vol +**.

## Play Movie (v2, no screen mirroring)

The phone is the hotspot host, so the official Roku app's
discovery / Play on Roku does **not** work from the host phone —
SSDP discovery does not loop back to the phone that is hosting
the hotspot. This app works around that with manual-IP direct
ECP, which is why the remote buttons work. The movie feature
uses the same idea: the phone serves the file itself, over the
hotspot, and the TV pulls it.

There are two paths, tried in this order:

### Path A — "Play on TV (try Play on Roku)"
1. Tap **Choose movie file(s)** and pick a movie (MP4 first).
2. Tap **Play on TV (try Play on Roku)**.
3. The app starts a tiny web server on the phone (port 8080,
   with Range / seek support) and tells the TV, over ECP, to
   open Roku's Play on Roku app (15985) with that video URL.

**Caveat:** Roku locked this down in OS 11.5 (2022). On this TV
(OS 16.0.4) it may open and then exit immediately. That is
expected — use Path B instead. The app tells you the HTTP
result on screen.

### Path B — "Share as DLNA server" (reliable)
1. Tap **Choose movie file(s)** and pick one or more movies.
2. Tap **Share as DLNA server**. The phone now runs a minimal
   DLNA / UPnP media server: it announces itself with SSDP
   (multicast 239.255.255.250:1900) and serves a ContentDirectory
   listing your chosen file(s).
3. On the TV, open **Roku Media Player** (there is a button for
   this in the app, channel 2213), pick
   **Roku Direct Remote Media Server**, and play the movie there.
4. Keep this app open while sharing — the server stops when the
   app is closed. Tap **Stop sharing** when you are done.

**Why DLNA pull, not DLNA push:** Roku has no AVTransport DLNA
renderer service, so pushing a file to the TV with
SetAVTransportURI will not work. Pulling from Roku Media Player
is the path that works.

### Supported formats
- **MP4 with H.264 — best, try this first.**
- MKV / HEVC — best-effort; Roku decodes these directly in
  Roku Media Player, but some files may not play.
- No transcoding: the phone serves the file as-is. If a file
  will not play, it is a format/codec the Roku does not support.

### Hotspot caveat
The TV must be able to reach the phone. The app shows the
phone's hotspot IP on screen (the address in the same range as
the TV, e.g. 10.213.212.x — never 127.0.0.1). If the server
says the phone IP is unknown, turn the hotspot on and make
sure the TV is connected to it.

### Technical notes
- No new Gradle dependencies. The HTTP server (port 8080,
  Range support) and the DLNA server (SSDP + ContentDirectory
  SOAP) are pure Java/Kotlin stdlib, written for this app.
  Cling / jUPnP was considered and rejected: heavy, many
  transitive dependencies, unmaintained Android support.
- The DLNA server is minimal: it answers M-SEARCH, sends
  NOTIFY alive, and implements ContentDirectory Browse for the
  chosen files only. It does not implement search, sorting, or
  playlists.

## If GitHub says the upload is too big / files are missing

Make sure the `.github/workflows/build-apk.yml` file is in the repo —
without it, no build runs. The whole project is small (no SDK or
build folders included).

## Sources

- Roku ECP: https://developer.roku.com/dev/docs/external-control-api
- Android Wi-Fi Direct: https://developer.android.com/develop/connectivity/wifi/wifi-direct
