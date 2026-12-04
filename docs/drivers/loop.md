# Loop driver

> **Bench hardware only.** Not ready to loop. Use it only with pump hardware that is not connected to
> any living subject. The driver fails closed: when it cannot confirm the pump's state, it sends nothing.

## State

**Pass 1 written; never run on a phone or against a pump.** Loop's driver is **TwiistKit**
([InfusionSet/TwiistKit](https://github.com/InfusionSet/TwiistKit), MIT licence), an iOS pump kit that Loop
loads like any of its device plugins.

It is built to run for bench debugging once you supply your own pump's key (LTSS), the same way
[TwiistOff takes it](../using/pairing-and-setup.md). TwiistKit cannot obtain an LTSS and cannot register a pump: what is missing for
everyone else is provisioning, not the driver; see
[Real looping drivers](index.md#what-stands-in-the-way).

TwiistKit is one LoopKit `PumpManager` written to cover what both Loop and [Trio](trio.md) need; Trio
integration comes after this pass.

Every push to TwiistKit runs on GitHub Actions:

- **The protocol core** (crypto, frames, status and log decoders, settings encoders, and the session
  rules) builds and passes its unit tests on macOS and Linux. The tests check AES against FIPS-197,
  AES-CCM against RFC 3610, and the key derivation and frame layouts against known-answer vectors made
  with an independent implementation. The session rules are tested against a simulated pump.
- **The pump manager, its UI and the plugin bundle** (`TwiistKitPlugin.loopplugin`) build for the iOS
  Simulator, unsigned, against LoopKit as Loop uses it and as Trio uses it.

Nothing has run on an iPhone yet, and nothing has talked to a pump.

## What works

Written and compiled; none of it has run against a pump yet.

- **Delivery is locked until you unlock it** in TwiistKit's settings. While locked, bolus, temp basal and
  resume fail and send nothing. Stopping a bolus, cancelling a temp basal and suspending are never locked.
- **Bolus**, sent once, in 0.05 U steps from 0.05 U up to 25 U. If the pump does not answer, TwiistKit
  reads the pump's log to find out whether the bolus started before anything else is sent; if it cannot
  tell, it reports the delivery as uncertain.
- **Stop bolus**, with the delivered amount from the pump.
- **Temp basal** (absolute U/h: 0, or 0.10–22.00 U/h in 0.05 U/h steps, for 30–1440 minutes). A
  running one is cancelled first, because the pump refuses a second.
- **Suspend** (stop bolus, stop temp basal, stop basal) and **resume**. Resume sends the pump's full
  settings record, so the pump must confirm it first. When the pump was set up by another tool, TwiistKit
  rebuilds that record from the settings the pump logged at its last restart and resumes only if the
  pump confirms it.
- **Basal schedule** (48 half-hour slots) and **delivery limits** (written only while suspended: the pump
  refuses limit changes while basal runs).
- **Pump status**: reservoir, battery, basal state, bolus progress, and every pump alarm, alert and notice
  with the pump's own title. Acknowledging an alert or notice clears it on the pump. A stopped basal and a
  0.00 U/h slot in the basal schedule look the same in the pump's status. TwiistKit tells them apart
  from the schedule it verified, or else from the pump's log.
- **Pump restarts and link loss**: after a restart the session re-arms once and proves it works with a
  read-only command before any delivery command. If that fails, TwiistKit stops and says so. A bonded
  phone reconnects to the pump directly, with no scan and no button press (bench, 2026-12-04: 5 minutes
  down with no scan, ready in about 8 s).
- **Set-up screens**: a caution, your pump key, picking the pump, connecting; and a settings screen with
  the status, the delivery lock and the actions above, plus pump time sync and writing, verifying or
  reading back the pump's settings.

## What is stubbed

These fail closed (an error, nothing sent):

- **Alarm recovery.** Clearing an alarm restarts the pump; follow the pump's alarm recovery.
- **Cassette change, fill and prime.** Use another tool.
- **Doses started outside TwiistKit** (the pump's button, another app) are not yet reported to Loop.
- **Extended bolus.** Not offered.
- **No HUD view** in Loop's status bar yet, and no reconnection while the app is in the background.

Open before delivery can be unlocked: the first run on an iPhone with a bench pump (bonding, the link,
each command once), and reconnecting after a link lost by range. Measured on the bench since pass 1: the
smallest bolus is 0.05 U with 0.01 U steps above it, a temp basal takes 0.01 U/h steps, `stopBasal` also
stops a running bolus and ends a running temp basal, and a bonded phone reconnects after a link loss with
no scan and no button press ([Delivery](../driver/delivery.md),
[BLE and session](../driver/ble-and-session.md)).

## Building it

TwiistKit's Xcode project is generated from `project.yml` with XcodeGen and committed to the
repository. To build Loop with it, a LoopWorkspace needs three additions, the same as for Loop's other
pump kits:

1. TwiistKit as a submodule.
2. TwiistKit's project (`TwiistKit/TwiistKit.xcodeproj`) in the workspace.
3. `TwiistKitPlugin` in the workspace's build scheme.

Loop itself needs no change: it loads every pump plugin the workspace builds. A LoopWorkspace with
TwiistKit is not published yet.

To build and test the kit on its own (macOS, Xcode and XcodeGen):

```
swift test                 # the protocol core
xcodegen generate          # TwiistKit.xcodeproj
```

## Links

- Pump kit: [InfusionSet/TwiistKit](https://github.com/InfusionSet/TwiistKit) (its `STATUS.md` has the full list)
- Loop: no change to Loop itself; the integration point is a LoopWorkspace with TwiistKit added (see
  [Building it](#building-it)), not published yet
- Reference: [What a driver needs](../driver/index.md) · [Status](../status.md)
