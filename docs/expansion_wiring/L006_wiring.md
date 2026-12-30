# L006 接线指南：自动对战实时频道聚合引擎、三路 AOI 广播编解码与防探测风控

## 1. 交付范围（200 路零冲突写锁）

本批次严格隔离于独立扩展包与测试目录，未修改任何存量业务文件：

- `server-source/src/main/java/org/jfzr/expansion/l006/L006ChannelCatalog.java`
  - 受控公开频道目录（频道 ID、名称、门槛战力、房间上限、白名单 `stageId`），按 `channelId` 升序排列。
  - 房间可见性守卫：强制剔除 `TEST_` / `GM_` / `HIDDEN_` / `PRIVATE_` 前缀（不区分大小写、忽略首尾空白）、非白名单 `stageId`、含控制字符与无有效房主的幽灵房。
- `server-source/src/main/java/org/jfzr/expansion/l006/L006ChannelRequestGuard.java`
  - `0xF9C3`（`ToServer::AutoBattleSystem::GetAutoBattleChannelList`）解析守卫：载荷上限 `256B`（支持 `0B` 默认查询与 `20B` 五字段结构化筛选）、公开频道白名单校验、战力范围 `[0, 10_000_000]`、分页边界 `[1, 100]` / `[1, 50]` 及每角色 `500ms` 频控窗口。
- `server-source/src/main/java/org/jfzr/expansion/l006/L006AutoBattleChannelService.java`
  - 只读实时聚合 `p14_auto_room`、`p14_auto_seat` 与 `game_character`（`delete_at IS NULL`），支持冷库零 DDL 与 SQLite `mode=ro` 只读连接。
  - SQL 与 Java 聚合双层纵深过滤，绝不将私密/测试/隐藏/幽灵房计入频道在线人数或活跃房间数。
- `server-source/src/main/java/org/jfzr/expansion/l006/L006AutoBattleBroadcastCodec.java`
  - 严格对齐 `p12_s2c_catalog.tsv` 的四路 S2C 逐字节编解码与反向校验：
    - `0xDB71`（56177）`AutoBattleSystem::GetAutoBattleChannels` -> `Channels|array|14449|14652`
    - `0x5A13`（23059）`AutoBattleSystem::RemovePlayerInStage` -> `PlayerId|wstring;IsRoomOwner|bool`
    - `0x9D9F`（40351）`AutoBattleSystem::SyncBattleResult` -> `result|array|52541|14652`
    - `0xC7A8`（51112）`AutoBattleSystem::RemovePlayerFromRoom` -> `PlayerId|wstring`
- `server-source/src/test/java/org/jfzr/expansion/l006/L006AutoBattleChannelTest.java`

## 2. 次日接线点（供集成阶段按序合入）

### 2.1 启用 `0xF9C3 -> 0xDB71` 频道查询
1. **`ClientUplinkTable.java`（L322-325）**：移除 `63939`（`0xF9C3`）单机无频道占位抑制项，转交 `P12ProgressionMiscService` 路由。
2. **`P12ProgressionMiscService.java`**：持有单例 `L006AutoBattleChannelService`，在收到 `0xF9C3` 时调用：
   ```java
   ChannelQueryResult result = l006ChannelService.handleGetAutoBattleChannelList(
       dao, session.characterId(), businessPacket.body());
   if (result.allowed() && result.s2cPacket() != null) {
     sender.accept(result.s2cPacket());
   }
   ```
   被守卫拒绝（超长/畸形/非法频道/越界战力/越界分页/500ms 频控）时直接记录风控日志并返回，不下发隐藏元数据。
3. **`ServerFrameCatalog.java`（L146-149）**：登录阶段若需下发非空频道视图，可直接复用 `L006AutoBattleChannelService.aggregatePublicChannels` + `L006AutoBattleBroadcastCodec.encodeGetAutoBattleChannels`。

### 2.2 接入三路 AOI 广播编解码
在 `AutoBattleRooms.java` 完成以下事务提交后（事务外发包，禁止在 SQLite 写锁内阻塞 I/O），向同房对手会话下发对应广播帧：
- **房内离场 / 踢人 / 断线**：`L006AutoBattleBroadcastCodec.encodeRemovePlayerFromRoom(leavingPlayerName)`（`0xC7A8`）。
- **战场内离场 / 断线**：`L006AutoBattleBroadcastCodec.encodeRemovePlayerInStage(leavingPlayerName, isRoomOwner)`（`0x5A13`）。
- **单回合 / 战局结算同步**：`L006AutoBattleBroadcastCodec.encodeSyncBattleResult(entries)`（`0x9D9F`）。

## 3. 验证命令

```bash
# 1. 全量构建服务端 JAR
JAVA_TOOL_OPTIONS=-Xmx2g python3 server-source/build.py

# 2. 编译并运行 L006 确定性单测
mkdir -p /tmp/l006-tc
javac --release 21 -encoding UTF-8 \
  -cp "server-source/build/server.jar:$(echo app/lib/*.jar | tr ' ' ':')" \
  -d /tmp/l006-tc \
  server-source/src/test/java/org/jfzr/expansion/l006/L006AutoBattleChannelTest.java
LC_ALL=C.UTF-8 java -Xmx512m \
  -cp "/tmp/l006-tc:server-source/build/server.jar:$(echo app/lib/*.jar | tr ' ' ':')" \
  org.jfzr.expansion.l006.L006AutoBattleChannelTest
```
