# L009 双向静默黑名单隔离闸门 — 次日串行挂载清单

- **基线提交**：`7762519c`
- **独占实现类**：`org.jfzr.expansion.l009.L009BlacklistSilentGate`（`server-source/src/main/java/org/jfzr/expansion/l009/L009BlacklistSilentGate.java`）
- **生效方式**：在次日串行合并窗口中，向以下 **7 个存量调用点**各挂载 2 行拦截调用，即可将私聊、组队、交易、好友/挚友与师徒 5 条社交链路的双向静默黑名单达标率由 `0/5` 提升至 `5/5`。
- **回滚与紧急关闭**：
  - **运行时零数据损耗关闭**：JVM 启动参数添加 `-Djfzr.l009.silentGate.enabled=false`（当调用方使用 `L009BlacklistSilentGate.fromSystemProperties()` 时生效）；审计表写入可通过 `-Djfzr.l009.silentGate.audit=false` 独立关闭。
  - **代码级回滚**：直接移除下列 7 处 2 行挂载调用即可完全恢复基线路由，不影响任何存量表结构；独立审计表 `l009_silent_gate_audit` 可留存或按需 `DROP TABLE IF EXISTS l009_silent_gate_audit`。

---

## 挂载总览（7 个存量调用点）

| # | 社交链路 | 文件与基线行号（`7762519c`） | 入口方法 | 闸门方法 | 拦截语义 |
|---|---|---|---|---|---|
| 1 | 私聊 | `server-source/src/main/java/org/jfzr/economy/ChatAudience.java:L205-L239` | `collectWhisper` | `evaluateWhisper(db, owner, wanted, match != null)` | 统一返回 `Status.TARGET_OFFLINE`，不转发、不回显差分 |
| 2 | 组队邀请 | `server-source/src/main/java/org/jfzr/party/PartyRuntimeService.java:L425-L502` | `invite` / `validateInviteTargetLocked` | `evaluatePartyInvite(db, inviter.characterId(), memberIds, inviteeName)` | 静默丢弃，不写 `pendingInvites`、不推弹窗、不泄露状态码 |
| 3 | 入队申请与审批 | `server-source/src/main/java/org/jfzr/party/PartyDirectoryOps.java:L36-L132,L157-L257` | `requestJoin` / `requestJoinLocked` / `acceptJoin` / `tryAcceptJoinMemberLocked` | `evaluatePartyJoin(db, requesterCharId, memberIds)` | 静默丢弃，阻断 `autoAccept` 自动入队与 `pendingJoins` 写入 |
| 4 | 面对面交易（Live） | `server-source/src/main/java/org/jfzr/economy/TradeTransactionService.java:L144-L187,L219-L260` | `beginTrade` / `beginOpenTrade` / `answerTrade` | `evaluateTradeRequest(connection, initiatorId, safeTarget)` / `evaluateTradeRequestByIds(connection, initiatorId, partnerId)` | 静默丢弃，不写 `trade_sessions(PENDING/OPEN)`、不占锁目标槽位 |
| 5 | 面对面交易（回退） | `server-source/src/main/java/org/jfzr/feature/TradeOfferEdits.java:L23-L53` | `handleTradeBegin` | `evaluateTradeRequest(stateDao.database(), partyId, safeTarget)` | 静默丢弃，不写 `TRADES_BY_ID` 与 `PENDING_BY_TARGET` |
| 6 | 好友与挚友申请 | `server-source/src/main/java/org/jfzr/social/community/FriendRequests.java:L50-L85`（及 `L130-L133`、`L457-L463`） | `apply` / `bestIdentity` / `applyPlayer` | `evaluateSocialApply(connection, actor.accountId(), targetAccountId)` | `SILENT_SWALLOW_OK`：不写 `p12_friend_relation`/`p12_best_friend_relation`、不推送、返回 `Result=0` |
| 7 | 师徒申请 | `server-source/src/main/java/org/jfzr/feature/P12FriendMentorService.java:L780-L823`（及 `L434-L448`） | `applyMentorWithDetails` / `handleMentorApply` | `evaluateSocialApply(conn, apprentice.accountId(), mentor.accountId())` | `SILENT_SWALLOW_OK`：不写 `p12_mentor_binding`、不抛 `BusinessRejectionException`、返回 `Result=0` |

---

## 逐点精确挂载片段

### 1. 私聊：`ChatAudience.java:L205-L239`

- **定位**：`collectWhisper(Database db, SessionManager sessions, Session sender, int owner, String targetName, List<Session> out)`，位于 `L228`（`if (match == null)` 之前），替换 `L228-L233` 的先在线后单向拉黑分支。
- **入参映射**：`db -> db`，`senderCharId -> owner`，`targetName -> wanted`，`targetOnline -> (match != null)`。
- **2 行挂载片段**：
```java
var gate = L009BlacklistSilentGate.fromSystemProperties().evaluateWhisper(db, owner, wanted, match != null);
if (gate.isSilentIntercept()) return gate.whisperStatus();
```
- **行为说明**：先判双向账号黑名单再判 `targetOnline`；命中双向拉黑或目标离线均统一返回 `ChatSync.Status.TARGET_OFFLINE`，不向 `out` 追加接收方或发送方，彻底消除 `Status.BLOCKED` 与 `Status.TARGET_OFFLINE` 双重侧信道。

