# L003 转职券系统权威接线手册（`town.classChange` 对齐版）

> 本文档为 L003 转职券系统的**单一权威接线契约**，取代早期 5 个独立 PR 机械拼接产生的冲突说明。严格区分「(a) 本 PR 写锁内已交付组件」与「(b) 次日集中合入（wiring day）最小共享文件改动清单」。

---

## 1. 模块边界与交付清单

### (a) 本 PR 写锁内已交付组件（`org.jfzr.expansion.l003`）

本 PR 严格遵守 200 路并发零冲突写锁，未修改任何存量共享 `.java` 文件（零改动 `SceneOwnership.java`、`GameHandler.java`、`OpcodeCatalog.java`、`P12WaveRouter.java`、`P12SocialService.java`）：

- **协议与路由门面**：
  - `L003ClassChangeEndpoint`：定义唯一权威路由名常量 `ROUTE_NAME = "town.classChange"`，承接 `0x259A -> 0x2724` 与 `0xA970 -> 0x3768` 双 Opcode 链路；提供只读函数式 AOI 回调绑定点 `bindAoiHooks(Supplier<SpatialAoiGrid.Scenes>, Supplier<VillagePositionStream>)`；已将历史入口 `tryHandleFromWaveRouter` 标注 `@Deprecated` 并在 `context == null` 时强制 fail-closed 返回 `ERR_SERVICE_UNAVAILABLE (7)`。
  - `L003ClassChangeCodec`：版本化 C2S 编解码器（`V1_TAB_SLOT_TARGET_CLASS` / `V2_ITEM_UID_TARGET_CLASS`）与严格 4 字节小端 S2C `i32` 结果编码器。
  - `L003ClassChangeService`：事务提交契约（仅 `transactionCommitted == true && resultCode == 0` 才允许返回 `Result=0`）。
- **安全区双检门禁与提交后同步**：
  - `L003SafeZoneGate`：写锁前预检 + `BEGIN IMMEDIATE` 内二次复检（会话态、内存交易互斥与 12 张跨系统表）。
  - `L003PostCommitSync`：保留 16 参数 `SyncRequest` 兼容，新增 `afterCommit(ctx, session, request, aoiSupplier, villagePositionsSupplier)` 函数式回调入口，并保持 `aoi == null` 回退至 `ctx.sessions().byStage(Stage.GAME)`、`villagePositions == null` 跳过 `introduced(...)` 的安全降级契约。
- **鉴权、血统、扣券、装备卸回与技能迁移**：
  - `L003ClassChangeAuthenticator`、`L003ClassLineagePolicy`、`L003VanillaLineageCatalog`、`L003VoucherCatalog`、`L003ErrorCode`、`L003RejectionException`。
  - `L003EquipmentCompatibilityService`、`InsufficientInventorySpaceException`。
  - `L003SkillMigrationEngine`（新增复用外部连接的 `migrateInTxn(Connection, Request)`）、`L003CharacterLockTable`、`L003SkillLedgerSupport`、`L003SkillStateSupport`。
- **离线契约与功能回归测试**：
  - `L003WiringContractTest`、`L003ProtocolCodecTest`、`L003VoucherAndLineageTest`、`L003EquipmentRollbackTest`、`L003SafeZoneAndAoiTest`、`L003SkillRefundAndConcurrencyTest`。

---

## 2. 端到端单一 `WriteTxn` 编排契约与唯一扣券点

所有转职写操作必须在 `L003SafeZoneGate.executeGuarded(...)` 开启的**同一笔 `WriteTxn`（`BEGIN IMMEDIATE`）与同一 `Connection`** 内顺序完成，严禁在事务内调用自开新连接/新事务的方法（否则将触发 SQLite 单写锁 5 秒 `SQLITE_BUSY` 自死锁）。

### 2.1 唯一扣券点与 `ClassType` / `ClassId` 类型桥接

