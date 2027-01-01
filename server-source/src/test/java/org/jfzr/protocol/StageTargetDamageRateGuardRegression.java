// 【模块职责】验证 StageTargetDamage 按房间隔离的第二层已校验实体权威频控防线。
// 【上游入口与下游输出】经 CombatActionRouter.filterProjectileHitRate 与 CombatHandler.onHitReport 复现驱逐对抗与正常结算。
// 【线程模型与不变量】使用确定性测试时钟与隔离 EmbeddedChannel/StageCombatState，零 Thread.sleep 抖动。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更 StageTargetDamage 频控语义后必须全量通过本回归全部 5 组用例。
package org.jfzr.protocol;

import io.netty.channel.embedded.EmbeddedChannel;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;
import org.jfzr.combat.DamageFormulaEngine;
import org.jfzr.combat.FormulaTables;
import org.jfzr.combat.HitFeedbackValidator;
import org.jfzr.combat.NpcCombatStatsResolver;
import org.jfzr.combat.SkillCast;
import org.jfzr.combat.ToughnessEngine;
import org.jfzr.handler.CombatActionRouter;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

public final class StageTargetDamageRateGuardRegression {
  private static final int PLAYER_SERIAL = 7001;
  private static final int BOSS_SERIAL = 900101;
  private static final int MONSTER_B_SERIAL = 900102;
  private static final int CHAR_ID = 1001;
  private static final int OP_SIMPLE_ACTOR_POS = 43186;
  private static final double BOSS_MAX_HP = 100_000.0;
  private static final double PLAYER_MAX_HP = 5_000.0;
  private static final long ONE_MS = 1_000_000L;
  private static final long MIN_INTERVAL = HitFeedbackValidator.BASIC_MIN_INTERVAL_NANOS;
  private static final long DAMAGE_MIN_INTERVAL = StageTargetDamage.MIN_INTERVAL_NANOS;

  public static void main(String[] args) throws Exception {
    Path resourceRoot = prepareFormulaRoot(args.length > 0 ? Path.of(args[0]) : null);
    try {
      FormulaTables tables = FormulaTables.load(resourceRoot);
      verifyFifoEvictionBlocked(tables);
      verifyNormalIntervalAllowed(tables);
      verifyMultiTargetAndBidirectionalIsolation(tables);
      verifyMultiRoomIsolation();
      verifyPreconditionsAndCapacityProtection();
      verifyMultiHitSkill50msAllowedWithToughness();
      verifyBasicAttack10msFloodBlockedConsistently();
      System.out.println(
          "STAGE_TARGET_DAMAGE_RATE_GUARD_REGRESSION passed=true cases=7 fifo_eviction_blocked=true");
    } finally {
      StageTargetDamage.resetNanoClockForTest();
      deleteRecursively(resourceRoot);
    }
  }

  private static void verifyFifoEvictionBlocked(FormulaTables tables) {
    AtomicLong clock = new AtomicLong(10_000_000_000L);
    StageTargetDamage.setNanoClockForTest(clock::get);
    EmbeddedChannel channel = new EmbeddedChannel();
    try {
      Session session = createCombatSession(channel, "fifo-eviction-attacker", tables);
      StageCombatState room = session.stageRoom().combat();
      registerHostile(session, room, BOSS_SERIAL, "BossFixture", BOSS_MAX_HP);
      List<Integer> sentOpcodes = new ArrayList<>();

      byte[] realHit = buildHitPacket(new int[][] {{BOSS_SERIAL, PLAYER_SERIAL}});
      int firstApplied = dispatchThroughRouterAndHandler(session, realHit, clock.get(), sentOpcodes);
      double hpAfterFirst = room.roster.monsterHp(BOSS_SERIAL);
      double exAfterFirst = room.casts.exGauge(CHAR_ID);
      require(firstApplied == 1, "case1: initial real hit at t0 must apply");
      require(hpAfterFirst < BOSS_MAX_HP, "case1: boss HP must decrease on first hit");
      require(exAfterFirst > 0.0, "case1: EX gauge must increase on first hit");
      require(sentOpcodes.contains(59254), "case1: 0xE776 must be emitted on first hit");

      sentOpcodes.clear();
      clock.addAndGet(ONE_MS);
      int blockedAt1ms = dispatchThroughRouterAndHandler(session, realHit, clock.get(), sentOpcodes);
      require(blockedAt1ms == 0, "case1: hit at t0+1ms must be blocked");

      clock.addAndGet(ONE_MS);
      injectFakeSerialFlood(session, clock.get(), sentOpcodes);
      require(
          StageTargetDamage.trackedPairCountForTest(room) == 1,
          "case1: fake serials must never enter StageTargetDamage guard");

      sentOpcodes.clear();
      int afterFloodAt2ms = dispatchThroughRouterAndHandler(session, realHit, clock.get(), sentOpcodes);
      require(afterFloodAt2ms == 0, "case1: hit at t0+2ms after 8192 fake eviction must be blocked");
      require(room.roster.monsterHp(BOSS_SERIAL) == hpAfterFirst, "case1: boss HP must not drop");
      require(room.casts.exGauge(CHAR_ID) == exAfterFirst, "case1: EX gauge must not increase");
      require(sentOpcodes.isEmpty(), "case1: no 0xE776/52325 emitted on blocked hit");
    } finally {
      StageTargetDamage.resetNanoClockForTest();
      channel.finishAndReleaseAll();
    }
  }

