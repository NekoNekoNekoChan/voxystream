# VoxyStream

[![Minecraft](https://img.shields.io/badge/Minecraft-26.1.2-brightgreen.svg)](https://www.minecraft.net/)
[![Loader](https://img.shields.io/badge/Fabric-0.19.3+-blue.svg)](https://fabricmc.net/)
[![Java](https://img.shields.io/badge/Java-25-orange.svg)](https://adoptium.net/)
[![License: MITNC-1.1](https://img.shields.io/badge/License-MITNC--1.1-red.svg)](LICENSE)

**Server-side distant terrain streaming for [Voxy](https://modrinth.com/mod/voxy).**

Voxy renders massive distances on the client, but on a multiplayer server players normally only see chunks they have personally visited. **VoxyStream** bridges that gap: the server pre-processes existing world terrain into a compact multi-resolution LOD pyramid and streams it directly to Voxy clients—coarse horizons first, then refining toward the player.

![Sunrise over a river valley rendered via VoxyStream](docs/images/dawn.png)

## Before & After

Same spot, same vanilla render distance (`8`), standing still right after joining:

| Vanilla (8 chunks) | VoxyStream (`radius = 512`, Voxy `16`) |
| :---: | :---: |
| ![Before sync](docs/images/before.png) | ![After sync](docs/images/ridgeline.png) |

More 1080p screenshots in [docs/SHOWCASE.md](docs/SHOWCASE.md).

---

## Features

- **Horizon-First Streaming** — Streams L4 roots first so the skyline fills in within seconds, then refines L3 → L2 → L1 by distance and look direction.
- **Heavy Compression (`pure_shell` + Format 3 Zstd)** — Strips unreachable deep-underground rock/dark caves below a 6-block surface shell, normalizes non-tinted biomes and invisible block properties, culls sealed interiors across L1–L4, and compresses with native `libzstd` (Java fallback included).
- **Off-Thread & Multi-Core** — View planning, `.mca` reading, NBT parsing, voxelization, surface folding, and compression run off the main server thread.
- **Server Isolation** — Dedicated servers do **not** need Voxy, Sodium, or LWJGL. Vanilla players and clients without Voxy can join normally with zero LOD overhead.
- **Multiplayer & Low-Bandwidth Safe** — Shared global bandwidth cap, fair round-robin scheduling with 2:1 coarse-first priority, Netty channel backpressure (yields to vanilla packets on congested links), handshake/request rate limiting, and a bounded client disk cache (default `512 MiB`).
- **Chunky-Style Admin Commands** — Familiar `/voxylod` selection, multi-dimension prewarming (`square` / `circle`), live progress/ETA, and hot-reloadable configuration.

---

## Requirements

- **Minecraft**: `26.1.2`
- **Mod Loader**: Fabric Loader `0.19.3+` & Fabric API `0.155.2+26.1.2`
- **Java**: `25`
- **Client (optional per player)**: Voxy `0.2.18-beta` (recommended) or the supported `0.2.14-alpha` build

> **Note**: The mod ID is `lodsync` and the current `0.4.0` universal JAR is named `voxy-lod-sync-0.4.0.jar`.

---

## Quick Start

1. Drop `voxy-lod-sync-0.4.0.jar` into `mods/` on your dedicated server and on any client running Voxy.
2. Start the server once to generate `config/lodsync.json`, then check storage health:
   ```text
   /voxylod persist info
   ```
3. Prewarm existing terrain around spawn (VoxyStream **never** generates new chunks—it only reads completed `.mca` regions on disk):
   ```text
   /voxylod world minecraft:overworld
   /voxylod spawn
   /voxylod radius 8r
   /voxylod shape circle
   /voxylod selection
   /voxylod start
   /voxylod progress
   ```
4. Join with Voxy enabled (`sectionRenderDistance` `8` ≈ 256 chunks, `16` ≈ 512 chunks) and run `/voxylodclient diag` to inspect sync status, cache hits, and queue state.

See [docs/COMMANDS.md](docs/COMMANDS.md) for the full command list and all 47 config options.

---

## Bandwidth Tuning

All budgets are in bytes/sec (LOD application layer). Leave headroom for vanilla chunks, keep-alives, and other mods. Every setting below hot-reloads without restarting:

| Server Profile | `globalBytesPerSecond` | `globalBurstBytes` | `bytesPerSecond` | `burstBytes` |
| --- | ---: | ---: | ---: | ---: |
| Small / High-bandwidth (default) | `8388608` (8 MiB/s) | `1048576` | `2097152` (2 MiB/s) | `262144` |
| 10–20 players sharing 2 MiB/s | `2097152` (2 MiB/s) | `262144` | `524288` (512 KiB/s) | `131072` |
| Tight 512 KiB/s uplink | `524288` (512 KiB/s) | `131072` | `131072` (128 KiB/s) | `131072` |

Example on a tight uplink:

```text
/voxylod config set globalBytesPerSecond 524288
/voxylod config set bytesPerSecond 131072
/voxylod config set maxStreamRadius 256
/voxylod players
```

Clients cap their own local disk cache via `clientCacheMaxBytes` in their local `config/lodsync.json` (default `512 MiB`, shared across servers/dimensions; set `0` to disable disk caching).

---

## Performance Snapshot

### Live Client–Server Tests (`v0.4.0`, loopback TCP, Tesla V100)
Measured on a real Earth-height world (`Y -64..1455`, partial ~34% coverage within 512-chunk radius, 1,624 sections / 788 L4 roots, `vanilla = 8`, `Voxy = 16`):

| Scenario | First Section / Publish | All L4 Published | All Sections Published | Wire Payload | Server MSPT (median) |
| --- | ---: | ---: | ---: | ---: | ---: |
| Cold start (`2 MiB/s`) | 226 / 329 ms | **3.18 s** | **7.05 s** | **2.33 MiB** | 0.47 ms |
| Warm reconnect (cache hit) | — / 646 ms | 6.81 s | 10.55 s | **0 B** | 0.72 ms |
| Throttled single player (`128 KiB/s`) | 208 / 310 ms | 8.74 s | 18.94 s | 2.34 MiB | 0.46 ms |
| 2 players sharing `256 KiB/s` | 240 / 321 ms | 10.03 s | 20.01 s | 2.34 MiB each | 0.62 ms |

### Compression & Scale
- **Storage (`pure_shell` 6-block default)**: ~`420 KiB` per full region compacted (~`10.25 MiB` for 25 regions / 23,109 full chunks)—a **59.7%** reduction over the 16-block conservative surface mode and **~20× smaller** than raw `.mca` files.
- **Off-thread speedup**: Moving 512-chunk view planning off the server thread cut main-thread planning time by **95.1%** (`6.37 ms → 0.31 ms` median); 4 analysis workers achieved **2.59×** batch throughput over single-threaded processing.
- **Multiplayer fairness (offline 20 TPS scheduler replay, 512 radius)**: 20 simultaneous cold starts sharing `8 MiB/s` completed all L4 roots in `12.5 s` and all sections in `18.35 s` (Jain fairness index `0.9999`, tick P95 `0.34 ms`).

---

## Good to Know

- **Surface shell trade-off**: The default 6-block `pure_shell` mode folds sealed underground caves and deep rock into solid stone to maximize speed and storage savings. If you want deeper cave openings and overhangs preserved, set `surfaceProfile = conservative` (`surfaceDepth = 16`) or disable `surfaceMode` for full 3D, then restart (each sampling mode uses its own isolated `.mv` database file).
- **Terrain visibility**: VoxyStream streams stored surface terrain within the configured radius. Servers relying on hidden bases, fog-of-war exploration, or strict anti-xray should evaluate whether distant LOD streaming fits their gameplay.
- **Linux native Zstd**: Automatically uses system `libzstd.so.1` via Java 25 FFM when available (add `--enable-native-access=ALL-UNNAMED` to avoid JVM warnings), and falls back cleanly to pure-Java Zstd otherwise.

---

## Building from Source

1. Install Java 25.
2. Place a legally obtained `voxy-0.2.18-beta-26.1.2.jar` into `libs/` (compile-only for the client source set; never bundled into the output JAR).
3. Build and run the full test suite + server isolation audit:
   ```bash
   ./gradlew check jar
   ```
4. Output JAR: `build/libs/voxy-lod-sync-0.4.0.jar`.

---

## License

Licensed under the **[MIT + No Capture License (MITNC-1.1)](LICENSE)** *(source-available, non-OSI)*.

Free for individuals, researchers, open-source projects, and commercial use—while excluding AI labs (and their controlled groups) that train on public works yet impose asymmetric research restrictions or VIP-only gating on frontier capabilities. Regular developers using third-party AI tools for their own work are unaffected.
