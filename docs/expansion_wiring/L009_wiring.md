# L009 好友申请配额限流与单帧分片守护模块 — 次日串行 2 行挂载清单

- **基线提交**: `7762519c`
- **守护模块**: `server-source/src/main/java/org/jfzr/expansion/l009/L009FriendQuotaAndFrameGuard.java`
- **回归测试**: `server-source/src/test/java/org/jfzr/expansion/L009FriendQuotaAndFrameGuardTest.java`
- **本阶段变更范围**: 零存量共享 `.java` 文件修改，零触碰 `Database.java`、`data/*Migration.java` 与 `org/jfzr/session/*`。

---

## 1. 挂载点逐项清单（每处 2 行接入）

### 1.1 `FriendLedger.java:L133-L140,L197-L200`（接收方待审配额、限流、TTL 清理与软删过滤）

- **目标文件**: `server-source/src/main/java/org/jfzr/social/community/FriendLedger.java`
- **原代码定位**:
  - `L133-L140` (`save(String name, String kind)`): 仅校验发起方 `countByKind(kind) < limit`，无接收方待审上限、无 TTL 清理、无限流。
  - `L197-L200` (`countByKind(String kind)`): `SELECT COUNT(*) FROM p12_friend_relation WHERE character_id=? AND relation_type=?` 未排除 `game_character.delete_at IS NOT NULL` 软删角色。
- **2 行挂载代码**:
  1. 在 `save(String name, String kind)` 顶部（`L136` 之前，当 `FRIEND.equals(kind) && !hasRelation(name, kind)` 时）插入：
     ```java
     if (L009FriendQuotaAndFrameGuard.isEnabled() && FRIEND.equals(kind) && !hasRelation(name, kind)) {
       L009FriendQuotaAndFrameGuard.purgeExpiredPendingApplies(connection, System.currentTimeMillis());
       L009FriendQuotaAndFrameGuard.checkAndRecordApplyRate(connection, actor.characterId(), name, System.currentTimeMillis());
       L009FriendQuotaAndFrameGuard.checkIncomingPendingQuota(connection, name);
     }
     ```
     > 注：若需严格保持最小 2 行调用，可在进入 `FRIEND` 申请分支时先执行 `checkIncomingPendingQuota(connection, name)` 与 `checkAndRecordApplyRate(...)`，并将 `purgeExpiredPendingApplies(connection, now)` 合并在同一写事务前段。
  2. 在 `countByKind(String kind)`（`L197-L199`）替换为：
     ```java
     if (L009FriendQuotaAndFrameGuard.isEnabled()) {
       return L009FriendQuotaAndFrameGuard.countActiveByKind(connection, actor.characterId(), kind);
     }
     ```
- **参数映射**:
  - `connection` -> `this.connection`（复用 `FriendLedger` 现有 DAO 事务连接）
  - `actor.characterId()` -> 发起方角色 ID
  - `name` -> 接收方角色名 `target_name`
  - `kind` -> `"FRIEND"` / `"BLOCKED"` / `"BEST_FRIEND"`

### 1.2 `SocialBody.java:L87-L116`（严格标识文本校验与备注字节预算）

- **目标文件**: `server-source/src/main/java/org/jfzr/social/community/SocialBody.java`
- **原代码定位**:
  - `L87-L92` (`id()`): 调用 `text()` -> `readText(-1)` 无长度上限，且仅过滤 `Character::isISOControl`，漏过 `Character.FORMAT`、`Character.SURROGATE` 与 `U+2028`/`U+2029`。
  - `L102-L116` (`sanitizeMemo` / `validateStoredMemo`): 仅按 code point 计数，缺少 UTF-16LE 含头尾字节预算校验。
- **2 行挂载代码**:
  1. 在 `id()`（`L88-L91`）接入：
     ```java
     String value = L009FriendQuotaAndFrameGuard.isEnabled()
         ? L009FriendQuotaAndFrameGuard.validateIdentityText(readText(L009FriendQuotaAndFrameGuard.MAX_IDENTITY_CODE_UNITS))
         : text();
     ```
  2. 在 `validateStoredMemo(String value)`（`L115` 之后）接入：
     ```java
     if (L009FriendQuotaAndFrameGuard.isEnabled()) {
       L009FriendQuotaAndFrameGuard.validateMemoByteBudget(value);
     }
     ```
- **参数映射**:
  - `raw` -> `readText(MAX_IDENTITY_CODE_UNITS)` 解码得到的角色名/账号名
  - `escapedMemo` -> `escapeMarkup(raw)` 后的待入库备注文本（上限 1,204B，即 600 码元 + NUL + 2B 头）

