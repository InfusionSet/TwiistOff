# TwiistOff documentation

TwiistOff is a proof-of-concept driver and bench-testing app for the Sequel Twiist insulin pump. These
docs cover three things: **using the app** on a bench, **what a driver needs** from the pump (the protocol
reference), and where the **real looping drivers** for AndroidAPS, Loop and Trio stand.
Everything here was learned from one pump unit on an off-body saline bench.

> **⚠️ Bench hardware only.** Never connect TwiistOff to a pump that is attached to a person. Saline or
> water only. TwiistOff is not a medical device. Read the full safety and legal disclaimer in the
> [repository README](https://github.com/InfusionSet/TwiistOff#readme) first.

**Where things stand:** see the [status page](status.md) — what is verified, what is partial, and every
known unknown (**TBD**).

## Using TwiistOff

| Page | What it covers |
|------|----------------|
| [Build and install](using/build-and-install.md) | Requirements, building the APK, installing, running the unit tests, the REST bridge port |
| [App tour](using/app-tour.md) | The screens, what each one does, and the project layout |
| [Pairing and setup](using/pairing-and-setup.md) | Pairing mode, bonding, arming with your key, cassette fill/prime/basal, re-pairing, registration |
| [Bonding and export](using/bonding-and-export.md) | Bond mechanics and the one-file session export |
| [Bench testing](using/bench-testing.md) | Hard rules, a test matrix, a delivery safety checklist, how to report results |
| [Self-diagnosis](using/self-diagnosis.md) | An ordered pass/fail walk of the whole control path |
| [REST API](using/rest-api.md) | Every route of the debug bridge with examples, error shapes and danger classes |
| [Troubleshooting](using/troubleshooting.md) | Symptoms and fixes |

## What a driver needs (protocol reference)

| Page | What it covers |
|------|----------------|
| [What a driver needs](driver/index.md) | What any looping driver needs from the pump, layer by layer, and what it must hold first |
| [BLE and session](driver/ble-and-session.md) | Advertising, GATT surface, bonding, arming, re-key / reboot / re-arm |
| [Crypto and transport](driver/crypto-and-transport.md) | Key derivation, AES-CCM sealing, frame layout, numbering, therapy numbers, reply matching, NACKs |
| [Status fields](driver/status-fields.md) | `pumpStatus`, `loopStatus`, `cgmStatus` byte maps and the per-bit pump state |
| [Alarms, alerts and NACKs](driver/alarms-and-nacks.md) | Alarm / alert bits, display ids, NACK codes and what to do with each |
| [Setup and recovery](driver/setup-and-recovery.md) | Settings, the delivery gate, the cassette sequence, fresh pair → running, alarm recovery |
| [Delivery](driver/delivery.md) | Basal, temp basal, bolus, cannula fill — payloads, limits, measured behaviour |
| [History and log records](driver/history-log-records.md) | Reading the pump log and decoding its records |
| [Command catalogue](driver/commands.md) | Every opcode with its family and verification state |
| [State model](driver/state-model.md) | How TwiistOff models the pump: readiness, command path, gating |

## Real looping drivers

None is ready to loop; each is built to run on a bench with your own pump's key. The missing piece for everyone else is a way
to get a pump's key (provisioning), not the drivers.

| Page | What it covers |
|------|----------------|
| [Overview](drivers/index.md) | The drivers, where their code is, and what stands in the way |
| [AndroidAPS](drivers/androidaps.md) | The AndroidAPS driver: state, what works, what is stubbed, building it |
| [Loop](drivers/loop.md) | The Loop driver: the iOS pump kit TwiistKit |
| [Trio](drivers/trio.md) | Trio support through TwiistKit, after its first pass |

## Conventions

- **✅ Verified** — exercised live on an off-body saline bench (one pump unit) with the expected result.
  **🟡 Partial** — works, but the full range or effect is not mapped. **🧪 Identified** — opcode and shape
  known, not yet accepted on the bench. **⛔ TBD** — not solved; the
  note says what is missing.
- Multi-byte values are little-endian unless stated. **UE2** = hundredths of a unit (0.01 U, or
  0.01 U/h for rates). Pump time is seconds since **2008-01-01 UTC**.
- Field and enum names are working names; this is not manufacturer documentation.
