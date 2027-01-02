/* 【模块职责】验证 StageMonsterRoster 变身路径的同形态拦截与塔层/单刷倍率重施语义。
 * 【上游入口与下游输出】通过 StageCombatState.applyMonsterTransform 校验 monsterHealth、opponents 与 transformedForm。
 * 【线程模型与不变量】单内嵌频道离线验证，使用临时 SQLite 数据库与合成塔层/单刷规则，不依赖私有资产或实时端口。
 * 【安全修改指南（供人类与轻量 AI 阅读）】变更 StageMonsterRoster 变身或倍率逻辑后执行本回归，核对塔层/单刷缩放、同形态拦截与普通副本比例继承。
 */

package org.jfzr.protocol;

import io.netty.channel.embedded.EmbeddedChannel;
import java.io.IOException;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.jfzr.combat.ChaosTower;
import org.jfzr.combat.DamageFormulaEngine;
import org.jfzr.combat.NpcCombatStatsResolver;
import org.jfzr.data.Database;
import org.jfzr.feature.SoloRaidDirector;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

public final class StageMonsterTransformScalingRegression {
  private static final int BOSS_SERIAL = 900101;
  private static final String BOSS_PHASE_1 = "Boss_Phase1";
  private static final String BOSS_PHASE_2 = "Boss_Phase2";
  private static final String BOSS_TINY = "Boss_Tiny";
  private static final String BOSS_UNLISTED = "Boss_Unlisted";
  private static final long BASE_HP_1 = 100_000L;
  private static final long BASE_HP_2 = 120_000L;
  private static final long BASE_HP_TINY = 100L;
  private static final double BASE_ATK_1 = 400.0;
  private static final double BASE_ATK_2 = 500.0;
  private static final double TOWER_HP_SCALE = 10.0;
  private static final double TOWER_ATK_SCALE = 2.5;
  private static final double TOWER_REDUCTION = 0.65;
  private static final int TOWER_LEVEL = 70;

  private static int checks;

  public static void main(String[] args) throws Exception {
    Path tempDir = Files.createTempDirectory("stage-transform-scaling-");
    try (Database db = new Database(tempDir.resolve("test.db").toString())) {
      verifyTowerSameFormBlocked(db);
      verifyTowerCrossFormPreservesScaling(db);
      verifySoloRaidCrossFormPreservesScaling(db);
      verifyFallbackHpAppliesScaling();
      verifyOrdinaryDungeonProportionalHpAndFloor(db);
      verifyDestroyedAndDeadRejected(db);
      verifyTowerHpOverflowThrowsWithoutMutation(db);
    } finally {
      deleteRecursively(tempDir);
    }
    System.out.println("STAGE_MONSTER_TRANSFORM_SCALING passed=true checks=" + checks);
  }

  private static void verifyTowerSameFormBlocked(Database db) throws Exception {
    EmbeddedChannel channel = new EmbeddedChannel();
    try {
      StageCombatState room = newTowerRoom(channel, db, "tower-same-form", 1_000_000.0);
      boolean applied = room.applyMonsterTransform(BOSS_SERIAL, BOSS_PHASE_1, BASE_HP_1, 50);
      require(!applied, "Chaos Tower same-form self-transform must return false");
      requireClose(room.monsterHealth.maximum(BOSS_SERIAL), 1_000_000.0, "Tower maxHp preserved");
      requireClose(room.monsterHealth.remaining(BOSS_SERIAL), 1_000_000.0, "Tower curHp preserved");
      StageMonsterRoster.Opponent opponent = room.roster.opponents.get(BOSS_SERIAL);
      require(opponent != null && BOSS_PHASE_1.equals(opponent.npcId()), "Opponent form unchanged");
      require(opponent.stats().maxHp() == 1_000_000L, "Opponent maxHp unchanged");
      requireClose(opponent.stats().actor().stats().get("AttackPower"), 1_000.0, "Attack unchanged");
      requireClose(
          opponent.stats().actor().stats().get("DamageMinusRate"),
          TOWER_REDUCTION,
          "DamageMinusRate unchanged");
      require(room.transformedForm(BOSS_SERIAL) == null, "transformedForm remains null");
    } finally {
      channel.finishAndReleaseAll();
    }
  }

