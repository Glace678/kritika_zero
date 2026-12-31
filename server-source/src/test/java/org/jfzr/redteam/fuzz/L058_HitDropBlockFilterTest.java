// 【模块职责】对 L058_HitDropBlockFilterGuard 执行红队回归与 100 轮确定性模糊验证，覆盖死尸诱饵、零攻击力 NPC 诱饵与合法活体受击重打包。
// 【上游入口与下游输出】独立 main 入口运行；校验 L058_HitDropBlockFilterGuard 的阻断率、零误杀率与协议重打包字节不变量。
// 【线程模型与不变量】纯内存确定性随机种子测试，不写数据库、不修改任何存量生产或测试源码。
// 【安全修改指南（供人类与轻量 AI 阅读）】调整实体存活或拆包规则时同步更新断言，确保 100% 拦截诱饵且 0% 误伤合法受击。

package org.jfzr.redteam.fuzz;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import org.jfzr.combat.DamageFormulaEngine;
import org.jfzr.combat.NpcCombatStatsResolver;
import org.jfzr.handler.CombatActionRouter;
import org.jfzr.protocol.StageCombatState;
import org.jfzr.redteam.guards.L058_HitDropBlockFilterGuard;
import org.jfzr.redteam.guards.L058_HitDropBlockFilterGuard.FilterDecision;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

public final class L058_HitDropBlockFilterTest {
  private static final int PLAYER_SERIAL = 1001;
  private static final int ALIVE_HOSTILE_1 = 5001;
  private static final int DEAD_CORPSE_HP0 = 5002;
  private static final int DESTROYED_CORPSE = 5003;
  private static final int ZERO_ATK_NPC = 5004;
  private static final int NEG_ATK_NPC = 5005;
  private static final int MISSING_ATK_NPC = 5006;
  private static final int ALIVE_HOSTILE_FRESH = 5007;
  private static final int UNKNOWN_SERIAL = 9999;

  private static final int HEADER_BYTES = L058_HitDropBlockFilterGuard.PROJECTILE_HIT_HEADER_BYTES;
  private static final int ENTRY_BYTES = L058_HitDropBlockFilterGuard.PROJECTILE_HIT_ENTRY_BYTES;
  private static final int TAIL_BYTES = L058_HitDropBlockFilterGuard.PROJECTILE_HIT_TAIL_BYTES;

  private static int assertions;

  private record HitEntry(int attackerSerial, int targetSerial, byte marker) {}

  private L058_HitDropBlockFilterTest() {}

  public static void main(String[] args) throws Exception {
    testDeadCorpseDecoyMixedPacketBlocked();
    testNonHostileZeroAttackNpcDecoyBlocked();
    testValidAliveHostileMixedPacketRepacked();
    testPureValidToPlayerPassthrough();
    testDeterministic100RoundDecoyFuzz();
    testDeterministic100RoundValidRecoveryFuzz();
    testUnblockedPassthroughAndHeaderBoundaries();
    testClaimedHitsOutOfBoundsAndSelfHitBoundaries();
    System.out.println("L058_HitDropBlockFilterTest PASSED (" + assertions + " assertions)");
  }

  private static void testDeadCorpseDecoyMixedPacketBlocked() throws Exception {
    Session session = newCombatSession("l058-corpse-decoy");
    StageCombatState combat = session.stageRoom().combat();
    registerOpponent(combat, ALIVE_HOSTILE_1, "MOB_ALIVE", 1000L, 45.0, 800.0);
    registerOpponent(combat, DEAD_CORPSE_HP0, "MOB_DEAD_HP0", 1000L, 45.0, 0.0);
    registerOpponent(combat, DESTROYED_CORPSE, "MOB_DESTROYED", 1000L, 45.0, 500.0);
    combat.markDestroyed(new int[] {DESTROYED_CORPSE});

    check(combat.hasKnownCombatEntity(DEAD_CORPSE_HP0), "baseline bug: dead hp=0 still known");
    check(
        !L058_HitDropBlockFilterGuard.isAliveHostileCombatEntity(combat, DEAD_CORPSE_HP0, true),
        "dead hp=0 monster rejected for toPlayer");
    check(
        !L058_HitDropBlockFilterGuard.isAliveHostileCombatEntity(combat, DEAD_CORPSE_HP0, false),
        "dead hp=0 monster rejected for fromPlayer");
    check(
        !L058_HitDropBlockFilterGuard.isAliveHostileCombatEntity(combat, DESTROYED_CORPSE, true),
        "destroyed monster rejected");

    byte[] mixed = buildPacket(
        List.of(
            new HitEntry(DEAD_CORPSE_HP0, PLAYER_SERIAL, (byte) 0x11),
            new HitEntry(DESTROYED_CORPSE, PLAYER_SERIAL, (byte) 0x12),
            new HitEntry(PLAYER_SERIAL, ALIVE_HOSTILE_1, (byte) 0x21),
            new HitEntry(PLAYER_SERIAL, ALIVE_HOSTILE_1, (byte) 0x22)),
        new byte[] {0x5A, 0x6B, 0x7C});

    FilterDecision decision =
        L058_HitDropBlockFilterGuard.filterWhenHitDropBlocked(session, mixed, true, true);
    check(decision.dropPacket(), "dead corpse decoy mixed packet must be dropped");
    check(decision.strippedFromPlayer() == 2, "all fromPlayer entries stripped");
    check(decision.strippedInvalidToPlayer() == 2, "both dead decoy toPlayer entries stripped");
    check(decision.keptValidToPlayer() == 0, "zero valid toPlayer entries kept");
  }

