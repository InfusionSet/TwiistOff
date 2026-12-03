# Pairing, re-pairing and the full new-cartridge setup

**Bench hardware only. Never connect TwiistOff to a pump that is attached to a person.**
Saline/water only for any delivery test. This is an unofficial research app, not a medical device.

This is the complete procedure for getting a Twiist pump from "nothing" to a **working, basal-running
TwiistOff session**, including the part that happens outside TwiistOff (registration) and the parts
that are still unknown.

Related: [Bonding and export](bonding-and-export.md) · [Bench testing](bench-testing.md) ·
[REST API](rest-api.md) · [How to write a driver](../driver/index.md).

---

## 1. What TwiistOff can and cannot do

| Stage | TwiistOff | Evidence / note |
|---|---|---|
| Enter pairing mode | 👤 **you do it physically** | Cassette off + battery reset (power cycle); see §2. A button hold only opens a later advertising window. |
| Scan + connect | ✅ | Pump appears in the scan (often tens of seconds after the scan starts); serial-shaped name / company ID `0x026B`. |
| Bond (label PIN) | ✅ | LE Secure Connections Passkey Entry; ~7-8 s OS-level pairing. Verified live from the bridge 2026-11-27. |
| **Registration (LTSS + replacement blob)** | ❌ **external** | Done by the vendor's app and service, which issue the pump a signed credential blob and its key (LTSS). TwiistOff has no network path and must not be given cloud credentials. The stage is shown as an external BLOCKED step with the reason. |
| Import the resulting blob + LTSS | ✅ | Blob saved in app prefs, LTSS in prefs; `POST /setup/blob?confirm=true`, `POST /setup/arm`; see §4. |
| Arm the encrypted session | ✅ | MTU 247, `e5332024` salt + `e5332023` start sequence, arm byte, sealed `pumpStatus` handshake. |
| Pump self-check | 👀 observed | Pump-driven, **started by attaching a cassette** (no command): `pumpStatus` byte 15 ramps to 100 % in ~11 s, `pumpState` `0x0009` while running / `0x0029` complete on an unconfigured pump. There is **no separate self-test notify protocol**: byte 15 is the whole signal (§3). |
| Declare fill (new cartridge) | ✅ verified | `resetPrime` 0x8903 then `setStartingCassetteVolume` 0x8003; 300 U = wire `30 75` (reads back as 290.00 U); optional `0x8002` adjust. **Bench-verified from TwiistOff 2026-12-02** (`POST /setup/fill`). |
| Prime / stop prime / prime complete | ✅ verified | 0x8900 → 0x8901 → 0x8902; `primingStatus` 2 → 3 → idle, `pumpState` 0x0029 → 0x0039. **Bench-verified from TwiistOff 2026-12-02** (~1.76 U per 5 s push). |
| Configure a fresh pump (20 settings writes) | ⚠️ manual | A fresh pump answers verify `00` until its settings are written (`configurationState 0 → 0x1FFF`). The 20 writes were bench-verified 2026-12-02 but are **not a wizard step**: send them from Settings or over REST ([Setup and recovery §6.1](../driver/setup-and-recovery.md#61-fresh-pair--running)). |
| Verify settings + start basal | ✅ verified | `0x800F` answers `01` on a configured pump, then `0x8100` with the 42-byte record; basal running confirmed by the reservoir counting down (2026-12-02). TwiistOff does **not** auto-push settings when verify answers `00`. |
| Recover after a cassette removal / occlusion | ✅ verified | `alarmReset` → reboot → automatic re-arm → verify → `startBasal`, **no fill, no prime** on the same cassette ([Setup and recovery §6.2](../driver/setup-and-recovery.md#62-alarm-recovery-cassette-removal-and-occlusion)). |
| Optional cannula fill / stop | 🧪 commands built, not bench-tested | `0x820A` (0.70 U = `46 00 00`) and stop `0x8202` (**not bench-verified**). |
| Registration / obtaining the LTSS | ❌ | External; see §7. |
| A blob written by TwiistOff being adopted | ❌ | Open (adoption, pump binding); see §9. |

Everything above is shown live on the **Connect** and **Set Up** pages, which follow the passive
`pumpStatus` stream and are **peer drivers** of the same stages as the REST bridge — tap on the phone
or script it over HTTP and the other side sees the same state. Ordering is enforced by the state
machine (`pump/PairingFlow.kt`), not by the driver.

---

## 2. Physical pairing mode (what actually happens)

Entering pairing mode has four visible signs:

1. **The pump power-cycles.** The battery reading jumps (a fresh or reinserted cell) and the pump's
   clock comes back unset.
2. **The pump appears late in the scan** — often tens of seconds after the scan starts, because it
   does not advertise until it has rebooted.
3. **The cassette is off**, and the pump reports it (`Cassette removed in unexpected state`) as the
   self-test starts.
4. **The pump drops its old bond.** On the next connect the phone reports that the peer removed its
   pairing information.

So: **remove the cassette, then remove/reinsert the battery**. The pump boots into its
pairing/onboarding state, self-tests, and only then advertises. A plain button hold is how you open a
later advertising window on an already-paired pump (after a link drop), not how the full setup starts.

**Materials / physical steps:**

- Pump with a charged battery (a fresh cell makes the power-cycle signature obvious).
- **Cassette OFF** for the whole pairing/self-check phase.
- The **pump label** with its serial and 6-digit PIN (the label barcode encodes them as `21` + serial +
  `24` + PIN). No command carries the barcode to the pump; TwiistOff cannot scan it, so type the
  serial/PIN from the label by hand.
- For the cartridge phase: a new cassette + saline, an infusion set (or skip cannula fill on the
  bench), and the cassette's GS1 label (app-side only, never sent to the pump).
- To re-pair, remember: a pump-side pairing reset erases the old bond for every phone, including the
  official app's. TwiistOff can only remove its own Android bond ("Forget bond"). Re-pairing with the
  official app later typically uses up a cassette — plan it with a cassette change.

The pump advertises in windows, so start the scan promptly after the reset and keep the link alive
once connected.

---

## 3. The two phases of a first pairing

A first/forced pairing is **two phases**, not one:

**Phase A — pair, bond, register:**

```
physical battery/cassette reset (cassette off)
  -> scan (pump appears late) -> connect
  -> GATT discovery (DFU FE59 + app service E5331FE0), CCCDs
  -> bond: OS-level LE SC passkey entry with the label PIN (~7-8 s)
  -> registration (external): the pump receives a signed credential blob, and the phone holds the
     matching key (LTSS)
  -> session up: read the session salt (e5332024) + starting sequence (e5332023), arm, sealed pumpStatus
  -> self-check: pumpStatus byte 15 10 -> 100 %, pumpState 0x0009 while running
```

The blob is stored on the pump and can be read back over `e5332027` (243/243/123-byte packets plus a
packet-255 status byte) before any session key exists, on the bonded but unarmed link.

**Phase B — new-cartridge setup:**

```
attach new cassette, choose 300 U
  -> resetPrime 0x8903 -> setStartingCassetteVolume 0x8003 (wire 30 75)
     confirmation: reservoir jump (e.g. 240.78 -> 290.00 U), cassetteAge 0, insulinRemaining 96 %
  -> startCassettePrime 0x8900  (primingStatus 2; primeVolume ramps ~0.88 U/status)
  -> user stops -> stopPrime 0x8901 (primingStatus 3) -> primeComplete 0x8902
     (pumpState 0x0029 -> 0x0039)
  -> verifyTherapySettings 0x800F -> 00 on a fresh pump
     -> write the whole therapy config
        (0x8700, 0x8009, 0x8019, 0x801B, 0x801D, 0x800D, 0x800A, 0x800C, 0x8310;
         configurationState climbs 0x1F00 -> 0x1FFF)
  -> verify again -> 01 -> startBasal 0x8100 with the 42-byte record
     (pumpState -> 0x007B)
  -> optional cannula fill 0x820A (setCassetteChangeReminder 0x8017 first)
```

**What TwiistOff does with this:** phase A's local parts (scan/connect/bond, LTSS import, arm) are
implemented; registration is external and shown as such. Phase B's command sequence is implemented
(confirm-gated) and was walked end to end on the bench on 2026-12-02; the settings-push half of the
verify step is not automated. The self-check is **passive**: TwiistOff shows byte 15 from
`pumpStatus`, and the self-test itself starts when the cassette is attached.

---

## 4. Getting your blob and LTSS into the app

TwiistOff cannot create these values (phase A registration is external). They are **per-pump material
from your own pump's registration**. They are deliberately **not** in this repo, never committed, and
no route returns them once imported. Do not post them publicly.

Import on the phone (Connect page / Advanced) or from a computer through the debug bridge — both persist
locally in prefs and survive restarts:

```bash
adb forward tcp:8090 tcp:8090

# 1. Replacement blob (608-610 bytes hex). Preview first, then save IN THE APP (no pump write):
curl -s -X POST "http://127.0.0.1:8090/setup/blob?blob=$(cat replacement_blob.hex)"
# -> {"ok":true,"stage":"preview","stored":false,"requires":"confirm=true","blob":{...}}
curl -s -X POST "http://127.0.0.1:8090/setup/blob?blob=$(cat replacement_blob.hex)&confirm=true"
# -> {"ok":true,"stage":"stored","stored":true,"blob":{...},"snapshot":{...}}

# 2. LTSS (16 or 32 bytes hex; stored and used to arm):
curl -s -X POST --data "$LTSS" "http://127.0.0.1:8090/setup/arm"
# -> 200 {"ok":true,"action":"arm","result":"armed (startSeq=...)", "snapshot":{...}}
#    or 409 {"ok":false,"error":"blocked at BOND: ...", "snapshot":{...}} until connected+bonded

# 3. Check what the app holds (metadata only; never returns the blob or the LTSS):
curl -s http://127.0.0.1:8090/setup
```

In the app: the **Arm (LTSS)** block on the Connect page takes the LTSS, and Advanced → **Provisioning
blob** reviews a replacement blob and writes it under a two-step confirm (`POST /setup/blob` is the
import-and-persist route). Saving the blob touches nothing on the pump. Without these values,
TwiistOff cannot arm a session with the pump (see §7).

---

## 5. Setup in the app, step by step (what a user experiences)

The **Connect** page is one vertical list of gated blocks (Scan → Connect → Bond → MTU 247 →
Registration → Arm → Ready); the **Set Up** page (Menu → Set Up) carries the new-cartridge steps.
`GET /setup` reports `wizardStep` / `wizardStepCount` on a 10-stage numbering: 1 pairing mode + connect,
2 bond, 3 check registration, 4 arm, 5 self-check, 6 declare fill, 7 prime, 8 start basal, 9 cannula fill
(optional), 10 ready. Each
control calls the same `SetupRunner` method as its REST endpoint, so a later action is disabled on screen
and refused by REST with `409 blocked at <STAGE>: <reason>` until the earlier stage is done.

| Stage | You do physically | Where in the app | REST equivalent | Succeeds when |
|---|---|---|---|---|
| Pairing mode + connect | Remove the cassette, remove/reinsert the battery (pump power-cycles), then pick the pump | Connect → **Scan**, **Connect** blocks | `POST /setup/scan`, `POST /setup/connect?address=` | Link `CONNECTED` |
| Bond | Enter the 6-digit label PIN in the dialog | Connect → **Bond (label PIN)** | `POST /setup/bond?pin=NNNNNN` | bond state `BONDED` |
| MTU | — | Connect → **MTU 247** (already 247 on a bonded reconnect: nothing to do) | `POST /mtu?value=247` | MTU 247 |
| Check registration | Nothing (or register the pump with the official app if it is fresh) | Connect → **Registration**: Detect (read-only), Read blob back, or **Skip — already registered** | `POST /setup/registration?detect=true`, `POST /setup/registration?ack=true&registered=true/false`, `POST /setup/blob?...&confirm=true`, `POST /setup/write-blob?confirm=true` | Detected via `e5332027` packet-255 status (`0x00` registered / `0x09`,`0x0A` fresh); advances only after your explicit choice — never silently skipped |
| Arm | Paste your LTSS (from the pump's own registration) | Connect → **Arm (LTSS)** → Arm channel | `POST /setup/arm` (body LTSS, or empty = stored LTSS) | `armed:true`; a sealed `pumpStatus` arrives |
| Self-check | **Attach the cassette**; hands away, wait | Monitor / the status banner (pumpStatus byte 15) | `POST /setup/selfcheck` (passive) | byte 15 = 100 %; `pumpState` `0x0029` (unconfigured) or `0x002B` (configured) |
| Declare fill | Cassette attached and filled with saline | Set Up → **Declare fill 300 U** | `POST /setup/fill?units=300` (sends resetPrime 0x8903 then 0x8003) | reservoir reads ~290.00 U, cassette age 0 |
| Prime | Have tubing ready; keep Stop Prime reachable | Set Up → **Start Prime** → **Stop Prime** → **Prime complete** (only once drops formed) | `POST /setup/prime`, `POST /setup/stop-prime`, `POST /setup/prime-complete` | primingStatus 2 → 3 → idle; prime-done bit set |
| Configure (fresh pump only) | — | Settings editors + **Check pump vs app** (no single "configure" action yet) | individual `POST /pump/command-token` writes | verify answers `01`; `configurationState 0x1FFF` |
| Start basal | — | Set Up → **Start Basal (verify first)** | `POST /setup/basal[?rate=]` | verify 0x800F = 01 then 0x8100 accepted; basal > 0; `pumpState` 0x007B |
| Fill Cannula (optional) | Attach an infusion set if used | Menu → Pump Menu → **Fill Cannula 0.70 U** | `POST /setup/cannula-fill?units=0.7`, `/setup/stop-cannula-fill` | handled or skipped (never blocks) |
| Ready | Disconnect; never leave armed | Connect → **Ready** block / Disconnect | `POST /disconnect` | `DISCONNECTED`; `GET /setup` `complete:true` |

> **Known mismatch:** the bench shows the self-test is started by **attaching the cassette**
> (no command). Some in-app/stage text still describes the self-check as happening with the cassette off
> after the power cycle; follow the table above.

A wrong LTSS never leaves a session armed: the pump's frames simply do not decrypt and arm reports
failure. Prime/basal/fill move the pump — the stop controls are never gated, and pulling the battery
always stops delivery.

---

## 6. Drive the whole flow over REST (copy-paste script)

The UI is a **peer driver**, not a wrapper: both call the same `SetupRunner` methods (source `ui`
vs `rest`) and the same `PairingFlow` ordering. Each `POST /setup/*` returns the new snapshot
(`{"ok", "action", "result"|"error", "snapshot"}`); out-of-order actions return **HTTP 409** with a
`blocked at <STAGE>: <reason>` error, so a script can chain and inspect instead of guessing.
`snapshot.driver` shows the last action and whether `ui` or `rest` ran it.

```bash
BASE=http://127.0.0.1:8090
JS() { curl -s "$1"; }
PJ() { curl -s -X POST "$1"; }
gate() { JS "$BASE/setup" | tr ',' '\n' | grep -A4 "\"$1\":{"; }

# 0. the snapshot: stage, progress, per-action gates, live pump fields, last driver
JS $BASE/setup

# 1. scan + connect (pump was just battery-reset with the cassette off)
PJ $BASE/setup/scan
sleep 20
JS $BASE/setup                      # devices[] lists candidates; takes tens of seconds to appear
PJ "$BASE/setup/connect?address=AA:BB:CC:DD:EE:FF"

# 2. bond with the label PIN (the passkey dialog may also appear on the phone)
PJ "$BASE/setup/bond?pin=NNNNNN"
sleep 10; JS $BASE/bond             # bondState 12 = bonded

# 3. registration PAUSES (never silently skipped): detect the pump's stored-blob state, then
#    record the operator's choice. 0x00 = already registered (normal), 0x09/0x0A = fresh pump.
PJ "$BASE/setup/registration?detect=true"
PJ "$BASE/setup/registration?ack=true&registered=true"   # "already registered - skip"
#    For a fresh pump: register it with the official app first, then ack with registered=false.
#    If you hold the pump's LTSS/blob, import them (blob is stored locally; no pump write):
PJ "$BASE/setup/blob?blob=$(cat replacement_blob.hex)&confirm=true"
PJ --data "$LTSS" "$BASE/setup/arm"   # (POST body = LTSS hex)

# 4. attach the cassette now: that starts the pump's self-test (no command).
#    self-check observes it (passive; waits up to 15 s for byte 15 == 100 %)
PJ $BASE/setup/selfcheck

# 5. new-cartridge setup (cassette attached and self-tested)
#    (fresh pump only: write the therapy settings first, or /setup/basal stops at verify 00)
PJ "$BASE/setup/fill?units=300"
PJ $BASE/setup/prime
PJ $BASE/setup/stop-prime
PJ $BASE/setup/prime-complete      # only after the operator confirms drops formed at the cannula
PJ $BASE/setup/basal            # optional: &rate=2.0 validates against the app's stored pattern
PJ "$BASE/setup/cannula-fill?units=0.7"   # optional
PJ $BASE/setup/stop-cannula-fill          # safety path, always allowed when armed

# 6. release
PJ $BASE/disconnect
```

Notes: the wizard is a **peer driver**, not a wrapper — it calls the same `SetupRunner` methods and
the snapshot's `driver` line records which side (`ui`/`rest`) ran the last action, so you can drive
half from a script and half from the phone. `GET /setup` never returns the blob or LTSS (metadata
only) and now includes `wizardStep`, `registration {detectedState, acknowledged}`,
`therapyVerifyMismatch`, and `pump.primeVolumeUe2`. Stop actions (`/setup/stop-cannula-fill`) are
never ordering-gated on an armed session — one tap, like the delivery STOP buttons.
`POST /setup/write-blob` needs `confirm=true` and an armed session. `POST /setup/basal` records
`therapyVerifyMismatch` and returns an explicit Settings-detour error when `0x800F` answers `00`;
write/confirm the therapy settings in Settings and retry (a one-step config push is not automated here).

---

## 7. Registration (external)

Registration happens outside TwiistOff: the vendor's app and service issue the pump a **signed
credential blob** (stored on the pump) and its **key (LTSS)**, which the phone uses to arm the encrypted
session. A pump that has never been registered has no stored blob.

TwiistOff makes no network calls and has no cloud credentials, so registration is impossible here and
the wizard pauses instead of guessing. What it *does*:

- **Detect the pump's state** read-only: enable the `e5332027` notify CCCD and read the stored-blob
  framing; the packet-255 status byte is `0x00` when a stored blob exists (already registered) and
  `0x09`/`0x0A` (no data) on a fresh pump. The wizard shows the result and asks you to choose:
  **"Already registered — skip"** (default for a registered pump) or **"Register with the official app,
  then continue"**. It is never silently skipped.
- Accept the LTSS (`POST /setup/arm`, stored locally) and the blob (`POST /setup/blob?confirm=true`,
  stored locally), so you can carry on from the BLE side.
- Read the stored blob back, and write a blob to the pump (`POST /setup/write-blob` on an armed
  session; `POST /pump/replacement?unarmed=true` in pairing mode, MTU 247, fresh bond). On the bench
  the pump acknowledged both kinds of write with `FF00`, but a readback afterwards still showed the
  previously stored blob: the write is transferred, **not adopted** (§9).
- **Readback rule:** treat a write as *transferred* only when the packet-255 `transferResult` is
  `FF00` (non-zero = failure), and as *adopted* only when a later readback (trigger write + notify,
  MTU 247) returns the new blob — which has not happened for any blob TwiistOff wrote.

If your pump has never been registered, you cannot finish phase A in TwiistOff. Register it with the
official app, then import the LTSS/blob here.

---

## 8. Re-pairing the same pump (LTSS already known)

Same stages as §5, without the registration work if the pump is already registered: physical
battery/cassette reset → scan/connect → bond with the label PIN → import/keep LTSS → arm → self-check
→ fill → prime → stop+complete → verify/start basal. The LTSS is remembered on the phone.

On 2026-11-30 the same key still armed the pump after the pump was registered again; **no LTSS
rotation was observed** — that is an observation, not proof the key never rotates.

---

## 9. Open questions: blob adoption and pump binding

| Question | Status | Note |
|---|---|---|
| What makes the pump adopt a written blob? | OPEN | Writes on an armed session (2026-11-30) and in pairing mode (2026-12-01) were both acknowledged `FF00`, but a readback afterwards still showed the previously stored blob (write ≠ adoption). |
| Does the pump bind its credentials (blob + LTSS) to one unit? | OPEN | Unknown. |

---

## 10. Troubleshooting

Moved to [Troubleshooting](troubleshooting.md).

---

## 11. What TwiistOff does not do

- **Registration** (LTSS + replacement blob) for a first/forced pairing: §7. Always external.
- **Automated therapy-config push** before basal when `0x800F` answers `00` (the
  0x8700/0x8009/0x8019/0x801B/0x801D/0x800D/0x800A/0x800C/0x8310 block). TwiistOff exposes the writes
  individually in Settings and confirms/verifies separately; a one-tap version is not implemented.
- **Blob adoption** — open (§9).

---

## 12. Evidence trail

- Physical pairing mode (§2): observed on the bench pump.
- Live bench writes: a 609-byte blob written on an armed session (2026-11-30) and a pairing-mode
  (unarmed) write (2026-12-01), off-body saline bench; both acked `FF00`, neither adopted.
- Fresh pair → running and cassette/occlusion recovery: walked on the saline bench on 2026-12-02
  over the `/setup/*` and `/pump/*` routes ([Setup and recovery §6.1–6.2](../driver/setup-and-recovery.md#61-fresh-pair--running)).
- Pump binding: open (§9).
- TwiistOff implementation: `pump/PairingFlow.kt` (stage list + ordering gates), `pump/SetupRunner.kt`
  (shared executor for UI and bridge), `ui/SetupScreen.kt` (live screen), `bridge/RestBridge.kt`
  (`GET /setup`, `POST /setup/*`), `pump/PumpLink.kt` (arm/status), `pump/ReplacementData.kt`.