  private static void verifyTowerCrossFormPreservesScaling(Database db) throws Exception {
    EmbeddedChannel channel = new EmbeddedChannel();
    try {
      StageCombatState room = newTowerRoom(channel, db, "tower-cross-form", 500_000.0);
      boolean applied = room.applyMonsterTransform(BOSS_SERIAL, BOSS_PHASE_2, BASE_HP_2, 50);
      require(applied, "Chaos Tower legal cross-form transform must succeed");
      requireClose(room.monsterHealth.maximum(BOSS_SERIAL), 1_200_000.0, "Scaled target maxHp");
      requireClose(room.monsterHealth.remaining(BOSS_SERIAL), 600_000.0, "50% HP carried over");
      StageMonsterRoster.Opponent opponent = room.roster.opponents.get(BOSS_SERIAL);
      require(opponent != null && BOSS_PHASE_2.equals(opponent.npcId()), "Opponent updated");
      require(opponent.stats().maxHp() == 1_200_000L, "Opponent stats maxHp aligned");
      require(opponent.stats().actor().level() == TOWER_LEVEL, "Tower level applied");
      requireClose(
          opponent.stats().actor().stats().get("AttackPower"),
          BASE_ATK_2 * TOWER_ATK_SCALE,
          "Tower AttackPower scaled");
      requireClose(
          opponent.stats().actor().stats().get("DamageMinusRate"),
          TOWER_REDUCTION,
          "Tower DamageMinusRate applied");
      require(BOSS_PHASE_2.equals(room.transformedForm(BOSS_SERIAL)), "transformedForm recorded");

      boolean repeated = room.applyMonsterTransform(BOSS_SERIAL, BOSS_PHASE_2, BASE_HP_2, 50);
      require(!repeated, "Repeated transform into current form must be blocked");
    } finally {
      channel.finishAndReleaseAll();
    }
  }

  private static void verifySoloRaidCrossFormPreservesScaling(Database db) throws Exception {
    EmbeddedChannel channel = new EmbeddedChannel();
    try {
      SoloRaidDirector.Rule raid = new SoloRaidDirector.Rule("RgRd01", 1, 4, 300);
      StageCombatState room = newRoom(channel, db, "solo-raid-cross-form");
      room.soloRaid = raid;
      long initialMax = Math.max(1L, Math.round(BASE_HP_1 * raid.hpScale()));
      bindBoss(room, BOSS_PHASE_1, initialMax, initialMax / 2.0, BASE_ATK_1 * raid.attackScale(), 0.0, 60);

      boolean applied = room.applyMonsterTransform(BOSS_SERIAL, BOSS_PHASE_2, BASE_HP_2, 60);
      require(applied, "Solo raid cross-form transform must succeed");
      long expectedMax = Math.max(1L, Math.round(BASE_HP_2 * raid.hpScale()));
      double expectedCur = Math.max(1.0, Math.round(expectedMax * ((initialMax / 2.0) / initialMax)));
      requireClose(room.monsterHealth.maximum(BOSS_SERIAL), (double) expectedMax, "Solo raid maxHp");
      requireClose(room.monsterHealth.remaining(BOSS_SERIAL), expectedCur, "Solo raid curHp");
      StageMonsterRoster.Opponent opponent = room.roster.opponents.get(BOSS_SERIAL);
      require(opponent != null && BOSS_PHASE_2.equals(opponent.npcId()), "Solo raid opponent updated");
      require(opponent.stats().maxHp() == expectedMax, "Solo raid opponent maxHp aligned");
      requireClose(
          opponent.stats().actor().stats().get("AttackPower"),
          BASE_ATK_2 * raid.attackScale(),
          "Solo raid AttackPower scaled");
    } finally {
      channel.finishAndReleaseAll();
    }
  }

  private static void verifyFallbackHpAppliesScaling() throws Exception {
    EmbeddedChannel channel = new EmbeddedChannel();
    try {
      Session towerSession = new Session("fallback-tower", channel, Stage.GAME);
      StageCombatState towerRoom = towerSession.stageRoom().combat();
      towerRoom.tower(newSyntheticTower(TOWER_ATK_SCALE, TOWER_HP_SCALE, TOWER_REDUCTION, TOWER_LEVEL));
      bindBoss(towerRoom, BOSS_PHASE_1, 1_000_000L, 1_000_000.0, 1_000.0, TOWER_REDUCTION, TOWER_LEVEL);

      boolean towerApplied =
          towerRoom.applyMonsterTransform(BOSS_SERIAL, BOSS_UNLISTED, (double) BASE_HP_1, 50);
      require(towerApplied, "Fallback transform in tower must succeed");
      requireClose(
          towerRoom.monsterHealth.maximum(BOSS_SERIAL),
          1_000_000.0,
          "Fallback profileMaxHp must apply tower HP multiplier");
      boolean towerRepeat =
          towerRoom.applyMonsterTransform(BOSS_SERIAL, BOSS_UNLISTED, (double) BASE_HP_1, 50);
      require(!towerRepeat, "Fallback same-form repeat must be blocked via transformedForms");

      Session raidSession = new Session("fallback-raid", channel, Stage.GAME);
      StageCombatState raidRoom = raidSession.stageRoom().combat();
      SoloRaidDirector.Rule raid = new SoloRaidDirector.Rule("RgRd01", 1, 4, 300);
      raidRoom.soloRaid = raid;
      bindBoss(raidRoom, BOSS_PHASE_1, 30_000L, 30_000.0, 300.0, 0.0, 60);

      boolean raidApplied =
          raidRoom.applyMonsterTransform(BOSS_SERIAL, BOSS_UNLISTED, (double) BASE_HP_1, 60);
      require(raidApplied, "Fallback transform in solo raid must succeed");
      long expectedRaidHp = Math.max(1L, Math.round(BASE_HP_1 * raid.hpScale()));
      requireClose(
          raidRoom.monsterHealth.maximum(BOSS_SERIAL),
          (double) expectedRaidHp,
          "Fallback profileMaxHp must apply soloRaid HP multiplier");
    } finally {
      channel.finishAndReleaseAll();
    }
  }

