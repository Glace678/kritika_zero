# L011 灵魂石系统权威接线清单（Wiring Guide）

> 本文档为 `org.jfzr.expansion.l011` 全模块唯一的次日主路由接线清单。所有扩展逻辑均隔离在 `org.jfzr.expansion.l011` 包内，不修改任何存量共享 `.java` 文件或既有 `p9_souls` 表结构。

## 1. 唯一模块清单（12 个生产类 + 4 个测试类）

### 1.1 生产类（`server-source/src/main/java/org/jfzr/expansion/l011/`）

| 文件 | 职责 |
| :--- | :--- |
| `L011FeatureFlags.java` | 全包唯一特性开关工具类，实时读取 JVM 系统属性 `jfzr.l011.soul.enabled`（默认 `true`），支持运行期秒级热回滚 |
| `L011Opcode0x4498Disambiguator.java` | `0x4498` 撞码入口按线格式无损消歧 `UseSoulStone(II, 8B)` 与 `RequestProductList(IISIIIIISIAB, >=45B)`，向下兼容 `0x4496` |
| `L011SoulOptionStore.java` | `l011_soul_options` 建表、按品阶抽取 1–3 条词条落库、按角色查询已装备灵魂与词条 |
| `L011SoulWireCodec.java` | S2C `ChangeSoulEquipSets (0x08E5)`、`PartialListPlayersEquipSouls (0xE61A)`、`IdentifySoul (0xF460)` 真实投影编解码与对称反向解码器 |
| `L011SoulForgeTables.java` | 唯一权威分品阶（`LOW`/`MIDDLE`/`HIGH`/`RARE`/`LEGEND`/`MYTH`，兼容 `LEGENDARY`/`MYTHIC` 别名）强化曲线、3 合 1 升品合成曲线、分解产出与 `SecureRandom`（可注入 `LongSupplier`） |
| `L011SoulLockAndConcurrencyGuard.java` | 事务外幂等一次性建表（`l011_soul_lock`/`l011_soul_pity`/`l011_soul_combine_pity`/`p9_soul_slot`）、角色级公平 `ReentrantLock(true)` 串行锁、`WriteTxn(BEGIN IMMEDIATE)` 封装与 `DELETE` 清洁解锁语义 |
| `L011SoulForgeService.java` | 唯一权威锻造状态机：`0x0BA8` 强化、`0x24FC` 异种 3 合 1 升品、`0x3913` 分解、`0x4C4B`/`0x9D6A` 穿戴/卸下与锁定保护（删除 SQL 内联 `NOT EXISTS` 锁防线） |
| `L011SoulCapacityPolicy.java` | 唯一容量真相源（读取 `p12_progression_state`，默认 `16`、步长 `8`、上限 `256`）与分页（每页 16 槽）/越界判定策略 |
| `L011SoulSlotStore.java` | 事务外建表 `l011_soul_slot_meta`，在 `WriteTxn` 内守卫 `storeAtSlot`/`allocateFirstFreeSlot`/`moveOrSwap` 容量与锁定边界 |
| `L011SoulEquipSetStore.java` | 多槽灵魂装备页（`l011_soul_equip_slot`/`l011_soul_active_page`/`l011_soul_options`）、三道唯一性防刷战力守卫、`p9_souls.equipped` 同步与 `p3_status_revision` 触发器 |
| `L011SoulBonusCache.java` | 基于 `(owner, activePage, soulRowVersionHash)` 版本指纹的线程安全属性缓存与精准失效器 |
| `L011SoulPassiveBonusEngine.java` | 只读灵魂单石品阶强化属性、鉴定词条与 2/4/6 件套装共鸣汇总提供者，经 `L011FeatureFlags` 实时门控 |

### 1.2 单元测试类（`server-source/src/test/java/org/jfzr/expansion/`）

| 文件 | 覆盖范围 |
| :--- | :--- |
| `L011SoulProtocolWireTest.java` | `0x4498` 撞码消歧、鉴定词条落库、`0xF460`/`0xE61A`/`0x08E5` 线格式往返与字节兼容性回归 |
| `L011SoulForgeAndAntiDupeTest.java` | 强化/保底/回滚、异种 3 合 1 升品/别名/去重/锁定保护、事务外建表、`DELETE` 解锁、全包特性开关热回滚与 16 线程并发防双花压测 |
| `L011SoulCapacityAndSlotTest.java` | 动态扩容容量解析、分页越界阻断、历史超额只读兼容与槽位移动/交换原子性验证 |
| `L011SoulEquipResonanceAndCombatPowerTest.java` | 多槽灵魂装备页、同系列唯一性守卫、套装共鸣、缓存失效、零误差战力增量与运行期开关热回滚 |

