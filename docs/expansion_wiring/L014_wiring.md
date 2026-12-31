# L014 Expansion Wiring Guide: Title Meta Guard & Unified Sync Coordinator

## 1. Scope & File-Lock Compliance
- **Isolated package**: `org.jfzr.expansion.l014` (`L014TitleMetaGuard.java`, `L014TitleSyncCoordinator.java`)
- **Regression test**: `server-source/src/test/java/org/jfzr/expansion/L014TitleLifecycleGuardTest.java`
- **Zero-conflict guarantee**: No existing `.java` files modified; Astra off-limits files (`DailyTimer.java`, `QuestAuxiliaryDao.java`) remain untouched.

## 2. Next-Day Wiring Points

### 2.1 `QuestAuxiliaryDao.java` (lines 200-239)
- **Current issue**:
  - `ON CONFLICT` uses `expires_at <= 0 THEN 0`, promoting corrupted negative timestamps (`-1`) to permanent `0`.
  - `parsePeriodExpiry` falls back to `now + 7L * 86400L` (fail-open) on unrecognized non-empty `<PeriodOption>`.
- **Wiring target**:
  - Replace the body of `QuestAuxiliaryDao.saveTitleMeta(conn, owner, titleId, def)` with:
    ```java
    L014TitleMetaGuard.saveTitleMeta(
        conn, owner, titleId, def, System.currentTimeMillis() / 1000L);
    ```
  - Remove legacy `QuestAuxiliaryDao.parsePeriodExpiry`.

### 2.2 `QuestAuxiliarySync.java` (lines 56-62) & `QuestAuxiliaryCodec.java` (lines 16-34)
- **Current issue**:
  - `QuestAuxiliarySync.publish` pushes `0x23B5` from `questAuxiliaryDao.titles(...)` without checking `character_quest_title_meta` expiry and hardcodes permanent `ExpirationTime` (`271389657600000000L`).
- **Wiring target**:
  - Replace the `0x23B5` title loop in `QuestAuxiliarySync.publish` with `L014TitleSyncCoordinator.buildActiveTitlePackets(gameContext.database(), characterId, Instant.now().getEpochSecond())` (with existing per-session deduplication keyed by `characterId + ":title:" + view.oid()`).

### 2.3 `RoleBusinessFrames.java` (line 140)
- **Current issue**:
  - `case 8002` still delegates to legacy `this.panels.selectedTitleValues(inputSnapshot)` instead of `RoleSnapshotProjector.selectedTitleValuesAt`.
- **Wiring target**:
  - Delegate `case 8002` to `RoleSnapshotProjector.selectedTitleValues(this.ctx.database(), inputSnapshot.character().id())` (or `L014TitleSyncCoordinator.buildSelectedTitlesPacket`).

### 2.4 `P12ProgressionMiscService.java` (lines 528-531)
- **Current issue**:
  - `"TitleSystem"` (`0x9484`) only writes `title_expired_checked=CHECKED` without calling `TitleSelection.pruneExpiredAt` or refreshing `8002` + `0x221A`, causing up to 60s delay.
- **Wiring target**:
  - Hold a shared `L014TitleSyncCoordinator` instance (default 5-second per-character debounce).
  - On `"TitleSystem"` (`0x9484`), invoke:
    ```java
    titleSyncCoordinator.handleTitleExpired0x9484(
        gameContext, clientSession, Instant.now().getEpochSecond());
    ```
  - Only when expired slots are actually pruned will `8002` and `0x221A` (`ActorEquipmentStatusSync.publish`) be dispatched, preventing client-forged `0x9484` refresh storms.

## 3. Verification Commands
```bash
JAVA_TOOL_OPTIONS=-Xmx2g python3 server-source/build.py
# Compile & run L014TitleLifecycleGuardTest, TitleLifecycleFailClosedRegression, LoopG09TitleSnapshotCombatPowerRegression
```

---

<!-- Merged from PR #922 -->

# L014 工单线层编解码与精确 i32 回包网关挂载说明

## 1. 背景与根因

- **Opcode 错配**：`server-source/src/main/resources/opcodes.csv:1100,1302` 确认 `PetitionSystem::RequestSendPetition` 的原版哈希真值为 `0xCF2E (C2S) -> 0xAF0C (S2C)`，但现网 `Phase9Wire.java:82` 仅注册了兼容别名 `0xC50F -> 0x48CE`。
- **`RemainTime` 比特错位**：`server-source/src/main/resources/p12_s2c_catalog.tsv:598` 定义回包格式为 `Result|i32;RemainTime|i32`，但 `Phase9Replies.java:153` 按 `f32` 写入导致 `60` 编码为 `0x42700000`（客户端按 `i32` 解析约 35.3 年），且拒绝时恒为 `0`。
- **511 码元截断与静默吞包**：`Phase9Wire.java:152` 复用 `QuestCodec.readString`（上限 511 码元），且 `Phase9GameplayRouter.java:131-135` 捕获 `IllegalArgumentException` 后直接 `return true` 不回发 S2C 回执，导致客户端请求挂起。

