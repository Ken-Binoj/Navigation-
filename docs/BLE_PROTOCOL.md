# BLE Communication Protocol

This document defines the BLE contract between the Android companion app and the ESP32-Nav display. Keep both implementations aligned with this specification.

## GATT

| Item | Value |
| --- | --- |
| Device name | `ESP32-Nav` |
| Service UUID | `12345678-1234-1234-1234-1234567890ab` |
| Route characteristic UUID | `12345678-1234-1234-1234-1234567890ac` |
| Characteristic properties | Write and Write Without Response |

The Android client requests an ATT MTU of 512 bytes. Keep each UTF-8 payload at or below 380 bytes so it fits in one BLE write with headroom.

## Encoding and payload

Payloads are UTF-8 plain text, with no terminating newline:

```text
<ARROW>|<DISTANCE>|<POINTS>|<LABEL>|<STUBS>|<META>
```

- **POINTS** is a semicolon-separated list of up to 25 integer pixel coordinates in the `0..240` range: `<x1>,<y1>;<x2>,<y2>;...`.
- **LABEL** is the optional fourth field containing a UTF-8 name, with `|` and `;` removed and a maximum of 24 characters. Send a locality label only when it changes; an empty label on a normal navigation packet means retain the previously received locality.
- **STUBS** is the optional fifth field containing up to 6 side-road stubs. Each entry is `x,y,angle`, separated by semicolons. `x,y` are junction pixel coordinates in the `0..240` range. `angle` is an integer screen-space direction in degrees: `0` is straight up, `90` is right, `180` is down, and `270` is left. If the total packet would exceed 380 UTF-8 bytes, drop the farthest stubs first. Packets must never be truncated.
- **META** is an optional sixth field on navigation packets. It is encoded as `<progressPct>,<remDist>,<eta>,R<0|1>P<0|1>A<0|1>`. `progressPct` is an integer from `0` to `100`; `remDist` is compact remaining trip distance such as `23 km` or `850 m`; `eta` is the short arrival time such as `4:25 PM`. `R` reports Rain Lock, `P` reports the Outer-Bezel Progress Ring, and `A` reports the Amber Rerouting Pulse. Example: `62,23 km,4:25 PM,R0P1A0`.
- Packets must remain at or below 380 bytes. Receivers accept legacy three-, four-, and five-field packets; when META is absent, its optional display features remain at their configured/default values.
- Standalone controls use the same BLE characteristic: `CFG|R<0|1>|P<0|1>` immediately updates Rain Lock and Outer-Bezel Progress Ring, including while idle. `IDLE` is sent when ending a trip and returns the display to `READY FOR ADVENTURE` without invoking the stale-data guard.
- **ARROW** is one maneuver code:
  - `S` — Straight
  - `L` — Left turn
  - `R` — Right turn
  - `SL` — Slight left / keep left / exit left
  - `SR` — Slight right / keep right / exit right
  - `U` — U-turn
  - `F` — Finish / destination reached
  - `O1`–`O6` — Roundabout, take exit 1 through 6
- **DISTANCE** is a short human-readable string, such as `0.5 km` or `120 m`.
- **Coordinates** are integer screen pixel coordinates from `0` to `240` inclusive on the 240×240 round display. The view is heading-up, with the user's current position anchored near `(120, 185)`.
- A packet may contain at most 25 coordinate points.
- A packet may contain at most 6 side-road stubs.
- For arrival (`F`), the points and stubs fields are empty and `LABEL` is the destination name, for example `F|0 m||Kochi Airport|`.
- During navigation, `LABEL` is the user's current locality, for example `S|180 m|120,185;120,130|Nedumbassery`. The field may be empty when no place name is available.
- Once a locality has been sent, subsequent packets may use an empty fourth field until the locality changes. The fifth field remains reserved for side-road stubs.

### Example valid payload

```text
R|0.5 km|65,185;85,155;115,165;135,120;175,95|Nedumbassery|120,140,90;120,105,270|62,23 km,4:25 PM,R0P1A0
```

Roundabout instructions use a two-character arrow code:

```text
O2|150 m|120,185;120,145;140,120;175,115|Nedumbassery|130,155,45;110,130,300
```

## Manual test with nRF Connect

1. Open nRF Connect and scan for `ESP32-Nav`, then connect.
2. Find service `12345678-1234-1234-1234-1234567890ab` and its route characteristic `12345678-1234-1234-1234-1234567890ac`.
3. If available, request an MTU of 512 bytes.
4. Choose **Write** (or **Write Without Response**) and enter the example payload as UTF-8 text:
   `R|0.5 km|65,185;85,155;115,165;135,120;175,95|Nedumbassery|120,140,90;120,105,270|62,23 km,4:25 PM,R0P1A0`
5. Write the value. The ESP32 display should render the right-turn instruction and route points.
