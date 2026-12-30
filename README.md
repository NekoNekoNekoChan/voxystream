# VoxyStream

[![Minecraft](https://img.shields.io/badge/Minecraft-1.21.9%20~%2026.3-brightgreen.svg)](https://www.minecraft.net/)
[![Loader](https://img.shields.io/badge/Fabric-0.18.4+-blue.svg)](https://fabricmc.net/)
[![Java](https://img.shields.io/badge/Java-21%20%2F%2025-orange.svg)](https://adoptium.net/)
[![License: MITNC-1.1](https://img.shields.io/badge/License-MITNC--1.1-red.svg)](LICENSE)

**Server-side distant terrain streaming for [Voxy](https://modrinth.com/mod/voxy).**

Voxy renders massive distances on the client, but on a multiplayer server players normally only see chunks they have personally visited. **VoxyStream** bridges that gap: the server pre-processes existing world terrain into a compact multi-resolution LOD pyramid and streams it directly to Voxy clients—coarse horizons first, then refining toward the player.

![VoxyStream — Sunrise over a river valley](docs/images/banner-dawn.png)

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

## Bandwidth & Comparisons

### 1. VoxyStream vs. Vanilla Chunk Streaming

Measured on a real Earth-height overworld (`Y -64..1455`, ~`9.75 KiB/chunk` vanilla compressed average from the same 25-region `.mca` sample; warm reconnects send **0 B** of section bodies via content-addressed client caching):

| Coverage Area | Vanilla Chunk Streaming *(est.)* | VoxyStream (`pure_shell`, 6-block) | Reduction |
| --- | ---: | ---: | ---: |
| 9 regions (~9,216 chunks, cold start) | ~88 MiB | **0.86 MiB** *(measured: 897 KiB)* | **~100×** |
| 25 regions (23,109 full chunks, 2 views) | ~220 MiB | **1.89 MiB** *(measured: 1,978 KiB)* | **~116×** |
| 256-chunk radius circle (~206k chunks) | ~1.91 GiB | **~1.6–1.9 MiB** *(scaled from M5)* | **~1,000×** |
| 512-chunk radius circle (~824k chunks) | ~7.66 GiB | **~3.5–4.0 MiB** *(scaled from M5)* | **~2,000×** |
| Server disk storage (11,418-region world) | 54.84 GiB (`.mca`) | **~4.57 GiB** *(compacted extrap.)* | **~12×** |

### 2. Sampling Profile Impact (Same 25-Region Terrain)

Every profile is selectable in `config/lodsync.json` (each uses its own isolated `.mv` database):

| Profile (`surfaceMode` / `surfaceProfile` / `surfaceDepth`) | Cold Start Wire | 2-Spot Total Wire | Compacted Disk / Region | Notes |
| --- | ---: | ---: | ---: | --- |
| Full 3D (`surfaceMode = false`) | 3.30 MiB | 6.44 MiB | 1,892 KiB | Preserves full underground caves |
| Conservative (`true` / `conservative` / `16`) | 2.01 MiB (-39%) | 4.15 MiB (-36%) | 1,042 KiB | Keeps cave mouths & deep overhangs |
| **`pure_shell` (`true` / `pure_shell` / `6`, default)** | **0.86 MiB (-74%)** | **1.89 MiB (-71%)** | **420 KiB** | Best bandwidth & storage; enables high cross-section hash dedup (729/2,149 cache hits even on cold run) |

### 3. Bandwidth & Multiplayer Scaling (`v0.4.0`)

**Live client–server tests** (loopback TCP, Tesla V100, `vanilla = 8`, `Voxy = 16`, negotiated radius `512`, real Earth world with ~34% local coverage = 1,624 sections / 788 L4 roots):

| Setting / Scenario | First Publish | All L4 Published | All Sections Published | Wire Payload | Server MSPT (median) |
| --- | ---: | ---: | ---: | ---: | ---: |
| Default cold start (`2 MiB/s`) | 329 ms | **3.18 s** | **7.05 s** | **2.33 MiB** | 0.47 ms |
| Warm reconnect (client cache hit) | 646 ms | 6.81 s | 10.55 s | **0 B** | 0.72 ms |
| Tight per-player cap (`128 KiB/s`) | 310 ms | 8.74 s | 18.94 s | 2.34 MiB | 0.46 ms |
| 2 players sharing `256 KiB/s` | 321 ms | 10.03 s | 20.01 s | 2.34 MiB each | 0.62 ms |

**Multiplayer & low-bandwidth scheduler stress tests** (20 TPS virtual-clock replay of full-coverage `512`-radius conservative frames = 3,015 sections / `7.13 MiB` cold payload per player; time = last player finished):

| Radius & Load | Global Cap | Per-Player Cap | All L4 Sent | All Sections Sent | Per-Player Avg Rate | Jain Fairness |
| --- | ---: | ---: | ---: | ---: | ---: | ---: |
| 256, 1 player (cold) | 8 MiB/s | 2 MiB/s | 0.75 s | 2.10 s | — | — |
| 512, 1 player (cold) | 8 MiB/s | 2 MiB/s | 2.65 s | 4.00 s | — | — |
| 512, 1 player (low BW) | 8 MiB/s | 64 KiB/s | 75.00 s | 114.40 s | ~64 KiB/s | — |
| 512, 1 player (low BW) | 8 MiB/s | 128 KiB/s | 37.45 s | 57.05 s | ~128 KiB/s | — |
| 512, 10 players | 2 MiB/s | 2 MiB/s | 24.25 s | 36.35 s | 209.0 KiB/s | 0.99999 |
| 512, 20 players | 8 MiB/s | 2 MiB/s | 12.50 s | 18.35 s | 411.1 KiB/s | 0.99990 |
| 512, 20 players | 2 MiB/s | 2 MiB/s | 49.00 s | 73.30 s | 103.5 KiB/s | 1.00000 |
| 512, 50 players (extreme) | 512 KiB/s | 256 KiB/s | 494.00 s | 741.80 s | 10.3 KiB/s | ~1.00000 |

> **Off-thread CPU impact**: Moving 512-chunk view planning off the server thread cut main-thread planning time by **95.1%** (`6.37 ms → 0.31 ms` median; 20-player scheduling tick P95 `0.14–0.34 ms`), and 4 analysis workers achieved **2.59×** batch throughput over single-threaded processing.

### 4. How It Compares to Other Server-Side LOD Approaches

Different server LOD tools make very different trade-offs in wire format, streaming order, and bandwidth control:

| Approach | What Goes Over the Wire | Fill Order | Bandwidth & Flow Control | Server Dependencies & Trade-Offs |
| --- | --- | --- | --- | --- |
| **VoxyStream** *(this mod)* | Pre-mipped L1–L4 pyramid (`pure_shell` 6-block + Format 3 Zstd); **0 B** bodies on cache hit | **Coarse-first** (L4 skyline in seconds, then L3 → L2 → L1 by gaze) | Global cap + per-player token bucket, round-robin 2:1 coarse priority, Netty backpressure | **Zero Voxy/Sodium/LWJGL on server**; read-only prewarm (never runs worldgen); folds deep caves by default |
| **Chunk-forwarding / L0-push Voxy mods** *(e.g. raw chunk-section pushers or spiral voxel pushers)* | Full chunk sections or un-pyramided voxel packets sent outward for clients to ingest | Near-to-far spiral or on-chunk-gen push | Typically tick/packet-count caps (`sections/tick`); bursts easily with multiple players or live worldgen | Simple mental model and keeps full block data, but wire cost scales steeply with radius (`O(r²)` at L0) and horizons fill last |
| **Distant Horizons (Server-Side)** | Server-generated DH LOD columns stored in SQLite | Near-to-far sync-on-load | Per-player & global KB/s caps (official wiki default: `500 KB/s` per player, ~5–10 LODs/s in vanilla worlds) + optional adaptive throttling | Mature ecosystem with server-side distant worldgen, but requires DH on both ends (different renderer from Voxy), heavier server CPU during distant gen, and multi-GB client SQLite caches for large radii |
| **Vanilla Chunk Streaming** | Full playable chunks (`~8–11 KiB/chunk`) | Near-to-far | Server view-distance cap only | Required for gameplay & physics, but unusable beyond ~32–64 chunks (`~7.7 GiB` for 512 radius) |

---

## Requirements & Version Matrix

All releases ship as a single universal JAR—drop the matching file for your Minecraft version into `mods/` on both the dedicated server and Voxy clients (`1.21.x` uses standard Java 21; `26.x` uses Java 25).

| Minecraft | Release Artifact (`v0.4.1`) | Branch | Java | Fabric Loader / API | Supported Voxy Builds *(client optional)* |
| --- | --- | --- | --- | --- | --- |
| `1.21.9` – `1.21.10` | `voxy-lod-sync-0.4.1+mc1.21.10.jar` | `mc1.21.10` | `21+` | `0.18.4+` / `0.134.1+` | `0.2.9-alpha` *(rec., Sodium `0.7.3`)*, `0.2.6-alpha`, `0.2.5-alpha` |
| `1.21.11` | `voxy-lod-sync-0.4.1+mc1.21.11.jar` | `mc1.21.11` | `21+` | `0.18.4+` / `0.141.7+` | `0.2.16-beta` *(rec., Sodium `0.8.11`)*, `0.2.15-beta`, `0.2.13-alpha`, `0.2.12-alpha`, `0.2.11-alpha` |
| `26.1` – `26.1.2` (`~26.1`) | `voxy-lod-sync-0.4.1.jar` | `main` | `25+` | `0.18.4+` / `0.144.0+` | `0.2.18-beta` *(rec.)*, `0.2.16-beta`, `0.2.15-beta`, `0.2.14-alpha` |
| `26.2` (`~26.2`) | `voxy-lod-sync-0.4.1+mc26.2.jar` | `mc26.2` | `25+` | `0.18.4+` / `0.161.2+` | `0.2.19-beta` *(rec., Sodium `0.9.2`)*, `0.2.18-beta`, `0.2.17-beta`, `0.2.17-alpha` |
| `26.3` (`~26.3`) | `voxy-lod-sync-0.4.1+mc26.3.jar` | `mc26.3` | `25+` | `0.19.3+` / `0.170.0+` | `0.2.21-beta` *(rec., Sodium `0.9.4`)*, `0.2.20-beta` *(Sodium `0.9.2`)* |

> **Notes**: Mod ID is `lodsync`. On `26.1` / `26.1.1`, Voxy supports `0.2.14-alpha` and `0.2.15-beta`; on `26.1.2`, all four builds are supported. `26.4` is pending an official Voxy release.

---

## Quick Start

1. Drop `voxy-lod-sync-0.4.1.jar` into `mods/` on your dedicated server and on any client running Voxy.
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

## Recommended Bandwidth Presets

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
4. Output JAR: `build/libs/voxy-lod-sync-0.4.1.jar`.

---

## License

Licensed under the **[MIT + No Capture License (MITNC-1.1)](LICENSE)** *(source-available, non-OSI)*.

Free for individuals, researchers, open-source projects, and commercial use—while excluding AI labs (and their controlled groups) that train on public works yet impose asymmetric research restrictions or VIP-only gating on frontier capabilities. Regular developers using third-party AI tools for their own work are unaffected.