## 2. 本阶段独立交付物（零存量文件修改）

- `server-source/src/main/java/org/jfzr/expansion/l014/L014PetitionWireCodec.java`
- `server-source/src/main/java/org/jfzr/expansion/l014/L014PetitionPacketHandler.java`
- `server-source/src/test/java/org/jfzr/expansion/L014PetitionCodecTest.java`

## 3. 次日挂载到 `Phase9GameplayRouter` 的 2 行路由委托

在次日合入挂载阶段，于 `server-source/src/main/java/org/jfzr/feature/Phase9GameplayRouter.java` 的 `handle(...)` 入口（**必须在 `!Phase9Wire.supports(inputPacket.opcode())` 之前**，以便同时拦截原版真值 `0xCF2E` 与兼容别名 `0xC50F`）添加以下 2 行委托：

```java
import org.jfzr.expansion.l014.L014PetitionPacketHandler;

// 位于 Phase9GameplayRouter.handle(...) 内、!isEnabled() 之后且 !Phase9Wire.supports(...) 之前：
if (L014PetitionPacketHandler.tryHandle(ctx, clientSession, inputPacket)) {
  return true;
}
```

### 挂载顺序说明

1. `Phase9GameplayRouter.handle(...)` 第 87-94 行当前先判断 `ctx/clientSession/inputPacket` 非空及 `isEnabled()`，随后检查 `!Phase9Wire.supports(inputPacket.opcode())`。
2. 由于 `0xCF2E` 尚未加入 `Phase9Wire`，若将两行委托放在 `Phase9Wire.supports(...)` 之后会导致 `0xCF2E` 漏过；置于其前即可无缝拦截 `0xCF2E` 与 `0xC50F` 并保留其他 56 个 Phase9 Opcode 行为不变。

## 4. 协议线格式与错误码契约

### 4.1 Opcode 映射

| 请求 Opcode (C2S) | 回包 Opcode (S2C) | 来源依据 |
|---|---|---|
| `0xCF2E` | `0xAF0C` | `opcodes.csv:1100,1302`（原版真值） |
| `0xC50F` | `0x48CE` | `Phase9Wire.java:82`、`p12_s2c_catalog.tsv:598`（兼容别名） |

### 4.2 C2S 净荷布局（上限 16384 字节）

1. `title`：UTF-16LE 宽字符串（`u16` 码元数含 NUL，内容上限 128 码元，强制 `\0` 终止、禁止内嵌 `\0`）
2. `content`：UTF-16LE 宽字符串（`u16` 码元数含 NUL，内容上限 2000 码元，强制 `\0` 终止、禁止内嵌 `\0`）
3. `category`：小端 `i32`（合法区间 `[0, 100]`）
4. 尾字节校验：`remaining() == 0`

### 4.3 S2C 回包布局（固定 8 字节）

- Offset `0..3`：`Result`（小端 `i32`）
- Offset `4..7`：`RemainTime`（小端 `i32`，钳制 `>= 0`，`60` 编码为 `3C 00 00 00`）

| `Result` 枚举值 | 常量名 | 含义 |
|---|---|---|
| `0` | `RESULT_OK` | 提交成功（`RemainTime` 为冷却秒数，默认 `60`） |
| `1` | `RESULT_MALFORMED_PACKET` | 解码失败（截断 UTF-16LE、缺失 NUL、内嵌 `\0`、尾字节残留、超 16384 字节、校验尾错误） |
| `2` | `RESULT_TITLE_EMPTY` | 标题为空或全空白 |
| `3` | `RESULT_TITLE_TOO_LONG` | 标题超过上限 |
| `4` | `RESULT_CONTENT_EMPTY` | 正文为空或全空白 |
| `5` | `RESULT_CONTENT_TOO_LONG` | 正文超过 2000 码元 |
| `6` | `RESULT_INVALID_CATEGORY` | 分类超出 `[0, 100]` |
| `7` | `RESULT_COOLDOWN_ACTIVE` | 冷却期内拒绝（`RemainTime` 为真实剩余冷却秒数） |
| `8` | `RESULT_QUOTA_EXCEEDED` | 未结工单上限或 24 小时配额已满 |
| `9` | `RESULT_INTERNAL_ERROR` | 持久化内部异常（显式回包不挂起客户端） |

