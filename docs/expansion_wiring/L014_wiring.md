# L014 次日宿主挂载权威指南（基于 `main@c76e293b7` 真实契约）

> **文件锁合规声明**：本批次严格遵守 200 路零冲突文件锁，仅修改/新增：
> - `server-source/src/main/java/org/jfzr/expansion/l014/L014AdminBridgeAdapter.java`
> - `server-source/src/main/java/org/jfzr/expansion/l014/L014GameHostAdapter.java`
> - `server-source/src/test/java/org/jfzr/expansion/L014WiringContractCompileTest.java`
> - `docs/expansion_wiring/L014_wiring.md`
>
> **零修改存量宿主**：未触碰 `AdminControlPlane.java`、`Phase9GameplayRouter.java`、`Phase9WireTown.java`、`PlayerSubmissionStore.java`、`StageClearRewards.java`、`P12ProgressionMiscService.java`、`P12WaveHandlers.java`、`Phase9PetExpeditionLedger.java`、`Phase9WirePetGarden.java` 或任何 Astra 禁区文件。

---

## 0. 宿主挂载总览与安全不变量

| 序号 | 宿主文件（`main@c76e293b7` 精确行号） | 挂载适配器入口 | 核心安全/防回退不变量 |
| --- | --- | --- | --- |
| 1 | `AdminControlPlane.java` (`:67, :277, :539-546, :640-713`) | `L014AdminBridgeAdapter.listPetitions` / `listReports` / `resolvePetition` | 校验只读开关（`gm != null`）与 `user.role().name()`（拒绝 `VIEWER` 写操作与越权全服读）；返回 `Map`/`List` 兼容 `AdminSupport.json`；鉴权失败映射为 HTTP `403` 而非 `500` |
| 2 | `Phase9GameplayRouter.java` (`:114-129`) | `L014GameHostAdapter.isPetitionOpcode` + `tryHandlePetitionAfterWearSync` | **严格置于 `WearSync.selected(ctx, clientSession)` 之后**；同时拦截 `0xCF2E` 与 `0xC50F`；**明确取消 `Phase9WireTown.petition` 的 `0xC50F` 重复挂载** |
| 3 | `PlayerSubmissionStore.java` (`:45-78, :241-243`) | `L014GameHostAdapter.submitReport` | 自动通过 `toEpochSeconds` 归一化毫秒/秒时间戳（阈值 `100_000_000_000L`），确保 30 秒冷却与 24 小时配额在毫秒输入下不退化，并无抛异常封装 `ContractAndLuckyService.ActionResult` |
| 4 | `StageClearRewards.java` (`:66, :85-88, :426`) & `P12WaveHandlers.java` (`:59-94`) / `P12ProgressionMiscService.java` (`:200-232, :526-557`) | `L014GameHostAdapter.evaluateAndDispatchStageClear` & `handleTitleExpired0x9484` | 使用 `game.ctx.sendPacket(clientSession, frame)`（无失效 `session::sendPacket`）；从 `P12WaveHandlers` 透传 `GameContext` 到 `handleWave4AuxiliarySystems` 的 `"TitleSystem"`（`0x9484`，`:551-554`） |
| 5 | `Phase9WirePetGarden.java` (`:76, :438-476`) & `Phase9PetExpeditionLedger.java` (`:332-386`) | `L014GameHostAdapter.pickAvailablePet`（其余已修复段落**冻结保留现网实现**） | `pickAvailablePet` 返回 `String`（空值回退 `null`）；**严禁回退替换**现网 `HomesteadInventoryBridge.grantSingleSourceItem` 满包邮件兜底与 `claimMode ∈ {0, 1, 2}` 校验 |

---

## 1. GM 控制台挂载：`AdminControlPlane.java`

### 1.1 宿主真实契约（`main@c76e293b7`）
- `AdminAuth.Login`（`AdminAuth.java:23`）定义为 `record Login(String user, Role role, String csrf, long expires, String address)`，**不存在 `user.accountId()`**，且 `AdminAuth` / `AdminAuth.Role` 为包私有。
- `AdminControlPlane` 字段 `private final LiveGmOperator gm;`（`AdminControlPlane.java:67`）决定控制台只读/读写模式（`gm == null` 为只读模式）。构造函数（`:277`）接收 `Database db`（当前仅传入 `ConsoleData` 与 `SqliteWriteBatchEngine`，次日挂载时在类体保留 `private final Database db;` 即可）。
- `AdminControlPlane.handle`（`:539-546`）仅将 `AdminAuth.Denied` 映射为 `ex.status`，其他异常（包括 `SecurityException`）会落入 `catch (Exception)` 返回 `500 unavailable`。
- `AdminSupport.json(Object)`（`AdminSupport.java:30-64`）仅结构化序列化 `Map`/`Iterable`/`Number`/`Boolean`/`null`，其他对象（含 Java `record`）会被直接调用 `.toString()` 并编码为 JSON 字符串字面量。

