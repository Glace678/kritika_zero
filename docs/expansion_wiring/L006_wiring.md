# L006 协议分发器次日 2 行接线清单

本清单用于在 200 路全并发合入后的次日集成窗口，以**最小 2 行路由代码 + 6 行协议表补录**一键启用 L006 的 5 条目标 C2S 协议（`0x2F1A`、`0x658E`、`0x65F4`、`0x6DB9`、`0xF9C3`）全闭环。

## 1. 独立模块清单（已就绪，零冲突）

- `server-source/src/main/java/org/jfzr/expansion/l006/L006Opcodes.java`
- `server-source/src/main/java/org/jfzr/expansion/l006/L006WireCodec.java`
- `server-source/src/main/java/org/jfzr/expansion/l006/L006PacketDispatcher.java`
- `server-source/src/test/java/org/jfzr/expansion/L006ProtocolRouterTest.java`

## 2. 次日一键挂载：2 行主路由注册代码

### 挂载点 1：`server-source/src/main/java/org/jfzr/handler/GameHandler.java`（约 L300，`buildRoutes()`）

将 `index.freeze(...)` 的第 1 个准入谓词从：

```java
        P12BinaryWireCodec::supportsC2s,
```

替换为（**第 1 行**）：

```java
        op -> P12BinaryWireCodec.supportsC2s(op) || org.jfzr.expansion.l006.L006PacketDispatcher.supports(op),
```

### 挂载点 2：`server-source/src/main/java/org/jfzr/feature/P12WaveRouter.java`（约 L141，`tryHandle(...)`）

在 `if (isRedlineOpcode(opcode) || !P12BinaryWireCodec.supportsC2s(opcode))` 之前插入（**第 2 行**）：

```java
    if (org.jfzr.expansion.l006.L006PacketDispatcher.tryHandle(context, clientSession, packet)) return true;
```

> 说明：L006 5 条 C2S 均不在红线表内；前置挂载后，`L006PacketDispatcher` 会在 `P12BinaryWireCodec.supportsC2s` 之前直接完成零异常载荷校验、权威业务处理与逐字节 S2C 回包，未知 opcode 返回 `false` 并保持原链路零副作用。

## 3. 协议表补录清单

### 3.1 `server-source/src/main/resources/p12_wire_schemas.tsv`（追加 5 行，Tab 分隔）

表头：`# c2s_op	s2c_op	wave	system	c2s_msg	s2c_msg	route_mode	serialize_va	onpacket_va	field_spec`

```tsv
12058	34069	3	PvpSystem	GetPvpTournamentFinalPlayerIds	GetPvpTournamentFinalPlayerIds	reply	0x014BBDB0	0x01bcc4b0	PrevFinalPlayerIds|struct_hdr|32084|45978;key|wstring|0|0;value|wstring|0|0
25998	38744	3	PvpSystem	GetPvpTournamentWinner	GetPvpTournamentWinner	reply	0x014B1480	0x01c1ee00	WinnerPlayerId|wstring|0|0
26100	11186	3	PvpSystem	UpdatePvpTournamentCancel	UpdatePvpTournamentCancel	reply	0x014B14C0	0x014b1500	IsCancel|bool|0|0
28089	15724	3	PvpSystem	RequestSetPvpAwaiting	PartialListPlayersDynamicInfo	reply	0x0145DCD0	none	NONE
63939	56177	4	AutoBattleSystem	GetAutoBattleChannelList	GetAutoBattleChannels	reply	0x01839940	0x018eee50	Channels|array|14449|14652
```

### 3.2 `server-source/src/main/resources/p12_s2c_catalog.tsv`（追加 1 行，Tab 分隔）

表头：`# s2c_op	wave	system	s2c_msg	trigger_kind	serialize_va	onpacket_va	field_spec`

```tsv
11186	3	PvpSystem	UpdatePvpTournamentCancel	c2s_direct_reply	0x014B14C0	0x014b1500	IsCancel|bool|0|0
```