## 5. 验证与回滚

- **独立单测**：编译并运行 `org.jfzr.expansion.L014PetitionCodecTest` 与既有 `PetitionHardeningRegression`。
- **回滚**：移除 `Phase9GameplayRouter.handle(...)` 中上述 2 行委托即可立即回退至既有 `Phase9Wire` 路径，不影响数据库表结构。

---

<!-- Merged from PR #938 -->

# L014 宠物探险单账本原子结算器挂载指南

## 1. 背景与根因（Probe 4）

- **缺陷路径**：`Phase9PetExpeditionLedger.java:235-242`（`grantCatalogReward`）在同一笔目录奖励发放中先调用 `game.credit(...)` 写入 `p9_goods`，紧接着调用 `HomesteadInventoryBridge.grantItem(...)` 写入 `character_inventory`。
- **重登翻倍**：角色重登时，`Phase9GameplayRouter.java:109` 触发 `Phase9Offline.touchAndSettleOnSessionActive` -> `redeemLegacyGoods`（`Phase9Offline.java:183-264`），自动将 `p9_goods` 中所有非 `P9_` 条目再次通过 `RewardInventory.give` 发入 `character_inventory`，导致 Probe 4 中 5 个物品重登后稳定翻倍为 10 个。
- **非法枚举风险**：存量 `settleSlotRewards` 仅判断 `claimMode != 0`，负数或越界 `claimMode`（如 `-1`/`99`）会落入特殊奖励分支并尝试扣除特殊领奖券。

## 2. 本次交付模块（零冲突新增）

- `server-source/src/main/java/org/jfzr/expansion/l014/L014PetExploreRewardSettler.java`
  - `grantCatalogReward(Connection, long, StockPetExpeditions.Reward)`：优先检测 `character_inventory`、`ItemInfo`、`inventory_tab_map` 是否就绪；就绪时**仅调用** `RewardInventory.give` 直接入包，**严禁再写 `p9_goods`**；仅当极简测试库缺失背包/物品表时回退写 `p9_goods`。
  - `validateClaimMode(int claimMode)`：严格校验 `claimMode ∈ {0, 1}`，拒绝 `-1`、`99` 等非法值。
  - `settleSlot(Database, StockPetExpeditions.Catalog, long, long, int, int)`：在单次 `WriteTxn.withFiveSecondWait` 事务内原子完成探险槽位核销、特殊券扣除与奖励入包；满包抛出 `RewardInventory.Full` 时整体回滚，不扣槽位、不扣券、不发部分奖励。
- `server-source/src/test/java/org/jfzr/expansion/L014PetExploreNoDoubleGrantTest.java`
  - 完整覆盖 Probe 4 重登不翻倍、`claimMode=-1/99` 拒绝、满包原子回滚与清包重试、历史 `p9_goods` 兼容兑现及极简库回退。

## 3. 次日挂载代码（2 行委托）

在 `server-source/src/main/java/org/jfzr/feature/Phase9PetExpeditionLedger.java` 中导入：

```java
import org.jfzr.expansion.l014.L014PetExploreRewardSettler;
```

将 `grantCatalogReward`（原 `235-242` 行）替换为以下 2 行委托实现：

```java
  private static Phase9ResponseData.RewardItem grantCatalogReward(
      Connection connection, Phase9Endgame game, long owner, StockPetExpeditions.Reward reward)
      throws Exception {
    var granted = L014PetExploreRewardSettler.grantCatalogReward(connection, owner, reward);
    return new Phase9ResponseData.RewardItem(granted.itemId(), granted.quantity(), 0L, "");
  }
```

> 可选同步加固：在 `settleSlotRewards` 入口增加 `L014PetExploreRewardSettler.validateClaimMode(claimMode);`（若协议层仍使用 `CLAIM_MODE_SPECIAL = 2`，需先在路由层归一化为 `0/1` 后再传入）。

## 4. 历史数据与回滚说明

- **历史老数据兼容**：本模块不修改 `Phase9Offline.java`，历史已写入 `p9_goods` 的非 `P9_` 老数据在重登时仍可由 `Phase9Offline.touchAndSettleOnSessionActive` 正常兑现入包。
- **快速回滚**：挂载后若需回退，仅撤销上述 2 行委托即可，无任何数据库 Schema 变更。

## 5. 验证命令

