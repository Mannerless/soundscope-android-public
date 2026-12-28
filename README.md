# Soundscope

Detects faint or distant sounds, separates them from room tone, and identifies
each one — a native Android (Kotlin/Compose) rewrite of the original
Soundscope CLI.

---

## Hard requirement: no personal or device-specific identifiers

This project **must never store personal or device-specific identifiers**.
That includes, at minimum:

- email addresses
- local or machine-specific filesystem paths
- MAC addresses
- SSIDs / Wi-Fi network names
- private IP addresses
- device models, serial numbers, advertising IDs, or similar hardware IDs

The app **must automatically detect and adopt whatever device or environment
it runs on at runtime**, using runtime detection, configuration, or
environment variables instead of hardcoded values.

In practice this means:

- Microphone source and sample rate are probed from the current device
  (`AudioManager` properties and `AudioRecord.getMinBufferSize`) rather than
  assumed for a particular phone.
- App data is written under the process `filesDir` resolved at runtime.
- Identification loads the bundled model from assets, not from a developer
  machine path.
- Test goldens use relative fixture names (`goldens/<name>.wav`) and are
  located from the test classpath or relative project paths.
- Golden metadata, logs, and committed files must not contain developer
  emails, home directories, Termux/app-private absolute paths, SSIDs, MAC
  addresses, or private IPs.

Do not commit `local.properties`, SDK paths, or any other machine-local
configuration. If a value depends on the machine, device, or network, resolve
it at runtime or from the environment.

---

## Licenses & Third-Party Attribution

This project uses the following open-source components. Their licenses are
reproduced in full in [`THIRD_PARTY_LICENSES.md`](THIRD_PARTY_LICENSES.md).

| Component | License |
|---|---|
| Kotlin / Kotlin Coroutines | Apache 2.0 |
| AndroidX / Jetpack Compose | Apache 2.0 |
| TensorFlow Lite (Task Library) | Apache 2.0 |
| YAMNet audio classification model | Apache 2.0 |

No modifications were made to the license terms of any of the above. Apache
2.0 requires that this notice and the license text travel with the software —
both are included with this delivery so you remain compliant if you
redistribute, resell, or build on top of this app.

---

## Tooling & Delivery Standard

This project was built and verified using professional-grade development
infrastructure — paid IDE/build tooling and AI-assisted engineering
subscriptions — rather than free-tier tools. That investment is reflected in
the process behind this delivery: every fix in this project was verified by
building the actual APK, installing it on physical hardware, and confirming
the behavior on-device (not just "looks right in the code") before being
called done. The cost of that tooling is part of what you're paying for: a
result that's been checked, not just written.

---

## Disclaimer

This software is delivered "as is," without warranty of any kind, express or
implied, including but not limited to warranties of merchantability, fitness
for a particular purpose, and non-infringement. The developer is not liable
for any claim, damages, or other liability arising from the use of this
software, whether in an action of contract, tort, or otherwise.

You are responsible for testing this software in your own environment before
relying on it for any production, commercial, or safety-relevant purpose.
Liability, to the extent permitted by law, is limited to the amount actually
paid for this specific delivery.