  private static void testNonHostileZeroAttackNpcDecoyBlocked() throws Exception {
    Session session = newCombatSession("l058-npc-decoy");
    StageCombatState combat = session.stageRoom().combat();
    registerOpponent(combat, ALIVE_HOSTILE_1, "MOB_ALIVE", 1000L, 60.0, 900.0);
    registerOpponent(combat, ZERO_ATK_NPC, "NPC_FRIENDLY", 1000L, 0.0, 1000.0);
    registerOpponent(combat, NEG_ATK_NPC, "NPC_NEG_ATK", 1000L, -10.0, 1000.0);
    registerOpponent(combat, MISSING_ATK_NPC, "NPC_NO_ATK", 1000L, null, 1000.0);

    check(
        !L058_HitDropBlockFilterGuard.isAliveHostileCombatEntity(combat, ZERO_ATK_NPC, true),
        "zero AttackPower NPC rejected when requirePositiveAttackPower=true");
    check(
        !L058_HitDropBlockFilterGuard.isAliveHostileCombatEntity(combat, NEG_ATK_NPC, true),
        "negative AttackPower NPC rejected");
    check(
        !L058_HitDropBlockFilterGuard.isAliveHostileCombatEntity(combat, MISSING_ATK_NPC, true),
        "missing AttackPower NPC rejected");
    check(
        L058_HitDropBlockFilterGuard.isAliveHostileCombatEntity(combat, ZERO_ATK_NPC, false),
        "alive destructible prop with 0 AttackPower allowed when requirePositiveAttackPower=false");

    byte[] mixed = buildPacket(
        List.of(
            new HitEntry(ZERO_ATK_NPC, PLAYER_SERIAL, (byte) 0x31),
            new HitEntry(NEG_ATK_NPC, PLAYER_SERIAL, (byte) 0x32),
            new HitEntry(MISSING_ATK_NPC, PLAYER_SERIAL, (byte) 0x33),
            new HitEntry(PLAYER_SERIAL, ALIVE_HOSTILE_1, (byte) 0x41)),
        new byte[] {0x01, 0x02, 0x03});

    FilterDecision decision =
        L058_HitDropBlockFilterGuard.filterWhenHitDropBlocked(session, mixed, true, true);
    check(decision.dropPacket(), "non-hostile NPC decoy mixed packet must be dropped");
    check(decision.strippedFromPlayer() == 1, "fromPlayer entry stripped");
    check(decision.strippedInvalidToPlayer() == 3, "all 3 non-hostile NPC decoys stripped");
    check(decision.keptValidToPlayer() == 0, "zero valid toPlayer kept");
  }

