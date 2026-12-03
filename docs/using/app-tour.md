# App tour

> **Bench hardware only.** Never connect TwiistOff to a pump that is attached to a person.

## Screens

**Bottom tabs**

| Tab | What it does |
|-----|--------------|
| **Connect** | One gated block per step: Scan → Connect → Bond (label PIN) → MTU 247 → Registration check → Arm (key) → Ready. Likely pumps are highlighted with a badge for each reason they matched (serial-shaped name, manufacturer ID `0x026B`). |
| **Monitor** | The live decoded status: reservoir, battery, basal, pump state (per bit), loop, readiness ("can deliver" vs "is delivering"). Alarm, bolus-progress, prime, self-test and temp-basal banners sit above every screen. |
| **Deliver** | Standard bolus with live "delivered of requested" progress, plus STOP and suspend. |
| **Adjust** | Absolute temp basal set / cancel, suspend / resume basal, the pump's closed-loop switch. |
| **Menu** | Links to the pages below and the session export. |

**From the Menu**

| Page | What it does |
|------|--------------|
| **Set Up** | New-cartridge flow: **Declare fill 300 U** → **Start Prime** → **Stop Prime** → **Prime complete** → **Start Basal (verify first)**; **Check pump vs app** settings verify; settings readback from the pump log; the 48-slot pattern editors. |
| **Pump Menu** | **Suspend Insulin Delivery** / **Resume basal**, **Fill Cannula 0.70 U**, **Cassette Change / Battery Change**, **Forget pump**. |
| **History** | The pump's own event log, decoded into readable rows and cached locally. |
| **Settings** | Therapy settings and editors (basal, insulin sensitivity, carb ratio, glucose targets, limits, insulin model, alerts, audio). |
| **Advanced** (behind a confirmation) | The raw bench surface: raw command panel, GATT explorer (bonding controls, subscribe, read/write), provisioning blob review/write/readback, session log, REST bridge info. |

Rules the UI follows: stop actions are one tap everywhere and never gated; anything that starts or
changes delivery asks for confirmation and is gated on readiness and on the command path being proven
since the last arm or reboot. A field the pump has not reported shows "not reported", never a made-up
number.

## What the app does, in short

- Bonds as a normal LE Secure Connections peer with the 6-digit label PIN.
- Speaks the sealed command channel: HKDF-SHA256 keys, AES-CCM, truncated HMAC-SHA256 auth, CRC-16, packet
  and message numbering, therapy numbers ([Crypto and transport](../driver/crypto-and-transport.md)).
- Sends each therapy command **once** and reports `ACCEPTED`, `NACKED`, `OUTCOME_UNKNOWN` or `NOT_SENT`;
  a reply only counts if it carries the request's sequence number and opcode.
- Detects a pump reboot from the status stream, re-arms on the same link, proves the command path with a
  read-only log read, and only then allows therapy commands again.
- Logs every BLE event, command, payload and response (NACKs decoded) and exports a session as one text
  file ([Bonding and export](bonding-and-export.md)).

## Project layout

```
app/src/main/kotlin/com/applehat/twiistoff/
  ble/         PumpBleManager (BLE wrapper), BondManager (passkey + bond state), GATT model, MTU policy
  crypto/      HKDF-SHA256 and AES-CCM (RFC 3610)
  protocol/    Frame codec (TwiistChannel), opcode / NACK / status / alarm tables (ProtocolStatus),
               alarm/alert text (PumpMessages), log-record names (EventTypes), payload builders,
               status-push decoders (StatusPushes)
  pump/        PumpLink (session, numbering, commands, reboot detection + re-arm), ReplyRouter,
               TherapyCommand (send-once outcomes), PumpReadiness, PairingFlow + SetupRunner (setup
               stage order shared by UI and REST), therapy settings and the 42-byte record,
               SettingsLogReader, PumpHistoryStore (SQLite), ReplacementData (provisioning blob),
               observe/ (observe-first instrumentation)
  bridge/      Debug-only loopback REST bridge
  export/      One-file session report + share sheet
  ui/          Jetpack Compose: nav/, pages/, safety/, components/
  log/         In-app log buffer
  analytics/   No-op analytics (nothing collected or sent)
app/src/test/  Unit tests (synthetic keys; decrypted telemetry and log records as vectors)
tools/         smoke.sh live smoke test
```
