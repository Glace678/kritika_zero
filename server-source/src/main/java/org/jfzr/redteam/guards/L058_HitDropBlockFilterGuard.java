// 【模块职责】在 hitDropBlocked 生效时逐条拆包剥离 0xA6B8 玩家攻击条目，并校验受击来源为存活且具备攻击力的敌对怪物。
// 【上游入口与下游输出】供 CombatActionRouter.onProjectileHit 与 isEligibleProjectileHitPair 单行接线；输出不可变 FilterDecision 与布尔实体校验。
// 【线程模型与不变量】无状态纯函数加只读反射句柄，读取房间花名册时同步 StageCombatState 监视器；未封禁 O(1) 零分配透传，不改存量源码。
// 【安全修改指南（供人类与轻量 AI 阅读）】调整实体存活或重打包布局后，须运行 build.py 与 L058_HitDropBlockFilterTest 回归。

package org.jfzr.redteam.guards;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.Map;
import org.jfzr.combat.NpcCombatStatsResolver;
import org.jfzr.handler.CombatActionRouter;
import org.jfzr.protocol.StageCombatState;
import org.jfzr.session.Session;

/**
 * L058 defense capsule closing the {@code hitDropBlocked} dead-corpse / non-hostile NPC decoy
 * bypass in {@code 0xA6B8} projectile hit packets.
 */
public final class L058_HitDropBlockFilterGuard {
  public static final int PROJECTILE_HIT_MAGIC = 960267203;
  public static final int PROJECTILE_HIT_HEADER_BYTES = 8;
  public static final int PROJECTILE_HIT_ENTRY_BYTES = 109;
  public static final int PROJECTILE_HIT_TAIL_BYTES = 3;
  public static final int MAX_HITS_PER_PACKET = CombatActionRouter.MAX_HITS_PER_PACKET;

  private static final int MIN_PACKET_BYTES =
      PROJECTILE_HIT_HEADER_BYTES + PROJECTILE_HIT_TAIL_BYTES;
  private static final byte[] EMPTY_PAYLOAD = new byte[0];

  private static final Field FIELD_ROSTER = resolveField(StageCombatState.class, "roster");
  private static final Field FIELD_OPPONENTS =
      resolveField(FIELD_ROSTER.getType(), "opponents");
  private static final Field FIELD_DESTROYED =
      resolveField(FIELD_ROSTER.getType(), "destroyed");
  private static final Method METHOD_OPPONENT_STATS = resolveOpponentStatsMethod();

  public record FilterDecision(
      byte[] filteredPayload,
      boolean dropPacket,
      int strippedFromPlayer,
      int strippedInvalidToPlayer,
      int keptValidToPlayer,
      String reason) {}

  private L058_HitDropBlockFilterGuard() {}

  /**
   * Verifies that {@code serial} refers to a live hostile combat entity in {@code combat}'s roster:
   * {@code serial > 0}, present in {@code roster.opponents}, absent from {@code roster.destroyed},
   * effective HP {@code > 0}, and (when {@code requirePositiveAttackPower} is true) finite
   * {@code AttackPower > 0}.
   */
  public static boolean isAliveHostileCombatEntity(
      StageCombatState combat, int serial, boolean requirePositiveAttackPower) {
    if (combat == null || serial <= 0) {
      return false;
    }
    synchronized (combat) {
      Object roster = readField(FIELD_ROSTER, combat);
      Map<?, ?> destroyed = readMap(FIELD_DESTROYED, roster);
      if (destroyed.containsKey(serial)) {
        return false;
      }
      Map<?, ?> opponents = readMap(FIELD_OPPONENTS, roster);
      Object opponent = opponents.get(serial);
      if (opponent == null) {
        return false;
      }
      NpcCombatStatsResolver.Stats stats = readOpponentStats(opponent);
      if (stats == null || stats.actor() == null) {
        return false;
      }
      if (!hasPositiveEffectiveHp(combat, serial, stats)) {
        return false;
      }
      return !requirePositiveAttackPower || hasPositiveAttackPower(stats);
    }
  }

