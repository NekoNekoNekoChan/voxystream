# 0.4.0 回环实测证据

2026-12-28 UTC，所有游戏工作目录位于 `/tmp/m8_gpu_verify/`。用 `python3 bench/m8/gpu/verify.py` 从压缩日志复核固定机位数据。仅需 Python 标准库。原始游戏目录、资源和世界不随报告分发。

## 样本与边界

- 工作库来自 742,219,776 B 的独立副本，SHA-256 为 `5cdd6cce3b153b01c5e5c4252ba321ddb604097f1622f6d5c59dd96431894fe5`。[只读清点](survey.log)与[开服日志](server.log)一致。主世界 schema 3、mip 1、pureshell6-visual，L0–L4 分别 0、110375、19169、3901、876。根按水平坐标去重有 437 组，库内还含其他维度。
- 按 [Prewarm.scan](../../../src/main/java/dev/lodsync/server/Prewarm.java#L452) 的 ChunkPos.pack 键查主世界 column_source。圆心区块 (-84978,-40026)，整数偏移满足 dx²+dz² ≤ 512²。823473 个候选有 279916 个来源键，分布在 392 个 region，最近无记录列距约 126.50 区块。来源键只能证明曾记录该列。扫描区域数、预热断点数、根节数、有效水平覆盖不是同一个计数。无法从此副本证实 1100 个 region 全圆覆盖。
- 只提供了 LOD 与高度包。将 tellus 的 earth.json 同步到临时包的 minecraft/dimension_type/overworld.json 才能让新主世界采用该高度。包元数据触发了兼容读取警告，客户端实读 Y=-64..1455。没有读取原存档。按 [SectionKey.index](../../../src/main/java/dev/lodsync/core/SectionKey.java#L31) 和 SectionCodec 解码六处各 21×21 个近景区块，每个 L1 体素展开为 2×2×2 个方块，使用 plains 生物群系并由原版重新照明。[生成记录](near.log)共 2646 列，其他位置为平坦世界底层。近景会损失方块细节、叶片和生物群系色彩。RCON selection 的 12 是当时临时世界的选区 MCA 计数。
- 临时专用服与客户端都使用发布 JAR。依据[同版本 M5 记录](../../../M5_REPORT.md#L11)中的既有 EULA 确认，临时服单独写入了 `eula=true`。独立 KnotServer 的运行类路径排除 LWJGL，mods 只有 Fabric API 与同步 JAR。仅绑定 127.0.0.1，游戏 25533，RCON 25534，离线测试账号。自动预热、跟随、live 与启动压实关闭。[管理命令](admin.log)及[环境命令](env.log)保留原始返回，包括时间查询和设置出生点时的语法试错。使用 advance_time 和 advance_weather 锁定基准和对照组的晴天正午。封面单独设置为 23600 tick。

## 如何读日志

- A、B、C、D1、D2 是五次进程启动。每个 `.log.gz` 保留客户端探针逐帧、逐次发布、每秒诊断、心跳、机位及渲染器等摘录，末尾记录整个进程的 NodeManager 警告计数和样例。B、D1 在基准后继续拍摄，后续帧不可算入重连或双人固定机位。monA–D 是约每 0.5 秒一组的 RCON 日志，含 players、status 与 tick query 原始结果。时间戳为发出命令时刻。status 是 [SyncMod](../../../src/main/java/dev/lodsync/server/SyncMod.java#L198) 的平滑 MSPT，tick query 为最近 100 tick 的滚动统计，二者不能混作单 tick 分布。
- 复用 M5 独立探针思路，客户端以空 Voxy 目录、ingest_enabled=false、section_render_distance=16、原版视距 8、5 GiB 堆启动。通过测试 Mixin 暂缓 [ClientSession.tick](../../../src/client/java/dev/lodsync/client/ClientSession.java#L281) 直至定位完毕。所有时间从发 HELLO 前的 helloTime 起算，不含启动、登录和等待。WIRE 在 receive 入口记录层、键、正文长度和相对毫秒。首正文取 [接纳时](../../../src/client/java/dev/lodsync/client/ClientSession.java#L211) firstSectionMs，首发布取 [非空提交时](../../../src/client/java/dev/lodsync/client/ClientSession.java#L262) firstPublishMs。PUB 在 publish 返回时记录相对毫秒、发布总键和其中 L4 数。最后一条 L4 网络正文与全部 788 个根发布分列，缓存命中的根不会产生 WIRE。所有发布均为 CPU 侧时点，未测 GPU 首可见像素。基准结束以 1624 键全部发布、pending 与 awaiting 清零为准。
- A 空目录。B 仅复用 A 的 v2 正文目录，客户端上限改成 A 的向上取整计费值。[A](cacheA.log)、[B](cacheB.log)、[移动后](cacheMoved.log)及 [C](cacheC.log) 均在磁盘按文件核对。C 清空缓存，个人速率和突发各 131072 B，约第 5 秒模拟短按前进键，见[服务端坐标](moveC.log)。D 两个空目录，独立 Voxy、缓存、游戏账号和进程，个人恢复默认，全局 262144 B/s，突发 131072 B。C、D 复用已热的服务端。setup、end 文件记录热改和结束抽查。
- 由游戏 Screenshot.takeScreenshot 读取主渲染目标，F1 等效隐藏 HUD，未缩放、拼合或重绘。截图与性能测量分开，详见[图库](../../../SHOWCASE.md)。离线账号产生过认证/Realms 401，缺少旁白和可选模组的提示不计入 LodSync errors。Voxy 启用节点和世界节校验，保留的警告不能仅由日志归因。
