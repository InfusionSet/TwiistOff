<p align="center">
  <img src="docs/assets/twiistoff-logo.png" alt="TwiistOff logo" width="260">
</p>

<h1 align="center">TwiistOff</h1>

<p align="center"><em>A proof-of-concept driver and bench-testing tool for the Sequel Twiist insulin pump. For test hardware only. Never for use on a person.</em></p>

> **Where things stand (4 Dec 2026):** If you already have your pump's key, TwiistOff can do the everyday
> work of a simple pump driver on a saline bench: pair, fill and prime, run basal, give and stop boluses,
> set temp basals, change settings, ride out a pulled cassette or a blocked line, and read back the pump's
> own log. All of it is written up on the docs site as what a driver needs, and an AndroidAPS driver is
> in progress (not ready to loop, and its code is not public yet). The big missing
> piece hasn't moved: there's still no way to get that key except through the official app's
> registration, and extended boluses and a one-button setup for a brand-new pump aren't done yet.

---

## ⚠️ Safety and legal disclaimer

> **BENCH TEST HARDWARE ONLY. DO NOT CONNECT TO A HUMAN BEING.**

**Read this before building, installing, or running anything in this repository.**

- TwiistOff is **experimental software provided solely for research, reverse-engineering, and interoperability testing.**
- TwiistOff is **not a medical device.** It has **not** been cleared, approved, or otherwise evaluated by the U.S. Food and Drug Administration (FDA) or by any other regulatory authority.
- TwiistOff **must not** be used to deliver insulin to, or be connected to, any human being or animal. It **must not** be used to diagnose, treat, cure, mitigate, prevent, or manage any medical condition or disease.
- TwiistOff is intended **only** for use with bench or test equipment that is **not connected to any living subject**.
- The software implements an unofficial, independently derived and, at this stage, largely **unverified** understanding of a third-party device's communication behavior. Commands, decoded values, and displayed state may be wrong, incomplete, or misleading. Nothing it displays should be relied on for any health-related decision.
- This project is independent. It is **not affiliated with, endorsed by, or sponsored by** Sequel Med Tech, LLC, Deka Research & Development, Tidepool, or any other manufacturer. "Twiist" and any other product names are trademarks of their respective owners and are used here only to identify the equipment this software is designed to interoperate with.
- **All use is entirely at your own risk.** To the maximum extent permitted by applicable law, the authors and contributors disclaim all warranties, express or implied (including merchantability, fitness for a particular purpose, and non-infringement), and disclaim all liability for any injury, loss, damage, or legal consequence arising from the use of, or inability to use, this software. See the [LICENSE](LICENSE) for the full terms.
- You are solely responsible for ensuring that your use of this software, and of any equipment you test with it, complies with all laws, regulations, warranty terms, and agreements that apply to you.

**TwiistOff sends real commands to real hardware.** It is built to exercise a pump that is on a bench: probing and discovering commands, running them, and recording the responses. For that reason the app is for **pump hardware that is not connected to any human being, ever.** Do not connect a pump that is or may be attached to a person (including a pump you wear, or one with an infusion set or cannula attached to a body) to this software. The app repeats this warning at first launch and before it sends any command that could start or change delivery.

---

## Why this exists

TwiistOff is a **proof-of-concept driver** for the Twiist pump and a useful **bench-testing tool**: an
Android app that pairs with a pump as an ordinary Bluetooth LE peer, speaks its sealed command channel,
and shows and logs everything the pump says. The end goal is **documentation**: enough of the protocol,
written down and tested, that others can build pump drivers for open-source automated insulin delivery.

## Status at a glance

| Area | State |
|------|-------|
| Pair, bond, arm the encrypted session (with a key you already have) | ✅ Verified |
| **Obtain a pump's key (LTSS) without the official app** | ⛔ **Not solved** — the headline gap |
| Decode live status: pump state, reservoir, battery, alarms, basal, bolus progress | ✅ Verified (a few fields TBD) |
| Fresh pump → cassette → fill → prime → configure → basal | ✅ Verified (configure step is manual) |
| Bolus + stop, temp basal set + cancel, basal start/stop | ✅ Verified |
| Recover from a pulled cassette or an occlusion without re-priming | ✅ Verified |
| Alarms, alerts and notices with their Twiist codes and titles | ✅ Mapped (all bits; a few raised live) |
| Read and decode the pump's own event log | ✅ Verified (143 types catalogued, 78 not yet understood) |
| Settings writes (patterns, limits, alerts, audio, clock) | ✅ Verified |
| Extended / dual bolus, alarm silencing, max basal/bolus setters | ⛔ / 🧪 Not built or not yet tested |
| Writing a new provisioning blob that the pump actually adopts | ⛔ Not solved |