  private static void verifyNormalIntervalAllowed(FormulaTables tables) {
    AtomicLong clock = new AtomicLong(15_000_000_000L);
    StageTargetDamage.setNanoClockForTest(clock::get);
    EmbeddedChannel channel = new EmbeddedChannel();
    try {
      Session session = createCombatSession(channel, "normal-interval-player", tables);
      StageCombatState room = session.stageRoom().combat();
      registerHostile(session, room, BOSS_SERIAL, "BossFixture", BOSS_MAX_HP);
      List<Integer> sentOpcodes = new ArrayList<>();

      byte[] realHit = buildHitPacket(new int[][] {{BOSS_SERIAL, PLAYER_SERIAL}});
      int firstApplied = dispatchThroughRouterAndHandler(session, realHit, clock.get(), sentOpcodes);
      double hpAfterFirst = room.roster.monsterHp(BOSS_SERIAL);
      double exAfterFirst = room.casts.exGauge(CHAR_ID);
      require(firstApplied == 1, "case2: hit at t0 must apply");

      clock.addAndGet(MIN_INTERVAL);
      int allowedAt100ms = dispatchThroughRouterAndHandler(session, realHit, clock.get(), sentOpcodes);
      require(allowedAt100ms == 1, "case2: hit at t0+100ms must apply normally");
      require(room.roster.monsterHp(BOSS_SERIAL) < hpAfterFirst, "case2: boss HP must drop at t0+100ms");
      require(room.casts.exGauge(CHAR_ID) > exAfterFirst, "case2: EX gauge must increase at t0+100ms");
    } finally {
      StageTargetDamage.resetNanoClockForTest();
      channel.finishAndReleaseAll();
    }
  }

  private static void verifyMultiTargetAndBidirectionalIsolation(FormulaTables tables) {
    AtomicLong clock = new AtomicLong(20_000_000_000L);
    StageTargetDamage.setNanoClockForTest(clock::get);
    EmbeddedChannel channel = new EmbeddedChannel();
    try {
      Session session = createCombatSession(channel, "multi-target-player", tables);
      StageCombatState room = session.stageRoom().combat();
      registerHostile(session, room, BOSS_SERIAL, "MonsterA", BOSS_MAX_HP);
      registerHostile(session, room, MONSTER_B_SERIAL, "MonsterB", BOSS_MAX_HP);
      List<Integer> sentOpcodes = new ArrayList<>();

      byte[] hitA = buildHitPacket(new int[][] {{BOSS_SERIAL, PLAYER_SERIAL}});
      byte[] hitB = buildHitPacket(new int[][] {{MONSTER_B_SERIAL, PLAYER_SERIAL}});
      byte[] monsterHitsPlayer = buildHitPacket(new int[][] {{PLAYER_SERIAL, BOSS_SERIAL}});

      require(dispatchThroughRouterAndHandler(session, hitA, clock.get(), sentOpcodes) == 1,
          "case3: hit monster A at t0 must apply");
      clock.addAndGet(5L * ONE_MS);
      require(dispatchThroughRouterAndHandler(session, hitB, clock.get(), sentOpcodes) == 1,
          "case3: hit monster B at t0+5ms must apply");
      require(dispatchThroughRouterAndHandler(session, monsterHitsPlayer, clock.get(), sentOpcodes) == 1,
          "case3: monster A hitting player at t0+5ms must apply");
      require(session.combatPlayerHp() < PLAYER_MAX_HP, "case3: player HP must drop on monster hit");
      require(room.roster.monsterHp(MONSTER_B_SERIAL) < BOSS_MAX_HP, "case3: monster B HP must drop");
    } finally {
      StageTargetDamage.resetNanoClockForTest();
      channel.finishAndReleaseAll();
    }
  }

