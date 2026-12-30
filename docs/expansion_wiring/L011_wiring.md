# L011 灵魂石原版锻造状态机接入说明（Wiring Guide）

## 1. 模块清单（零存量冲突隔离）

本方案全部逻辑隔离在 `org.jfzr.expansion.l011` 包下，不修改任何存量共享 `.java` 文件或既有表 DDL：

| 文件 | 职责 |
| :--- | :--- |
| `server-source/src/main/java/org/jfzr/expansion/l011/L011SoulForgeTables.java` | 分品阶（`LOW`/`MIDDLE`/`HIGH`/`RARE`/`LEGEND`/`MYTH`）强化曲线、升品合成曲线、分解产出与 `SecureRandom`（可注入 `LongSupplier`） |
| `server-source/src/main/java/org/jfzr/expansion/l011/L011SoulLockAndConcurrencyGuard.java` | 独立锁定表 `l011_soul_lock`、角色级 `ConcurrentHashMap<Long, ReentrantLock>` 串行锁与 `WriteTxn(BEGIN IMMEDIATE)` 事务封装 |
| `server-source/src/main/java/org/jfzr/expansion/l011/L011SoulForgeService.java` | `0x0BA8` 强化、`0x24FC` 异种 3 合 1 升品、`0x3913` 分解、穿戴/锁定状态机与保底表（`l011_soul_pity`、`l011_soul_combine_pity`） |
| `server-source/src/test/java/org/jfzr/expansion/L011SoulForgeAndAntiDupeTest.java` | 确定性 RNG 强化/保底/回滚、异种升品/去重/锁定拦截与 16 线程并发防双花压测 |

## 2. 开关门控与次日接线点

通过 JVM 系统属性控制启用状态（默认 `false`，零停机可回滚）：

```text
-Djfzr.l011.soul.enabled=true
```

在接入日对 `Phase9WireSoulInventory` 仅需做如下最小委托（由 `L011SoulForgeService.isEnabled()` 门控）：

1. **单例共享守卫**：在 `Phase9Endgame` / `GameContext` 持有共享的 `L011SoulLockAndConcurrencyGuard` 实例，构造 `new L011SoulForgeService(db, guard, L011SoulForgeTables.DEFAULT_RANDOM_SOURCE, clock)`，确保同角色的所有灵魂石操作共享同一把内存串行锁。
2. **协议分派映射**：
   - `0x0BA8`（`EnhanceSoul`）：调用 `service.enhanceSoul(ctx.owner, oid)`，将更新后的 `Soul` 写入 `ctx.data.added`，`ctx.data.points = result.remainingEssence()`。
   - `0x24FC`（`CombineSoul`）：校验请求 `groups.size() == 1` 且 `ids.size() == 3` 后调用 `service.combineSouls(ctx.owner, ids)`，将删除的 3 颗写入 `ctx.data.deleted`，新产出灵魂石写入 `ctx.data.added`。
   - `0x3913`（`DisassembleSoul`）：调用 `service.disassembleSouls(ctx.owner, ids)`，将删除列表写入 `ctx.data.deleted`。
   - `0x4C4B` / `0x9D6A`（`EquipSoul` / `UnequipSoul`）：调用 `service.equipSoul` / `service.unequipSoul`，与强化/合成/分解共享同角色串行锁。
   - 锁定/解锁入口：调用 `service.setSoulLocked(owner, oid, locked)`。

## 3. 新增扩展表（幂等 `CREATE TABLE IF NOT EXISTS`）

- `l011_soul_lock(owner, oid, locked, updated_at)`：独立锁定表，不改动 `p9_souls`。
- `l011_soul_pity(owner, oid, fail_count, updated_at)`：按 `(owner, oid)` 持久化强化失败保底次数。
- `l011_soul_combine_pity(owner, grade, fail_count, updated_at)`：按 `(owner, grade)` 持久化升品合成失败保底次数。

## 4. 快速回滚方案

将启动参数切回 `-Djfzr.l011.soul.enabled=false`（或移除该参数）并重启即可立即退回存量 `Phase9WireSoulInventory` 路径；三张 `l011_*` 扩展表完全独立，不影响存量 `p9_souls` / `p9_soul_slot` / `p9_goods` 读写。
