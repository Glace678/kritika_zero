// 【职责】给组队面板和进本检查组装队员档案。
// 【输入输出】读取在线会话、角色档案与战力计算结果，生成原有队员视图。
// 【不变量】面板展示值和实际进本资格用途不同，不能混成同一个条件。
// 【修改入口】更动字段时同时核对队伍快照、生命状态与进本条件。
package org.jfzr.party;

import java.util.Map;
import java.util.function.Function;
import org.jfzr.data.dao.CharacterDao;
import org.jfzr.game.GameContext;
import org.jfzr.game.StageCombatPowerCalculator;
import org.jfzr.party.PartyModels.MemberProfile;
import org.jfzr.session.Session;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** Character data, live vitals and combat power used by the existing party entry and display paths. */
final class PartyMemberProfiles {
  private static final Logger log = LoggerFactory.getLogger(PartyRuntimeService.class);

  private PartyMemberProfiles() {}

  static long combatPower(GameContext ctx, Session session) {
    if (session == null || session.characterId() <= 0) {
      return 0L;
    }
    try {
      CharacterDao.Character character = ctx.characters().findById(session.characterId());
      if (character == null) {
        return 0L;
      }
      Map<String, Double> stats = session.actorStatusValues();
      String classCode = ctx.classCodeOf(character.classId());
      if (stats == null || stats.isEmpty()) {
        var snapshot = ctx.equipment().snapshot(character.id());
        stats = ctx.playerStatuses().calculate(classCode, character.level(), snapshot).values();
      }
      float power = new StageCombatPowerCalculator(ctx.database())
          .calculate(classCode, character.level(), stats);
      return Float.isFinite(power) && power >= 0.0F ? (long) power : 0L;
    } catch (RuntimeException failure) {
      log.warn("[party-maze] combat power lookup failed char={}: {}",
          session.characterId(), failure.getMessage());
      return 0L;
    }
  }

  static Function<Session, MemberProfile> resolver(GameContext ctx) {
    CharacterDao characters = ctx.characters();
    return session -> resolveContextProfile(characters, session);
  }

  private static MemberProfile resolveContextProfile(CharacterDao characters, Session session) {
    if (session == null) {
      return null;
    }
    CharacterDao.Character ch = findCharacter(characters, session.characterId());
    String name = PartyState.fallbackDisplayName(session);
    int classType = 1;
    int level = 1;
    if (ch != null) {
      if (ch.name() != null && !ch.name().isBlank()) {
        name = ch.name();
      }
      if (ch.classId() > 0) {
        classType = ch.classId();
      }
      if (ch.level() > 0) {
        level = ch.level();
      }
    }
    Map<String, Double> stats = session.actorStatusValues();
    long maxHp = positiveLong(stats.get("MaxHp"), 1000L);
    long hp = resolveCurrentVital(session.combatPlayerHp(), maxHp);
    int maxMp = positiveInt(stats.get("MaxMp"), 500);
    int mp = (int) resolveCurrentVital(session.combatPlayerMp(), maxMp);
    long dps = nonNegativeLong(stats.get("VillageDps"), nonNegativeLong(stats.get("Dps"), 0L));
    int tierAttackPower = nonNegativeInt(stats.get("TierAttackPower"), 0);
    int overPower = nonNegativeInt(stats.get("OverPower"), 0);
    int fatigue = nonNegativeInt(stats.get("Fatigue"), 0);
    int benefitType = nonNegativeInt(stats.get("BenefitType"), 0);
    boolean isOvercome = stats.getOrDefault("IsOvercome", 0.0) > 0.0;
    return new MemberProfile(
        name, classType, level, hp, maxHp, mp, maxMp, dps,
        tierAttackPower, overPower, fatigue, benefitType, isOvercome);
  }

  static CharacterDao.Character findCharacter(CharacterDao characters, int charId) {
    if (characters == null || charId <= 0) {
      return null;
    }
    try {
      return characters.findById(charId);
    } catch (RuntimeException ex) {
      log.warn("Failed to resolve character profile for charId={}", charId, ex);
      return null;
    }
  }

  private static long resolveCurrentVital(double current, long max) {
    if (!Double.isFinite(current) || current < 0.0) {
      return max;
    }
    return Math.max(0L, Math.min(max, Math.round(current)));
  }

  private static long positiveLong(Double value, long fallback) {
    if (value == null || !Double.isFinite(value) || value <= 0.0) {
      return fallback;
    }
    return Math.max(1L, Math.round(value));
  }

  private static int positiveInt(Double value, int fallback) {
    long parsed = positiveLong(value, fallback);
    return parsed > Integer.MAX_VALUE ? Integer.MAX_VALUE : (int) parsed;
  }

  private static long nonNegativeLong(Double value, long fallback) {
    if (value == null || !Double.isFinite(value) || value < 0.0) {
      return fallback;
    }
    return Math.round(value);
  }

  private static int nonNegativeInt(Double value, int fallback) {
    long parsed = nonNegativeLong(value, fallback);
    return parsed > Integer.MAX_VALUE ? Integer.MAX_VALUE : (int) parsed;
  }
}
