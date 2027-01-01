// 【模块职责】全量表驱动验证城镇/副本场景互斥总闸门与三支线路由器纵深防御。
// 【上游入口与下游输出】独立临时 SQLite + EmbeddedChannel + 真实 GameHandler / P4FeatureRouter / Phase9GameplayRouter / P12WaveRouter。
// 【线程模型与不变量】单 JVM 隔离夹具，遍历全部 TOWN_ONLY 与 DUNGEON_ONLY 操作码并核对 0xD20F/37951 合法放行。
// 【安全修改指南（供人类与轻量 AI 阅读）】调整 ScenePolicy 或新增路由后须同步回归本测试与 ZenithDispatchRegression。
package org.jfzr.handler;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import io.netty.buffer.ByteBuf;
import io.netty.channel.embedded.EmbeddedChannel;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.jfzr.config.ServerConfig;
import org.jfzr.data.Database;
import org.jfzr.data.dao.AccountDao;
import org.jfzr.data.dao.CharacterDao;
import org.jfzr.feature.P12WaveRouter;
import org.jfzr.feature.P4FeatureRouter;
import org.jfzr.feature.Phase8GameplayRouter;
import org.jfzr.feature.Phase9GameplayRouter;
import org.jfzr.game.GameContext;
import org.jfzr.gateway.UnifiedOpcodeDispatcher;
import org.jfzr.gateway.UnifiedOpcodeDispatcher.Preparation;
import org.jfzr.gateway.UnifiedOpcodeDispatcher.Target;
import org.jfzr.handler.OpcodeCatalog.ScenePolicy;
import org.jfzr.protocol.ClientUplinkTable;
import org.jfzr.protocol.FrameCodec;
import org.jfzr.protocol.OpcodeHash;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;
import org.slf4j.LoggerFactory;

public final class SceneExclusionDispatchRegression {
  private static final int SPACE = 65536;

  private SceneExclusionDispatchRegression() {}

  public static void main(String[] args) throws Exception {
    Path work =
        args.length > 0
            ? Path.of(args[0]).toAbsolutePath().normalize()
            : Files.createTempDirectory("scene-exclusion-");
    Files.createDirectories(work);
    Path dbPath = work.resolve("fixture.sqlite");
    Files.deleteIfExists(dbPath);
    Path resourceRoot = prepareMinimalResources(work);
    System.setProperty("jfzr.db.path", dbPath.toString());
    System.setProperty("jfzr.resource.root", resourceRoot.toString());
    System.setProperty("jfzr.resourceRoot", resourceRoot.toString());
    System.setProperty("jfzr.frame.mode", "framed");
    System.setProperty("singleplayer.rebalance.enabled", "true");
    ServerConfig config = ServerConfig.load();
    try (GameContext ctx = openContext(config)) {
      CharacterDao.Character actor = seedActor(ctx.database());
      GameHandler handler = new GameHandler(ctx);
      var routes = GameHandler.buildRoutes();
      List<Integer> townOnlyOps = new ArrayList<>();
      List<Integer> dungeonOnlyOps = new ArrayList<>();
      collectPolicies(routes, townOnlyOps, dungeonOnlyOps);
      verifyEdgeCasePolicies(routes);
      verifyAllWrongSceneBlockedAtMainGate(ctx, handler, actor, townOnlyOps, dungeonOnlyOps);
      verifyCrossSceneTransitionsAllowed(ctx, handler, actor);
      verifyRateLimitedSceneWarningLog(ctx, actor);
      verifyBranchRoutersDefenseInDepth(ctx, actor);
      verifyP12DirectOwnedOverlapAndUplinkTable(routes);
      verifyDirectEntrySessionGuards(ctx, actor);
      System.out.printf(
          "SCENE_EXCLUSION_DISPATCH PASS townOnly=%d dungeonOnly=%d total=%d%n",
          townOnlyOps.size(), dungeonOnlyOps.size(), townOnlyOps.size() + dungeonOnlyOps.size());
    } finally {
      P12WaveRouter.shutdownAllBatchEngines();
    }
  }