```bash
JAVA_TOOL_OPTIONS=-Xmx2g python3 server-source/build.py
javac --release 21 -encoding UTF-8 \
  -sourcepath server-source/src/test/java \
  -cp "server-source/build/server.jar:$(echo app/lib/*.jar | tr ' ' :)" \
  -d /tmp/l014-tc \
  server-source/src/test/java/org/jfzr/expansion/L014PetExploreNoDoubleGrantTest.java
LC_ALL=C.UTF-8 java -Xmx512m \
  -cp "/tmp/l014-tc:server-source/build/server.jar:$(echo app/lib/*.jar | tr ' ' :)" \
  org.jfzr.expansion.L014PetExploreNoDoubleGrantTest
```

---

<!-- Merged from PR #977 -->

# L014 次日挂载委托清单：账号级宠物状态锁仲裁器与 0x9912 保管箱模块

本批次严守**零冲突文件锁**，仅在 `org.jfzr.expansion.l014` 新增独立权威模块：

- `server-source/src/main/java/org/jfzr/expansion/l014/L014PetMutexArbiter.java`
- `server-source/src/main/java/org/jfzr/expansion/l014/L014PetStorageService.java`
- `server-source/src/test/java/org/jfzr/expansion/L014PetMutexAndStorageTest.java`

以下列出次日合并阶段将既有宠物、远征、活动与商店入口切换委托到 `L014` 的精确挂接点。

## 1. 账号级宠物状态锁仲裁器（`L014PetMutexArbiter`）挂载点

| 存量文件与行号 | 当前缺陷 | 次日挂载替换方案 |
| --- | --- | --- |
| `server-source/src/main/java/org/jfzr/feature/PetAndServantLifecycleService.java:1267-1833,2076,2604-2667` | 10 处宠物改造/换形/恢复原形/天赋转移/重鉴定/洗属性方法及 `isPetInExpeditionInTx` 落入 2 参 `isPetInExpedition(conn, petSerial)`，漏检 `owner`、`pet_id`（图鉴态 `pet_serial == 0`）与 `summoned`/`riding` | 在各改造写事务内统一调用 `L014PetMutexArbiter.assertPetIdleForMutation(connection, characterId, petId, petSerial)`，捕获 `MutexViolationException` 并映射为 `LifecycleException(Reason.PET_ON_EXPEDITION, ...)` |
| `server-source/src/main/java/org/jfzr/feature/P12PetTransformBridge.java:313-321` | `requireOwnedIdlePet` 仅调用 2 参 `PetAndServantLifecycleService.isPetInExpeditionInTx(conn, petSerial)`，漏检账号级跨角色、`pet_id` 与出战/乘骑态 | 替换为 `L014PetMutexArbiter.assertPetIdleForMutation(conn, characterId, pet.petId(), petSerial)`，捕获 `MutexViolationException` 后抛出 `BusinessRejectionException` |
| `server-source/src/main/java/org/jfzr/feature/P12KriPetEventService.java:482-508` | `isPetInExpedition(conn, characterId, petIndex)` 将小整数 `petIndex` 直接与 64 位 `p9_explore_pet_binding.pet_serial` 比对，无法命中真实远征宠物 | 先调用 `L014PetMutexArbiter.resolvePetRefByIndex(connection, characterId, petIndex)` 解析真实 `(petSerial, petId)`，若存在再调用 `L014PetMutexArbiter.findAccountBusyState(...)` 拦截并返回 `RESULT_PET_ON_EXPEDITION` |
| `server-source/src/main/java/org/jfzr/feature/Phase9WirePetGarden.java:24-63` | `pickAvailablePet` 查询账号级图鉴 `p4_account_collection(account_id)`，但仅按当前 `character_id` 过滤 `p9_explore_pet_binding` / `p19_pet_instance` / `p19_servant_ride_state`，允许同账号另一角色复派 | 委托调用 `L014PetMutexArbiter.pickAccountAvailablePet(connection, owner)`，确保账号级跨角色严格互斥 |
| `server-source/src/main/java/org/jfzr/feature/P12TownConvenienceService.java:343-437` | `0xFA1F` `executeSingleSlotSaleInTx` 仅检查 `equipped = 0`，未拦截远征/出战/乘骑态宠物 | 在 `loadSellableSlotInTx` 后、扣减库存前调用 `L014PetMutexArbiter.assertInventorySlotSellable(connection, ctx.characterId(), slotRow.resolvedTab(), req.slotIndex())`，捕获 `MutexViolationException` 抛出 `BusinessRejectionException` |

## 2. 宠物保管箱与 `0x9912` / `0xDF8A` 闭环（`L014PetStorageService`）挂载点