  private static void verifyOrdinaryDungeonProportionalHpAndFloor(Database db) throws Exception {
    EmbeddedChannel channel = new EmbeddedChannel();
    try {
      StageCombatState room = newRoom(channel, db, "ordinary-dungeon");
      bindBoss(room, BOSS_PHASE_1, BASE_HP_1, 50_000.0, BASE_ATK_1, 0.0, 50);

      boolean applied = room.applyMonsterTransform(BOSS_SERIAL, BOSS_PHASE_2, BASE_HP_2, 50);
      require(applied, "Ordinary dungeon cross-form transform must succeed");
      requireClose(room.monsterHealth.maximum(BOSS_SERIAL), 120_000.0, "Ordinary target maxHp");
      requireClose(room.monsterHealth.remaining(BOSS_SERIAL), 60_000.0, "Ordinary 50% HP carry-over");

      room.monsterHealth.setRemaining(BOSS_SERIAL, 1.0);
      boolean tinyApplied = room.applyMonsterTransform(BOSS_SERIAL, BOSS_TINY, BASE_HP_TINY, 50);
      require(tinyApplied, "Transform to tiny HP form must succeed");
      requireClose(room.monsterHealth.maximum(BOSS_SERIAL), 100.0, "Tiny target maxHp");
      requireClose(room.monsterHealth.remaining(BOSS_SERIAL), 1.0, "Minimum remaining HP floor is 1.0");
    } finally {
      channel.finishAndReleaseAll();
    }
  }

  private static void verifyDestroyedAndDeadRejected(Database db) throws Exception {
    EmbeddedChannel channel = new EmbeddedChannel();
    try {
      StageCombatState destroyedRoom = newRoom(channel, db, "destroyed-monster");
      bindBoss(destroyedRoom, BOSS_PHASE_1, BASE_HP_1, 50_000.0, BASE_ATK_1, 0.0, 50);
      destroyedRoom.roster.destroyed.put(BOSS_SERIAL, Boolean.TRUE);
      require(
          !destroyedRoom.applyMonsterTransform(BOSS_SERIAL, BOSS_PHASE_2, BASE_HP_2, 50),
          "Destroyed monster transform must be rejected");

      StageCombatState deadRoom = newRoom(channel, db, "dead-monster");
      deadRoom.monsterHealth.setMaximum(BOSS_SERIAL, (double) BASE_HP_1);
      deadRoom.monsterHealth.setRemaining(BOSS_SERIAL, 0.0);
      require(
          !deadRoom.applyMonsterTransform(BOSS_SERIAL, BOSS_PHASE_2, BASE_HP_2, 50),
          "Non-alive monster transform must be rejected");
    } finally {
      channel.finishAndReleaseAll();
    }
  }

  private static void verifyTowerHpOverflowThrowsWithoutMutation(Database db) throws Exception {
    EmbeddedChannel channel = new EmbeddedChannel();
    try {
      StageCombatState room = newRoom(channel, db, "tower-hp-overflow");
      room.tower(newSyntheticTower(TOWER_ATK_SCALE, Double.POSITIVE_INFINITY, TOWER_REDUCTION, TOWER_LEVEL));
      bindBoss(room, BOSS_PHASE_1, 1_000_000L, 1_000_000.0, 1_000.0, TOWER_REDUCTION, TOWER_LEVEL);

      boolean threw = false;
      try {
        room.applyMonsterTransform(BOSS_SERIAL, BOSS_PHASE_2, BASE_HP_2, 50);
      } catch (IllegalArgumentException expected) {
        threw = "Tower HP overflow".equals(expected.getMessage());
      }
      require(threw, "Non-finite tower HP scaling must throw Tower HP overflow");
      requireClose(room.monsterHealth.maximum(BOSS_SERIAL), 1_000_000.0, "Overflow leaves maxHp intact");
      require(room.transformedForm(BOSS_SERIAL) == null, "Overflow leaves transformedForm intact");
      require(
          BOSS_PHASE_1.equals(room.roster.opponents.get(BOSS_SERIAL).npcId()),
          "Overflow leaves opponent intact");
    } finally {
      channel.finishAndReleaseAll();
    }
  }