---

### 2. 组队邀请：`PartyRuntimeService.java:L425-L502`

- **定位**：`invite(Session inviter, String inviteeName)`，位于 `L435`（`synchronized (state)` 之前，或在获取队伍成员 ID 列表后、`state.pendingInvites.put(...)` 之前；严禁在持锁时执行外部 DB IO，建议先在锁外收集成员 ID 后校验，或在 `validateInviteTargetLocked` 前置无锁校验）。
- **入参映射**：`db -> db`（由 `PartyRuntimeService` 注入的 `Database`），`inviterCharId -> inviter.characterId()`，`partyMemberCharIds -> currentMemberIds`（邀请者所在队伍全部成员 `characterId`），`inviteeName -> inviteeName`。
- **2 行挂载片段**：
```java
var gate = L009BlacklistSilentGate.fromSystemProperties().evaluatePartyInvite(db, inviter.characterId(), memberIds, inviteeName);
if (gate.isSilentIntercept()) return new ActionResult(Status.OK, 0, "SILENT_DROPPED", null);
```
- **行为说明**：命中双向黑名单时在 `pendingInvites.put` 与 `PartyModels.encodeInvite` 之前直接静默返回，不向 `target` 推送邀请弹窗，不向 `inviter` 泄露 `TARGET_OFFLINE(2)`、`TARGET_IN_PARTY(5)` 或 `INVITE_PENDING(9)`。

---

### 3. 入队申请与审批：`PartyDirectoryOps.java:L36-L132,L157-L257`

#### 3a. 入队申请（含 `autoAccept=true`）：`requestJoin` (`L36-L67`) / `requestJoinLocked` (`L69-L132`)
- **定位**：`requestJoin` 中解析目标队伍成员 ID 后、`requestJoinLocked` 写入 `p.members`（`autoAccept`）或 `state.pendingJoins` 之前（`L42-L46`）。
- **入参映射**：`db -> db`，`requesterCharId -> requester.characterId()`，`partyMemberCharIds -> targetPartyMemberIds`（含队长及所有队员 `charId`）。
- **2 行挂载片段**：
```java
var gate = L009BlacklistSilentGate.fromSystemProperties().evaluatePartyJoin(db, requester.characterId(), targetPartyMemberIds);
if (gate.isSilentIntercept()) return new ActionResult(Status.OK, 0, "SILENT_DROPPED", null);
```

#### 3b. 队长审批入队：`acceptJoin` (`L157-L181`) / `tryAcceptJoinMemberLocked` (`L226-L257`)
- **定位**：`acceptJoin` 中当 `accepted == true` 且定位到申请人与队伍成员后、`tryAcceptJoinMemberLocked` 将申请人加入 `p.members` 之前（`L162-L166`）。
- **入参映射**：`db -> db`，`requesterCharId -> candidateCharId`（或 `req.requesterCharId()`），`partyMemberCharIds -> leaderPartyMemberIds`。
- **2 行挂载片段**：
```java
var gate = L009BlacklistSilentGate.fromSystemProperties().evaluatePartyJoin(db, candidateCharId, leaderPartyMemberIds);
if (gate.isSilentIntercept()) return new ActionResult(Status.OK, 0, "SILENT_DROPPED", null);
```
- **行为说明**：若申请人与队长或队内任一成员存在账号级双向黑名单，彻底阻止 `autoAccept` 自动进队与审批入队，不写 `p.members` / `state.pendingJoins`，不推送 `OnJoinParty` 弹窗。

---

### 4. 面对面交易（Live 入口）：`TradeTransactionService.java:L144-L187,L219-L260`

#### 4a. `beginTrade` (`L144-L166`) 与 `requireTargetAvailable` (`L175-L187`)
- **定位**：`beginTrade` 事务内 `L157`（`requireTargetAvailable(connection, initiatorId, safeTarget);` 之前）。
- **入参映射**：`connection -> connection`，`initiatorCharId -> initiatorId`，`targetName -> safeTarget`。
- **2 行挂载片段**：
```java
var gate = L009BlacklistSilentGate.fromSystemProperties().evaluateTradeRequest(connection, initiatorId, safeTarget);
if (gate.isSilentIntercept()) return null; // 调用方检测到 null 后静默丢弃，不转发 TradeSystem::Begin
```

