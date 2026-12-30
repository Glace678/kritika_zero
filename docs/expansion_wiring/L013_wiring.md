# L013 接线清单（0x12A6 收藏风控 & 0x9FB5 / 0xA78D 登录同步）

本清单声明 `org.jfzr.expansion.l013` 独立包在次日合入共享路由与登录同步管线时的最小 2 行注册点，本次提交不修改任何存量共享 `.java` 文件。

## 1. 模块清单

- `server-source/src/main/java/org/jfzr/expansion/l013/L013BookmarkGuardHandler.java`
  - 负责 `0x12A6` (`MarkingItemCollection`) 静态目录校验、跨分类前缀隔离（`CATEGORY:id`）、单账号上限封顶（默认 `50` 条）、滑动窗口频控（默认 `30 req / 1000ms`）与取消标记幂等释放名额。
- `server-source/src/main/java/org/jfzr/expansion/l013/L013SyncItemCollectionCodec.java`
  - 依据 `opcodes.csv:994` 与 `p12_s2c_catalog.tsv:227` (`40885`, `ItemCollectionList|map|46418|52878`) 编码/解码 `0x9FB5` (`SyncItemCollectionInfo`)，合并 `p4_account_collection` 与 `p9_book` 并强制单包体积上限（默认 `32768` 字节，支持分片）。
- `server-source/src/main/java/org/jfzr/expansion/l013/L013PartialCrestSnapshotBuilder.java`
  - 依据 `native_structured_schema.xml:49` 与 `p12_s2c_catalog.tsv:23` (`42893`, `CrestInfos|map|58990|52878`, `PetStorageInfos|array|33899|14652`)，只读 `p9_traits` 与 `p4_account_collection` 构建非空 `0xA78D` (`PartialListPlayersCrestInfos`) 快照。

## 2. 次日 2 行挂载点

### 2.1 `0x12A6` 路由挂载（`Phase9GameplayRouter.java`）

在 `Phase9GameplayRouter.java` 的 `case 0x12A6:` 分支（约 L279-292），将原 `game.bookmark(...)` 替换为 2 行调用：

```java
// 1) 类级静态实例（支持通过构造参数覆写上限与频控窗口）
private static final org.jfzr.expansion.l013.L013BookmarkGuardHandler L013_BOOKMARK_GUARD =
    new org.jfzr.expansion.l013.L013BookmarkGuardHandler();

// 2) case 0x12A6: 分支直接委托处理并返回 0x16D2 回复包
case 0x12A6:
  return L013_BOOKMARK_GUARD.handlePacket(
      game.db, accountId, game.root, NativeRequestEnvelope.payload(inputPacket, 0, 4200));
```

### 2.2 登录/切角同步管线挂载（`RoleBusinessFrames.java` & 登录下发处）

1. **`0xA78D` (`42893`) 替换空壳输出** — 在 `RoleBusinessFrames.byOpcode(Snapshot, int)`（约 L113-133）新增 2 行分支：

```java
} else if (byOpcodeIndex == org.jfzr.expansion.l013.L013PartialCrestSnapshotBuilder.OPCODE) {
  return org.jfzr.expansion.l013.L013PartialCrestSnapshotBuilder.buildPacket(
      this.ctx.database(), inputSnapshot.character.accountId(), inputSnapshot.character.id(),
      inputSnapshot.account, inputSnapshot.character.name());
```

2. **`0x9FB5` (`40885`) 登录/切角全量同步推送** — 在角色进入世界 / 切角完成后的登录同步下发点（如 `SessionGatewayRouter` 角色快照下发后）追加 2 行：

```java
for (Packet syncFrame : org.jfzr.expansion.l013.L013SyncItemCollectionCodec.buildPackets(
    this.ctx.database(), clientSession.accountId(),
    org.jfzr.expansion.l013.L013SyncItemCollectionCodec.DEFAULT_MAX_PACKET_BYTES)) {
  this.ctx.sendPacket(clientSession, syncFrame);
}
```

## 3. 回归验证命令

```bash
JAVA_TOOL_OPTIONS=-Xmx2g python3 server-source/build.py
javac --release 21 -encoding UTF-8 \
  -cp "server-source/build/server.jar:app/lib/*" \
  -d server-source/build/test-classes \
  server-source/src/test/java/org/jfzr/expansion/L013BookmarkAndSyncTest.java
java -Xmx256m -cp "server-source/build/test-classes:server-source/build/server.jar:app/lib/*" \
  org.jfzr.expansion.L013BookmarkAndSyncTest
```
