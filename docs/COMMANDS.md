# Commands & Configuration

All `/voxylod` commands require operator permission (`LEVEL_GAMEMASTERS`) and work from both in-game chat and server console / RCON.

## Commands

### Selection & Prewarming (Chunky-style)

Radius accepts raw blocks (`4096`), chunks (`256c`), or regions (`8r`, where `1r = 512` blocks).

| Command | Description |
| --- | --- |
| `/voxylod world <dimension>` | Set the target dimension (`minecraft:overworld`, `minecraft:the_nether`, `minecraft:the_end`, or custom). |
| `/voxylod center [x z]` | Set the selection center (defaults to the caller's current position). |
| `/voxylod spawn` | Set the center to the selected world's spawn point. |
| `/voxylod radius <value>` | Set selection radius (`blocks`, `Nc`, or `Nr`). |
| `/voxylod shape <square\|circle>` | Choose square (Chebyshev) or circular (Euclidean) region filtering. |
| `/voxylod selection` | Show the active selection and count matching existing `.mca` files on disk. |
| `/voxylod start` | Start prewarming the current selection (read-only; never generates chunks). |
| `/voxylod pause` | Pause the active prewarm task. |
| `/voxylod continue` / `resume` | Resume a paused prewarm task. |
| `/voxylod cancel` | Cancel the active prewarm task. |
| `/voxylod progress` | Show percentage, regions/columns scanned, speed (cps), ETA, store size, and MSPT. |
| `/voxylod quiet <0..3600>` | Set periodic progress log interval in seconds (`0` disables periodic logging). |
| `/voxylod silent` | Toggle silent mode for progress logs. |

### Monitoring & Storage

| Command | Description |
| --- | --- |
| `/voxylod status [raw]` | Show server LOD summary (`raw` outputs compact `key=value` for scripts). |
| `/voxylod players` | List active subscriptions (dimension, radius, frames sent, wire bytes, queue, writability). |
| `/voxylod persist info` | Show active database path, sampling profile, file size, free disk space, and guard state. |
| `/voxylod persist flush` | Queue an asynchronous database flush. |
| `/voxylod persist compact-next-restart` | Schedule database compaction on the next server startup. |
| `/voxylod help` | Print in-game command summary. |

### Live Configuration

Changes are validated, atomically written to `config/voxystream.json`, and either applied immediately (**Hot**) or flagged as **Restart**.

| Command | Description |
| --- | --- |
| `/voxylod config list [filter]` | List all options with current values and `[hot]` / `[restart]` tags. |
| `/voxylod config get <key>` | Show saved value, active value, default, valid range, and reload mode. |
| `/voxylod config set <key> <value>` | Update and persist an option. |
| `/voxylod config reset <key>` | Reset an option back to its default. |
| `/voxylod config reload` | Reload `config/voxystream.json` from disk and apply hot changes. |

### Client Diagnostics

| Command | Description |
| --- | --- |
| `/voxylodclient diag` | Inspect connection state, negotiated radius, received sections, cache hits, and errors. |
| `/voxylodclient treecheck` | Run the built-in CPU octree integrity check. |

---

## Configuration Reference (`config/voxystream.json`)

### Bandwidth & Streaming

| Key | Default | Valid Range | Reload |
| --- | --- | --- | --- |
| `globalBytesPerSecond` | `8388608` | `65536..268435456` | Hot |
| `globalBurstBytes` | `1048576` | `131072..16777216` | Hot |
| `bytesPerSecond` | `2097152` | `16384..67108864` | Hot |
| `burstBytes` | `262144` | `131072..16777216` | Hot |
| `maxBatchBytes` | `98304` | `4096..126976` | Hot |
| `maxStreamRadius` | `512` | `1..1024` | Hot |
| `minRingAnchor` | `8` | `0..32` | Hot |
| `clientManifestLimit` | `12288` | `128..32768` | Restart |
| `clientCacheMaxBytes` | `536870912` | `0..1099511627776` | Hot *(client local)* |

### Surface Sampling & Compression

| Key | Default | Valid Range | Reload |
| --- | --- | --- | --- |
| `surfaceMode` | `true` | `true` / `false` | Restart |
| `surfaceProfile` | `pure_shell` | `pure_shell` / `conservative` | Restart |
| `surfaceDepth` | `6` | `4..128` | Restart |
| `normalizeVisualPalette` | `true` | `true` / `false` | Restart |
| `cullFarInterior` | `true` | `true` / `false` | Hot |
| `cullInteriorAllLevels` | `true` | `true` / `false` | Hot |
| `simplifyFarLight` | `true` | `true` / `false` | Hot |
| `zstdLevel` | `9` | `1..9` | Hot |
| `persistRootViews` | `true` | `true` / `false` | Hot |

### Prewarming & Live Capture

| Key | Default | Valid Range | Reload |
| --- | --- | --- | --- |
| `liveCaptureEnabled` | `true` | `true` / `false` | Hot |
| `chunkSamplesPerTick` | `8` | `1..64` | Hot |
| `autoPrewarmEnabled` | `false` | `true` / `false` | Hot |
| `prewarmWhenPlayersOnline` | `true` | `true` / `false` | Hot |
| `prewarmDimension` | `minecraft:overworld` | `namespace:path` | Hot |
| `prewarmOrder` | `recent` | `recent` / `center` | Hot |
| `prewarmCenterX` | `0` | `-30000000..30000000` | Hot |
| `prewarmCenterZ` | `0` | `-30000000..30000000` | Hot |
| `prewarmMaxRegions` | `64` | `1..4096` | Hot |
| `prewarmIdleChunksPerSec` | `32` | `1..256` | Hot |
| `prewarmOnlineChunksPerSec` | `4` | `1..256` (`<= idle`) | Hot |
| `prewarmMaxLivePending` | `0` | `0..8192` | Hot |
| `prewarmMaxMspt` | `25.0` | `1..100` | Hot |
| `playerFollowPrewarmEnabled` | `true` | `true` / `false` | Hot |
| `playerFollowRegionRadius` | `2` | `0..8` | Hot |
| `playerFollowMaxRegionsPerPlayer` | `16` | `1..64` | Hot |

### Storage, Memory & Threading

| Key | Default | Valid Range | Reload |
| --- | --- | --- | --- |
| `persistenceEnabled` | `true` | `true` / `false` | Restart |
| `maxStoreBytes` | `2147483648` | `0..1099511627776` | Hot |
| `minFreeDiskBytes` | `16106127360` | `0..Long.MAX_VALUE` | Hot |
| `persistFlushSeconds` | `10` | `1..300` | Hot |
| `persistCommitBatch` | `128` | `1..4096` | Hot |
| `compactStoreOnStartup` | `false` | `true` / `false` | Hot *(next startup)* |
| `l0HotLimit` | `128` | `0..4096` | Restart |
| `coarseCacheLimit` | `8192` | `256..65536` | Restart |
| `hotGridLimit` | `2048` | `1..32768` | Restart |
| `blobCacheLimit` | `8192` | `64..65536` | Restart |
| `planWorkers` | `2` | `1..8` | Restart |
| `analysisWorkers` | `4` | `1..16` | Restart |
| `readWorkers` | `2` | `1..8` | Restart |
