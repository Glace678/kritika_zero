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
- **缓存失效钩子**：`purgeAccountWideFriendlyRelationsOnBlock` 内部已自动调用 `L009PrivacyPresenceFilter.invalidateAccountPair(actor.accountId(), target.accountId())`。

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
- **热路径性能与降级说明**：
  - `isTownAoiVisible(Database, long, long)` 优先命中 3 秒 TTL 内存缓存（键为 `(minAccountId, maxAccountId)`），缓存命中时不打开数据库连接；
  - 数据库异常时自动记录 warning 日志并安全降级返回 `true`，避免阻塞城镇广播主线程；
  - 如需紧急回滚，调用 `L009PrivacyPresenceFilter.setEnabled(false)` 即可即时绕过。

---

### 7. `FriendRequests.java:L87-L143, L440-L486` — 防枚举限流、回包脱敏与拉黑/解拉黑缓存失效
- **文件路径**：`server-source/src/main/java/org/jfzr/social/community/FriendRequests.java`
- **现状缺口**：
  - `OP_SEARCH_ACCOUNT (0xD41F)`（L87-L118, L136-L144）、`OP_ADD_FRIEND (0x0E4C)`（L457-L463）与 `OP_ADD_BLOCKING (0xF391)`（L478-L482）均无限流保护；
  - `accountFields`（L136-L144）与 `playerRequest`（L440-L448）直接回传内部 `TargetOidAccount` / `OidAccount`；
  - `OP_ADD_BLOCKING`（L478-L482）未向被清理的同账号小号好友推送静默移除，且 `OP_ADD_BLOCKING` / `OP_DELETE_BLOCKING`（L489）未触发黑名单缓存失效。
- **2 行挂载点**：
  - 在 `bestIdentity`（L115 后，针对 `OP_SEARCH_ACCOUNT`）与 `applyPlayer`（L457 `OP_ADD_FRIEND`、L478 `OP_ADD_BLOCKING` 入口）：
    ```java
    L009PrivacyPresenceFilter.GuardDecision decision = L009PrivacyPresenceFilter.checkSocialActionGuard(
        connection, actor.accountId(), targetAccountId, opcode);
    if (!decision.allowed()) { L009PrivacyPresenceFilter.sanitizeLookupReply(fields, false); SocialBody.require(false, decision.reason()); }
    ```
  - 在 `OP_SEARCH_ACCOUNT`（L116 返回前）执行脱敏，剥离内部 `TargetOidAccount`：
    ```java
    L009PrivacyPresenceFilter.sanitizeLookupReply(fields, true);
    ```
  - 在 `OP_ADD_BLOCKING`（L480）接入全账号清理并对返回的 `affectedPeerChars` 追加静默 `Delete` 推送；在 `OP_DELETE_BLOCKING`（L489 成功后）触发缓存失效钩子：
    ```java
    postCommitPushes.add(() -> L009PrivacyPresenceFilter.invalidateAccountPair(actor.accountId(), target.accountId()));
    ```

---

## 次日串行合并验证步骤

1. 按上述 7 处接线完成后，运行全量构建：`JAVA_TOOL_OPTIONS=-Xmx2g python3 server-source/build.py`。
2. 运行 L009 回归测试：`org.jfzr.expansion.L009PrivacyPresenceFilterTest`。
3. 运行既有社交与详情回归：`FriendReadPushAndBestFriendRegression`、`ZenithSocialRegression`、`P12OtherPlayerDetailRegression`。
4. 确认生产启用 `L009PrivacyPresenceFilter.isEnabled() == true`，并在监控中观察 `l009_enum_rate_audit` 审计表写入与城镇 AOI 延迟。