### 1.3 `RoleTextFields.java:L18-L25`（u16 长度头越界防静默回绕）

- **目标文件**: `server-source/src/main/java/org/jfzr/protocol/RoleTextFields.java`
- **原代码定位**:
  - `L18-L25` (`wstr(String wstrKey)`): 直接对 `currentPayload.length / 2` 做 `& 0xFF` / `>> 8 & 0xFF` 截断，未校验 `<= 65535`。
- **2 行挂载代码**:
  ```java
  if (L009FriendQuotaAndFrameGuard.isEnabled()) {
    return L009FriendQuotaAndFrameGuard.encodeSafeWstr(wstrKey);
  }
  ```
- **参数映射**:
  - `value` -> `wstrKey`（非空字符串；含 NUL 终止符超 65,535 码元时立即抛 `IllegalArgumentException`）

### 1.4 `FriendPushBridge.java:L254-L319`（三查列表与部分屏蔽列表 65,529B 单帧分片）

- **目标文件**: `server-source/src/main/java/org/jfzr/social/community/FriendPushBridge.java`
- **原代码定位**:
  - `L254-L278` (`handleFriendInfosRead` / `RequestFriendInfos` `0x1803`)
  - `L280-L296` (`handleFriendApplyInfosRead` / `RequestFriendApplyInfos` `0x2427`)
  - `L298-L319` (`handleBlockingListRead` / `RequestBlockingList` `0xA6B6` 及 `PartialListBlockRequestInfo` `0x3BF5`)
- **2 行挂载代码**:
  在组装 `friendViews` / `ReceivedRequests` / `SentRequests` / `BlockingLists` 后、写入出站帧前按单帧安全预算 `60_000B`（严守 `FrameCodec.packetBuffer` 65,529B 硬上限）分片：
  ```java
  List<List<Map<String, Object>>> pages = L009FriendQuotaAndFrameGuard.sliceEntriesWithinFrameBudget(
      friendViews, entry -> 128 + L009FriendQuotaAndFrameGuard.estimateWstrBytes((String) entry.getOrDefault("Memo", "")));
  // 首片回填 overrides，后续分片通过 socialPacketPusher 按序推送（兼容历史库 600 码元旧备注）
  ```
- **协同验证提示**:
  - 次日串行挂载时，须与三查路由接通（`0x1803` / `0x2427` / `0xA6B6`）以及 `PartialListBlockRequestInfo (0x3BF5)` 联调，确认 100 条满编 600 码元历史备注不会触发 `FrameCodec` 的 `IllegalArgumentException("Invalid outbound frame")`。

---

## 2. 开关与一键回滚方法

- **运行期特性开关**: JVM 系统属性 `-Djfzr.l009.friendGuard.enabled=true|false`（默认 `true`）。
- **紧急回滚**:
  1. 启动参数增加 `-Djfzr.l009.friendGuard.enabled=false` 即可在不回退代码的情况下立即恢复基线 `7762519c` 原逻辑；
  2. 限流自举表 `l009_friend_apply_rate` 为模块独占表，不影响任何存量表结构，回滚时无需执行反向数据库迁移。

---

<!-- Merged from PR #967 -->

# L009 Expansion Wiring Guide — Mentor Peaceful Break Guard

## 1. 模块清单（独立新增，零存量冲突）
- `server-source/src/main/java/org/jfzr/expansion/l009/L009MentorBreakGuardStore.java`
  - 自举 `l009_mentor_break_deny_cooldown` 与 `l009_mentor_pair_milestone_guard` 两张独立防护表（`CREATE TABLE IF NOT EXISTS`，零 `Database.java` 与 `data/*Migration.java` 修改）。
  - 提供 `tryClaimPairMilestone(Connection, long mentorId, long apprenticeId, String clearKey, long now)` 原子 `INSERT OR IGNORE` 去重接口。
- `server-source/src/main/java/org/jfzr/expansion/l009/L009MentorPeacefulBreakGuard.java`
  - 封装 `0x1A76`（`OP_BREAK_MENTOR`）与 `0xA7D6` / `0x394F`（`OP_BREAK_MENTOR_AGREE`）单事务状态机：
    - 拒绝和平解约：清零待审字段、写入 `l009_mentor_break_deny_cooldown`（默认 600 秒）并原子递增当日 `deny_count`，事务提交后推送 `0xDEE7` 与 `0xBCA0`。
    - 同意和平解约：置绑定状态为 `BROKEN` 且**不写入** `p12_mentor_penalty`，为师徒双方写入 `p12_mentor_cooldown`（默认 86400 秒）。
    - 单方强解（`BREAK_REQUEST_FORCE`）：完整保留既有的违约惩罚与双方 24 小时冷却契约。
    - 越权与过期边界：完整保留防自同意、防第三方越权 `bindingId` 以及 `break_expires_at <= now` 过期拒绝逻辑。