  private static void testValidAliveHostileMixedPacketRepacked() throws Exception {
    Session session = newCombatSession("l058-mixed-repack");
    StageCombatState combat = session.stageRoom().combat();
    registerOpponent(combat, ALIVE_HOSTILE_1, "MOB_ALIVE_1", 1000L, 55.0, 700.0);
    registerOpponent(combat, ALIVE_HOSTILE_FRESH, "MOB_ALIVE_FRESH", 1200L, 80.0, null);
    registerOpponent(combat, DEAD_CORPSE_HP0, "MOB_DEAD", 1000L, 55.0, 0.0);
    registerOpponent(combat, ZERO_ATK_NPC, "NPC_ZERO", 1000L, 0.0, 1000.0);

    byte[] tail = new byte[] {(byte) 0xAA, (byte) 0xBB, (byte) 0xCC};
    List<HitEntry> entries = List.of(
        new HitEntry(PLAYER_SERIAL, ALIVE_HOSTILE_1, (byte) 0x01),
        new HitEntry(ALIVE_HOSTILE_1, PLAYER_SERIAL, (byte) 0x51),
        new HitEntry(DEAD_CORPSE_HP0, PLAYER_SERIAL, (byte) 0x02),
        new HitEntry(ZERO_ATK_NPC, PLAYER_SERIAL, (byte) 0x03),
        new HitEntry(ALIVE_HOSTILE_FRESH, PLAYER_SERIAL, (byte) 0x52),
        new HitEntry(PLAYER_SERIAL, ALIVE_HOSTILE_FRESH, (byte) 0x04));
    byte[] mixed = buildPacket(entries, tail);

    FilterDecision decision =
        L058_HitDropBlockFilterGuard.filterWhenHitDropBlocked(session, mixed, true, true);
    check(!decision.dropPacket(), "mixed packet with valid alive hostile toPlayer must not drop");
    check(decision.strippedFromPlayer() == 2, "2 fromPlayer entries stripped");
    check(decision.strippedInvalidToPlayer() == 2, "2 invalid decoy entries stripped");
    check(decision.keptValidToPlayer() == 2, "2 valid alive hostile toPlayer entries kept");

    byte[] repacked = decision.filteredPayload();
    check(repacked.length == HEADER_BYTES + 2 * ENTRY_BYTES + TAIL_BYTES, "exact repacked length");
    check(
        StageCombatState.readU32Static(repacked, 0)
            == L058_HitDropBlockFilterGuard.PROJECTILE_HIT_MAGIC,
        "magic preserved");
    check(StageCombatState.readU32Static(repacked, 4) == 2, "LE u32 hit count updated to 2");
    verifyEntryMatches(mixed, 1, repacked, 0, ALIVE_HOSTILE_1, PLAYER_SERIAL);
    verifyEntryMatches(mixed, 4, repacked, 1, ALIVE_HOSTILE_FRESH, PLAYER_SERIAL);
    check(
        Arrays.equals(
            Arrays.copyOfRange(repacked, repacked.length - TAIL_BYTES, repacked.length), tail),
        "3-byte tail preserved exactly");

    CombatActionRouter.ProjectileHitCounts counts =
        CombatActionRouter.parseProjectileHitCounts(repacked, PLAYER_SERIAL);
    check(counts.fromPlayer() == 0, "repacked packet has 0 fromPlayer entries");
    check(counts.toPlayer() == 2, "repacked packet has 2 toPlayer entries");
  }

  private static void testPureValidToPlayerPassthrough() throws Exception {
    Session session = newCombatSession("l058-pure-valid");
    StageCombatState combat = session.stageRoom().combat();
    registerOpponent(combat, ALIVE_HOSTILE_1, "MOB_ALIVE", 1000L, 40.0, 1000.0);

    byte[] pureValid = buildPacket(
        List.of(new HitEntry(ALIVE_HOSTILE_1, PLAYER_SERIAL, (byte) 0x77)),
        new byte[] {0x10, 0x20, 0x30});
    FilterDecision decision =
        L058_HitDropBlockFilterGuard.filterWhenHitDropBlocked(session, pureValid, true, true);
    check(!decision.dropPacket(), "pure valid toPlayer must not drop");
    check(decision.keptValidToPlayer() == 1, "1 valid toPlayer kept");
    check(decision.strippedFromPlayer() == 0, "0 fromPlayer stripped");
    check(decision.strippedInvalidToPlayer() == 0, "0 invalid toPlayer stripped");
    check(decision.filteredPayload() == pureValid, "pure valid packet passes through zero-copy");
  }

