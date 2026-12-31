# L011 灵魂协议扩展挂载指南（0x4498 撞码消歧 + 0x08E5/0xE61A/鉴定词条）

## 1. 模块清单（零冲突独立包）

本方案所有实现均封装于 `org.jfzr.expansion.l011`，不修改任何存量共享 `.java` 文件：

| 文件 | 职责 |
| --- | --- |
| `server-source/src/main/java/org/jfzr/expansion/l011/L011Opcode0x4498Disambiguator.java` | `0x4498` 入口按载荷结构无损消歧 `UseSoulStone(II, 8B)` 与 `RequestProductList(IISIIIIISIAB, >=45B)`，向下兼容 `0x4496` |
| `server-source/src/main/java/org/jfzr/expansion/l011/L011SoulOptionStore.java` | `l011_soul_options` 建表、按品阶抽取 1–3 条词条落库、按角色查询已装备灵魂与词条 |
| `server-source/src/main/java/org/jfzr/expansion/l011/L011SoulWireCodec.java` | S2C `ChangeSoulEquipSets (0x08E5)`、`PartialListPlayersEquipSouls (0xE61A)`、`IdentifySoul (0xF460)` 真实投影编解码与对称反向解码器 |
| `server-source/src/test/java/org/jfzr/expansion/L011SoulProtocolWireTest.java` | 消歧、落库、线格式往返与字节兼容性回归测试 |

## 2. 功能开关与回滚

- JVM 系统属性：`-Djfzr.l011.soul.enabled`（默认 `true`）。
- **无损回滚**：启动参数设置 `-Djfzr.l011.soul.enabled=false` 后：
  - `L011Opcode0x4498Disambiguator.normalizeForRouter(packet)` 原样透传 `0x4498`，恢复存量路由行为；
  - `l011_soul_options` 为独立增量表，不影响 `p9_souls` 及存量表结构；
  - `0xE61A` 空数组编码与 `RolePartialNativeCodec` 逐字节一致。

## 3. 挂载点说明（次日合入主路由时参考）

### 3.1 启动建表（`Bootstrap` / `Phase9Endgame.install`）

```java
if (L011Opcode0x4498Disambiguator.isEnabled()) {
  L011SoulOptionStore.install(database);
}
```

### 3.2 `0x4498` 撞码入口消歧（`Phase9GameplayRouter.handle` / `dispatchOutcome`）

在调用 `Phase9Wire.decode(inputPacket)` 之前执行：

```java
Packet effectivePacket = L011Opcode0x4498Disambiguator.normalizeForRouter(inputPacket);
```

- 当 `inputPacket` 为 `0x4498` 且去尾 CRC 后载荷精确为 8 字节 `II`（`slot >= 0`、`1 <= count <= 20`）时，自动改帧为 `0x4496` 分流至灵魂石开启处理器并回发 `0xD47C`；
- 当 `inputPacket` 为 `0x4498` 拍卖行查询（`IISIIIIISIAB`，最小长度 45 字节）时，原样透传给拍卖行处理器并回发 `0x004F`；
- 既有测试直接发送 `0x4496` 时保持 100% 兼容。

### 3.3 `0x632F` 鉴定词条落库与回包（`Phase9WireSoulInventory.identify` & `Phase9Replies`）

在 `0x632F` 鉴定事务内，对每颗被鉴定的灵魂调用：

```java
L011SoulOptionStore.identifyAndPersistOptions(connection, owner, oid, null, null);
```

回包 `0xF460` 时改用 `L011SoulWireCodec.encodeIdentifySoulReplyPacket(status, souls)` 输出真实 `IdentifiedOptions` 数组（元素类型为 `Apple::IncreaseStatus`）。

### 3.4 角色登录 / 穿脱灵魂投影（`0xE61A` & `0x08E5`）

- 登录同步角色装备灵魂（替代 `RolePartialNativeCodec` 58906 空数组占位）：
  ```java
  Packet p = L011SoulWireCodec.projectPartialListPlayersEquipSouls(db, accountId, playerId, characterId);
  ctx.sendPacket(session, p);
  ```
- 穿戴 / 卸下灵魂（`0x4C4B` / `0x9D6A` 成功后）广播套装变化 `0x08E5`：
  ```java
  Packet p = L011SoulWireCodec.projectChangeSoulEquipSets(db, playerId, session.playerSerial(), characterId);
  ctx.sendPacket(session, p);
  ```

## 4. 本地验证命令

