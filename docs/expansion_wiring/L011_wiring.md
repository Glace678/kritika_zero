# L011 灵魂石原版锻造状态机接入说明（Wiring Guide）

## 1. 模块清单与零冲突边界

本扩展模块完全收敛于 `org.jfzr.expansion.l011`，不修改任何既有共享类或 `p9_souls` 原表 DDL：

| 文件路径 | 职责 |
| --- | --- |
| `server-source/src/main/java/org/jfzr/expansion/l011/L011SoulForgeTables.java` | 灵魂石 6 档品阶（`LOW`/`MIDDLE`/`HIGH`/`RARE`/`LEGEND`/`MYTH`）强化（`0x0BA8`）、3 合 1 升品合成（`0x24FC`）与分解（`0x3913`）原版曲线、保底阈值与 `SecureRandom` 真随机源 |
| `server-source/src/main/java/org/jfzr/expansion/l011/L011SoulLockAndConcurrencyGuard.java` | 扩展表 DDL（`l011_soul_lock`、`l011_soul_pity`、`l011_soul_combine_pity`）、按角色维度的公平 `ReentrantLock` 串行锁与 `WriteTxn` 条件乐观锁（`WHERE owner=? AND oid=? AND lvl=? AND equipped=0`） |
| `server-source/src/main/java/org/jfzr/expansion/l011/L011SoulForgeService.java` | 灵魂石强化、同品阶异种 3 合 1 合成、分解、穿戴/卸下与锁定状态机入口，受 `-Djfzr.l011.soul.enabled` 控制 |
| `server-source/src/test/java/org/jfzr/expansion/L011SoulForgeAndAntiDupeTest.java` | 确定性种子强化/保底/回滚、异种 3 合 1 升品/保底/防重/锁定保护与 16 并发线程强化+分解防双花压测 |

## 2. 扩展表清单（不改 `p9_souls` 原表）

`L011SoulLockAndConcurrencyGuard#ensureSchema(Database)` 以幂等 `CREATE TABLE IF NOT EXISTS` 在 `WriteTxn` 外建表：

1. `l011_soul_lock(owner, oid, locked, updated_at, PRIMARY KEY(owner, oid))`：灵魂石锁定扩展表；合成与分解在事务内强制校验 `NOT EXISTS (SELECT 1 FROM l011_soul_lock WHERE owner=? AND oid=? AND locked=1)`。
2. `l011_soul_pity(owner, oid, fail_count, updated_at, PRIMARY KEY(owner, oid))`：强化失败保底计数表；失败不毁石、持久化累加，达到阈值后下次强化 100% 必成并清空计数；分解或合成消耗后同步清理。
3. `l011_soul_combine_pity(owner, grade, fail_count, updated_at, PRIMARY KEY(owner, grade))`：合成升品保底计数表；升品失败产出同品阶随机灵魂石并累加计数，达到阈值后下次 3 合 1 100% 升品并清空计数。

## 3. 路由接入点与灰度开关

- **JVM 开关**：`-Djfzr.l011.soul.enabled=true`（默认 `false`，通过 `L011SoulForgeService.isEnabled()` 读取）。
- **建议接入位置**（后续合入共享路由窗口时启用）：
  1. 启动初始化阶段调用 `L011_SOUL_FORGE.ensureSchema(db)` 完成幂等建表。
  2. 在 `Phase9Expansion#collection` / `Phase9WireSoulInventory#soul` 处理 `0x0BA8`（强化）、`0x24FC`（合成）、`0x3913`（分解）、`0x4C4B`（穿戴）、`0x9D6A`（卸下）时：
     - 若 `L011SoulForgeService.isEnabled()` 为 `true`，将对应操作分派至单例 `L011SoulForgeService`（确保所有写操作共享同一 `L011SoulLockAndConcurrencyGuard` 实例以实现角色级内存串行化）；
     - 将返回的 `EnhanceResult` / `CombineResult` / `DisassembleResult` 映射回 `Phase9ResponseData` 响应结构（注意：调用 `L011SoulForgeService` 时不要嵌套在外部 `WriteTxn` 内，由服务内部自行开启单事务 `WriteTxn`）。
  3. 锁定操作通过 `L011SoulForgeService#setSoulLocked(db, owner, oid, locked)` 与只读查询 `isSoulLocked(db, owner, oid)` 暴露。

## 4. 风险与零停机回滚

- **回滚方式**：移除 `-Djfzr.l011.soul.enabled=true`（或显式设为 `-Djfzr.l011.soul.enabled=false`）即可立即切回 `Phase9WireSoulInventory` 存量处理路径，无需回滚数据库结构。
- **表兼容性**：新增三张 `l011_*` 独立表不触碰 `p9_souls`、`p9_soul_slot`、`p9_goods` 或 `game_character` 的列定义，切回存量路径无任何 Schema 冲突。

## 5. 本地验证命令

```bash
# 1. 编译全量服务端
JAVA_TOOL_OPTIONS=-Xmx2g python3 server-source/build.py

# 2. 编译并运行 L011 单元测试与 16 线程并发压测
CP="server-source/build/server.jar:$(echo app/lib/*.jar | tr ' ' :)"
mkdir -p /tmp/l011-tc
javac --release 21 -encoding UTF-8 -cp "$CP" -d /tmp/l011-tc \
  server-source/src/test/java/org/jfzr/expansion/L011SoulForgeAndAntiDupeTest.java
LC_ALL=C.UTF-8 java -Xmx512m -cp "/tmp/l011-tc:$CP" \
  org.jfzr.expansion.L011SoulForgeAndAntiDupeTest

# 3. 回归既有 LoopG07CollectionSoulRegression
javac --release 21 -encoding UTF-8 -sourcepath server-source/src/test/java -cp "$CP" -d /tmp/l011-tc \
  server-source/src/test/java/LoopG07CollectionSoulRegression.java
LC_ALL=C.UTF-8 java -Xmx512m -cp "/tmp/l011-tc:$CP" LoopG07CollectionSoulRegression
```