  /**
   * Filters a {@code 0xA6B8} projectile hit payload when {@code enforceReports && hitDropBlocked}.
   * Strips every {@code fromPlayer} entry and every {@code toPlayer} entry whose attacker is not a
   * verified live hostile monster with positive {@code AttackPower}. When not blocked, returns the
   * original {@code payload} reference in O(1) without allocating a new array.
   */
  public static FilterDecision filterWhenHitDropBlocked(
      Session session, byte[] payload, boolean enforceReports, boolean hitDropBlocked) {
    if (!enforceReports || !hitDropBlocked) {
      return new FilterDecision(payload, false, 0, 0, 0, "PASSTHROUGH_NOT_BLOCKED");
    }
    if (session == null || session.playerSerial() <= 0) {
      return dropped(0, 0, "INVALID_SESSION");
    }
    if (payload == null || payload.length < MIN_PACKET_BYTES) {
      return dropped(0, 0, "TRUNCATED_PAYLOAD");
    }
    if (StageCombatState.readU32Static(payload, 0) != PROJECTILE_HIT_MAGIC) {
      return dropped(0, 0, "INVALID_MAGIC");
    }
    long claimedHits = Integer.toUnsignedLong(StageCombatState.readU32Static(payload, 4));
    int availableHits =
        (payload.length - MIN_PACKET_BYTES) / PROJECTILE_HIT_ENTRY_BYTES;
    int inspectHits =
        (int) Math.min(Math.min(claimedHits, MAX_HITS_PER_PACKET), availableHits);
    if (inspectHits <= 0) {
      return dropped(0, 0, "NO_INSPECTABLE_HITS");
    }
    return evaluateBlockedEntries(session, payload, claimedHits, inspectHits);
  }

  private static FilterDecision evaluateBlockedEntries(
      Session session, byte[] payload, long claimedHits, int inspectHits) {
    int playerSerial = session.playerSerial();
    var room = session.stageRoom();
    StageCombatState combat = room == null ? null : room.combat();
    boolean[] keep = new boolean[inspectHits];
    int strippedFromPlayer = 0;
    int strippedInvalidToPlayer = 0;
    int keptValidToPlayer = 0;
    for (int i = 0; i < inspectHits; i++) {
      int hitOffset = PROJECTILE_HIT_HEADER_BYTES + i * PROJECTILE_HIT_ENTRY_BYTES;
      int targetSerial = StageCombatState.readU32Static(payload, hitOffset + 8);
      int attackerSerial = StageCombatState.readU32Static(payload, hitOffset + 12);
      if (attackerSerial == playerSerial) {
        strippedFromPlayer++;
      } else if (targetSerial == playerSerial
          && isAliveHostileCombatEntity(combat, attackerSerial, true)) {
        keep[i] = true;
        keptValidToPlayer++;
      } else {
        strippedInvalidToPlayer++;
      }
    }
    if (keptValidToPlayer == 0) {
      return dropped(
          strippedFromPlayer, strippedInvalidToPlayer, "BLOCKED_NO_VALID_TO_PLAYER");
    }
    int expectedLength =
        MIN_PACKET_BYTES + keptValidToPlayer * PROJECTILE_HIT_ENTRY_BYTES;
    if (keptValidToPlayer == inspectHits
        && claimedHits == keptValidToPlayer
        && payload.length == expectedLength) {
      return new FilterDecision(
          payload, false, 0, 0, keptValidToPlayer, "KEPT_VALID_TO_PLAYER");
    }
    byte[] repacked = repackProjectileHits(payload, inspectHits, keep, keptValidToPlayer);
    return new FilterDecision(
        repacked,
        false,
        strippedFromPlayer,
        strippedInvalidToPlayer,
        keptValidToPlayer,
        "FILTERED_VALID_TO_PLAYER_ONLY");
  }

