# VoxyStream

[![License: MITNC-1.1](https://img.shields.io/badge/License-MITNC--1.1-red.svg)](LICENSE)

**Server-side LOD streaming & synchronization for Voxy** · Minecraft 26.1.2 · Fabric · Java 25 · `v0.4.0`

> 模组 ID：`lodsync`（开发代号 `voxy-lod-sync`，当前 `0.4.0` 通用包文件名为 `voxy-lod-sync-0.4.0.jar`）

让新加入的玩家在原地看到服务器已有的远山。服务端先发送覆盖范围最广的 L4，再按玩家位置逐步细化到 L3、L2、L1。客户端复用已验证的本地缓存，只请求缺少的正文。原版继续负责近处区块、碰撞和玩法。

![0.4.0 实拍，日出照亮河谷和山脊](debug_shots/RELEASE_040_DAWN.png)

*0.4.0 · Tesla V100 原生 1920×1080。原版视距 8，协商半径 512 区块，地形为局部覆盖。查看[同机位对照、近景来源和图库](SHOWCASE.md)。*

## 安装

| 位置 | 安装内容 |
|---|---|
| 专用服务器 | Minecraft 26.1.2、Java 25、Fabric Loader 0.19.3、Fabric API 0.155.2+26.1.2 和 `voxy-lod-sync-0.4.0.jar`。服务端无需 Voxy、Sodium 或 LWJGL。 |
| 想看远景的玩家 | 上述 Fabric 环境、同一份同步 JAR、受支持的 Voxy 及其客户端依赖。推荐已完成 0.4.0 真机验收的 0.2.18-beta，也支持指定 0.2.14-alpha 构建。 |
| 普通玩家 | 可按服务器原有要求加入。未协商的客户端没有 LOD 订阅或下行数据。 |

1. 把各端所需 JAR 放入各自的 `mods/`，移除重复版本。首次启动会生成 `config/lodsync.json`。
2. 服主执行 `/voxylod persist info` 检查数据库和空间。默认数据库上限 2 GiB，保留空闲 15 GiB。空间不足可能进入磁盘保护或只使用内存，预热需要可用的持久化库。
3. 已有存档可先预热出生点附近。新世界先正常探索或自行生成地形。预热只读取已存在且版本匹配的完整区块，不会生成新区块。
4. 玩家开启 Voxy 渲染，进入远程服务器后执行 `/voxylodclient diag`。检查 `connected=true`、`manifest`、`hits`、`awaiting` 和 `errors`。Voxy 的 `sectionRenderDistance` 为 8 或 16 时分别请求约 256 或 512 区块。实际范围还受服务器半径、地形覆盖和客户端堆容量影响。

### 首次预热

以下示例选择主世界共享出生点周围半径 4096 方块的圆形区域。选区由管理员共享，`start` 会替换当前任务。手动选区扫描全部匹配区域，自动和跟随模式另有区域数量限制。

```text
/voxylod world minecraft:overworld
/voxylod spawn
/voxylod radius 8r
/voxylod shape circle
/voxylod selection
/voxylod start
/voxylod progress
```

## 带宽怎么选

表中都是 LOD 应用层预算，单位为字节。请先给心跳、原版区块、其他模组和同机服务留出出口余量。全局限额由所有维度共享，突发桶允许短时间超过平均速率。

| 场景 | globalBytesPerSecond | globalBurstBytes | bytesPerSecond | burstBytes |
|---|---:|---:|---:|---:|
| 远程单人或宽带小服，发布默认 | 8388608 | 1048576 | 2097152 | 262144 |
| 10–20 人，共享 2 MiB/s | 2097152 | 262144 | 524288 | 131072 |
| 总预算 512 KiB/s | 524288 | 131072 | 131072 | 131072 |
| 每人最多 64 KiB/s | 1048576 | 131072 | 65536 | 131072 |

例如在窄带服执行以下命令。调低速率时可同时把半径改成 256，先减少远处根节点数量。

```text
/voxylod config set globalBytesPerSecond 524288
/voxylod config set globalBurstBytes 131072
/voxylod config set bytesPerSecond 131072
/voxylod config set burstBytes 131072
/voxylod config set maxStreamRadius 256
/voxylod players
```

- 带宽按可写连接轮转。握手和 L4/L3 任务的分配权重为 2，细化为 1。单人和全局令牌都足够才发送，遇到通道背压暂停该连接。全局速率合法范围为 65536–268435456，两个突发桶最小均为 131072。
- 玩家在**自己电脑**的 `config/lodsync.json` 设置 `clientCacheMaxBytes`，默认 536870912，改文件后重启客户端。所有服务器和维度共享这个额度。设为 0 会停用磁盘读写，已有文件保留。游戏关闭后可清理 `voxy-lod-sync/cache/v2/`。此配置只管理同步缓存，不限制 Voxy 自己的数据库。
- 大世界先检查 `maxStoreBytes` 和 `minFreeDiskBytes`。默认使用主世界六格 `pure_shell`，更看重洞口和悬挑可设 `surfaceProfile=conservative`、`surfaceDepth=16` 后重启。采样策略改变会使用独立库，需要重新采集并为两份数据库预留空间。

## 命令速查

`/voxylod` 需要游戏管理员权限。半径默认单位为方块，`c` 表示区块，`r` 表示 512 方块。

| 用途 | 子命令 |
|---|---|
| 选区 | `world <维度>`、`center [x z]`、`spawn`、`radius <数值>`、`shape square`、`shape circle`、`selection` |
| 扫描 | `start`、`pause`、`continue` 或 `resume`、`cancel`、`progress` |
| 日志 | `quiet <0–3600>` 设置秒数，0 关闭周期日志。用 `silent` 切换静默。 |
| 诊断 | `status [raw]`、`players`、`persist info`、`persist flush`、`persist compact-next-restart` |
| 配置 | `config list [筛选词]`、`config get <键>`、`config set <键> <值>`、`config reset <键>`、`config reload` |
| 旧命令 | `prewarm start [x z radiusChunks]`、`prewarm status`、`prewarm pause`、`prewarm resume`、`prewarm cancel` |

`config get` 显示默认值、范围与生效方式。[全部 47 项](bench/m8/config-table.md)中，压实开关仅启动时执行，开启后每次启动都可能压实。若只想执行一次，下次开服后重置该项。配置命令只改本机，无法替远程玩家设置缓存。

## 性能参考

### 0.4.0 真机实测

2026-12-28，独立 Fabric 服与 V100 上的 Voxy 0.2.18-beta 通过回环 TCP 连接。原版视距 8，Voxy 16，协商半径 512 区块。出生点附近共发布 1,624 个键，其中 L4 为 788 个。下表从 HELLO 起计，发布指客户端提交远景，未计 GPU 最终绘制。每组一次。

| 场景 | 首正文 / 首发布 | L4 全发布 | 全部发布 | 正文帧 / 缓存命中 | 压缩正文 | 平滑 MSPT 中位数 |
|---|---:|---:|---:|---:|---:|---:|
| 冷启动，默认 2 MiB/s | 226 / 329 ms | 3.179 s | 7.052 s | 1,304 / 320 | 2,447,672 B | 0.467 ms |
| 热重连，同一机位 | 无 / 646 ms | 6.813 s | 10.549 s | 0 / 1,624 | 0 B | 0.715 ms |
| 冷启动，个人 128 KiB/s | 208 / 310 ms | 8.740 s | 18.944 s | 1,498 / 126 | 2,458,386 B | 0.464 ms |
| 双人共享 256 KiB/s，取较晚者 | 240 / 321 ms | 10.025 s | 20.013 s | 各 1,497 / 127 | 各 2,458,277 B | 0.621 ms |

热重连省掉了正文传输，但本次全发布更慢。空目录也会因相同内容复用而命中。限流时记录到移动和两次心跳，客户端采样 9–22 FPS。五次客户端末态均为 `errors=0 fallback=0`，仍有 Voxy 节点警告。已通过 RCON 核验状态、持久化、选区、玩家和配置命令，包括两项全局限额的热改、重载和非法值拒绝。

**样本范围**　512 半径内约 34.0% 的区块有来源记录。未提供原版 MCA，临时服近景从同库 L1 展开。数据只适用于这份局部地形和回环链路。详见[实测、MSPT 与限制](RELEASE_AUDIT_REPORT.md)和[证据与复核](bench/m8/gpu/README.md)。

### 离线调度器回放

下面是 0.4.0 调度器回放历史地形帧长度的结果。虚拟 20 TPS，按 LOD 应用层计费，时间取最后一名玩家的发送完成时刻。正文到达、解码、磁盘读取与 GPU 显示还需要时间。

| 半径与负载 | L4 发完 | 全部发完 | 每人压缩正文 |
|---|---:|---:|---:|
| 256 单人，2 MiB/s | 0.75 s | 2.10 s | 3,856,660 B |
| 512 单人，2 MiB/s | 2.65 s | 4.00 s | 7,480,711 B |
| 512 单人，128 KiB/s | 37.45 s | 57.05 s | 7,480,711 B |
| 512，20 人共享 8 MiB/s | 12.50 s | 18.35 s | 7,480,711 B |
| 512，20 人共享 2 MiB/s | 49.00 s | 73.30 s | 7,480,711 B |

假设全部缓存命中，256 和 512 半径的正文均为 0 B，清单等仍需约 75 和 116 KiB。这组回放采用 M5 保守地表平铺样本。另一次[历史六格壳层实验](PURE_SURFACE_REPORT.md)中，25 个区域、23,109 个完整区块的整理后数据库约 10.25 MiB，首处实发正文 897,122 B。地貌、覆盖范围、缓存命中和写入碎片都会改变结果。完整口径见[审计与基准报告](RELEASE_AUDIT_REPORT.md)。

## 升级与限制

- 0.2.0、0.3.0 和 0.4.0 沿用 `lodsync:up_v2`、`lodsync:down_v2` 和 schema 3。升级前正常关服并备份世界和配置。保留 `world/lodsync/lod_v2-pureshell6-visual.mv` 原名。回退时恢复对应 JAR 和配置。不要将旧 schema 2 文件改名混用。
- 客户端桥接按版本和 commit 双重检查，详见 [OptionalVoxy](src/client/java/dev/lodsync/client/OptionalVoxy.java#L9)。未知构建不会启用同步。集成单人世界默认不建立远程订阅。
- 远景采样会损失地下、洞口、悬挑及部分光照细节。服务端会向已协商玩家透露覆盖范围内的地形，隐藏基地、迷雾探索或反透视服务器应先评估这一点。
- 大半径会消耗客户端堆与显存。出现卡顿先减小半径，检查 `queued`、`writable`、`diskGuard` 和 `failed`。Linux 可用系统 libzstd 时优先原生编码，不可用时回退内置 Java 编码器。

## English quick start

Install the same 0.4.0 JAR on the Fabric dedicated server and participating clients. Use Minecraft 26.1.2, Java 25, Loader 0.19.3 and Fabric API 0.155.2+26.1.2. Only rendering clients need a supported Voxy build and its dependencies. Other players can join without subscribing.

Start with `/voxylod persist info`, select a generated area, then run `/voxylod start` and `/voxylod progress`. Check `/voxylodclient diag` in game. The default server budget is 8 MiB/s shared and 2 MiB/s per connection. The local download cache defaults to 512 MiB. The first table measures local TCP sessions with partial terrain coverage. The second replays packet sizes at 20 simulated ticks per second. Neither measures time to a rendered frame.

## 从源码构建

使用 Java 25 和 Gradle Wrapper。将合法取得的 Voxy beta 编译依赖放在 `libs/voxy-0.2.18-beta-26.1.2.jar`。依赖已缓存时执行 `./gradlew --offline check jar --rerun-tasks`。产物为 `build/libs/voxy-lod-sync-0.4.0.jar`。Voxy 只供客户端编译，发布包不附带 Voxy。

## 许可协议 / License

本项目采用 **[MIT + No Capture License (MITNC-1.1)](LICENSE)**（Source-Available，非 OSI 认证开源协议）。

- 对所有个人、开发者、科研人员、商业与开源项目保持完整 MIT 自由度（使用、修改、分发、商用均可）。
- 明确排除利用公开知识训练大模型却对公众施加不对等研究限制或 VIP 能力封锁的 AI 实验室及其受控关联方（包括抓取、训练、蒸馏与评测）。
- 普通用户将本项目用于任何第三方 AI 工具的个人开发工作流不受限制。
