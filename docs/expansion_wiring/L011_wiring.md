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

---

<!-- Merged from PR #999 -->

# L011 多槽灵魂装备页、套装共鸣与权威属性战力增量引擎 — 次日接线说明

## 1. 模块定位与零冲突边界

本扩展模块全部隔离于 `org.jfzr.expansion.l011` 包内，当前版本未修改任何既有共享 `.java` 文件：

- `server-source/src/main/java/org/jfzr/expansion/l011/L011SoulEquipSetStore.java`：多槽灵魂装备页（`l011_soul_equip_slot` / `l011_soul_active_page` / `l011_soul_options`）、三道唯一性防刷战力守卫、`p9_souls.equipped` 同步及 `p3_status_revision` 触发器。
- `server-source/src/main/java/org/jfzr/expansion/l011/L011SoulBonusCache.java`：以 `(owner, activePage, soulRowVersionHash)` 为版本指纹的线程安全缓存与精准失效器。
- `server-source/src/main/java/org/jfzr/expansion/l011/L011SoulPassiveBonusEngine.java`：只读属性与 2/4/6 件套装共鸣汇总提供者，支持特性开关秒级关闭。

## 2. 次日 2 行接线注册（`PlayerStatusCalculator`）

在 `server-source/src/main/java/org/jfzr/game/PlayerStatusCalculator.java` 的 `applyCharacterBonuses(...)`（约第 340–343 行，`CollectionPassiveService.bonuses(...)` 汇总之后）追加以下 **2 行只读注册**：

```java
      org.jfzr.expansion.l011.L011SoulPassiveBonusEngine.bonuses(
              db, equipmentSnapshot.characterId())
          .forEach((soulStatKey, v) -> extra.merge(soulStatKey, v, Double::sum));
```

接入后的完整权威链路：

1. `L011SoulEquipSetStore` 执行穿戴、卸下、切页、强化或鉴定词条变更时，在同一 `WriteTxn` 内同步更新 `p9_souls.equipped` 并递增 `p3_status_revision`。
2. 事务提交后立即调用 `L011SoulBonusCache.invalidateForCharacter(db, owner)`，同时失效 L011 灵魂缓存与账号级 `CollectionPassiveService` 缓存。
3. `PlayerStatusCalculator.calculate(...)` 因 `Phase3Gear.revision(db, characterId)` 修订号递增自动失效旧快照并重算面板属性（合并 L011 灵魂属性与套装共鸣）。
4. `StageCombatPowerCalculator.calculateAuthoritative(...)` 与 `TownCombatPowerSync` / `ActorEquipmentStatusSync` 自动以新面板属性计算并下发零误差战力。

## 3. 既有灵魂写路径联动（可选扩展）

若在 `Phase9WireSoulInventory` 的 `0x0BA8`（强化）、`0x4C4B`（穿戴）、`0x9D6A`（卸下）、`0x24FC`（合成）提交后需要触发额外即时失效，可在事务提交后追加 1 行调用：

```java
org.jfzr.expansion.l011.L011SoulBonusCache.invalidateForCharacter(db, owner);
```

注：即使遗漏显式失效调用，`L011SoulBonusCache` 仍会在每次读取时通过 `soulRowVersionHash`（覆盖 `activePage`、`l011_soul_equip_slot`、`p9_souls` 行字段与 `l011_soul_options`）实时检测版本漂移并自动重算，确保零脏读。

## 4. 启动建表与秒级回滚

- **幂等建表**：服务端启动阶段（事务外）调用 `L011SoulEquipSetStore.ensureSchema(db)`，幂等创建 `l011_soul_equip_slot`、`l011_soul_active_page`、`l011_soul_options` 与 `p3_status_revision` 触发器。
- **秒级特性开关回滚**：
  - 启动参数关闭：`-Djfzr.l011.soul.enabled=false`
  - 运行期动态关闭：`L011SoulPassiveBonusEngine.setEnabled(false)`（立即返回空属性映射，不影响既有 `p9_souls` 数据与登录/战斗链路）。

## 5. 验收命令

