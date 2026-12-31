# L009 扩展包权威接线清单（基线 `c76e293b7`）

- **适用基线**: `c76e293b7`（`main`）
- **统一装配门面**: `server-source/src/main/java/org/jfzr/expansion/l009/L009ExtensionRegistrar.java`
- **回归测试**: `L009ExtensionAssemblyTest`、`L009MentorBreakProtocolTest`、`L009MentorBreakGuardTest`、`L009BlacklistSilentGateTest`、`L009PrivacyPresenceFilterTest`、`L009FriendQueriesAndPushTest`、`L009FriendQuotaAndFrameGuardTest`
- **交付目标**: 次日串行窗口最小化安全挂载、零状态机分叉、零 `UnifiedOpcodeDispatcher` 重复注册冲突、单开关 `-Djfzr.l009.enabled=false` 全局可回滚。

---

## 1. 模块架构与状态机收口总览

| 子模块 | 职责 | 接入类型 | 独立自举表（不改存量表） |
| --- | --- | --- | --- |
| `L009ExtensionRegistrar` | 统一装配门面、主开关真源、`0x394F` 路由注册、推送钩子协作、上线双水合 | 启动 + 路由 + 上线入口 | 无 |
| `L009MentorPeacefulBreakGuard` + `L009MentorBreakRouter` + `L009MentorBreakGuardStore` | 师徒解约单一原子事务状态机（`0x1A76` / `0x394F` / `0xA7D6`）、600s 拒绝冷却、单日 5 次上限、24h 和平重绑冷却（免违约惩罚）、师徒对级里程碑防重刷、提交后 `0xDEE7`/`0xBCA0`/`0xEBEA` 三推送与 `0x3DD6` 碰撞保护 | 独立新路由（仅 `0x394F`）+ 存量委托（`0x1A76` / `0xA7D6` / 里程碑） | `l009_mentor_break_deny_cooldown`、`l009_mentor_pair_milestone_guard` |
| `L009MentorLoginHydrator` + `L009MentorPushBootstrap` + `L009MentorSnapshotEncoder` | 角色上线师徒状态只读水合（`0xBCA0`）与师徒推送钩子装配 | 启动钩子 + 上线水合 | 无 |
| `L009BlockListPartialPusher` + `L009SocialPushBootstrap` | 角色上线黑名单分片推送（`0x3BF5`，默认 50 条/片）及社交推送补齐 | 启动钩子协作 + 上线水合 | 无 |
| `L009BlacklistSilentGate` | 账号级双向静默黑名单隔离闸门（私聊、组队邀请/入队、交易、好友/挚友与师徒申请） | 存量委托拦截点 | `l009_silent_gate_audit`（惰性自举） |
| `L009PrivacyPresenceFilter` | 黑名单可见性过滤（好友/详情/队伍大厅/城镇 AOI 3s TTL 缓存）与防枚举限流脱敏 | 存量委托拦截点 | `l009_enum_rate_audit`（惰性自举） |
| `L009FriendQuotaAndFrameGuard` | 接收方 50 条待审配额、软删幽灵排除、7 天 TTL 清理、60s 滑动窗口限流、u16 宽串防回绕与 65,529B 单帧分片 | 存量委托拦截点 | `l009_friend_apply_rate`（惰性自举） |
| `L009FriendQueryHandler` + `L009FriendQueryCodec` | 好友三查（`0xA6B6`/`0x1803`/`0x2427`）独立只读编解码与防 IDOR 处理器（可选回退/独立接管） | 可选委托 | 无 |

---

## 2. 第一类：独立新路由挂载（仅 `0x394F`，零冲突）

### 2.1 `GameHandler.java:L604-L619` (`buildRoutes()`)

在 `server-source/src/main/java/org/jfzr/handler/GameHandler.java` 的 `buildRoutes()` 中、`index.freeze(...)`（`L613`）之前新增 1 行：

```java
org.jfzr.expansion.l009.L009ExtensionRegistrar.registerRoutes(index);
```

