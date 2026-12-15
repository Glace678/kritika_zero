// 【模块职责】按房间等级、难度和怪物模板计算最大生命、攻防等属性。
// 【上游入口与下游输出】StageCombatState 和 ChaosTower 用服务端的怪物 ID 读取 Npc、NamedNpc 和种族修正，结果供战斗与韧性使用。
// 【线程模型与不变量】每个房间单独缓存；先关闭 SQLite 读连接，再读模型修正。固定血量不重复乘通用倍率。
// 【安全修改指南（供人类与轻量 AI 阅读）】调整 hitPoints 前区分固定等级和塔层强制等级，复跑 Phase4BalanceAndFeatureChecks、StageGaugeRegression。
package org.jfzr.combat;

import java.sql.*;
import java.util.*;
import org.jfzr.data.Database;

/**
 * Room-local cache. Only loads definitions for server-spawned enemies; no client-supplied NPC IDs.
 */
public final class NpcCombatStatsResolver {
  public record Stats(long maxHp, DamageFormulaEngine.Actor actor) {}

  private final Database database;
  private final FormulaTables tables;
  private final String difficulty;
  private final int stageLevel;
  private final boolean forcedLevel;
  private final org.jfzr.balance.SingleplayerBalanceProfile profile;
  private final Map<String, Optional<Stats>> known = new HashMap<>();

  public NpcCombatStatsResolver(
      Database db, FormulaTables formulaTables, int stageLevel, String difficulty) {
    this(
        db,
        formulaTables,
        stageLevel,
        difficulty,
        false,
        org.jfzr.balance.SingleplayerBalanceProfile.VANILLA);
  }

  public NpcCombatStatsResolver(
      Database db,
      FormulaTables formulaTables,
      int stageLevel,
      String difficulty,
      boolean forcedLevel) {
    this(
        db,
        formulaTables,
        stageLevel,
        difficulty,
        forcedLevel,
        org.jfzr.balance.SingleplayerBalanceProfile.VANILLA);
  }

  public NpcCombatStatsResolver(
      Database db,
      FormulaTables formulaTables,
      int stageLevel,
      String difficulty,
      boolean forcedLevel,
      org.jfzr.balance.SingleplayerBalanceProfile profile) {
    this.forcedLevel = forcedLevel;
    if (stageLevel < 1) {
      throw new IllegalArgumentException("Missing stage level");
    }

    this.database = Objects.requireNonNull(db);
    tables = formulaTables;
    this.stageLevel = stageLevel;
    this.difficulty = difficulty;
    this.profile = Objects.requireNonNull(profile);
  }

  public Optional<Stats> get(String id) {
    if (id == null || id.isBlank()) {
      return Optional.empty();
    }

    return known.computeIfAbsent(id, this::read);
  }

  private Optional<Stats> read(String id) {
    String sql =
        """
             SELECT n.ClassType,c.rank,n.Level,n.DeltaLevel,n.RaceId,
                    COALESCE(od.absolute_hp,d.absolute_hp) AS absolute,
                    COALESCE(od.hp_rate,d.hp_rate,1) AS hp_factor,
                    COALESCE(od.little_hp,d.little_hp,0) AS little,
                    COALESCE(r.hp_rate,1) AS race_hp, n.src_file, c.base,
                    (SELECT src_file FROM RaceInfo WHERE Id=n.RaceId ORDER BY row_id LIMIT 1) AS race_source, n.Unhitable
             FROM (
               SELECT n.row_id AS rid,n.Id AS base,n.Rank AS rank,0 AS priority
                 FROM Npc n WHERE n.Id=? AND COALESCE(n._parent_type,'')=''
               UNION ALL
               SELECT n.row_id,n.Id,COALESCE(NULLIF(a.Rank,''),n.Rank),1
                 FROM NamedNpc a JOIN Npc n ON n.Id=a.BaseNpcId AND COALESCE(n._parent_type,'')='' WHERE a.Id=?
               UNION ALL
               SELECT n.row_id,n.Id,n.Rank,2 FROM Npc n WHERE n.Id=?
             ) c JOIN Npc n ON n.row_id=c.rid
             LEFT JOIN npc_vital_default od ON od.npc_id=?
             LEFT JOIN npc_vital_default d ON d.npc_id=c.base
             LEFT JOIN npc_vital_race r ON r.race_id=n.RaceId ORDER BY c.priority,n.row_id LIMIT 1
             """;
    Definition source;
    try (Connection connection = database.open();
        PreparedStatement statement = connection.prepareStatement(sql)) {
      for (int i = 1; i <= 4; i++) {
        statement.setString(i, id);
      }

      try (ResultSet rows = statement.executeQuery()) {
        if (!rows.next() || "Destructibleobject".equals(rows.getString(5))) {
          return Optional.empty();
        }

        source =
            new Definition(
                rows.getString(1),
                rows.getString(2),
                rows.getInt(3),
                rows.getInt(4),
                rows.getString(5),
                rows.getDouble(6),
                rows.getDouble(7),
                rows.getBoolean(8),
                rows.getDouble(9),
                rows.getString(10),
                rows.getString(11),
                rows.getString(12),
                Boolean.parseBoolean(rows.getString(13)));
      }
    } catch (SQLException sqlFailure) {
      throw new IllegalStateException("Unable to read local NPC definition: " + id, sqlFailure);
    }

    // Never hold an SQLite read transaction over XML I/O or CPU-heavy first-use parsing.
    int level;
    if (forcedLevel) {
      level = stageLevel;
    } else {
      if (source.fixedLevel > 0) {
        level = source.fixedLevel;
      } else {
        level = Math.max(1, stageLevel + source.deltaLevel);
      }
    }

    String diffKey = forcedLevel ? "TOWER" : difficulty;
    double hp = hitPoints(source, level, diffKey);
    Map<String, Double> stats = combatStats(source, level, diffKey);
    if (!Double.isFinite(hp) || hp <= 0 || hp >= Long.MAX_VALUE) {
      throw new IllegalStateException("Invalid max HP: " + id);
    }

    return Optional.of(
        new Stats(
            Math.max(1, (long) hp),
            new DamageFormulaEngine.Actor(level, false, source.rank, stats)));
  }

