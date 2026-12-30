# L003 接入说明：单事务 ACID 技能剥离、SP/AP 零误差返还与角色级并发锁

## 1. 模块位置与硬文件锁边界

本模块严格收敛于以下新增路径，未修改任何存量共享 `.java` 文件：

- `server-source/src/main/java/org/jfzr/expansion/l003/L003CharacterLockTable.java`
- `server-source/src/main/java/org/jfzr/expansion/l003/L003SkillMigrationEngine.java`
- `server-source/src/main/java/org/jfzr/expansion/l003/L003SkillLedgerSupport.java`
- `server-source/src/main/java/org/jfzr/expansion/l003/L003SkillStateSupport.java`
- `server-source/src/test/java/org/jfzr/expansion/L003SkillRefundAndConcurrencyTest.java`

## 2. 上游接入方式（转职券 / 跨职切换服务）

1. 在服务端生命周期内持有共享的 `L003CharacterLockTable` 与 `L003SkillMigrationEngine` 实例：

```java
var lockTable = new L003CharacterLockTable();
var migrationEngine = new L003SkillMigrationEngine(ctx.database(), lockTable, 0L);
```

2. 当玩家发起转职券切换职业请求时，构造 `L003SkillMigrationEngine.Request` 并调用 `migrate(...)`：

```java
var request = new L003SkillMigrationEngine.Request(
    characterId,
    expectedOldClassId,
    targetClassId,
    voucherInventoryId, // 可为 null；非空时在同事务内原子扣减 1 个未装备券
    voucherUid          // 可为 null；非空时生成唯一 quest_id = "l003:voucher:" + voucherUid
);
L003SkillMigrationEngine.Result result = migrationEngine.migrate(request);
```

3. 拒绝原因通过 `L003SkillMigrationEngine.Rejected#reason()` 区分：
   - `LOCK_BUSY`：同角色已有并发切换事务在执行（立即失败或短超时拒单）。
   - `CLASS_MISMATCH`：角色当前 `class_id` 与预期旧职业不一致（CAS 拒绝）。
   - `VOUCHER_UNAVAILABLE`：转职券不存在、已装备或堆叠不足。
   - `DUPLICATE_VOUCHER_UID`：同一 `l003:voucher:<uid>` 已提交至 `character_class_change`。
   - `INVALID_CLASS_TRANSITION` / `INVALID_REQUEST`：非法参数或未知职业映射。

## 3. 单事务 ACID 顺序与不变量

`L003SkillMigrationEngine.migrate(...)` 先获取 `L003CharacterLockTable` 角色租约，再开启单笔 `WriteTxn.withFiveSecondWait(conn)`，按以下顺序执行：

1. 校验角色当前 `class_id`、`ClassInfo` 映射及 `character_class_change` 幂等键。
2. 如指定 `voucherInventoryId`，在同事务内原子扣减 `character_inventory`（`stack_count == 1` 删除，`> 1` 递减并校验影响行数 == 1）。
3. **删除旧技能前** 读取 `last_id = COALESCE(character_skill_reset_mark.last_id, 0)`：
   - 汇总 `character_skill_spending (id > last_id)` 的 `SUM(sp_cost)` 写回 `character_progression.skill_points`。
   - 联表 `Skill` 按 `(new_level - old_level) * SkillDetailInfo_AwakeningPointToLearn` 汇总 `refundAp`，若 `> 0` 调用公开方法 `AwakeningProgressionDao.addAwakeningPoints(conn, cid, refundAp)`。
4. 剥离非 `RoleSkill_%` 旧技能行，同步清理 `character_skill`、`character_protocol_skill`、`character_skill_event`，并清理 `character_item_quick_slot` 中与新职业默认快捷栏冲突或背包已不存在的失效条目。
5. 执行 CAS `UPDATE game_character SET class_id=?, updated_at=? WHERE id=? AND class_id=?`（断言影响行数 == 1），并向 `character_class_change` 插入唯一 `l003:voucher:<uid>`，借既有 `skill_reset_on_promotion` 触发器原子推进 `character_skill_reset_mark.last_id`（并读回校验水位线已推进）。
6. 写入新职业默认/初始技能（合并 `promotion_default_skill`、`ClassInfo.InitialSkills`、`ClassInfo.DefaultSkills` 与 `promotion_default_quick_slot`），调用 `SkillGrowthDao.synchronize(conn, cid)` 与 `SkillInstanceDao.value(conn, cid, skillId, level)` 补齐免费自动成长被动与协议 OID/事件。
7. 提交事务；任一步骤抛出异常均由 `WriteTxn.close()` 自动整笔回滚。

## 4. 事务边界禁令

- 严禁在外部 `WriteTxn` 内调用自建事务的 `ClassSkillDao` 写方法或 `QuickSlotDao.set()`。
- 仅允许复用支持外部 `Connection` 的公开方法：`AwakeningProgressionDao.addAwakeningPoints`、`SkillGrowthDao.synchronize`、`SkillInstanceDao.value`。

## 5. 本地验证命令

```bash
JAVA_TOOL_OPTIONS=-Xmx2g python3 server-source/build.py
CP="server-source/build/server.jar:$(echo app/lib/*.jar | tr ' ' ':')"
javac --release 21 -encoding UTF-8 -sourcepath server-source/src/test/java -cp "$CP" -d /tmp/tc \
  server-source/src/test/java/org/jfzr/expansion/L003SkillRefundAndConcurrencyTest.java \
  server-source/src/test/java/org/jfzr/feature/SkillRefundLedgerRegression.java \
  server-source/src/test/java/org/jfzr/data/dao/AwakeningAndSecondPromotionRegression.java
LC_ALL=C.UTF-8 java -Xmx512m -cp "/tmp/tc:$CP" org.jfzr.expansion.L003SkillRefundAndConcurrencyTest
LC_ALL=C.UTF-8 java -Xmx512m -cp "/tmp/tc:$CP" org.jfzr.feature.SkillRefundLedgerRegression /tmp/l003_verify_refund.db
LC_ALL=C.UTF-8 java -Xmx512m -cp "/tmp/tc:$CP" org.jfzr.data.dao.AwakeningAndSecondPromotionRegression
```