- **为何仅注册 `0x394F`**：
  - `UnifiedOpcodeDispatcher.Builder.bind()`（`UnifiedOpcodeDispatcher.java:L170-L172`）禁止同一作用域内重复注册同一 opcode，冲突即抛出 `IllegalStateException("duplicate owner ...")`。
  - 基线 `c76e293b7` 中，`0x1A76`（`BreakMentor`）与 `0xA7D6`（`BreakMentorAgreeRequest` 存量兼容号）已收录于 `p12_wire_schemas.tsv:L127,L142`，经 `binary` 默认路由进入 `P12WaveRouter` -> `P12FriendMentorService.handleMentor(...)`；好友三查（`0xA6B6`/`0x1803`/`0x2427`）亦已由 `p12_wire_schemas.tsv:L126,L128,L141` 经 `FriendPushBridge.handleReadList(...)`（`FriendPushBridge.java:L119-L143`）承接。
  - `0x394F`（`14671`，IG5 公式真值 `BreakMentorAgreeRequest`）未在任何存量路由或 `p12_wire_schemas.tsv` 中注册，因此由 `L009ExtensionRegistrar.registerRoutes(index)` 独占注册，零冲突。

---

## 3. 第二类：启动与上线钩子协作（对齐 `SocialRuntimeBridge`）

基线 `c76e293b7` 已引入 `SocialRuntimeBridge`（`server-source/src/main/java/org/jfzr/handler/SocialRuntimeBridge.java`）：
- `GameHandler` 构造函数（`GameHandler.java:L146`）已调用 `SocialRuntimeBridge.bind(this)`，完成 `P12SocialService.setSocialPresenceLookup(...)`、`P12SocialService.setSocialPacketPusher(...)` 与 `P12FriendMentorService.setPushHook(...)` 的基础绑定。
- `RoleSelection.java:L286` 已调用 `SocialRuntimeBridge.onCharacterOnline(game, clientSession)`，执行 `P12SocialService.onCharacterOnline(dao, session)`（下发 `0x9E66`/`0x5538`/`0x11B4`/`0xFE6F`）。

因此 L009 的启动与上线接入只需 2 行协作挂载：

### 3.1 服务启动钩子 — `GameHandler.java:L146`（构造函数）

紧接 `SocialRuntimeBridge.bind(this);` 之后新增 1 行：

```java
org.jfzr.expansion.l009.L009ExtensionRegistrar.bootstrapHooks(inputCtx);
```

- **协作行为**：
  1. 绑定 `GameContext` 供 `0x394F` 路由与上线水合使用。
  2. 装配 `L009MentorPushBootstrap.install(ctx)`，确保 `0xDEE7` / `0xBCA0` / `0xEBEA` 师徒推送与在线态探测就绪。
  3. 仅在 `!P12SocialService.hasSocialPacketPusher()` 时才补装 `L009SocialPushBootstrap.install(ctx)`，保留 `SocialRuntimeBridge` 已装配的 `partyService` 实时组队状态查询，不相互覆盖。

### 3.2 角色上线双水合 — `SocialRuntimeBridge.java:L48`（`onCharacterOnline`）

紧接 `P12SocialService.onCharacterOnline(dao, session);` 之后新增 1 行：

```java
org.jfzr.expansion.l009.L009ExtensionRegistrar.onCharacterOnline(game.ctx, session);
```

- **协作行为**：在同一上线回调内顺序执行（两项彼此异常隔离，绝不阻断登录）：
  1. `L009MentorLoginHydrator`：纯只读查询 `p12_mentor_binding` 与 `p12_mentor_penalty`，存在有效绑定、未过期待审解约或未过期强解惩罚时下发 `0xBCA0`（Apple 微秒时间）；无状态时零下发。
  2. `L009BlockListPartialPusher`：按默认 50 条/片分片下发 `0x3BF5`（`PartialListBlockRequestInfo`）。

---

## 4. 第三类：存量委托拦截点清单（全部对齐 `c76e293b7` 现状）

### 4.1 师徒解约与里程碑防重刷 — `P12FriendMentorService.java`

