# Debris Network — User Manual

Welcome to **Debris Network**, a lightweight, off-grid peer-to-peer mesh messaging app. It works over **Bluetooth Low Energy (BLE)** without internet, cellular service, servers, or phone numbers.

---

## 1. Quick Start
1. **Install & Open:** Install `app-release.apk` (3.4 MB) and grant the requested **Bluetooth** permissions (and Notification permission on Android 13+ so the mesh stays active in the background).
2. **Keep Bluetooth ON:** Wi-Fi and Mobile Data can be completely **OFF**.
3. **Set Your Name (Optional):**
   ```text
   /name Mitchell
   ```
   To change it later:
   ```text
   /name --edit Dinol
   ```
4. **Send a Message:** Type in the bottom box and tap **SEND** (or press the keyboard Send key). Nearby Debris users see it in `#mesh` automatically.

---

## 2. Features & How to Use Them

### A. Public Mesh Broadcast (`All`)
- Messages sent in the default mode go to all nearby Debris users and hop across intermediate phones (`h:0` = direct, `h:1` = 1 relay hop, etc.).
- **Max length:** **256 UTF-8 bytes**.

### B. Encrypted Direct Messages (`DM`)
- Once a nearby peer is discovered, a **`DM <Name>`** chip appears below the header.
- **Tap `DM <Name>`**, type your message, and tap **DM** — or use `/dm <id_prefix> <message>`.
- Encrypted end-to-end with **X25519 + HKDF-SHA256 + ChaCha20-Poly1305** so intermediate relay phones cannot read it.
- **Max length:** **240 UTF-8 bytes**.

### C. Encrypted Group Chat (`#group`)
- Create or join a private group with a shared channel name and passphrase:
  ```text
  /join rescue alpha123
  ```
- A purple **`#rescue`** chip appears. Tap it to send messages only members with `alpha123` can decrypt.
- Leave anytime with `/leave rescue`.
- **Max length:** **236 UTF-8 bytes**.

### D. Private Contacts (`/save`)
- Save a trusted peer's verified cryptographic keys under your own private alias (never shared with strangers):
  ```text
  /save a1b2 Reevan
  ```
- Saved contacts stay in your encrypted contact book even after closing the app or rebooting.

### E. The `+` Action Menu
Tap **`+`** next to the input box to reveal quick tools:
- **Draw:** Opens the **Micro-Sketchpad** (`32×16` finger canvas) that encodes your drawing into **195 bytes** of Unicode Braille and sends it in a single BLE packet.
- **Location:** Shares your current GPS coordinates + battery % (requires `LOC ON`).
- **SOS:** Broadcasts a red `[SOS]` alert with your coordinates + battery % (requires `LOC ON`).

### F. Location Privacy Toggle (`LOC OFF` / `LOC ON`)
- Location is **OFF by default**.
- Tap **`LOC OFF`** in the top bar to turn it **`LOC ON`** (grants Android location permission only when you opt in). Tap **`LOC ON`** anytime to turn it back **OFF**.
- Tapping any received `[LOC]` or `[SOS]` message opens your phone's offline map app at those coordinates.

### G. Pixelated Wallpapers & Themes (`/wall`)
- Type **`/wall`** to cycle through 4 built-in themes (background image + matching `DEBRIS` title and button colors), or pick one directly by ID:
  - `/wall 1` — **Crimson Wave** (Red)
  - `/wall 2` — **Cyber City** (Neon Mint / Cyan)
  - `/wall 3` — **Sakura Pagoda** (Sakura Pink / Emerald)
  - `/wall 4` — **Pure Dark** (Battery-saving solid dark)

### H. Offline App Sharing (`Share`)
- Tap **`Share`** in the top bar to beam the 3.4 MB Debris APK to a nearby phone over Bluetooth / Nearby Share without internet.

### I. Built-In Help (`--help`)
- Type **`/help`** for a full command list, or add **`--help`** to any command (e.g., `/wall --help`, `/name --help`, `/join --help`, `/dm --help`).
- Typing **`/`** in the input box shows live auto-suggestions you can tap.

### J. Storage & Panic Wipe
- Your **identity, contacts, joined groups, wallpapers, and full chat history** are stored permanently on your phone encrypted with **Android Keystore AES-256-GCM**.
- To erase everything permanently, **triple-tap `DEBRIS`** at the top-left and confirm **`WIPE ALL`** in the dialog.

---

## 3. Limits, Constraints & What to Expect
| Constraint | Limit / Behavior | Why |
| :--- | :--- | :--- |
| **Single-Hop Range** | ~10–100 m (more outdoors with BLE 5 Coded PHY) | Smartphone Bluetooth hardware physics |
| **Max Multi-Hop Chain** | **15 hops** default (**30 hops** max) | Prevents infinite packet loops |
| **Intermediate Phones** | Must have **Debris Network** installed | Android/iOS block apps from relaying via non-app phones |
| **Store-and-Forward** | **512 packets** held for up to **4 hours** | Delivers messages when phones walk back into range |
| **Message Length** | **256B** (`#mesh`), **240B** (`DM`), **236B** (`Group`) | Fits cleanly into low-latency BLE GATT transfers |
| **Battery Protection** | `ECO` (`<=30%`), `CRITICAL` (`<=15%`, relay paused) | Preserves emergency battery life |

