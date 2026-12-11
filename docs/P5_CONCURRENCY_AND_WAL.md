# 《疾风之刃》五期（Phase 5 / S02）高并发、网络帧缓冲与 SQLite WAL 性能优化架构规范

- **日期**：2026-12-09
- **模块代号**：S02（`Concurrency-Net`）
- **实测环境**：Linux x86_64 容器（2 vCPU / `0 Swap`），JDK `25.0.5.1+2-LTS`（HotSpot G1 GC），JVM 严格限额 `-Xms256m -Xmx768m`，Native JNI SQLite（`libsqlitejdbc.so`）。
- **磁盘与压测库隔离策略**：原始运行库 `/var/tmp/kritika_work/runtime/jfzr.db`（`866.21 MiB`）全程仅以 `?mode=ro` URI 只读挂载抽取最小静态字典种子行，构建独立轻量化临时压测库（初始 **`9.872 MiB`**，50 并发 WAL 峰值 **`12.546 MiB`**，100 并发 WAL 峰值 **`14.267 MiB`**，严格 `< 15 MiB`），压测结束后在 `finally` 块通过 `Path.unlink()` 确定性清理 `.db` / `-wal` / `-shm` / `-journal` 全家桶。

## 一、核心架构改动清单

### 1.1 消除全局 `synchronized` 热点（`PlayerStatusCalculator` / `Locale` / `GameContext` / `LockFreeStatusCache`）

1. **`PlayerStatusCalculator.java` & `LockFreeStatusCache.java` 无锁化重构**：
   - 移除 `calculate(...)` 全局 `synchronized` 监视器锁。
   - 将 `PlayerStatus.lua`、`UpdateStatus.lua` 与 `Enhance.lua` 脚本解析封装为不可变快照 `FormulaSnapshot`，增加 `250 ms` 文件时间戳采样节流，消除热路径磁盘 `stat` 系统调用。
   - 将 `character_status_def`（585 条属性定义）、`role_protocol_actor_status_default`、`class_actor_status_default`、`character_template` 转职基类映射封装为不可变 `MetadataSnapshot` 并预计算确定性摘要，消除每次计算修订哈希时的 585 项 `TreeMap.toString()` 拼接开销。
   - 计算结果缓存改为 `LockFreeStatusCache`（有界 `ConcurrentHashMap` 上限 `1024` + 断连按角色精确驱逐 `evictCharacter(long)`），SHA-256 摘要改为 `ThreadLocal<MessageDigest>` 复用。
   - 严格保留 `private static String stripComments(String)` 反射签名与公式求值语义，通过 `RecoveryRegression`（19 个真实 `.lua` 脚本）与 16 线程并发等价性测试校验数值及 SHA-256 修订号 100% 一致。
2. **`Locale.java` 不可变快照发布**：
   - 移除 `synchronized load(...)` 全局锁及向共享 `ConcurrentHashMap` 逐条写入 292,721 条本地化文本的竞争窗口，改为线程局部预设容量 `HashMap(524_288)` 单次解析后通过 `Collections.unmodifiableMap` 原子赋值给 `volatile Map<String, String> SNAPSHOT`。
3. **`GameContext.java` 热路径元数据缓存与缓存联动驱逐**：
   - 缓存静态 `ClassInfo` 职业 ID、职业代码与默认出生城镇映射（`classIdOf` / `classCodeOf` / `defaultStageOf`），并在 `SessionManager.onRemove` 注册断连角色属性缓存驱逐钩子。

### 1.2 根治静态可变 `Map` 会话与数据库缓存泄漏（`SessionLifecycleRegistry`）