### 1.2 次日挂载代码（2 行路由委托）
在 `AdminControlPlane.java` 导入 `org.jfzr.expansion.l014.L014AdminBridgeAdapter`（并在构造函数 `:277` 保留 `this.db = db;`），于 `dispatch(HttpExchange)`（`:640-713`，认证 `auth.validate(...)` 通过且位于 `if (post)` 兜底拒绝之前）：

```java
import org.jfzr.expansion.l014.L014AdminBridgeAdapter;

// 位于 AdminControlPlane.dispatch(HttpExchange) 内、auth.validate(...) 之后且 if (post) 兜底拒绝之前：
if (!post && path.equals("/api/l014/petitions")) { var res = L014AdminBridgeAdapter.listPetitions(db, user.role().name(), parse(httpExchange.getRequestURI().getRawQuery())); reply(httpExchange, res.status(), res.body()); return; }
if (!post && path.equals("/api/l014/reports")) { var res = L014AdminBridgeAdapter.listReports(db, user.role().name(), parse(httpExchange.getRequestURI().getRawQuery())); reply(httpExchange, res.status(), res.body()); return; }
if (post && path.equals("/api/l014/petitions/resolve")) { var res = L014AdminBridgeAdapter.resolvePetition(db, user.user(), user.role().name(), gm != null, body(httpExchange)); reply(httpExchange, res.status(), res.body()); return; }
```

### 1.3 鉴权与序列化保障
- **只读开关**：当 `gm == null`（`writesEnabled == false`）时，`resolvePetition` 强制返回 `BridgeResponse(403, {"error":"access_denied","reason":"read_only_console"})`，即使 `SUPER_ADMIN` 亦无法写入；`listPetitions`/`listReports` 仍允许 `SUPER_ADMIN` 与 `GM_OPERATOR` 只读查询。
- **RBAC**：`VIEWER`（或未知/空角色）在 `listPetitions`、`listReports`、`resolvePetition` 全部被拦截并返回 HTTP `403`（`{"error":"access_denied","reason":"insufficient_role"}`）。
- **403 映射**：`L014GmPetitionService.resolvePetition` 抛出的 `SecurityException`（无数据库 GM 权限或被封禁）被适配器捕获并映射为 HTTP `403`，绝不返回 `500`。
- **JSON 兼容**：`BridgeResponse.body()` 为纯 `Map<String, Object>` / `List<Map<String, Object>>`，`AdminSupport.json(res.body())` 输出合法结构化 JSON 对象，绝不输出 `PagedResult[...]` / `ResolutionResult[...]` 字符串。

### 1.4 玩家回执下发（可选城镇进入挂接点）
在角色进入城镇或刷新城镇快照时调用（不触碰 `MailService.java`）：
```java
org.jfzr.expansion.l014.L014PetitionReceiptNotifier.deliverPendingReceipts(
    ctx.database(), clientSession.characterId(), frame -> ctx.sendPacket(clientSession, frame));
```

---

## 2. 游戏服工单路由挂载：`Phase9GameplayRouter.java`（取消 `Phase9WireTown` 双挂载）

### 2.1 宿主真实契约（`main@c76e293b7`）
- `Phase9GameplayRouter.handle(...)`（`Phase9GameplayRouter.java:114-129`）依次检查：
  1. 会话有效性（`!clientSession.isRevoked()`、`ctx.sessions().isActiveAccountOwner(clientSession)`、`gate().isOpen()`、`characterId() > 0`、`isEnabled()`）
  2. `!Phase9Wire.supports(inputPacket.opcode())`（`:122`）——当前仅注册 `0xC50F`，不含原版真值 `0xCF2E`
  3. `!ctx.database().solo().enabled()`（`:123`）
  4. **`if (!WearSync.selected(ctx, clientSession)) { return true; }`（`:127-129`）** ——角色归属与选角守卫
- 若按旧文档在 `!Phase9Wire.supports(...)` 之前直接调用 `L014PetitionPacketHandler.tryHandle`，会绕过 `isRevoked()`、`isActiveAccountOwner()`、`gate().isOpen()` 以及 `WearSync.selected(ctx, clientSession)`！

