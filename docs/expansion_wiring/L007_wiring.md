# L007 竞猜扩展包次日挂载清单

本扩展包在严格遵守 200 路全并发硬文件锁的前提下独立交付于 `org.jfzr.expansion.l007`，次日合流阶段仅需在主干挂载以下 2 处注册代码即可接通 `0xC5DB -> 0x5C6E`、`0x00A7` 推送与竞猜轮次生命周期调度。

## 1. 路由层挂载 `0xC5DB` (`RequestActivatedBettingList`)

在 `server-source/src/main/java/org/jfzr/feature/P12WaveRouter.java`（`tryHandle` 入口、`!P12BinaryWireCodec.supportsC2s(opcode)` 判定之前）增加 1 行分发：

```java
if (opcode == org.jfzr.expansion.l007.L007BettingProtocolHandler.OP_C2S_ACTIVATED_LIST) {
  return org.jfzr.expansion.l007.L007BettingProtocolHandler.tryHandle(
      new P12WaveStateDao(context.database(), batchEngineFor(context.database())),
      clientSession, packet, reply -> context.sendPacket(clientSession, reply));
}
```

> 可选同步项：在 `server-source/src/main/java/org/jfzr/feature/P12EconomyService.java` 的 `readBettingStake` 中将主体委托给 `L007BettingWireDecoder.readBettingStake(body)`，即可消除原生数组下注包的 12B/16B 长度截断。

## 2. 启动调度器与角色登录 `0x00A7` 推送

### 2.1 服务器启动挂载 `L007BettingLifecycleEngine`

在 `server-source/src/main/java/org/jfzr/Bootstrap.java`（`installCoreServices(GameContext gameContext)` 末尾）增加 1 行启动调用：

```java
new org.jfzr.expansion.l007.L007BettingLifecycleEngine(
    new org.jfzr.data.dao.P12WaveStateDao(db, org.jfzr.feature.P12WaveRouter.batchEngineFor(db)),
    (charId, pkt) -> gameContext.sessions().all().stream()
        .filter(s -> s.characterId() == charId)
        .forEach(s -> gameContext.sendPacket(s, pkt)))
    .start(1000L);
```

### 2.2 角色选角登录推送 `0x00A7` (`OnNoticeBettingRewardStatus`)

在 `server-source/src/main/java/org/jfzr/handler/RoleSelection.java`（`sendSessionPreferenceRestoration(GameHandler game, Session clientSession)` 末尾）增加 1 行推送调用：

```java
org.jfzr.expansion.l007.L007BettingProtocolHandler.pushRewardStatusOnLogin(
    prefDao, clientSession.characterId(),
    pkt -> StagePresentationFrames.sendCapturedPacket(game, clientSession, pkt));
```

## 3. 合流后验证命令

```bash
JAVA_TOOL_OPTIONS=-Xmx2g python3 server-source/build.py --build-dir /tmp/build-l007
java -ea -cp "/tmp/build-l007/test-classes:/tmp/build-l007/server.jar:app/lib/*" org.jfzr.expansion.L007BettingLifecycleTest
java -ea -cp "/tmp/build-l007/test-classes:/tmp/build-l007/server.jar:app/lib/*" org.jfzr.economy.zenith.LoopG11BettingClosureRegression
```