#### 4b. `beginOpenTrade` (`L219-L242`) 与 `answerTrade` (`L244-L265`)
- **定位**：`beginOpenTrade` 事务内 `L231`（`requireNoActiveTrade` 之前）；`answerTrade` 事务内 `L265`（`if (!accept)` 之后、`UPDATE trade_sessions` 之前）。
- **入参映射**：`beginOpenTrade` 使用 `(connection, initiatorId, partnerId)`；`answerTrade` 使用 `(connection, session.initiatorId(), partnerId)`。
- **2 行挂载片段**：
```java
var gate = L009BlacklistSilentGate.fromSystemProperties().evaluateTradeRequestByIds(connection, initiatorId, partnerId);
if (gate.isSilentIntercept()) return null; // 静默丢弃，不占锁目标槽位且不进入 OPEN 状态
```

---

### 5. 面对面交易（非 Live 回退入口）：`TradeOfferEdits.java:L23-L53`

- **定位**：`handleTradeBegin(P12WaveStateDao stateDao, int partyId, String actorName, byte[] body, Map<String, Object> overrides)`，位于 `L30`（`isSelfTarget` 检查之后、`TRADES_BY_ID.put` 与 `PENDING_BY_TARGET.putIfAbsent` 之前）。
- **入参映射**：`db -> stateDao == null ? null : stateDao.database()`，`initiatorCharId -> partyId`，`targetName -> safeTarget`。
- **2 行挂载片段**：
```java
var gate = L009BlacklistSilentGate.fromSystemProperties().evaluateTradeRequest(stateDao == null ? null : stateDao.database(), partyId, safeTarget);
if (gate.isSilentIntercept()) { overrides.put("Result", gate.wireResultCode()); return; }
```
- **行为说明**：命中双向黑名单时在 `PENDING_BY_TARGET.putIfAbsent` 之前直接返回，零槽位占锁、零 `TRADES_BY_ID` 写入、不向目标转发交易请求。

---

### 6. 好友与挚友申请：`FriendRequests.java:L50-L85`（及 `L130-L133`、`L457-L463`）

- **定位**：
  - `bestIdentity` 中 `OP_ADD_BEST_FRIEND` 分支（`L130-L133`，在 `ledger.requireInvitationsAllowed(accountId, 0);` 与 `ledger.save(target, BEST);` 之前）。
  - `applyPlayer` 中 `OP_ADD_FRIEND` 分支（`L457-L463`，在 `ledger.requireInvitationsAllowed(target.accountId(), targetCharId);` 与 `ledger.save(name, FRIEND);` 之前）。
  - `apply` (`L61-L78`) 维持正常 `Result=0` 回执路径（不抛 `BusinessRejectionException`，避免进入 `SocialBody.reject` 返回 `Result=1`）。
- **入参映射**：`connection -> connection`，`requesterAccountId -> actor.accountId()`，`targetAccountId -> accountId`（挚友）或 `target.accountId()`（好友）。
- **2 行挂载片段**：
```java
var gate = L009BlacklistSilentGate.fromSystemProperties().evaluateSocialApply(connection, actor.accountId(), targetAccountId);
if (gate.isSilentIntercept()) { fields.put("Result", gate.wireResultCode()); return; }
```
- **行为说明**：返回 `SILENT_SWALLOW_OK`（`wireResultCode=0`），跳过 `ledger.save(...)` 与 `postCommitPushes.add(...)`，不写入 `p12_friend_relation` / `p12_best_friend_relation` 待审记录且不向目标推送申请通知，消除 `Result=1` 状态差分。

---

### 7. 师徒申请：`P12FriendMentorService.java:L780-L823`（及 `L434-L448`）

- **定位**：`applyMentorWithDetails` 事务内 `L804`（替换 `requireNotBlockedByMentor(conn, mentor.accountId(), apprentice.accountId());`，在 `INSERT INTO p12_mentor_binding` 之前）。
- **入参映射**：`conn -> conn`，`requesterAccountId -> apprentice.accountId()`，`targetAccountId -> mentor.accountId()`。
- **2 行挂载片段**：
```java
var gate = L009BlacklistSilentGate.fromSystemProperties().evaluateSocialApply(conn, apprentice.accountId(), mentor.accountId());
if (gate.isSilentIntercept()) return new ApplyOutcome(0L, effectiveRegistId);
```
- **行为说明**：命中双向黑名单时不执行 `INSERT INTO p12_mentor_binding`、不抛出 `BusinessRejectionException("blocked_by_mentor")`，`handleMentorApply`（`L434-L448`）按正常 `Result=0` 回执返回给发起方，数据库待审表写入次数为 0。

---

## 次日挂载后验证清单

1. 编译校验：`JAVA_TOOL_OPTIONS=-Xmx2g python3 server-source/build.py`（输出 `BUILD OK:`）。
2. 独立闸门回归：`org.jfzr.expansion.L009BlacklistSilentGateTest` 退出码 `0`。
3. 存量社交/组队/交易回归：运行 `ZenithSocialRegression`、`PartyReconcileAndLockRegression`、`TradeEscrowExtendedMetadataRekeyRegression`，确认未拉黑路径 100% 行为等价。