## 2. 次日串行合入 2 行挂载清单

### 2.1 `P12FriendMentorService.java` 协议路由挂载
在 `server-source/src/main/java/org/jfzr/feature/P12FriendMentorService.java` 的 `handleMentor(...)` 中，于 `OP_BREAK_MENTOR` / `OP_BREAK_MENTOR_AGREE` 分支前增加 2 行拦截挂载（并在 `setPushHook(...)` 同步转发 `L009MentorPeacefulBreakGuard.setPushHook(hook)`）：

```java
if (L009MentorPeacefulBreakGuard.handleBreakOpcode(stateDao, characterId, clientSession, packet, overrides)) {
  return true;
}
```

### 2.2 `P12FriendMentorService.java` 里程碑防重刷挂载
在 `advancePartyMilestones(...)`（`P12FriendMentorService.java:L1207-L1219`）写入 `p12_mentor_milestone_log` 之前增加 1 行师徒对级幂等去重：

```java
if (!L009MentorBreakGuardStore.tryClaimPairMilestone(
    conn, binding.mentorId(), binding.apprenticeId(), clearKey, now)) {
  continue;
}
```

## 3. 运行时配置与回滚开关
- `-Djfzr.l009.enabled=false`：一键回退至原 `P12FriendMentorService` 行为（默认 `true`）。
- `-Djfzr.l009.mentorDenyCooldownSeconds=600`：和平解约被拒后的重发冷却秒数（默认 `600`）。
- `-Djfzr.l009.mentorPeacefulCooldownSeconds=86400`：和平解约同意后双方重绑冷却秒数（默认 `86400`）。
- `-Djfzr.l009.mentorDenyDailyLimit=5`：单日同绑定拒绝次数上限（默认 `5`，置 `0` 关闭）。

撤回挂载代码或设置 `-Djfzr.l009.enabled=false` 即可无损回滚；两张 `l009_*` 独立表不改动任何存量表结构，回退后存量代码无副作用。

## 4. 挂载后存量回归评审提醒（重要）
次日串行合入挂载后，必须同步评审并更新 `server-source/src/test/java/org/jfzr/feature/LoopG15MentorRaidOfflinePhase9Regression.java:L2180-L2206` 中的两条历史断言：
1. **L2189**：原测试在对方拒绝和平解约后 0 秒立即重发 `OP_BREAK_MENTOR(NEGOTIATE)` 并断言成功；挂载 L009 后应改为断言被 `break_request_deny_cooldown` 拦截，或推进时钟超过 600 秒后再重发。
2. **L2200-L2206**：原测试在双方同意和平解约后 0 秒立即重新 `OP_APPLY_MENTOR` / `OP_REPLY_MENTOR` 并断言成功；挂载 L009 后应改为断言冷却期内重绑被 `mentor_unbind_cooldown_active` 拦截，或推进时钟超过 24 小时后再重绑。

---

<!-- Merged from PR #968 -->

# L009 全账号隐私、AOI 可见性过滤与防枚举限流守卫 — 次日串行挂载清单

- **基线提交**：`7762519cf4b71769a47675f59cc31976ddbb3a4b` (`7762519c`)
- **独立模块**：`server-source/src/main/java/org/jfzr/expansion/l009/L009PrivacyPresenceFilter.java`
- **回归测试**：`server-source/src/test/java/org/jfzr/expansion/L009PrivacyPresenceFilterTest.java`
- **功能开关与回滚**：`L009PrivacyPresenceFilter.setEnabled(false)` 可在运行期一键降级关闭全部过滤与限流守卫（默认 `true`）；调用 `L009PrivacyPresenceFilter.shared().clearAllState()` 可清空内存黑名单缓存与限流滑动窗口。

---

## 7 个存量接入点精确挂载清单