- **唯一扣券入口**：`L003ClassChangeAuthenticator.authenticateAndConsumeInTx(txConn, authRequest)` 负责核验 7 个原版可转职母系血统、拒绝未一转与 5 外传职业、核验转职券归属/堆叠/有效期/等级区间，并在同事务内调用 `InventoryActionDao.consumeInventoryStackInTx(...)` 完成权威扣券。
- **类型桥接**：`AuthorizationReceipt#lineage()` 返回的 `L003ClassLineagePolicy.LineageDecision` 同时提供两套字段，消除 `int` / `String` 类型分裂：
  - **数值职业类型（`int`）**：`lineage.oldClassType()` / `lineage.nextClassType()`
    - 传入 `L003EquipmentCompatibilityService.unequipIncompatibleInTxn(txConn, characterId, lineage.nextClassType())`。
    - 传入 `new L003SkillMigrationEngine.Request(characterId, lineage.oldClassType(), lineage.nextClassType(), null, voucherUid)`，并通过 `migrationEngine.migrateInTxn(txConn, ...)` 复用外层 `txConn`。
  - **职业代码字符串（`String`）**：`lineage.oldClassId()` / `lineage.nextClassId()`
    - 在 `tx.commit()` 成功后传入 `L003PostCommitSync.SyncRequest` 的 `oldClass` / `newClass` 字段。
- **禁止双重扣券**：调用 `L003SkillMigrationEngine.migrateInTxn(...)` 时**必须**将 `voucherInventoryId` 置为 `null`（仅传入非空 `voucherUid` 作为 `character_class_change` 的幂等键 `l003:voucher:<uid>`），跳过技能迁移引擎内部的扣券分支，杜绝双重扣券。

### 2.2 权威编排示例

```java
L003SafeZoneGate gate = new L003SafeZoneGate(P12SocialService::isCharacterInTradeOrPending);
L003SkillMigrationEngine migrationEngine =
    new L003SkillMigrationEngine(ctx.database(), lockTable, 0L);

L003SafeZoneGate.GuardedOutcome<ClassChangeCommitPayload> outcome =
    gate.executeGuarded(
        ctx.database(),
        clientSession,
        characterId,
        character.name(),
        txConn -> {
          // 1. 唯一鉴权与权威扣券点（同 WriteTxn，不信任客户端 itemId）
          var auth =
              L003ClassChangeAuthenticator.authenticateAndConsumeInTx(
                  txConn,
                  new L003ClassChangeAuthenticator.Request(
                      characterId, tab, slotIndex, expectedInventoryRowId, targetClassId));
          var lineage = auth.lineage();

          // 2. 同事务扫描 character_equipment + p3_worn，全量预检背包容量后原子卸回不兼容装备/时装
          var unequip =
              L003EquipmentCompatibilityService.unequipIncompatibleInTxn(
                  txConn, characterId, lineage.nextClassType());

          // 3. 复用同一 txConn 执行技能剥离、SP/AP 零误差返还、CAS 切职与新职业技能初始化
          //    voucherInventoryId 必须为 null（已由步骤 1 扣券），仅传非空 voucherUid 作为幂等键
          var migrated =
              migrationEngine.migrateInTxn(
                  txConn,
                  new L003SkillMigrationEngine.Request(
                      characterId,
                      lineage.oldClassType(),
                      lineage.nextClassType(),
                      null,
                      voucherUid));

          return new ClassChangeCommitPayload(auth, unequip, migrated);
        });

if (!outcome.committed()) {
  // WriteTxn 已自动回滚，零脏写；返回确定性非零错误码，严禁伪造 Result=0
  return L003ClassChangeService.ExecutionResult.rejected(
      outcome.decision().errorCode(), outcome.decision().detail());
}

// 4. 仅在 tx.commit() 成功后执行战斗态清零、本机刷新与城镇 AOI 广播（通过函数式回调注入 AOI）
var payload = outcome.value();
var lineage = payload.auth().lineage();
L003PostCommitSync.afterCommit(
    ctx,
    clientSession,
    new L003PostCommitSync.SyncRequest(
        lineage.oldClassId(),
        lineage.nextClassId(),
        payload.migrated().spBefore(),
        payload.migrated().spAfter(),
        payload.migrated().removedSkills(),
        payload.migrated().grantedSkills(),
        clearedQuickSlots,
        newQuickSlots,
        skillTabIndex,
        consumedVoucherBody,
        !payload.unequip().unequippedItems().isEmpty(),
        currentActorPayload,
        buffTickScheduler,
        null,
        null,
        System.currentTimeMillis()),
    L003ClassChangeEndpoint.aoiSupplier(),
    L003ClassChangeEndpoint.villagePositionsSupplier());
```

### 2.3 核心安全不变量

