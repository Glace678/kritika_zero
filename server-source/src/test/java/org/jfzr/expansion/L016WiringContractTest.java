// 【模块职责】L016 权威门面签名、跨包回调解耦、0xD67A 单轨分流、碰撞尺度统一与废弃入口契约验证测试。
// 【上游入口与下游输出】独立 java main 入口；直接验证 L016ExpansionModule、L016WiringCallbacks、L016SecretRoomEngine 与废弃类注解。
// 【线程模型与不变量】覆盖单线程确定性契约与 Netty EmbeddedChannel EventLoop 派发；每个用例结束后清理全局回调状态。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更 L016 门面签名、0xD67A 分流或回调桥接后必须运行本类并确保退出码为 0。

package org.jfzr.expansion;

import io.netty.channel.embedded.EmbeddedChannel;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.jfzr.data.Database;
import org.jfzr.expansion.l016.L016ChestLedgerStore;
import org.jfzr.expansion.l016.L016ExpansionModule;
import org.jfzr.expansion.l016.L016ExpansionModule.LocationConditionOutcome;
import org.jfzr.expansion.l016.L016ExpansionModule.LocationRouteBranch;
import org.jfzr.expansion.l016.L016LenientEventCatalog;
import org.jfzr.expansion.l016.L016LocationEventCodec;
import org.jfzr.expansion.l016.L016LocationEventSpec;
import org.jfzr.expansion.l016.L016LocationFairPlayGuard;
import org.jfzr.expansion.l016.L016MovementAndLocationGate;
import org.jfzr.expansion.l016.L016PartyRoomBroadcaster;
import org.jfzr.expansion.l016.L016ScriptedExpiryClearHook;
import org.jfzr.expansion.l016.L016SecretRoomBarrierRegistry;
import org.jfzr.expansion.l016.L016SecretRoomCoordinator;
import org.jfzr.expansion.l016.L016SecretRoomEngine;
import org.jfzr.expansion.l016.L016SecretRoomRouter;
import org.jfzr.expansion.l016.L016SharedRoomState;
import org.jfzr.expansion.l016.L016StageEasterEggCatalog;
import org.jfzr.expansion.l016.L016WiringCallbacks;
import org.jfzr.fairplay.FairPlayReportBridge;
import org.jfzr.fairplay.Signal;
import org.jfzr.gateway.UnifiedOpcodeDispatcher;
import org.jfzr.handler.GameHandler;
import org.jfzr.net.aoi.VillagePositionStream;
import org.jfzr.protocol.Packet;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

public final class L016WiringContractTest {
  private static int assertions = 0;

  private L016WiringContractTest() {}

  public static void main(String[] args) throws Exception {
    try {
      testFacadeSignaturesAndNonConflictingRegister();
      testPreCheckMovementPacketReturnTypeAndIsolation();
      testCrossPackageCallbackDecouplingAndGenerationGuard();
      testUnregisteredCallbackDegradesSafely();
      testSingleTrackHandleLocationConditionRouting();
      testUnifiedCollisionHullScale();
      testDeprecatedParallelPrototypesMarkedForRemoval();
      System.out.println("PASS L016WiringContractTest assertions=" + assertions);
    } finally {
      L016WiringCallbacks.clearWarpGateOpener();
    }
  }

  private static void check(boolean condition, String message) {
    assertions++;
    if (!condition) {
      throw new AssertionError("契约断言失败: " + message);
    }
  }