### 1. `FriendLedger.java:L231-L236` — 全账号双向好友与挚友清理
- **文件路径**：`server-source/src/main/java/org/jfzr/social/community/FriendLedger.java`
- **现状缺口**：`clearFriendlyRelationsOnBlock(CommunityIdentity target)` 仅清理账号级挚友和单角色对 `(target.characterId(), actor.name())` 普通好友，残留双方同账号小号间的 `FRIEND` 与待审申请。
- **2 行挂载点**（将返回值改为 `List<Integer>` 或在 `L235` 后调用并返回受影响对端角色列表）：
```java
List<Integer> affectedPeerChars = L009PrivacyPresenceFilter.purgeAccountWideFriendlyRelationsOnBlock(
    connection, actor.accountId(), target.accountId());
```
- **缓存失效钩子**：`purgeAccountWideFriendlyRelationsOnBlock` 内部会在清理前先递增代际版本号（`epoch`）阻断事务内并发陈旧回填，并同步清理双方活跃/待审师徒绑定与待审解约记录；事务 `COMMIT` 后务必在 `postCommitPushes` 中调用 `L009PrivacyPresenceFilter.invalidateAccountPairAfterCommit(actor.accountId(), target.accountId())`。

---

### 2. `FriendQueries.java:L60-L134, L218-L230` — 好友列表、申请列表与上线通知目标过滤
- **文件路径**：`server-source/src/main/java/org/jfzr/social/community/FriendQueries.java`
- **现状缺口**：`listFriends`（L60-L89）、`listIncomingFriendApplies`（L91-L107）、`listOutgoingFriendApplies`（L109-L134）与 `listOnlineNotifyTargets`（L218-L230）均未排除账号级双向 `BLOCKED` 关系。
- **2 行挂载点**：
  - `listFriends`（L88 返回前，基于 `actor` 的 `account_id`）：
    ```java
    return L009PrivacyPresenceFilter.filterVisibleItems(
        connection, actorAccountId, results, FriendRecord::accountId);
    ```
  - `listIncomingFriendApplies` / `listOutgoingFriendApplies`（L106 / L133 返回前）：
    ```java
    return L009PrivacyPresenceFilter.filterVisibleItems(
        connection, actorAccountId, results, FriendApplyRecord::accountId);
    ```
  - `listOnlineNotifyTargets`（L225-L229，过滤挚友账号与普通好友）：
    ```java
    List<Long> visibleBest = L009PrivacyPresenceFilter.filterVisibleAccountIds(
        connection, accountId, bestAccounts);
    ```

---

### 3. `FriendPushBridge.java:L50-L94` — 上下线与实时推送二次兜底过滤
- **文件路径**：`server-source/src/main/java/org/jfzr/social/community/FriendPushBridge.java`
- **现状缺口**：`onCharacterOnline`（L50-L72）与 `onCharacterDisconnect`（L74-L94）直接遍历 `snapshot.targets()` 下发 `OP_S2C_CHANGE_FRIEND_INFO` 与 `OP_S2C_UPDATE_BEST_FRIEND_ONLINE`，在装配真实 `SocialPacketPusher` 后会向被拉黑方推送上下线状态。
- **2 行挂载点**：
  - `onCharacterOnline`（L67 循环前）与 `onCharacterDisconnect`（L89 循环前）：
    ```java
    List<Long> safeBestTargets = L009PrivacyPresenceFilter.filterVisibleAccountIds(
        conn, snapshot.actor().accountId(), snapshot.targets().bestFriendAccountIds());
    ```
  - 对普通好友推送目标（L62 / L84），通过 `FriendQueries.listFriends` / `listOnlineNotifyTargets` 接入点 2 过滤后，`snapshot.targets().friendCharacterIds()` 已排除双向黑名单账号；同时可在推送前校验 `L009PrivacyPresenceFilter.isOtherPlayerDetailAllowed(conn, actorAccountId, peerAccountId)` 作为二次保险。

---

### 4. `P12TownOtherPlayerDetailService.java:L55-L80` — 角色详情查询黑名单拦截
- **文件路径**：`server-source/src/main/java/org/jfzr/feature/P12TownOtherPlayerDetailService.java`
- **现状缺口**：`handleOtherPlayerDetail`（L55-L80）仅校验 `allow_display_info` 偏好，未校验请求方与目标方是否存在账号级双向黑名单，导致被拉黑方直接读取装备、战力与 VIP 详情。
- **2 行挂载点**（L72-L78 校验 `allow_display_info` 之前，利用 `stateDao.runRead`）：
```java
boolean detailAllowed = stateDao.runRead(conn -> L009PrivacyPresenceFilter.isOtherPlayerDetailAllowed(
    conn, clientSession == null ? 0L : clientSession.accountId(), profile.accountId()));
if (!detailAllowed) { reject(overrides, targetName); return; }
```
- **拒绝语义**：命中双向黑名单时与 `allow_display_info=false` 一致调用 `reject(overrides, targetName)`，返回通用 `Result=1`，不泄露装备/战力/VIP 字段。