## 2. 统一特性开关与热回滚规范

- **唯一开关属性**：`-Djfzr.l011.soul.enabled`（默认值 `true`）。
- **唯一读取入口**：`L011FeatureFlags.isSoulEnabled()`；全包 4 处门控入口（`L011Opcode0x4498Disambiguator.isEnabled()`、`L011SoulCapacityPolicy.isEnabled()`、`L011SoulForgeService.isEnabled()`、`L011SoulPassiveBonusEngine.isEnabled()`）均直接委托至 `L011FeatureFlags.isSoulEnabled()`，绝不在类加载期缓存静态布尔值。
- **秒级热回滚**：
  - 启动参数关闭：`-Djfzr.l011.soul.enabled=false`。
  - 运行期动态关闭：调用 `System.setProperty("jfzr.l011.soul.enabled", "false")` 或 `L011FeatureFlags.setSoulEnabled(false)`（或兼容入口 `L011SoulPassiveBonusEngine.setEnabled(false)`），4 个子模块均立即同步退回存量路径（被动引擎立即返回空映射，消歧器透传 `0x4498`，容量与锻造退回存量实现）。
  - 恢复默认开启：调用 `L011FeatureFlags.resetSoulEnabled()` 或设置 `-Djfzr.l011.soul.enabled=true`。
- **表结构零污染**：所有 `l011_*` 扩展表独立于 `p9_souls`/`p9_soul_slot`/`p9_goods`，回滚无需改动任何存量表 DDL。

## 3. 启动期事务外建表清单

服务端启动初始化阶段（`Bootstrap` / `Phase9Endgame.install` 之后，且位于任意 `WriteTxn` 之外）按序执行幂等建表：

```java
if (L011FeatureFlags.isSoulEnabled()) {
  L011SoulOptionStore.install(database);
  L011SoulEquipSetStore.ensureSchema(database);
  L011SoulSlotStore.ensureSchema(database);
  forgeService.ensureSchema();
}
```

> 说明：`L011SoulForgeService` 内部共享的 `L011SoulLockAndConcurrencyGuard` 亦会在每次 `inWriteTxn` 进入 `WriteTxn` 之前执行 `ensureSchemaOnce(db)` 兜底，彻底杜绝事务内 DDL 锁升级。

## 4. 分协议 / 分模块次日接线点

### 4.1 `0x4498` 撞码入口消歧（`Phase9GameplayRouter.handle` / `dispatchOutcome`）

在调用 `Phase9Wire.decode(inputPacket)` 之前执行：

```java
Packet effectivePacket = L011Opcode0x4498Disambiguator.normalizeForRouter(inputPacket);
```

- 开关开启且载荷为 8 字节 `II`（`slot >= 0`、`1 <= count <= 20`）时，自动改帧为 `0x4496` 分流至灵魂石开启并回发 `0xD47C`；
- 拍卖行查询（`>= 45B`）原样透传并回发 `0x004F`；既有 `0x4496` 保持 100% 兼容。

### 4.2 `0x632F` 鉴定词条与 `0xF460` / `0xE61A` / `0x08E5` 投影

- 在 `0x632F` 鉴定事务内落库词条：
  ```java
  if (L011FeatureFlags.isSoulEnabled()) {
    L011SoulOptionStore.identifyAndPersistOptions(connection, owner, oid, null, null);
  }
  ```
- `0xF460` 回包改用 `L011SoulWireCodec.encodeIdentifySoulReplyPacket(status, souls)` 输出真实 `IdentifiedOptions`。
- 登录同步装备灵魂（`0xE61A`）：`L011SoulWireCodec.projectPartialListPlayersEquipSouls(db, accountId, playerId, characterId)`。
- 穿脱灵魂广播套装变化（`0x08E5`）：`L011SoulWireCodec.projectChangeSoulEquipSets(db, playerId, session.playerSerial(), characterId)`。

### 4.3 唯一权威锻造服务委托（`0x0BA8` / `0x24FC` / `0x3913` / `0x4C4B` / `0x9D6A`）

在 `Phase9Endgame` / `GameContext` 持有单例共享守卫与服务实例（不要在外部嵌套 `WriteTxn`）：

