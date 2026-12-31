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
