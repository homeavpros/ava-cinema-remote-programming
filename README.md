# AVA Cinema Remote Programming (desktop app)

See and control an Android device, such as an AVA Cinema Remote, from your Windows PC over Wi‑Fi.

## Install

1. Run `AVA-Cinema-Remote-Programming-Setup-2.1.0.exe`.
2. The installer isn't code-signed, so Windows may show "Windows protected your PC." Click **More info**, then **Run anyway**.
3. Open **AVA Cinema Remote Programming** from the Start menu or the desktop shortcut.

On first launch, AVA Cinema Remote Programming looks for Google's adb tool in the usual places: your PATH, Android Studio's SDK folder, `C:\platform-tools`, and `platform-tools` folders in your home, Downloads or Desktop folder. If it can't find adb, it downloads it from Google once (about 7 MB).

## Connect the remote

1. On the remote, go to **Settings → Developer options → Wireless debugging** and turn it on.
2. In AVA Cinema Remote Programming, open **"First time? Pair the device."** On the remote, tap **Pair device with pairing code**. Enter the IP:port and 6-digit code it shows, then press **Pair**.
3. Enter the **IP address & port** from the main Wireless debugging screen and press **Connect**.
4. Press **Mirror**.

The connection port changes when the remote restarts. If that happens, repeat step 3. You don't need to pair again.

If the remote has a second screen (like the Cinema Remote's keypad), it appears below the main screen, and you can click and type on it too.

Click to tap, drag to swipe, scroll with the mouse wheel, and click the screen and then type to enter text. Buttons under the screen cover Back, Home, Recents, Volume and Wake.

The mirror page is also available at http://localhost:8000 while the app is open, on this PC only.

## Automatic updates

Each time the app opens, and every 4 hours while it's open, it checks this repository's `manifest.json`. If there's a newer version, it downloads the changed files, checks each one against its SHA-256 hash, and asks whether to restart.

To publish an update:

```
node scripts/make-update.mjs 2.1.1 "What changed"
git add -A && git commit -m "v2.1.1" && git push
```

Only `server.js`, `public/*` and `package.json` update this way. Changes to `main.js`, Electron or `vendor/` need a new installer. Build it, then run the publish step with that installer's version as the third argument (`minShell`), so older installs know to wait for the new installer.

## Build from source

You need Node.js 18 or newer.

```
npm install
npm start           # run the app
npm run dist:win    # build the Windows installer into dist/
```

These files aren't in the repository, so add them before building:

- `vendor/scrcpy-server`: scrcpy server v3.3.4 from https://github.com/Genymobile/scrcpy/releases/tag/v3.3.4 (the file `scrcpy-server-v3.3.4`, renamed)
- `build/icon.ico`: any 256×256 icon

## Credits

Uses the open-source [scrcpy](https://github.com/Genymobile/scrcpy) server v3.3.4 by Genymobile (Apache 2.0). It's copied to the device while mirroring and removed afterward.