1. **安全区双检拦截**：校验会话态（`Stage.GAME`、活跃 channel、`villageEntry()`、`dungeonRunId() == null`、加载门关闭、HP > 0）、内存交易互斥与 12 张跨系统只读表（`pvp_match_queue`、`pvp_room_member`、`pvp_room_watcher`、`pvp_tournament_entry`、`pvp_guild_siege_entry`、`p14_auto_seat`、`raid_member`、`raid_join_requester`、`minigame_player`、`auction_listings(status='ACTIVE')`、`auction_bids(status='ACTIVE')`、`p12_special_attack_session(state <> 'IDLE')`）。
2. **全量预检与副表零损伤**：`L003EquipmentCompatibilityService` 先校验全部目标页签容量（`InventoryCapacityDao`），不足即抛 `InsufficientInventorySpaceException` 触发整笔回滚；合法槽位绝不落库 `slot_index=-1`，不触碰强化/镶嵌/附魔/染色副表。
3. **SP/AP 水位线与幂等键**：`L003SkillMigrationEngine` 删除旧技能前基于 `character_skill_reset_mark.last_id` 反算返还 SP/AP，写入唯一 `l003:voucher:<uid>` 推进水位线，防止洗点石二次退点与并发重放。
4. **提交后顺序与降级**：`L003PostCommitSync.afterCommit` 顺序清理 `StageCombatState`/`BuffTickScheduler`/觉醒/特攻态，推送本机 `0x2465`/`0xFE35`/`0x1AA5`/`0x187B`/`0xED8C`/换装/`0x221A`，并向同城镇 AOI 广播 `0xF7C0` → `0x5EEB`（`RoleBusinessFrames.otherPlayer`）→ `0x0F20`；当 `-Djfzr.p9.aoi=false`（`aoiSupplier.get() == null`）时安全回退至 `ctx.sessions().byStage(Stage.GAME)`，当 `villagePositions == null` 时跳过 `introduced(...)`。

---

## 3. 主干现状实证纠偏与协议守卫

1. **双 Opcode 实证与 C2S 布局守卫**：
   - 公式哈希链路（`opcodes.csv:L260,L266`）：C2S `0x259A` (`9626`) → S2C `0x2724` (`10020`)。
   - 客户端二进制链路（`p12_wire_schemas.tsv:L209`、`p12_s2c_catalog.tsv:L464`）：C2S `0xA970` (`43376`) → S2C `0x3768` (`14184`)，S2C 实证为严格 4 字节小端 `i32`（`serialize_va=0x017DF010`）。
   - `L003ClassChangeCodec` 保持显式 `WireSchemaVersion` 版本守卫（默认 `V1_TAB_SLOT_TARGET_CLASS`，备选 `V2_ITEM_UID_TARGET_CLASS`）；在反汇编或真机抓包最终锁定 C2S 字段顺序前，任何布局不匹配均 fail-closed 返回非零错误码。
2. **`P12InventoryTransformService.handleInventory` 现状纠偏**：
   - 在当前基线（`P12InventoryTransformService.java:L352-L357`）中，在线会话已由 `isOnlineOrMissing(clientSession)` 拦截并返回 `Result=1`，不再对在线会话返回伪成功 `Result=0`；仅离线/无 channel 回放路径仍落入 `inventory_op_a970` 计数。次日将 `0xA970` 纳入 `P12WaveRouter.DIRECT_OWNED_OVERLAP` 后，将彻底阻断 `P12WaveRouter` 对 `0xA970` 的二次处理。
3. **`TradeEscrowBook` 可见性纠偏**：
   - `org.jfzr.feature.TradeEscrowBook`（`TradeEscrowBook.java:L40`）为 `public final class`，并非包私有类；仅其成员 `currentTrade(...)`、`PENDING_BY_TARGET`、`TRADES_BY_ID` 为包私有，`CHAR_TO_TRADE` 为 `private`。因此推荐在 `org.jfzr.feature.P12SocialService` 中增加 1 行只读静态判定方法，消除 `L003SafeZoneGate` 运行期反射依赖。
4. **`tryHandleFromWaveRouter` 废弃与防空指针**：
   - `P12WaveRouter.dispatch(...)` 向 `dispatchInternal` 传入 `context = null`。因此**严禁**在 `P12WaveRouter.dispatchInternal` 中插入 `tryHandleFromWaveRouter`；生产接管统一采用 `P12WaveRouter.DIRECT_OWNED_OVERLAP` + `GameHandler.buildRoutes()`。`tryHandleFromWaveRouter` 已标注 `@Deprecated`，即便被遗留脚本以 `context == null` 调用也会立即 fail-closed 返回 `ERR_SERVICE_UNAVAILABLE (7)`。