```bash
# 1. 全量编译服务端
python3 server-source/build.py

# 2. 运行既有 G07 回归
mkdir -p /tmp/test-classes
javac --release 21 -encoding UTF-8 -cp "server-source/build/classes:app/lib/*" -d /tmp/test-classes server-source/src/test/java/LoopG07CollectionSoulRegression.java
java -cp "/tmp/test-classes:server-source/build/classes:app/lib/*" LoopG07CollectionSoulRegression

# 3. 运行 L011 协议与编解码测试
javac --release 21 -encoding UTF-8 -cp "server-source/build/classes:app/lib/*" -d /tmp/test-classes server-source/src/test/java/org/jfzr/expansion/L011SoulProtocolWireTest.java
java -cp "/tmp/test-classes:server-source/build/classes:app/lib/*" org.jfzr.expansion.L011SoulProtocolWireTest
```

---

<!-- Merged from PR #992 -->

# L011 灵魂石原版锻造状态机接入说明（Wiring Guide）

## 1. 模块清单（零存量冲突隔离）

本方案全部逻辑隔离在 `org.jfzr.expansion.l011` 包下，不修改任何存量共享 `.java` 文件或既有表 DDL：

| 文件 | 职责 |
| :--- | :--- |
| `server-source/src/main/java/org/jfzr/expansion/l011/L011SoulForgeTables.java` | 分品阶（`LOW`/`MIDDLE`/`HIGH`/`RARE`/`LEGEND`/`MYTH`）强化曲线、升品合成曲线、分解产出与 `SecureRandom`（可注入 `LongSupplier`） |
| `server-source/src/main/java/org/jfzr/expansion/l011/L011SoulLockAndConcurrencyGuard.java` | 独立锁定表 `l011_soul_lock`、角色级 `ConcurrentHashMap<Long, ReentrantLock>` 串行锁与 `WriteTxn(BEGIN IMMEDIATE)` 事务封装 |
| `server-source/src/main/java/org/jfzr/expansion/l011/L011SoulForgeService.java` | `0x0BA8` 强化、`0x24FC` 异种 3 合 1 升品、`0x3913` 分解、穿戴/锁定状态机与保底表（`l011_soul_pity`、`l011_soul_combine_pity`） |
| `server-source/src/test/java/org/jfzr/expansion/L011SoulForgeAndAntiDupeTest.java` | 确定性 RNG 强化/保底/回滚、异种升品/去重/锁定拦截与 16 线程并发防双花压测 |

## 2. 开关门控与次日接线点

通过 JVM 系统属性控制启用状态（默认 `false`，零停机可回滚）：

```text
-Djfzr.l011.soul.enabled=true
```

在接入日对 `Phase9WireSoulInventory` 仅需做如下最小委托（由 `L011SoulForgeService.isEnabled()` 门控）：

1. **单例共享守卫**：在 `Phase9Endgame` / `GameContext` 持有共享的 `L011SoulLockAndConcurrencyGuard` 实例，构造 `new L011SoulForgeService(db, guard, L011SoulForgeTables.DEFAULT_RANDOM_SOURCE, clock)`，确保同角色的所有灵魂石操作共享同一把内存串行锁。
2. **协议分派映射**：
   - `0x0BA8`（`EnhanceSoul`）：调用 `service.enhanceSoul(ctx.owner, oid)`，将更新后的 `Soul` 写入 `ctx.data.added`，`ctx.data.points = result.remainingEssence()`。
   - `0x24FC`（`CombineSoul`）：校验请求 `groups.size() == 1` 且 `ids.size() == 3` 后调用 `service.combineSouls(ctx.owner, ids)`，将删除的 3 颗写入 `ctx.data.deleted`，新产出灵魂石写入 `ctx.data.added`。
   - `0x3913`（`DisassembleSoul`）：调用 `service.disassembleSouls(ctx.owner, ids)`，将删除列表写入 `ctx.data.deleted`。
   - `0x4C4B` / `0x9D6A`（`EquipSoul` / `UnequipSoul`）：调用 `service.equipSoul` / `service.unequipSoul`，与强化/合成/分解共享同角色串行锁。
   - 锁定/解锁入口：调用 `service.setSoulLocked(owner, oid, locked)`。

## 3. 新增扩展表（幂等 `CREATE TABLE IF NOT EXISTS`）

- `l011_soul_lock(owner, oid, locked, updated_at)`：独立锁定表，不改动 `p9_souls`。
- `l011_soul_pity(owner, oid, fail_count, updated_at)`：按 `(owner, oid)` 持久化强化失败保底次数。
- `l011_soul_combine_pity(owner, grade, fail_count, updated_at)`：按 `(owner, grade)` 持久化升品合成失败保底次数。

## 4. 快速回滚方案

将启动参数切回 `-Djfzr.l011.soul.enabled=false`（或移除该参数）并重启即可立即退回存量 `Phase9WireSoulInventory` 路径；三张 `l011_*` 扩展表完全独立，不影响存量 `p9_souls` / `p9_soul_slot` / `p9_goods` 读写。
