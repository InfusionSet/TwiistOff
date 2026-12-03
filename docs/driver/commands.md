# Command catalogue

> **Bench hardware only.** Everything here can start or change insulin delivery. Use it only with
> pump hardware that is not connected to any living subject. See [bench testing](../using/bench-testing.md).

## 9. Command catalogue

Requests are `opcode` + `payload`; responses are `opcode + 0x80`. The **State** column uses the
legend at the top of this document (✅ Verified / 🟡 Partial / 🧪 Identified / ⛔ TBD); "verified"
means accepted by the pump on the bench with the expected response, "identified" means the opcode and
payload shape are known but the command has not yet been accepted on the bench. The full name table lives in
`protocol/ProtocolStatus.OPCODES`.

### Session / reads

| Opcode | Name | Family | Verified |
|--------|------|--------|----------|
| 0x0310 | `getPumpIdentification` | Simple | yes (returns serial) |
| 0x0502 | `getLogRecord` | Simple | yes |
| 0x0505 | `acknowledgeLogsReset` | Simple | |
| 0x0200 / 0x8304 / 0x8705 | status broadcasts | pump → app | decode yes |

### Alerts / notices

| Opcode | Name | State | Notes |
|--------|------|-------|-------|
| 0x0400 | `clearPumpAlert` | ✅ Verified | clears alerts, not alarms |
| 0x0402 | `clearPumpNotice` | ✅ Verified | therapy number + bit mask |
| 0x0700 | `silenceAlarms` | 🧪 Identified | payload = **therapy number only** (no other field, so no duration). Sent empty on the bench → `0x1403`; not yet sent with the number, so its effect is ⛔ TBD |
| 0x0D00 | `alarmReset` | ✅ Verified | therapy number only; accepted only while status byte 90 = 1; **reboots the pump** (§6.2). TwiistOff: `POST /pump/alarm-reset`, gated on byte 90 |
| 0x0E00–0x0E02 | acknowledge pump / CGM / loop notification audio | unsupported | `0x0E00` → `0x13FB` on the bench |

### Settings

Settings values follow the therapy number; layouts and units confirmed on the bench 2026-12-02 unless
marked.

| Opcode | Name | Notes |
|--------|------|-------|
| 0x8000 | `setPumpIdleAlertDuration` | verified; `u16 LE minutes` (app offers e.g. 15/30/60; default off, 30). The pump raised `pumpIdle` 15:00 after delivery stopped with 15 min set |
| 0x8002 | `adjustStartingCassetteVolume` | `u16` UE2; used when the volume is edited on a same-cassette battery change |
| 0x8003 | `setStartingCassetteVolume` | verified; 300 U = `0x7530` |
| 0x8004 | `setLowInsulinAlert` | verified; `u16 LE` units × 100, **0 = off** |
| 0x8005 / 0x8006 | `setMaxBasalRate` / `setMaxBolus` | identified, not yet sent |
| 0x8007 | `setWalkawayTimeout` | verified; `u8 minutes`, 0 = off |
| 0x8008 | `setOneButtonBolus` | verified; `u8` 0/1 (default off) |
| 0x8009 | `setClosedLoop` | verified |
| 0x800A | `setDeliveryLimits` | verified |
| 0x800B | `setTime` | verified; Therapy value = `u32 LE` pump UTC seconds (2008 epoch) + `i16 LE` timezone offset minutes, so the frame payload is 8 bytes with the therapy prefix |
| 0x800C | `setInsulinModel` | verified; `u8`: **1 = rapid-acting adult curve, 0 = child curve** (the app has only these two presets) |
| 0x800D | `setGlucoseTargetPattern` | verified (two 48-value blocks, mg/dL × 100) |
| 0x800F | `verifyTherapySettings` | Simple; 42-byte record; verified |
| 0x8010 | `setPumpQuietMode` | identified |
| 0x8011–0x8014 | CGM alert / display settings | feed the verification-record tail |
| 0x8016 | `setPumpAudioSettings` | verified; `u8 quietMode, u8 level` (level 1/2/3 = low/medium/high; app default medium). The pump log echoes it as records `0x00E9` + `0x00E4` |
| 0x8017 | `setCassetteChangeReminder` | `u8 enabled, u8 hours` (hours 48–72; app default off, 72 h). A pump notice, not a forced change |
| 0x8019 | `setBasalPattern` | verified (U/h × 100) |
| 0x801B | `setInsulinSensitivityPattern` | verified (mg/dL per U × 100) |
| 0x801D | `setCarbRatioPattern` | verified (g per U × **10**) |
| 0x801F | `setCGMSleepSettings` | |
| 0x8700 / 0x8701 | `loopSetConfig` / `loopGetConfig` | set verified; get identified |

### Delivery / cassette

| Opcode | Name | State | Notes |
|--------|------|-------|-------|
| 0x8100 | `startBasal` | ✅ Verified | Therapy |
| 0x8101 | `temporaryModifyBasal` | 🟡 Partial | percent temp basal; **verified live 2026-11-30**, range ⛔ TBD |
| 0x8102 | `temporaryOverrideBasal` | ✅ Verified | absolute U/h temp basal; **verified live 2026-11-30** (the driver primitive) |
| 0x8103 | `stopBasal` | ✅ Verified | |
| 0x8104 | `stopTempBasal` | ✅ Verified | **verified live 2026-11-30** |
| 0x8200 | `stopNormalBolus` | ✅ Verified | |
| 0x8201 | `stopExtendedBolus` | 🧪 Identified | extended-bolus *start* is ⛔ TBD |
| 0x8202 | `stopCannulaFillBolus` | 🧪 Identified | stop path; identified 2026-11-30, not yet exercised |
| 0x820A | `startCannulaFill` | 🧪 Identified (not yet sent on the bench) | Therapy |
| 0x8400 | `performSimpleCorrectionBolusCalculator` | ✅ Verified | delivery |
| 0x8401–0x8403 | other calculator variants | ⛔ TBD | shapes known, behaviour unverified |
| 0x8803 | `deleteMeal` | 🧪 Identified | not yet sent |
| 0x8804 | `cassetteChange` | ✅ Verified | therapy number only; sets cassette-change mode, clears prime-done / therapy-ready |
| 0x8805 | `batteryChange` | 🟡 Partial | therapy number only; accepted once (reset the self-test). It is sent **before** a battery swap that keeps the cassette (§6.2); the full pump-side effect is ⛔ TBD |
| 0x8900–0x8904 | prime start/stop/complete/reset/tubing | ✅ Verified | |

### Pump-local features worth knowing

- **One-button bolus** (Therapy Settings, off by default): the physical button can deliver a
  bolus without the phone (1 U per press, capped at max bolus or 10 U). A third-party client
  should leave it off or history-sync those boluses so they are not invisible.
- **Closed loop / CGM on the pump:** readable and controllable. A client must check the
  closed-loop flag before commanding; if a previous app left loop enabled, the pump can keep
  making its own decisions. TwiistOff's Monitor page shows the loop state and the Adjust page has the
  loop switch (`setClosedLoop 0x8009`); the status-side flag is not yet confirmed (§5).
- **Basal check from the button:** ~3-second hold → three ascending tones = delivering, single
  beep = not delivering. Do not confuse with the 5-second hold that opens pairing mode.