---

## 4. 次日集中合入（wiring day）最小共享文件改动清单

> 本节改动**严禁在本 PR 中执行**，留待次日集中合入窗口按下列依赖顺序一次性合入。因路由名对齐 `"town."` 前缀，**无需修改 `SceneOwnership.java`**。

### 步骤 1：`server-source/src/main/java/org/jfzr/handler/GameHandler.java`

- **位置 1**：`buildRoutes()` 第 612–613 行之间（`bindPhaseCEAndCombatRoutes(index);` 之后、`return index.freeze(...)` 之前）：

```java
    index.game(
        org.jfzr.expansion.l003.L003ClassChangeEndpoint.ROUTE_NAME,
        (h, s, p) -> {
          org.jfzr.expansion.l003.L003ClassChangeEndpoint.bindAoiHooks(
              () -> h.aoi, () -> h.villagePositions);
          org.jfzr.expansion.l003.L003ClassChangeEndpoint.handle(h.ctx, s, p);
        },
        org.jfzr.expansion.l003.L003ClassChangeCodec.OP_C2S_FORMULA,
        org.jfzr.expansion.l003.L003ClassChangeCodec.OP_C2S_BINARY);
```

- **说明**：
  - `L003ClassChangeEndpoint.ROUTE_NAME` 为 `"town.classChange"`，以 `"town."` 开头，`SceneOwnership.defaultPolicyForDomain` 自动判定为 `ScenePolicy.TOWN_ONLY`，**零改动 `SceneOwnership.java`**。
  - Lambda 位于 `org.jfzr.handler` 包内，可合法读取包私有字段 `h.aoi` 与 `h.villagePositions` 并以只读 `Supplier` 注入，不将 `GameHandler` 可变字段暴露为 `public`（亦可在 `GameHandler` 构造器内调用一次 `bindAoiHooks(() -> this.aoi, () -> this.villagePositions)`）。

### 步骤 2：`server-source/src/main/java/org/jfzr/handler/OpcodeCatalog.java`

- **位置**：`scenePolicyByRoute(String routeName)` 第 257–279 行（`TOWN_ONLY` 分支）：
- **改动**：因 `OpcodeCatalog.scenePolicyFor` 仅对 `"combat."` 设前缀匹配而无 `"town."` 前缀规则，在 `TOWN_ONLY` 分支追加 `"town.classChange"`（与 `"town.travel"` 并列）：

```java
      case "endgame.Market",
          "endgame.Fishing",
          "endgame.Plant",
          "endgame.Collection",
          "endgame.Force",
          "economy.shop",
          "economy.enhance",
          "economy.dye",
          "economy.order",
          "character.bank",
          "town.travel",
          "town.classChange" -> ScenePolicy.TOWN_ONLY;
```

- **效果**：使 `GameHandler.dispatchTarget`（`L940-L944`）在副本场景直接拦截 `0x259A` 与 `0xA970`，不再落入默认的 `ScenePolicy.ANY`。

### 步骤 3：`server-source/src/main/java/org/jfzr/feature/P12WaveRouter.java`

- **位置**：`DIRECT_OWNED_OVERLAP` 第 55–59 行：
- **改动**：将 `0xA970` 加入 `DIRECT_OWNED_OVERLAP` 集合（由 20 项增至 21 项）：

```java
  private static final Set<Integer> DIRECT_OWNED_OVERLAP =
      Set.of(
          0x082F, 0x22E3, 0x327F, 0x4063, 0x4247, 0x4350, 0x6ED8, 0x6FCB,
          0x77D2, 0x8192, 0x8674, 0x8712, 0xA12B, 0xA970, 0xC01A, 0xC3A1,
          0xEA01, 0xF0B6, 0x67B6, 0xA84E, 0xFE79);
```

- **效果**：`P12WaveRouter.tryHandle`（`L160`）与 `dispatchInternal`（`L243`）在入口即返回 `false` 拒绝二次处理，彻底阻断 `0xA970` 经由 `P12WaveRouter` 进入 `P12InventoryTransformService`。