  /** 1. 验证 L016ExpansionModule 静态门面方法签名、register 非空操作且不抢占 0xD67A / 0x2997。 */
  private static void testFacadeSignaturesAndNonConflictingRegister() throws Exception {
    Method preCheck =
        L016ExpansionModule.class.getMethod(
            "preCheckMovementPacket", Database.class, Session.class, Packet.class);
    check(preCheck.getReturnType() == boolean.class, "preCheckMovementPacket 必须返回 primitive boolean");

    Method registerSingle =
        L016ExpansionModule.class.getMethod("register", UnifiedOpcodeDispatcher.Builder.class);
    check(registerSingle.getReturnType() == void.class, "register(index) 必须返回 void");

    var builder = new UnifiedOpcodeDispatcher.Builder<GameHandler>(op -> false);
    // 先占位 0xD67A 与 0x2997，模拟 FeatureCommandRouter / StageVisitRequests 已注册
    builder.game("existing.location", (h, s, p) -> {}, 0xD67A);
    builder.game("existing.intrusion", (h, s, p) -> {}, 0x2997);

    L016WiringCallbacks.clearWarpGateOpener();
    AtomicInteger openerCalls = new AtomicInteger();
    L016ExpansionModule.register(builder, (s, trigger) -> openerCalls.incrementAndGet());
    check(L016ExpansionModule.isRegistered(), "register 后 isRegistered 必须为 true");
    check(L016ExpansionModule.isReady(), "register 后 isReady 必须为 true（非空操作）");
    check(L016WiringCallbacks.hasWarpGateOpener(), "register(index, opener) 应完成回调绑定");

    // 确认未抢占既有 opcode：冻结分发器不应抛重复注册异常
    var frozen =
        builder.freeze(
            op -> false,
            op -> false,
            op -> false,
            new UnifiedOpcodeDispatcher.Target<>(
                "binary", UnifiedOpcodeDispatcher.Preparation.SESSION, (h, s, p) -> {}),
            new UnifiedOpcodeDispatcher.Target<>(
                "unregistered", UnifiedOpcodeDispatcher.Preparation.UNREGISTERED, (h, s, p) -> {}));
    check(frozen != null, "register 不得与既有 0xD67A / 0x2997 发生 UnifiedOpcodeDispatcher 重复冲突");
    L016WiringCallbacks.clearWarpGateOpener();
  }

  /** 2. 验证 preCheckMovementPacket 对非法穿墙返回 false、正常移动返回 true 且空/异常边界隔离。 */
  private static void testPreCheckMovementPacketReturnTypeAndIsolation() {
    check(L016ExpansionModule.preCheckMovementPacket(null, null, null), "null 参数必须安全返回 true");

    Session session = new Session("l016-contract-move", null, Stage.GAME);
    session.account("acc_move");
    session.characterId(3101);
    session.playerSerial(3101);
    session.villageEntry(false);
    session.currentStage(L016SecretRoomBarrierRegistry.DEFAULT_STAGE_ID);
    session.combatSector(L016SecretRoomBarrierRegistry.DEFAULT_SECTOR_ID);
    session.dungeonRunId("run-contract-move");
    FairPlayReportBridge.clear(session);

    try {
      Packet outside =
          VillagePositionStream.encodePositionSync(3101, new float[] {80f, 0f, 0f}, 100);
      Packet teleportInside =
          VillagePositionStream.encodePositionSync(3101, new float[] {150f, 0f, 0f}, 150);
      check(
          L016ExpansionModule.preCheckMovementPacket(null, session, outside),
          "密室外合法移动应返回 true");
      check(
          !L016ExpansionModule.preCheckMovementPacket(null, session, teleportInside),
          "未解锁密室穿墙瞬移应返回 false（由 GameHandler.dispatchTarget 执行 return true; 消费）");

      // 畸形载荷不应向 EventLoop 抛异常
      Packet malformed = new Packet(VillagePositionStream.OP_POSITION_SYNC, new byte[] {1, 2});
      boolean malformedResult =
          L016ExpansionModule.preCheckMovementPacket(null, session, malformed);
      check(!malformedResult, "畸形移动包被门禁拦截返回 false 且不抛未捕获异常");
    } finally {
      L016MovementAndLocationGate.defaultGate().clearSession(session);
      FairPlayReportBridge.clear(session);
    }
  }