| 存量文件与行号 | 当前缺陷 | 次日挂载替换方案 |
| --- | --- | --- |
| `server-source/src/main/java/org/jfzr/feature/Phase9WirePetGarden.java:352-379` | `claimPetStorage`（`0xDF8A`）未校验 `oid > 0` 与 `rewardReceive ∈ {0, 1}`、直接 `(int) one(...)` 存在整型截断风险，且仅写入 `p9_goods` 未直发 `character_inventory` | 委托 `L014PetStorageService.deleteOrClaimStorage0xDF8AInTx(connection, ctx.owner, request.oid(0), request.i(1))`；回复包按 `L014PetStorageService.encodeDeletePetStorageReply0x911E(...)` 编码，并在成功后追加推送 `L014PetStorageService.encodeUpdatePetStorage0x9912(listStorageEntries(...))` |
| `server-source/src/main/java/org/jfzr/feature/Phase9PetExpeditionLedger.java:277` | `0x54C1` 领取仅判断 `claimMode != 0`，未对 `claimMode` 做白名单校验；满包/离线结算时缺乏保管箱入库上限管控 | 入口处先调用 `L014PetStorageService.validateClaimMode(claimMode)`；需转入保管箱时调用 `L014PetStorageService.enqueueStorageReward(connection, owner, itemId, count, game.root)` 并检查 `StorageStatus.STORAGE_FULL` |
| `server-source/src/main/java/org/jfzr/protocol/RolePlayerInfoNativeCodec.java:345` | 角色登录包 `PetStorageInfos` 恒为空数组，客户端无法获知既有保管箱条目 | 角色进入城镇/登录同步后，查询 `L014PetStorageService.listStorageEntries(conn, characterId)` 并通过会话发送 `L014PetStorageService.encodeUpdatePetStorage0x9912(entries)` |

## 3. 挂载后回归验证命令

```bash
JAVA_TOOL_OPTIONS=-Xmx2g python3 server-source/build.py
javac --release 21 -encoding UTF-8 -sourcepath server-source/src/test/java \
  -cp "server-source/build/server.jar:$(echo app/lib/*.jar | tr ' ' :)" \
  -d /tmp/tc \
  server-source/src/test/java/org/jfzr/expansion/L014PetMutexAndStorageTest.java \
  server-source/src/test/java/org/jfzr/feature/PetExpeditionMutexRegression.java \
  server-source/src/test/java/org/jfzr/feature/Phase9PetExpeditionRegression.java
LC_ALL=C.UTF-8 java -Xmx512m -cp "/tmp/tc:server-source/build/server.jar:$(echo app/lib/*.jar | tr ' ' :)" org.jfzr.expansion.L014PetMutexAndStorageTest
LC_ALL=C.UTF-8 java -Xmx512m -cp "/tmp/tc:server-source/build/server.jar:$(echo app/lib/*.jar | tr ' ' :)" org.jfzr.feature.PetExpeditionMutexRegression
LC_ALL=C.UTF-8 java -Xmx512m -cp "/tmp/tc:server-source/build/server.jar:$(echo app/lib/*.jar | tr ' ' :)" org.jfzr.feature.Phase9PetExpeditionRegression
```

---

<!-- Merged from PR #980 -->

# L014 GM 工单/举报审理与玩家回执接线说明

## 1. 模块边界与零冲突锁

- 所有代码严格隔离于 `org.jfzr.expansion.l014`：
  - `L014InputSanitizer.java`：文本控制字符净化、结单备注校验（禁控制字符、最大 500 字符）、CSV 防公式注入（前置 `'` 逃逸 `= + - @`）与 JSON 转义导出。
  - `L014GmPetitionService.java`：只读分页筛选（`listPetitions` / `listReports`）与原子审理结单（`resolvePetition`）。
  - `L014PetitionReceiptNotifier.java`：角色登录/城镇刷新时拉取未投递回执，事务内标记 `delivered_at` 并以纯文本 S2C 系统公告帧（`S2C_ANNONCE_WORLD_NOTICE`）下发。
- **零修改禁区**：未修改 `AdminControlPlane.java`、`ConsoleData.java`、`LiveGmOperator.java`、`GmCommunityOperations.java`、`AdminDbConsole.java`、`AchievementAndPetitionService.java`、`MailService.java` 及 `MailEscrow.java`。

## 2. 数据库表结构（自动幂等建表，仅在写路径触发）

