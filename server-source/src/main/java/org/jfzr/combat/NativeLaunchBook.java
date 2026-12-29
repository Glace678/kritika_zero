// 【模块职责】在单机原始投射表中区分基础发射与带条件的刻印投射，避免把关联表顺序当作命中次序。
// 【上游入口与下游输出】启动时读取静态投影和独立动作、投射 SDB；SkillCast 仅对已学角色的普通副本应用。
// 【线程模型与不变量】每个 GameContext 一份不可变索引。校验不完整、跨库、跨资源、非单机或非普通图保持原路径。
// 【安全修改指南（供人类与轻量 AI 阅读）】不改 XML 的每段倍率和命中预算，不给未证明的刻印、连发或推挤附加伤害。
package org.jfzr.combat;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import org.jfzr.data.Database;
import org.jfzr.protocol.ItemHash;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

public final class NativeLaunchBook {
  private static final org.slf4j.Logger LOG = org.slf4j.LoggerFactory.getLogger(NativeLaunchBook.class);
  private static final String CANDIDATES = """
      WITH variants AS (
        SELECT SkillIds, count(*) AS total FROM Projectile
         WHERE SkillIds IS NOT NULL AND AttackPowerRate IS NOT NULL
         GROUP BY SkillIds HAVING min(instr('_'||coalesce(Id,'')||'_', '_Imprinting_'))>0)
      SELECT s.Id, k.ClassType, k.ActionListId, v.total, s.SkillDetailInfo_MinLevelToLearn, s.SkillDetailInfo_LearnInterval
        FROM Skill s JOIN variants v ON v.SkillIds=s.Id JOIN ClassInfo k ON k.Id=s.OwnerClassType
       WHERE s.SkillType='ACTIVE' AND s.Id=s.ActionListInfo_StartActionId
         AND CAST(s.SkillDetailInfo_AttackNum AS INTEGER)=v.total
       ORDER BY s.Id LIMIT 257
      """;
  private static final String VARIANTS = """
      SELECT Id, AttackPowerRate, Type FROM Projectile WHERE SkillIds=? AND AttackPowerRate IS NOT NULL
       ORDER BY src_file,CAST(_ordinal AS INTEGER),row_id LIMIT 257
      """;
  private static final String TOOLTIP = """
      SELECT p.Id, i.SkillLevelRange, p.IgnoreTotalAttackPowerRate, p.AttackNum
        FROM CreateProjectileInfo i JOIN CreateProjectileIds p
          ON p._parent_table='CreateProjectileInfo' AND p._parent_row_id=CAST(i.row_id AS TEXT)
        JOIN SkillTooltipInfo t ON t.row_id=i._parent_row_id AND i._parent_table='SkillTooltipInfo'
       WHERE t.Id=i.SkillId AND i.SkillId=? AND coalesce(p.IgnoreTotalAttackPowerRate,'false')<>'true'
       LIMIT 2
      """;
  private static final String ELIGIBILITY = """
      SELECT c.class_id, c.level FROM game_character c JOIN account a ON a.id=c.account_id
       WHERE c.id=? AND c.account_id=? AND a.login=? AND c.delete_at IS NULL
         AND EXISTS (SELECT 1 FROM StageInfo WHERE Id=? GROUP BY Id
           HAVING count(*)=1 AND max(StageType)='STAGE' AND max(coalesce(IsPractice,'false'))='false'
              AND max(coalesce(Practice_Enable,'false'))='false')
      """;

  private record Rule(int owner, long minLevel, long step, List<Double> rates, NativeLaunchClock clock) {}

  private final Database source;
  private final Path root;
  private final Map<String, Rule> verified;
  private final PracticeDoubleSlash.Preflight practice;

  private NativeLaunchBook(
      Database db, Path path, Map<String, Rule> entries, PracticeDoubleSlash.Preflight preflight) {
    source = db;
    root = path;
    verified = Map.copyOf(entries);
    practice = preflight;
  }

  public static NativeLaunchBook load(Database db, Path resources) {
    Path path = resources.toAbsolutePath().normalize();
    PracticeDoubleSlash.Preflight preflight = PracticeDoubleSlash.prepare(db, path);
    if (db.solo().enabled()) {
      try {
        Path folder = path.resolve("Common/Database/Sdb");
        if (!Files.exists(folder)) {
          folder = path.resolveSibling("kritika_test/resource/Common/Database/Sdb");
        }
        if (Files.isDirectory(folder)) {
          return new NativeLaunchBook(db, path, compile(db, path, folder), preflight);
        }
      } catch (Exception unavailable) {
        LOG.warn("[base-launch] unavailable projection: {}", unavailable.getClass().getSimpleName());
      }
    }
    return new NativeLaunchBook(db, path, Map.of(), preflight);
  }

  boolean practiceRequested(Database db, Path resources, Session owner, Integer hash) {
    return practice.enabled() && source == db
        && root.equals(resources.toAbsolutePath().normalize()) && PracticeDoubleSlash.matches(owner, hash);
  }

  public boolean verifiedPracticeTimeline() {
    return practice.result() != null;
  }

  PracticeDoubleSlash.Verified practiceDoubleSlash() {
    return practice.result();
  }

  private static Map<String, Rule> compile(Database db, Path path, Path folder) throws Exception {
    var entries = new HashMap<String, Rule>();
    var visited = new HashSet<String>();
    int total = 0;
    try (var conn = db.open();
        var query = conn.prepareStatement(CANDIDATES);
        var rows = query.executeQuery()) {
      while (rows.next()) {
        require(++total <= 256);
        String name = rows.getString(1);
        if (!visited.add(name)) {
          entries.remove(name);
          continue;
        }
        try {
          entries.put(name, read(conn, rows, path, folder, name));
        } catch (Exception inconsistent) {
          LOG.warn("[base-launch] discarded inconsistent row: {}", inconsistent.getClass().getSimpleName());
        }
      }
    }
    LOG.info("[base-launch] verified {} of {} candidate rows", entries.size(), total);
    return entries;
  }