  private static void testDeterministic100RoundDecoyFuzz() throws Exception {
    Session session = newCombatSession("l058-fuzz-decoys");
    StageCombatState combat = session.stageRoom().combat();
    registerOpponent(combat, ALIVE_HOSTILE_1, "MOB_ALIVE", 2000L, 50.0, 1500.0);
    registerOpponent(combat, DEAD_CORPSE_HP0, "MOB_DEAD", 2000L, 50.0, 0.0);
    registerOpponent(combat, DESTROYED_CORPSE, "MOB_DESTROYED", 2000L, 50.0, 900.0);
    combat.markDestroyed(new int[] {DESTROYED_CORPSE});
    registerOpponent(combat, ZERO_ATK_NPC, "NPC_ZERO", 2000L, 0.0, 2000.0);

    int[] decoySerials = {DEAD_CORPSE_HP0, DESTROYED_CORPSE, ZERO_ATK_NPC, UNKNOWN_SERIAL};
    Random rng = new Random(0x5800BEEFL);
    int blockedRounds = 0;

    for (int round = 0; round < 100; round++) {
      int total = 2 + rng.nextInt(10);
      List<HitEntry> entries = new ArrayList<>(total);
      entries.add(new HitEntry(PLAYER_SERIAL, ALIVE_HOSTILE_1, (byte) round));
      entries.add(new HitEntry(decoySerials[rng.nextInt(decoySerials.length)], PLAYER_SERIAL, (byte) 0xD0));
      for (int i = 2; i < total; i++) {
        if (rng.nextBoolean()) {
          entries.add(new HitEntry(PLAYER_SERIAL, ALIVE_HOSTILE_1, (byte) i));
        } else {
          int decoy = decoySerials[rng.nextInt(decoySerials.length)];
          entries.add(new HitEntry(decoy, PLAYER_SERIAL, (byte) i));
        }
      }
      byte[] body = buildPacket(entries, new byte[] {0x0A, 0x0B, 0x0C});
      FilterDecision decision =
          L058_HitDropBlockFilterGuard.filterWhenHitDropBlocked(session, body, true, true);
      check(decision.dropPacket(), "decoy fuzz round=" + round + " must be blocked");
      check(decision.keptValidToPlayer() == 0, "decoy fuzz round=" + round + " kept=0");
      CombatActionRouter.ProjectileHitCounts counts =
          CombatActionRouter.parseProjectileHitCounts(decision.filteredPayload(), PLAYER_SERIAL);
      check(counts.fromPlayer() == 0, "decoy fuzz round=" + round + " has 0 fromPlayer");
      blockedRounds++;
    }
    check(blockedRounds == 100, "100% interception across 100 decoy fuzz rounds");
  }

  private static void testDeterministic100RoundValidRecoveryFuzz() throws Exception {
    Session session = newCombatSession("l058-fuzz-valid");
    StageCombatState combat = session.stageRoom().combat();
    registerOpponent(combat, ALIVE_HOSTILE_1, "MOB_ALIVE_1", 2000L, 65.0, 1200.0);
    registerOpponent(combat, ALIVE_HOSTILE_FRESH, "MOB_ALIVE_2", 2000L, 95.0, null);
    registerOpponent(combat, DEAD_CORPSE_HP0, "MOB_DEAD", 2000L, 50.0, 0.0);
    registerOpponent(combat, ZERO_ATK_NPC, "NPC_ZERO", 2000L, 0.0, 2000.0);

    Random rng = new Random(0x5800CAFE);
    int passedRounds = 0;

    for (int round = 0; round < 100; round++) {
      int validCount = 1 + rng.nextInt(3);
      int fromCount = rng.nextInt(4);
      int invalidCount = rng.nextInt(4);
      List<HitEntry> entries = new ArrayList<>();
      for (int i = 0; i < validCount; i++) {
        int attacker = (i % 2 == 0) ? ALIVE_HOSTILE_1 : ALIVE_HOSTILE_FRESH;
        entries.add(new HitEntry(attacker, PLAYER_SERIAL, (byte) (0x60 + i)));
      }
      for (int i = 0; i < fromCount; i++) {
        entries.add(new HitEntry(PLAYER_SERIAL, ALIVE_HOSTILE_1, (byte) (0x20 + i)));
      }
      for (int i = 0; i < invalidCount; i++) {
        int decoy = (i % 2 == 0) ? DEAD_CORPSE_HP0 : ZERO_ATK_NPC;
        entries.add(new HitEntry(decoy, PLAYER_SERIAL, (byte) (0x40 + i)));
      }
      byte[] body = buildPacket(entries, new byte[] {0x11, 0x22, 0x33});
      FilterDecision decision =
          L058_HitDropBlockFilterGuard.filterWhenHitDropBlocked(session, body, true, true);
      check(!decision.dropPacket(), "valid recovery round=" + round + " must not drop");
      check(decision.keptValidToPlayer() == validCount, "exact valid toPlayer count kept");
      check(decision.strippedFromPlayer() == fromCount, "exact fromPlayer count stripped");
      check(decision.strippedInvalidToPlayer() == invalidCount, "exact invalid count stripped");
      CombatActionRouter.ProjectileHitCounts counts =
          CombatActionRouter.parseProjectileHitCounts(decision.filteredPayload(), PLAYER_SERIAL);
      check(counts.fromPlayer() == 0, "0 fromPlayer in repacked recovery payload");
      check(counts.toPlayer() == validCount, "all valid toPlayer preserved in repacked payload");
      passedRounds++;
    }
    check(passedRounds == 100, "100% valid toPlayer pass-through with 0% false positive");
  }