- `l014_gm_petition_audit`：记录每次 GM 审理操作的 `audit_id`、`ticket_id`、`gm_account_id`、`previous_status`、`new_status`、`resolution_note`、`resolved_at`。
- `l014_petition_receipt`：记录玩家待投递回执 `(ticket_id PRIMARY KEY, character_id, gm_note, resolved_at, delivered_at)`，配套索引 `idx_l014_receipt_char_pending(character_id, delivered_at)`。
- 历史存量兼容：`listPetitions` 与 `resolvePetition` 均对 `p9_tickets` 使用 `LEFT JOIN p9_petition_status`，缺失状态行的存量工单默认视为 `OPEN`。

## 3. 次日挂载到 `AdminControlPlane` 的 2 行路由注册

在解除零冲突锁后，可在 `AdminControlPlane.dispatch(HttpExchange)`（认证通过之后）补充以下 2 行路由转发：

```java
if (!post && path.equals("/api/l014/petitions")) { reply(httpExchange, 200, L014GmPetitionService.listPetitions(db, q.get("status"), parseOptLong(q.get("ownerId")), parseOptLong(q.get("accountId")), parseInt(q.get("limit"), 50), parseInt(q.get("offset"), 0))); return; }
if (post && path.equals("/api/l014/petitions/resolve")) { reply(httpExchange, 200, L014GmPetitionService.resolvePetition(db, user.accountId(), parseLong(body.get("ticketId")), body.get("newStatus"), body.get("resolutionNote"))); return; }
```

> 若需同时暴露举报列表，可按同样模式挂载 `GET /api/l014/reports -> L014GmPetitionService.listReports(...)`。

## 4. 玩家登录/城镇刷新回执挂载点

在角色进入城镇或刷新城镇快照时调用（不触碰 `MailService.java`）：

```java
L014PetitionReceiptNotifier.deliverPendingReceipts(
    db, characterId, frame -> gameContext.sendPacket(session, frame));
```

## 5. 本地验证命令

```bash
JAVA_TOOL_OPTIONS=-Xmx2g python3 server-source/build.py
javac --release 21 -encoding UTF-8 -sourcepath server-source/src/test/java \
  -cp "server-source/build/server.jar:$(echo app/lib/*.jar | tr ' ' :)" \
  -d /tmp/l014_tc server-source/src/test/java/org/jfzr/expansion/L014GmPetitionWorkbenchTest.java
LC_ALL=C.UTF-8 java -Xmx512m \
  -cp "/tmp/l014_tc:server-source/build/server.jar:$(echo app/lib/*.jar | tr ' ' :)" \
  org.jfzr.expansion.L014GmPetitionWorkbenchTest
```

---

<!-- Merged from PR #1023 -->

# L014 隐藏成就判定器、幂等账本与 0x297C/0xE4FA 同步闭环挂载指南

本文档用于次日合并窗口将 `org.jfzr.expansion.l014` 一键挂载到副本权威结算、角色登录快照与战力属性汇总链路。当前扩展包已完整独立编译并通过并发回归验证，零修改既有核心文件。

## 1. 副本权威结算挂载（`StageClearRewards.java` / `StageRoom.java`）

在服务端权威副本结算事务提交后（严禁直接采信客户端上报的 `hitCount`/`deathCount`/`maxCombo`/`partySize`），调用 2 行注册代码并按序下发 `postCommitFrames()`（严格包含 `0xE4FA` 与 `0x297C`，绝不发送 `0x2448`）：

```java
var l014Outcome = new org.jfzr.expansion.l014.L014HiddenAchievementEvaluator()
    .onAuthoritativeStageClear(db, new org.jfzr.expansion.l014.L014HiddenAchievementEvaluator.AuthoritativeStageClearEvent(
        charId, stageId, difficulty, clearTimeSec, serverHitCount, serverDeathCount, serverMaxCombo, serverPartySize));
l014Outcome.postCommitFrames().forEach(session::sendPacket);
```

- 若触发 `l014Outcome.inventoryFullRollback()`，事务已完整回滚且未占用幂等账本，提示客户端清理背包后重试即可。
- 图鉴写入完成处与活动/GM 授予处分别调用 `onAuthoritativeCodexChange(...)` 与 `onAuthoritativeMemorialEvent(...)`。

## 2. 登录快照挂载（`RoleSnapshotProjector.java` / `RoleCreatedProjection.java`）

在构建 `RoleMiscInfo` 快照字段 `TitleSubGroupRewardStatus` 与 `TitleSubGroupStepReward` 时，接入 2 行只读无写入投影查询：

