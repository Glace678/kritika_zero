# L003 接线说明：转职单事务不兼容装备/时装原子卸回背包

## 1. 模块定位与文件边界

- 新增业务实现：`server-source/src/main/java/org/jfzr/expansion/l003/L003EquipmentCompatibilityService.java`
- 新增业务异常：`server-source/src/main/java/org/jfzr/expansion/l003/InsufficientInventorySpaceException.java`
- 新增回归测试：`server-source/src/test/java/org/jfzr/expansion/L003EquipmentRollbackTest.java`
- 零存量共享 `.java` 改动，不触碰 Astra 禁区。

## 2. 转职主事务接线方式

在转职编排层开启的同一 `WriteTxn` 内，与扣减转职券、更新 `game_character.class_id` 顺序执行：

```java
try (Connection conn = db.open();
    WriteTxn tx = WriteTxn.withFiveSecondWait(conn)) {
  // 1. 扣减转职券（校验归属与数量）
  // 2. 更新 game_character.class_id = targetClassId
  // 3. 同事务扫描 character_equipment + p3_worn 并原子卸回对应背包页签
  var unequipResult =
      L003EquipmentCompatibilityService.unequipIncompatibleInTxn(conn, characterId, targetClassId);
  tx.commit();
  // 4. 提交成功后刷新客户端装备快照、背包页签与 Wardrobe 属性面板
} catch (InsufficientInventorySpaceException full) {
  // WriteTxn.close() 自动执行 ROLLBACK，转职券/职业/装备/时装全部回滚
  // 向客户端返回背包空间不足错误码（full.errorCode() == "INVENTORY_FULL"），可附带 full.bagTabCode()
}
```

## 3. 核心契约与不变量

1. **职业白名单权威来源**：按目标职业 `targetClassId` 查询 `ClassInfo.EquipCategories`（`|` 分隔），`ItemInfo.EquipInfo_EquipCategory` 为空/空白的通用件保持穿戴，非空且不在白名单的条目纳入待卸清单。
2. **双表联扫与目标页签映射**：
   - `character_equipment`：经 `equipment_slot_map.inventory_tab`（缺省 `EQUIPMENT_TAB`）+ `inventory_tab_map(scope='ROLE')` 映射目标页签。
   - `p3_worn`：按 `tab == 3 ? PET_TAB(scope='PET') : AVATAR_TAB(scope='AVATAR')` 经 `inventory_tab_map` 映射目标页签。
3. **先全量预检、再逐件落库**：
   - 对每个目标页签调用 `InventoryCapacityDao.capacity(conn, characterId, bagTab)` 获取权威容量上限 `cap`。
   - 扫描 `character_inventory` 中 `equipped=0 AND slot_index>=0` 的已占槽位，按升序计算 `[0, cap)` 空闲槽位列表。
   - 任一页签 `freeSlots.size() < pendingItems.size()` 立即抛出 `InsufficientInventorySpaceException`，触发整笔 `WriteTxn` 回滚，绝不产生半提交。
4. **严格合法槽位键与副表零损伤**：
   - 逐件 `DELETE` `character_equipment` / `p3_worn`（断言 `executeUpdate() == 1`）并 `UPDATE character_inventory SET equipped=0, tab=?, slot_index=?, slot_key=SlotKey.of(slotIndex)`（断言 `executeUpdate() == 1`，绝不落库 `slot_index=-1`）。
   - 不修改或删除 `equipment_instance_status`、`equipment_instance_socket`、`equipment_instance_enchant`、`p3_dye` 等实例副表，确保强化/镶嵌/附魔/染色 100% 保留。
   - 严禁逐件调用自带独立事务的 `EquipmentActionDao.change()` 或 `Phase3Gear.change()`。

## 4. 本地验证命令

