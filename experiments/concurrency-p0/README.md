# InsightRadar 并发实验 · Java 21 / 25

[面试案例与实测结论](INTERVIEW.md) · 基线 `ed0bc78` · 仅在实验目录运行。没有修改服务启动参数、生产锁、模型预算、持仓逻辑或数据库结构。

## 如何复现

在仓库根目录准备 JDK 21 和 25、Maven 3.9、Python 3.10+。使用 macOS 或 Linux，并确保允许本机回环连接。首次 Maven 构建会从依赖仓库下载组件。

```bash
export J21=/absolute/path/to/jdk-21
export J25=/absolute/path/to/jdk-25
bash experiments/concurrency-p0/run.sh
```

本次使用 Temurin 21.0.13.1+2 / 25.0.5.1+2、Maven 3.9.11、Python 3.12.16。默认全程数分钟。请串行运行，避免同时编译或执行其他压测。每次输出在本目录下的 `target/run-*`，不提交 Git。先看 `timing/summary.csv`、`bridge/summary.csv`，再看 `timing/forks.csv` 和 `diagnostic/*.csv`。CSV 的时长单位为毫秒，`elapsed_ns` 除外。按需用 JDK 自带的 `jfr print --events jdk.VirtualThreadPinned --stack-depth 64 文件.jfr` 检查栈。原始 JFR 可能有环境元数据，请保留在本机。

只需要离线重新汇总主试验时，从实验目录执行 `python3 matrix.py summarize target/run-.../timing 4 8`。更改 FORKS 或 BATCHES 后填写实际值。短跑仅用于验证工具，不和正式报告混用。

## 实验覆盖什么

1. `Replay.java` 用方法句柄调用原有私有方法 `AnalysisOrchestrator.run`。签名不匹配时直接失败。保留行情校验、缓存判定、TECH-R1、持仓决策、披露上下文构造、真实 LLM 客户端发送与写文件、引文核验和报告组装。固定上海时区 09:00，使用合成交易日历和 120 根合成 K 线。每份报告核对完成态、均线、证据条数、缓存一致性和交易权限。计时范围从准备持仓快照和任务 ID 到内存仓库收到报告。绕过 HTTP 入口、创建任务 SQL 及原服务的入队代码。
2. 主实验外部条件固定。行情接口等待 6 ms，公告替身 3 ms，本机 HTTP 模型替身等待 12 ms。数据库用内存仓库替代，模型账本用共享同步内存对象模拟预留，临时文件分目录写入。绝不访问真实行情、模型、账户或业务库。热缓存仍要校验行情和重新计算指标。
3. `matrix.py` 用 Java 21 编译产物轮换运行四组。固定 512 MiB 堆、G1、4 个 JVM 可见处理器、4 路虚拟线程调度并行度。没有绑核。每组 4 个独立 JVM，每个 JVM 先预热 50 次，每个场景再预热 10 次。每场景 8 批，每批同时提交 10 份，等待全部完成后再提交。平台线程使用固定线程池，虚拟线程按任务创建并使用公平信号量限制执行数。两者都受闭合批次限制，等待顺序并不保证完全相同。另用真实 submit 验证超载行为。
4. `base` 同时执行 2 个任务，另 8 个等待。`wide` 放到 10 个，仍共用一把行情锁与一把模型锁。`market5` 分为 5 个编排器，仍共用一个模型提取器。`model5` 只将模型提取器分为 5 个。`both5` 同时分开两处。按批内序号分配独立实例，模拟不同锁粒度的容量上界，不能直接用于生产。`hot` 复用 10 个已预热键，执行上限为 2。其余场景每次换新键。
5. `BridgeCheck.java` 单独使用原项目 BaoStockAdapter，启动实际 Python 进程、通过虚拟线程读 stdout、解码 JSON。脚本只在本地读合成文件并等待 6 ms。保持同时执行 2 个请求，分别比较全局实例、2 个行情实例、2 个模型实例。每组 3 个独立 JVM，按轮次轮换场景先后顺序。每场景预热 10 次，计入 4 批各 10 次。该实验包含启动进程、传输和反序列化等多项变化，无法单独测出 Python 启动时间。
6. `PinProbe.java` 在新的 JVM 中单次采 JFR，1 ms 事件阈值。先对 base 和 wide 各录制 30 份，后以 80 个各等待 20 ms 的任务、20 个平台工作线程或每任务虚拟线程，比较 20 把独立锁和 1 把共享锁。两种线程资源不同，这一对照只用于分析锁固定载体线程的机制。事件时长的和可能超过墙钟时间。JDK 间事件实现会变化，不以 MonitorEnter 次数推算总等待。
7. `GuardedCalls.java` 和 `SafetyChecks.java` 是独立功能验证，不参与吞吐统计。身份确认后并行读取独立行情和公告，使用 CompletableFuture 合并，再提交依赖步骤。只把公开、幂等且上下文完全一致的请求合并。并发许可、有限等待位及滚动一秒启动上限分别限制不同资源。时间预算包括排队。同键调用者只取消自己的订阅，操作所有者可中断底层执行线程。若上游忽略中断，容量直到实际退出才释放。实际子进程仍需显式终止，网络仍需客户端超时。

## 统计和限制

- 每轮成功吞吐为完成数除以批次墙钟时间之和，批间准备输入不计时。单轮 P50 / P95 / P99 使用最近秩，表格取各轮中位数。每轮每场景仅 80 个样本，P99 等于该轮最大值。吞吐区间给出各轮最小及最大值，不是置信区间。闭合批次无法反映持续到达时的排队尾延迟。
- `queue` 包含持仓快照准备、任务创建、调度和获取执行许可。`marketWait` 由 MARKET 起点到锁内首个仓库调用估算。`marketHold` 截至行情落入内存仓库；热缓存没有该回调，CSV 中的 0 表示未独立计量，该段校验归入 `postMarket`。后者还含指标计算和报告构造。`modelWait` 和 `modelHold` 使用原实例同一监视器重入测量。各列独立汇总，不相加反推完整耗时。
- 运行环境为共享机器，结果会受调度、JIT、GC 和系统 I/O 影响。比较同一负载下的差异，并复核各轮范围。结果不代表真实上游响应时间、生产 QPS 或线上性能承诺。

## 主项目回归

完整回归另外要求本机 PostgreSQL 17。测试自行创建临时集群，禁止指向业务数据库。两次均使用 21 编译，由 Surefire 指定运行 JDK。若宿主禁止 Mockito 动态挂载，可在预先执行 Maven test-compile 后用以下方法。按需调整本地 Maven 仓库路径。

```bash
export JAVA_HOME="$J21" PATH="$J21/bin:$PATH"
mvn -f server/pom.xml test-compile
MOCKITO="$HOME/.m2/repository/org/mockito/mockito-core/5.20.0/mockito-core-5.20.0.jar"
for J in "$J21" "$J25"; do
  mvn -f server/pom.xml test "-Djvm=$J/bin/java" "-DargLine=-javaagent:$MOCKITO" || exit 1
done
```

如果没有显式提供 OFFICIAL_PDF_TEST，真实 PDF 用例会跳过。不要将合成验证计作真实供应商验收。
