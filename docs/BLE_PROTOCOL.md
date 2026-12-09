# BLE Communication Protocol

This document defines the BLE contract between the Android companion app and the ESP32-Nav display. Keep both implementations aligned with this specification.

## GATT

| Item | Value |
| --- | --- |
| Device name | `ESP32-Nav` |
| Service UUID | `12345678-1234-1234-1234-1234567890ab` |
| Route characteristic UUID | `12345678-1234-1234-1234-1234567890ac` |
| Characteristic properties | Write and Write Without Response |

The Android client should request an ATT MTU of at least 256 bytes. Keep each route payload strictly below 200 bytes so it fits in one BLE write.

## Encoding and payload

Payloads are UTF-8 plain text, with no terminating newline:

```text
<ARROW>|<DISTANCE>|<x1>,<y1>;<x2>,<y2>;...[|<LABEL>]
```

- **LABEL** is an optional fourth field containing a UTF-8 name, with `|` and `;` removed and a maximum of 24 characters. Packets must remain strictly below 200 bytes; reduce route points if needed. Send a locality label only when it changes; an empty label on a normal navigation packet means retain the previously received locality. Receivers may also accept legacy three-field packets.
- **ARROW** is one maneuver code:
  - `S` — Straight
  - `L` — Left turn
  - `R` — Right turn
  - `U` — U-turn
  - `F` — Finish / destination reached
  - `O1`–`O6` — Roundabout, take exit 1 through 6
- **DISTANCE** is a short human-readable string, such as `0.5 km` or `120 m`.
- **Coordinates** are integer screen pixel coordinates from `0` to `240` inclusive on the 240×240 round display. The view is heading-up, with the user's current position anchored near `(120, 185)`.
- A packet may contain at most 25 coordinate points.
- For arrival (`F`), the points field is empty and `LABEL` is the destination name, for example `F|0 m||Kochi Airport`.
- During navigation, `LABEL` is the user's current locality, for example `S|180 m|120,185;120,130|Nedumbassery`. The field may be empty when no place name is available.
- Once a locality has been sent, subsequent packets may end with an empty fourth field until the locality changes, for example `S|120 m|120,185;120,110|`. An empty label does not clear the receiver's stored locality.

### Example valid payload

```text
R|0.5 km|65,185;85,155;115,165;135,120;175,95|Nedumbassery
```

Roundabout instructions use a two-character arrow code:

```text
O2|150 m|120,185;120,145;140,120;175,115|Nedumbassery
```

## Manual test with nRF Connect

1. Open nRF Connect and scan for `ESP32-Nav`, then connect.
2. Find service `12345678-1234-1234-1234-1234567890ab` and its route characteristic `12345678-1234-1234-1234-1234567890ac`.
3. If available, request an MTU of at least 256 bytes.
4. Choose **Write** (or **Write Without Response**) and enter the example payload as UTF-8 text:
   `R|0.5 km|65,185;85,155;115,165;135,120;175,95|Nedumbassery`
5. Write the value. The ESP32 display should render the right-turn instruction and route points.