### 2.2 次日挂载代码（严格置于 `WearSync.selected` 之后）
在 `server-source/src/main/java/org/jfzr/feature/Phase9GameplayRouter.java` 中：

1. 导入 `org.jfzr.expansion.l014.L014GameHostAdapter`。
2. 第 `122` 行放行 L014 工单 Opcode（保留全部前置会话守卫）：
```java
        || (!Phase9Wire.supports(inputPacket.opcode())
            && !L014GameHostAdapter.isPetitionOpcode(inputPacket.opcode()))
```
3. 紧接第 `129` 行 `if (!WearSync.selected(ctx, clientSession)) { return true; }` **之后**插入 2 行委托：
```java
    if (L014GameHostAdapter.tryHandlePetitionAfterWearSync(ctx, clientSession, inputPacket)) {
      return true;
    }
```

### 2.3 明确取消 `Phase9WireTown.petition` 重复挂载
- **禁止**再修改 `Phase9WireTown.java`（`:27-57`）的 `case 0xC50F` 分支。`0xCF2E`（回包 `0xAF0C`）与 `0xC50F`（回包 `0x48CE`）已由 `Phase9GameplayRouter` 在 `WearSync.selected` 之后统一截获并由 `L014PetitionPacketHandler` 返回精确小端 `i32 Result + i32 RemainTime`（8 字节回执），避免双挂载冲突。

---

## 3. 玩家举报挂载：`PlayerSubmissionStore.java`

### 3.1 宿主真实契约（`main@c76e293b7`）
- `PlayerSubmissionStore.report`（`PlayerSubmissionStore.java:45-78`）签名为：
  `static ActionResult report(Database db, long reporter, String target, int category, String reason, long now) throws SQLException`
- 上游调用方可能传入**毫秒级时间戳**（`System.currentTimeMillis()`）或秒级时间戳，现网 `:50, :241-243` 通过 `toEpochSeconds(now)`（阈值 `MILLIS_THRESHOLD = 100_000_000_000L`）归一化。
- `L014PetitionGuardService.submitReport` 期望秒级时间戳且在限流/重复/非法参数时抛出 `IllegalStateException`/`IllegalArgumentException`。若直接委托，毫秒时间戳会导致 30 秒冷却退化为 30 毫秒，且异常会穿透调用方。

### 3.2 次日挂载代码（1 行委托）
在 `server-source/src/main/java/org/jfzr/feature/PlayerSubmissionStore.java` 的 `report(...)`（`:45-78`）直接委托至 `L014GameHostAdapter.submitReport`：

```java
import org.jfzr.expansion.l014.L014GameHostAdapter;

  static ActionResult report(Database db, long reporter, String target, int category,
      String reason, long now) throws SQLException {
    return L014GameHostAdapter.submitReport(db, reporter, target, category, reason, now);
  }
```

- 适配器内部先执行 `L014GameHostAdapter.toEpochSeconds(now)` 归一化毫秒/秒时间戳，再调用 `L014PetitionGuardService.submitReport`，并将 `IllegalStateException`（冷却/配额/重复）、`IllegalArgumentException`（非法参数）与 `SQLException` 稳定封装为 `ContractAndLuckyService.ActionResult`（不抛异常）。

---

## 4. 称号结算、0x9484 过期刷新与生命周期挂载

### 4.1 副本权威结算隐藏成就：`StageClearRewards.java`（`:66, :85-88, :426`）
- **修正失效符号**：`Session` 不存在 `sendPacket` 方法，旧文档 `l014Outcome.postCommitFrames().forEach(session::sendPacket)` 无法编译；现网发送回包统一通过 `game.ctx.sendPacket(clientSession, packet)`（`StageClearRewards.java:66`）。
- **次日挂载位置**：在 `StageClearRewards.publishClearUpdates(...)`（由 `:86` 在 `result.committed()` 事务提交成功后调用，末尾 `:426` `dispatchPostClearRankingAndMentorHooks(...)` 附近）追加 2 行委托（严禁使用客户端自报 `hitCount`/`deathCount`/`maxCombo`/`partySize`，仅使用服务端权威统计值）：

```java
import org.jfzr.expansion.l014.L014GameHostAdapter;
import org.jfzr.expansion.l014.L014HiddenAchievementEvaluator;

// 位于 StageClearRewards.publishClearUpdates(...) 末尾（:426 附近，事务已提交）：
L014GameHostAdapter.evaluateAndDispatchStageClear(
    game.ctx,
    session,
    new L014HiddenAchievementEvaluator.AuthoritativeStageClearEvent(
        character.id(), stageId, result.difficulty(), clearTimeSec,
        serverHitCount, serverDeathCount, serverMaxCombo, serverPartySize));
```