---

### 5. `PartyDirectoryOps.java:L286-L384` — 队伍大厅与可邀请玩家列表过滤
- **文件路径**：`server-source/src/main/java/org/jfzr/party/PartyDirectoryOps.java`
- **现状缺口**：`listParties`（L286-L317）与 `listPlayersForInvite`（L366-L384）未过滤包含双向黑名单成员的队伍及候选玩家。
- **2 行挂载点**：
  - `listParties`（L303 `matches(...)` 通过后，提取队伍成员账号列表 `memberAccountIds`）：
    ```java
    if (!L009PrivacyPresenceFilter.isPartyDirectoryEntryVisible(conn, viewerAccountId, memberAccountIds)) {
      continue;
    }
    ```
  - `listPlayersForInvite`（L379 组装 `MemberSnapshot` 前）：
    ```java
    if (!L009PrivacyPresenceFilter.isPartyDirectoryEntryVisible(conn, requesterAccountId, candidate.accountId())) {
      continue;
    }
    ```

---

### 6. `TownServiceRouter.java:L352-L407` — 城镇 AOI 角色可见性与 `Positions` (op 3872) 坐标屏蔽
- **文件路径**：`server-source/src/main/java/org/jfzr/handler/TownServiceRouter.java`
- **现状缺口**：`isVisibleOtherPlayer`（L352-L361）与 `sendActualOtherPlayers`（L363-L407）仅判定房间/分线与场景，直接向被拉黑方同步角色模型并下发 `Positions`（op 3872）实时 3D 坐标。
- **2 行挂载点**（L371 `if (!isVisibleOtherPlayer(clientSession, currentClientSession))` 后）：
```java
if (!L009PrivacyPresenceFilter.isTownAoiVisible(
    game.ctx.database(), clientSession.accountId(), currentClientSession.accountId())) {
  continue;
}
```
- **热路径性能与 Fail-Closed 说明**：
  - `isTownAoiVisible(Database, long, long)` 优先命中 3 秒 TTL 内存缓存（键为 `(minAccountId, maxAccountId)`，带单调递增代际 `epoch` 防 TOCTOU 陈旧回填），缓存命中时不打开数据库连接；
  - `db == null`、空连接或数据库异常时严格执行 **Fail-Closed**（`isBlockedInDb` 返回 `true`、`checkTownAoiVisible` 返回 `false`），且瞬时异常不污染缓存，库恢复后立即自愈；
  - 如需紧急回滚，调用 `L009PrivacyPresenceFilter.setEnabled(false)` 即可即时绕过。

---

### 7. `FriendRequests.java:L87-L143, L440-L486` — 防枚举限流、回包脱敏与拉黑/解拉黑缓存失效
- **文件路径**：`server-source/src/main/java/org/jfzr/social/community/FriendRequests.java`
- **现状缺口**：
  - `OP_SEARCH_ACCOUNT (0xD41F)`（L87-L118, L136-L144）、`OP_ADD_FRIEND (0x0E4C)`（L457-L463）与 `OP_ADD_BLOCKING (0xF391)`（L478-L482）均无限流保护；
  - `accountFields`（L136-L144）与 `playerRequest`（L440-L448）直接回传内部 `TargetOidAccount` / `OidAccount`；
  - `OP_ADD_BLOCKING`（L478-L482）未向被清理的同账号小号好友推送静默移除，且 `OP_ADD_BLOCKING` / `OP_DELETE_BLOCKING`（L489）未触发黑名单缓存失效。
