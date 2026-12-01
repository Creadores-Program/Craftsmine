# CraftsMineNKM (Beta)

> *Formerly known as **Barrel CraftsMine***

Native protocol translation plugin for **Nukkit-MOT** that extends server compatibility from **Protocol 113 (MCPE 1.1.0)** down to **Protocol 41 (MCPE 0.14.0)** (`41–70` for `0.14.x` and `80–112` for `0.15.x–1.1.0`), allowing classic Minecraft Pocket Edition clients to play alongside modern versions without external proxies and with zero overhead for native clients (`>= 1.1.0`).

---

## History and Architecture

Originally conceived as a standalone proxy (**Barrel CraftsMine**), the project evolved into a **100% native plugin architecture for Nukkit-MOT**. Running directly on top of the server's network stack and world engine eliminates double RakNet serialization, lowers latency, and ensures stable sessions ideal for lobbies, minigames (TNT Run, TNT Tag, Parkour), and multiversion servers.

### Credits and Technical References
* **Development and Architecture:** Creadores Program (Trollhunters501) with protocol engineering and debugging assistance from **Google Gemini** and **Google AI Studio**, plus code analysis, surgical patch generation, and build assistance from **[Z.ai](https://z.ai/)**.
* **Reverse Engineering and Protocol Reference:** Based on packet structures, NBT, inventories, and network mappings from **[Nukkit-Retro](https://github.com/MemoriesOfTime/Nukkit-Retro)** (MCPE `0.14.x`), **[Multiversion API](https://github.com/VeoZaxOfficial/Multiversion-API-0.14.x-0.15.10-1.1.x-VeoZax-API-Build-2.0)**, and **[MySoft-0.15.x-1.21.x](https://github.com/Dr1xyDev/MySoft-0.15.x-1.21.x)**, built on top of **[Nukkit-MOT](https://github.com/MemoriesOfTime/Nukkit-MOT)** (Protocol `113`).

---

## Supported Protocols (41 – 113+)

| Protocol | MCPE Version | RakNet | Translation Strategy |
|----------|--------------|--------|----------------------|
| `41 - 70` | `0.14.0` – `0.14.3` | `v6` | `0.14.x` NBT/slot serialization, `windowId`/container types, dynamic item/entity filtering (`0.15+`), piston extension to wooden planks |
| `80 - 84` | `0.15.0` – `0.15.10` | `v7` | Fixed encoding (BE/LE), no VarInts, 128-column chunks, ResourcePacks bypass, container adjustments (e.g., brewing stand), and legacy block/biome remapping |
| `90 - 91` | `0.15.90` – `0.17.0` | `v8` | Initial VarInts, `PacketsIds91` IDs, classic chunk ordering, and ARGB biomes |
| `92 - 101` | `1.0.0` – `1.0.4.0` | `v8` | XZY SubChunks, `PacketsIds100` IDs, `BatchPacket` with `0x06` prefix |
| `102 - 107` | `1.0.4` – `1.0.9` | `v8` | `PacketsIds102` / `PacketsIds105` IDs, compressed `LoginPacket` |
| `110 - 112` | `1.1.0.0` – `1.1.0.9` | `v8` | `PacketsIds110` IDs, `MovePlayerPacket` (`ridingEid`) adaptation |
| `113+` | `1.1.0` – `1.26.x` | `v8-v11` | **Native Nukkit-MOT** (automatic passthrough with zero performance impact) |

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

# Project Status and Notes
- Primarily optimized for MCPE `0.14.x` and `0.15.10` (Protocol `84`) in minigame setups and Overworld worlds.
- Restricting access to modern dimensions (such as the updated Nether) or using fast respawn rules ([Fast Respawn](https://cloudburstmc.org/resources/fastrespawn.261/)) is recommended for maximum stability on low-end clients.

## Known Crash-Causing Features
- Creating a map in `0.15.x` (possible upstream `Nukkit-MOT` issue).
- Dimensions outside the main dimension (End, Nether).

## Bugs and Missing Features
- **In `0.15.x`:** Health and hunger do not sync properly.
- **In `0.14.x`:** Self-hurt animation does not play on the local player when taking damage (works on other players), movement occasionally fails on join (`1/2` times), and in very rare cases (`~1/300`) players disappear.
