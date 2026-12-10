# Watch Face Sideloader (realme Watch S5 / VeryFit IDO)

A tiny Android app that reads `.iwf` / `.iwf.lz` watch-face files and pushes them
to a **realme Watch S5** (and other VeryFit/IDO "protocol V3" watches) over BLE —
no realme Link needed.

> **Status: experimental.** Built clean-room from the VeryFit V3 protocol. The
> watch's firmware is untested against this client — expect to iterate. The one
> unconfirmed detail is the END_TRANSFER checksum (see below).

## Install

Grab `app-debug.apk` from the latest [Release](../../releases) and install it
(enable "install unknown apps"). Or build it yourself:

```
./gradlew assembleDebug
# -> app/build/outputs/apk/debug/app-debug.apk
```

## Use

1. **Scan** — grant Bluetooth permissions, pick your watch from the list.
2. **Pick file** — choose a `.iwf`, `.iwf.lz`, or a `.zip` of the face tree (the app packs zip/.iwf in-app). `.iwf` is
   compressed to FastLZ in-app; `.iwf.lz` is sent as-is.
3. **Upload** — streams the face and applies it.

Make faces with [iwf-tools](https://github.com/HighwayStar/iwf-tools):
`python3 iwf.py pack MyFace MyFace.iwf` (the app compresses) or
`python3 iwf.py pack MyFace MyFace.iwf.lz --packed`.

## The checksum dropdown

The END_TRANSFER checksum algorithm is **not confirmed**. Observed values are
24-bit, which argues against CRC32. The dropdown lets you try **Sum of bytes**
(default), **CRC32**, or **CRC16** without rebuilding. If upload fails only at
"END_TRANSFER rejected", switch the method and retry. A BLE capture (btsnoop)
of one official upload would pin this down for good.

## Protocol (summary)

- GATT service `0x0AF0`, write `0x0AF6` → notify `0x0AF7`. No encryption (AES off).
- V3 frame: `33 DAADDAAD 01 | len | cmd | nseq | payload | CRC16/CCITT-FALSE`.
- Upload: `SET_FILE_INFO (D1 08)` → `START_TRANSFER (D1 01)` → `SET_BATCH_SIZE
  (D1 05)` → data packets `D1 02 + chunk` → `END_TRANSFER (D1 03 + checksum)` →
  V3 `APPLY_WATCHFACE (0x08)`.

## License

MIT. Protocol details are interoperability facts, reimplemented here from
scratch (no GPL code copied).
