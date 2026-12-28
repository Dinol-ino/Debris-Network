# Debris Network

> **Off-grid, peer-to-peer Bluetooth Low Energy (BLE) mesh messaging for Android.**  
> Powered by a shared **Rust** protocol & cryptography core (`debris-core`) and a **Kotlin / Jetpack Compose** terminal UI.

No internet. No cellular network. No central servers. No phone numbers.

---

## Download & Install
- **Latest APK:** [GitHub Releases](https://github.com/Dinol-ino/Debris-Network/releases/latest) (`app-release.apk`, **3.4 MB**, Android 8.0+ / API 26+, `arm64-v8a` & `armeabi-v7a`)
- **Offline Sharing:** Already have Debris installed? Tap **`Share`** in the app header to send the APK to nearby phones over Bluetooth.
- **Verify Integrity:** See [SECURITY.md](SECURITY.md) for SHA-256 checksum & signing certificate verification.

---

## Key Features
- **BLE Mesh Broadcast (`All`):** Multi-hop text messaging (`<= 256 B`, default `15` hops / max `30` hops) with BLE 5 Long-Range Coded PHY support where hardware allows.
- **Store-and-Forward ("Data Mule"):** Caches up to **512 packets** for **4 hours** and automatically syncs when peers walk back into range.
- **End-to-End Encrypted DMs (`DM`):** Tap any peer chip or use `/dm <id> <msg>` (`<= 240 B`), encrypted with **X25519 + HKDF-SHA256 + ChaCha20-Poly1305 AEAD**.
- **Encrypted Group Chat (`#group`):** Join password-protected channels with `/join <channel> <passphrase>` (`<= 236 B`); non-members relay packets without being able to read them.
- **Private Contacts (`/save`):** Save trusted peers' verified keys locally under your own alias.
- **`+` Quick Tools:**
  - **Draw:** `32×16` finger-draw Braille Micro-Sketchpad (`195 B`, 1 BLE packet).
  - **Location & SOS (`/loc`, `/sos`):** Privacy-first **`LOC OFF / LOC ON`** toggle (OFF by default); tap received coordinates to open offline maps.
- **Wallpapers & Themes (`/wall`):** 4 built-in themes (`1` Crimson Wave, `2` Cyber City, `3` Sakura Pagoda, `4` Pure Dark) that style the background, title, and buttons.
- **Permanent Encrypted Storage & Panic Wipe:** Keys, contacts, groups, and chat history are encrypted under **Android Keystore AES-256-GCM**. Triple-tap **`DEBRIS`** (with confirmation) to wipe everything.

---

## Quick Command Reference
Type `/help` in the app, or add `--help` to any command:

| Command | Description | Example |
| :--- | :--- | :--- |
| `/name <name>` | Set display name (max 24B) | `/name Mitchell` |
| `/name --edit <new>` | Edit your display name | `/name --edit Dinol` |
| `/wall [1-4]` | Cycle or pick wallpaper + color theme | `/wall 2` |
| `/join <ch> <pass>` | Join or create an encrypted group | `/join rescue alpha123` |
| `/leave <ch>` | Leave a group | `/leave rescue` |
| `/save <id> <alias>` | Save peer keys privately | `/save a1b2 Reevan` |
| `/dm <id> <msg>` | Send an encrypted direct message | `/dm a1b2 meet at gate 4` |
| `/loc` / `/sos` | Share GPS coordinates (+ battery for SOS) | `/loc` |
| `/help` | Show all commands (`<cmd> --help` for details) | `/wall --help` |

See the full **[User Manual (USER_MANUAL.md)](USER_MANUAL.md)** for setup, range expectations, and limits.

---

## Architecture
- **`rust-core/` (`debris-core`):** Binary packet codec, Ed25519 identity/signatures, X25519 key binding, HKDF-SHA256 + ChaCha20-Poly1305 AEAD, bounded deduplication (`8,192` IDs), replay window, store-and-forward router, and JNI bridge.
- **`android-app/`:** Kotlin + Jetpack Compose terminal UI, Android Foreground BLE GATT Server/Client, MTU negotiation & `BleFrameCodec` fragmentation, battery-adaptive scheduler, and Android Keystore encrypted storage.

## Building from Source
```bash
# 1. Test Rust core
cd rust-core && cargo test

# 2. Build Android unit tests & release APK
cd ../android-app && ./gradlew testDebugUnitTest assembleRelease
```