1. **师徒解约统一委托（`P12FriendMentorService.java:L355-L362`，`handleMentor`）**：
   在 `if (opcode == OP_BREAK_MENTOR)` 之前插入：
   ```java
   if (org.jfzr.expansion.l009.L009ExtensionRegistrar.delegateMentorBreak(
       stateDao, characterId, clientSession, packet, overrides)) {
     return true;
   }
   ```
   - 效果：`0x1A76` 与 `0xA7D6` 与 `0x394F` 完全共用 `L009MentorPeacefulBreakGuard` 单一原子事务状态机，同步执行 600s 拒绝冷却、单日 5 次上限、24h 和平重绑冷却（免违约惩罚）与提交后三推送。
   - **回归评审提醒**：挂载后需同步评审 `LoopG15MentorRaidOfflinePhase9Regression.java` 中对“拒绝后 0 秒重发”和“和平解约后 0 秒重绑”的历史断言，改为断言冷却拦截或推进时钟后再操作。

2. **师徒对级里程碑防重刷（`P12FriendMentorService.java:L1208-L1220`，`advancePartyMilestones`）**：
   在 `INSERT OR IGNORE INTO p12_mentor_milestone_log`（`L1209`）之前插入：
   ```java
   if (!org.jfzr.expansion.l009.L009ExtensionRegistrar.tryClaimMentorPairMilestone(
       conn, binding.mentorId(), binding.apprenticeId(), clearKey, now)) {
     continue;
   }
   ```

3. **师徒申请静默拉黑闸门（`P12FriendMentorService.java:L805`，`applyMentorWithDetails`）**：
   将 `requireNotBlockedByMentor(conn, mentor.accountId(), apprentice.accountId());` 替换为：
   ```java
   var gate = org.jfzr.expansion.l009.L009ExtensionRegistrar.silentGate()
       .evaluateSocialApply(conn, apprentice.accountId(), mentor.accountId());
   if (gate.isSilentIntercept()) return new ApplyOutcome(0L, effectiveRegistId);
   ```

### 4.2 双向静默黑名单隔离闸门（其余 6 个存量调用点）

| 社交链路 | 文件与 `c76e293b7` 行号 | 方法 | 2 行委托挂载 |
| --- | --- | --- | --- |
| 私聊 | `economy/ChatAudience.java:L205-L239` | `collectWhisper` | `var gate = L009ExtensionRegistrar.silentGate().evaluateWhisper(db, owner, wanted, match != null);` / `if (gate.isSilentIntercept()) return gate.whisperStatus();` |
| 组队邀请 | `party/PartyRuntimeService.java:L985,L1018` | `invite` / `validateInviteTargetLocked` | 在锁外收集成员 ID 后调用 `evaluatePartyInvite(db, inviter.characterId(), memberIds, inviteeName)`，命中则静默返回 `Status.OK` |
| 入队申请与审批 | `party/PartyDirectoryOps.java:L36,L157` | `requestJoin` / `acceptJoin` | 调用 `evaluatePartyJoin(db, requesterCharId, partyMemberCharIds)`，命中则静默返回 `Status.OK`（阻断 `autoAccept` 与 `pendingJoins`） |
| 面对面交易（Live） | `economy/TradeTransactionService.java:L144,L219,L244` | `beginTrade` / `beginOpenTrade` / `answerTrade` | 事务内调用 `evaluateTradeRequest` / `evaluateTradeRequestByIds`，命中则返回 `null` 静默丢弃 |
| 面对面交易（回退） | `feature/TradeOfferEdits.java:L24` | `handleTradeBegin` | 调用 `evaluateTradeRequest(stateDao == null ? null : stateDao.database(), partyId, safeTarget)`，命中则写 `Result=0` 并返回 |
| 好友/挚友申请 | `social/community/FriendRequests.java:L99,L485` | `bestIdentity` / `applyPlayer` | 调用 `evaluateSocialApply(connection, actor.accountId(), targetAccountId)`，命中则 `fields.put("Result", gate.wireResultCode()); return;` |

### 4.3 好友配额、文本校验与单帧分片（对齐 `FriendLedger` / `SocialBody` / `FriendPushBridge` 现状）