  private static void collectPolicies(
      UnifiedOpcodeDispatcher<GameHandler> routes,
      List<Integer> townOnlyOps,
      List<Integer> dungeonOnlyOps) {
    for (int op = 0; op < SPACE; op++) {
      var target = routes.resolve(op, true, true);
      if (target == null
          || target.preparation() == Preparation.ISOLATED
          || target.preparation() == Preparation.UNREGISTERED) {
        continue;
      }
      ScenePolicy policy = OpcodeCatalog.scenePolicyFor(op, target.name());
      if (policy == ScenePolicy.TOWN_ONLY) {
        townOnlyOps.add(op);
      } else if (policy == ScenePolicy.DUNGEON_ONLY) {
        dungeonOnlyOps.add(op);
      }
    }
    require(townOnlyOps.size() >= 150, "expected >= 150 TOWN_ONLY opcodes, got " + townOnlyOps.size());
    require(
        dungeonOnlyOps.size() >= 80,
        "expected >= 80 DUNGEON_ONLY opcodes, got " + dungeonOnlyOps.size());
  }

  private static void verifyEdgeCasePolicies(UnifiedOpcodeDispatcher<GameHandler> routes) {
    assertPolicy(routes, OpcodeCatalog.OP_STAGE_ENTER_MID, ScenePolicy.ANY, "0xD20F restart");
    assertPolicy(routes, OpcodeCatalog.OP_RETURN_VILLAGE, ScenePolicy.ANY, "37951 return village");
    assertPolicy(routes, OpcodeCatalog.OP_TOWN_SERVICE, ScenePolicy.ANY, "0xC660 dungeon service NPC");
    assertPolicy(routes, OpcodeCatalog.OP_CHARACTER_CONSUMABLE, ScenePolicy.ANY, "0xBBC1 consumable");
    assertPolicy(routes, OpcodeCatalog.OP_INVENTORY_MOVE, ScenePolicy.ANY, "0x0C66 inventory move");
    assertPolicy(routes, OpcodeCatalog.OP_STAGE_WARP, ScenePolicy.ANY, "0x65D5 town stage warp");
    assertPolicy(routes, 0x66DC, ScenePolicy.ANY, "0x66DC aoi movement");
    assertPolicy(routes, 0xC50F, ScenePolicy.ANY, "0xC50F Phase9 Petition");
    assertPolicy(routes, 0x0F06, ScenePolicy.ANY, "0x0F06 P12 Wave2 InventorySystem");
    assertPolicy(routes, 0x4DF6, ScenePolicy.DUNGEON_ONLY, "0x4DF6 awakening");
    assertPolicy(routes, 0x1089, ScenePolicy.TOWN_ONLY, "0x1089 vehicle");
    assertPolicy(routes, 0x2D1E, ScenePolicy.TOWN_ONLY, "0x2D1E imprinting equip");
    assertPolicy(routes, 0x5A69, ScenePolicy.TOWN_ONLY, "0x5A69 Phase9 fishing");
    assertPolicy(routes, 0x3356, ScenePolicy.TOWN_ONLY, "0x3356 Phase9 market");
    assertPolicy(routes, 0x4214, ScenePolicy.DUNGEON_ONLY, "0x4214 P12 Wave1 RollDice");
    assertPolicy(routes, 0x244C, ScenePolicy.TOWN_ONLY, "0x244C P12 Wave2 LuckyNumbers");
  }

  private static void assertPolicy(
      UnifiedOpcodeDispatcher<GameHandler> routes,
      int op,
      ScenePolicy expected,
      String label) {
    var target = routes.resolve(op, true, true);
    require(target != null, "missing route for " + label);
    ScenePolicy actual = OpcodeCatalog.scenePolicyFor(op, target.name());
    require(
        actual == expected,
        label + " expected " + expected + " but got " + actual + " (route=" + target.name() + ")");
  }

