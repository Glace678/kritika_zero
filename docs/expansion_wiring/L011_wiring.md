# L011 灵魂协议扩展挂载指南（0x4498 撞码消歧 + 0x08E5/0xE61A/鉴定词条）

## 1. 模块清单（零冲突独立包）

本方案所有实现均封装于 `org.jfzr.expansion.l011`，不修改任何存量共享 `.java` 文件：

| 文件 | 职责 |
| --- | --- |
| `server-source/src/main/java/org/jfzr/expansion/l011/L011Opcode0x4498Disambiguator.java` | `0x4498` 入口按载荷结构无损消歧 `UseSoulStone(II, 8B)` 与 `RequestProductList(IISIIIIISIAB, >=45B)`，向下兼容 `0x4496` |
| `server-source/src/main/java/org/jfzr/expansion/l011/L011SoulOptionStore.java` | `l011_soul_options` 建表、按品阶抽取 1–3 条词条落库、按角色查询已装备灵魂与词条 |
| `server-source/src/main/java/org/jfzr/expansion/l011/L011SoulWireCodec.java` | S2C `ChangeSoulEquipSets (0x08E5)`、`PartialListPlayersEquipSouls (0xE61A)`、`IdentifySoul (0xF460)` 真实投影编解码与对称反向解码器 |
| `server-source/src/test/java/org/jfzr/expansion/L011SoulProtocolWireTest.java` | 消歧、落库、线格式往返与字节兼容性回归测试 |

## 2. 功能开关与回滚

- JVM 系统属性：`-Djfzr.l011.soul.enabled`（默认 `true`）。
- **无损回滚**：启动参数设置 `-Djfzr.l011.soul.enabled=false` 后：
  - `L011Opcode0x4498Disambiguator.normalizeForRouter(packet)` 原样透传 `0x4498`，恢复存量路由行为；
  - `l011_soul_options` 为独立增量表，不影响 `p9_souls` 及存量表结构；
  - `0xE61A` 空数组编码与 `RolePartialNativeCodec` 逐字节一致。

## 3. 挂载点说明（次日合入主路由时参考）

### 3.1 启动建表（`Bootstrap` / `Phase9Endgame.install`）

```java
if (L011Opcode0x4498Disambiguator.isEnabled()) {
  L011SoulOptionStore.install(database);
}
```

### 3.2 `0x4498` 撞码入口消歧（`Phase9GameplayRouter.handle` / `dispatchOutcome`）

在调用 `Phase9Wire.decode(inputPacket)` 之前执行：

```java
Packet effectivePacket = L011Opcode0x4498Disambiguator.normalizeForRouter(inputPacket);
```

- 当 `inputPacket` 为 `0x4498` 且去尾 CRC 后载荷精确为 8 字节 `II`（`slot >= 0`、`1 <= count <= 20`）时，自动改帧为 `0x4496` 分流至灵魂石开启处理器并回发 `0xD47C`；
- 当 `inputPacket` 为 `0x4498` 拍卖行查询（`IISIIIIISIAB`，最小长度 45 字节）时，原样透传给拍卖行处理器并回发 `0x004F`；
- 既有测试直接发送 `0x4496` 时保持 100% 兼容。

### 3.3 `0x632F` 鉴定词条落库与回包（`Phase9WireSoulInventory.identify` & `Phase9Replies`）

在 `0x632F` 鉴定事务内，对每颗被鉴定的灵魂调用：

```java
L011SoulOptionStore.identifyAndPersistOptions(connection, owner, oid, null, null);
```

回包 `0xF460` 时改用 `L011SoulWireCodec.encodeIdentifySoulReplyPacket(status, souls)` 输出真实 `IdentifiedOptions` 数组（元素类型为 `Apple::IncreaseStatus`）。

### 3.4 角色登录 / 穿脱灵魂投影（`0xE61A` & `0x08E5`）

- 登录同步角色装备灵魂（替代 `RolePartialNativeCodec` 58906 空数组占位）：
  ```java
  Packet p = L011SoulWireCodec.projectPartialListPlayersEquipSouls(db, accountId, playerId, characterId);
  ctx.sendPacket(session, p);
  ```
- 穿戴 / 卸下灵魂（`0x4C4B` / `0x9D6A` 成功后）广播套装变化 `0x08E5`：
  ```java
  Packet p = L011SoulWireCodec.projectChangeSoulEquipSets(db, playerId, session.playerSerial(), characterId);
  ctx.sendPacket(session, p);
  ```

## 4. 本地验证命令

```bash
# 1. 全量编译服务端
python3 server-source/build.py

# 2. 运行既有 G07 回归
mkdir -p /tmp/test-classes
javac --release 21 -encoding UTF-8 -cp "server-source/build/classes:app/lib/*" -d /tmp/test-classes server-source/src/test/java/LoopG07CollectionSoulRegression.java
java -cp "/tmp/test-classes:server-source/build/classes:app/lib/*" LoopG07CollectionSoulRegression

# 3. 运行 L011 协议与编解码测试
javac --release 21 -encoding UTF-8 -cp "server-source/build/classes:app/lib/*" -d /tmp/test-classes server-source/src/test/java/org/jfzr/expansion/L011SoulProtocolWireTest.java
java -cp "/tmp/test-classes:server-source/build/classes:app/lib/*" org.jfzr.expansion.L011SoulProtocolWireTest
```