```bash
JAVA_TOOL_OPTIONS=-Xmx2g python3 server-source/build.py
mkdir -p /tmp/l003-tc
javac --release 21 -encoding UTF-8 \
  -cp "server-source/build/server.jar:$(echo app/lib/*.jar | tr ' ' ':')" \
  -d /tmp/l003-tc \
  server-source/src/test/java/org/jfzr/expansion/L003EquipmentRollbackTest.java
LC_ALL=C.UTF-8 java -ea -Xmx512m \
  -cp "/tmp/l003-tc:server-source/build/server.jar:$(echo app/lib/*.jar | tr ' ' ':')" \
  org.jfzr.expansion.L003EquipmentRollbackTest
```

---

<!-- Merged from PR #987 -->

# L003 转职鉴权器接线说明（Wiring Guide）

## 1. 模块边界与文件清单

本任务严格遵守 200 路并发文件锁，仅新增以下文件，未改动任何存量共享 `.java` 文件：

- `server-source/src/main/java/org/jfzr/expansion/l003/L003ErrorCode.java`
- `server-source/src/main/java/org/jfzr/expansion/l003/L003RejectionException.java`
- `server-source/src/main/java/org/jfzr/expansion/l003/L003VanillaLineageCatalog.java`
- `server-source/src/main/java/org/jfzr/expansion/l003/L003ClassLineagePolicy.java`
- `server-source/src/main/java/org/jfzr/expansion/l003/L003VoucherCatalog.java`
- `server-source/src/main/java/org/jfzr/expansion/l003/L003ClassChangeAuthenticator.java`
- `server-source/src/test/java/org/jfzr/expansion/L003VoucherAndLineageTest.java`

## 2. 权威鉴权与事务扣券接线

下游转职执行器或协议处理器应在自身的 `WriteTxn` 内直接调用 `L003ClassChangeAuthenticator.authenticateAndConsumeInTx(conn, request)`（或由独立入口调用 `authenticateAndConsume(database, request)`）：

```java
var request = new L003ClassChangeAuthenticator.Request(
    characterId, tab, slotIndex, expectedInventoryRowId, targetClassId);

try (Connection conn = database.open(); WriteTxn tx = new WriteTxn(conn)) {
  var receipt = L003ClassChangeAuthenticator.authenticateAndConsumeInTx(conn, request);
  // 1. 此处已由 L003ClassLineagePolicy 核验：非未一转基础职业、非 5 外传、同 ActionListId、非同职、同阶位（二转/EX 匹配 AwakeningProgressionDao）。
  // 2. 此处已由 L003VoucherCatalog 核验：character_inventory 归属/equipped=0/stack_count>=1/expire_time、ItemInfo 一致、SDB ClassChangeItemInfo 优先或原版 CN_Ticket_ClassChange_* 兜底、等级区间与目标匹配。
  // 3. 此处已在同一 WriteTxn 内调用 InventoryActionDao.consumeInventoryStackInTx(conn, (int) characterId, tab, slotIndex, 1) 完成权威扣券。
  // 4. 下游在此继续执行职业字段切换、技能/SP/快捷栏迁移与审计日志写入，最后统一 tx.commit()。
  tx.commit();
} catch (L003RejectionException rejected) {
  // 返回 rejected.errorCode() 给协议层；WriteTxn 关闭时自动回滚，背包与角色表零脏写。
}
```

## 3. 安全不变量

1. **绝不信任客户端 `itemId`**：`Request` 不接收客户端传入的 `itemId` 字符串，唯一真相来自服务端 `character_inventory` 与 `ItemInfo` 联表查询。
2. **SDB 优先 + 原版白名单兜底（Fail-Closed）**：
   - 若 SQLite 库内存在 `ClassChangeItemInfo` 表，则优先按表内 `VoucherType`（`GROUP` / `TARGET`）、`AllowedClasses`/`TargetClassId`/`ClassGroup`、`MinLevel`/`MaxLevel` 裁决；表中不存在的道具默认拒绝。
   - 若库内尚未导入 `ClassChangeItemInfo` 表，则按原版 `CN_Ticket_ClassChange_*` 规则解析（`AllLevel` 限定 Lv15~75，标准券限定 Lv15+），拒绝宝箱（`CN_Box_*` / `CN_TicketBox_*`）、药水、材料等一切非转职券道具。
