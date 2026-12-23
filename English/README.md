# CraftsMineNKM (Beta)

> *Formerly known as **Barrel CraftsMine***

Native protocol translation plugin for **Nukkit-MOT** that extends server compatibility from **Protocol 113 (MCPE 1.1.0)** down to **Protocol 17 (MCPE 0.9.0)** (`17–26` for `0.9.x–0.10.x`, `27` for `0.11.0`, `28–34` for `0.12.x`, `37–39` for `0.13.x`, `41–70` for `0.14.x` and `80–112` for `0.15.x–1.1.0`), allowing classic Minecraft Pocket Edition clients to play alongside modern versions without external proxies and with zero overhead for native clients (`>= 1.1.0`). Support for MCPE `0.12+` (up to `1.1`) is **semi-stable**, while MCPE `0.9+` (`0.9.x – 0.11.x`) is **experimental**.

📚 **[API Documentation](./API.md)** — Use the CraftsmineNKM API in your own plugin (`depend` / `softdepend` in `plugin.yml`).

---

## History and Architecture

Originally conceived as a standalone proxy (**Barrel CraftsMine**), the project evolved into a **100% native plugin architecture for Nukkit-MOT**. Running directly on top of the server's network stack and world engine eliminates double RakNet serialization, lowers latency, and ensures stable sessions ideal for lobbies, minigames (TNT Run, TNT Tag, Parkour), and multiversion servers.

