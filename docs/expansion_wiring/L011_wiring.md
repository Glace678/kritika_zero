# L011 灵魂仓库容量权威守卫与分页槽位管理器接线说明

## 1. 模块清单（零存量冲突边界）

- `server-source/src/main/java/org/jfzr/expansion/l011/L011SoulCapacityPolicy.java`
  - 唯一容量真相源：在同一 SQLite 事务内优先读取 `p12_progression_state(character_id, state_key='soul_capacity')`，缺失时回退 `16 + soul_capacity_delta`，均无记录返回默认基础容量 `16`，并钳制在 `[16, 256]`。
  - 分页规则：每页 `16` 槽（`SLOTS_PER_PAGE = 16`），通过 `canWriteToSlot` / `isPageUnlocked` 阻断越界槽位与未解锁页写入。
- `server-source/src/main/java/org/jfzr/expansion/l011/L011SoulSlotStore.java`
  - 复用 `p9_souls` 与 `p9_soul_slot`，在业务事务外独立幂等建表 `l011_soul_slot_meta(owner, slot_index, page_index, locked)`。
  - 对 `storeAtSlot`、`allocateFirstFreeSlot`、`moveOrSwap` 强制在 `WriteTxn` 内校验 `0 <= slot < unlockedCapacity`、`count + delta <= unlockedCapacity`、禁止覆盖非空槽位与锁定槽位；违规返回状态码 `1` 并完整回滚。
  - 历史超额灵魂石采用“只读兼容、禁增放行”：允许 `listSlots`、`setEquipped(..., false)`、`disassembleSouls` 及将越界槽位灵魂石移入合法空槽，严禁新增或移向 `slot >= unlockedCapacity`。

## 2. 次日一键挂载到总路由（2 行注册代码）

在总路由入口（如 `Phase9WireSoulInventory` 或统一业务分发器）按系统属性 `-Djfzr.l011.soul.enabled` 切流至 L011 处理器：

```java
// 1) 在灵魂石写入/槽位移动入口处挂载 L011 守卫：
if (org.jfzr.expansion.l011.L011SoulCapacityPolicy.isEnabled()) {
  return org.jfzr.expansion.l011.L011SoulSlotStore.storeAtSlot(db, owner, kind, level, identified, targetSlot);
}
```

对于槽位移动/交换入口同理：

```java
if (org.jfzr.expansion.l011.L011SoulCapacityPolicy.isEnabled()) {
  return org.jfzr.expansion.l011.L011SoulSlotStore.moveOrSwap(db, owner, fromSlot, toSlot);
}
```

## 3. 一键回滚开关

上线接线后，若发现存量离线用例或旧客户端依赖未写 `p12_progression_state` 时的 256 槽宽容行为，无需回退代码，仅通过 JVM 启动参数即可立即回滚至存量 `SoulInventorySlotSupport` 路径：

```bash
-Djfzr.l011.soul.enabled=false
```

恢复启用：

```bash
-Djfzr.l011.soul.enabled=true
```

## 4. 验证命令

```bash
# 1. 全量编译服务端
JAVA_TOOL_OPTIONS=-Xmx2g python3 server-source/build.py

# 2. 编译并运行 L011 确定性单测
javac --release 21 -encoding UTF-8 -sourcepath server-source/src/test/java \
  -cp "server-source/build/server.jar:$(echo app/lib/*.jar | tr ' ' :)" \
  -d /tmp/l011_tc \
  server-source/src/test/java/org/jfzr/expansion/L011SoulCapacityAndSlotTest.java
LC_ALL=C.UTF-8 java -Xmx512m \
  -cp "/tmp/l011_tc:server-source/build/server.jar:$(echo app/lib/*.jar | tr ' ' :)" \
  org.jfzr.expansion.L011SoulCapacityAndSlotTest

# 3. 既有回归全绿验证
javac --release 21 -encoding UTF-8 -sourcepath server-source/src/test/java \
  -cp "server-source/build/server.jar:$(echo app/lib/*.jar | tr ' ' :)" \
  -d /tmp/l011_tc \
  server-source/src/test/java/LoopG07CollectionSoulRegression.java \
  server-source/src/test/java/Phase9StatusSyncAndForceKeyRegression.java
LC_ALL=C.UTF-8 java -Xmx512m \
  -cp "/tmp/l011_tc:server-source/build/server.jar:$(echo app/lib/*.jar | tr ' ' :)" \
  LoopG07CollectionSoulRegression
LC_ALL=C.UTF-8 java -Xmx512m \
  -cp "/tmp/l011_tc:server-source/build/server.jar:$(echo app/lib/*.jar | tr ' ' :)" \
  Phase9StatusSyncAndForceKeyRegression
```