3. **100% 忠于原版职业树**：
   - 7 个可转职母系：`WARRIOR`、`THIEF`、`MAGICGUNNER`、`F_SCYTHE_00`（仅开放 `F_SCYTHE_01` 血妖姬 / `F_SCYTHE_03` 魅罗刹，拒绝 `F_SCYTHE_02`）、`F_LOLITA_00`、`MONK`、`F_WARRIOR`。
   - 5 个外传职业（`SIDECHARACTER1`~`SIDECHARACTER5` 及 EX）恒定拒绝。
4. **先鉴权、后扣券**：所有检查通过后才调用 `InventoryActionDao.consumeInventoryStackInTx`，杜绝假道具或非法请求误扣库存。

## 4. 本地验证命令

```bash
cd server-source
JAVA_TOOL_OPTIONS=-Xmx2g python3 build.py --build-dir /tmp/jfzr-l003-build
javac --release 21 -encoding UTF-8 \
  -cp "/tmp/jfzr-l003-build/server.jar:../app/lib/*" \
  -d /tmp/jfzr-l003-build/test-classes \
  src/test/java/org/jfzr/expansion/L003VoucherAndLineageTest.java
java -Xmx256m \
  -cp "/tmp/jfzr-l003-build/test-classes:/tmp/jfzr-l003-build/server.jar:../app/lib/*" \
  org.jfzr.expansion.L003VoucherAndLineageTest
```

---

<!-- Merged from PR #993 -->

# L003 接入说明：单事务 ACID 技能剥离、SP/AP 零误差返还与角色级并发锁

## 1. 模块位置与硬文件锁边界

本模块严格收敛于以下新增路径，未修改任何存量共享 `.java` 文件：

- `server-source/src/main/java/org/jfzr/expansion/l003/L003CharacterLockTable.java`
- `server-source/src/main/java/org/jfzr/expansion/l003/L003SkillMigrationEngine.java`
- `server-source/src/main/java/org/jfzr/expansion/l003/L003SkillLedgerSupport.java`
- `server-source/src/main/java/org/jfzr/expansion/l003/L003SkillStateSupport.java`
- `server-source/src/test/java/org/jfzr/expansion/L003SkillRefundAndConcurrencyTest.java`

## 2. 上游接入方式（转职券 / 跨职切换服务）

1. 在服务端生命周期内持有共享的 `L003CharacterLockTable` 与 `L003SkillMigrationEngine` 实例：

```java
var lockTable = new L003CharacterLockTable();
var migrationEngine = new L003SkillMigrationEngine(ctx.database(), lockTable, 0L);
```

2. 当玩家发起转职券切换职业请求时，构造 `L003SkillMigrationEngine.Request` 并调用 `migrate(...)`：

```java
var request = new L003SkillMigrationEngine.Request(
    characterId,
    expectedOldClassId,
    targetClassId,
    voucherInventoryId, // 可为 null；非空时在同事务内原子扣减 1 个未装备券
    voucherUid          // 可为 null；非空时生成唯一 quest_id = "l003:voucher:" + voucherUid
);
L003SkillMigrationEngine.Result result = migrationEngine.migrate(request);
```

3. 拒绝原因通过 `L003SkillMigrationEngine.Rejected#reason()` 区分：
   - `LOCK_BUSY`：同角色已有并发切换事务在执行（立即失败或短超时拒单）。
   - `CLASS_MISMATCH`：角色当前 `class_id` 与预期旧职业不一致（CAS 拒绝）。
   - `VOUCHER_UNAVAILABLE`：转职券不存在、已装备或堆叠不足。
   - `DUPLICATE_VOUCHER_UID`：同一 `l003:voucher:<uid>` 已提交至 `character_class_change`。
   - `INVALID_CLASS_TRANSITION` / `INVALID_REQUEST`：非法参数或未知职业映射。

## 3. 单事务 ACID 顺序与不变量

`L003SkillMigrationEngine.migrate(...)` 先获取 `L003CharacterLockTable` 角色租约，再开启单笔 `WriteTxn.withFiveSecondWait(conn)`，按以下顺序执行：