  private Definition readDefinition(String id) {
    String sql =
        """
             WITH choices AS (
               SELECT n.row_id AS rid,n.Id AS base,n.Rank AS rank,0 AS priority
                 FROM Npc n WHERE n.Id=? AND COALESCE(n._parent_type,'')=''
               UNION ALL
               SELECT n.row_id,n.Id,COALESCE(NULLIF(a.Rank,''),n.Rank),1
                 FROM NamedNpc a JOIN Npc n ON n.Id=a.BaseNpcId AND COALESCE(n._parent_type,'')='' WHERE a.Id=?
               UNION ALL
               SELECT n.row_id,n.Id,n.Rank,2 FROM Npc n WHERE n.Id=?
             )
             SELECT n.ClassType,c.rank,n.Level,n.DeltaLevel,n.RaceId,
                    COALESCE(od.absolute_hp,d.absolute_hp) AS absolute,
                    COALESCE(od.hp_rate,d.hp_rate,1) AS hp_factor,
                    COALESCE(od.little_hp,d.little_hp,0) AS little,
                    COALESCE(r.hp_rate,1) AS race_hp, n.src_file, c.base,
                    (SELECT src_file FROM RaceInfo WHERE Id=n.RaceId ORDER BY row_id LIMIT 1) AS race_source, n.Unhitable
             FROM choices c JOIN Npc n ON n.row_id=c.rid
             LEFT JOIN npc_vital_default od ON od.npc_id=?
             LEFT JOIN npc_vital_default d ON d.npc_id=c.base
             LEFT JOIN npc_vital_race r ON r.race_id=n.RaceId ORDER BY c.priority,n.row_id LIMIT 1
             """;
    Definition source;
    try (Connection connection = database.open();
        PreparedStatement statement = connection.prepareStatement(sql)) {
      for (int i = 1; i <= 4; i++) {
        statement.setString(i, id);
      }

      try (ResultSet rows = statement.executeQuery()) {
        if (!rows.next() || "Destructibleobject".equals(rows.getString(5))) {
          return null;
        }

        source =
            new Definition(
                rows.getString(1),
                rows.getString(2),
                rows.getInt(3),
                rows.getInt(4),
                rows.getString(5),
                rows.getDouble(6),
                rows.getDouble(7),
                rows.getBoolean(8),
                rows.getDouble(9),
                rows.getString(10),
                rows.getString(11),
                rows.getString(12),
                Boolean.parseBoolean(rows.getString(13)));
      }
    } catch (SQLException sqlFailure) {
      throw new IllegalStateException("Unable to read local NPC definition: " + id, sqlFailure);
    }
    return source;
  }

  private double hitPoints(Definition source, int level, String diffKey) {
    double hp;
    if (source.absoluteHp > 0) {
      hp = source.absoluteHp;
    } else {
      hp =
          tables.npc("MaxHp", level, source.role, source.rank)
              * source.hpFactor
              * source.raceHp
              * (source.littleHp ? .25 : 1)
              * tables.factor(difficulty, "MaxHp")
              * profile.difficultyHpRate(diffKey);
    }
    return hp;
  }

  private Map<String, Double> combatStats(Definition source, int level, String diffKey) {
    var own = tables.modifiers.factors(source.npcFile, NativeNpcModifiers.Kind.NPC, source.baseId);
    var race = tables.modifiers.factors(source.raceFile, NativeNpcModifiers.Kind.RACE, source.race);
    Map<String, Double> stats = new HashMap<>();
    if (source.unhitable) {
      stats.put("Unhitable", 1d);
    }

    for (String stat :
        List.of(
            "AttackPower",
            "Armor",
            "HitRating",
            "CriticalRating",
            "EvadeCriticalRating",
            "DamageFloatingRange",
            "EvadeRating",
            "Resist_Fire",
            "Resist_Ice",
            "Resist_Elec",
            "Resist_Dark",
            "Resist_Poison")) {
      double val =
          tables.npc(stat, level, source.role, source.rank)
              * own.getOrDefault(stat, 1d)
              * race.getOrDefault(stat, 1d)
              * tables.factor(difficulty, stat);
      if ("AttackPower".equals(stat)) {
        val *= profile.difficultyAttackRate(diffKey);
      }

      stats.put(stat, val);
    }
    return stats;
  }

  private record Definition(
      String role,
      String rank,
      int fixedLevel,
      int deltaLevel,
      String race,
      double absoluteHp,
      double hpFactor,
      boolean littleHp,
      double raceHp,
      String npcFile,
      String baseId,
      String raceFile,
      boolean unhitable) {}
}