  private static void testUnblockedPassthroughAndHeaderBoundaries() throws Exception {
    Session session = newCombatSession("l058-boundary-hdr");
    StageCombatState combat = session.stageRoom().combat();
    registerOpponent(combat, ALIVE_HOSTILE_1, "MOB_ALIVE", 1000L, 50.0, 500.0);

    byte[] sample = buildPacket(
        List.of(new HitEntry(PLAYER_SERIAL, ALIVE_HOSTILE_1, (byte) 0x01)),
        new byte[] {0x01, 0x02, 0x03});

    FilterDecision notBlocked =
        L058_HitDropBlockFilterGuard.filterWhenHitDropBlocked(session, sample, true, false);
    check(!notBlocked.dropPacket(), "unblocked session must pass through");
    check(notBlocked.filteredPayload() == sample, "unblocked returns exact same array reference");

    FilterDecision notEnforced =
        L058_HitDropBlockFilterGuard.filterWhenHitDropBlocked(session, sample, false, true);
    check(!notEnforced.dropPacket(), "enforceReports=false must pass through");
    check(notEnforced.filteredPayload() == sample, "enforceReports=false returns same reference");

    check(
        L058_HitDropBlockFilterGuard.filterWhenHitDropBlocked(null, sample, true, true).dropPacket(),
        "null session dropped when blocked");
    check(
        L058_HitDropBlockFilterGuard.filterWhenHitDropBlocked(session, null, true, true).dropPacket(),
        "null payload dropped when blocked");
    check(
        L058_HitDropBlockFilterGuard.filterWhenHitDropBlocked(session, new byte[10], true, true)
            .dropPacket(),
        "truncated header payload dropped");

    byte[] badMagic = Arrays.copyOf(sample, sample.length);
    writeU32(badMagic, 0, 0x12345678);
    check(
        L058_HitDropBlockFilterGuard.filterWhenHitDropBlocked(session, badMagic, true, true)
            .dropPacket(),
        "invalid magic dropped");
  }

  private static void testClaimedHitsOutOfBoundsAndSelfHitBoundaries() throws Exception {
    Session session = newCombatSession("l058-boundary-oob");
    StageCombatState combat = session.stageRoom().combat();
    registerOpponent(combat, ALIVE_HOSTILE_1, "MOB_ALIVE", 1000L, 50.0, 500.0);

    byte[] truncatedEntry = new byte[HEADER_BYTES + 40 + TAIL_BYTES];
    writeU32(truncatedEntry, 0, L058_HitDropBlockFilterGuard.PROJECTILE_HIT_MAGIC);
    writeU32(truncatedEntry, 4, 1);
    check(
        L058_HitDropBlockFilterGuard.filterWhenHitDropBlocked(session, truncatedEntry, true, true)
            .dropPacket(),
        "truncated entry payload dropped");

    byte[] outOfBoundsClaim = buildPacket(
        List.of(new HitEntry(ALIVE_HOSTILE_1, PLAYER_SERIAL, (byte) 0x99)),
        new byte[] {0x07, 0x08, 0x09});
    writeU32(outOfBoundsClaim, 4, 0xFFFFFFFF);
    FilterDecision normalized =
        L058_HitDropBlockFilterGuard.filterWhenHitDropBlocked(
            session, outOfBoundsClaim, true, true);
    check(!normalized.dropPacket(), "valid entry inside out-of-bounds claimedHits normalized");
    check(normalized.keptValidToPlayer() == 1, "1 valid entry kept from capped claimedHits");
    check(
        StageCombatState.readU32Static(normalized.filteredPayload(), 4) == 1,
        "repacked claimedHits normalized to 1");

    byte[] selfAndUnrelated = buildPacket(
        List.of(
            new HitEntry(PLAYER_SERIAL, PLAYER_SERIAL, (byte) 0x01),
            new HitEntry(ALIVE_HOSTILE_1, ALIVE_HOSTILE_FRESH, (byte) 0x02)),
        new byte[] {0x01, 0x02, 0x03});
    FilterDecision selfDecision =
        L058_HitDropBlockFilterGuard.filterWhenHitDropBlocked(
            session, selfAndUnrelated, true, true);
    check(selfDecision.dropPacket(), "self-hit and unrelated entries dropped when blocked");
  }