  private static void verifyAllWrongSceneBlockedAtMainGate(
      GameContext ctx,
      GameHandler handler,
      CharacterDao.Character actor,
      List<Integer> townOnlyOps,
      List<Integer> dungeonOnlyOps) {
    EmbeddedChannel channel = new EmbeddedChannel();
    try {
      Session session = createSession(ctx, channel, actor, false);
      AtomicInteger spyCalls = new AtomicInteger();
      var spyTarget =
          new Target<GameHandler>(
              "combat.cast", Preparation.SESSION, (h, s, p) -> spyCalls.incrementAndGet());
      for (int op : townOnlyOps) {
        long before = handler.sceneBlockedHits();
        handler.onPacket(session, new Packet(op, new byte[0]));
        require(
            handler.sceneBlockedHits() == before + 1L,
            "TOWN_ONLY op=0x" + Integer.toHexString(op).toUpperCase() + " must be blocked in dungeon");
        require(
            drain(channel).isEmpty(),
            "TOWN_ONLY op=0x" + Integer.toHexString(op).toUpperCase() + " must emit 0 frames");
      }

      session.villageEntry(true);
      for (int op : dungeonOnlyOps) {
        long before = handler.sceneBlockedHits();
        handler.onPacket(session, new Packet(op, new byte[0]));
        require(
            handler.sceneBlockedHits() == before + 1L,
            "DUNGEON_ONLY op=0x" + Integer.toHexString(op).toUpperCase() + " must be blocked in town");
        require(
            drain(channel).isEmpty(),
            "DUNGEON_ONLY op=0x" + Integer.toHexString(op).toUpperCase() + " must emit 0 frames");
      }

      handler.dispatchTarget(
          session, new Packet(OpcodeCatalog.OP_USE_SKILL, new byte[0]), spyTarget, true);
      require(spyCalls.get() == 0, "blocked wrong-scene packet must never invoke route action");
    } finally {
      channel.finishAndReleaseAll();
    }
  }

  private static void verifyCrossSceneTransitionsAllowed(
      GameContext ctx, GameHandler handler, CharacterDao.Character actor) {
    EmbeddedChannel channel = new EmbeddedChannel();
    try {
      Session session = createSession(ctx, channel, actor, true);
      assertAllowedInAllScenesAndLoading(handler, session, OpcodeCatalog.OP_STAGE_ENTER_MID, "stage.restart");
      assertAllowedInAllScenesAndLoading(handler, session, OpcodeCatalog.OP_RETURN_VILLAGE, "stage.return");
    } finally {
      channel.finishAndReleaseAll();
    }
  }

  private static void assertAllowedInAllScenesAndLoading(
      GameHandler handler, Session session, int opcode, String routeName) {
    AtomicInteger calls = new AtomicInteger();
    var target =
        new Target<GameHandler>(
            routeName, Preparation.IMMEDIATE, (h, s, p) -> calls.incrementAndGet(), true, true);
    long sceneBefore = handler.sceneBlockedHits();
    long loadBefore = handler.loadingGateBlockedHits();

    session.villageEntry(true);
    handler.dispatchTarget(session, new Packet(opcode, new byte[0]), target, true);
    session.villageEntry(false);
    handler.dispatchTarget(session, new Packet(opcode, new byte[0]), target, true);

    require(session.gate().open("scene_test_transition"), "loading gate must open");
    session.villageEntry(true);
    handler.dispatchTarget(session, new Packet(opcode, new byte[0]), target, true);
    session.villageEntry(false);
    handler.dispatchTarget(session, new Packet(opcode, new byte[0]), target, true);
    session.gate().close(session, null, "scene_test_done");

    require(calls.get() == 4, "cross-scene opcode 0x" + Integer.toHexString(opcode) + " must pass all 4 states");
    require(handler.sceneBlockedHits() == sceneBefore, "cross-scene opcode must not increment sceneBlockedHits");
    require(
        handler.loadingGateBlockedHits() == loadBefore,
        "cross-scene opcode must not increment loadingGateBlockedHits");
  }

