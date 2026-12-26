# Security Policy & Threat Model

## Cryptographic Architecture
- **Node Identity:** Ed25519 signing key + X25519 ECDH keypair (`debris-core` in Rust). The X25519 public key is cryptographically bound to the node's Ed25519 identity via a signed `PeerAnnounce` (`debris-x25519-bind-v1`).
- **Direct Messages & Groups:** X25519 + **HKDF-SHA256** (with domain separation and sender/recipient salt) + **ChaCha20-Poly1305 AEAD** with Associated Authenticated Data (AAD) binding header metadata.
- **Local Storage:** Identity seeds, contacts, groups, and chat history are encrypted at rest using **Android Keystore AES-256-GCM** with `android:allowBackup="false"`.
- **Panic Wipe:** Zeroes in-memory Rust keys (`zeroize`) and deletes all encrypted files and Keystore aliases.

## Threat Mitigations
| Threat | Mitigation |
| :--- | :--- |
| **Trojan / Repackaged APKs** | Always verify the release APK's `sha256sum` and signing certificate fingerprint before installing. |
| **Name Spoofing / Phishing** | Display names are paired with verified 8-char Ed25519 fingerprints (`Name#a1b2`). Use `/save <id> <alias>` to pin trusted peers. |
| **Network Junk / Flooding** | `MeshRouter` rejects unsigned/forged packets (`InvalidSignature`, `UnknownSender`) before relaying, enforces a 4-hour replay window, and deduplicates across 8,192 `msg_id`s. |
| **Memory / Storage Exhaustion** | Fixed-capacity ring buffers (512 relay packets, 1,024 peers, 8,192 seen IDs) prevent OOM attacks. |

## Verifying Official Releases
Check the APK SHA-256 checksum against the release notes on GitHub:
```bash
sha256sum app-release.apk
```
And verify the APK signing certificate:
```bash
apksigner verify --print-certs app-release.apk
```