### 步骤 4：`server-source/src/main/java/org/jfzr/feature/P12SocialService.java`

- **改动**：新增 1 行只读静态判定方法（不改 `TradeEscrowBook` 写入路径），供 `new L003SafeZoneGate(P12SocialService::isCharacterInTradeOrPending)` 注入：

```java
  public static boolean isCharacterInTradeOrPending(int characterId, String characterName) {
    return TradeEscrowBook.currentTrade(characterId) != null
        || (characterName != null && TradeEscrowBook.PENDING_BY_TARGET.containsKey(characterName));
  }
```

### 步骤 5：同步更新 3 项主干回归测试（次日合入同批）

1. `server-source/src/test/java/org/jfzr/handler/ZenithDispatchRegression.java`（`L544-L568`）：`DIRECT_OWNED_OVERLAP` 增加 `0xA970`，预期计数由 `20` 更新为 `21`。
2. `server-source/src/test/java/org/jfzr/feature/RouterDefenseInDepthRegression.java`（`L26-L30`）：`DIRECT_OWNED_OVERLAP` 增加 `0xA970`。
3. `server-source/src/test/java/org/jfzr/redteam/fuzz/InventorySlotOverflowFuzzTest_PR1182.java`（`L33-L35`）：从 `UNIMPLEMENTED_INVENTORY_OPCODES` 移除已被真实接管的 `0xA970`。

---

## 5. 验证命令清单

### 5.1 本 PR 写锁内验证（在仓库根目录执行）

```bash
# 1. 构建服务端 jar
JAVA_TOOL_OPTIONS=-Xmx2g python3 server-source/build.py

# 2. 编译并运行新增接线契约测试与协议编解码测试
CP="server-source/build/server.jar:$(echo app/lib/*.jar | tr ' ' ':')"
mkdir -p /tmp/l003-wiring-tc
javac --release 21 -encoding UTF-8 -sourcepath server-source/src/test/java -cp "$CP" -d /tmp/l003-wiring-tc \
  server-source/src/test/java/org/jfzr/expansion/L003WiringContractTest.java \
  server-source/src/test/java/org/jfzr/expansion/L003ProtocolCodecTest.java
LC_ALL=C.UTF-8 java -ea -Xmx512m -cp "/tmp/l003-wiring-tc:$CP" org.jfzr.expansion.L003WiringContractTest
LC_ALL=C.UTF-8 java -ea -Xmx512m -cp "/tmp/l003-wiring-tc:$CP" org.jfzr.expansion.L003ProtocolCodecTest

# 3. 复跑既有 L003 测试
javac --release 21 -encoding UTF-8 -sourcepath server-source/src/test/java -cp "$CP" -d /tmp/l003-wiring-tc \
  server-source/src/test/java/org/jfzr/expansion/L003VoucherAndLineageTest.java \
  server-source/src/test/java/org/jfzr/expansion/L003EquipmentRollbackTest.java \
  server-source/src/test/java/org/jfzr/expansion/L003SafeZoneAndAoiTest.java \
  server-source/src/test/java/org/jfzr/expansion/L003SkillRefundAndConcurrencyTest.java
LC_ALL=C.UTF-8 java -ea -Xmx512m -cp "/tmp/l003-wiring-tc:$CP" org.jfzr.expansion.L003VoucherAndLineageTest
LC_ALL=C.UTF-8 java -ea -Xmx512m -cp "/tmp/l003-wiring-tc:$CP" org.jfzr.expansion.L003EquipmentRollbackTest
LC_ALL=C.UTF-8 java -ea -Xmx512m -cp "/tmp/l003-wiring-tc:$CP" org.jfzr.expansion.L003SafeZoneAndAoiTest
```

### 5.2 次日集中合入后全量主干回归验证

合入第 4 节全部共享文件补丁后，编译并运行以下主干回归，确认 0 失败：

- `org.jfzr.zenith.L047SceneSmugglingMatrixTest`
- `org.jfzr.handler.ZenithDispatchRegression`
- `org.jfzr.feature.RouterDefenseInDepthRegression`
- `org.jfzr.redteam.fuzz.InventorySlotOverflowFuzzTest_PR1182`
- `org.jfzr.handler.UnregisteredAndIsolatedAuditRegression`
- `org.jfzr.handler.RouteExceptionIsolationRegression`
- 全部 `org.jfzr.expansion.L003*Test`
