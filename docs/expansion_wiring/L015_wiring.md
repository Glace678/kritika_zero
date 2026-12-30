# L015 外观增量编码器与严格同场景 AOI 广播协调器 — 次日挂载清单

## 1. 模块清单（零冲突新增文件）

| 文件路径 | 职责 |
| --- | --- |
| `server-source/src/main/java/org/jfzr/expansion/l015/L015AppearanceBroadcastCodec.java` | 编码原版 `0x58AE`（`SetOtherPlayerVisibleAvatar`）与 `0xA68F`（`SetOtherPlayerEquipment`） |
| `server-source/src/main/java/org/jfzr/expansion/l015/L015SafeAoiNeighborFilter.java` | 前置村庄/坐标/场景守卫，阻断 `SpatialAoiGrid.Scenes.candidates` 的全服 `Stage.GAME` 回退 |
| `server-source/src/main/java/org/jfzr/expansion/l015/L015AppearanceBroadcastCoordinator.java` | 外观变更后置协调器，封装异常隔离与邻域扇出 |
| `server-source/src/test/java/org/jfzr/expansion/L015AppearanceAoiBroadcastTest.java` | 协议字节往返、AOI 边界隔离与端到端协调验证 |

## 2. 挂载前置条件

确认各外观处理器可访问 `GameHandler` 持有的 `SpatialAoiGrid.Scenes aoi` 实例（例如由 `GameHandler` 通过只读 getter 或构造注入暴露给下游路由；若 `aoi == null`，协调器内部将安全返回 `0` 且不抛异常）。

## 3. 四类外观提交路径挂载代码（每处 2 行）

### 3.1 `0x78A0` 装备显隐 — `P4FeatureRouter.visibility`
挂载位置：`server-source/src/main/java/org/jfzr/feature/P4FeatureRouter.java`（紧接 `WearSync.publish(context, session);` 之后）

```java
org.jfzr.expansion.l015.L015AppearanceBroadcastCoordinator.broadcastVisibility(
    context, aoiScenes, session);
```

### 3.2 `0x3F91` 时装显隐 — `FeatureHandler.acceptWardrobeVisibility`
挂载位置：`server-source/src/main/java/org/jfzr/feature/FeatureHandler.java`（紧接 `WearSync.publish(ctx, clientSession);` 之后）

```java
org.jfzr.expansion.l015.L015AppearanceBroadcastCoordinator.broadcastVisibility(
    ctx, aoiScenes, clientSession);
```

### 3.3 `0xB566` 时装染色 — `DyePointService.apply`
挂载位置：`server-source/src/main/java/org/jfzr/feature/DyePointService.java`（紧接 `WearSync.publish(ctx, clientSession);` 之后，位于 `reply(ctx, clientSession, 0);` 之前）

```java
org.jfzr.expansion.l015.L015AppearanceBroadcastCoordinator.broadcastEquipment(
    ctx, aoiScenes, clientSession);
```

### 3.4 `0x951F` 快捷换装 — `P12TownAvatarQuickSlotService.handleEquipAvatarQuickSlot`（或 `P12WaveRouter` 成功回执后置钩子）
挂载位置：`server-source/src/main/java/org/jfzr/feature/P12TownAvatarQuickSlotService.java`（事务提交成功、`overrides.put("Result", 0);` 之后）

```java
org.jfzr.expansion.l015.L015AppearanceBroadcastCoordinator.onQuickSlotEquipped(
    ctx, aoiScenes, clientSession);
```

> 说明：`onQuickSlotEquipped` 会先在异常隔离块内补齐本人 `WearSync.publish(ctx, clientSession)`，再向同场景 3x3 AOI 有效邻居广播 `0xA68F`；操作者自身不会收到自身的 `0x58AE`/`0xA68F`。

## 4. 一键回滚说明

1. 删除上述 4 处挂载调用（共 8 行）。
2. 重新执行 `JAVA_TOOL_OPTIONS=-Xmx2g python3 server-source/build.py` 即可瞬间回退至变更前的本人单播行为；`org.jfzr.expansion.l015` 为纯无状态旁路模块，不修改任何数据库表结构，无需执行数据迁移回滚。