- **2 行挂载点**：
  - 在 `bestIdentity`（L115 后，针对 `OP_SEARCH_ACCOUNT`、`OP_ADD_BEST_FRIEND` 及社交回复 opcode）与 `applyPlayer`（L457 `OP_ADD_FRIEND`、L478 `OP_ADD_BLOCKING` 入口）：
    ```java
    L009PrivacyPresenceFilter.GuardDecision decision = L009PrivacyPresenceFilter.checkSocialActionGuard(
        connection, actor.accountId(), targetAccountId, opcode);
    if (!decision.allowed()) { L009PrivacyPresenceFilter.sanitizeLookupReply(fields, false); SocialBody.require(false, decision.reason()); }
    ```
  - 在 `OP_SEARCH_ACCOUNT`（L116 返回前）执行脱敏，剥离内部 `TargetOidAccount`：
    ```java
    L009PrivacyPresenceFilter.sanitizeLookupReply(fields, true);
    ```
  - 在 `OP_ADD_BLOCKING`（L480）接入全账号清理（含好友、挚友、师徒绑定及待审解约记录）并对返回的 `affectedPeerChars` 追加静默 `Delete` 推送；在 `OP_ADD_BLOCKING` 与 `OP_DELETE_BLOCKING`（L489）事务 `COMMIT` 后的 `postCommitPushes` 中触发代际失效钩子：
    ```java
    postCommitPushes.add(() -> L009PrivacyPresenceFilter.invalidateAccountPairAfterCommit(actor.accountId(), target.accountId()));
    ```

---

## 次日串行合并验证步骤

1. 按上述 7 处接线完成后，运行全量构建：`JAVA_TOOL_OPTIONS=-Xmx2g python3 server-source/build.py`。
2. 运行 L009 回归测试：`org.jfzr.expansion.L009PrivacyPresenceFilterTest`。
3. 运行既有社交与详情回归：`FriendReadPushAndBestFriendRegression`、`ZenithSocialRegression`、`P12OtherPlayerDetailRegression`。
4. 确认生产启用 `L009PrivacyPresenceFilter.isEnabled() == true`，并在监控中观察 `l009_enum_rate_audit` 审计表写入与城镇 AOI 延迟。

---

<!-- Merged from PR #970 -->

# L009 双向静默黑名单隔离闸门 — 次日串行挂载清单

- **基线提交**：`7762519c`
- **独占实现类**：`org.jfzr.expansion.l009.L009BlacklistSilentGate`（`server-source/src/main/java/org/jfzr/expansion/l009/L009BlacklistSilentGate.java`）
- **生效方式**：在次日串行合并窗口中，向以下 **7 个存量调用点**各挂载 2 行拦截调用，即可将私聊、组队、交易、好友/挚友与师徒 5 条社交链路的双向静默黑名单达标率由 `0/5` 提升至 `5/5`。
- **回滚与紧急关闭**：
  - **运行时零数据损耗关闭**：JVM 启动参数添加 `-Djfzr.l009.silentGate.enabled=false`（当调用方使用 `L009BlacklistSilentGate.fromSystemProperties()` 时生效）；审计表写入可通过 `-Djfzr.l009.silentGate.audit=false` 独立关闭。
  - **代码级回滚**：直接移除下列 7 处 2 行挂载调用即可完全恢复基线路由，不影响任何存量表结构；独立审计表 `l009_silent_gate_audit` 可留存或按需 `DROP TABLE IF EXISTS l009_silent_gate_audit`。

- **存在性侧信道消除与 `c2s_direct_reply` 伪回执契约**：
  - `evaluatePartyInvite`、`evaluateTradeRequest` 与 `evaluateSocialApplyByCharName` 对**不存在角色名 / 软删角色 / 未知账号**统一返回与被拉黑 100% 一致的 `GateDecision`（`isCharBlockedWithAccount` 在账号未知时亦 Fail-Closed），消除存在性侧信道。
  - `GateDecision` 显式携带 `directReplyMode`（`DirectReplyMode.PSEUDO_OK_NO_LEAK` / `NONE`）与 `directReplyOpcode`：
    - `PARTY_INVITE` -> `57821`（`PartySystem::Invite`，`c2s_direct_reply`）
    - `PARTY_JOIN` -> `7209`（`PartySystem::JoinPartyResult`，`c2s_direct_reply`）
    - `TRADE_REQUEST` -> `26749`（`TradeSystem::BeginResult`，`c2s_direct_reply`）
    - `SOCIAL_APPLY` -> `31748`（`FriendSystem::AddFriend`，`c2s_direct_reply`）
    - 调用方检测到 `gate.isSilentIntercept() && gate.requiresDirectReply()` 时，按 `gate.directReplyOpcode()` 返回 `Result=0` 的无信息泄露标准伪回执，防止客户端因直回复丢包挂起且不暴露拉黑/在线状态。
  - `recordAuditBestEffort` 的建表 DDL 已改为按 `Database` 实例一次性惰性初始化（支持启动期调用 `L009BlacklistSilentGate.ensureAuditTableInitialized(db)` 预热），热路径仅执行纯 `INSERT`，零 DDL 开销。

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

---

<!-- Merged from PR #979 -->