  /** 3. 验证 L016WiringCallbacks + L016ScriptedExpiryClearHook 跨包回调解耦、单次开门与旧代次拦截。 */
  private static void testCrossPackageCallbackDecouplingAndGenerationGuard() {
    L016WiringCallbacks.clearWarpGateOpener();
    AtomicInteger openCalls = new AtomicInteger();
    AtomicReference<String> lastTrigger = new AtomicReference<>();

    // 模拟 org.jfzr.handler 包在构造器中注册开门 Lambda
    L016WiringCallbacks.registerWarpGateOpener(
        (session, trigger) -> {
          openCalls.incrementAndGet();
          lastTrigger.set(trigger);
        });

    EmbeddedChannel channel = new EmbeddedChannel();
    Session owner = new Session("l016-callback-owner", channel, Stage.GAME);
    owner.account("acc_cb");
    owner.characterId(3201);
    owner.villageEntry(false);
    owner.currentStage("Stage_Contract");
    owner.combatSector("Sector_01");

    try {
      AtomicBoolean timelineBlocked = new AtomicBoolean(true);
      AtomicBoolean alreadyCleared = new AtomicBoolean(false);
      AtomicBoolean generationValid = new AtomicBoolean(true);
      AtomicInteger probeCalls = new AtomicInteger();

      L016ScriptedExpiryClearHook hook =
          new L016ScriptedExpiryClearHook(
              new L016ScriptedExpiryClearHook.SectorContextKey("Stage_Contract", "Sector_01", 9L),
              timelineBlocked::get,
              alreadyCleared::get,
              () ->
                  L016WiringCallbacks.executeClearProbeAndOpen(
                      owner,
                      "L016脚本对象到期",
                      generationValid::get,
                      () -> {
                        probeCalls.incrementAndGet();
                        return alreadyCleared.compareAndSet(false, true);
                      }));

      // 仍阻塞时不触发
      check(!hook.onTimelineChanged("Stage_Contract", "Sector_01", 9L), "阻塞期间不得触发开门");
      check(openCalls.get() == 0, "阻塞期间开门回调次数必须为 0");

      // 先清怪后阻塞解除：严格单次触发
      timelineBlocked.set(false);
      check(hook.onTimelineChanged("Stage_Contract", "Sector_01", 9L), "阻塞解除应触发单次补探针");
      check(probeCalls.get() == 1, "清场探针应执行 1 次");
      check(openCalls.get() == 1, "开门回调应仅触发 1 次");
      check("L016脚本对象到期".equals(lastTrigger.get()), "触发原因应透传至开门回调");

      // 同代次重复回调被幂等拦截
      check(!hook.onTimelineChanged("Stage_Contract", "Sector_01", 9L), "重复回调不得二次触发");
      check(openCalls.get() == 1, "重复回调不得二次开门");

      // 切区后旧代次失效：generationValid=false 拦截开门
      generationValid.set(false);
      boolean staleOpened =
          L016WiringCallbacks.executeClearProbeAndOpen(
              owner, "L016脚本对象到期", generationValid::get, () -> true);
      check(!staleOpened, "旧代次失效后必须拦截开门");
      check(openCalls.get() == 1, "旧代次不得递增开门次数");

      // 验证 createScriptedExpiryHook + runOnOwner 在真实 Netty EmbeddedChannel 上可执行无异常
      AtomicBoolean liveGenValid = new AtomicBoolean(false);
      AtomicBoolean liveBlocked = new AtomicBoolean(true);
      L016ScriptedExpiryClearHook liveHook =
          L016WiringCallbacks.createScriptedExpiryHook(
              "Stage_Contract",
              "Sector_02",
              10L,
              owner,
              liveBlocked::get,
              () -> false,
              liveGenValid::get);
      liveBlocked.set(false);
      check(liveHook.onTimelineChanged("Stage_Contract", "Sector_02", 10L), "liveHook 应派发任务");
      channel.runPendingTasks();
      check(openCalls.get() == 1, "EventLoop 内代次校验为 false 时不得开门");
    } finally {
      channel.finishAndReleaseAll();
      L016WiringCallbacks.clearWarpGateOpener();
    }
  }

  /** 4. 验证未注册开门回调与回调抛异常时均安全降级，绝不抛 NPE 或穿透 EventLoop。 */
  private static void testUnregisteredCallbackDegradesSafely() {
    L016WiringCallbacks.clearWarpGateOpener();
    Session owner = new Session("l016-noop-owner", null, Stage.GAME);
    check(!L016WiringCallbacks.hasWarpGateOpener(), "清空后 hasWarpGateOpener 应为 false");
    check(!L016WiringCallbacks.openWarpGate(owner, "test"), "未注册回调时应安全返回 false 不抛 NPE");
    check(!L016WiringCallbacks.openWarpGate(null, "test"), "null 会话应安全返回 false");

    L016WiringCallbacks.registerWarpGateOpener(
        (s, trigger) -> {
          throw new IllegalStateException("simulated handler failure");
        });
    check(
        !L016WiringCallbacks.openWarpGate(owner, "fault"),
        "回调内部异常必须在适配器边界隔离并返回 false");
    L016WiringCallbacks.clearWarpGateOpener();
  }