  private static void verifyMultiRoomIsolation() {
    EmbeddedChannel ch1 = new EmbeddedChannel();
    EmbeddedChannel ch2 = new EmbeddedChannel();
    try {
      Session s1 = createBasicSession(ch1, "room-1");
      Session s2 = createBasicSession(ch2, "room-2");
      StageCombatState room1 = s1.stageRoom().combat();
      StageCombatState room2 = s2.stageRoom().combat();
      room1.roster.monsterHp(BOSS_SERIAL, 500.0);
      room2.roster.monsterHp(BOSS_SERIAL, 500.0);

      long t0 = 30_000_000_000L;
      double r1 = StageTargetDamage.damageTarget(room1, s1, BOSS_SERIAL, PLAYER_SERIAL, 10.0, t0);
      double r2 = StageTargetDamage.damageTarget(room2, s2, BOSS_SERIAL, PLAYER_SERIAL, 10.0, t0);
      double r1Blocked =
          StageTargetDamage.damageTarget(room1, s1, BOSS_SERIAL, PLAYER_SERIAL, 10.0, t0 + ONE_MS);
      require(r1 == 490.0 && r2 == 490.0, "case4: independent rooms must not block each other");
      require(r1Blocked == -1.0, "case4: same room rapid repeat must still be blocked");
    } finally {
      ch1.finishAndReleaseAll();
      ch2.finishAndReleaseAll();
    }
  }

  private static void verifyPreconditionsAndCapacityProtection() {
    EmbeddedChannel channel = new EmbeddedChannel();
    try {
      Session session = createBasicSession(channel, "capacity-room");
      StageCombatState room = session.stageRoom().combat();
      long t0 = 40_000_000_000L;

      require(
          !StageTargetDamage.canDamageMonster(room, session, 0, PLAYER_SERIAL, 10.0, t0),
          "case5: canDamageMonster must reject zero target");
      require(StageTargetDamage.damageTarget(room, session, 0, PLAYER_SERIAL, 10.0, t0) == -1.0,
          "case5: zero target rejected");
      require(StageTargetDamage.damageTarget(room, session, BOSS_SERIAL, PLAYER_SERIAL, 0.0, t0) == -1.0,
          "case5: zero damage rejected");
      room.roster.monsterHp(BOSS_SERIAL, 0.0);
      require(
          !StageTargetDamage.canDamageMonster(room, session, BOSS_SERIAL, PLAYER_SERIAL, 10.0, t0),
          "case5: canDamageMonster must reject dead monster");
      require(StageTargetDamage.damageTarget(room, session, BOSS_SERIAL, PLAYER_SERIAL, 10.0, t0) == -1.0,
          "case5: dead monster rejected");
      require(StageTargetDamage.trackedPairCountForTest(room) == 0,
          "case5: rejected invalid/dead hits must not occupy guard entries");

      int base = 910_000;
      for (int i = 0; i < StageTargetDamage.MAX_ENTRIES_PER_ROOM; i++) {
        int serial = base + i;
        room.roster.monsterHp(serial, 100.0);
        double remaining =
            StageTargetDamage.damageTarget(room, session, serial, PLAYER_SERIAL, 5.0, t0 + i);
        require(remaining == 95.0, "case5: active pair " + i + " must succeed");
      }
      int overflowSerial = base + StageTargetDamage.MAX_ENTRIES_PER_ROOM;
      room.roster.monsterHp(overflowSerial, 100.0);
      require(
          !StageTargetDamage.canDamageMonster(
              room, session, overflowSerial, PLAYER_SERIAL, 5.0, t0 + ONE_MS),
          "case5: canDamageMonster must report false when active-window table is full");
      double overflowResult = StageTargetDamage.damageTarget(
          room, session, overflowSerial, PLAYER_SERIAL, 5.0, t0 + ONE_MS);
      require(overflowResult == -1.0,
          "case5: full active-window table must refuse new insert instead of evicting active entry");
      double firstStillProtected = StageTargetDamage.damageTarget(
          room, session, base, PLAYER_SERIAL, 5.0, t0 + 2L * ONE_MS);
      require(firstStillProtected == -1.0,
          "case5: earliest active-window entry must remain protected from eviction");

      require(
          !StageTargetDamage.canDamageMonster(
              room, session, overflowSerial, PLAYER_SERIAL, 5.0, t0 + DAMAGE_MIN_INTERVAL - ONE_MS),
          "case5: canDamageMonster must stay false before 50ms cooldown");
      require(
          StageTargetDamage.canDamageMonster(
              room, session, overflowSerial, PLAYER_SERIAL, 5.0, t0 + DAMAGE_MIN_INTERVAL),
          "case5: canDamageMonster must return true once oldest entry cools down at 50ms");
      double allowedAfterCooldown = StageTargetDamage.damageTarget(
          room, session, overflowSerial, PLAYER_SERIAL, 5.0, t0 + DAMAGE_MIN_INTERVAL);
      require(allowedAfterCooldown == 95.0,
          "case5: once oldest entry cools down at 50ms, new pair may evict it and succeed");
    } finally {
      channel.finishAndReleaseAll();
    }
  }