  private static Session newCombatSession(String id) {
    Session session = new Session(id, null, Stage.GAME);
    session.playerSerial(PLAYER_SERIAL);
    return session;
  }

  @SuppressWarnings("unchecked")
  private static void registerOpponent(
      StageCombatState combat,
      int serial,
      String npcId,
      long maxHp,
      Double attackPower,
      Double currentHp)
      throws Exception {
    Map<String, Double> statMap = new HashMap<>();
    if (attackPower != null) {
      statMap.put("AttackPower", attackPower);
    }
    DamageFormulaEngine.Actor actor = new DamageFormulaEngine.Actor(50, false, "NORMAL", statMap);
    NpcCombatStatsResolver.Stats stats = new NpcCombatStatsResolver.Stats(maxHp, actor);

    Field rosterField = StageCombatState.class.getDeclaredField("roster");
    rosterField.setAccessible(true);
    Object roster = rosterField.get(combat);

    Field opponentsField = roster.getClass().getDeclaredField("opponents");
    opponentsField.setAccessible(true);
    Map<Integer, Object> opponents = (Map<Integer, Object>) opponentsField.get(roster);

    Class<?> opponentClass = Class.forName("org.jfzr.protocol.StageMonsterRoster$Opponent");
    Constructor<?> ctor =
        opponentClass.getDeclaredConstructor(String.class, NpcCombatStatsResolver.Stats.class);
    ctor.setAccessible(true);
    opponents.put(serial, ctor.newInstance(npcId, stats));

    if (currentHp != null) {
      combat.monsterHp(serial, currentHp);
    }
  }

  private static byte[] buildPacket(List<HitEntry> entries, byte[] tail) {
    byte[] body = new byte[HEADER_BYTES + entries.size() * ENTRY_BYTES + TAIL_BYTES];
    writeU32(body, 0, L058_HitDropBlockFilterGuard.PROJECTILE_HIT_MAGIC);
    writeU32(body, 4, entries.size());
    for (int i = 0; i < entries.size(); i++) {
      int offset = HEADER_BYTES + i * ENTRY_BYTES;
      HitEntry entry = entries.get(i);
      Arrays.fill(body, offset, offset + ENTRY_BYTES, entry.marker());
      writeU32(body, offset + 8, entry.targetSerial());
      writeU32(body, offset + 12, entry.attackerSerial());
    }
    System.arraycopy(tail, 0, body, body.length - TAIL_BYTES, TAIL_BYTES);
    return body;
  }

  private static void verifyEntryMatches(
      byte[] original,
      int originalIndex,
      byte[] repacked,
      int repackedIndex,
      int expectedAttacker,
      int expectedTarget) {
    int origOff = HEADER_BYTES + originalIndex * ENTRY_BYTES;
    int repOff = HEADER_BYTES + repackedIndex * ENTRY_BYTES;
    check(
        Arrays.equals(
            Arrays.copyOfRange(original, origOff, origOff + ENTRY_BYTES),
            Arrays.copyOfRange(repacked, repOff, repOff + ENTRY_BYTES)),
        "repacked entry bytes match original entry index=" + originalIndex);
    check(
        StageCombatState.readU32Static(repacked, repOff + 8) == expectedTarget,
        "repacked targetSerial matches");
    check(
        StageCombatState.readU32Static(repacked, repOff + 12) == expectedAttacker,
        "repacked attackerSerial matches");
  }

  private static void writeU32(byte[] out, int offset, int value) {
    out[offset] = (byte) (value & 0xFF);
    out[offset + 1] = (byte) ((value >>> 8) & 0xFF);
    out[offset + 2] = (byte) ((value >>> 16) & 0xFF);
    out[offset + 3] = (byte) ((value >>> 24) & 0xFF);
  }

  private static void check(boolean condition, String message) {
    assertions++;
    if (!condition) {
      throw new AssertionError("L058_HitDropBlockFilterTest failed: " + message);
    }
  }
}
