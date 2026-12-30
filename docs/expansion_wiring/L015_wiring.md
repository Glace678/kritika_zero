# L015 次日一键挂载清单 — `L015SafeAppearanceCodec`

> **并发窗口文件锁声明**：当前 200 路全并发开发窗口严禁直接修改 `RoleAppearanceFrames.java`、`RoleWardrobeView.java`、`DyePointCodec.java` 或 `DyePointService.java`。所有安全编解码能力已无状态封装至 `org.jfzr.expansion.l015.L015SafeAppearanceCodec`，待次日统一合流窗口按下方 2 行替换接入即可生效；移除对应委托行即可瞬时回滚。

## 1. 外观帧补丁（`RoleAppearanceFrames.java`）

目标文件：`server-source/src/main/java/org/jfzr/protocol/RoleAppearanceFrames.java`（L235-L272）

将 `patchAppleItemUid` 与 `patchStatusFloat` 方法体分别替换为 1 行委托：

```java
// L235: patchAppleItemUid
return org.jfzr.expansion.l015.L015SafeAppearanceCodec.patchAppleItemUidSafe(inputPayload, numbers);

// L254: patchStatusFloat
return org.jfzr.expansion.l015.L015SafeAppearanceCodec.patchStatusFloatSafe(inputPayload, patchStatusFloatKey, amount);
```

修复效果：偏移循环变量由有符号 `byte` 升级为 `int`，彻底消除 >127 字节载荷 `flag` 从 `126` 溢出为 `-128` 导致的 `ArrayIndexOutOfBoundsException`。

## 2. 衣柜通道色值编码（`RoleWardrobeView.java`）

目标文件：`server-source/src/main/java/org/jfzr/protocol/RoleWardrobeView.java`（L181-L195）

将 `wardrobeColors` 方法体替换为 2 行委托：

```java
var catalog = org.jfzr.feature.SoloGuildProgress.catalog(ctx.database());
return org.jfzr.expansion.l015.L015SafeAppearanceCodec.wardrobeColorsSafe(catalog, channels);
```

修复效果：通过 `AppearanceCatalog.resolveColor` 在色表缺失键 `0` 时稳定回退 `DEFAULT_RGBA`，消除仅染高编号通道（1/2/3）触发的 `IllegalStateException`。

## 3. `0xE036` 染色点购买 CRC-16 验签（`DyePointService.java`）

目标文件：`server-source/src/main/java/org/jfzr/feature/DyePointService.java`（L173）

将 `DyePointCodec.product(packet.body())` 替换为 1 行委托（无需改动 `DyePointCodec.java`）：

```java
// 替换前: long product = DyePointCodec.product(packet.body());
long product = org.jfzr.expansion.l015.L015SafeAppearanceCodec.decodeDyeProductSafe(packet);
```

修复效果：对带 3 字节尾帧的 7 字节 `0xE036` 请求强制执行 `NativeRequestEnvelope.payload(packet, 4, 4)` CRC-16 完整性校验，拒绝篡改尾帧，同时兼容 4 字节无尾帧内部测试包。

## 4. 验证与回滚

- **单测验证**：运行 `org.jfzr.expansion.L015SafeAppearanceCodecTest`
- **瞬时回滚**：还原上述委托行即可无副作用退回原实现。