Legend: ✅ exercised live on an off-body saline bench (one pump unit) · 🧪 shape known, not yet accepted
on the bench · ⛔ not solved. **Full detail, every TBD and the app's known gaps:
[the status page](https://infusionset.github.io/TwiistOff/status/).**

> **Tested pump firmware.** TwiistOff is tested on one pump firmware only: **RIS messages 13.76, events 14.32**. A pump on older or
> newer firmware may behave differently, and that could break TwiistOff in ways it cannot detect. New pumps
> may ship on older firmware, which the manufacturer's app updates when it pairs the pump. TwiistOff does
> not update pump firmware. On any other firmware it shows an **untested pump firmware** warning on the
> phone and in `GET /status`, `GET /pump/ready`, `GET /pump/state` and `GET /pump/conditions`; it still
> reads status.

## What it does

- Scans, connects and bonds with the label PIN; arms the AES-CCM session with your pump's key → [pairing and setup](https://infusionset.github.io/TwiistOff/using/pairing-and-setup/)
- Decodes the status stream into a live model with a "can deliver / is delivering" readiness check → [status fields](https://infusionset.github.io/TwiistOff/driver/status-fields/), [state model](https://infusionset.github.io/TwiistOff/driver/state-model/)
- Delivers on a bench: basal, bolus with STOP, absolute temp basal, fill and prime (cannula fill is built but not yet bench-tested) → [delivery](https://infusionset.github.io/TwiistOff/driver/delivery/)
- Sends each therapy command exactly once and matches replies by sequence number; never resends blindly → [crypto and transport](https://infusionset.github.io/TwiistOff/driver/crypto-and-transport/)
- Detects a pump reboot, re-arms on the same link and resumes on the same cassette → [setup and recovery](https://infusionset.github.io/TwiistOff/driver/setup-and-recovery/)
- Shows every alarm, alert and notice with its Twiist code and title (e.g. `106-9411 Cassette Not Attached`) → [alarms, alerts and NACKs](https://infusionset.github.io/TwiistOff/driver/alarms-and-nacks/)
- Reads the pump's own log (boluses with delivered amounts, alarms, settings) → [history and log records](https://infusionset.github.io/TwiistOff/driver/history-log-records/)
- Exposes everything over a loopback REST bridge in debug builds, for scripts and agents → [REST API](https://infusionset.github.io/TwiistOff/using/rest-api/)

## What it does not do

- **No automated insulin delivery** and no dosing logic of any kind; no CGM integration.
- **No registration and no cloud traffic.** It cannot obtain a pump's key; you supply your own pump's.
- No full fresh-pump setup from one button yet (the settings step is manual).
- No pump firmware updates, and no testing on any firmware but RIS messages 13.76 / events 14.32 (above).
- It does not bypass, patch or redistribute any manufacturer app, and it is not suitable for therapy.

## Documentation

**Docs site: <https://infusionset.github.io/TwiistOff/>**

- [Using TwiistOff](https://infusionset.github.io/TwiistOff/using/build-and-install/) — build and
  install, pairing, bench testing, the REST API, troubleshooting.
- [What a driver needs](https://infusionset.github.io/TwiistOff/driver/) — the protocol reference: what any
  looping driver needs from the pump (BLE and session, crypto, status fields, alarms, setup and recovery,
  delivery, the pump log, every command).
- [Real looping drivers](https://infusionset.github.io/TwiistOff/drivers/) — where the AndroidAPS driver
  stands. It is in progress, not ready to loop, and its code is not public yet; what everyone else is missing
  is a way to get a pump's key, not the driver.
- The same pages are in this repository's [`docs/`](docs/index.md) folder if you'd rather read them on GitHub.
- Changes: [CHANGELOG.md](CHANGELOG.md) · Secrets hygiene: [SECURITY.md](SECURITY.md)

## License

TwiistOff is licensed under the **GNU Affero General Public License v3.0** (AGPL-3.0). See [LICENSE](LICENSE).