  private static void verifyMultiHitSkill50msAllowedWithToughness() {
    EmbeddedChannel channel = new EmbeddedChannel();
    try {
      Session session = createBasicSession(channel, "skill-50ms-multihit");
      StageCombatState room = session.stageRoom().combat();
      room.roster.monsterHp(BOSS_SERIAL, 1000.0);
      var policy = new ToughnessEngine.Policy(true, 1.15, 0.45, 0.30, 0.20, 1500, 1000);
      var toughness = ToughnessEngine.fixture(policy, BOSS_SERIAL, 200.0, false, Map.of());

      long t0 = 50_000_000_000L;
      long t1 = t0 + 50L * ONE_MS;
      var seg0 = new SkillCast.Contact(1.0, "Fire", "Smash", "TestMultiHitSkill", 101L, 0);
      var seg1 = new SkillCast.Contact(1.0, "Fire", "Smash", "TestMultiHitSkill", 101L, 1);

      require(
          StageTargetDamage.canDamageMonster(room, session, BOSS_SERIAL, PLAYER_SERIAL, 100.0, t0),
          "case6: canDamageMonster must allow segment 0 at t0");
      require(
          StageTargetDamage.trackedPairCountForTest(room) == 0,
          "case6: canDamageMonster must be strictly read-only");
      toughness.accepted(BOSS_SERIAL, seg0, 100.0, false, t0);
      double hpAfterSeg0 =
          StageTargetDamage.damageTarget(room, session, BOSS_SERIAL, PLAYER_SERIAL, 100.0, t0);
      require(hpAfterSeg0 == 900.0, "case6: segment 0 must deal damage");
      require(
          toughness.snapshot(BOSS_SERIAL, t0).current() == 100.0,
          "case6: segment 0 must reduce toughness to 100");

      require(
          !StageTargetDamage.canDamageMonster(
              room, session, BOSS_SERIAL, PLAYER_SERIAL, 100.0, t0 + 49L * ONE_MS),
          "case6: sub-50ms hit must still be blocked by canDamageMonster");
      require(
          StageTargetDamage.canDamageMonster(room, session, BOSS_SERIAL, PLAYER_SERIAL, 100.0, t1),
          "case6: legal 50ms segment 1 must pass canDamageMonster");
      toughness.accepted(BOSS_SERIAL, seg1, 100.0, false, t1);
      double hpAfterSeg1 =
          StageTargetDamage.damageTarget(room, session, BOSS_SERIAL, PLAYER_SERIAL, 100.0, t1);
      require(hpAfterSeg1 == 800.0, "case6: legal 50ms segment 1 must deal damage");
      require(
          toughness.snapshot(BOSS_SERIAL, t1).broken(),
          "case6: legal 50ms segment 1 must break toughness consistently with damage");
    } finally {
      channel.finishAndReleaseAll();
    }
  }

