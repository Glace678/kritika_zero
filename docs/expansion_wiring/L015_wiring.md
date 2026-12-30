# L015 次日一键挂载清单：`0xB566`（`DyeAvatar`）原生尾帧验签适配器

## 1. 背景与模块入口

- **问题根因**：真实客户端发送 `0xB566`（`46438`）染色上行包时会在末尾附加 3 字节 `[seq][crc16]` 尾帧，`FrameCodec.tryDecode` 原样保留在 `Packet.body()` 中；存量 `DyePointService.apply` 直接将裸 `packet.body()` 传入 `PlayerEquipInfoBuilder.dyes(byte[])`，后者仅在末尾两字节等于测试魔数 `0xAA 0x55` 时剥离 3 字节，导致真实 CRC-16 尾帧残留在流中并触发 `IllegalArgumentException: Unread quest bytes`，使线上染色请求返回 `0xE237 Result=1`。
- **新增处理器**：`server-source/src/main/java/org/jfzr/expansion/l015/L015DyeAvatarEnvelopeHandler.java`
- **入口方法**：`L015DyeAvatarEnvelopeHandler.apply(GameContext ctx, Session clientSession, Packet packet)`
- **当前状态**：本变更**零修改任何存量 `.java` 文件**，仅新增独立模块、回归测试与本挂载清单；需在次日发布窗口执行下方 2 行挂载生效。

## 2. 次日两行挂载步骤

主路由链路为 `TownServiceRouter.bindInventory`（`server-source/src/main/java/org/jfzr/handler/TownServiceRouter.java:L49-L50`）将 `OP_CHARACTER_EQUIPMENT_B566`（`0xB566` / `46438`）分派至 `EquipmentActions.onPacket`。

### 推荐方式（2 行修改 `EquipmentActions.java`）

目标文件：`server-source/src/main/java/org/jfzr/feature/EquipmentActions.java`

1. 在文件顶部 `import` 区域新增 1 行：
   ```java
   import org.jfzr.expansion.l015.L015DyeAvatarEnvelopeHandler;
   ```
2. 将第 72-75 行的 `DyePointService.apply` 替换为 `L015DyeAvatarEnvelopeHandler.apply`：
   ```java
   if (packet.opcode() == 0xB566) {
     L015DyeAvatarEnvelopeHandler.apply(ctx, clientSession, packet);
     return true;
   }
   ```

### 备选方式（直接在 `TownServiceRouter.java` 独立路由）

若需绕过 `EquipmentActions.onPacket` 直接在主路由器绑定，可在 `TownServiceRouter.java:L49-L50` 将 `OP_CHARACTER_EQUIPMENT_B566` 拆出并绑定：
```java
index.positioned("character.dye", (h, s, p) -> L015DyeAvatarEnvelopeHandler.apply(h.ctx, s, p), OP_CHARACTER_EQUIPMENT_B566);
```

## 3. 一键回滚步骤

若上线后需回退至原版行为，仅需将 `EquipmentActions.java:L73` 恢复为原 1 行绑定并移除对应 `import`：

```java
if (packet.opcode() == 0xB566) {
  DyePointService.apply(ctx, clientSession, packet);
  return true;
}
```

回滚不涉及任何数据库表结构或持久化数据迁移。

## 4. 兼容性与注意事项

- **测试夹具兼容**：`NativeRequestEnvelope.payload` 在启用 `-Djfzr.test.legacyUplinks=true` 时自动兼容 `0xAA55` 假尾帧；存量直接调用 `DyePointService.apply` 的单元测试（如 `WardrobeCommitRegression`）在挂载前完全不受影响，切换主路由后若经路由器调用 `0xB566`，需确保夹具携带合法 CRC-16 尾帧或开启 `-Djfzr.test.legacyUplinks=true`。
- **`0xAA55` 净荷尾字节边界**：若剥离 3 字节真实尾帧后的净荷本身恰好以 `0xAA 0x55` 结尾，`L015DyeAvatarEnvelopeHandler.shieldLegacySentinel` 会显式检测并在长度允许（`<= 2045` 字节）时附加 3 字节保护尾 `[0x00, 0xAA, 0x55]`，抵消 `PlayerEquipInfoBuilder.payload` 的误截断；若超过长度上限则 fail-closed 返回 `0xE237 Result=1`。

## 5. 挂载前后验收命令

```bash
# 1. 编译服务端 JAR
JAVA_TOOL_OPTIONS=-Xmx2g python3 server-source/build.py

# 2. 编译定向回归测试
javac --release 21 -encoding UTF-8 \
  -cp "server-source/build/server.jar:$(echo app/lib/*.jar | tr ' ' ':')" \
  -d /tmp/tc \
  server-source/src/test/java/org/jfzr/expansion/L015DyeAvatarEnvelopeTest.java

# 3. 运行原生 CRC-16 回归（默认模式，拒绝假 0xAA55 尾帧）
LC_ALL=C.UTF-8 java -Xmx512m \
  -cp "/tmp/tc:server-source/build/server.jar:$(echo app/lib/*.jar | tr ' ' ':')" \
  org.jfzr.expansion.L015DyeAvatarEnvelopeTest

# 4. 运行 legacyUplinks 兼容回归（允许 0xAA55 夹具）
LC_ALL=C.UTF-8 java -Xmx512m -Djfzr.test.legacyUplinks=true \
  -cp "/tmp/tc:server-source/build/server.jar:$(echo app/lib/*.jar | tr ' ' ':')" \
  org.jfzr.expansion.L015DyeAvatarEnvelopeTest
```