```bash
JAVA_TOOL_OPTIONS=-Xmx2g python3 server-source/build.py
javac --release 21 -encoding UTF-8 \
  -cp "server-source/build/server.jar:$(echo app/lib/*.jar | tr ' ' :)" \
  -d /tmp/l011-test \
  server-source/src/test/java/org/jfzr/expansion/L011SoulEquipResonanceAndCombatPowerTest.java
LC_ALL=C.UTF-8 java -Xmx512m \
  -cp "/tmp/l011-test:server-source/build/server.jar:$(echo app/lib/*.jar | tr ' ' :)" \
  org.jfzr.expansion.L011SoulEquipResonanceAndCombatPowerTest
```

---

<!-- Merged from PR #1003 -->

# L011 灵魂仓库容量权威守卫与分页槽位管理器接线说明

## 1. 模块清单（零存量冲突边界）

- `server-source/src/main/java/org/jfzr/expansion/l011/L011SoulCapacityPolicy.java`
  - 唯一容量真相源：在同一 SQLite 事务内优先读取 `p12_progression_state(character_id, state_key='soul_capacity')`，缺失时回退 `16 + soul_capacity_delta`，均无记录返回默认基础容量 `16`，并钳制在 `[16, 256]`。
  - 分页规则：每页 `16` 槽（`SLOTS_PER_PAGE = 16`），通过 `canWriteToSlot` / `isPageUnlocked` 阻断越界槽位与未解锁页写入。
- `server-source/src/main/java/org/jfzr/expansion/l011/L011SoulSlotStore.java`
  - 复用 `p9_souls` 与 `p9_soul_slot`，在业务事务外独立幂等建表 `l011_soul_slot_meta(owner, slot_index, page_index, locked)`。
  - 对 `storeAtSlot`、`allocateFirstFreeSlot`、`moveOrSwap` 强制在 `WriteTxn` 内校验 `0 <= slot < unlockedCapacity`、`count + delta <= unlockedCapacity`、禁止覆盖非空槽位与锁定槽位；违规返回状态码 `1` 并完整回滚。
  - 历史超额灵魂石采用“只读兼容、禁增放行”：允许 `listSlots`、`setEquipped(..., false)`、`disassembleSouls` 及将越界槽位灵魂石移入合法空槽，严禁新增或移向 `slot >= unlockedCapacity`。

## 2. 次日一键挂载到总路由（2 行注册代码）

在总路由入口（如 `Phase9WireSoulInventory` 或统一业务分发器）按系统属性 `-Djfzr.l011.soul.enabled` 切流至 L011 处理器：

```java
// 1) 在灵魂石写入/槽位移动入口处挂载 L011 守卫：
if (org.jfzr.expansion.l011.L011SoulCapacityPolicy.isEnabled()) {
  return org.jfzr.expansion.l011.L011SoulSlotStore.storeAtSlot(db, owner, kind, level, identified, targetSlot);
}
```

对于槽位移动/交换入口同理：

```java
if (org.jfzr.expansion.l011.L011SoulCapacityPolicy.isEnabled()) {
  return org.jfzr.expansion.l011.L011SoulSlotStore.moveOrSwap(db, owner, fromSlot, toSlot);
}
```

## 3. 一键回滚开关

上线接线后，若发现存量离线用例或旧客户端依赖未写 `p12_progression_state` 时的 256 槽宽容行为，无需回退代码，仅通过 JVM 启动参数即可立即回滚至存量 `SoulInventorySlotSupport` 路径：

```bash
-Djfzr.l011.soul.enabled=false
```

恢复启用：

```bash
-Djfzr.l011.soul.enabled=true
```

## 4. 验证命令

