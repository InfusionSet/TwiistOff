# AndroidAPS driver

> **Bench hardware only.** Not ready to loop. Use it only with pump hardware that is not connected to
> any living subject. The driver fails closed: when it cannot confirm the pump's state, it sends nothing.

## State

**Pass 1 done; insulin delivery is locked.** The driver speaks the real twiist protocol, but it has
**not yet run against a pump**: everything below the Android Bluetooth link is tested on the JVM against a
wire-level simulated pump. It is built to run for bench debugging once you supply your own pump's key
(LTSS), the same way [TwiistOff takes it](../using/pairing-and-setup.md). What is missing for everyone
else is a way to get a pump's LTSS (provisioning), not the driver itself; see
[Real looping drivers](index.md#what-stands-in-the-way).

## What works

- **Connect and arm.** Connects to a pump already bonded to the phone, arms the session with the key you
  enter in the twiist settings (with the pump's Bluetooth address), and proves the command path with a
  read-only history read before anything else.
- **Status.** Reservoir, battery, the running basal rate, temp basal, bolus progress and alarms, from the
  pump's own status pushes. A stopped basal is told apart from a 0.00 U/h slot by the pump's history.
- **History.** Boluses (the delivered amount as the pump logged it) and temp basals (start, cancel,
  expiry) go into AndroidAPS's treatment history, keyed by the pump's log event id so nothing is recorded
  twice.
- **Command discipline.** One command at a time; a therapy command is sent once and never resent; a lost
  answer is settled from the pump's status and log; after a pump restart the driver re-arms once and proves
  the path with a read before any therapy; therapy is refused while the pump's own closed loop is on.
- **Delivery paths, built and locked.** Bolus (0.05 U steps, rounded down), bolus stop, temp basal in U/h
  (0.05 U/h steps, rounded down; under 0.10 U/h sent as 0) or percent, 30 minutes to 24 hours (a running one is
  cancelled first), cancel and clock setting are implemented and tested against
  the simulated pump. While delivery is locked, every one of them is refused before anything is sent, a
  temp-basal cancel included; only a bolus stop goes through.

## What is stubbed

Each of these refuses and sends nothing:

- **Extended bolus**: the pump starts one only through its meal-bolus command, which the driver does not
  use yet.
- **Basal profile write**: needs the pump's full therapy-settings record, which the driver cannot yet
  rebuild for a pump it did not configure. AndroidAPS is told the profile is set, so it does not retry.
- **Daily totals (TDD)**: the pump's daily summary records are not decoded yet.
- **Daylight saving**: the driver reports it cannot handle a DST change itself until the pump's basal
  schedule is known to follow its zone offset.
- **Alarms as AndroidAPS notifications**: not built yet; the plugin screen shows the alarm.
- **Pairing**: the driver does not pair; bond the pump to the phone first.

Open before delivery can be unlocked: the first run on a bench pump, reconnecting after a link lost by
range (after a clean disconnect a bonded phone reconnects with no scan or button press), and whether a second
controller can be bonded at the same time. Measured on the bench since pass 1: the smallest bolus is
0.05 U with 0.01 U steps above it, a temp basal takes 0.01 U/h steps, and `stopBasal` also stops a
running bolus and ends a running temp basal ([Delivery](../driver/delivery.md)).

## Building it

From a checkout of the `twiist` branch, with a JDK and the Android SDK set up as for AndroidAPS:

```
./gradlew :pump:twiist:protocol:testDebugUnitTest :pump:twiist:testDebugUnitTest :app:assembleFullDebug
```

Commit before building: the app build refuses a dirty tree.

## Links

- Code: [InfusionSet/AndroidAPS, `twiist` branch](https://github.com/InfusionSet/AndroidAPS/tree/twiist)
- Reference: [What a driver needs](../driver/index.md) · [Status](../status.md)
