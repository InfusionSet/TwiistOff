# Setup and recovery

> **Bench hardware only.** Everything here can start or change insulin delivery. Use it only with
> pump hardware that is not connected to any living subject. See [bench testing](../using/bench-testing.md).

## 6. Therapy settings and the delivery gate

The condition for delivery is the pump's **configuration state**, not an in-session 0x800F
(measured live with temporary basal 0x8102 / 0x8101 and startBasal 0x8100). In a fresh
sealed session on a configured pump (`configurationState = 0x1FFF`) a temp basal and a
stop/resume of basal were accepted **before** any `verifyTherapySettings` was sent in that session.
A battery-reset pump (`configurationState = 0x0000`) refuses delivery commands with NACK `0x13ED`
`NackBadSequence`; replaying the therapy settings (0x8700/0x8009/0x8019/0x801B/0x801D/0x800D/0x800A/
0x800C/0x8310) drives 0x0000 → 0x1FFF, after which delivery works. 0x800F
still answers `00`/`01` and is a useful read-only *settings-match confirmation*, but do not retry a
refused delivery command on 0x800F alone: read `pumpStatus` bytes 86-89 first.

The 0x800F payload is a fixed **42-byte record** (no therapy-number prefix — this is a Simple command):

```
u16 basalPatternCrc16 | u16 carbRatioCrc16 | u16 isfCrc16 | u16 lowTargetCrc16 | u16 highTargetCrc16
| u16 maxBasalRate_UE2 | u16 maxBolus_UE2 | u16 lowInsulinAlert_UE2
| u16 glucoseSafetyLimit | u16 preMealLow | u16 preMealHigh | u16 workoutLow | u16 workoutHigh
| u8 insulinModel | u8 oneButtonBolus | u8 walkawayTimeout | u8 unused
| u8 pumpQuietMode | u8 cgmSignalLossEnabled | u8 lowAlertEnabled | u8 highAlertEnabled
| u16 lowAlertSetting | u16 highAlertSetting | u16 displayLower | u16 displayUpper
```

`startBasal` (0x8100) is a **Therapy** command carrying the same 42 bytes after its therapy
number: `therapyNumber(2) || 42-byte record` = 44 bytes.

### Pattern blocks

All four patterns (basal, insulin sensitivity, carb ratio, glucose targets) share the shape:

```
therapyNumber(2) || 48 × u16 LE || crc16(values)(2)
```

where `crc16` is **CRC-16/MCRF4XX** over the 96 value bytes, little-endian on the wire.
Glucose targets are two 48-value blocks (low + high) with two trailers.
Basal index for a clock time: `hour × 2 + (minute ≥ 30)`; value = U/h × 100.

### Set-change sequence (verified)

```
stopBasal → cassetteChange → resetPrime → setStartingCassetteVolume
→ startPrime → stopPrime → primeComplete
→ (settings writes as needed)
→ verifyTherapySettings → startBasal
→ (optional) startCannulaFill
```

- Volume and prime commands do **not** require cassette-change mode: on a fresh pump with a
  self-tested cassette (`0x0029`, not in cassette-change mode) `resetPrime`, fill and prime are all
  accepted. In cassette-change mode (`0x0400`) **before a reboot** a fill is refused `0x13ED`; after a
  reboot (battery change) the same sequence is accepted. Cassette-change mode is entered by
  `cassetteChange 0x8804` or by the pump itself when a cassette is removed, and is cleared only by a
  reboot.
- The pump has **no fill sensor**: it counts delivered volume against a volume you declare
  (`setStartingCassetteVolume` 0x8003; 300 U = wire `0x7530` = 30000 in 0.01 U units).
  Byte order matters — a swapped `0x3075` tells the pump ~124 U.
- Cannula fill is optional and user-chosen; `startBasal` after a matching verify is what ends
  the cassette-change state.
- A lingering **alert** can block commands without looking like the cause; clear it first
  (`clearPumpAlert` 0x0400). An **alarm** is different: it is not cleared by `clearPumpAlert`, and
  recovery goes through a reboot (§6.2).
- **No command starts the self-test.** Attaching a cassette (outside cassette-change mode) starts it
  within one status push: `pumpState 0x0001 → 0x0009`, byte 15 ramps to 100 % in ~11 s → `0x0029`.
- The cassette barcode, if any, is app-side only — the pump never sees it.

TwiistOff's Set Up page and Settings screens walk this sequence. Pattern editors and the verification
record live in `pump/TherapySettings.kt`.