  private static void verifyRateLimitedSceneWarningLog(
      GameContext ctx, CharacterDao.Character actor) {
    EmbeddedChannel channel = new EmbeddedChannel();
    Logger logger = (Logger) LoggerFactory.getLogger(GameHandler.class);
    var appender = new ListAppender<ILoggingEvent>();
    appender.start();
    logger.addAppender(appender);
    try {
      GameHandler freshHandler = new GameHandler(ctx);
      Session session = createSession(ctx, channel, actor, true);
      long before = freshHandler.sceneBlockedHits();
      for (int i = 0; i < 5; i++) {
        freshHandler.onPacket(session, new Packet(0x4DF6, new byte[0]));
      }
      require(freshHandler.sceneBlockedHits() == before + 5L, "all 5 wrong-scene 0x4DF6 packets must be counted");
      long warnCount =
          appender.list.stream()
              .map(ILoggingEvent::getFormattedMessage)
              .filter(
                  m ->
                      m.contains("[Game] blocked wrong-scene packet")
                          && m.contains("op=0x4DF6")
                          && m.contains("policy=DUNGEON_ONLY"))
              .count();
      require(warnCount == 1L, "expected 1 rate-limited wrong-scene warning, got " + warnCount);
    } finally {
      logger.detachAppender(appender);
      appender.stop();
      channel.finishAndReleaseAll();
    }
  }

  private static void verifyBranchRoutersDefenseInDepth(
      GameContext ctx, CharacterDao.Character actor) {
    EmbeddedChannel channel = new EmbeddedChannel();
    try {
      Session session = createSession(ctx, channel, actor, true);
      Phase8GameplayRouter.setServerAwakeningGauge(
          session.characterId(), Phase8GameplayRouter.SERVER_MAX_AWAKENING_GAUGE);

      // Phase8 direct bypass: 0x4DF6 blocked in town
      require(P4FeatureRouter.handle(ctx, session, new Packet(0x4DF6, new byte[0])), "Phase8 0x4DF6 handled");
      require(drain(channel).isEmpty(), "Phase8 0x4DF6 in town must emit 0 frames");
      require(
          Phase8GameplayRouter.serverAwakeningGauge(session.characterId())
              == Phase8GameplayRouter.SERVER_MAX_AWAKENING_GAUGE,
          "Phase8 0x4DF6 in town must not consume awakening gauge");

      // Phase8 direct bypass: 0x1089 and imprinting blocked in dungeon
      session.villageEntry(false);
      for (int op : new int[] {0x1089, 0x2D1E, 0xD823, 0xDE4F, 0x1C9A}) {
        require(P4FeatureRouter.handle(ctx, session, new Packet(op, new byte[0])), "Phase8 town op handled");
        require(drain(channel).isEmpty(), "Phase8 town op=0x" + Integer.toHexString(op) + " in dungeon must emit 0 frames");
      }

      // Phase9 direct bypass: town systems blocked in dungeon
      for (int op : new int[] {0x5A69, 0x3356, 0x848B, 0x12A6, 0x1259}) {
        require(Phase9GameplayRouter.handle(ctx, session, new Packet(op, new byte[0])), "Phase9 town op handled");
        require(drain(channel).isEmpty(), "Phase9 town op=0x" + Integer.toHexString(op) + " in dungeon must emit 0 frames");
      }

      // P12 direct bypass: Wave 1 blocked in town, Wave 2 town systems blocked in dungeon
      session.villageEntry(true);
      assertP12DirectRejected(ctx, channel, session, 0x4214); // Wave 1 ActionSystem RollDice
      assertP12DirectRejected(ctx, channel, session, 0x834B); // Wave 1 ActionSystem ResetCoolDown (one-way)
      session.villageEntry(false);
      assertP12DirectRejected(ctx, channel, session, 0x244C); // Wave 2 LuckyNumbersSystem Draw
      assertP12DirectRejected(ctx, channel, session, 0xFA1F); // Wave 2 ShopSystem SellItems (one-way)
    } finally {
      channel.finishAndReleaseAll();
    }
  }

