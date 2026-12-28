# M8 复核方法

从项目根目录运行。Java 25、已缓存的 Gradle 依赖和本地 beta 编译 JAR 是前提。测试与回放无需服务器、生产存档、Voxy 运行时或 GPU。

```bash
export JAVA_HOME=/usr/lib/jvm/graalvm-jdk-25.0.2+10.1
export PATH="$JAVA_HOME/bin:$PATH"
export GRADLE_OPTS=-Dorg.gradle.daemon=false
./gradlew --offline check jar --rerun-tasks
./gradlew --offline m8Bench m6Bench
export CP="$(./gradlew -q --offline -I bench/m8/classpath.gradle m8Classpath | tail -1)"
java -cp "$CP" bench/m8/ConfigTable.java
bash bench/m8/reopen.sh
bash bench/m8/verify-abi.sh /path/to/voxy-0.2.14-alpha.jar
sha256sum -c bench/m8/showcase.sha256
```

- [ReleaseBench](../../src/test/java/dev/lodsync/server/ReleaseBench.java) 读取仓库中的 `bench/m5/clientT256.log` 与 `clientT512.log`，按 WIRE 键还原父子关系。用相同长度的零数组代替正文，不做内容解码。每名模拟玩家最多 128 个请求在途，每 tick 回应上一轮最多 64 条，热缓存场景不请求正文。时间步长 50 ms，规划线程栅栏在计时之外。首行预热，取 Measured 后的 13 组。脚本断言帧总数、层序、去重、每 tick 累计总预算与收齐。Jain 取 (Σx)²/(nΣx²)，x 为所有人均完成至少整除半数帧时的累计计费速率。热缓存没有正文，中点列不适用。
- [OffthreadBench](../../src/test/java/dev/lodsync/server/OffthreadBench.java) 生成合成 MCA，比较同序规划和不同分析线程数，运行结束删除样本。CPU 耗时随 JIT 和主机负载变化。[原始记录](bench.log)包含两项基准。
- [构建](check.log)和[逐项测试](junit.log)可与 `build/test-results/test/*.xml` 对照。ABI 和回读脚本还需要原有 0.2.0、0.3.0 JAR 放在 `build/libs/`。两份 gzip 是无玩家的独立 Fabric GameTest 数据库，约 9 KiB。0.2.0 由旧包新建，0.3.0 来自 M7 升级测试。脚本解压到临时目录，新包读写后旧包再读，最后 [Compare](Compare.java) 逐表逐值检查，原件不交给写库。
- [GameTest 命令探针](CommandsTest.java) 在独立 Fabric 开发环境的 `fabric-gametest` 入口运行，回环随机端口，关闭 query 和 RCON。[日志](gametest.log)包含独立服启动、配置修改、命令和关服记录。没有模拟真实玩家登录。
- [25 区校验和](regions.sha256)来自四次独立 GameTest 世界，按区域坐标文件名去重后取 25 个。可用另一组独立 26.1.2 主世界 MCA 重做流程，不能期待相同字节数。将样本放在空白实验目录的 `regions/`，对 [RegionRun.java](../m5/RegionRun.java) 的副本将两处 1520 换为 384，并给参数解析补上 String 类型的反射赋值。以各自版本 JAR 放在 CP 最前编译和运行，主类为 `dev.lodsync.server.RegionRun`。依次使用 M4 旧包（SHA-256 见 M5 报告）参数 `M4`、0.4.0 参数 `conservative surfaceProfile=conservative surfaceDepth=16`、0.4.0 参数 `shell`。对每个新库运行 `java -cp "$CP" Compare.java shell/data.mv shell/compact.mv`，输出路径必须未占用。程序复制全部表、同步、重开校验。保留 [M4](M4.log)、[保守档](conservative.log)、[六格档](shell.log) 和 [整理结果](storage.log)。原始临时测试世界和 MCA 已清理。