1. 校验角色当前 `class_id`、`ClassInfo` 映射及 `character_class_change` 幂等键。
2. 如指定 `voucherInventoryId`，在同事务内原子扣减 `character_inventory`（`stack_count == 1` 删除，`> 1` 递减并校验影响行数 == 1）。
3. **删除旧技能前** 读取 `last_id = COALESCE(character_skill_reset_mark.last_id, 0)`：
   - 汇总 `character_skill_spending (id > last_id)` 的 `SUM(sp_cost)` 写回 `character_progression.skill_points`。
   - 联表 `Skill` 按 `(new_level - old_level) * SkillDetailInfo_AwakeningPointToLearn` 汇总 `refundAp`，若 `> 0` 调用公开方法 `AwakeningProgressionDao.addAwakeningPoints(conn, cid, refundAp)`。
4. 剥离非 `RoleSkill_%` 旧技能行，同步清理 `character_skill`、`character_protocol_skill`、`character_skill_event`，并清理 `character_item_quick_slot` 中与新职业默认快捷栏冲突或背包已不存在的失效条目。
5. 执行 CAS `UPDATE game_character SET class_id=?, updated_at=? WHERE id=? AND class_id=?`（断言影响行数 == 1），并向 `character_class_change` 插入唯一 `l003:voucher:<uid>`，借既有 `skill_reset_on_promotion` 触发器原子推进 `character_skill_reset_mark.last_id`（并读回校验水位线已推进）。
6. 写入新职业默认/初始技能（合并 `promotion_default_skill`、`ClassInfo.InitialSkills`、`ClassInfo.DefaultSkills` 与 `promotion_default_quick_slot`），调用 `SkillGrowthDao.synchronize(conn, cid)` 与 `SkillInstanceDao.value(conn, cid, skillId, level)` 补齐免费自动成长被动与协议 OID/事件。
7. 提交事务；任一步骤抛出异常均由 `WriteTxn.close()` 自动整笔回滚。

## 4. 事务边界禁令

- 严禁在外部 `WriteTxn` 内调用自建事务的 `ClassSkillDao` 写方法或 `QuickSlotDao.set()`。
- 仅允许复用支持外部 `Connection` 的公开方法：`AwakeningProgressionDao.addAwakeningPoints`、`SkillGrowthDao.synchronize`、`SkillInstanceDao.value`。

## 5. 本地验证命令

```bash
JAVA_TOOL_OPTIONS=-Xmx2g python3 server-source/build.py
CP="server-source/build/server.jar:$(echo app/lib/*.jar | tr ' ' ':')"
javac --release 21 -encoding UTF-8 -sourcepath server-source/src/test/java -cp "$CP" -d /tmp/tc \
  server-source/src/test/java/org/jfzr/expansion/L003SkillRefundAndConcurrencyTest.java \
  server-source/src/test/java/org/jfzr/feature/SkillRefundLedgerRegression.java \
  server-source/src/test/java/org/jfzr/data/dao/AwakeningAndSecondPromotionRegression.java
LC_ALL=C.UTF-8 java -Xmx512m -cp "/tmp/tc:$CP" org.jfzr.expansion.L003SkillRefundAndConcurrencyTest
LC_ALL=C.UTF-8 java -Xmx512m -cp "/tmp/tc:$CP" org.jfzr.feature.SkillRefundLedgerRegression /tmp/l003_verify_refund.db
LC_ALL=C.UTF-8 java -Xmx512m -cp "/tmp/tc:$CP" org.jfzr.data.dao.AwakeningAndSecondPromotionRegression
```

---

<!-- Merged from PR #1014 -->

# L003 双 Opcode 转职券路由挂载清单（次日合入指南）

## 1. 背景与实证来源
在基线 commit `7762519c` 中，`RequestUseClassChangeItem` 存在两套 Opcode 映射且均未进入真实 ACID 事务闭环：
- **公式哈希链路**（`server-source/src/main/resources/opcodes.csv` 第 260、266 行）：
  - C2S `0x259A` (`9626`, `RequestUseClassChangeItem`) -> S2C `0x2724` (`10020`, `UseClassChangeItemResult`)。
  - 基线状态：`GameHandler.buildRoutes()` 未注册 `9626` 且 `P12BinaryWireCodec.supportsC2s(9626)` 为 `false`，请求落入 `Preparation.UNREGISTERED` 后静默丢弃。