  private static void verifyP12DirectOwnedOverlapAndUplinkTable(
      UnifiedOpcodeDispatcher<GameHandler> routes) {
    int overlapCount = 0;
    for (int op = 0; op < SPACE; op++) {
      if (!P12BinaryWireCodec.supportsC2s(op) || P12WaveRouter.isRedlineOpcode(op)) {
        continue;
      }
      boolean isDirect =
          isDirectTarget(routes.resolve(op, false, false))
              || isDirectTarget(routes.resolve(op, false, true))
              || isDirectTarget(routes.resolve(op, true, false))
              || isDirectTarget(routes.resolve(op, true, true));
      if (isDirect) {
        require(
            P12WaveRouter.isDirectOwnedOverlap(op),
            "un-yielded UPLINKS/P12 overlap opcode=0x" + Integer.toHexString(op).toUpperCase());
        overlapCount++;
      }
    }
    require(overlapCount == 24, "expected 24 UPLINKS/P12 overlap opcodes, got " + overlapCount);
    for (int op : new int[] {0x2F1A, 0x7B9C, 0x9F50, 0xD73C}) {
      require(
          P12WaveRouter.isDirectOwnedOverlap(op),
          "expected DIRECT_OWNED_OVERLAP to include 0x" + Integer.toHexString(op).toUpperCase());
    }
    for (int op : new int[] {25998, 26100, 28089}) {
      require(
          ClientUplinkTable.disposition(op) == ClientUplinkTable.REPLY,
          "ClientUplinkTable op=" + op + " must be REPLY(1)");
    }
    for (var entry : ClientUplinkTable.all().entrySet()) {
      int op = entry.getKey();
      int disposition = (Integer) entry.getValue()[0];
      var target = routes.resolve(op, true, true);
      boolean routed =
          target.preparation() != Preparation.UNREGISTERED
              && target.preparation() != Preparation.ISOLATED;
      int expected = routed ? ClientUplinkTable.REPLY : ClientUplinkTable.RECORD;
      require(
          disposition == expected,
          "ClientUplinkTable mismatch op=0x"
              + Integer.toHexString(op).toUpperCase()
              + " route="
              + target.name()
              + " got="
              + disposition
              + " expected="
              + expected);
    }
  }

  private static boolean isDirectTarget(Target<GameHandler> target) {
    return target != null
        && target.preparation() != Preparation.ISOLATED
        && target.preparation() != Preparation.UNREGISTERED
        && !"binary".equals(target.name())
        && !"unregistered".equals(target.name());
  }

  private static void verifyDirectEntrySessionGuards(
      GameContext ctx, CharacterDao.Character actor) {
    verifyP12DirectDispatchGuards(ctx, actor);
    verifyPhase8DeadlySkillModeGuards(ctx, actor);
    verifyPhase9OnSessionActivatedGuards(ctx, actor);
  }

