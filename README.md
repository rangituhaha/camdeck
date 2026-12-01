# CamDeck

One-screen control for multiple OBSBOT Tail 2 cameras: live thumbnails of every camera, tap to switch, **draw a box to frame and track**, joystick, zoom, presets.

## Install on an Android tablet
On the tablet, open **[github.com/rangituhaha/camdeck/releases/latest](https://github.com/rangituhaha/camdeck/releases/latest)**, tap **CamDeck.apk**, then open it and allow installing. Connect the tablet to the same Wi-Fi as the cameras, open CamDeck, tap ⚙ and add your cameras' IP addresses.

## What's here
- `app/` — the Android app (talks to the cameras directly over VISCA-over-IP and OSC, shows live RTSP video).
- `bridge/` — the computer version: run it on a PC/Mac and use it from iPads or any browser.

Every push to `main` builds a new `CamDeck.apk` automatically (see Actions).