> 可选诊断同步：次日接线完成后，可同步更新 `server-source/src/main/java/org/jfzr/protocol/ClientUplinkTable.java`（L305-L307、L322-L325）中的旧版“单机无 PvP / 单机无自动战斗频道”注释为已启用状态。

## 4. 协议映射与字节序核对表

| C2S Opcode | C2S 消息名 | S2C Opcode | S2C 消息名 | 关键字段与原生标签 |
| --- | --- | --- | --- | --- |
| `0x2F1A` (`12058`) | `PvpSystem::GetPvpTournamentFinalPlayerIds` | `0x8515` (`34069`) | `PvpSystem::GetPvpTournamentFinalPlayerIds` | `PrevFinalPlayerIds` (`struct_hdr` `32084\|45978`) + `key` (`wstring`) + `value` (`wstring`) |
| `0x658E` (`25998`) | `PvpSystem::GetPvpTournamentWinner` | `0x9758` (`38744`) | `PvpSystem::GetPvpTournamentWinner` | `WinnerPlayerId` (`wstring`) |
| `0x65F4` (`26100`) | `PvpSystem::UpdatePvpTournamentCancel` | `0x2BB2` (`11186`) | `PvpSystem::UpdatePvpTournamentCancel` | `IsCancel` (`bool` / `u8` 0\|1) |
| `0x6DB9` (`28089`) | `PvpSystem::RequestSetPvpAwaiting` | `0x3D6C` (`15724`) | `PartialListPlayersDynamicInfo` | `AccountId` + `PlayerId` + `DynamicInfo.IsPvpAwaiting` (`bool8`) |
| `0xF9C3` (`63939`) | `AutoBattleSystem::GetAutoBattleChannelList` | `0xDB71` (`56177`) | `AutoBattleSystem::GetAutoBattleChannels` | `Channels` (`array` `14449\|14652`, 元素为 `item_N` + `45978` + `wstring` + `wstring`) |

## 5. 接线后验证命令

```bash
# 1. 全量编译（须 0 错误）
JAVA_TOOL_OPTIONS=-Xmx2g python3 server-source/build.py

# 2. 编译并运行 L006 独立协议分发与逐字节编解码测试
CP="server-source/build/classes:server-source/src/main/resources:app/lib/*"
mkdir -p /tmp/l006-test-classes
javac --release 21 -encoding UTF-8 -cp "$CP" -d /tmp/l006-test-classes \
  server-source/src/test/java/org/jfzr/expansion/L006ProtocolRouterTest.java
java -ea -cp "/tmp/l006-test-classes:$CP" org.jfzr.expansion.L006ProtocolRouterTest

# 3. 运行 6 组存量核心回归套件
javac --release 21 -encoding UTF-8 -cp "$CP" -d /tmp/l006-test-classes \
  server-source/src/test/java/P12AllWavesRegression.java \
  server-source/src/test/java/P12DeepeningRegression.java \
  server-source/src/test/java/org/jfzr/pvp/PvpTournamentStateMachineRegression.java \
  server-source/src/test/java/org/jfzr/pvp/arena/autobattle/AutoBattleRoomListRegression.java \
  server-source/src/test/java/org/jfzr/protocol/PacketReaderBoundsRegression.java \
  server-source/src/test/java/PvpLeaveRoomRegression.java

java -ea -cp "/tmp/l006-test-classes:$CP" P12AllWavesRegression
java -ea -cp "/tmp/l006-test-classes:$CP" P12DeepeningRegression
java -ea -cp "/tmp/l006-test-classes:$CP" org.jfzr.pvp.PvpTournamentStateMachineRegression
java -ea -cp "/tmp/l006-test-classes:$CP" org.jfzr.pvp.arena.autobattle.AutoBattleRoomListRegression
java -ea -cp "/tmp/l006-test-classes:$CP" org.jfzr.protocol.PacketReaderBoundsRegression
java -ea -cp "/tmp/l006-test-classes:$CP" PvpLeaveRoomRegression
```
