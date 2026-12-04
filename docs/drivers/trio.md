# Trio driver

> **Bench hardware only.** Not ready to loop. Use it only with pump hardware that is not connected to
> any living subject. Drivers fail closed: when one cannot confirm the pump's state, it sends nothing.

## State

**Not started.** No Trio-specific work has begun. Trio will be supported through
[TwiistKit](https://github.com/applehat/TwiistKit), the iOS pump kit being written for Loop: Trio uses
the same kind of pump kit, so TwiistKit is written to cover what both apps need. Trio integration comes
after the first TwiistKit pass.

As for every driver, the blocker for anyone without their own pump's key (LTSS) is provisioning, not the
driver; see [Real looping drivers](index.md#what-stands-in-the-way).

## Links

- Pump kit: [applehat/TwiistKit](https://github.com/applehat/TwiistKit) · its Loop driver: [Loop](loop.md)
- Trio: [applehat/Trio](https://github.com/applehat/Trio)
- Reference: [What a driver needs](../driver/index.md) · [Status](../status.md)
