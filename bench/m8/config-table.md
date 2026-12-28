| 配置项 | 默认值 | 合法值 | 配置快照 |
|---|---|---|---|
| `analysisWorkers` | `4` | 1..16 | 重启 |
| `autoPrewarmEnabled` | `false` | true / false | 热 |
| `blobCacheLimit` | `8192` | 64..65536 | 重启 |
| `burstBytes` | `262144` | 131072..16777216 | 热 |
| `bytesPerSecond` | `2097152` | 16384..67108864 | 热 |
| `chunkSamplesPerTick` | `8` | 1..64 | 热 |
| `clientCacheMaxBytes` | `536870912` | 0..1099511627776 | 热 |
| `clientManifestLimit` | `12288` | 128..32768 | 重启 |
| `coarseCacheLimit` | `8192` | 256..65536 | 重启 |
| `compactStoreOnStartup` | `false` | true / false | 热 |
| `cullFarInterior` | `true` | true / false | 热 |
| `cullInteriorAllLevels` | `true` | true / false | 热 |
| `globalBurstBytes` | `1048576` | 131072..16777216 | 热 |
| `globalBytesPerSecond` | `8388608` | 65536..268435456 | 热 |
| `hotGridLimit` | `2048` | 1..32768 | 重启 |
| `l0HotLimit` | `128` | 0..4096 | 重启 |
| `liveCaptureEnabled` | `true` | true / false | 热 |
| `maxBatchBytes` | `98304` | 4096..126976 | 热 |
| `maxStoreBytes` | `2147483648` | 0..1099511627776 | 热 |
| `maxStreamRadius` | `512` | 1..1024 | 热 |
| `minFreeDiskBytes` | `16106127360` | 0..9223372036854775807 | 热 |
| `minRingAnchor` | `8` | 0..32 | 热 |
| `normalizeVisualPalette` | `true` | true / false | 重启 |
| `persistCommitBatch` | `128` | 1..4096 | 热 |
| `persistFlushSeconds` | `10` | 1..300 | 热 |
| `persistRootViews` | `true` | true / false | 热 |
| `persistenceEnabled` | `true` | true / false | 重启 |
| `planWorkers` | `2` | 1..8 | 重启 |
| `playerFollowMaxRegionsPerPlayer` | `16` | 1..64 | 热 |
| `playerFollowPrewarmEnabled` | `true` | true / false | 热 |
| `playerFollowRegionRadius` | `2` | 0..8 | 热 |
| `prewarmCenterX` | `0` | -30000000..30000000 | 热 |
| `prewarmCenterZ` | `0` | -30000000..30000000 | 热 |
| `prewarmDimension` | `minecraft:overworld` | namespace:path | 热 |
| `prewarmIdleChunksPerSec` | `32` | 1..256 | 热 |
| `prewarmMaxLivePending` | `0` | 0..8192 | 热 |
| `prewarmMaxMspt` | `25.0` | 1..100 | 热 |
| `prewarmMaxRegions` | `64` | 1..4096 | 热 |
| `prewarmOnlineChunksPerSec` | `4` | 1..256 (<= prewarmIdleChunksPerSec) | 热 |
| `prewarmOrder` | `recent` | recent / center | 热 |
| `prewarmWhenPlayersOnline` | `true` | true / false | 热 |
| `readWorkers` | `2` | 1..8 | 重启 |
| `simplifyFarLight` | `true` | true / false | 热 |
| `surfaceDepth` | `6` | 4..128 | 重启 |
| `surfaceMode` | `true` | true / false | 重启 |
| `surfaceProfile` | `pure_shell` | pure_shell / conservative | 重启 |
| `zstdLevel` | `9` | 1..9 | 热 |