```java
var l014Catalog = org.jfzr.expansion.l014.L014HiddenAchievementCatalog.loadDefault();
miscInfo.put("TitleSubGroupRewardStatus",
    org.jfzr.expansion.l014.L014TitleSubGroupNotifier.projectRewardStatusEntries(conn, l014Catalog, characterId));
```

- 如需读取子组已达阶梯映射（`Map<String, Integer>`），调用 `L014TitleSubGroupNotifier.queryTitleSubGroupStepReward(conn, characterId)`。
- 所有查询方法均为纯只读，兼容只读快照库与尚未初始化 `l014_*` 表的老存档。

## 3. 战力与属性汇总挂载（`TitleSelection.java` / `StageCombatPowerCalculator.java`）

在汇总角色面板属性与战力时，将已解锁子组阶梯加成合并到基础属性 Map：

```java
var sgBonuses = org.jfzr.expansion.l014.L014TitleSubGroupNotifier.queryTitleSubGroupRewardStatus(
    conn, org.jfzr.expansion.l014.L014HiddenAchievementCatalog.loadDefault(), characterId);
sgBonuses.forEach((stat, val) -> totalStats.merge(stat, val.doubleValue(), Double::sum));
```

## 4. 协议真值锁定清单

| 协议名 | 原版真值 Opcode | 字段布局 | 禁发漂移值 |
| --- | --- | --- | --- |
| `TitleSystem.CompleteTitleSubGroup` | `0x297C` (`10620`) | `SubGroupId\|wstring` | — |
| `TitleSystem.ChangeTitleSubGroupStepReward` | `0xE4FA` (`58618`) | `SubGroupId\|wstring;NewStep\|u32` | 严禁 `0x2448` (`opcodes.csv:251`) |

---

# L014 工单与玩家举报安全网关挂载说明

## 1. 背景与目标

`org.jfzr.expansion.l014` 提供了账号 + 角色双维度防洪与严格白名单输入净化服务：

- `L014InputSanitizer`：拒绝 `\0`、Unicode 双向控制符（`U+202A`–`U+202E`、`U+2066`–`U+2069`、`U+200E`、`U+200F`、`U+061C`）及非换行 ISO 控制字符；禁止 `title`/`targetName` 出现 `\r`/`\n` 并限制长度（`title<=128`、`targetName<=64`）；对 `content`/`reason` 归一化 `\r\n` 为 `\n`、限制连续换行、限制长度（`content<=2000`、`reason<=512`）并执行纯文本 HTML 实体转义，杜绝日志伪造与存储型 XSS。
- `L014PetitionGuardService`：在 `WriteTxn.withFiveSecondWait(conn)` 原子事务中只读关联 `game_character(id -> account_id)`，通过持久化限流表防止同账号换角、并发竞争及删角重建绕过。

## 2. 幂等表结构与索引（`L014PetitionGuardService.ensureSchema`）

- `p9_petition_status(ticket_id PRIMARY KEY, status, resolution, updated_at)`
- `idx_p9_tickets_owner_created ON p9_tickets(owner, created)`
- `l014_petition_account_quota(account_id PRIMARY KEY, last_submit_at, daily_window_start, daily_count, open_count)`
- `l014_report_rate_guard(account_id PRIMARY KEY, last_report_at, daily_window_start, daily_count)`
- `idx_e2_user_reports_reporter_created ON e2_user_reports(reporter_id, created_at)`

## 3. 次日挂载代码（2 行委托）

当前变更严禁触碰 `Phase9WireTown.java` 与 `PlayerSubmissionStore.java`。次日切流窗口时，仅需将 `Phase9WireTown.petition` 的 `0xC50F` 分支替换为以下 2 行委托（`Phase9Expansion` 已在外层持有 `WriteTxn`）：

```java
org.jfzr.expansion.l014.L014PetitionGuardService.submitPetitionInTxn(
    connection, ctx.owner, request.text(0), request.text(1), request.i(2), ctx.now);
return 1;
```

玩家举报切流时，可将 `PlayerSubmissionStore.report` 委托至 `L014PetitionGuardService.submitReport(db, reporter, target, category, reason, now)`。

## 4. 限流与配额规格

| 维度 | 工单 (`submitPetition`) | 玩家举报 (`submitReport`) |
| --- | --- | --- |
| 账号冷却 | 60 秒 | 30 秒 |
| 未结工单上限 | 单账号 `<= 20` 条 | 不适用（`UNIQUE(reporter_id, target_name, category)` 去重） |
| 24 小时配额 | 单账号 `<= 50` 条 | 单账号 `<= 30` 条 |
| 分类范围 | `[0, 100]` | `[1, 8]` |
| 字段上限 | `title <= 128`, `content <= 2000` | `targetName <= 64`, `reason <= 512` |