### 6.1 Fresh pair → running

✅ *Verified on the bench 2026-12-02.* The whole path, walked on saline from a fresh-paired pump with no cassette and `configurationState 0`:

```
(no command)  attach cassette            pumpState 0x0001 -> 0x0009 (self-test) -> 0x0029, ~11 s
0x8903 resetPrime                token    -> 0x8983
0x8003 setStartingCassetteVolume token + 30 75 (300 U) -> reservoir reads 290.00 U
0x8900 startCassettePrime        token    priming 2; ~1.76 U per ~5 s push
0x8901 stopPrime                 token    priming 3 (pump flags minimum volume met)
0x8902 primeComplete             token    pumpState 0x0029 -> 0x0039 (+ prime done)
0x800F verifyTherapySettings     42 B     -> 00 (unconfigured)
20 settings writes, each token-prefixed and answered consumed || next:
  0x8000 0x8004 0x8007 0x8008 0x8016 0x8011 0x8012 0x8013 0x8014 0x8017
  0x801F 0x8700 0x8009 0x8019 0x801B 0x801D 0x800D 0x800A 0x800C 0x8310
                                          configurationState 0 -> 0x1F31 -> 0x1F7F -> 0x1FFF;
                                          pumpState 0x0039 -> 0x007B
0x800F verifyTherapySettings              -> 01
0x8100 startBasal                token + 42 B  -> accepted; pumpIdle alert clears; basal 2.00 U/h
```

- `primeComplete` sets prime-done, and also therapy-ready if the pump is already configured; on an
  unconfigured pump therapy-ready arrives with the last settings write instead.
- **TwiistOff today:** the fill / prime / verify / basal steps are `/setup/*` routes and Set Up page
  actions. The 20 configure writes are **not** a wizard step yet: on a fresh pump they are sent from the
  settings screens or as individual token commands over REST.

### 6.2 Alarm recovery: cassette removal and occlusion

✅ *Verified on the bench 2026-12-02.*

| Situation | What the pump does |
|---|---|
| Cassette removed **while delivering** | `0x007B → 0x0433` (enters cassette-change mode itself), alarm `baseDetached`, basal stopped, byte 90 = 1. Silent for 10 min, then it sounds (byte 91 → 4) |
| Cassette removed with basal **stopped** | `0x0433`, **no** alarm |
| Cassette reattached, no reboot | `0x043B`, alarm stays, **no** self-test; `startBasal` → `0x13F7` fail-safe; a fill → `0x13ED` |
| Occlusion (bolus into a blocked line) | after ~50 s: alarm `occlusion` + alert `bolusStopped`, basal and bolus stopped, cassette-change mode, byte 90 = 1 — the same state as a removal |
| `alarmReset 0x0D00` + therapy number, byte 90 = 1 | accepted; **pump reboots**: alarm cleared, `resetCount` +1, status `seq` → 1; configuration, reservoir record, cassette age and prime-done kept; the attached cassette self-tests by itself (~10 s) → `0x007B` |
| `alarmReset` with no alarm (byte 90 = 0) | `0x13ED`, no reboot, delivery unaffected |
| Battery change | always a reboot (the battery sits under the cassette); configuration, reservoir, cassette age, clock kept; change mode cleared |

**Recovery on the same cassette needs no fill and no prime:** `alarmReset` (or a battery change) →
reboot + self-test → re-arm on the same link (§2.1) → `verifyTherapySettings` `01` → `startBasal`.
Verified twice after a removal and once after an occlusion (delivery confirmed by the reservoir
counting down). **New cassette:** `resetPrime` → fill → prime → `primeComplete` → verify → `startBasal`.
So "the cassette was removed" is an **offer point** (same cassette → resume; new cassette or infusion
set → full new-cartridge setup), not "prime required".

**Official battery-change flow (from the app; keeps the cassette):** `[stopBasal]` → `batteryChange
0x8805` (therapy number only) **before** the battery comes out → reboot, reconnect, self-test →
`[adjustStartingCassetteVolume 0x8002` only if the user edits the volume`]` → verify → `startBasal`. No
prime. What `0x8805` itself does on the pump is ⛔ **TBD** (accepted once on the bench; it reset the
self-test).

**TwiistOff today:** `alarmReset` (gated on byte 90), automatic re-arm and readiness (can deliver vs is
delivering) are implemented; there is no guided same-vs-new cassette choice yet — after the reboot the
operator verifies and starts basal from the Adjust / Set Up pages or over REST.
