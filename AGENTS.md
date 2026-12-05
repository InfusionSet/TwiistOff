# AGENTS.md — working on TwiistOff

TwiistOff is an Android proof-of-concept driver and bench-testing app for the Sequel Twiist insulin pump.
It talks to the pump over Bluetooth LE, for protocol research on **bench/saline hardware only**. This file
is a short orientation for a coding agent (or a human) picking the repo up cold; the knowledge lives in
[docs/](docs/index.md).

## Safety rules (non-negotiable)

- **Bench hardware only.** The pump must never be connected to a person. Saline or water, never insulin.
- TwiistOff is **not a medical device**; never present anything here as clinically usable.
- **Confirm a delivery-affecting command with the human operator before you send it**, and know its stop
  path first ([delivery](docs/driver/delivery.md)). Send therapy commands **once**; on
  `OUTCOME_UNKNOWN` read status and the pump log before deciding anything — never resend blindly.
- **Release the pump when you stop:** `POST /disconnect` and confirm `DISCONNECTED`.
- Never commit or paste keys (LTSS), PINs, session salts, serials or captures ([SECURITY.md](SECURITY.md)).

## Build and test

```bash
./gradlew assembleDebug testDebugUnitTest
```

Needs JDK 17+ and the Android SDK (a gitignored `local.properties` with `sdk.dir`). Details:
[build and install](docs/using/build-and-install.md). Keep the unit tests green; they pin the crypto,
frame layouts, delivery payloads and status decoding.

## Driving the pump

- **UI:** Connect (scan → bond → arm), Set Up (fill → prime → basal), Monitor / Deliver / Adjust, and the
  gated Advanced tools ([app tour](docs/using/app-tour.md)).
- **REST bridge (debug builds):** `adb forward tcp:8090 tcp:8090`, then the routes in
  [REST API](docs/using/rest-api.md). `GET /setup` is the setup snapshot; `GET /pump/ready` says whether
  the pump can deliver; `GET /pump/state` shows the command path; `GET /permissions` names any Android
  permission still missing (without the battery exemption Android can pause the app in the background);
  the app log is in the data folder, `GET /files` (`logs/`).
- Arming needs the pump's key (LTSS), supplied by the pump's owner; TwiistOff never fetches or guesses it
  ([pairing and setup](docs/using/pairing-and-setup.md)).
- "Succeeded" means the pump answered. Confirm every effect in the next status push.
- The `/pump/command` route reads `payload`; `/pump/command-token` reads `value` (both accept both now) —
  always check the echoed `payloadSent`.

## The UI can do anything the REST API can

Every REST capability needs a path in the app, so an operator holding the phone never has to fall back to
REST. A multi-step or recovery procedure (cassette set-up, configure, alarm recovery, battery change,
re-arm, a new phone) gets a **wizard page**: it starts from the pump's actual state, walks one step at a
time, says what to do physically, and offers the real choices where the procedure branches (for example,
same cassette or a new one). Wizards and REST routes share one code path (`SetupRunner` and friends), so
they cannot drift apart. When you add a REST route, add its UI in the same change.

## Where things are

| What | Where |
|------|-------|
| Protocol reference (what a driver needs) | [docs/driver/](docs/driver/index.md) |
| Status and known unknowns | [docs/status.md](docs/status.md) |
| Real looping drivers (AndroidAPS, in progress, code not public yet) | [docs/drivers/](docs/drivers/index.md) |
| Crypto + frame codec | `crypto/`, `protocol/TwiistChannel.kt` |
| Opcode / NACK / status tables | `protocol/ProtocolStatus.kt`, `protocol/PumpMessages.kt`, `protocol/EventTypes.kt` |
| Session, commands, reboot re-arm | `pump/PumpLink.kt`, `pump/ReplyRouter.kt`, `pump/TherapyCommand.kt`, `pump/PumpReadiness.kt`, `pump/RearmGuard.kt` (one re-arm per restart, one extra after an unanswered command, `alarmReset` once per alarm) |
| Activity line and failure alerts | `pump/CommandActivity.kt` (tracker + plain-words failure text), `ui/components/ActivityLine.kt`; `GET /pump/activity` |
| Setup stage machine (UI + REST share it) | `pump/PairingFlow.kt`, `pump/SetupRunner.kt` |
| REST bridge | `bridge/RestBridge.kt` |
| Android permissions, data folder (logs, exports) | `system/` ; `GET /permissions`, `GET /files` ([permissions and files](docs/using/permissions-and-files.md)) |

When you learn a new protocol fact, record it in the matching `docs/driver/` page and update
[docs/status.md](docs/status.md).