  /** 5. 验证 0xD67A 单一权威分流：穿墙门禁优先 -> 压力板事件权威拒收记风控 -> 合法宽容事件单轨回包 0x7BCD。 */
  private static void testSingleTrackHandleLocationConditionRouting() {
    // 5a. 穿墙冷却/未解锁密室拦截优先
    Session wallclipSession = new Session("l016-d67a-wallclip", null, Stage.GAME);
    wallclipSession.account("acc_wc");
    wallclipSession.characterId(3301);
    wallclipSession.playerSerial(3301);
    wallclipSession.villageEntry(false);
    wallclipSession.currentStage(L016SecretRoomBarrierRegistry.DEFAULT_STAGE_ID);
    wallclipSession.combatSector(L016SecretRoomBarrierRegistry.DEFAULT_SECTOR_ID);
    wallclipSession.dungeonRunId("run-d67a-wc");
    wallclipSession.scenePosition(new float[] {150f, 0f, 0f});
    FairPlayReportBridge.clear(wallclipSession);

    try {
      Packet rawD67a =
          new Packet(
              L016LocationEventCodec.OP_LOCATION_CONDITION,
              L016LocationEventCodec.encodeRequest("EV_ANY_SECRET"));
      LocationConditionOutcome blocked =
          L016ExpansionModule.handleLocationCondition(
              null, wallclipSession, rawD67a, null, L016LenientEventCatalog.empty(), null, null);
      check(
          blocked.branch() == LocationRouteBranch.BLOCKED_BY_WALLCLIP_GATE && !blocked.allowed(),
          "未解锁密室坐标内的 0xD67A 必须被前置穿墙门禁拦截");
    } finally {
      L016MovementAndLocationGate.defaultGate().clearSession(wallclipSession);
      FairPlayReportBridge.clear(wallclipSession);
    }

    // 5b. 密室压力板事件：严格走服务端权威判定并记 FairPlay 风控，不走宽容回包覆盖
    Session plateSession = new Session("l016-d67a-plate", null, Stage.GAME);
    plateSession.account("acc_plate");
    plateSession.characterId(3302);
    plateSession.playerSerial(3302);
    plateSession.villageEntry(false);
    plateSession.currentStage(L016StageEasterEggCatalog.FIXTURE_STAGE_ID);
    plateSession.combatSector(L016StageEasterEggCatalog.FIXTURE_SECTOR_1);
    plateSession.dungeonRunId("run-d67a-plate");
    FairPlayReportBridge.clear(plateSession);

    try {
      Packet platePacket =
          new Packet(
              L016LocationEventCodec.OP_LOCATION_CONDITION,
              L016LocationEventCodec.encodeRequest(
                  L016StageEasterEggCatalog.FIXTURE_PLATE_EVENT_ID));
      List<Packet> plateReplies = new ArrayList<>();
      LocationConditionOutcome plateOutcome =
          L016ExpansionModule.handleLocationCondition(
              null,
              plateSession,
              platePacket,
              null,
              L016LenientEventCatalog.empty(),
              new L016LocationFairPlayGuard(),
              plateReplies::add);
      check(
          plateOutcome.branch() == LocationRouteBranch.SECRET_PLATE_HINT_REJECTED,
          "密室压力板 0xD67A 必须收敛到 SECRET_PLATE_HINT_REJECTED 分支");
      check(!plateOutcome.allowed(), "盲发压力板 0xD67A 必须被拒绝");
      check(plateReplies.isEmpty(), "盲发压力板 0xD67A 不得被宽容路径覆盖发包");
      check(
          FairPlayReportBridge.lastSignal(plateSession).kind() == Signal.Kind.PHASE,
          "盲发压力板 0xD67A 必须记录 PHASE 风控信号");
    } finally {
      FairPlayReportBridge.clear(plateSession);
    }

    // 5c. 合法宽容位置事件：单轨交由 L016LocationEventDispatcher 处理并回发 0x7BCD
    String stageId = "Stage_Lenient_01";
    String sectorId = "Sector_Lenient_01";
    String eventId = "EV_LENIENT_01";
    L016LocationEventSpec spec =
        new L016LocationEventSpec(
            eventId,
            "LocationCondition",
            List.of(new L016LocationEventSpec.ZoneRule(25.0, 25.0, 20.0, 20.0, 1)),
            0,
            List.of(),
            List.of());
    L016LenientEventCatalog lenientCatalog =
        L016LenientEventCatalog.of(
            Map.of(new L016LocationEventSpec.SectorKey(stageId, sectorId), List.of(spec)));

    Session lenientSession = new Session("l016-d67a-lenient", null, Stage.GAME);
    lenientSession.account("acc_lenient");
    lenientSession.characterId(3303);
    lenientSession.playerSerial(3303);
    lenientSession.villageEntry(false);
    lenientSession.currentStage(stageId);
    lenientSession.combatSector(sectorId);
    lenientSession.dungeonRunId("run-d67a-lenient");
    lenientSession.scenePosition(new float[] {25.0F, 0.0F, 25.0F});
    FairPlayReportBridge.clear(lenientSession);

    try {
      Packet lenientPacket =
          new Packet(
              L016LocationEventCodec.OP_LOCATION_CONDITION,
              L016LocationEventCodec.encodeRequest(eventId));
      List<Packet> replies = new ArrayList<>();
      LocationConditionOutcome lenientOutcome =
          L016ExpansionModule.handleLocationCondition(
              null,
              lenientSession,
              lenientPacket,
              null,
              lenientCatalog,
              new L016LocationFairPlayGuard(),
              replies::add);
      check(
          lenientOutcome.branch() == LocationRouteBranch.LENIENT_LOCATION_EVENT,
          "合法宽容位置事件必须走 LENIENT_LOCATION_EVENT 单轨分支");
      check(lenientOutcome.allowed(), "合法位置事件在区域内应触发成功");
      check(replies.size() == 1, "合法位置事件应下发单次 0x7BCD 回包");
      check(
          replies.get(0).opcode() == L016LocationEventCodec.OP_LOCATION_CONDITION_RESULT,
          "回包 opcode 必须为 0x7BCD");
      var decoded = L016LocationEventCodec.decodeResult(replies.get(0).body());
      check(
          decoded != null
              && decoded.resultCode() == L016LocationEventCodec.RESULT_OK
              && eventId.equals(decoded.eventId()),
          "0x7BCD 回包必须携带 Result=0 与匹配 EventId");
    } finally {
      FairPlayReportBridge.clear(lenientSession);
    }
  }

