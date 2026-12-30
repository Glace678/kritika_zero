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
