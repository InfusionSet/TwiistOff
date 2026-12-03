# Status

*As of 2026-12-02. One pump unit, off-body, saline bench.*

**In one paragraph:** everything on the *therapy* surface a simple ("dumb pump") driver needs — bolus,
temp basal, basal, settings, cassette fill and prime, clock, history and alarm recovery — is verified on
the bench, **given a valid key (LTSS)**. What stops anyone else from driving a brand-new pump is that
obtaining that key outside the official app's registration is not solved, and a provisioning blob written
by TwiistOff has never been adopted by the pump.

| Tag | Meaning |
|-----|---------|
| ✅ **Verified** | Exercised live on an off-body saline bench (one pump unit) with the expected result. |
| 🟡 **Partial** | Works, but the full range / all variants / durable effect is not yet mapped. |
| 🧪 **Identified** | Opcode and payload shape known; **not** yet accepted on the bench. |
| ⛔ **TBD** | Not solved. The note says exactly what is missing. |

## Control surface

| Control surface | State | Notes |
|-----------------|-------|-------|
| Scan + connect + reconnect | ✅ Verified | [BLE and session](driver/ble-and-session.md) |
| Bond (6-digit label PIN, LE Secure Connections Passkey Entry) | ✅ Verified | [BLE and session](driver/ble-and-session.md) |
| Negotiate ATT MTU 247 | ✅ Verified | required; without it the pump never streams |
| Arm the AES-CCM session (**key supplied by you**) | ✅ Verified | [BLE and session](driver/ble-and-session.md) |
| **Obtain / provision a key (LTSS) for a pump you own** | ⛔ **TBD** | **Headline gap.** The key is issued when the official app registers the pump; there is no owner-usable way to obtain it otherwise yet. [Pairing and setup §7](using/pairing-and-setup.md#7-registration-external) |
| Reply matching by seq + opcode; therapy commands sent once (no blind resend) | ✅ Verified | [Crypto and transport](driver/crypto-and-transport.md) |
| Pump reboot → automatic same-link re-arm → command path proven before therapy | ✅ Verified | [BLE and session §2.1](driver/ble-and-session.md#21-re-key-reboot-and-re-arm) |
| Decode `pumpStatus` (per-bit pump state, reservoir, battery, self-test, alarms/alerts/notices, basal, temp basal, bolus progress, clock, alarm-reset flag, audio flags) | ✅ Verified (most fields) | [Status fields](driver/status-fields.md) |
| Alarm, alert and notice bits: names, Twiist titles and display ids | ✅ Mapped | every bit mapped; raised live so far: alarms 6 and 8, alerts 0, 3 and 6, notices 1 and 4. [Alarms, alerts and NACKs](driver/alarms-and-nacks.md) |
| Extended-bolus status block, `configurationState` per-bit meaning, closed-loop flag (byte 44) | ⛔ TBD | offsets known, meanings not confirmed |
| Fresh pair → cassette → fill → prime → configure → basal | ✅ Verified | the configure step (20 settings writes) is manual in the app. [Setup and recovery §6.1](driver/setup-and-recovery.md#61-fresh-pair--running) |
| Cassette removal / occlusion recovery **without re-prime** | ✅ Verified | [Setup and recovery §6.2](driver/setup-and-recovery.md#62-alarm-recovery-cassette-removal-and-occlusion) |
| Standard bolus `0x8400` + stop `0x8200` | ✅ Verified | max bolus is enforced by the pump. [Delivery](driver/delivery.md) |
| Temp basal absolute `0x8102` + cancel `0x8104` | ✅ Verified | 0 or 0.10–22.00 U/h, 30–1440 min |
| Temp basal percent `0x8101` | 🟡 Partial | only 50 % and 120 % confirmed |
| Basal start (`0x800F` verify → `0x8100`) + stop `0x8103` + resume | ✅ Verified | |
| Extended / dual bolus | ⛔ TBD | start path not mapped; only the stop opcode is known |
| Cannula fill `0x820A` | 🧪 Identified | Payload known; not yet sent by TwiistOff on the bench |
| Stop cannula fill `0x8202` | 🧪 Identified | never accepted on the bench |
| Settings writes (patterns, delivery limits, insulin model, closed loop, alerts, audio) | ✅ Verified | [Command catalogue](driver/commands.md) |
| `alarmReset 0x0D00` | ✅ Verified | reboots the pump; only while a resettable alarm is active |
| `silenceAlarms 0x0700` | 🧪 Identified | payload = therapy number only; not yet sent that way |
| `setMaxBasalRate` / `setMaxBolus` / quiet mode | 🧪 Identified | |
| Battery change keeping the cassette (`batteryChange 0x8805`) | 🟡 Partial | accepted once; the official flow is known; pump-side effect TBD |
| `setTime 0x800B` | ✅ Verified | |
| Event-log read (therapy log) + decoding of bolus, alarm/alert/notice, audio, snapshot, settings records | ✅ Verified | 143 record types catalogued: 65 with a known meaning, 78 not yet understood (mostly engineering log); plus which command writes which record. [History](driver/history-log-records.md) |
| Event-log read (engineering log) | ⛔ TBD | reachable by a hand-built command only; undecoded |
| Provisioning-blob write | 🟡 Partial | acknowledged (armed and in pairing mode) and reads back in full, but **not adopted** |
| Provisioning end to end (blob adoption, blob-to-pump binding) | ⛔ TBD | open |
| Firmware update | out of scope | not a driver surface |

## Open questions (protocol)

Each item is **TBD** with the one thing that is missing.

- **Obtaining an LTSS.** The whole channel is sealed with keys derived from it; a driver consumes one
  but cannot mint one. *Missing:* an owner-usable way to provision the key for a pump you own.
- **Blob adoption.** A written blob is acknowledged and reads back, but the pump keeps its previous blob,
  and whether the pump binds its credentials to one unit is unknown. *Missing:* what makes the pump
  commit a blob.
- **Extended / dual bolus** start path.
- **Temp basal percent range** (only 50 % and 120 % known good).
- **`silenceAlarms`, max basal/bolus setters, quiet mode** — bench acceptance and effect.
- **What `batteryChange 0x8805` does on the pump** before a battery swap.
- **`e5332025` pushes** — the pump sends sealed frames there while delivering; contents undecoded.
- **`configurationState` per-bit map and closed-loop flag semantics.**
- **78 pump-log record types** with no known meaning yet.
- **The 10-minute alarm silence** — an unhandled cassette-removal alarm stayed silent for exactly
  10 minutes; whether that is fixed is unknown.
- **Impossible-ask behaviour** beyond what is measured (see [Alarms, alerts and NACKs](driver/alarms-and-nacks.md)).
- **Engineering log** contents.
- **Key rotation** across a deliberate re-registration (observed unchanged once).
- **Long-run reliability** (reconnects, advertising windows, multi-day soak).

## Known gaps in the app (not protocol unknowns)

These are understood but not built yet:

- No one-step "configure pump" stage: on a fresh pump the 20 settings writes are sent from the settings
  screens or over REST.
- The re-key notification on `e5332023` is recorded but not yet used as the re-arm trigger (the app
  detects the reboot from the status stream instead).
- No guided "same cassette or new cassette?" choice after an alarm recovery.
- Some setup text still describes the self-check as happening with the cassette off; it actually starts
  when the cassette is attached.
- The loop-off safety check relies on status byte 44, whose meaning is not yet confirmed.
- `silenceAlarms` is not wired to the therapy-number path; the unsupported `0x0E00` acknowledge is still
  sendable; status byte 91 is shown raw rather than as alert / urgent / alarm.
- `cassetteChange 0x8804` is sent with an extra 4-byte value after the therapy number; the pump
  expects the therapy number only.
- Settings editors do not yet apply the pump's accepted bounds and defaults (e.g. reminder hours 48–72).