  private static void verifyP12DirectDispatchGuards(
      GameContext ctx, CharacterDao.Character actor) {
    EmbeddedChannel activeCh = new EmbeddedChannel();
    EmbeddedChannel revokedCh = new EmbeddedChannel();
    EmbeddedChannel loadingCh = new EmbeddedChannel();
    try {
      Session active = createSession(ctx, activeCh, actor, true);
      List<Packet> replies = new ArrayList<>();
      for (int op : new int[] {0x2F1A, 0x7B9C, 0x9F50, 0xD73C}) {
        replies.clear();
        require(
            !P12WaveRouter.dispatch(ctx.database(), active, new Packet(op, new byte[0]), replies::add),
            "DIRECT_OWNED_OVERLAP op=0x" + Integer.toHexString(op) + " must return false");
        require(replies.isEmpty(), "DIRECT_OWNED_OVERLAP op must emit 0 replies");
      }
      replies.clear();
      require(
          P12WaveRouter.dispatch(ctx.database(), active, new Packet(0x244C, new byte[0]), replies::add),
          "active non-loading session must still dispatch regular P12 binary op 0x244C");

      Session revoked = new Session("p12-direct-revoked", revokedCh, Stage.GAME);
      revoked.account("scene_excl_fixture");
      revoked.selectCharacter(actor);
      revoked.villageEntry(true);
      revoked.revoke();
      for (int op : new int[] {0x2F1A, 0x244C}) {
        replies.clear();
        require(
            !P12WaveRouter.dispatch(ctx.database(), revoked, new Packet(op, new byte[0]), replies::add),
            "revokedSession P12WaveRouter.dispatch op=0x" + Integer.toHexString(op) + " must return false");
        require(replies.isEmpty(), "revokedSession P12WaveRouter.dispatch must emit 0 replies");
      }

      Session loading = new Session("p12-direct-loading", loadingCh, Stage.GAME);
      loading.account("scene_excl_fixture");
      loading.selectCharacter(actor);
      loading.villageEntry(true);
      require(loading.gate().open("p12_direct_loading_test"), "loading gate must open");
      for (int op : new int[] {0x2F1A, 0x244C}) {
        replies.clear();
        require(
            !P12WaveRouter.dispatch(ctx.database(), loading, new Packet(op, new byte[0]), replies::add),
            "loadingSession P12WaveRouter.dispatch op=0x" + Integer.toHexString(op) + " must return false");
        require(replies.isEmpty(), "loadingSession P12WaveRouter.dispatch must emit 0 replies");
      }
    } finally {
      activeCh.finishAndReleaseAll();
      revokedCh.finishAndReleaseAll();
      loadingCh.finishAndReleaseAll();
    }
  }

  private static void verifyPhase8DeadlySkillModeGuards(
      GameContext ctx, CharacterDao.Character actor) {
    EmbeddedChannel ownerCh = new EmbeddedChannel();
    EmbeddedChannel revokedCh = new EmbeddedChannel();
    EmbeddedChannel loadingCh = new EmbeddedChannel();
    EmbeddedChannel nonOwnerCh = new EmbeddedChannel();
    EmbeddedChannel noCharCh = new EmbeddedChannel();
    try {
      Session owner = createSession(ctx, ownerCh, actor, false);
      int charId = owner.characterId();
      Phase8GameplayRouter.setServerAwakeningGauge(
          charId, Phase8GameplayRouter.SERVER_MAX_AWAKENING_GAUGE);
      Packet deadlyPacket = buildDeadlySkillModePacket(1001, true);

      Session revoked = new Session("p8-deadly-revoked", revokedCh, Stage.GAME);
      revoked.account("scene_excl_fixture");
      revoked.selectCharacter(actor);
      revoked.revoke();
      Phase8GameplayRouter.handleDeadlySkillMode(ctx, revoked, deadlyPacket, 1000L);
      require(drain(revokedCh).isEmpty(), "revoked handleDeadlySkillMode must emit 0 frames");

      Session nonOwner = new Session("p8-deadly-non-owner", nonOwnerCh, Stage.GAME);
      nonOwner.account("scene_excl_fixture");
      nonOwner.selectCharacter(actor);
      Phase8GameplayRouter.handleDeadlySkillMode(ctx, nonOwner, deadlyPacket, 1000L);
      require(drain(nonOwnerCh).isEmpty(), "non-owner handleDeadlySkillMode must emit 0 frames");

      Session noChar = createSession(ctx, noCharCh, actor, false);
      noChar.characterId(0);
      Phase8GameplayRouter.handleDeadlySkillMode(ctx, noChar, deadlyPacket, 1000L);
      require(drain(noCharCh).isEmpty(), "characterId<=0 handleDeadlySkillMode must emit 0 frames");

      Session loading = createSession(ctx, loadingCh, actor, false);
      require(loading.gate().open("p8_loading_test"), "loading gate must open");
      Phase8GameplayRouter.handleDeadlySkillMode(ctx, loading, deadlyPacket, 1000L);
      require(drain(loadingCh).isEmpty(), "loading handleDeadlySkillMode must emit 0 frames");
      loading.gate().close(loading, null, "p8_loading_done");

      require(
          Phase8GameplayRouter.serverAwakeningGauge(charId)
              == Phase8GameplayRouter.SERVER_MAX_AWAKENING_GAUGE,
          "guarded handleDeadlySkillMode must not consume awakening gauge");
      require(drain(ownerCh).isEmpty(), "guarded handleDeadlySkillMode must not broadcast to owner");
      require(owner.characterId() == charId, "owner session remains intact");
    } finally {
      ownerCh.finishAndReleaseAll();
      revokedCh.finishAndReleaseAll();
      loadingCh.finishAndReleaseAll();
      nonOwnerCh.finishAndReleaseAll();
      noCharCh.finishAndReleaseAll();
    }
  }