  private static void verifyBasicAttack10msFloodBlockedConsistently() {
    EmbeddedChannel channel = new EmbeddedChannel();
    try {
      Session session = createBasicSession(channel, "basic-10ms-flood");
      StageCombatState room = session.stageRoom().combat();
      room.roster.monsterHp(BOSS_SERIAL, 1000.0);
      var policy = new ToughnessEngine.Policy(true, 1.15, 0.45, 0.30, 0.20, 1500, 1000);
      var toughness = ToughnessEngine.fixture(policy, BOSS_SERIAL, 500.0, false, Map.of());

      long t0 = 60_000_000_000L;
      toughness.accepted(BOSS_SERIAL, null, 100.0, false, t0);
      double hpAfterFirst =
          StageTargetDamage.damageTarget(room, session, BOSS_SERIAL, PLAYER_SERIAL, 100.0, t0);
      require(hpAfterFirst == 900.0, "case7: initial basic hit must deal damage");
      double toughnessAfterFirst = toughness.snapshot(BOSS_SERIAL, t0).current();
      require(toughnessAfterFirst == 400.0, "case7: initial basic hit must reduce toughness once");

      var unregisteredBasicHit =
          new ToughnessEngine.Hit(0L, 0, 1.0, 100.0, "", "", ToughnessEngine.HitType.BASIC, false);
      for (int i = 1; i <= 4; i++) {
        long t = t0 + i * 10L * ONE_MS;
        require(
            !StageTargetDamage.canDamageMonster(room, session, BOSS_SERIAL, PLAYER_SERIAL, 100.0, t),
            "case7: 10ms basic flood #" + i + " must be rejected by canDamageMonster");
        toughness.accepted(BOSS_SERIAL, null, 100.0, false, t);
        require(
            !toughness.hit(BOSS_SERIAL, unregisteredBasicHit, t),
            "case7: 10ms direct unregistered basic hit #" + i + " must be rejected");
        double floodHp =
            StageTargetDamage.damageTarget(room, session, BOSS_SERIAL, PLAYER_SERIAL, 100.0, t);
        require(floodHp == -1.0, "case7: 10ms basic flood #" + i + " must not deal damage");
        require(
            room.roster.monsterHp(BOSS_SERIAL) == hpAfterFirst,
            "case7: boss HP must remain unchanged during 10ms flood");
        require(
            toughness.snapshot(BOSS_SERIAL, t).current() == toughnessAfterFirst
                && !toughness.snapshot(BOSS_SERIAL, t).broken(),
            "case7: boss toughness must remain unchanged during 10ms flood");
      }
    } finally {
      channel.finishAndReleaseAll();
    }
  }

  private static void injectFakeSerialFlood(
      Session session, long nowNanos, List<Integer> sentOpcodes) {
    int fakeSerial = 500_000;
    for (int pkt = 0; pkt < 256; pkt++) {
      int[][] pairs = new int[32][2];
      for (int i = 0; i < 32; i++) {
        pairs[i][0] = fakeSerial++;
        pairs[i][1] = PLAYER_SERIAL;
      }
      byte[] fakePacket = buildHitPacket(pairs);
      int applied = dispatchThroughRouterAndHandler(session, fakePacket, nowNanos, sentOpcodes);
      require(applied == 0, "fake serial packet must never apply damage");
    }
  }

  private static int dispatchThroughRouterAndHandler(
      Session session, byte[] rawBody, long nowNanos, List<Integer> sentOpcodes) {
    byte[] filtered = CombatActionRouter.filterProjectileHitRate(session, rawBody, nowNanos);
    if (StageCombatState.readU32Static(filtered, 4) == 0) {
      return 0;
    }
    return CombatHandler.onHitReport(session, filtered, (op, body) -> sentOpcodes.add(op));
  }

  private static Session createCombatSession(
      EmbeddedChannel channel, String name, FormulaTables tables) {
    Session session = createBasicSession(channel, name);
    StageCombatState room = session.stageRoom().combat();
    room.roleLevel = 1;
    room.damageEngine = new DamageFormulaEngine(tables);
    seedAuthoritativePlayerPose(session, room, 10f, 0f, 10f);
    return session;
  }

  private static void seedAuthoritativePlayerPose(
      Session session, StageCombatState room, float x, float y, float z) {
    session.identityFrameSent(true);
    session.scenePosition(new float[] {x, y, z});
    session.sceneDirection(new float[] {1f, 0f, 0f});
    Packet movePacket = new Packet(OP_SIMPLE_ACTOR_POS, simpleActorPosBody(PLAYER_SERIAL, x, y, z));
    room.observeMotion(session, movePacket);
    room.observeMotion(session, movePacket);
  }

  private static byte[] simpleActorPosBody(int serial, float x, float y, float z) {
    byte[] body = new byte[20];
    ByteBuffer buf = ByteBuffer.wrap(body).order(ByteOrder.LITTLE_ENDIAN);
    buf.putInt(0, serial);
    buf.putFloat(4, x);
    buf.putFloat(8, y);
    buf.putFloat(12, z);
    buf.putInt(16, 0);
    return body;
  }

