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