- **客户端二进制链路**（`server-source/src/main/resources/p12_wire_schemas.tsv` 第 209 行、`p12_s2c_catalog.tsv` 第 464 行）：
  - C2S `0xA970` (`43376`, `RequestUseClassChangeItem`) -> S2C `0x3768` (`14184`, `UseClassChangeItemResult`)。
  - S2C 实证结构：`serialize_va=0x017DF010`，`Result|i32|0|0`（严格 4 字节小端有符号 `i32`）。
  - 基线状态：`0xA970` 落入 `"binary"` 兜底 -> `P12WaveRouter` -> `P12WaveHandlers.populateCommonIdentity()` 预置 `Result=0` -> `P12InventoryTransformService.handleInventory()` 仅递增 `inventory_op_a970` 计数，返回伪成功 `0x3768 (Result=0)`。

> **C2S 字段顺序核实守卫**：`p12_wire_schemas.tsv` 不包含 C2S 字段定义。`L003ClassChangeCodec` 已显式采用版本化布局（默认 `V1_TAB_SLOT_TARGET_CLASS`：`u32 tabIndex + u16 slotIndex + wstring targetClassId`，备选 `V2_ITEM_UID_TARGET_CLASS`：`u64 itemInstanceUid + wstring targetClassId`）。待反汇编客户端 `serialize_va=0x017DF010` 对应 C2S 序列化函数或真机抓包确认后，再锁定生产 `WireSchemaVersion`；任何字段不匹配均 fail-closed 返回非零错误码。

---

## 2. 次日合入的 2 行注册代码

### 第 1 行：在 `GameHandler.buildRoutes()` 显式注册双 Opcode（位于 `index.freeze(...)` 之前）
文件：`server-source/src/main/java/org/jfzr/handler/GameHandler.java`（在 `bindPhaseCEAndCombatRoutes(index);` 之后、`return index.freeze(...)` 之前）

```java
    index.game(
        "l003.classChange",
        (h, s, p) -> org.jfzr.expansion.l003.L003ClassChangeEndpoint.handle(h.ctx, s, p),
        org.jfzr.expansion.l003.L003ClassChangeCodec.OP_C2S_FORMULA,
        org.jfzr.expansion.l003.L003ClassChangeCodec.OP_C2S_BINARY);
```

### 第 2 行：在 `P12WaveRouter.dispatchInternal()` 前置接管 `0xA970`（位于 `P12WaveHandlers.applyBusinessLogic(...)` 之前）
文件：`server-source/src/main/java/org/jfzr/feature/P12WaveRouter.java`（在 `if (P12RaidQueries.supports(opcode)) { ... }` 之后、`P12WaveStateDao stateDao = ...` 之前）

```java
    if (org.jfzr.expansion.l003.L003ClassChangeEndpoint.tryHandleFromWaveRouter(context, clientSession, packet, replySink)) {
      return true;
    }
```

---

## 3. `0xA970` 接管顺序与防伪成功机制

1. **主入口优先级（`GameHandler` / `UnifiedOpcodeDispatcher`）**：
   - `UnifiedOpcodeDispatcher.Builder.freeze()` 对每个 Opcode 使用 `Objects.requireNonNullElse(vanilla[op], fallback.vanilla())`。
   - 显式调用 `index.game(...)` 注册 `0x259A` 与 `0xA970` 后，二者在 `VANILLA` / `SOLO` / `ENDGAME` 三张槽位表中均覆盖 `fallback`（`"binary"` 与 `"unregistered"`）。
   - 因此实机线上请求进入 `GameHandler` 时，直接由 `L003ClassChangeEndpoint.handle(...)` 接管，**彻底绕过** `FeatureCommandRouter.binaryRequest()` 与 `P12InventoryTransformService`。
