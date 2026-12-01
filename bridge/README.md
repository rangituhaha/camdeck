# CamDeck — one-screen control for multiple OBSBOT Tail 2 cameras

One iPad (or phone, or laptop) controls every camera: live thumbnails of all cameras across the top, tap one to select it, then **draw a box on the big preview** to frame and lock tracking on that person. Joystick, zoom rocker, 9 presets per camera, pinch-to-zoom, keyboard and Xbox/PlayStation controller support. Every device that opens the page stays in sync, and your Stream Deck (through Companion) can drive it too.

```
 Tail 2 ─┐                      ┌─ iPad (Safari)
 Tail 2 ─┼── your network ── laptop running CamDeck ──┼─ phone
 Tail 2 ─┘   (VISCA / OSC / RTSP)                     └─ Stream Deck via Companion
```

## 1. Install (once)
1. Install **Node.js** (LTS) from nodejs.org.
2. Install **ffmpeg** (for the live previews) — Mac: `brew install ffmpeg`; Windows: `winget install ffmpeg`.
3. Unzip this folder somewhere on the laptop that's on the same network as the cameras.

## 2. Set up each Tail 2
In Obsbot Start or the camera's Web UI:
- Give the camera a **fixed IP address** (or a DHCP reservation on your router).
- Turn on **VISCA over IP** and **OSC**, and note the OSC port.
- Turn on **RTSP** and copy the RTSP address shown.

## 3. Edit `config.json`
For each camera set `name`, `color`, `ip`, `oscPort` and `rtsp`. Add or remove camera blocks as needed (up to 9 work with the number keys).

## 4. Run it
- Mac: double-click `start-mac.command` (or run `node server.js`).
- Windows: double-click `start-windows.bat`.

The window prints an address like `http://192.168.1.20:8080`. Open it on each tablet:
- **iPad:** Safari → **Share → Add to Home Screen**.
- **Android tablet:** Chrome → **⋮ menu → Add to Home screen** (or **Install app**).

Either way it gets a CamDeck icon and opens full-screen like an app, and the screen stays awake while it's open. You can use iPads and Android tablets at the same time; they all stay in sync.

## How "draw a box" works
- **Drag a box** around a person → the camera pans, tilts and zooms to put them in the centre, then switches on AI tracking and locks onto them (that's **Frame + Track**). Choose **Frame only** if you just want the shot without tracking.
- **Tap** anywhere → that point becomes the centre of the shot.
- **Pinch** → zoom.

The public OBSBOT control protocols (VISCA and OSC) don't publish a "track the person inside this rectangle" command the way the Start app does internally. So CamDeck frames the box itself and then uses AI Lock, which locks onto whoever is in the centre. In practice you get the same result. If OBSBOT's Tail 2 OSC sheet lists a target-select command, put it in `config.json → osc.commands.selectTargetRect` and CamDeck will send the box straight to the camera instead.

**Calibrate once per camera** (Settings ⚙ → Start calibration) so the box lands exactly. Zoom out, draw a box round something still, the camera nudges, then draw round the same thing again. The result is saved to `config.json`.

## Stream Deck / Companion
Add a **Generic HTTP** connection in Companion and use GET requests. `active` means whichever camera is currently selected, so one set of buttons works for every camera:

| Button | URL |
|---|---|
| Select camera 2 | `http://LAPTOP-IP:8080/api/select/2` |
| Next / previous camera | `/api/next`, `/api/prev` |
| Track on / off / toggle | `/api/cam/active/track?on=1`, `?on=0`, `/api/cam/active/track` |
| Lock target | `/api/cam/active/lock?on=1` |
| Recall / save preset 3 | `/api/cam/active/recall?n=3`, `/api/cam/active/save?n=3` |
| Zoom to 50% | `/api/cam/active/zoomTo?v=0.5` |
| Home | `/api/cam/active/home` |
| One specific camera | `/api/cam/cam2/recall?n=1` |
| Any VISCA command | `/api/cam/active/visca?hex=8101040702FF` |
| Any OSC command | `/api/cam/active/osc?address=/OBSBOT/...&args=1` |

## Controls cheat sheet
| | Touch | Keyboard | Game controller |
|---|---|---|---|
| Select camera | tap thumbnail | 1–9 | LB / RB |
| Pan / tilt | joystick | arrows / WASD | left stick |
| Zoom | rocker, pinch | + / − | triggers or right stick |
| Track / Lock | buttons | Space / L | A / B |
| Home | button | H | Y |
| Presets | tap = go, hold = save | | |

## If something doesn't respond
- **Nothing moves:** check the IP, and that VISCA over IP is on. If your firmware wants plain VISCA without the Sony header, set `"visca": { "port": 52381, "framing": "raw" }` (some cameras use port 1259). You can also set `"transport": "tcp"`.
- **Moves the wrong way:** set `invertPan` / `invertTilt` to `true`.
- **Track/Lock buttons do nothing:** the OSC addresses in `config.json → osc.commands` are the documented OBSBOT ones. Compare them with OBSBOT's **Tail 2 OSC definition** spreadsheet (obsbot.com → OSC) and the OSC port shown in the camera's settings, and fix any that differ. No code changes are needed.
- **No preview:** check the `rtsp` address plays in VLC, and that ffmpeg is installed.
- **Joystick safety:** if the iPad drops off Wi-Fi mid-move, the bridge stops the camera after 0.6 s.