  private static Session createBasicSession(EmbeddedChannel channel, String name) {
    Session session = new Session(name, channel, Stage.GAME);
    session.characterId(CHAR_ID);
    session.playerSerial(PLAYER_SERIAL);
    session.combatPlayerHp(PLAYER_MAX_HP);
    session.actorStatusValues(
        Map.of("MaxHp", PLAYER_MAX_HP, "AttackPower", 1000.0, "HitRating", 1000.0));
    return session;
  }

  private static void registerHostile(
      Session session, StageCombatState room, int serial, String name, double maxHp) {
    var actor = new DamageFormulaEngine.Actor(
        1, false, "BOSS", Map.of("AttackPower", 500.0, "Armor", 0.0, "HitRating", 1000.0));
    var stats = new NpcCombatStatsResolver.Stats((long) maxHp, actor);
    room.roster.opponents.put(serial, new StageMonsterRoster.Opponent(name, stats));
    room.roster.namesBySerial.put(serial, name);
    room.roster.monsterHp(serial, maxHp);
    session.lootPosition(serial, new float[] {100f, 0f, 10f});
  }

  private static byte[] buildHitPacket(int[][] targetAndAttackerPairs) {
    byte[] body = new byte[8 + targetAndAttackerPairs.length * 109 + 3];
    writeU32(body, 0, StageCombatState.HIT_MAGIC);
    writeU32(body, 4, targetAndAttackerPairs.length);
    for (int i = 0; i < targetAndAttackerPairs.length; i++) {
      int offset = 8 + i * 109;
      writeU32(body, offset + 8, targetAndAttackerPairs[i][0]);
      writeU32(body, offset + 12, targetAndAttackerPairs[i][1]);
    }
    return body;
  }

  private static void writeU32(byte[] out, int offset, int value) {
    out[offset] = (byte) (value & 0xFF);
    out[offset + 1] = (byte) ((value >>> 8) & 0xFF);
    out[offset + 2] = (byte) ((value >>> 16) & 0xFF);
    out[offset + 3] = (byte) ((value >>> 24) & 0xFF);
  }

  private static Path prepareFormulaRoot(Path existingRoot) throws IOException {
    Path tempRoot = Files.createTempDirectory("stage-target-rate-guard-res-");
    Path formulaDir = tempRoot.resolve("Common/Script/Formula");
    Path stageDir = tempRoot.resolve("Common/Database/Stage");
    Files.createDirectories(formulaDir);
    Files.createDirectories(stageDir);

    Path sourceRoot = existingRoot != null ? existingRoot : Path.of("../resource-minimal");
    Path srcNpc = sourceRoot.resolve("Common/Script/Formula/NpcStatus.lua");
    Path srcReq = sourceRoot.resolve("Common/Script/Formula/RequiredValueTable.lua");
    if (Files.isRegularFile(srcNpc) && Files.isRegularFile(srcReq)) {
      Files.copy(srcNpc, formulaDir.resolve("NpcStatus.lua"));
      Files.copy(srcReq, formulaDir.resolve("RequiredValueTable.lua"));
    } else {
      Files.writeString(
          formulaDir.resolve("NpcStatus.lua"),
          "NpcStatus[\"MaxHp\"][1].Basis = 100;\n",
          StandardCharsets.ISO_8859_1);
      Files.writeString(
          formulaDir.resolve("RequiredValueTable.lua"),
          "RequiredArmorList[1] = 100;\nRequiredHitList[1] = 100;\nRequiredCriticalList[1] = 100;\n",
          StandardCharsets.ISO_8859_1);
    }
    Files.writeString(
        stageDir.resolve("StageDifficultySettings.xml"),
        "<Root><StageDifficultySettings><item><Id value=\"NORMAL\"/>"
            + "<StatusIncreaseRate><item><key value=\"MaxHp\"/><value value=\"1.0\"/>"
            + "</item></StatusIncreaseRate></item></StageDifficultySettings></Root>",
        StandardCharsets.UTF_8);
    return tempRoot;
  }

  private static void deleteRecursively(Path root) throws IOException {
    if (root == null || !Files.exists(root)) {
      return;
    }
    try (var walk = Files.walk(root)) {
      walk.sorted(Comparator.reverseOrder()).forEach(path -> path.toFile().delete());
    }
  }

  private static void require(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError(message);
    }
  }
}