  private static FilterDecision dropped(
      int strippedFromPlayer, int strippedInvalidToPlayer, String reason) {
    return new FilterDecision(
        EMPTY_PAYLOAD, true, strippedFromPlayer, strippedInvalidToPlayer, 0, reason);
  }

  private static boolean hasPositiveEffectiveHp(
      StageCombatState combat, int serial, NpcCombatStatsResolver.Stats stats) {
    double hp = combat.monsterHp(serial);
    if (hp == -1.0) {
      double maxHp = combat.monsterMaxHp(serial);
      hp = maxHp > 0.0 ? maxHp : (double) stats.maxHp();
    }
    return Double.isFinite(hp) && hp > 0.0;
  }

  private static boolean hasPositiveAttackPower(NpcCombatStatsResolver.Stats stats) {
    Double attackPower = stats.actor().stats().get("AttackPower");
    return attackPower != null && Double.isFinite(attackPower) && attackPower > 0.0;
  }

  private static byte[] repackProjectileHits(
      byte[] body, int inspectHits, boolean[] keep, int keptHits) {
    byte[] out = new byte[MIN_PACKET_BYTES + keptHits * PROJECTILE_HIT_ENTRY_BYTES];
    System.arraycopy(body, 0, out, 0, 4);
    writeU32(out, 4, keptHits);
    int dstOffset = PROJECTILE_HIT_HEADER_BYTES;
    for (int i = 0; i < inspectHits; i++) {
      if (keep[i]) {
        int srcOffset = PROJECTILE_HIT_HEADER_BYTES + i * PROJECTILE_HIT_ENTRY_BYTES;
        System.arraycopy(body, srcOffset, out, dstOffset, PROJECTILE_HIT_ENTRY_BYTES);
        dstOffset += PROJECTILE_HIT_ENTRY_BYTES;
      }
    }
    System.arraycopy(
        body, body.length - PROJECTILE_HIT_TAIL_BYTES, out, dstOffset, PROJECTILE_HIT_TAIL_BYTES);
    return out;
  }

  private static void writeU32(byte[] out, int offset, int value) {
    out[offset] = (byte) (value & 0xFF);
    out[offset + 1] = (byte) ((value >>> 8) & 0xFF);
    out[offset + 2] = (byte) ((value >>> 16) & 0xFF);
    out[offset + 3] = (byte) ((value >>> 24) & 0xFF);
  }

  private static Field resolveField(Class<?> owner, String fieldName) {
    try {
      Field field = owner.getDeclaredField(fieldName);
      field.setAccessible(true);
      return field;
    } catch (ReflectiveOperationException failure) {
      throw new IllegalStateException(
          "Unable to resolve field " + owner.getName() + "#" + fieldName, failure);
    }
  }

  private static Method resolveOpponentStatsMethod() {
    try {
      Class<?> opponentClass = Class.forName("org.jfzr.protocol.StageMonsterRoster$Opponent");
      Method method = opponentClass.getDeclaredMethod("stats");
      method.setAccessible(true);
      return method;
    } catch (ReflectiveOperationException failure) {
      throw new IllegalStateException(
          "Unable to resolve StageMonsterRoster.Opponent#stats()", failure);
    }
  }

  private static Object readField(Field field, Object instance) {
    try {
      return field.get(instance);
    } catch (IllegalAccessException failure) {
      throw new IllegalStateException("Unable to read field " + field.getName(), failure);
    }
  }

  private static Map<?, ?> readMap(Field field, Object instance) {
    Object value = readField(field, instance);
    if (value instanceof Map<?, ?> map) {
      return map;
    }
    throw new IllegalStateException("Field is not a Map: " + field.getName());
  }

  private static NpcCombatStatsResolver.Stats readOpponentStats(Object opponent) {
    try {
      Object value = METHOD_OPPONENT_STATS.invoke(opponent);
      return (NpcCombatStatsResolver.Stats) value;
    } catch (ReflectiveOperationException failure) {
      throw new IllegalStateException("Unable to invoke Opponent#stats()", failure);
    }
  }
}