```java
L011SoulLockAndConcurrencyGuard guard = new L011SoulLockAndConcurrencyGuard();
L011SoulForgeService forgeService =
    new L011SoulForgeService(db, guard, L011SoulForgeTables.DEFAULT_RANDOM_SOURCE, Clock.systemUTC());
```

在 `Phase9WireSoulInventory` 入口由 `L011FeatureFlags.isSoulEnabled()`（等价于 `L011SoulForgeService.isEnabled()`）门控委托：

- `0x0BA8`（`EnhanceSoul`）：`forgeService.enhanceSoul(owner, oid)`（要求 `identified=1` 且 `lvl < 15`，允许强化已穿戴灵魂并带 `AND equipped=?` 乐观校验，不改写穿戴状态）。
- `0x24FC`（`CombineSoul`）：校验 3 个互异 OID 后调用 `forgeService.combineSouls(owner, ids)`（严禁操作已穿戴或已锁定灵魂，支持 `LEGENDARY`/`MYTHIC` 别名查询）。
- `0x3913`（`DisassembleSoul`）：`forgeService.disassembleSouls(owner, ids)`（严禁操作已穿戴或已锁定灵魂，删除 SQL 内联 `NOT EXISTS` 锁防线）。
- `0x4C4B` / `0x9D6A`（`EquipSoul` / `UnequipSoul`）：`forgeService.equipSoul(owner, oid)` / `forgeService.unequipSoul(owner, oid)`。
- 锁定/解锁：`forgeService.setSoulLocked(owner, oid, locked)`（解锁执行 `DELETE` 清理，不残留 `locked=0` 墓碑行）与只读查询 `forgeService.isSoulLocked(owner, oid)`。

### 4.4 容量守卫与分页槽位管理（`L011SoulCapacityPolicy` / `L011SoulSlotStore`）

```java
if (L011FeatureFlags.isSoulEnabled()) {
  return L011SoulSlotStore.storeAtSlot(db, owner, kind, level, identified, targetSlot);
}
```

槽位移动/交换入口同理调用 `L011SoulSlotStore.moveOrSwap(db, owner, fromSlot, toSlot)`。历史超额灵魂遵循“只读兼容、禁增放行”。

### 4.5 被动属性与套装共鸣 2 行挂接（`PlayerStatusCalculator`）

在 `server-source/src/main/java/org/jfzr/game/PlayerStatusCalculator.java` 的 `applyCharacterBonuses(...)` 中（`CollectionPassiveService.bonuses(...)` 汇总之后）追加：

```java
      org.jfzr.expansion.l011.L011SoulPassiveBonusEngine.bonuses(
              db, equipmentSnapshot.characterId())
          .forEach((soulStatKey, v) -> extra.merge(soulStatKey, v, Double::sum));
```

若灵魂写路径提交后需主动失效缓存，可追加 `L011SoulBonusCache.invalidateForCharacter(db, owner)`；即使省略，读取时也会通过 `soulRowVersionHash` 自动检测漂移重算。

## 5. 本地编译与全量回归验收命令

```bash
# 1. 全量编译服务端
JAVA_TOOL_OPTIONS=-Xmx2g python3 server-source/build.py

# 2. 编译 4 个 L011 单元测试与既有 LoopG07 回归
CP="server-source/build/server.jar:$(echo app/lib/*.jar | tr ' ' :)"
mkdir -p /tmp/l011-verify
javac --release 21 -encoding UTF-8 -sourcepath server-source/src/test/java \
  -cp "$CP" -d /tmp/l011-verify \
  server-source/src/test/java/org/jfzr/expansion/L011SoulForgeAndAntiDupeTest.java \
  server-source/src/test/java/org/jfzr/expansion/L011SoulProtocolWireTest.java \
  server-source/src/test/java/org/jfzr/expansion/L011SoulCapacityAndSlotTest.java \
  server-source/src/test/java/org/jfzr/expansion/L011SoulEquipResonanceAndCombatPowerTest.java \
  server-source/src/test/java/LoopG07CollectionSoulRegression.java

# 3. 依次运行全部 5 个测试类（退出码均为 0 且输出 PASS）
for cls in \
  org.jfzr.expansion.L011SoulForgeAndAntiDupeTest \
  org.jfzr.expansion.L011SoulProtocolWireTest \
  org.jfzr.expansion.L011SoulCapacityAndSlotTest \
  org.jfzr.expansion.L011SoulEquipResonanceAndCombatPowerTest \
  LoopG07CollectionSoulRegression; do
  LC_ALL=C.UTF-8 java -ea -Xmx512m -cp "/tmp/l011-verify:$CP" "$cls"
done
```