  private static void verifyPhase9OnSessionActivatedGuards(
      GameContext ctx, CharacterDao.Character actor) {
    EmbeddedChannel ownerCh = new EmbeddedChannel();
    EmbeddedChannel revokedCh = new EmbeddedChannel();
    EmbeddedChannel nonOwnerCh = new EmbeddedChannel();
    try {
      Session owner = createSession(ctx, ownerCh, actor, true);
      Session revoked = new Session("p9-act-revoked", revokedCh, Stage.GAME);
      revoked.account("scene_excl_fixture");
      revoked.selectCharacter(actor);
      revoked.revoke();
      Phase9GameplayRouter.onSessionActivated(ctx, revoked);
      require(
          Phase9GameplayRouter.sessionActiveSummary(revoked, actor.id()) == null,
          "revoked onSessionActivated must not settle session");
      require(drain(revokedCh).isEmpty(), "revoked onSessionActivated must emit 0 frames");

      Session nonOwner = new Session("p9-act-non-owner", nonOwnerCh, Stage.GAME);
      nonOwner.account("scene_excl_fixture");
      nonOwner.selectCharacter(actor);
      Phase9GameplayRouter.onSessionActivated(ctx, nonOwner);
      require(
          Phase9GameplayRouter.sessionActiveSummary(nonOwner, actor.id()) == null,
          "non-owner onSessionActivated must not settle session");
      require(drain(nonOwnerCh).isEmpty(), "non-owner onSessionActivated must emit 0 frames");

      // Compatibility: active owner session during initial LoadingGate must still be allowed to settle.
      require(owner.gate().open("p9_char_select_loading"), "loading gate must open");
      Phase9GameplayRouter.onSessionActivated(ctx, owner);
      require(
          Phase9GameplayRouter.sessionActiveSummary(owner, actor.id()) != null,
          "active owner onSessionActivated during initial LoadingGate must not be blocked");
      owner.gate().close(owner, null, "p9_char_select_done");
    } finally {
      ownerCh.finishAndReleaseAll();
      revokedCh.finishAndReleaseAll();
      nonOwnerCh.finishAndReleaseAll();
    }
  }

  private static Packet buildDeadlySkillModePacket(int serial, boolean activated) {
    ByteBuffer buf = ByteBuffer.allocate(25).order(ByteOrder.LITTLE_ENDIAN);
    buf.putInt(serial);
    buf.put((byte) (activated ? 1 : 0));
    buf.putShort((short) OpcodeHash.hash16("GaugeData"));
    buf.putShort((short) OpcodeHash.hash16("Apple::GaugeData"));
    buf.putInt(1000);
    buf.putInt(0);
    buf.putInt(1000);
    buf.putInt(1000);
    return new Packet(0x4DF6, buf.array());
  }

