# Changelog

Each entry is one published snapshot of TwiistOff. Newest first.

## Snapshot 1 — 2026-12-03

The first public release of TwiistOff: a proof-of-concept Android driver and bench-testing app for the
Sequel Twiist pump, plus protocol documentation learned from one pump on an off-body saline bench.
Bench hardware only, never a person.

**Docs site:** <https://applehat.github.io/TwiistOff-public/>. *Using TwiistOff* covers build, install,
pairing and setup, bench testing, self-diagnosis, the REST API and troubleshooting; *Writing a driver*
covers BLE and session, crypto and transport, status fields, alarms and NACKs, setup and recovery,
delivery, log records, the command catalogue and the state model. The same pages are readable on
GitHub under [`docs/`](docs/index.md).

**What works on the bench (with a key you already have for your pump):**

- Pairing, bonding with the label PIN, and arming the encrypted session.
- A full fresh-pump walk: attach cassette → fill → prime → configure → basal (the configure step is still
  done by hand).
- Bolus and stop, absolute temp basal and cancel, basal start / stop / resume, pump clock, settings
  writes.
- Recovery after a pulled cassette or an occlusion **without re-priming**: alarm reset → pump reboot →
  automatic re-arm → verify → resume.
- Commands are sent once and replies are matched by sequence number; a lost reply is reported as
  "outcome unknown" instead of being resent.
- Live status decoding (per-bit pump state, alarms, alerts, readiness) and the pump's own event log
  (boluses with delivered amounts, alarm/alert ids, settings and audio records). All 143 log record
  types seen on a pump are catalogued: 65 with a known meaning, 78 not yet understood.
- Every alarm, alert and notice is shown with its Twiist code and title, for example
  `106-9411 Cassette Not Attached`; buttons and setup steps use the standard Twiist names.

**Not solved:** obtaining a pump's key (LTSS) other than by registering the pump with the official app;
getting the pump to adopt a newly written provisioning blob; extended bolus; cannula fill and a handful
of other commands whose shape is known but not yet tested. See the
[status page](https://applehat.github.io/TwiistOff-public/status/).

Unit tests run on synthetic key material; decrypted pump telemetry and log records are used as test
vectors. No pump keys, serial numbers or captures are included. Build and all 210 unit tests pass
on this snapshot.