- **协议真值锁定**：仅下发 `0xE4FA`（`ChangeTitleSubGroupStepReward`）与 `0x297C`（`CompleteTitleSubGroup`），严禁下发漂移值 `0x2448`（`opcodes.csv:251`）。
- 登录快照与战力汇总只读挂载保持不变：
  - `RoleSnapshotProjector.java` / `RoleCreatedProjection.java`：`L014TitleSubGroupNotifier.projectRewardStatusEntries(conn, L014HiddenAchievementCatalog.loadDefault(), characterId)` 与 `queryTitleSubGroupStepReward(conn, characterId)`。
  - `TitleSelection.java` / `StageCombatPowerCalculator.java`：`L014TitleSubGroupNotifier.queryTitleSubGroupRewardStatus(conn, L014HiddenAchievementCatalog.loadDefault(), characterId)`。

### 4.2 `0x9484` 称号过期即时刷新：`P12WaveHandlers.java` & `P12ProgressionMiscService.java`
- **宿主真实签名与行号（`main@c76e293b7`）**：
  - `P12WaveHandlers.applyBusinessLogic`（`P12WaveHandlers.java:59-95`）已持有 `GameContext context`，其中 `case 1`（`:72-80`）已透传 `context`，但 `case 4`（`:87-89`）尚未透传 `context`。
  - `P12ProgressionMiscService.handleWave4`（`P12ProgressionMiscService.java:200-232`）在第 `:228` 行调用 `handleWave4AuxiliarySystems(stateDao, characterId, clientSession, systemName, packet, overrides)`。
  - `P12ProgressionMiscService.handleWave4AuxiliarySystems`（`P12ProgressionMiscService.java:526-557`）在 **第 `:551-554` 行** 处理 `"TitleSystem"`（`0x9484`）。
- **次日挂载步骤**：
  1. 在 `P12WaveHandlers.java:87-89` 将 `context` 透传给 `P12ProgressionMiscService.handleWave4(context, stateDao, characterId, clientSession, routeSchema.systemName(), packet, overrides)`（保留原 6 参重载委托传入 `null` 以兼容旧单测）。
  2. 在 `P12ProgressionMiscService.java` 增加共享实例 `private static final L014TitleSyncCoordinator TITLE_SYNC_COORDINATOR = new L014TitleSyncCoordinator();`，并透传 `GameContext context` 至 `handleWave4AuxiliarySystems`（`:526-557`）。
  3. 在 `"TitleSystem"` 分支（`:551-554`）写入状态后追加 1 行委托：
     ```java
     if ("TitleSystem".equals(systemName)) {
       stateDao.upsertProgressionState(characterId, "title_expired_checked", "CHECKED", 1);
       L014GameHostAdapter.handleTitleExpired0x9484(TITLE_SYNC_COORDINATOR, context, clientSession);
       return;
     }
     ```
  - 当 `context == null` 时适配器安全无副作用返回；真实会话下由 5 秒角色级防抖协调器仅在确实卸载过期槽位时下发 `8002` + `0x221A`（`ActorEquipmentStatusSync.publish`）。

### 4.3 称号元数据与同步辅助挂接点（按需次日接入）
- `QuestAuxiliaryDao.java:200-239`：`saveTitleMeta(conn, owner, titleId, def)` 委托 `L014TitleMetaGuard.saveTitleMeta(conn, owner, titleId, def, System.currentTimeMillis() / 1000L)`。
- `QuestAuxiliarySync.java:56-62`：`0x23B5` 推送改用 `L014TitleSyncCoordinator.buildActiveTitlePackets(gameContext.database(), characterId, Instant.now().getEpochSecond())`。
- `RoleBusinessFrames.java:140`：`case 8002` 委托 `RoleSnapshotProjector.selectedTitleValues(...)` / `L014TitleSyncCoordinator.buildSelectedTitlesPacket(...)`。

---

## 5. 宠物探险与宠物锁挂载：`Phase9WirePetGarden.java` & `Phase9PetExpeditionLedger.java`

### 5.1 账号级可用宠物挑选：`Phase9WirePetGarden.pickAvailablePet`（`:76`）
- **宿主真实签名**：`private static String pickAvailablePet(Connection connection, long owner) throws SQLException`（`Phase9WirePetGarden.java:76`）。
- **修正返回类型**：`L014PetMutexArbiter.pickAccountAvailablePet` 返回 `Optional<String>`，直接替换无法编译；改用 `L014GameHostAdapter.pickAvailablePet(connection, owner)` 返回 `String`（无空闲宠物时返回 `null`）：

