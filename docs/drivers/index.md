# Real looping drivers

> **Bench hardware only.** None of these drivers is ready to loop. Use them only with pump hardware
> that is not connected to any living subject, with saline or water. Every driver fails closed: when it
> cannot confirm the pump's state, it sends nothing. See [bench testing](../using/bench-testing.md).

Drivers for open-source automated insulin delivery apps are being written against the
[What a driver needs](../driver/index.md) reference: AndroidAPS, and Loop through the iOS pump kit
TwiistKit. Trio will use TwiistKit too, after its first pass.

| Driver | App | Code | State |
|--------|-----|------|-------|
| [AndroidAPS](androidaps.md) | AndroidAPS (Android) | [InfusionSet/AndroidAPS, `twiist` branch](https://github.com/InfusionSet/AndroidAPS/tree/twiist) | Pass 1 in progress |
| [Loop](loop.md) | Loop (iOS) | [InfusionSet/TwiistKit](https://github.com/InfusionSet/TwiistKit) (pump kit), [InfusionSet/Loop](https://github.com/InfusionSet/Loop) | Pass 1 in progress |
| [Trio](trio.md) | Trio (iOS) | through [InfusionSet/TwiistKit](https://github.com/InfusionSet/TwiistKit) | Not started; comes after the first TwiistKit pass |

Loop and Trio share one iOS pump kit, **TwiistKit** (MIT licence). It is written to cover what both apps
need; Loop is wired to it first.

## What stands in the way

**None of these drivers is ready to loop.** Each one that has started is built to run for bench
debugging once you supply your own pump's key (LTSS), the same way [TwiistOff takes it](../using/pairing-and-setup.md).

What is missing for everyone else is not the driver: it is a way to get a pump's LTSS
(provisioning). The key is issued when the vendor registers the pump, and there is no owner-usable way
to obtain it otherwise yet. Until that is solved, a driver can only talk to a pump whose key its owner
already holds. Details: [Status](../status.md).

## Each driver's page

Every driver page has the same parts:

- **State** — how far it is, and what it can be used for.
- **What works** — what has been exercised against a bench pump.
- **What is stubbed** — what is present but not wired, or locked.
- **Building it** — how to build it from its repository.
- **Links** — the code and the matching reference pages.