1. **`QuestAuxiliarySync.java`**：彻底删除静态 `Collections.synchronizedMap(new WeakHashMap<>())`，将已下发辅助任务同步键集合迁移至 `Session.publishedQuestAuxiliaries()`（`ConcurrentHashMap.newKeySet()`），在角色切换或 `Session.close()` 时立即清空。
2. **`SoloGuildProgress.java`**：彻底删除静态 `Collections.synchronizedMap(new WeakHashMap<>())`，将 `AppearanceCatalog` 与 UTF-16 `Skill/Guild.xml` 公会被动技能目录双轨迁移至 `Database.attachment(...)` 实例级生命周期容器，随 `Database.close()` 确定性释放。
3. **`Session` / `SessionManager` / `KeepAliveScheduler` 生命周期闭环**：
   - `Session` 实现 `AutoCloseable`，提供 `attributes()`、`onClose(Consumer<Session>)`、`activeCacheEntries()` 与幂等 `close()`，断开时清空全部会话级缓冲区、加载门控队列、战斗快照及自定义属性。
   - `SessionManager.remove(...)` 自动触发 `session.close()` 与注册的 `onRemove` 钩子。
   - `KeepAliveScheduler` 在连接关闭或 `stop(Channel)` 时主动执行 `channel.attr(KEY).set(null)`，切断 `Channel -> AttributeMap -> KeepAliveScheduler -> Lambda -> Session` 引用链。

### 1.3 SQLite WAL 读写分离 + 单写连接复用 + Group-Commit 批量写队列（`Database.java` / `SqliteWalEngine.java`）

1. **WAL 与并发参数调优**：统一启用 `PRAGMA journal_mode=WAL`、`synchronous=NORMAL`、`foreign_keys=ON`、`busy_timeout=15000`、`wal_autocheckpoint=1000`、`temp_store=MEMORY`、`mmap_size=33554432`。
2. **多读并发池与透明只读路由**：
   - 无锁 `ConcurrentLinkedDeque` 只读连接池（`openReadOnly()` / `withReadOnly(...)`，强制 `PRAGMA query_only=ON`，池上限 `max(8, CPU * 4)`）。
   - 对既有 DAO 调用 `db.open()` 保持 100% 向后兼容：未开启显式写事务的纯 `SELECT` `prepareStatement` 自动借用并发只读池执行。
3. **单写长连接串行复用与 `PreparedStatement` LRU 缓存**：
   - 写事务与 `BEGIN IMMEDIATE` 统一路由至公平 `ReentrantLock` 保护的单例常驻写连接，每物理连接配备 64 条容量的 LRU `PreparedStatement` 缓存，彻底消除 `DEFERRED -> WRITE` 锁升级死锁型 `SQLITE_BUSY`（100 并发下从 65 次降至 **0 次**）。
4. **Group-Commit 批量合并写队列**：
   - 后台守护线程 `enqueueWrite(SqlWriteTask)` / `flushWrites(Duration)` 单次 `BEGIN IMMEDIATE ... COMMIT` 自动合并最多 64 笔写任务，并通过内层 `SAVEPOINT s02_bN` 隔离单笔业务异常。

### 1.4 Netty 低 GC 帧缓冲与批量聚合刷写（`org.jfzr.net.*`）

1. **`ConnectionHandler.java`**：以游标区间 `[accReadOff, accLen)` 替代每次 `channelRead` 分配临时 `byte[]` 与 $O(N^2)$ 头部数组搬移，原地执行 `decodeInPlace`，对 `0x0237` 心跳帧实施快速短路，并在解包批次外层自动包裹 `WriteBatchScope`。
2. **`WriteBatchScope.java` & `TcpService.java`**：直接向 Netty `channel.alloc().ioBuffer(...)`（`PooledByteBufAllocator.DEFAULT`）聚合并追加密文，满 `32 KiB` 或 `32` 帧水位自动刷写；新增 `WriteBatchScope.writeFrame(...)` 结合 `ThreadLocal<byte[]>` 暂存区实现零堆分配帧拼装与加密；完整保留 `MultiThreadIoEventLoopGroup` / `NioIoHandler` 及 `WriteBatchScope.counts(Channel)` 遥测兼容。