```java
import org.jfzr.expansion.l014.L014GameHostAdapter;

  private static String pickAvailablePet(Connection connection, long owner) throws SQLException {
    return L014GameHostAdapter.pickAvailablePet(connection, owner);
  }
```

### 5.2 宠物探险奖励、模式校验与保管箱：**保留现网实现，严禁回退替换**

> **重要冻结声明（防止现网能力回退）**：以下 3 处现网代码在 `main@c76e293b7` 已完成单账本入包、满包系统邮件兜底与 `claimMode ∈ {0, 1, 2}` 校验修复。**严禁**使用旧文档中的 4 参 `grantCatalogReward`、`L014PetExploreRewardSettler.grantCatalogReward` 或仅允许 `{0, 1}` 的 `validateClaimMode` 覆盖现网实现！

| 现网位置（`main@c76e293b7`） | 现网已具备能力 | 冻结结论 |
| --- | --- | --- |
| `Phase9PetExpeditionLedger.grantCatalogReward` (`:332-371`) | 9 参签名，构造幂等 `mailSourceKey` 并调用 `HomesteadInventoryBridge.grantSingleSourceItem(...)`，实现单账本入包 + **满包系统邮件兜底** | **保留现网实现，严禁回退替换**（旧 4 参签名已失效，替换会丢失满包邮件兜底） |
| `Phase9PetExpeditionLedger.settleSlotRewards` (`:373-386`) | 第 `:386` 行已执行 `require(claimMode == 0 \|\| claimMode == 1 \|\| claimMode == CLAIM_MODE_SPECIAL)`（`claimMode ∈ {0, 1, 2}` 白名单） | **保留现网实现，严禁回退替换**（旧 `L014PetExploreRewardSettler.validateClaimMode` 仅允许 `{0, 1}`，会破坏 `CLAIM_MODE_SPECIAL = 2`） |
| `Phase9WirePetGarden.claimPetStorage` (`:438-476`) & `Phase9WireTown.petition` `0xDF8A` (`:62-68`) | `0xDF8A` 入口已校验 `oid > 0` 与 `request.i(1) ∈ {0, 1}`；`claimPetStorage` 已改用 `HomesteadInventoryBridge.grantSingleSourceItem(...)` 提供单账本直发 + **满包系统邮件兜底** | **保留现网实现，严禁回退替换** |

### 5.3 其他非冲突宠物互斥与 `0x9912` 同步挂接点
以下辅助挂接点不与 `HomesteadInventoryBridge.grantSingleSourceItem` 冲突，次日可按需接入：
- `PetAndServantLifecycleService.java`：宠物改造/换形/天赋转移等写事务内调用 `L014PetMutexArbiter.assertPetIdleForMutation(connection, characterId, petId, petSerial)`。
- `P12PetTransformBridge.java`：`requireOwnedIdlePet` 调用 `L014PetMutexArbiter.assertPetIdleForMutation(conn, characterId, pet.petId(), petSerial)`。
- `P12KriPetEventService.java`：先 `L014PetMutexArbiter.resolvePetRefByIndex(connection, characterId, petIndex)` 再查 `findAccountBusyState(...)`。
- `P12TownConvenienceService.java`：`0xFA1F` 售卖前调用 `L014PetMutexArbiter.assertInventorySlotSellable(connection, ctx.characterId(), slotRow.resolvedTab(), req.slotIndex())`。
- `RolePlayerInfoNativeCodec.java`：登录/进城同步 `L014PetStorageService.encodeUpdatePetStorage0x9912(L014PetStorageService.listStorageEntries(conn, characterId))`。

---

## 6. 编译与回归验证命令

```bash
JAVA_TOOL_OPTIONS=-Xmx2g python3 server-source/build.py

javac --release 21 -encoding UTF-8 \
  -sourcepath server-source/src/test/java \
  -cp "server-source/build/server.jar:$(echo app/lib/*.jar | tr ' ' :)" \
  -d /tmp/l014_tc \
  server-source/src/test/java/org/jfzr/expansion/L014WiringContractCompileTest.java

LC_ALL=C.UTF-8 java -Xmx512m \
  -cp "/tmp/l014_tc:server-source/build/server.jar:$(echo app/lib/*.jar | tr ' ' :)" \
  org.jfzr.expansion.L014WiringContractCompileTest
```
