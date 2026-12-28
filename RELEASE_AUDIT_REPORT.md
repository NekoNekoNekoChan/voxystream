# M8 发布审计 · Voxy LOD Sync 0.4.0

2026-12-27 UTC · Minecraft 26.1.2 · Java 25.0.2 · Fabric Loader 0.19.3 · Fabric API 0.155.2+26.1.2

**结论为可交付发布候选。** 84 项单测全部通过，独立 Fabric GameTest 2/2，通过 1,262 个非客户端类的隔离检查。两个旧版本都完成了数据库双向回读。2026-12-28 追加 V100 独立服真机测试，覆盖 RCON、单人及双人回环 TCP。10–50 人仍为离线回放，尚无公网、真实丢包或 GPU 首像素测量。

| 交付物 | 位置 |
|---|---|
| 通用 JAR | [build/libs/voxy-lod-sync-0.4.0.jar](build/libs/voxy-lod-sync-0.4.0.jar) |
| 绝对路径 | `build/libs/voxy-lod-sync-0.4.0.jar` |
| SHA-256 | `f61eef53366a51315d7b7cc3ea3cecb4aa061d67fc89257adcff9204bebdfd5b` |
| 服主与玩家 | [README](README.md) · [展示图](SHOWCASE.md) · [配置表](bench/m8/config-table.md) |
| 复现与核验 | [运行方法](bench/m8/README.md) · [构建](bench/m8/check.log) · [测试](bench/m8/junit.log) · [性能](bench/m8/bench.log) · [兼容](bench/m8/abi.log) |

## 1. 风险判定与处理

P0 指可直接造成服务不可用或持久数据严重损失的已证实问题。P1 指正常负载下可触发的饥饿、资源失控、同步中断或状态丢失。P2 指诊断、降级和少见边界。未发现有证据支持的 P0。下表按独立成因归类，**7 项 P1 全部修复，4 项 P2 已处理**。行号均指本次交付源码，旧行为另标 0.3.0。