## 5. 本地验证入口

```bash
cd server-source
JAVA_TOOL_OPTIONS=-Xmx2g python3 build.py
javac --release 21 -encoding UTF-8 \
  -cp "build/server.jar:../app/lib/*" \
  -d build/test-classes \
  src/test/java/org/jfzr/expansion/L014PetitionFloodAndInjectionTest.java
java -Xmx256m -cp "build/test-classes:build/server.jar:../app/lib/*" \
  org.jfzr.expansion.L014PetitionFloodAndInjectionTest
```

---

## 解禁窗口基线回归一键修复清单

为守护 R4 批量合并后暴露的三处基线回归断点，L014 独占路径已沉淀镜像守护测试 `server-source/src/test/java/org/jfzr/expansion/L014BaselineGuardTest.java`，并在解禁窗口按以下精确行号完成 3 项存量补丁：

| 序号 | 存量文件与精确行号 | 根因说明 | 修复动作 |
| --- | --- | --- | --- |
| 1 | `server-source/src/test/java/LoopG09TitleSnapshotCombatPowerRegression.java:223,821` | PR #1734（`bbf8edf52`）将 `TitleLifecycle.stackedExpiry` 饱和上限改为 `TitleLifecycle.MAX_SAFE_EXPIRES_AT_SEC`，第 223 行与第 821 行仍断言旧上限 `Long.MAX_VALUE` | 导入 `TitleLifecycle`，将 `clamped == Long.MAX_VALUE` 与 `saturated == Long.MAX_VALUE` 更新为 `TitleLifecycle.MAX_SAFE_EXPIRES_AT_SEC` |
| 2 | `server-source/src/main/java/org/jfzr/data/dao/InventorySerialAllocator.java:210,225-233` 与 `server-source/src/test/java/org/jfzr/feature/Phase9PetExpeditionRegression.java:226-229,620-632,694-704` | `computeLiveNext` / `isUidOccupied` 未探测 `character_inventory.item_serial_hi` 列存在性，在精简表上抛 `SQLITE_ERROR: no such column: item_serial_hi`；合并提交 `cbb5a7693` 在 `Phase9PetExpeditionRegression` 残留已被 `80c2520e6` 取代的旧 `p9_goods` 断言 | `InventorySerialAllocator` 先以 `PRAGMA table_info(character_inventory)` 探测 `item_serial_hi`，缺列时降级为 `SELECT COALESCE(MAX(item_serial), 0) FROM character_inventory`（不改生产库 64 位高位逻辑）；同步为 `seedDatabase` 补齐 `item_serial_hi` 列并清理 `:620`/`:694` 矛盾断言 |
| 3 | `server-source/src/main/java/org/jfzr/feature/Phase9WirePetGarden.java:71-74` | 合并提交 `4d99c496c` 将 `listAvailablePets` 截断为仅返回单元素 `pickAvailablePet`，导致 `selectPetForArea` 丧失多宠魅力择优能力 | 恢复 `listAvailablePets` 返回全部未被占用（未远征/未召唤/未骑乘）的可用宠物列表，并保持 `ORDER BY c.collection_id`（`pet_id ASC`）确定性排序 |

### 基线守护与回归验证命令

```bash
JAVA_TOOL_OPTIONS=-Xmx2g python3 server-source/build.py
javac --release 21 -encoding UTF-8 -sourcepath server-source/src/test/java \
  -cp "server-source/build/server.jar:$(echo app/lib/*.jar | tr ' ' :)" \
  -d /tmp/l014-guard \
  server-source/src/test/java/org/jfzr/expansion/L014BaselineGuardTest.java \
  server-source/src/test/java/LoopG09TitleSnapshotCombatPowerRegression.java \
  server-source/src/test/java/org/jfzr/feature/Phase9PetExpeditionRegression.java
LC_ALL=C.UTF-8 java -Xmx512m -cp "/tmp/l014-guard:server-source/build/server.jar:$(echo app/lib/*.jar | tr ' ' :)" org.jfzr.expansion.L014BaselineGuardTest
LC_ALL=C.UTF-8 java -Xmx512m -cp "/tmp/l014-guard:server-source/build/server.jar:$(echo app/lib/*.jar | tr ' ' :)" LoopG09TitleSnapshotCombatPowerRegression
LC_ALL=C.UTF-8 java -Xmx512m -cp "/tmp/l014-guard:server-source/build/server.jar:$(echo app/lib/*.jar | tr ' ' :)" org.jfzr.feature.Phase9PetExpeditionRegression
```