  private static Rule read(Connection conn, ResultSet row, Path path, Path folder, String name) throws Exception {
    var def = SkillCast.load(path).get(ItemHash.of(name));
    require(def != null && def.id().equals(name) && def.hits() == row.getInt(4));
    int owner = Integer.parseInt(row.getString(2));
    int minimum = Integer.parseInt(row.getString(5));
    int step = Integer.parseInt(row.getString(6));
    require(owner > 0 && minimum > 0 && step >= 0);
    verifyTooltip(conn, name);
    String actor = row.getString(3);
    var body = BlessingSdb.read(folder, "ActionList", actor + name);
    var shots = NativeLaunchSdb.direct(body, name);
    require(shots.containsKey(name));
    var primary = verifyPrimary(conn, folder, name, 100);
    var clock = NativeLaunchClock.from(primary, shots.get(name), def.hits());
    for (String id : shots.keySet()) {
      if (!id.equals(name)) {
        verifyPrimary(conn, folder, id, 0);
      }
    }
    var rates = variants(conn, folder, name);
    require(rates.size() == def.hits());
    return new Rule(owner, minimum, step, rates, clock);
  }

  private static void verifyTooltip(Connection conn, String name) throws SQLException {
    try (var query = conn.prepareStatement(TOOLTIP)) {
      query.setString(1, name);
      try (var rows = query.executeQuery()) {
        require(rows.next() && name.equals(rows.getString(1)) && "(-1, -1)".equals(rows.getString(2)));
        String ignore = rows.getString(3);
        require((ignore == null || ignore.equals("false")) && rows.getString(4) == null && !rows.next());
      }
    }
  }

  private static NativeShotProfile verifyPrimary(Connection conn, Path folder, String id, int rate)
      throws Exception {
    var body = BlessingSdb.read(folder, "ProjectileList", id);
    var profile = NativeShotProfile.decode(body, ItemHash.of(id));
    NativeLaunchSdb.attack(body, id, rate, null);
    var sql = """
        SELECT AttackPowerRate, Type, SkillIds, Speed, Duration, coalesce(ReHitInterval, Duration) IntervalSeconds,
               coalesce(MaxReHitCount, '1') PulseCount, TimeToLive, ActionListId, DefaultActionId,
               Collision_Type, Collision_Value
          FROM Projectile WHERE Id=? LIMIT 2
        """;
    try (var query = conn.prepareStatement(sql)) {
      query.setString(1, id);
      try (var rows = query.executeQuery()) {
        require(rows.next() && Integer.parseInt(rows.getString(1)) == rate);
        require("ATTACK".equals(rows.getString(2)) && rows.getString(3) == null);
        NativeLaunchClock.verify(rows, profile);
        require(!rows.next());
      }
    }
    return profile;
  }

  NativeLaunchClock unitClock(String name, Session actor) {
    var rule = verified.get(name);
    if (rule == null) {
      return null;
    }
    double speed = actor.actorStatusValues().getOrDefault("AttackSpeed", Double.NaN);
    if (!Double.isFinite(speed) || speed <= 0.0d) {
      return null;
    }
    return rule.clock().scaled(speed);
  }

  private static List<Double> variants(Connection conn, Path folder, String skill) throws Exception {
    var seen = new HashSet<String>();
    var rates = new ArrayList<Double>();
    try (var query = conn.prepareStatement(VARIANTS)) {
      query.setString(1, skill);
      try (var rows = query.executeQuery()) {
        while (rows.next()) {
          String id = rows.getString(1);
          int value = Integer.parseInt(rows.getString(2));
          require(value > 0 && "ATTACK".equals(rows.getString(3)) && seen.add(id));
          require((id + "_").contains("_Imprinting_") && seen.size() <= 256);
          NativeLaunchSdb.attack(BlessingSdb.read(folder, "ProjectileList", id), id, value, skill);
          rates.add((double) value);
        }
      }
    }
    return List.copyOf(rates);
  }

  private static boolean matchesBaseRates(
      Rule rule, SkillCast.Definition def, List<Double> rates) {
    return rates != null
        && (rates.isEmpty() || (rule.rates().equals(rates) && rates.size() == def.hits()));
  }

  boolean useBase(Database db, Path resources, Connection connection, Session actor,
      SkillCast.Definition def, int level, List<Double> rates) throws SQLException {
    Rule rule = verified.get(def.id());
    if (rule == null || source != db || !db.solo().enabled()
        || !root.equals(resources.toAbsolutePath().normalize())
        || actor.stage() != Stage.GAME || actor.villageEntry()
        || !matchesBaseRates(rule, def, rates) || level < 1 || level > def.max()) {
      return false;
    }
    try (var check = connection.prepareStatement(ELIGIBILITY)) {
      check.setInt(1, actor.characterId());
      check.setLong(2, actor.accountId());
      check.setString(3, actor.account());
      check.setString(4, actor.currentStage());
      try (var rows = check.executeQuery()) {
        return rows.next() && rows.getInt(1) == rule.owner()
            && rows.getInt(2) >= rule.minLevel() + (level - 1L) * rule.step() && !rows.next();
      }
    }
  }

  private static void require(boolean condition) {
    if (!condition) {
      throw new IllegalArgumentException("Non-unique or inconsistent base launch");
    }
  }
}