```bash
# 1. 全量编译服务端
JAVA_TOOL_OPTIONS=-Xmx2g python3 server-source/build.py

# 2. 编译并运行 L011 确定性单测
javac --release 21 -encoding UTF-8 -sourcepath server-source/src/test/java \
  -cp "server-source/build/server.jar:$(echo app/lib/*.jar | tr ' ' :)" \
  -d /tmp/l011_tc \
  server-source/src/test/java/org/jfzr/expansion/L011SoulCapacityAndSlotTest.java
LC_ALL=C.UTF-8 java -Xmx512m \
  -cp "/tmp/l011_tc:server-source/build/server.jar:$(echo app/lib/*.jar | tr ' ' :)" \
  org.jfzr.expansion.L011SoulCapacityAndSlotTest

# 3. 既有回归全绿验证
javac --release 21 -encoding UTF-8 -sourcepath server-source/src/test/java \
  -cp "server-source/build/server.jar:$(echo app/lib/*.jar | tr ' ' :)" \
  -d /tmp/l011_tc \
  server-source/src/test/java/LoopG07CollectionSoulRegression.java \
  server-source/src/test/java/Phase9StatusSyncAndForceKeyRegression.java
LC_ALL=C.UTF-8 java -Xmx512m \
  -cp "/tmp/l011_tc:server-source/build/server.jar:$(echo app/lib/*.jar | tr ' ' :)" \
  LoopG07CollectionSoulRegression
LC_ALL=C.UTF-8 java -Xmx512m \
  -cp "/tmp/l011_tc:server-source/build/server.jar:$(echo app/lib/*.jar | tr ' ' :)" \
  Phase9StatusSyncAndForceKeyRegression
```

---

<!-- Merged PR #996 -->

# L011 灵魂石原版锻造状态机接入说明（Wiring Guide）

## 1. 模块清单与零冲突边界

本扩展模块完全收敛于 `org.jfzr.expansion.l011`，不修改任何既有共享类或 `p9_souls` 原表 DDL：

| 文件路径 | 职责 |
| --- | --- |
| `server-source/src/main/java/org/jfzr/expansion/l011/L011SoulForgeTables.java` | 灵魂石 6 档品阶（`LOW`/`MIDDLE`/`HIGH`/`RARE`/`LEGEND`/`MYTH`）强化（`0x0BA8`）、3 合 1 升品合成（`0x24FC`）与分解（`0x3913`）原版曲线、保底阈值与 `SecureRandom` 真随机源 |
| `server-source/src/main/java/org/jfzr/expansion/l011/L011SoulLockAndConcurrencyGuard.java` | 扩展表 DDL（`l011_soul_lock`、`l011_soul_pity`、`l011_soul_combine_pity`）、按角色维度的公平 `ReentrantLock` 串行锁与 `WriteTxn` 条件乐观锁（`WHERE owner=? AND oid=? AND lvl=? AND equipped=0`） |
| `server-source/src/main/java/org/jfzr/expansion/l011/L011SoulForgeService.java` | 灵魂石强化、同品阶异种 3 合 1 合成、分解、穿戴/卸下与锁定状态机入口，受 `-Djfzr.l011.soul.enabled` 控制 |
| `server-source/src/test/java/org/jfzr/expansion/L011SoulForgeAndAntiDupeTest.java` | 确定性种子强化/保底/回滚、异种 3 合 1 升品/保底/防重/锁定保护与 16 并发线程强化+分解防双花压测 |

## 2. 扩展表清单（不改 `p9_souls` 原表）

`L011SoulLockAndConcurrencyGuard#ensureSchema(Database)` 以幂等 `CREATE TABLE IF NOT EXISTS` 在 `WriteTxn` 外建表：

1. `l011_soul_lock(owner, oid, locked, updated_at, PRIMARY KEY(owner, oid))`：灵魂石锁定扩展表；合成与分解在事务内强制校验 `NOT EXISTS (SELECT 1 FROM l011_soul_lock WHERE owner=? AND oid=? AND locked=1)`。
2. `l011_soul_pity(owner, oid, fail_count, updated_at, PRIMARY KEY(owner, oid))`：强化失败保底计数表；失败不毁石、持久化累加，达到阈值后下次强化 100% 必成并清空计数；分解或合成消耗后同步清理。
3. `l011_soul_combine_pity(owner, grade, fail_count, updated_at, PRIMARY KEY(owner, grade))`：合成升品保底计数表；升品失败产出同品阶随机灵魂石并累加计数，达到阈值后下次 3 合 1 100% 升品并清空计数。

## 3. 路由接入点与灰度开关

