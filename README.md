# SoftFlash Samsung

Universal Samsung Download Mode flasher that runs on an Android phone and
flashes another Samsung phone over OTG - no PC needed.

> **Warning:** Flashing can brick a phone and voids warranty (Knox trips).
> Back up first. Use only files made for the exact model being flashed.
> OEM Unlock must be ON and FRP LOCK OFF. This app does not bypass FRP.

## Features

Generic flows work on any Samsung phone detected in Download Mode
(USB VID `04E8`, PIDs `685D`/`6601`/`68C3`/`68EF` etc.), using the phone's
own PIT partition table for mapping:

- Flash your own recovery file (`.tar` / `.tar.md5` / `.img` / `.img.lz4`)
- Flash stock ROM (firmware zip or BL/AP/CP/CSC tars, LZ4 supported)
- PIT test (read partition table without flashing)
- Send back to Download Mode by command
- Download Mode without buttons via ADB (USB debugging required)
- FRP / OEM Unlock information
- Custom ROM zip device-assert check
- Save Magisk v26.4 zip for recovery install
- Full English, categorized premium dark UI with live log

### J7 Prime one-click (SM-G610F/DS, on7xelte only)

Bundled images are only for the Galaxy J7 Prime. They are blocked when the
detected partition layout does not match the J7 Prime (BOOT 32 MB /
RECOVERY 38 MB), so they are never flashed to other models:

- **PUSH NOW** two-stage button-less TWRP + Magisk (for faulty Volume Up)
- **AUTO ORANGEFOX** one-click OrangeFox to BOOT + RECOVERY
- **AUTO FLASH TWRP** permanent bundled TWRP
- **ALL-IN-ONE** stock + TWRP + Magisk in one session
- **TWRP + Magisk** together from a stock zip (boot patched on-device)

## How to use

1. Turn the Samsung phone off. Hold Volume Down + Home/Bixby + Power, then
   press Volume Up at the warning screen (Download Mode).
2. Connect the OTG adapter to the host phone and the cable to the Samsung
   phone. Allow the USB permission.
3. Pick a flash option. For generic options, select files made for the
   connected model.
4. Do not move the cable while flashing. One Odin session per Download
   Mode entry: re-enter Download Mode between sessions.

## Screenshots

<!-- TODO: add screenshots here -->

## Build

Manual build, no Gradle. Requires JDK 17 and Android SDK
(platform android-34, build-tools 34.0.0):

```bash
./build.sh 3.5 22
```

The signing key is **not** in this repo. `build.sh` creates a local keystore
under `signing/` on first run (gitignored). Bundled binary assets
(TWRP/OrangeFox/Magisk images under `assets/`) are also gitignored; place
them locally before building a full APK.

## Credits

See [CREDITS.md](CREDITS.md). SoftFlash is built on the work of Heimdall,
TWRP, OrangeFox, Magisk, LineageOS and others - full credit there.

## License

SoftFlash's own code: MIT (see [LICENSE](LICENSE)). Bundled third-party
binaries remain under their own licenses (mostly GPLv3) and are not
relicensed by this project.

## Disclaimer

No warranty. Flashing is at your own risk. Samsung, Galaxy, Odin and Knox
are trademarks of Samsung Electronics. This is an unofficial community tool.


## Contributors

- Razibul Islam (SoftStudio)
- Muse (Meta AI) — co-author, development assistance