| 编号 | 证据与影响 | 处理与核验 |
|---|---|---|
| P1-1 | 0.3.0 `SyncMod:164` 逐客户端发包，`Subscription:64,193` 只扣个人令牌，HELLO 时直接发设置。多人总流量可随人数增长。 | [Outbound.tick/visit:14–58](src/main/java/dev/lodsync/server/Outbound.java#L14) 集中计费，稳定顺序加轮转起点，跨维共享。设置也走调度。20 人滑动区间、轮转和热降速测试通过。 |
| P1-2 | 0.3.0 `Subscription:174,216,238` 在任一 revision 或视角变化时丢弃结果，规划期间冻结清单。慢规划和持续变更可以导致零发布。 | [Job.call:168](src/main/java/dev/lodsync/server/Subscription.java#L168) 读取并发索引。[poll:221](src/main/java/dev/lodsync/server/Subscription.java#L221) 合并在途编辑和请求。首次冲突丢弃，持续冲突时允许邻近过渡结果，逐项复核当前哈希与子组，旧策略结果仍作废。阻塞规划、移动及连续 revision 同测通过。 |
| P1-3 | 0.3.0 `Subscription:46` 仅检查 Fabric 通道协商。网络拥堵时还可继续投递，挤压原版流量。 | [连接访问器](src/main/java/dev/lodsync/server/mixin/ListenerAccess.java#L7)和[通道访问器](src/main/java/dev/lodsync/server/mixin/ChannelAccess.java#L7) 对应本地 26.1.2 字节码的 protected Connection 和 private Channel。选人和[每次发送:254](src/main/java/dev/lodsync/server/Subscription.java#L254)都检查 active/writable，失败不出队、不扣费。EmbeddedChannel 切换可写位与订阅恢复均通过。 |
| P1-4 | 0.3.0 `Subscription:203,216–217,289–305` 每 tick 舍弃小数，控制包先消耗令牌，慢读只保护 L4/L3。多人分片若直接限每 tick 大小，大帧可能永远发不出。 | [transmit:294](src/main/java/dev/lodsync/server/Subscription.java#L294) 与 [sendBodies:419](src/main/java/dev/lodsync/server/Subscription.java#L419) 保留跨 tick 份额、轮换控制与正文，单帧可突破批目标。64/128 KiB/s、最大帧和另 19 个小帧流并发均通过。 |
| P1-5 | 0.3.0 `SyncMod:147–154` 不同 challenge 可无限重建订阅、重领突发。原有键与哈希校验有效，但合法 REQUEST 能反复重发。 | [Handshake.poll:10](src/main/java/dev/lodsync/server/Handshake.java#L10) 每连接一槽，2 秒内合并为最新值。重协商继承当前个人余额。[request:197](src/main/java/dev/lodsync/server/Subscription.java#L197) 每订阅每 tick 最多处理 32 批，校验会话、已公告键、哈希和失效状态，同键成功发送后 5 秒内抑制重放。测试覆盖 10,000 次 HELLO 与伪造请求。 |
| P1-6 | 0.3.0 `ClientSession:189–203,219–245` 按哈希判定旧任务，撤回后同哈希复现可能收下旧结果。队列满直接删除 pending，awaiting 无恢复窗口。INVALIDATE 后旧瓦片仍占内存而容量只数 manifest。 | [Downloads:11–60](src/client/java/dev/lodsync/client/Downloads.java#L11) 按任务身份核对，撤回清理所有状态，正文优先，在途窗口 256，60 秒重试复用原槽。[ClientSession.receive:172](src/client/java/dev/lodsync/client/ClientSession.java#L172) 计入保留槽，限制相同 challenge 的会话切换。10,000 次撤回重登、拥堵与超时测试通过。 |
| P1-7 | 0.3.0 `BlobCache:22–42` 按地址与维度落盘，没有全局淘汰。长时间探索可耗尽客户端磁盘。 | [Budget.scan/access:44–93](src/client/java/dev/lodsync/client/BlobCache.java#L44) 统一管理 v2，首次后台扫描按 mtime 排序，后续按访问顺序淘汰。跨服、重开、只读替身和禁用测试通过。 |
| P2-1 | 0.3.0 `Background:21` 是无界队列，正常运行没有“队满抛拒绝”这个前提。积压缺少硬上限，关闭期或改用有界队列后 `execute` 可能拒绝。 | [Background:15](src/main/java/dev/lodsync/server/Background.java#L15) 规划等待上限 128，每订阅单飞。[prepare:315](src/main/java/dev/lodsync/server/Subscription.java#L315) 捕获拒绝，清空 flight，延后重试，不在主线程执行规划。满队列和关闭期均测。 |
| P2-2 | 0.3.0 `SyncMod:77–83` 周期任务抛出一次运行时异常会取消后续调度。读坏行会频繁重投，回滚失败和关闭时未提交量不可见。 | [maintenance:80–95](src/main/java/dev/lodsync/server/SyncMod.java#L80) 捕获并告警。[LodStore.Table.request:360](src/main/java/dev/lodsync/server/LodStore.java#L360) 失败退避 10 秒，最多 4,096 条。[flush/close:474–518](src/main/java/dev/lodsync/server/LodStore.java#L474) 报告回滚与未提交量，finally 关库。 |
| P2-3 | 0.3.0 `DimensionCache:169,217` 两次检查之间若磁盘保护触发，已取出的列会静默消失。 | [tick:144–164,220–228](src/main/java/dev/lodsync/server/DimensionCache.java#L144) 写线程交回跳过的键，主线程在 future 完成后重新标记仍加载的列。只重新采样，不保留旧世界对象。 |
| P2-4 | 0.3.0 `SyncConfig:53–75` 单个字段结构错误会让整个配置退回默认，可能同时放宽管理员设置的限额。 | [read:65](src/main/java/dev/lodsync/SyncConfig.java#L65) 启动按字段容错，严格 reload 仍整份拒绝。验证无关非法字段不会改变有效配额。 |

### 线程和调度边界

- [SyncMod:159–219](src/main/java/dev/lodsync/server/SyncMod.java#L159) 在服务端 tick 收取完成结果、推进维度缓存、准备规划，再由全服唯一调度器发送。没有 HELLO 的玩家不建立订阅、不规划、无 LOD 下行。客户端 [ClientMod:6](src/client/java/dev/lodsync/client/ClientMod.java#L6) 与 [OptionalVoxy:14](src/client/java/dev/lodsync/client/OptionalVoxy.java#L14) 在版本检查后才安装桥接。全服 live 采集、跟随预热和玩家计数仍可运行，不能承诺整个模组对普通玩家绝对零 CPU 开销。
- 全局和个人桶按单调时间补充，分别截到各自 burst。固定配置下任一调度时间区间的计费上限为 `burst + rate × 秒数`。热改后按新上限截断，不重新灌满。声明的上限适用于 LOD 应用层，批头预留 32 B，每项 32 B 加子哈希或正文，设置预留 64 B 加每字符 3 B。TCP/IP、Minecraft 外层压缩和原版包另计。
- [Outbound:27–57](src/main/java/dev/lodsync/server/Outbound.java#L27) 每 tick 移动起点。可写且有工作的订阅按 2∶1 累积粗细份额，各自只有一次发送机会。余额可跨 tick 累积。已攒足个人份额、只差总桶的不可拆帧优先续发。通道恢复时继续原队列，可写性是发送前快照，不能保证 Netty 之后不发生拥塞。
- [StreamPlan.build:22](src/main/java/dev/lodsync/server/StreamPlan.java#L22) 先保留 L4，再按完整兄弟组细化。请求按当前计划顺序发送。已请求而未读到的粗层先等待，5 秒后或确认坏行退避时允许其他层继续。客户端缓存命中、异步解码、晚到请求和视角变更都可能影响实际到达次序。v2 没有逐层 ACK，不能推断客户端整层已经渲染。
- 平滑 MSPT 超过 40 或非有限时，单订阅规划间隔至少 20 tick，根预取与未命中读预算由 32 降至 4。读池队列至多 256，拒绝可重试。规划只接触并发元数据、私有 Rings 和不可变记录。单写线程负责贴片和提交，[Background.map:27](src/main/java/dev/lodsync/server/Background.java#L27) 在失败路径也等待全部分析任务结束。
- [ClientSession:61–65,223–260,281–307](src/client/java/dev/lodsync/client/ClientSession.java#L223) 两个解码线程，最多 128 项已提交未回收任务，完成队列 64。主线程每 tick 最多取 64 项，每项结束检查 3 ms。调色板映射和 Overlay 发布仍由客户端主线程负责，3 ms 不涵盖整次发布。断线、换维或渲染器换代时关闭旧执行器、释放旧 Overlay。渲染树及其 Mixin 未改。
- [BlobCache.load:94](src/client/java/dev/lodsync/client/BlobCache.java#L94) 按内容哈希验证、限长读取，临时文件原子替换。每个文件向上按 4 KiB 计费，实际文件系统元数据及 Voxy 自有库另计。只淘汰规范哈希路径下的 .zst。写入或清理异常后停止本进程缓存写入，网络解码仍可用。首次扫描的时间与内存随旧缓存文件数增长，外部并发修改在下次启动重扫。

### 存储、预热与运维

[数据库打开:173](src/main/java/dev/lodsync/server/LodStore.java#L173) 校验 schema、采样、mip 规则、维度高度及索引。schema 或采样不符拒绝打开，损坏或部分元数据不匹配可隔离到带时间戳的 `.corrupt`。文件锁、权限或空间失败时服务可回退内存。不要把损坏库改名覆盖新库。建议先停服保留现场，核对日志、磁盘和配置后从备份恢复，或用原存档重新预热。

[Table.stage:307](src/main/java/dev/lodsync/server/LodStore.java#L307) 在 H2 外暂存，单写线程一起写入正文、来源、索引和断点，commit、sync 后才发布。磁盘保护可在空间恢复或热调配额后重试；真正提交失败会置 failed，需排障并重启。突发断电可能丢失未提交批次。已测试损坏隔离、无悬空发布、限额、重开、根缓存回源和压实。没有实拔电源、填满真实文件系统或验证所有存储设备的掉电语义。

[compactSnapshot:118](src/main/java/dev/lodsync/server/LodStore.java#L118) 仅在启动且无投影积压时运行，等量副本外再预留 16 MiB，要求更小、同步、重开逐值相同后原子替换。热切投影走 [refresh:453](src/main/java/dev/lodsync/server/LodStore.java#L453) 分片，每表每次最多 8 项。旧权威帧继续可读，压缩等级只影响新编码。

[Prewarm.Control.gate:57](src/main/java/dev/lodsync/server/Prewarm.java#L57)、[permit:397](src/main/java/dev/lodsync/server/Prewarm.java#L397)、[scan:410–508](src/main/java/dev/lodsync/server/Prewarm.java#L410) 保留 8 次原地重试、已提交位图、提交前指纹核对和 live 优先。MSPT、live 积压、在线与空闲速率、最小剩余磁盘、库上限五项护栏均保留。预热线程等待写线程时不会持有游戏线程资源。[stop:104](src/main/java/dev/lodsync/server/SyncMod.java#L104) 先关闭订阅、取消预览与生产者，再排空读池、写线程、分析池和存储。底层磁盘永久阻塞仍可能延长关服时间。

[AdminCommands.register:35](src/main/java/dev/lodsync/server/AdminCommands.java#L35) 保留权限门、旧命令及选区。预览和计数在后台，回调切回服务端并核对选区会话。配置读写仍是管理员主动触发的同步小文件操作，慢盘可能造成单次停顿。RCON 可重复查询异步计数。建议限制管理员权限。

## 2. 配置核验

[完整清单](bench/m8/config-table.md)直接取自 [metadata:145](src/main/java/dev/lodsync/ConfigManager.java#L145)。44 旧项保持原默认和范围，新增 3 项。34 项更新运行时配置快照，13 项需要重启。逐项核对默认值、类型、上下界或枚举、越界拒绝和 reset 后重读，另测在线速率不得高于空闲速率。并未逐项在真人服务器上切换。

| 新配置 | 默认 B | 合法值 | 生效方式 |
|---|---:|---:|---|
| globalBytesPerSecond | 8388608 | 65536–268435456 | 所有维度合计，下一调度 tick，0 非法 |
| globalBurstBytes | 1048576 | 131072–16777216 | 全局令牌上限，下一调度 tick |
| clientCacheMaxBytes | 536870912 | 0–1099511627776 | 本地客户端建会话时读取，0 停用且保留已有文件。专用服命令不能改远端磁盘。 |

`compactStoreOnStartup` 更新配置后仅在下次启动执行。采样、线程数与关键容量固定到启动快照。自动预热参数调整不抢占正在运行的手动选区。日常用 `/voxylod config get <键>` 核对 saved 与 effective，`status` 查全局预算，`players` 查个人余额、可写性和排队数量。JSON 整体语法错误启动会告警并回退默认，热重载失败则保持原快照。旧字段缺失沿用默认。

## 3. 发布数据

### 0.4.0 真机实测 · 2026-12-28 UTC

独立 Fabric 专用服和 Tesla V100-SXM2-32GB 客户端通过 127.0.0.1 TCP 连接。Java 25.0.2、Loader 0.19.3、Fabric API 0.155.2+26.1.2、Sodium 0.9.1、Voxy 0.2.18-beta。客户端堆 5 GiB，原版视距 8，Voxy 16，握手半径 **512 区块**。固定机位为 (-1359646.5, 175, -640404.5)，朝向 -54° / 11°，C 中途短按前进。A、B、D1 为 1920×1080，C 为 1280×720，D2 为 960×540。服务端没有 Voxy、Sodium 或 LWJGL。[环境、日志与复核方法](bench/m8/gpu/README.md) · [逐项结果](bench/m8/gpu/results.log)

**覆盖核验**　提供的 742,219,776 B 副本成功加载。主世界高度 -64…1455，L1–L4 各 110375、19169、3901、876 节。按水平坐标去重只有 437 个 L4 根列。以出生区块为圆心，512 半径内 823,473 个区块有 279,916 个来源键，约 34.0%。[库表实读](bench/m8/gpu/survey.log)不能支持「1,100 个 region 已全圆铺满」。近景由 L1 在临时世界展开成原版区块，原始 MCA 未提供。未平铺补全远景。预热、跟随、live 和启动压实均关闭。

下表为每种场景各一次。时间单位为毫秒，从客户端 HELLO 起算。首正文是被接受的首节，首发布是非空计划提交，L4 末帧和正文末帧按 receive 入口，根齐和全部发布按 publish 返回。根齐含从缓存读到的根。均未测 GPU 首像素或模型全部绘制时间。

| 场景 | 首正文 | 首发布 | L4 末帧 | 788 根齐 | 正文末帧 | 1,624 键全发布 | 正文帧 / 命中 | 压缩正文 B |
|---|---:|---:|---:|---:|---:|---:|---:|---:|
| A 默认冷启动 | 226 | 329 | 3,021 | 3,179 | 6,229 | 7,052 | 1,304 / 320 | 2,447,672 |
| B 原地热重连 | — | 646 | — | 6,813 | — | 10,549 | 0 / 1,624 | 0 |
| C 单人 128 KiB/s | 208 | 310 | 8,723 | 8,740 | 18,904 | 18,944 | 1,498 / 126 | 2,458,386 |
| D1 双人共享 256 KiB/s | 240 | 321 | 10,000 | 10,025 | 19,999 | 20,013 | 1,497 / 127 | 2,458,277 |
| D2 同时加入 | 213 | 332 | 8,422 | 8,522 | 19,332 | 19,403 | 1,497 / 127 | 2,458,277 |

- 五次末态均为 `connected=true radius=512 errors=0 fallback=0 pending=0 awaiting=0`。A 从空目录启动，1,624 个键最终对应 1,090 个内容文件。重复哈希可在同一次冷启动中命中，异步请求时序和容量会影响实发帧数。A 的 661 个网络 L4 与 127 个本地命中根共同组成 788 根。压缩正文不含控制、Minecraft 封装与 TCP 开销。A 的服务端计费为 2,558,193 B。
- B 重启 JVM，清空 Voxy 自有目录，保留 BlobCache。上限设为前轮按 4 KiB 向上计费的 5,193,728 B。原地 0 B 正文，服务端仍计费 66,297 B。全发布比 A 慢 3.497 秒，不能由全命中推断加载更快。随后另行探景，文件数从 1,090 变为 1,028，计费仍为 5,193,728 B。C 设 1 MiB 上限，结束时 188 个文件、513,654 B、计费 1,048,576 B。预算诊断未禁用。
- C 热改个人速率与突发均为 131,072，空缓存启动。服务器计费 2,584,587 B，含初始突发。L4→L3→L2→L1 正文依次到达，L3 首帧与 L4 末帧同为 8,723 ms，比根全部发布早 17 ms。连续两条正文入口最长间隔 498 ms。同步中有两次心跳处理，[服务端读回](bench/m8/gpu/moveC.log)确认移动约 1.38 格，未换区块。期间每秒采样的客户端帧率为 9–22 FPS，未见断线或持续停滞，不能保证无卡顿或排除 TCP 队头阻塞。这里只限制 LOD 应用层，未注入丢包、延迟或底层带宽整形。
- D 两个真实 GPU 客户端并发，个人恢复默认，全局 262,144 B/s、突发 131,072 B。06:24:16.609 UTC 的 players 显示服务端已向两人分别发送 1,099,127 和 1,265,777 B 正文，均可写且有积压。最终服务端共计费 5,166,236 B，二人全部发布相差 610 ms。结果与 [Outbound.tick](src/main/java/dev/lodsync/server/Outbound.java#L14) 的轮转设计相符，未测逐 tick 访问顺序或异质公网玩家。
- **真服 MSPT**　释放握手后约每 0.5 秒查询一次，包含收尾空闲时间。A/B/C/D 分别观察约 15/12/28/30 秒，30/24/56/60 次。平滑 MSPT 中位数分别 0.467/0.715/0.464/0.621 ms，采样最大值 1.240/8.247/1.109/1.504 ms。B 的原版 tick query 在 06:20:41 UTC 报最近 100 tick 平均 1.6 ms、P95 2.2 ms、P99 54.5 ms，存在长 tick，原因未定位。全部轮询均未采到 writable=false，真实网络背压仍缺现场证据。
- **管理与异常**　[RCON 实录](bench/m8/gpu/admin.log)覆盖 help、status、persist info、selection、players、config get/set/reload。全局速率/突发改成 262144/131072，reload 后有效，非法 0/131071 被拒且原值不变，已恢复默认。selection 由 counting 返回 12，统计对象是临时世界 MCA。没有复现访问器运行异常、下载停滞或缓存超限。校验模式仍有 NodeManager 子存在性为零及节点不在 active map 等警告，探景中可见样本边缘截断和水色分块。没有证据将这些现象归因于 0.4.0 新增代码。未改发布源码或重打包。

### 存储账单

[历史 M5](M5_REPORT.md) 与[纯地表实验](PURE_SURFACE_REPORT.md)的同一批 25 区含 23,109 个完整区块、10,858 节。整理后字节乘 11,418/25 再除 2³⁰ 得到全服 GiB 外推。原版全服占用取自 [M3 盘点](M3_PERSIST_PREWARM_PROMPT.md#L8)。对应 25 个原始 MCA 已清理，没有可核验的文件总长度，不能用平均数冒充同样本实测。

| 历史地形 | 25 区整理后 B | KiB/区 | 全服 GiB | 说明 |
|---|---:|---:|---:|---|
| 原版 MCA | 未留存 | — | 54.84 | 历史全服盘点，包含非 FULL |
| M4 | 48,422,912 | 1,891.52 | 20.597 | 整理后外推 |
| M5 conservative 16 | 26,673,152 | 1,041.92 | 11.346 | 含差异根视图 |
| 六格 pure_shell 实验 | 10,743,808 | 419.68 | 4.570 | 比 M4 少 77.81%，比保守档少 59.72% |

历史实验跨邻列取最低点，发布版 [Surface.cuts:14](src/main/java/dev/lodsync/server/Surface.java#L14) 限于单 chunk。实验数字仅供容量评估。0.4.0 延续 0.2/0.3 的六格默认配置。在线改写、未整理页和其他维度需另留空间。默认 2 GiB 库容纳不了历史全服估计。

**本轮另取 25 个独立 GameTest 区域做完整四组实测。** 只有 163 个 FULL、59 节。原版包含未完成区块等额外内容，地形非常稀疏，三份库整理后受页粒度影响等大，不能用作真实地形压缩率。下面的线性外推仅为算术对照。[样本哈希](bench/m8/regions.sha256) · [逐表验证](bench/m8/storage.log) · [方法](bench/m8/README.md)

| 独立样本 | 原文件或建库后 B | 权威正文合计 B | 整理后 B | 以 11,418 区计算 GiB |
|---|---:|---:|---:|---:|
| 原版 MCA | 18,427,904 | — | — | 7.838 |
| [M4](bench/m8/M4.log) | 155,648 | 12,515 | 28,672 | 0.012 |
| [0.4.0 conservative 16](bench/m8/conservative.log) | 155,648 | 9,051 | 28,672 | 0.012 |
| [0.4.0 pure_shell 6](bench/m8/shell.log) | 151,552 | 9,051 | 28,672 | 0.012 |

历史真实 GPU 六格档首处 1,057 键，命中 67，实发 990 帧共 897,122 B，L4 接收完成约 0.618 秒，非空计划首次发布 0.749 秒，全部正文约 2.679 秒，全部发布 4.955 秒。口径为历史固定机位、有限地形和回环链路，不能用作本轮 512 半径的实服承诺。

### 离线调度器回放 · 冷启动与缓存重连

[ReleaseBench:15–140](src/test/java/dev/lodsync/server/ReleaseBench.java#L15) 按 M5 平铺保守档 [T256](bench/m5/clientT256.log) 和 [T512](bench/m5/clientT512.log) 的真实键和压缩长度重建内存树。生产规划器与调度器实际运行，正文替为等长数组，虚拟 20 TPS，规划栅栏固定在下一 tick 前，模拟客户端一 tick 后发请求。所有时间取自开始到模拟接收回调，含控制开销。未包括真实 RTT、冷盘、解码、Voxy 或 GPU。热缓存采用全命中模型，仅测清单发完时间。单人 2 MiB/s，个人突发 256 KiB，全局 8 MiB/s，突发 1 MiB。

| 半径 | 键数 | 冷正文 B | 冷计费 B | L4 / 全部 s | 热正文 B | 热计费 B | 热清单 s |
|---|---:|---:|---:|---:|---:|---:|---:|
| 256 | 1,743 | 3,856,660 | 3,990,909 | 0.75 / 2.10 | 0 | 77,161 | 1.40 |
| 512 | 3,015 | 7,480,711 | 7,698,224 | 2.65 / 4.00 | 0 | 118,505 | 2.40 |

### 离线调度器回放 · 弱网与多人冷启动

以下全部用 512 半径，1,742 个 L4 共 4,962,759 B。时间保留到一个 50 ms 步长，首屏代理是第一条 L4 正文交给模拟接收端。虚拟时间无法预测真实墙钟延迟。

| 单人上限 KiB/s | 首 L4 s | L4 齐 s | 全部齐 s | 计费 B |
|---:|---:|---:|---:|---:|
| 64 | 0.10 | 75.00 | 114.40 | 7,754,000 |
| 128 | 0.10 | 37.45 | 57.05 | 7,732,048 |
| 256 | 0.10 | 18.75 | 28.55 | 7,713,936 |
| 1,024 | 0.10 | 4.75 | 7.20 | 7,700,272 |

同时加入，10/20 人每人上限 2 MiB/s，50 人每人上限 256 KiB/s。全局突发 1 MiB，个人 256 KiB。时间取最晚一人。全程平均吞吐含初始突发，可略高于稳态速率。每人均值、总体方差和 Jain 公平指数取所有人均已完成至少 1,507 条正文时，从开始累计的计费速率。1 表示完全相等，数值经过舍入。

| 人数 | 总限 KiB/s | 首 L4 / L4 齐 / 全部 s | 总吞吐 KiB/s | 每人均值 KiB/s | 方差 (KiB/s)² | Jain |
|---:|---:|---:|---:|---:|---:|---:|
| 10 | 2,048 | 0.10 / 24.25 / 36.35 | 2,071.12 | 208.99 | 0.41549 | 0.99999049 |
| 10 | 8,192 | 0.10 / 6.25 / 9.20 | 8,172.69 | 824.10 | 96.88234 | 0.99985737 |
| 20 | 2,048 | 0.10 / 49.00 / 73.30 | 2,060.03 | 103.49 | 0.00461 | 0.99999957 |
| 20 | 8,192 | 0.40 / 12.50 / 18.35 | 8,199.31 | 411.11 | 17.63854 | 0.99989565 |
| 50 | 512 | 0.10 / 494.00 / 741.80 | 513.34 | 10.29 | <0.00001 | ≈1 |

50 人场景最初 500 秒的模拟窗口小于纯正文所需时间，已将上限延至 2,000 秒重跑。极小出口应降低半径。多人同位置、相同请求序列只反映同类流量的公平性，异质大帧、尾部新人和背压另有单测。

### 主线程与多核

下表是同一回放中的实际 CPU 侧墙钟毫秒。首轮提交、次轮采纳均为全体一次测量。P95 含每 tick 的 prepare 和调度发送回调，不含工作线程等待、Minecraft tick 其他部分和网络序列化。每组一次运行，跨组差异受 JIT、系统负载与采样时刻影响。

| 人数 / 总限 KiB/s | 首轮提交 ms | 次轮采纳 ms | 调度 tick P95 ms |
|---|---:|---:|---:|
| 10 / 2048 | 0.0286 | 0.0271 | 0.2040 |
| 10 / 8192 | 0.0601 | 0.0171 | 0.3091 |
| 20 / 2048 | 0.0302 | 0.0255 | 0.1416 |
| 20 / 8192 | 0.0377 | 0.0174 | 0.3350 |
| 50 / 512 | 0.0335 | 0.0394 | 0.0440 |

另跑 [OffthreadBench](src/test/java/dev/lodsync/server/OffthreadBench.java)。主机报告 64 个处理器，512 半径、4,416 项计划、41 次样本。同步规划 P50 6.3679 ms，提交加采纳及清单 P50 0.3130 ms，主线程占用下降 **95.08%**。含等待的异步墙钟中位数 7.3650 ms。合成 MCA 每批 16 列、15 次交错采样，1 与 4 分析线程分别 194.6 与 503.4 列/秒，中位加速 **2.587 倍**。没有绕过在线预热限速，不能据此预测生产 MSPT。[完整日志](bench/m8/bench.log)

## 4. 验收、兼容和清理

执行 `JAVA_HOME=/usr/lib/jvm/graalvm-jdk-25.0.2+10.1 ./gradlew --offline check jar --rerun-tasks`，禁用常驻 Gradle daemon。9 个任务执行成功，`checkServerIsolation` 递归检查嵌套依赖，共 1,262 个非客户端类。保留的构建提示为 Airlift 版本格式、Unsafe、FFM 原生访问与 Gradle 弃用警告。

| 测试组 | 通过数 | 覆盖 |
|---|---:|---|
| Packet / SyncConfig / Frontier / Core / Pyramid | 1 / 3 / 1 / 7 / 5 | 方向、边界、编码、闭合兄弟组、金字塔 |
| M3 / M4 / M5 | 22 / 5 / 9 | 持久性、预热、重试、压实、投影、地表 |
| M6 / M7 | 6 / 9 | 规划、并行确定性、停服、命令和配置 |
| [M8ReleaseAuditTest](src/test/java/dev/lodsync/server/M8ReleaseAuditTest.java) | 10 | 轮转、任意采样区间总限、粗层、最大帧、背压、队满、移动、限流、高 MSPT |
| [M8CacheTest](src/test/java/dev/lodsync/client/M8CacheTest.java) | 4 | 跨服淘汰、写失败、撤回竞态、在途重试 |
| [M8ConfigTest](src/test/java/dev/lodsync/M8ConfigTest.java) | 2 | 47 项范围和默认值、错误隔离 |
| 合计 | **84 / 84** | 原 68 项加 16 项，失败、错误、跳过均为 0。[逐项清单](bench/m8/junit.log) |

- **独立服**　[Fabric GameTest](bench/m8/gametest.log) 在临时工作目录、回环随机端口运行，未装 Voxy 和 Sodium。用 M7 升级库的副本读取主世界 L1–4 共 4/3/3/3 节。执行状态、玩家、配置热改与重置、reload、选区、持久化命令，2/2 通过后正常关服。该轮未做真实 OP 玩家、RCON 或未装模组的真人登录。续测已在独立专用服完成 RCON。
- **双向回读**　[脚本与旧库](bench/m8/README.md) 分别使用原 0.2.0 GameTest 新建库和 0.3.0 留存库副本。0.4.0 校验 16 和 13 条权威帧，各新增一行并提交。原 JAR 分别重读 17 和 14 条，原库全部表的 63 和 66 行逐值相同，原件前后 SHA-256 一致。[日志](bench/m8/upgrade.log)
- **协议和 ABI**　[字节码核对](bench/m8/abi.log) 显示 Packet 3 类、core 9 类、OptionalVoxy 和 7 个客户端 Mixin 与两版旧包逐字节相同。保持 up_v2/down_v2、schema 3、mipRuleVersion 1 和原有文件名。对 alpha 0.2.14 与 beta 0.2.18 的本地 JAR 复核 commit、两条 getNullable 路径及各 53 个直接引用成员。静态兼容不覆盖真实 GPU 的运行行为。
- **发布素材**　[SHOWCASE](SHOWCASE.md) 标注历史镜头、可用范围和缺陷。原 156 张为 1024×768。续测新增 5 张原生 1920×1080，均已逐张目检并[记录哈希](bench/m8/gpu/showcase.sha256)。包含 4 个同步后视角和 1 张同机位同步前原图。
- **边界**　未操作生产服务、生产目录、mc1192、受保护备份以及参考源码，没有部署、发布或推送。临时 GameTest 世界、MCA、MV 工作副本及运行脚本已清理，保留小型脱离生产的压缩测试样本与复核日志。

续测结束后，[关服记录](bench/m8/gpu/shutdown.log)显示零订阅、零提交、无待刷新项。[关服后哈希与进程检查](bench/m8/gpu/cleanup.log)确认临时工作库和提供副本逐字节一致，客户端、服务端均退出，两个测试端口已释放。
