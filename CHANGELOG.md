# Changelog

Each entry is one published snapshot of TwiistOff. Newest first.

## Snapshot 6 — 2026-12-03

Release build fix only: the release workflow's last step (recording the version on `main`) no longer fails when
`main` already has it. No app or documentation changes.

## Snapshot 5 — 2026-12-03

Release build fix only: the `.sha256` attached to each release names the APK file itself, so `sha256sum -c` works next
to a download. No app or documentation changes.

## Snapshot 4 — 2026-12-03

Release build fix only: the release workflow installs the Android platform under its current package name. No app or
documentation changes.

## Snapshot 3 — 2026-12-03

Release build fix only: the workflow that attaches `TwiistOff-X.Y.Z.apk` to each release now sets up the Android SDK
itself. No app or documentation changes.

## Snapshot 2 — 2026-12-03

The docs site has moved to <https://applehat.github.io/TwiistOff/> (this repository is now `applehat/TwiistOff`).
Bench hardware only, never a person.

**New in the app:**

- **Reconnects and re-arms by itself at start-up.** If the app has a remembered pump and a stored key, it connects,
  arms and checks readiness on launch. A switch on the Menu page (and `POST /setup/auto-reconnect?enabled=`) turns it
  off, and it turns itself off when the pump no longer matches the stored session, so a fresh pairing isn't fought.
- **Recovery wizards** for the common pump states (cassette change, alarms, a pump that rebooted), started from the
  status banner. Each starts from the pump's actual state and walks the physical steps.
- **Pump settings:** configure all settings in one step, edit a single setting, rewrite all, export and import, and
  verify against the pump (`verifyTherapySettings` must answer `01` before basal is accepted).
- **Blocking rules:** commands the pump would refuse in its current state are greyed out with the reason.
- **Clearer loop warnings:** the on-pump loop can run with no CGM attached, and can set a high basal rate from
  calculator BG and carbs alone. The settings and adjust pages now say so.

**Docs:** the driver pages cover the cassette starting volume (`0x8002` sets the fill volume, accepted while basal runs),
delivery limits (`0x800A` is refused while basal runs), more history-log records, and reconnecting after the app
restarts.

**Known issues:**

- After a pump reboot (for example clearing a "Cassette Not Attached" alarm), the app can re-arm more than once and end
  up with commands going unanswered, while status keeps updating. Resume basal then fails without a reason on screen.
  Workaround: re-arm on the same link (`POST /pump/arm` with your key), then verify. A fix is in progress.
- "Configure pump" and "rewrite all" report one failure on a delivering pump, because the pump refuses the delivery-limits
  write while basal runs. The other settings are written and verify still answers `01`.

**Download:** releases now have a ready-built `TwiistOff-X.Y.Z.apk` attached (debug build, with the REST bridge). See
[build and install](docs/using/build-and-install.md) for the signing-key caveat before installing it over another build.

**Tests:** all 302 unit tests pass.

## Snapshot 1 — 2026-12-03

The first public release of TwiistOff: a proof-of-concept Android driver and bench-testing app for the
Sequel Twiist pump, plus protocol documentation learned from one pump on an off-body saline bench.
Bench hardware only, never a person.

**Docs site:** <https://applehat.github.io/TwiistOff/>. *Using TwiistOff* covers build, install,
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
[status page](https://applehat.github.io/TwiistOff/status/).

Unit tests run on synthetic key material; decrypted pump telemetry and log records are used as test
vectors. No pump keys, serial numbers or captures are included. Build and all 210 unit tests pass
on this snapshot.