- **JVM 开关**：`-Djfzr.l011.soul.enabled=true`（默认 `false`，通过 `L011SoulForgeService.isEnabled()` 读取）。
- **建议接入位置**（后续合入共享路由窗口时启用）：
  1. 启动初始化阶段调用 `L011_SOUL_FORGE.ensureSchema(db)` 完成幂等建表。
  2. 在 `Phase9Expansion#collection` / `Phase9WireSoulInventory#soul` 处理 `0x0BA8`（强化）、`0x24FC`（合成）、`0x3913`（分解）、`0x4C4B`（穿戴）、`0x9D6A`（卸下）时：
     - 若 `L011SoulForgeService.isEnabled()` 为 `true`，将对应操作分派至单例 `L011SoulForgeService`（确保所有写操作共享同一 `L011SoulLockAndConcurrencyGuard` 实例以实现角色级内存串行化）；
     - 将返回的 `EnhanceResult` / `CombineResult` / `DisassembleResult` 映射回 `Phase9ResponseData` 响应结构（注意：调用 `L011SoulForgeService` 时不要嵌套在外部 `WriteTxn` 内，由服务内部自行开启单事务 `WriteTxn`）。
  3. 锁定操作通过 `L011SoulForgeService#setSoulLocked(db, owner, oid, locked)` 与只读查询 `isSoulLocked(db, owner, oid)` 暴露。

## 4. 风险与零停机回滚

- **回滚方式**：移除 `-Djfzr.l011.soul.enabled=true`（或显式设为 `-Djfzr.l011.soul.enabled=false`）即可立即切回 `Phase9WireSoulInventory` 存量处理路径，无需回滚数据库结构。
- **表兼容性**：新增三张 `l011_*` 独立表不触碰 `p9_souls`、`p9_soul_slot`、`p9_goods` 或 `game_character` 的列定义，切回存量路径无任何 Schema 冲突。

## 5. 本地验证命令

```bash
# 1. 编译全量服务端
JAVA_TOOL_OPTIONS=-Xmx2g python3 server-source/build.py

# 2. 编译并运行 L011 单元测试与 16 线程并发压测
CP="server-source/build/server.jar:$(echo app/lib/*.jar | tr ' ' :)"
mkdir -p /tmp/l011-tc
javac --release 21 -encoding UTF-8 -cp "$CP" -d /tmp/l011-tc \
  server-source/src/test/java/org/jfzr/expansion/L011SoulForgeAndAntiDupeTest.java
LC_ALL=C.UTF-8 java -Xmx512m -cp "/tmp/l011-tc:$CP" \
  org.jfzr.expansion.L011SoulForgeAndAntiDupeTest

# 3. 回归既有 LoopG07CollectionSoulRegression
javac --release 21 -encoding UTF-8 -sourcepath server-source/src/test/java -cp "$CP" -d /tmp/l011-tc \
  server-source/src/test/java/LoopG07CollectionSoulRegression.java
LC_ALL=C.UTF-8 java -Xmx512m -cp "/tmp/l011-tc:$CP" LoopG07CollectionSoulRegression
```

---

# L011 统一生命周期协调层（L011SoulLifecycleCoordinator）

## 1. 设计目标与零冲突边界

在 `org.jfzr.expansion.l011` 包内新增 `L011SoulLifecycleCoordinator`，统一收敛 `L011SoulSlotStore`、`L011SoulForgeService`、`L011SoulEquipSetStore` 与 `L011SoulLockAndConcurrencyGuard` 的锁、事务、销毁守卫、容量分配与缓存失效逻辑，不触碰任何存量共享 `.java` 文件或 `p9_souls` 原表 DDL：

| 文件路径 | 职责 |
| --- | --- |
| `server-source/src/main/java/org/jfzr/expansion/l011/L011SoulLifecycleCoordinator.java` | 共享 `(dbPath, owner)` `ReentrantLock`、按规范化库路径缓存的幂等建表（失败不缓存）、`WriteTxn.withFiveSecondWait` 单事务执行、OID 锁主真相源与空槽锁自愈、全装备页销毁前置守卫与 5 表级联清理、动态容量空槽分配与提交后缓存失效 |
| `server-source/src/test/java/org/jfzr/expansion/L011SoulLifecycleConsistencyTest.java` | 双向锁互通与空槽自愈、非激活页销毁拦截与 5 表零残留、动态容量合成与多槽穿脱/战力缓存失效、16 线程跨模块并发防 `SQLITE_BUSY`/防双花压测 |

