# Real looping drivers

> **Bench hardware only.** No driver is ready to loop. Use one only with pump hardware that is not
> connected to any living subject, with saline or water. A driver fails closed: when it cannot confirm the
> pump's state, it sends nothing. See [bench testing](../using/bench-testing.md).

Drivers for open-source automated insulin delivery apps are written against the
[What a driver needs](../driver/index.md) reference.

| Driver | App | Code | State |
|--------|-----|------|-------|
| [AndroidAPS](androidaps.md) | AndroidAPS (Android) | not public yet | In progress; delivery locked |

**An AndroidAPS driver is in progress. Its code is not public yet.** This project is not writing a driver
for an iOS app.

## What stands in the way

**No driver is ready to loop.** A driver is built to run for bench debugging once you supply your own
pump's key (LTSS), the same way [TwiistOff takes it](../using/pairing-and-setup.md).

What is missing for everyone else is not the driver: it is a way to get a pump's LTSS
(provisioning). The key is issued when the vendor registers the pump, and there is no owner-usable way
to obtain it otherwise yet. Until that is solved, a driver can only talk to a pump whose key its owner
already holds. Details: [Status](../status.md).

## Each driver's page

Every driver page has the same parts:

- **State**: how far it is, and what it can be used for.
- **What works**: what the driver does so far, and how it has been tested.
- **What is stubbed**: what is present but not wired, or locked.
- **Links**: the matching reference pages, and the code once it is public.
