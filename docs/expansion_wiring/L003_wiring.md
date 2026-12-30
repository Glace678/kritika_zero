# L003 双 Opcode 转职券路由挂载清单（次日合入指南）

## 1. 背景与实证来源
在基线 commit `7762519c` 中，`RequestUseClassChangeItem` 存在两套 Opcode 映射且均未进入真实 ACID 事务闭环：
- **公式哈希链路**（`server-source/src/main/resources/opcodes.csv` 第 260、266 行）：
  - C2S `0x259A` (`9626`, `RequestUseClassChangeItem`) -> S2C `0x2724` (`10020`, `UseClassChangeItemResult`)。
  - 基线状态：`GameHandler.buildRoutes()` 未注册 `9626` 且 `P12BinaryWireCodec.supportsC2s(9626)` 为 `false`，请求落入 `Preparation.UNREGISTERED` 后静默丢弃。
- **客户端二进制链路**（`server-source/src/main/resources/p12_wire_schemas.tsv` 第 209 行、`p12_s2c_catalog.tsv` 第 464 行）：
  - C2S `0xA970` (`43376`, `RequestUseClassChangeItem`) -> S2C `0x3768` (`14184`, `UseClassChangeItemResult`)。
  - S2C 实证结构：`serialize_va=0x017DF010`，`Result|i32|0|0`（严格 4 字节小端有符号 `i32`）。
  - 基线状态：`0xA970` 落入 `"binary"` 兜底 -> `P12WaveRouter` -> `P12WaveHandlers.populateCommonIdentity()` 预置 `Result=0` -> `P12InventoryTransformService.handleInventory()` 仅递增 `inventory_op_a970` 计数，返回伪成功 `0x3768 (Result=0)`。

> **C2S 字段顺序核实守卫**：`p12_wire_schemas.tsv` 不包含 C2S 字段定义。`L003ClassChangeCodec` 已显式采用版本化布局（默认 `V1_TAB_SLOT_TARGET_CLASS`：`u32 tabIndex + u16 slotIndex + wstring targetClassId`，备选 `V2_ITEM_UID_TARGET_CLASS`：`u64 itemInstanceUid + wstring targetClassId`）。待反汇编客户端 `serialize_va=0x017DF010` 对应 C2S 序列化函数或真机抓包确认后，再锁定生产 `WireSchemaVersion`；任何字段不匹配均 fail-closed 返回非零错误码。

---

## 2. 次日合入的 2 行注册代码

### 第 1 行：在 `GameHandler.buildRoutes()` 显式注册双 Opcode（位于 `index.freeze(...)` 之前）
文件：`server-source/src/main/java/org/jfzr/handler/GameHandler.java`（在 `bindPhaseCEAndCombatRoutes(index);` 之后、`return index.freeze(...)` 之前）

```java
    index.game(
        "l003.classChange",
        (h, s, p) -> org.jfzr.expansion.l003.L003ClassChangeEndpoint.handle(h.ctx, s, p),
        org.jfzr.expansion.l003.L003ClassChangeCodec.OP_C2S_FORMULA,
        org.jfzr.expansion.l003.L003ClassChangeCodec.OP_C2S_BINARY);
```

### 第 2 行：在 `P12WaveRouter.dispatchInternal()` 前置接管 `0xA970`（位于 `P12WaveHandlers.applyBusinessLogic(...)` 之前）
文件：`server-source/src/main/java/org/jfzr/feature/P12WaveRouter.java`（在 `if (P12RaidQueries.supports(opcode)) { ... }` 之后、`P12WaveStateDao stateDao = ...` 之前）

```java
    if (org.jfzr.expansion.l003.L003ClassChangeEndpoint.tryHandleFromWaveRouter(context, clientSession, packet, replySink)) {
      return true;
    }
```

---

## 3. `0xA970` 接管顺序与防伪成功机制

1. **主入口优先级（`GameHandler` / `UnifiedOpcodeDispatcher`）**：
   - `UnifiedOpcodeDispatcher.Builder.freeze()` 对每个 Opcode 使用 `Objects.requireNonNullElse(vanilla[op], fallback.vanilla())`。
   - 显式调用 `index.game(...)` 注册 `0x259A` 与 `0xA970` 后，二者在 `VANILLA` / `SOLO` / `ENDGAME` 三张槽位表中均覆盖 `fallback`（`"binary"` 与 `"unregistered"`）。
   - 因此实机线上请求进入 `GameHandler` 时，直接由 `L003ClassChangeEndpoint.handle(...)` 接管，**彻底绕过** `FeatureCommandRouter.binaryRequest()` 与 `P12InventoryTransformService`。
2. **纵深防御（`P12WaveRouter` 直调路径）**：
   - 若离线测试或次级路由直接调用 `P12WaveRouter.tryHandle(...)` 或 `P12WaveRouter.dispatch(...)` 传入 `0xA970`，第 2 行前置守卫会在 `P12WaveHandlers.populateCommonIdentity()`（预置 `Result=0`）与 `P12InventoryTransformService.handleInventory()`（递增 `inventory_op_a970`）**执行之前**拦截并转交 `L003ClassChangeEndpoint`。
   - 即使 `L003ClassChangeService` 尚未完成绑定，`L003ClassChangeEndpoint` 也会 fail-closed 返回 `ERR_SERVICE_UNAVAILABLE (7)`，**绝不返回 `Result=0`**，也不写任何 `inventory_op_a970` 伪进度计数。
3. **业务服务绑定**：
   - 服务端启动组装 `L003ClassChangeService` 后，调用 `L003ClassChangeEndpoint.bindDefaultService(service)` 完成事务层注入。

---

## 4. 合入后验证清单
1. 构建：`JAVA_TOOL_OPTIONS=-Xmx2g python3 server-source/build.py`（预期 0 错误）。
2. 协议单测：运行 `org.jfzr.expansion.L003ProtocolCodecTest`（验证 `0x259A -> 0x2724`、`0xA970 -> 0x3768` 及全量畸形包拒单）。
3. 路由与存量回归：运行 `ZenithDispatchRegression`、`UnregisteredAndIsolatedAuditRegression`、`P12TownConvenienceRegression` 与 `RouteExceptionIsolationRegression`，确认 `0x259A` 不再进入 `UNREGISTERED`、`0xA970` 不再落入 `P12InventoryTransformService` 伪成功兜底。