2. **纵深防御（`P12WaveRouter` 直调路径）**：
   - 若离线测试或次级路由直接调用 `P12WaveRouter.tryHandle(...)` 或 `P12WaveRouter.dispatch(...)` 传入 `0xA970`，第 2 行前置守卫会在 `P12WaveHandlers.populateCommonIdentity()`（预置 `Result=0`）与 `P12InventoryTransformService.handleInventory()`（递增 `inventory_op_a970`）**执行之前**拦截并转交 `L003ClassChangeEndpoint`。
   - 即使 `L003ClassChangeService` 尚未完成绑定，`L003ClassChangeEndpoint` 也会 fail-closed 返回 `ERR_SERVICE_UNAVAILABLE (7)`，**绝不返回 `Result=0`**，也不写任何 `inventory_op_a970` 伪进度计数。
3. **业务服务绑定**：
   - 服务端启动组装 `L003ClassChangeService` 后，调用 `L003ClassChangeEndpoint.bindDefaultService(service)` 完成事务层注入。

---

## 4. 合入后验证清单
1. 构建：`JAVA_TOOL_OPTIONS=-Xmx2g python3 server-source/build.py`（预期 0 错误）。
2. 协议单测：运行 `org.jfzr.expansion.L003ProtocolCodecTest`（验证 `0x259A -> 0x2724`、`0xA970 -> 0x3768` 及全量畸形包拒单）。
3. 路由与存量回归：运行 `ZenithDispatchRegression`、`UnregisteredAndIsolatedAuditRegression`、`P12TownConvenienceRegression` 与 `RouteExceptionIsolationRegression`，确认 `0x259A` 不再进入 `UNREGISTERED`、`0xA970` 不再落入 `P12InventoryTransformService` 伪成功兜底。

---

<!-- Merged from PR #1043 -->

# L003 安全区互斥门禁与城镇 AOI 实时外观广播接线说明

> 并发隔离说明：当前交付遵守 200 路并发硬文件锁，未修改任何存量共享 `.java` 文件；所有逻辑封装在 `org.jfzr.expansion.l003` 包内，合入主干后按下列最小挂点接入即可。

## 1. 安全区双检门禁接线（`L003SafeZoneGate`）

在切职/换职服务入口（例如处理 `0x259A` 的服务或事务协调器）中：

```java
L003SafeZoneGate gate = new L003SafeZoneGate(P12SocialService::isCharacterInTradeOrPending);

L003SafeZoneGate.GuardedOutcome<ClassChangeResult> outcome =
    gate.executeGuarded(
        ctx.database(),
        clientSession,
        characterId,
        character.name(),
        txConn -> applyClassChangeInTransaction(txConn, characterId, request));

if (!outcome.committed()) {
  int err = outcome.decision().errorCode(); // 非零错误码，不扣券、不改职、不清状态
  return rejectWithCode(err, outcome.decision().detail());
}
```

### 双检语义
1. **写事务前预检（`checkPreTransaction`）**：先校验会话态与内存交易互斥，再在只读连接上查验 12 张跨系统表，命中即快速拒单且不抢占 SQLite 写锁。
2. **`BEGIN IMMEDIATE` 内二次复检（`checkInImmediateTransaction`）**：获取写锁后立即重检会话态、内存交易互斥与 12 张表，杜绝预检与落库之间的 TOCTOU 竞态；若命中则 `rollback()`，保证零脏写。

### 拦截清单
- **会话态**：`stage == Stage.GAME`、`channel.isActive()`、`villageEntry()`、`dungeonRunId() == null`、`gate == null || !gate.isOpen()`、`combatPlayerHp() > 0.0`。
- **跨系统只读查表（12 张）**：`pvp_match_queue`、`pvp_room_member`、`pvp_room_watcher`、`pvp_tournament_entry`、`pvp_guild_siege_entry`、`p14_auto_seat`、`raid_member`、`raid_join_requester`、`minigame_player`、`auction_listings(status='ACTIVE')`、`auction_bids(status='ACTIVE')`、`p12_special_attack_session(state <> 'IDLE')`。
- **内存交易互斥**：覆盖 `TradeEscrowBook.CHAR_TO_TRADE`、`TRADES_BY_ID` 与 `PENDING_BY_TARGET`。