# L009 次日挂载清单：好友三查接管、社交推送装配与 0x3BF5 分片

## 1. 模块范围与前置开关

- 所属模块：`server-source/src/main/java/org/jfzr/expansion/l009/`
  - `L009FriendQueryHandler`：接管 `0xA6B6` (`42678`)、`0x1803` (`6147`)、`0x2427` (`9255`) 只读查询
  - `L009FriendQueryCodec`：原生数组 `ContainerPayload` 编码、Apple 微秒换算、`MyRankInfo` 与在线态字段补全
  - `L009SocialPushBootstrap`：装配 `P12SocialService` 推送器、在线态查询与上线通知钩子
  - `L009BlockListPartialPusher`：`0x3BF5` (`15349` `PartialListBlockRequestInfo`) 黑名单分片推送（默认 50 条/片）
- 运行期回滚开关：`-Djfzr.l009.enabled=true`（默认开启；置为 `false` 立即一键回退，零数据库 schema 变更）

## 2. 路由挂载（`GameHandler.buildRoutes()`）

> **冲突规避提示**：`UnifiedOpcodeDispatcher.Builder.bind()` 禁止同一作用域内重复注册同一 opcode（冲突会抛出 `IllegalStateException("duplicate owner ...")`）。当前 `P4FeatureRouter.register(...)` 通过 `P4ReadOnlyQueries.verifiedOpcodes()` 在 `Scope.SOLO`（覆盖 `SOLO` 与 `ENDGAME`）注册了三条空壳查询 `0xA6B6`、`0x2427`、`0x1803`。

次日串行挂载时二选一（推荐方案 A）：

- **方案 A（移除空壳键后直接注册，推荐）**：
  1. 从 `P4ReadOnlyQueries.SHAPES` 移除 `0xa6b6`、`0x2427`、`0x1803` 三条空壳键。
  2. 在 `GameHandler.buildRoutes()` 中先于 `FeatureCommandRouter.bindFeatures(index)` 挂载 `L009ExtensionRegistrar.registerRoutes(index)`（或直接注册 `L009FriendQueryHandler`）：

```java
// GameHandler.buildRoutes() — 挂载第 1 行：抢先接管 0xA6B6 / 0x1803 / 0x2427
index.register(
    Scope.ALL,
    "l009.friend.queries",
    Preparation.SESSION,
    (h, s, p) -> org.jfzr.expansion.l009.L009FriendQueryHandler.handle(h.ctx, s, p),
    org.jfzr.expansion.l009.L009FriendQueryHandler.supportedOpcodes());
```

- **方案 B（保留 `P4ReadOnlyQueries` 键位、入口抢先拦截）**：
  - 在 `P4ReadOnlyQueries.handle(context, session, packet)` 入口第一行优先委托 `if (L009FriendQueryHandler.handle(context, session, packet)) return true;`，实现当 `-Djfzr.l009.enabled=false` 时自动回退至原 `absentState`。

## 3. 启动与上线钩子挂载（`L009ExtensionRegistrar.bootstrapHooks(ctx)`）

1. **服务启动装配**（在 `GameHandler` 构造完成或 `GameContext.create` 后调用，第 2 行挂载）：

```java
// 启动期装配 P12SocialService 推送器与在线态查询，使 0x6F0E、0x11B4 与 SessionGatewayRouter:L367 下线通知生效
org.jfzr.expansion.l009.L009SocialPushBootstrap.install(ctx);
```

2. **角色上线回调**（在角色选择/进城完成、会话绑定 `characterId` 与 `account` 后调用）：

```java
// 触发 0x9E66 InitFriend、0x5538 BestFriendList、0x11B4 ChangeFriendInfo(OnLine=true)、0xFE6F UpdateBestFriendOnLine
org.jfzr.expansion.l009.L009SocialPushBootstrap.onCharacterOnline(
    new org.jfzr.data.dao.P12WaveStateDao(ctx.database()), session);
// 登录初始化按默认 50 条/片分片下发 0x3BF5 PartialListBlockRequestInfo
org.jfzr.expansion.l009.L009BlockListPartialPusher.pushAllForCharacter(
    new org.jfzr.data.dao.P12WaveStateDao(ctx.database()), session);
```

## 4. 回滚方案

- **不停机/配置回滚**：启动参数加 `-Djfzr.l009.enabled=false`，三查处理器、社交推送与 `0x3BF5` 分片推送立即旁路。
- **代码回滚**：撤回上述 2 行挂载并调用 `L009SocialPushBootstrap.uninstall()` 即可恢复 `NOOP_PUSHER` 与 `NOOP_PRESENCE`，无任何数据库迁移或数据残留。

