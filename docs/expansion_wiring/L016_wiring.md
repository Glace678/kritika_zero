# L016 独立传送门距离拦截器与踏门节流缓存接线指南

## 1. 概述

本模块（`org.jfzr.expansion.l016`）在零修改存量共享 Java 文件的前提下提供：

1. `0x75AA`（踏门）前置权威坐标门距核验 + 内存节流缓存（吸收重复踏门，避免 Netty EventLoop 同步写 SQLite）。
2. `0xD753`（切区）前置权威坐标门距核验（及可选严格踏门先行开关）+ 切区成功后清理内存踏门缓存并同步调用 `FairPlayReportBridge.recordWarp`。
3. 拦截超距或非法请求时通过 `FairPlayReportBridge.checkProtocolMessage` 上报只读协议风控信号（`Signal.Kind.PHASE`）。

## 2. 次日一键挂载（2 行注册修改）

目标文件：`server-source/src/main/java/org/jfzr/handler/StageLifecycleRouter.java`（`register` 方法，`L169` 与 `L175`）

### 修改前

```java
// L169
index.game("stage.gate", StageSectorRouter::onStepInWarpGate, OP_STAGE_GATE);
// ...
// L175
index.game("stage.sector", StageSectorRouter::onChangeSector, OP_STAGE_SECTOR);
```

### 修改后

```java
// L169
index.game("stage.gate", (h, s, p) -> org.jfzr.expansion.l016.WarpGateGuardInterceptor.handleStepIn(h.ctx, s, p, () -> StageSectorRouter.onStepInWarpGate(h, s, p)), OP_STAGE_GATE);
// ...
// L175
index.game("stage.sector", (h, s, p) -> org.jfzr.expansion.l016.WarpGateGuardInterceptor.handleChangeSector(h.ctx, s, p, () -> StageSectorRouter.onChangeSector(h, s, p)), OP_STAGE_SECTOR);
```

> 说明：`h.ctx` 与 `StageSectorRouter.onStepInWarpGate` / `StageSectorRouter.onChangeSector` 均为 `org.jfzr.handler` 包内可见符号，`StageLifecycleRouter` 同属 `org.jfzr.handler` 包，无需改动任何访问修饰符即可直接编译通过。

## 3. 回滚步骤

将 `StageLifecycleRouter.java` 的 `L169` 与 `L175` 恢复为以下 2 行即可实现秒级零残留回滚（`org.jfzr.expansion.l016` 独立类不产生任何运行时副作用）：

```java
index.game("stage.gate", StageSectorRouter::onStepInWarpGate, OP_STAGE_GATE);
index.game("stage.sector", StageSectorRouter::onChangeSector, OP_STAGE_SECTOR);
```

## 4. 系统属性配置参数表

所有参数均通过 JVM `-D` 系统属性动态读取，非法或负值自动回退默认值：

| 系统属性 | 默认值 | 说明 |
| --- | --- | --- |
| `jfzr.l016.planarTolerance` | `4.5` | 平面距离容差（单位与场景坐标一致），用于覆盖客户端与服务端同步延迟偏移 |
| `jfzr.l016.verticalTolerance` | `6.0` | 垂直高度容差，校验 `\|scenePosition.y - sectorInfo.centerY\|` |
| `jfzr.l016.defaultGateRadius` | `3.0` | 当 `WarpGateTable.SectorInfo.radius` 未声明该门半径时的兜底半径 |
| `jfzr.l016.rejectMissingRadius` | `false` | 设为 `true` 时，对未声明半径的门严格拒绝而非使用兜底半径 |
| `jfzr.l016.rejectUnavailableGeometry` | `false` | 设为 `true` 时，对静态门表缺失几何信息的门严格拒绝；默认 `false` 保守透传给下游原有校验 |
| `jfzr.l016.stepInThrottleMs` | `500` | 同一角色同扇区同门重复 `0x75AA` 写库节流窗口（毫秒） |
| `jfzr.l016.requireStepIn` | `false` | 设为 `true` 时，要求 `0xD753` 必须先在内存缓存中存在有效 `stepIn=true` 踏门记录 |
| `jfzr.l016.stepInTtlMs` | `15000` | 严格踏门模式（`requireStepIn=true`）下踏门记录的有效期（毫秒） |
