# Security and secrets hygiene

## Never commit or post these

TwiistOff works with per-pump material that must stay with the pump's owner:

- the pump's **LTSS** (the long-term key used to arm the encrypted session) and anything derived from it;
- the **label PIN** (the 6-digit Bluetooth passkey printed on the pump);
- **session salts** and other session material (`sessionSalt` in `GET /pump/state` and session exports);
- the pump's **serial number** and Bluetooth addresses;
- **captures** (HCI snoop logs, sniffer traces, app logs) and **session exports** that contain the above;
- any vendor **account** material (logins, tokens) — TwiistOff never needs it.

In code, tests and docs use placeholders (`00000000M`, `AA:BB:CC:DD:EE:FF`, `NNNNNN`) and synthetic keys.
`local.properties`, build output and captures are gitignored; keep it that way.

The protocol constants in this repository (key-derivation `info` strings, UUIDs, opcodes, frame formats)
are protocol facts, not secrets, and are documented on purpose.

## Reporting a problem

If you find secret material committed here, or a safety problem in how TwiistOff gates delivery, please
open a GitHub issue **without** pasting the secret itself (say which file and line), or contact the
maintainer privately through GitHub.

TwiistOff is bench-only research software and is not a medical device; see the
[README](README.md) disclaimer.
