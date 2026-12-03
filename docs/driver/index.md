# How to write your own driver

> **Bench hardware only.** Everything here can start or change insulin delivery. Use it only with
> pump hardware that is not connected to any living subject. See [bench testing](../using/bench-testing.md).

This section is the protocol reference for anyone implementing a Twiist driver. It describes
behaviour observed on one pump on an off-body saline bench; nothing here is manufacturer
documentation. Field names are working names.

**Verification states and the TBD convention.** Every claim in this document carries one of the tags
below. Where something is genuinely unknown it is marked **TBD** with a one-line note of what is
missing — a reader should be able to implement a driver without guessing, or know exactly where the
gap is.

| Tag | Meaning |
|-----|---------|
| ✅ **Verified** | Exercised live on an off-body saline bench (one pump unit) with the expected result. |
| 🟡 **Partial** | Works, but the full range / all variants / durable effect is not yet mapped. |
| 🧪 **Identified** | Opcode and payload shape known; **not** yet accepted on the bench. |
| ⛔ **TBD** | Not solved. The adjacent note says exactly what is missing. |

**Pages in this section:** [BLE and session](ble-and-session.md) · [Crypto and transport](crypto-and-transport.md) · [Status fields](status-fields.md) · [Alarms, alerts and NACKs](alarms-and-nacks.md) · [Setup and recovery](setup-and-recovery.md) · [Delivery](delivery.md) · [History and log records](history-log-records.md) · [Command catalogue](commands.md) · [State model](state-model.md). Open questions: [Status](../status.md).

**Section numbers** (§0–§9) are kept across the pages: §0 this page, §1–2 BLE and session, §3–4 crypto and transport, §5 status fields, §6 setup and recovery, §7 delivery, §8 history, §9 command catalogue.


This is the orientation for someone implementing a Twiist driver from this repository alone. The other pages are the per-command spec; this is the order to
read and build it in.

**What you must obtain out-of-band first (not solved by these docs):**

- **The LTSS** — a 16- or 32-byte per-pump registration secret. Every command frame is sealed with
  keys derived from it (§3). Minting one is ⛔ **TBD**: it is issued by the vendor's official
  app/cloud when the pump is registered. A driver *consumes* an LTSS you already hold for a pump you
  own; it cannot register a fresh pump. This is the single headline gap in the whole project.
- **The 6-digit label PIN** printed on the pump — the BLE passkey for bonding (§1).

**Build order (each step maps to a section):**

1. **BLE + bond** (§1). Scan by name/company-ID `0x026B` (the address is a rotating RPA — never lock
   to it), connect, negotiate **ATT MTU 247** (required; without it the pump never streams), and bond
   with LE Secure Connections Passkey Entry using the label PIN.
2. **Crypto** (§3). Implement HKDF-SHA256 (RFC 5869), AES-CCM (RFC 3610, 16-byte tag),
   HMAC-SHA256 and CRC-16/MCRF4XX. Derive `appKey` and `risSigKey` from the LTSS and the session
   salt. The `info` strings are constants given in §3 — they are part of the spec.
3. **Arm the session** (§2). Read the salt and start sequence, write `0x01` to arm, and treat the
   session as armed **only** after a `pumpStatus` frame sealed with the new keys decrypts.
4. **Transport numbering** (§3). Maintain the shared 8-byte packet counter and the 4-byte message
   seq. Learn the Simple-vs-Therapy split (§4): Therapy commands carry a 2-byte therapy number
   seeded from `pumpStatus[12:13]` and advanced by each accepted response (bolus is the exception;
   a NACK also rotates it — §4). Match every reply to its request by seq + opcode, and never resend
   a therapy command blindly.
4a. **Reboots and re-keys** (§2.1). A pump reboot or a session re-key silently stops the old session
   answering commands; detect it, re-arm on the same link, prove the path with a read-only read.
5. **Decode status** (§5). `pumpStatus` (0x0200) is the pump's only "screen". Decode it before you
   send anything that changes state — notably the **closed-loop flag** and the **configuration
   state** (the real delivery gate, §6).
6. **Settings + the delivery gate** (§6). Delivery is gated by the pump's *configuration state*, not
   by an in-session `verifyTherapySettings`; a battery-reset pump must have its therapy settings
   re-announced before it will deliver.
7. **Delivery** (§7). For an automated-delivery driver the useful primitive is `temporaryOverrideBasal`
   `0x8102` — an absolute U/h temporary rate, exactly the temp-basal form such apps command, with no percent math.
   Bolus is `0x8400`; every delivery command has a stop path — know it before you send.
8. **History** (§8) for reconciliation, and the **command catalogue** (§9) for the full opcode list
   with per-command verification states.

**The REST bridge** ([REST API](../using/rest-api.md)) is a reference *implementation* of all of the above:
every route maps to one of these steps and shows the exact bytes on the wire, so it doubles as an
executable spec you can compare your own driver against.

**Where the guessing still is:** the ⛔ **TBD** items are collected in §10 and tagged inline
throughout. The big ones are LTSS provisioning (above) and whether a written replacement blob is
actually *adopted* by the pump.