  private static StageCombatState newTowerRoom(
      EmbeddedChannel channel, Database db, String sessionId, double currentHp) throws Exception {
    StageCombatState room = newRoom(channel, db, sessionId);
    room.tower(newSyntheticTower(TOWER_ATK_SCALE, TOWER_HP_SCALE, TOWER_REDUCTION, TOWER_LEVEL));
    bindBoss(
        room,
        BOSS_PHASE_1,
        1_000_000L,
        currentHp,
        BASE_ATK_1 * TOWER_ATK_SCALE,
        TOWER_REDUCTION,
        TOWER_LEVEL);
    return room;
  }

  private static StageCombatState newRoom(EmbeddedChannel channel, Database db, String sessionId)
      throws Exception {
    Session session = new Session(sessionId, channel, Stage.GAME);
    StageCombatState room = session.stageRoom().combat();
    room.formulas = newSyntheticResolver(db);
    return room;
  }

  private static void bindBoss(
      StageCombatState room,
      String npcId,
      long maxHp,
      double currentHp,
      double attackPower,
      double reduction,
      int level) {
    DamageFormulaEngine.Actor actor =
        new DamageFormulaEngine.Actor(
            level,
            false,
            "BOSS",
            Map.of("AttackPower", attackPower, "DamageMinusRate", reduction));
    room.roster.opponents.put(
        BOSS_SERIAL,
        new StageMonsterRoster.Opponent(npcId, new NpcCombatStatsResolver.Stats(maxHp, actor)));
    room.sectors.alive.put(BOSS_SERIAL, Boolean.TRUE);
    room.monsterHealth.setMaximum(BOSS_SERIAL, (double) maxHp);
    room.monsterHealth.setRemaining(BOSS_SERIAL, currentHp);
  }

  @SuppressWarnings("unchecked")
  private static NpcCombatStatsResolver newSyntheticResolver(Database db) throws Exception {
    NpcCombatStatsResolver resolver = new NpcCombatStatsResolver(db, null, 50, "NORMAL");
    Field knownField = NpcCombatStatsResolver.class.getDeclaredField("known");
    knownField.setAccessible(true);
    Map<String, Optional<NpcCombatStatsResolver.Stats>> known =
        (Map<String, Optional<NpcCombatStatsResolver.Stats>>) knownField.get(resolver);
    known.put(BOSS_PHASE_1, Optional.of(baseStats(BASE_HP_1, BASE_ATK_1, 50)));
    known.put(BOSS_PHASE_2, Optional.of(baseStats(BASE_HP_2, BASE_ATK_2, 50)));
    known.put(BOSS_TINY, Optional.of(baseStats(BASE_HP_TINY, 50.0, 50)));
    return resolver;
  }

  private static NpcCombatStatsResolver.Stats baseStats(long maxHp, double attackPower, int level) {
    DamageFormulaEngine.Actor actor =
        new DamageFormulaEngine.Actor(
            level, false, "BOSS", Map.of("AttackPower", attackPower, "Armor", 100.0));
    return new NpcCombatStatsResolver.Stats(maxHp, actor);
  }

  private static ChaosTower newSyntheticTower(
      double attackScale, double hpScale, double reduction, int level) throws Exception {
    ChaosTower.Floor floor = new ChaosTower.Floor(attackScale, hpScale, reduction, "");
    ChaosTower.Plan plan = new ChaosTower.Plan(level, List.of(), Map.of(1, List.of(floor)), null, Map.of());
    Constructor<ChaosTower> ctor =
        ChaosTower.class.getDeclaredConstructor(List.class, List.class, int.class, ChaosTower.Plan.class);
    ctor.setAccessible(true);
    return ctor.newInstance(List.of(floor), List.of(), level, plan);
  }

  private static void deleteRecursively(Path root) throws IOException {
    if (root == null || !Files.exists(root)) {
      return;
    }
    try (var walk = Files.walk(root)) {
      walk.sorted((a, b) -> b.compareTo(a))
          .forEach(
              path -> {
                try {
                  Files.deleteIfExists(path);
                } catch (IOException ignored) {
                  // best-effort temp cleanup
                }
              });
    }
  }

  private static void require(boolean condition, String message) {
    checks++;
    if (!condition) {
      throw new AssertionError(message);
    }
  }

  private static void requireClose(double actual, double expected, String message) {
    require(
        Math.abs(actual - expected) <= 1e-6,
        message + " expected=" + expected + " actual=" + actual);
  }
}