| 能力 | 文件与 `c76e293b7` 行号 | 基线 `c76e293b7` 现状 | 委托挂载 |
| --- | --- | --- | --- |
| 接收方待审配额 + TTL + 限流 | `social/community/FriendLedger.java:L172-L200`（`save`）与 `L150-L170`（`insertOnce`） | 仅校验发起方 `countByKind(kind) < limit`，无接收方 50 条待审上限、无 7 天 TTL 与 60s 限流 | `if (L009ExtensionRegistrar.isFriendGuardEnabled() && FRIEND.equals(kind) && !hasRelation(name, kind))` 内依次调用 `purgeExpiredPendingApplies`、`checkAndRecordApplyRate`、`checkIncomingPendingQuota` |
| 软删幽灵排除计数 | `social/community/FriendLedger.java:L226-L239`（`countByKind`） | 未过滤 `game_character.delete_at IS NULL` | `if (L009ExtensionRegistrar.isFriendGuardEnabled()) return L009FriendQuotaAndFrameGuard.countActiveByKind(connection, actor.characterId(), kind);` |
| 标识与备注字节预算 | `social/community/SocialBody.java:L91-L98`（`id()`）、`L116-L122`（`validateStoredMemo`） | 基线已接入 `TextSanitizer.hasDisallowedCodePoint` 与 `MAX_ID_RAW_UNITS=128` / `MAX_STORED_MEMO_CODE_POINTS=600`；仍缺 1,204B UTF-16LE 线长预算 | 在 `validateStoredMemo` 末尾追加 `if (L009ExtensionRegistrar.isFriendGuardEnabled()) L009FriendQuotaAndFrameGuard.validateMemoByteBudget(value);`（如需将角色名严格收紧至 32 码元，可在 `id()` 按需调用 `validateIdentityText`） |
| u16 宽串防静默回绕 | `protocol/RoleTextFields.java:L18-L25`（`wstr`） | 直接截断 u16 长度头 | `if (L009ExtensionRegistrar.isFriendGuardEnabled()) return L009FriendQuotaAndFrameGuard.encodeSafeWstr(wstrKey);` |
| 三查与屏蔽列表 65,529B 单帧分片 | `social/community/FriendPushBridge.java:L302-L360`（`handleFriendInfosRead` / `handleFriendApplyInfosRead` / `handleBlockingListRead`） | 基线已实现三查二进制编码，但满编 100 条 600 码元备注可能超 `FrameCodec` 65,529B 硬上限 | 出站组装前调用 `L009FriendQuotaAndFrameGuard.sliceEntriesWithinFrameBudget(...)` 按 60,000B 安全预算分片 |

### 4.4 全账号隐私、AOI 可见性过滤与防枚举限流（`L009PrivacyPresenceFilter`）

| 接入点 | 文件与 `c76e293b7` 行号 | 基线 `c76e293b7` 现状 | 委托挂载 |
| --- | --- | --- | --- |
| 拉黑缓存失效 | `social/community/FriendLedger.java:L303-L309`（`clearFriendlyRelationsOnBlock`） | 基线**已实现**全账号双向 `removeAccountRelations` + `removeAccountFriends`，无需重复删除，只需缓存失效（若需向受影响对端推送静默删除，可调用 `purgeAccountWideFriendlyRelationsOnBlock`） | `L009PrivacyPresenceFilter.invalidateAccountPair(actor.accountId(), target.accountId());` |
| 列表与上线通知过滤 | `social/community/FriendQueries.java:L60,L91,L109,L218` | `listFriends`、`listIncomingFriendApplies`、`listOutgoingFriendApplies`、`listOnlineNotifyTargets` 未过滤双向拉黑 | 返回前调用 `L009PrivacyPresenceFilter.filterVisibleItems(...)` / `filterVisibleAccountIds(...)` |
| 上下线推送二次兜底 | `social/community/FriendPushBridge.java:L73-L117` | `onCharacterOnline` / `onCharacterDisconnect` 直接推送挚友与好友 | 遍历前调用 `L009PrivacyPresenceFilter.filterVisibleAccountIds(...)` |
| 角色详情查询拦截 | `feature/P12TownOtherPlayerDetailService.java:L55-L80` | 仅校验 `allow_display_info` | 校验前调用 `L009PrivacyPresenceFilter.isOtherPlayerDetailAllowed(conn, viewerAcc, profile.accountId())`，为 `false` 时走统一 `reject(overrides, targetName)` |
| 队伍大厅与可邀请列表 | `party/PartyDirectoryOps.java:L285-L290,L365` | `listParties` / `listPlayersForInvite` 未过滤双向拉黑 | 过滤循环内调用 `L009PrivacyPresenceFilter.isPartyDirectoryEntryVisible(...)` |
| 城镇 AOI 坐标屏蔽 | `handler/TownServiceRouter.java:L355,L368-L375` | `sendActualOtherPlayers` 仅判分线与场景 | `isVisibleOtherPlayer` 后调用 `L009PrivacyPresenceFilter.isTownAoiVisible(game.ctx.database(), clientSession.accountId(), currentClientSession.accountId())`（命中 3s TTL 缓存零 DB IO，异常安全降级） |
| 防枚举限流与脱敏 | `social/community/FriendRequests.java:L99,L485` | `OP_SEARCH_ACCOUNT`/`OP_ADD_FRIEND`/`OP_ADD_BLOCKING` 无限流与脱敏 | 调用 `L009PrivacyPresenceFilter.checkSocialActionGuard(...)` 与 `sanitizeLookupReply(...)`；`OP_DELETE_BLOCKING` 提交后调用 `invalidateAccountPair(...)` |