## 2. `TradeEscrowBook` 包私有只读挂点（1 行改动建议）

`org.jfzr.feature.TradeEscrowBook` 为包私有类。在未合入接线前，`new L003SafeZoneGate()` 默认通过只读反射探查 `CHAR_TO_TRADE`、`TRADES_BY_ID` 与 `PENDING_BY_TARGET`。

合入主干后，推荐在 `org.jfzr.feature.P12SocialService` 中仅新增 1 行只读静态判定方法（不改 `TradeEscrowBook` 写入路径），并作为回调传入 `new L003SafeZoneGate(P12SocialService::isCharacterInTradeOrPending)`：

```java
// org.jfzr.feature.P12SocialService（只增 1 行只读判定挂点）
public static boolean isCharacterInTradeOrPending(int characterId, String characterName) {
  return TradeEscrowBook.currentTrade(characterId) != null
      || (characterName != null && TradeEscrowBook.PENDING_BY_TARGET.containsKey(characterName));
}
```

## 3. 提交后清理与城镇 AOI 广播接线（`L003PostCommitSync`）

仅在 `tx.commit()` 成功返回后调用 `L003PostCommitSync.afterCommit(ctx, clientSession, syncRequest)`：

```java
L003PostCommitSync.SyncResult sync =
    L003PostCommitSync.afterCommit(
        ctx,
        clientSession,
        new L003PostCommitSync.SyncRequest(
            oldClassCode,
            newClassCode,
            oldSp,
            newSp,
            removedSkills,
            grantedSkills,
            clearedQuickSlots,
            newQuickSlots,
            skillTabIndex,
            consumedVoucherBody, // 0xED8C 扣券帧正文，无扣券可传 null
            unequippedOldWeapon, // 若卸下旧职业武器则为 true，触发 WearSync.publish
            currentActorPayload, // 可选：触发 ActorClassCodec.promotedClass 更新
            buffTickScheduler,   // ServerListenerRun / P12CombatReports 共享调度器
            gameHandler.aoi,     // SpatialAoiGrid.Scenes 实例
            gameHandler.villagePositions, // VillagePositionStream 实例
            System.currentTimeMillis()));
```

### 执行顺序不变量
1. **战斗态清零**：清理 `StageCombatState`（`blessings.clear()`、`casts.reset()`、`skillCooldownReadyMs.clear()`、`modifiers.clear()`）、`BuffTickScheduler.detachAll(playerSerial, true, nowMs)` 及自有 `FloorEffect`、`Phase8GameplayRouter.clearAwakeningState(cid)`、`SpecialAttackStateService.resetActiveSession(...)`。
2. **本机职业/技能/快捷栏/扣券/换装与面板重推**：`ActorClassCodec.promotedClass` → `0x2465`（职业与 SP）→ `0xFE35`/`0x1AA5` → `0x187B` → `0xED8C` → `WearSync.publish`（若卸装）→ 强制 `equipmentSnapshot(ctx.equipment().snapshot(cid))` → `actorStatusPublishedRevision(null)` → `ActorEquipmentStatusSync.publish(ctx, clientSession)`（发送 `0x221A`）。
3. **城镇 AOI 广播**：通过 `SpatialAoiGrid.Scenes.candidates(clientSession, ctx.sessions())` 筛选同村同分线可见活跃会话，对每个 `peer` 在独立 `try/catch` 中顺序发送 `0xF7C0` 销毁帧 → 新职业/新装备实体重建帧（`RoleBusinessFrames.otherPlayer`，实际协议号 `0x5EEB`，与 `TownServiceRouter` 原生城镇入场广播一致）→ `0x0F20` 位置帧，并调用 `VillagePositionStream.introduced(...)` 更新位置流订阅；单个异常断线 `peer` 失败不阻断其他 `peer` 或主玩家。

---

# L003 单事务总编排器与 V1/V2 券寻址接线说明

## 1. 默认总编排器绑定（`L003DefaultClassChangeService`）

