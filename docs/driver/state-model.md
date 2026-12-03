# State model, readiness and gating

How TwiistOff turns the pump's status stream into decisions. A driver does not have to copy this, but it
has to answer the same questions: *can I send a therapy command now, and will the pump act on it?*

## What the pump tells you, and what it does not

- On the command channel the pump sends only three periodic pushes — `pumpStatus` (0x0200),
  `loopStatus` (0x8705), `cgmStatus` (0x8304) — plus `request | 0x80` replies and `0xFF80` NACKs. There
  is **no** pump-initiated alarm or event frame there. Alarms, alerts and set-change state appear as
  **bits in `pumpStatus`**; history appears as the **log counter** in `pumpStatus` (bytes 16–19), which
  you follow with `getLogRecord`.
- So events come from **diffing consecutive `pumpStatus` pushes** and **following the pump log**.
- Other characteristics do carry unprompted traffic that matters: an `e5332023` notification is a
  session re-key (a reboot), and `e5332001` re-indicates its RIS block at a reboot and just before a
  cassette-detach status ([BLE and session](ble-and-session.md)).
- `pumpStatus` arrives about every **5 s** on an armed link. TwiistOff treats status older than 8 s as
  stale (roughly one missed push).

## Readiness

Never gate on a whole `pumpState` value; gate on bits ([Status fields](status-fields.md)).

| Question | Rule |
|---|---|
| **Pump ready** | `pumpState` bit `0x0040` (therapy-ready) set, no alarm bit set, not in cassette-change mode (`0x0400`) |
| **Can deliver** | pump ready **and** session armed **and** the command path is proven (below) |
| **Is delivering** | basal rate (`pumpStatus` bytes 42–43) > 0 |
| **Fresh pump** | `configurationState == 0` plus alert `pumpIdle` (`pumpState 0x0001` alone is ambiguous) |

"Can deliver" and "is delivering" are different: after a same-cassette reboot the pump is therapy-ready
(`0x007B`) with basal **stopped**. Alerts and notices (e.g. `pumpIdle`) are informational, not blockers.

## Command path

After every arm, and after every pump reboot, TwiistOff does not trust the command path until the pump has
answered something:

```
REBOOTED -> REARMING -> UNPROVEN_AFTER_REARM -> PROVEN
                    \-> REARM_FAILED   (re-arm by hand or reconnect)
```

A reboot is detected when the status frame `seq` restarts or `resetCount` (bytes 30–31) changes. The app
then re-arms on the same link with the stored key (up to 3 attempts, 3 s apart) and sends one read-only
`getLogRecord` of the log head; its answer moves the path to `PROVEN`. Therapy commands are refused in
every state before `PROVEN`.

## Sending therapy commands

- **Serialised:** one command at a time per session.
- **Matched:** a reply counts only if it is `opcode == request | 0x80` with the request's `seq`, or a
  `0xFF80` NACK naming the request's opcode with the request's `seq`. Anything else is dropped and logged.
- **Sent once.** Outcomes:

| Outcome | Meaning | What to do |
|---|---|---|
| `ACCEPTED` | The pump answered. | Confirm the effect in the next status push. |
| `NACKED` | Refused; the NACK carries the next valid therapy number. | Fix the cause, then send again deliberately. |
| `OUTCOME_UNKNOWN` | No answer in time. The app re-reads status and reports whether the therapy number advanced, the log advanced, or the bolus id changed. | **Do not resend blindly** — a lost reply does not mean the command was not executed, and a resend with a fresh valid number could deliver twice. Read status and the log first. |
| `NOT_SENT` | Not armed, the command path is held, or a gate (e.g. `alarmReset` without a resettable alarm) refused it. | See the error. |

## Gates that are never applied

Stop commands (stop bolus, stop basal, cancel temp basal, stop prime, stop cannula fill) are never gated
by readiness or by the UI's confirmations. Physically removing the pump battery always stops delivery.

## Where it lives in the code

`pump/PumpReadiness.kt` (readiness, the `alarmReset` gate), `pump/PumpLink.kt` (reboot detection, re-arm,
command path), `pump/ReplyRouter.kt` (reply matching), `pump/TherapyCommand.kt` (send-once outcomes),
`pump/observe/` (records every frame and channel; `GET /pump/observed`), `ui/safety/SafetyGate.kt`
(the UI's delivery gate).