### Credits and Technical References
* **Development and Architecture:** Creadores Program (Trollhunters501) with protocol engineering and debugging assistance from **Google Gemini** and **Google AI Studio**, plus code analysis, surgical patch generation, and build assistance from **[Z.ai](https://z.ai/)**.
* **Reverse Engineering and Analysis:** Binary and app-behavior inspection with **[rea](https://github.com/morluto/rea)**.
* **Reverse Engineering and Protocol Reference:** Based on packet structures, NBT, inventories, and network mappings from **[Nukkit-MOT-Retro](https://github.com/iOSArchiveMC/Nukkit-MOT-Retro)** (MCPE `0.11.x`–modern), **[Nukkit-Retro](https://github.com/MemoriesOfTime/Nukkit-Retro)** (MCPE `0.14.x`), **[Multiversion API](https://github.com/VeoZaxOfficial/Multiversion-API-0.14.x-0.15.10-1.1.x-VeoZax-API-Build-2.0)**, and **[MySoft-0.15.x-1.21.x](https://github.com/Dr1xyDev/MySoft-0.15.x-1.21.x)**, built on top of **[Nukkit-MOT](https://github.com/MemoriesOfTime/Nukkit-MOT)** (Protocol `113`).

---

## Supported Protocols (17 – 113+)

| Protocol | MCPE Version | RakNet | Translation Strategy |
|----------|--------------|--------|----------------------|
| `17 - 26` | `0.9.0` – `0.10.5` | `v5` | 0.9/0.10 wire format ported from **[NostalgiaCore 0.9-0.10](https://github.com/oldminecraftcommunity/NostalgiaCore-0.9-0.10)**, era-classic packet IDs and serialization |
| `27` | `0.11.0` | `v5` | Legacy `ProtocolInfo27` IDs (`Login 0x82`, `Batch 0xb1`), 0.11 login layout (int clientId, no UUID/key), raw frames without `0x8e` |
| `28 - 34` | `0.12.0` – `0.12.3` | `v6` | 0.12 login/skin layout (long clientId + UUID + slim skin), base-0x8f IDs, batch `0x92` with raw or int32BE sub-packets |
| `37 - 39` | `0.13.0` – `0.13.2` | `v6` | 0.13 login/skin model string, 0.13 `PlayerList` skin formats, length-prefixed sub-packets, pre-0.14 `StartGame`/`UseItem`/slot NBT |
| `41 - 70` | `0.14.0` – `0.14.3` | `v6` | `0.14.x` NBT/slot serialization, `windowId`/container types, dynamic item/entity filtering (`0.15+`), piston extension to wooden planks |
| `80 - 84` | `0.15.0` – `0.15.10` | `v7` | Fixed encoding (BE/LE), no VarInts, 128-column chunks, ResourcePacks bypass, container adjustments (e.g., brewing stand), and legacy block/biome remapping |
| `90 - 91` | `0.15.90` – `0.17.0` | `v8` | Initial VarInts, `PacketsIds91` IDs, classic chunk ordering, and ARGB biomes |
| `92 - 101` | `1.0.0` – `1.0.4.0` | `v8` | XZY SubChunks, `PacketsIds100` IDs, `BatchPacket` with `0x06` prefix |
| `102 - 107` | `1.0.4` – `1.0.9` | `v8` | `PacketsIds102` / `PacketsIds105` IDs, compressed `LoginPacket` |
| `110 - 112` | `1.1.0.0` – `1.1.0.9` | `v8` | `PacketsIds110` IDs, `MovePlayerPacket` (`ridingEid`) adaptation |
| `113+` | `1.1.0` – `1.26.x` | `v8-v11` | **Native Nukkit-MOT** (automatic passthrough with zero performance impact) |

---

## Version Support

- **Semi-stable support:** MCPE `0.12+` (up to `1.1`)
- **Experimental support:** MCPE `0.9+` (`0.9.x – 0.11.x`)

---

## Key Features

* **Direct Real-Time Bridge:** Intercepts and translates incoming and outgoing packets exclusively for players connected from legacy versions (`< 113`), leaving modern players' traffic untouched.
* **Dynamic Filters Without RAM Bloat:** Replaces static creative inventory lists to save RAM and allow valid server items, filtering only post-`0.14.x` items, variants, spawn eggs, or spawners (such as leads, observers, tipped arrows, horses/donkeys/mules and horse armor, husks/strays, name tags, fire charges, or carrots on a stick).
* **Stabilized Inventories and Containers:** Item NBT translation, `windowId`, and slot handling for creative inventory, anvils, single/double chests, trapped chests, hoppers, and brewing stands.
* **Chunk and World Adaptation:** Automatic conversion of modern subchunks into the flat block and biome layout supported by MCPE `0.14.x`–`0.15.x`, remapping incompatible IDs (including piston extension to wooden planks in `0.14.x`) to prevent client crashes.
* **Centralized Configuration:** Full control over bridge behavior, packet diagnostics, and compatibility options via `config.yml`.

---

## Installation

1. Download or compile the plugin `.jar` file.
2. Place `CraftsmineNKM-1.0.0.jar` inside the `plugins/` folder of your **Nukkit-MOT** server.
3. Start or restart the server to generate `plugins/CraftsmineNKM/config.yml`.
4. Make sure strict version/Xbox Live checks are disabled or adjusted in `server.properties` if you want open access for classic `0.14.x`–`0.15.x` clients.

---

## Building from Source

Requires **Java (JDK 17+)** and **Apache Maven**:

```bash
mvn clean package
```

The compiled artifact will be generated at:

```
target/CraftsmineNKM-1.0.0.jar
```

## How to Open an Issue

1. **Use the unminified JAR:** Issues and bugs must be reproduced on `CraftsmineNKM.jar` (the unminified build) to get the exact error and line numbers. If the bug **only** happens on the minified build (`CraftsmineNKM-min.jar`), state it explicitly in your report.
2. **How to reproduce:** Clear, ordered steps to trigger the bug.
3. **What is expected:** The expected behavior instead of the bug.
4. **Environment details:** Server version, Minecraft PE/Bedrock client version, protocol version if known, and full logs/stacktrace.

## How to Submit a Pull Request (PR)

Answer the following clearly in the PR description:
- **Does it fix something?** (bug fixes, crashes, desync, regressions, etc.)
- **Does it add something?** (new protocol support, packets, features, tests, etc.)
- **Does it optimize or clean up something?** (refactoring, performance, code/ProGuard/build cleanup, etc.)

Keep PRs focused on a single topic, test the affected versions and state which client versions you tested on.

# Project Status and Notes
- Primarily optimized for MCPE `0.14.x` and `0.15.10` (Protocol `84`) in minigame setups and Overworld worlds.
- Restricting access to modern dimensions (such as the updated Nether) or using fast respawn rules ([Fast Respawn](https://cloudburstmc.org/resources/fastrespawn.261/)) is recommended for maximum stability on low-end clients.

## Known Crash-Causing Features
- Creating a map in `0.14.x`.
- Dimensions outside the main dimension (End, Nether).
- Sometimes when opening creative in `0.14.x`.

## Bugs and Missing Features
- **In `0.15.x/0.14.x`:** Domesticated entities are not reflected.
- **In `0.14.x`:** Movement occasionally fails on join (`1/2` times).

## Contributors

[![Contributors](https://contrib.rocks/image?repo=Creadores-Program/Craftsmine)](https://github.com/Creadores-Program/Craftsmine/graphs/contributors)

## Community Acknowledgements

Thanks to everyone who supports Craftsmine with GitHub stars, bug reports, testing, feedback and Pull Requests. ❤️