- `L003ClassChangeEndpoint` 已默认绑定 `L003DefaultClassChangeService.shared()`，调用 `L003ClassChangeEndpoint.defaultEndpoint()` / `handle(...)` / `tryHandleFromWaveRouter(...)` 即可直接进入单事务 ACID 闭环，不再返回 `ERR_SERVICE_UNAVAILABLE`。
- 若主干启动时希望注入自定义 `BuffTickScheduler`、`SpatialAoiGrid.Scenes`、`VillagePositionStream` 或 `P12SocialService::isCharacterInTradeOrPending`，可调用 `L003ClassChangeEndpoint.bindDefaultService(new L003DefaultClassChangeService(...))`。

## 2. 次日一键挂载的 2 行注册代码（与 `L003ClassChangeEndpoint` 签名完全匹配）

```java
// 1) GameHandler.buildRoutes()（index.freeze(...) 之前）：
index.game("l003.classChange", (h, s, p) -> org.jfzr.expansion.l003.L003ClassChangeEndpoint.handle(h.ctx, s, p), org.jfzr.expansion.l003.L003ClassChangeCodec.OP_C2S_FORMULA, org.jfzr.expansion.l003.L003ClassChangeCodec.OP_C2S_BINARY);

// 2) P12WaveRouter.dispatchInternal()（P12WaveHandlers.applyBusinessLogic(...) 之前）：
if (org.jfzr.expansion.l003.L003ClassChangeEndpoint.tryHandleFromWaveRouter(context, clientSession, packet, replySink)) { return true; }
```

## 3. 单笔 `BEGIN IMMEDIATE` 事务闭环与 V1/V2 寻址契约

1. **角色级并发串行化**：先获取 `L003CharacterLockTable` 租约，并发重放立即拒单（`ERR_LOCK_BUSY = 4201`）。
2. **单笔 `WriteTxn.withFiveSecondWait`（`BEGIN IMMEDIATE`）**：由 `L003SafeZoneGate.executeGuarded(...)` 统一持有单一 `Connection` 与事务边界，内部依次执行：
   - **安全区双检**：写锁内复检会话态、内存交易互斥与 12 张跨系统表。
   - **唯一扣券职责（`L003ClassChangeAuthenticator.authenticateAndConsumeInTx`）**：
     - **V1（`tab >= 0, slotIndex >= 0`）**：按 `(character_id, tab, slot_index)` 核验并调用 `InventoryActionDao.consumeInventoryStackInTx`。
     - **V2（`itemInstanceUid > 0`）**：在同事务内按 `(character_id, item_serial)`（兼容 64 位 `item_serial_hi` 与主键 `id` 回退）反查真实 `(tab, slot_index)`，核验归属/未装备/有效槽位后再调用 `InventoryActionDao.consumeInventoryStackInTx` 扣券一次。
   - **同事务技能与职业迁移（`L003SkillMigrationEngine.executeInTxWithSync`）**：复用调用方 `txConn`，零嵌套 `WriteTxn`、零二次扣券。
   - **同事务不兼容装备/时装退包（`L003EquipmentCompatibilityService.unequipIncompatibleInTxn`）**：满包立即抛 `InsufficientInventorySpaceException` 整笔回滚。
   - **状态版本递增**：同事务递增 `p3_status_revision`。
3. **仅提交后推送（`L003PostCommitSync.afterCommit`）**：仅当 `tx.commit()` 成功返回后推送本机 `0x2465`/`0xFE35`/`0x1AA5`/`0x187B`/`0xED8C`/`0x221A` 与城镇 AOI 广播；任何拒单或回滚严禁触发提交后推送。

## 4. 端到端验证命令

```bash
JAVA_TOOL_OPTIONS=-Xmx2g python3 server-source/build.py
CP="server-source/build/server.jar:$(echo app/lib/*.jar | tr ' ' ':')"
javac --release 21 -encoding UTF-8 -sourcepath server-source/src/test/java -cp "$CP" -d /tmp/l003-tc \
  server-source/src/test/java/org/jfzr/expansion/L003SingleTxOrchestratorTest.java
LC_ALL=C.UTF-8 java -ea -Xmx512m -cp "/tmp/l003-tc:$CP" org.jfzr.expansion.L003SingleTxOrchestratorTest
```