## 2. 核心不变量

1. **共享角色串行锁与单事务**：槽位管理、锻造服务与多页装备写操作共用同一 `(normalizedDbPath, owner)` 锁与 `WriteTxn.withFiveSecondWait`（`PRAGMA busy_timeout=5000`），建表 DDL 仅在业务事务外按库路径执行一次。
2. **统一 OID 锁真相源与空槽自愈**：`l011_soul_lock(owner, oid, locked, updated_at)` 为主锁真相源，`l011_soul_slot_meta.locked` 同步作为槽位展示镜像；对空槽残留锁定行支持解锁清理与写入/移动自动自愈。
3. **全页销毁守卫与 5 表原子级联清理**：槽位分解、锻造分解与锻造合成统一在单事务内拦截 `p9_souls.equipped<>0`、锁定态及任意 `page_index` 的 `l011_soul_equip_slot` 穿戴态；成功删除后原子清理 `p9_soul_slot`、`l011_soul_slot_meta`、`l011_soul_lock`、`l011_soul_pity`、`l011_soul_options`（表存在时按 `WHERE owner=? AND oid=?` 清理）。
4. **动态容量与多槽穿脱委托**：锻造合成受 `L011SoulCapacityPolicy` 动态容量（`[16, 256]`）约束并落入 `[0, unlocked)` 空闲槽；锻造与槽位穿脱委托 `L011SoulEquipSetStore` 在当前激活页单槽穿脱（保留同页其他槽位，卸下兼容历史 `p9_souls.equipped=1` 数据），提交后统一触发 `L011SoulBonusCache.invalidateForCharacter`。

## 3. 回滚与验证命令

- **回滚**：设置 `-Djfzr.l011.soul.enabled=false` 即可秒级切回存量路径，无需数据库迁移回滚。
- **验收命令**：

```bash
# 1. 全量编译服务端
JAVA_TOOL_OPTIONS=-Xmx2g python3 server-source/build.py

# 2. 编译并运行既有 L011/G07 回归与新增跨模块一致性/并发压测
CP="server-source/build/server.jar:$(echo app/lib/*.jar | tr ' ' :)"
mkdir -p /tmp/l011-tc
javac --release 21 -encoding UTF-8 -sourcepath server-source/src/test/java -cp "$CP" -d /tmp/l011-tc \
  server-source/src/test/java/org/jfzr/expansion/L011SoulCapacityAndSlotTest.java \
  server-source/src/test/java/org/jfzr/expansion/L011SoulForgeAndAntiDupeTest.java \
  server-source/src/test/java/org/jfzr/expansion/L011SoulEquipResonanceAndCombatPowerTest.java \
  server-source/src/test/java/org/jfzr/expansion/L011SoulProtocolWireTest.java \
  server-source/src/test/java/org/jfzr/expansion/L011SoulLifecycleConsistencyTest.java \
  server-source/src/test/java/LoopG07CollectionSoulRegression.java

LC_ALL=C.UTF-8 java -ea -Xmx512m -cp "/tmp/l011-tc:$CP" org.jfzr.expansion.L011SoulCapacityAndSlotTest
LC_ALL=C.UTF-8 java -ea -Xmx512m -cp "/tmp/l011-tc:$CP" org.jfzr.expansion.L011SoulForgeAndAntiDupeTest
LC_ALL=C.UTF-8 java -ea -Xmx512m -cp "/tmp/l011-tc:$CP" org.jfzr.expansion.L011SoulEquipResonanceAndCombatPowerTest
LC_ALL=C.UTF-8 java -ea -Xmx512m -cp "/tmp/l011-tc:$CP" org.jfzr.expansion.L011SoulProtocolWireTest
LC_ALL=C.UTF-8 java -ea -Xmx512m -cp "/tmp/l011-tc:$CP" org.jfzr.expansion.L011SoulLifecycleConsistencyTest
LC_ALL=C.UTF-8 java -ea -Xmx512m -cp "/tmp/l011-tc:$CP" LoopG07CollectionSoulRegression
```