  /** 6. 验证引擎与穿墙注册表碰撞体半尺寸已收敛为单一真相源（消除 60-114 倍割裂）。 */
  private static void testUnifiedCollisionHullScale() {
    L016SecretRoomEngine engine = L016SecretRoomEngine.createOffline();
    check(
        L016SecretRoomBarrierRegistry.HULL.equals(L016SecretRoomEngine.DEFAULT_PLAYER_HALF_EXTENT),
        "L016SecretRoomBarrierRegistry.HULL 必须与 L016SecretRoomEngine.DEFAULT_PLAYER_HALF_EXTENT 一致");
    check(
        engine.playerHalfExtent().equals(L016SecretRoomBarrierRegistry.HULL),
        "默认引擎实例碰撞半尺寸必须与注册表 HULL 完全一致");
    check(
        L016StageEasterEggCatalog.PLAYER_HALF_EXTENT_SCALE.equals(
            L016SecretRoomEngine.DEFAULT_PLAYER_HALF_EXTENT),
        "规则表声明的碰撞尺度必须与引擎默认半尺寸一致");
  }

  /** 7. 验证 5 个平行原型入口已显式标注 @Deprecated(forRemoval = true)。 */
  @SuppressWarnings("removal")
  private static void testDeprecatedParallelPrototypesMarkedForRemoval() {
    Class<?>[] retired = {
      L016SecretRoomRouter.class,
      L016PartyRoomBroadcaster.class,
      L016SecretRoomCoordinator.class,
      L016SharedRoomState.class,
      L016ChestLedgerStore.class
    };
    for (Class<?> clazz : retired) {
      Deprecated ann = clazz.getAnnotation(Deprecated.class);
      check(ann != null && ann.forRemoval(), clazz.getSimpleName() + " 必须标注 @Deprecated(forRemoval = true)");
    }
  }
}