  private static void assertP12DirectRejected(
      GameContext ctx, EmbeddedChannel channel, Session session, int op) {
    drain(channel);
    require(P12WaveRouter.tryHandle(ctx, session, new Packet(op, new byte[0])), "P12 op handled");
    List<Packet> replies = drain(channel);
    var route = P12BinaryWireCodec.route(op);
    boolean hasResult =
        route.emitsReply()
            && route.fields().stream().anyMatch(field -> "Result".equals(field.name()));
    if (hasResult) {
      require(replies.size() == 1, "P12 rejected reply expected 1 frame for 0x" + Integer.toHexString(op));
      Map<String, Object> decoded = P12BinaryWireCodec.decodeReply(route, replies.getFirst().body());
      require(((Number) decoded.get("Result")).intValue() == 1, "P12 rejected reply must set Result=1");
    } else {
      require(replies.isEmpty(), "P12 rejected non-result op must emit 0 frames for 0x" + Integer.toHexString(op));
    }
  }

  private static Path prepareMinimalResources(Path work) throws Exception {
    Path resourceRoot = work.resolve("resource");
    Path formula = resourceRoot.resolve("Common/Script/Formula/ScoreFomula.lua");
    Files.createDirectories(formula.getParent());
    Files.writeString(
        formula,
        "function CalculateScore(avgChainkill, avgMultikill)\n"
            + "  return avgChainkill * 1.0 + avgMultikill * 1.0\n"
            + "end\n",
        StandardCharsets.ISO_8859_1);
    return resourceRoot;
  }

  private static GameContext openContext(ServerConfig config) throws Exception {
    require(config.soloBalance().enabled(), "solo balance must be enabled");
    Database db = new Database(config.databasePath(), config.soloBalance());
    try {
      db.applySchema();
      var ctor = GameContext.class.getDeclaredConstructor(ServerConfig.class, Database.class);
      ctor.setAccessible(true);
      return ctor.newInstance(config, db);
    } catch (Exception failure) {
      db.close();
      throw failure;
    }
  }

  private static CharacterDao.Character seedActor(Database db) {
    var account = new AccountDao(db).findOrCreate("scene_excl_fixture", "");
    var actor = new CharacterDao(db).create(account.id(), 0, "SceneExclHero", 1);
    require(actor != null && actor.id() > 0, "failed to create fixture character");
    return actor;
  }

  private static Session createSession(
      GameContext ctx,
      EmbeddedChannel channel,
      CharacterDao.Character actor,
      boolean villageEntry) {
    Session session = new Session("scene-excl-session", channel, Stage.GAME);
    session.account("scene_excl_fixture");
    session.selectCharacter(actor);
    session.villageEntry(villageEntry);
    session.combatPlayerHp(100.0);
    ctx.sessions().add(session);
    ctx.sessions().claimAccountOwnership(session);
    return session;
  }

  private static List<Packet> drain(EmbeddedChannel channel) {
    var result = new ArrayList<Packet>();
    channel.runPendingTasks();
    for (ByteBuf data = channel.readOutbound(); data != null; data = channel.readOutbound()) {
      try {
        int length = data.readUnsignedShortLE();
        require(data.readUnsignedShortLE() == FrameCodec.HASH_NETSTREAM, "native frame signature");
        int opcode = data.readUnsignedShortLE();
        require(length == data.readableBytes() + FrameCodec.HEADER_LEN, "native frame length");
        byte[] body = new byte[data.readableBytes()];
        data.readBytes(body);
        result.add(new Packet(opcode, body));
      } finally {
        data.release();
      }
    }
    return result;
  }

  private static void require(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError(message);
    }
  }
}