---

<!-- Merged from PR #988 -->

# L009 师徒和平解约（`0x394F`）、三推送闭环与上线水合挂载清单

本模块代码完全隔离在 `server-source/src/main/java/org/jfzr/expansion/l009/` 下，合入主干前对线上零影响。次日串行合入时仅需添加以下挂载调用，无任何数据库不可逆结构变更。

## 1. 次日 2 行核心挂载代码

### (1) 路由挂载 — `server-source/src/main/java/org/jfzr/handler/GameHandler.java`

在 `GameHandler.buildRoutes()` 中 `index.freeze(...)` 之前新增 1 行：

```java
org.jfzr.expansion.l009.L009ExtensionRegistrar.registerRoutes(index);
```

- 注册的 C2S 协议号：
  - `0x394F` (`14671`) — `FriendSystem::BreakMentorAgreeRequest`（IG5 公式真值）
  - `0xA7D6` (`42966`) — `FriendSystem::BreakMentorAgreeRequest`（存量回归兼容）
  - `0x1A76` (`6774`) — `FriendSystem::BreakMentor`（发起和平解约 / 单方强解，补齐提交后 `0xBCA0` + `0xEBEA` 推送）

### (2) 推送钩子装配 — 服务端初始化入口（`GameContext` 就绪后）

在服务端启动完成 `GameContext ctx` 初始化后新增 1 行：

```java
org.jfzr.expansion.l009.L009ExtensionRegistrar.bootstrapHooks(ctx);
```

- 效果：
  - 绑定 `GameContext` 到 `L009ExtensionRegistrar`。
  - 调用存量公开方法 `P12FriendMentorService.setPushHook(...)`，将师徒推送桥接到 `ctx.sessions()` 与 `ctx.sendPacket(...)`（角色离线时安全丢弃并记 `DEBUG` 日志，绝不抛异常）。

### (3) 角色上线水合（可选同行联动）

在角色登录完成会话绑定后（与 `P12SocialService.onCharacterOnline` 同处）调用：

```java
org.jfzr.expansion.l009.L009ExtensionRegistrar.onCharacterOnline(ctx, session);
```

- 效果：纯只读查询 `p12_mentor_binding` 与 `p12_mentor_penalty`，存在有效绑定、未过期待审 `BreakRequest` 或未过期强解惩罚时下发一条 `0xBCA0`（`TotalMentoringInfoChange`，Apple 微秒时间）覆盖 `RoleCreatedProjection` 的静态空占位；无状态时零下发。

## 2. 运行时开关与 `0x3DD6` 哈希碰撞核验

| 系统属性 | 默认值 | 说明 |
| --- | --- | --- |
| `-Djfzr.l009.enabled` | `true` | 紧急熔断开关，置为 `false` 立即停用 L009 扩展路由与上线水合 |
| `-Djfzr.l009.breakAgreeReplyOpcode` | `0xF2DE` | `BreakMentorAgreeRequest` S2C 回包协议号，默认与 `p12_s2c_catalog.tsv:L372`（`0x01b872c0`）一致 |

### 上线前实机抓包核验要点
1. `p12_wire_schemas.tsv:L139` 所录二进制地址（`0x02095960` / `0x01b872c0`）对应 `0xF2DE` (`62174`)，而 IG5 公式计算结果为 `0x3DD6` (`15830`)。
2. `0x3DD6` (`15830`) 与 `PartySystem::SetLeader`（`p12_s2c_catalog.tsv:L580`，字段 `NewLeader|wstring`）存在 16-bit 哈希碰撞。
3. 实机抓包确认客户端实际监听的 S2C 协议号后：
   - 若实收为 `0xF2DE`：保持默认配置即可。
   - 若实收为 `0x3DD6`：在启动参数显式加入 `-Djfzr.l009.breakAgreeReplyOpcode=0x3DD6`，`L009MentorBreakRouter` 会打印碰撞告警并显式按 4 字节 `Result|i32` 编码，防止误发 `NewLeader|wstring` 导致客户端解包错乱。

## 3. 回滚方案

1. **挂载前**：本模块未接入主路由与启动钩子，对线上零影响。
2. **挂载后紧急回滚**：
   - 零代码回滚：启动参数增加 `-Djfzr.l009.enabled=false` 重启即可停用。
   - 代码回滚：撤回上述 2 行挂载代码即可无损恢复既有行为，无任何不可逆表结构变更。
