# CommLink eSIM bridge

This privileged Telephony API adapter supports the signed CommLink client and the verified official 9eSIM Android app (`ee.nekoko.nlpa.flavor1`). The TMAPI implementation files are derived from [NekokoLPA2 OTBridge](https://github.com/iebb/NekokoLPA2/tree/main/otbridge), under the MIT license (see LICENSE). The provider restricts its callers by installed package UID and certificate, isolates open sessions, and allows the signed CommLink app to read, switch and manage profiles through explicitly scoped card sessions. Root diagnostics may read only. No Secure Element access-control hook is installed.

The helper enumerates physical Telephony slots and opens logical channels on the matching active subscription. This avoids relying on an OMAPI reader for each slot. It supports the known NekokoLPA ISD-R identifiers and the equivalent lowercase hex representation for firmware that rejects the uppercase form on rooted devices.

Build with the same release signing key as CommLink via `:esim-bridge:assembleRelease`. Copy `module/` into a staging folder, put `esim-bridge-release.apk` at `system/priv-app/ee.nekoko.nbridge/NBridge.apk` within that folder, and archive the staging folder contents as a Magisk/KernelSU module ZIP. Install the module and reboot. The operating system must grant the declared Privileged Phone State and Modify Phone State permissions; grant Phone State if required by the ROM. The regular APK alone does not acquire the privileged permissions.

On the 9eSIM app, refresh readers and select `T-SIM2` for a card installed in slot 2. Disconnect the local reader before using the web app. In CommLink, select the physical 9eSIM slot in the HTTPS pairing settings and pair the independent `/esim/` web app.