---

## 5. 特性开关分层与一键回滚策略

**分层优先级**：主开关 `-Djfzr.l009.enabled=false` 严格高于全部子开关，即使子开关显式置为 `true` 亦立即全局退避。

| JVM 系统属性 | 默认值 | 作用范围 |
| --- | --- | --- |
| `-Djfzr.l009.enabled` | `true` | **全局主开关**。置为 `false` 时同步关闭：师徒解约守卫与 `0x394F` 路由、上线双水合（`0xBCA0` + `0x3BF5`）、静默黑名单闸门、隐私过滤、配额分片与好友三查 |
| `-Djfzr.l009.silentGate.enabled` | `true` | 独立控制 `L009BlacklistSilentGate`（受主开关制约） |
| `-Djfzr.l009.silentGate.audit` | `true` | 独立控制 `l009_silent_gate_audit` 审计表写入 |
| `-Djfzr.l009.friendGuard.enabled` | `true` | 独立控制 `L009FriendQuotaAndFrameGuard`（受主开关制约） |
| `-Djfzr.l009.privacyFilter.enabled` | `true` | 独立控制 `L009PrivacyPresenceFilter`（受主开关制约；亦可经 `L009PrivacyPresenceFilter.setEnabled(false)` 运行期切换） |
| `-Djfzr.l009.mentorDenyCooldownSeconds` | `600` | 和平解约被拒后的重发冷却秒数 |
| `-Djfzr.l009.mentorPeacefulCooldownSeconds` | `86400` | 和平解约同意后双方重绑冷却秒数 |
| `-Djfzr.l009.mentorDenyDailyLimit` | `5` | 单日同绑定拒绝次数上限（置 `0` 关闭） |
| `-Djfzr.l009.breakAgreeReplyOpcode` | `0xF2DE` | `BreakMentorAgreeRequest` S2C 回包号；若实机抓包确认为 `0x3DD6`（15830，与 `PartySystem::SetLeader` 碰撞），显式设置 `0x3DD6` 将启用 4 字节 `Result\|i32` 编码保护并记录一次碰撞告警 |

### 回滚步骤
1. **零代码紧急回滚**：在启动脚本追加 `-Djfzr.l009.enabled=false` 重启即可停用全部 L009 子模块，无需任何数据库反向迁移（4 张 `l009_*` 独立表不触碰存量表结构）。
2. **代码回滚**：撤回第 2-4 节的挂载行即可恢复基线 `c76e293b7` 行为。

---

## 6. 挂载后验证步骤

1. 全量构建：`JAVA_TOOL_OPTIONS=-Xmx2g python3 server-source/build.py`（预期 0 错误）。
2. L009 组合与子模块回归（预期 7/7 全绿）：
   - `org.jfzr.expansion.L009ExtensionAssemblyTest`
   - `org.jfzr.expansion.L009MentorBreakProtocolTest`
   - `org.jfzr.expansion.L009MentorBreakGuardTest`
   - `org.jfzr.expansion.L009BlacklistSilentGateTest`
   - `org.jfzr.expansion.L009PrivacyPresenceFilterTest`
   - `org.jfzr.expansion.L009FriendQueriesAndPushTest`
   - `org.jfzr.expansion.L009FriendQuotaAndFrameGuardTest`
3. 存量回归抽检：`FriendReadPushAndBestFriendRegression`、`ZenithSocialRegression`、`P12OtherPlayerDetailRegression`。
