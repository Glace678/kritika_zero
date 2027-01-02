// 【模块职责】力量方块的解锁、激活、变更及本地强化。
// 【上下游】由 Phase9Endgame 正常入口传递已确定的角色与事务；不修改协议或表。
// 【不变量】沿用现有写通道、价格、时钟和奖励条件；不向客户端委托判定。
// 【修改指南】同一业务在本文件内完成；新增情形先核合法来源及原有行为。
package org.jfzr.feature;

import static org.jfzr.feature.Phase9Endgame.*;

import java.sql.*;
import java.util.*;
import java.util.concurrent.ThreadLocalRandom;
import java.util.function.IntSupplier;
import org.jfzr.data.Database;
import org.jfzr.economy.TradeModels;
import org.jfzr.protocol.OpcodeHash;

/**
 * 力量方块核心玩法服务。
 * - CLEAN_ROOM_XML：方块目录链（Force01~Force07）、解锁金币、词条上限与缩放、最大魔方槽位数（5）均取自
 *   Phase9ForceCatalog；协议操作码固定为 0x1259/0xD652/0x1192/0xE6AA/0x389B。
 * - CUSTOM：无 XML 配置时的阶梯等级门槛（stage*5）、暂存槽清空双槽状态机、耐受强化金币/材料/保底曲线
 *   （保底计数复用 p9_traits，键前缀 force_pity:，不改动数据库迁移文件）。
 */
public final class Phase9ForceActivities {
  public static final Set<Integer> SUPPORTED_OPCODES = Set.of(0xD652, 0x1192, 0x389B, 0xE6AA, 0x1259);
  /** CUSTOM：耐受强化类型数量（0..3）与满级上限（15）。 */
  public static final int TOLERANCE_TYPE_COUNT = 4;
  public static final int MAX_TOLERANCE_LEVEL = 15;
  private static final int BPS_SCALE = 10_000;
  private static final String PITY_KEY_PREFIX = "force_pity:";
  /** CUSTOM：耐受强化类型 0..3 对应的 DefaultStatusData 原生标准属性键名。 */
  private static final List<String> TOLERANCE_STATUS_KEYS =
      List.of("Resist_Fire", "Resist_Ice", "Resist_Elec", "Resist_Dark");

  public record ForceEntryState(int key, int opt, int saved, int cube) {}

  public record CubeState(int slot, int grade, int locked, String statName, float statValue) {}

  public record EnhanceOutcome(int level, boolean upgraded) {}

  public record ForceSnapshot(List<ForceEntryState> forces, List<CubeState> cubes,
      Map<Integer, Integer> toleranceLevels, Map<String, Double> aggregatedStats) {}

  private Phase9ForceActivities() {}

  public static boolean supports(int opcode) {
    return SUPPORTED_OPCODES.contains(opcode);
  }

  /** CUSTOM：按当前强化等级计算所需 P9_Essence 数量。 */
  public static int enhanceEssenceCost(int level) {
    Phase9Endgame.require(level >= 0 && level < MAX_TOLERANCE_LEVEL);
    return 1 + level / 5;
  }

  /** CUSTOM：按当前强化等级计算所需金币数量。 */
  public static long enhanceGoldCost(int level) {
    Phase9Endgame.require(level >= 0 && level < MAX_TOLERANCE_LEVEL);
    return (level + 1L) * 100L;
  }

  /** CUSTOM：按当前强化等级返回基础成功率（万分比）。lvl<5 为 100% 必成。 */
  public static int enhanceSuccessRateBps(int level) {
    Phase9Endgame.require(level >= 0 && level < MAX_TOLERANCE_LEVEL);
    if (level < 5) {
      return BPS_SCALE;
    }
    return level < 10 ? 6_000 : 3_500;
  }

  /** CUSTOM：按当前强化等级返回保底必成次数阈值。 */
  public static int enhancePityThreshold(int level) {
    Phase9Endgame.require(level >= 0 && level < MAX_TOLERANCE_LEVEL);
    if (level < 5) {
      return 1;
    }
    return level < 10 ? 3 : 5;
  }

  public static void unlock(Phase9Endgame ctx, int hash) throws Exception {
    var entry = ctx.forces().resolve(hash);
    ctx.write(connection -> {
      int step = entry.stage();
      Phase9Endgame.require(
          Phase9Endgame.one(connection, "SELECT level FROM game_character WHERE id=?", ctx.who)
              >= entry.requiredLevel());
      if (step > 1) {
        Phase9Endgame.require(
            one(connection, "SELECT count(*) FROM p9_force WHERE owner=? AND k=?",
                ctx.who, OpcodeHash.hash("Force0" + (step - 1)))
                == 1);
      }

      int inserted = exec(
          connection, "INSERT OR IGNORE INTO p9_force(owner,k) VALUES(?,?)", ctx.who, entry.key());
      if (inserted == 1) {
        if (entry.cost() > 0) {
          ctx.gold(connection, -entry.cost());
        }
        if (entry.unlockMaterialCount() > 0) {
          ctx.consume(connection, entry.unlockMaterial(), entry.unlockMaterialCount());
        }
      }
      return inserted;
    });
  }

  public static void activate(Phase9Endgame ctx, int hash, int cube) throws Exception {
    var catalog = ctx.forces();
    Phase9Endgame.require(cube >= 0 && cube < catalog.maxCubeCount());
    int key = catalog.resolve(hash).key();
    ctx.write(connection -> {
      bindCubeInTxn(connection, ctx.who, key, cube);
      return true;
    });
  }

  static void bindCubeInTxn(Connection connection, long owner, int key, int cube)
      throws SQLException {
    Phase9Endgame.require(
        one(connection, "SELECT count(*) FROM p9_force WHERE owner=? AND k=?", owner, key) == 1);
    Integer displacedKey = findDisplacedForce(connection, owner, cube, key);
    if (displacedKey != null) {
      exec(connection, "UPDATE p9_force SET cube=-1,opt=0 WHERE owner=? AND k=?", owner,
          displacedKey);
      clearPendingStats(connection, owner, displacedKey);
    }
    Phase9Endgame.require(
        exec(connection, "UPDATE p9_force SET cube=? WHERE owner=? AND k=?", cube, owner, key)
            == 1);
  }

  static void ensureCubeBoundInTxn(Connection connection, long owner, int cube)
      throws SQLException {
    ensureCubeBoundInTxn(connection, owner, cube, null);
  }

  static void ensureCubeBoundInTxn(
      Connection connection, long owner, int cube, Phase9ForceCatalog catalog)
      throws SQLException {
    if (one(connection, "SELECT count(*) FROM p9_force WHERE owner=? AND cube=?", owner, cube)
        > 0) {
      return;
    }
    Integer idleKey = selectFirstUnboundForceKey(connection, owner, catalog);
    if (idleKey == null) {
      return;
    }
    bindCubeInTxn(connection, owner, idleKey, cube);
  }

  private static Integer selectFirstUnboundForceKey(
      Connection connection, long owner, Phase9ForceCatalog catalog) throws SQLException {
    String sql = "SELECT k FROM p9_force WHERE owner=? AND cube<0 ORDER BY k";
    Integer bestKey = null;
    int bestStage = Integer.MAX_VALUE;
    try (PreparedStatement ps = connection.prepareStatement(sql)) {
      ps.setLong(1, owner);
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          int key = rs.getInt(1);
          int stage = resolveForceStage(key, catalog);
          if (bestKey == null || stage < bestStage) {
            bestKey = key;
            bestStage = stage;
          }
        }
      }
    }
    return bestKey;
  }

  private static int resolveForceStage(int key, Phase9ForceCatalog catalog) {
    if (catalog != null) {
      Phase9ForceCatalog.Force force = catalog.findByKey(key);
      if (force != null) {
        return force.stage();
      }
    }
    for (int stage = 1; stage <= 7; stage++) {
      if ((int) OpcodeHash.hash("Force0" + stage) == key) {
        return stage;
      }
    }
    return Integer.MAX_VALUE;
  }

  public static void change(Phase9Endgame ctx, int hash, int opt) throws Exception {
    change(ctx, hash, opt, new Phase9ResponseData());
  }

  static void change(Phase9Endgame ctx, int hash, int opt, Phase9ResponseData out) throws Exception {
    var catalog = ctx.forces();
    var entry = catalog.resolve(hash);
    var option = catalog.resolve(entry, opt);
    ctx.write(connection -> {
      // 洗练双槽状态机：先校验方块已解锁并同事务扣减消耗，再写入暂存槽 opt 与 pending，不改 saved/applied。
      Phase9Endgame.require(
          exec(connection, "UPDATE p9_force SET opt=? WHERE owner=? AND k=?",
              OpcodeHash.hash(option.id()), ctx.who, entry.key())
              == 1);
      if (option.goldCost() > 0) {
        ctx.gold(connection, -option.goldCost());
      }
      if (option.materialCount() > 0) {
        ctx.consume(connection, option.materialItem(), option.materialCount());
      }
      catalog.roll(connection, ctx.who, entry, option, out);
      return true;
    });
  }

  public static void save(Phase9Endgame ctx, int hash) throws Exception {
    int key = ctx.forces().resolve(hash).key();
    ctx.write(connection -> {
      // CUSTOM：确认保留时禁止在无暂存词条（opt==0）下直接覆盖，确认后必须清空暂存槽 opt=0。
      Phase9Endgame.require(
          exec(connection,
              "UPDATE p9_force SET saved=opt,opt=0 WHERE owner=? AND k=? AND opt<>0",
              ctx.who, key)
              == 1);
      exec(connection, "UPDATE p9_force_stats SET applied=pending WHERE owner=? AND k=?", ctx.who,
          key);
      exec(connection, "DELETE FROM p9_force_stats WHERE owner=? AND k=? AND applied<=0", ctx.who,
          key);
      return true;
    });
  }

  /** CUSTOM：放弃本次洗练暂存词条，清空暂存槽 opt=0 与 pending 候选值，保留原有已确认词条。 */
  public static void discard(Phase9Endgame ctx, int hash) throws Exception {
    int key = ctx.forces().resolve(hash).key();
    ctx.write(connection -> {
      Phase9Endgame.require(
          exec(connection,
              "UPDATE p9_force SET opt=0 WHERE owner=? AND k=? AND opt<>0",
              ctx.who, key)
              == 1);
      clearPendingStats(connection, ctx.who, key);
      return true;
    });
  }

  private static Integer findDisplacedForce(Connection connection, long owner, int cube, int key)
      throws SQLException {
    String sql = "SELECT k FROM p9_force WHERE owner=? AND cube=? AND k<>?";
    try (PreparedStatement ps = connection.prepareStatement(sql)) {
      ps.setLong(1, owner);
      ps.setInt(2, cube);
      ps.setInt(3, key);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : null;
      }
    }
  }

  private static void clearPendingStats(Connection connection, long owner, int forceKey)
      throws SQLException {
    exec(connection, "DELETE FROM p9_force_stats WHERE owner=? AND k=? AND applied=0", owner,
        forceKey);
    exec(connection, "UPDATE p9_force_stats SET pending=applied WHERE owner=? AND k=?", owner,
        forceKey);
  }

  public static int enhance(Phase9Endgame ctx, int type) throws Exception {
    return enhanceDetail(ctx, type).level();
  }

  /** 支持确定性随机数注入的强化入口，便于回归测试覆盖成功、失败保底累计与保底触发路径。 */
  public static int enhance(Phase9Endgame ctx, int type, IntSupplier rollBps) throws Exception {
    return enhanceDetail(ctx, type, rollBps).level();
  }

  public static EnhanceOutcome enhanceDetail(Phase9Endgame ctx, int type) throws Exception {
    return enhanceDetail(ctx, type, () -> ThreadLocalRandom.current().nextInt(BPS_SCALE));
  }

  public static EnhanceOutcome enhanceDetail(Phase9Endgame ctx, int type, IntSupplier rollBps)
      throws Exception {
    Phase9Endgame.require(type >= 0 && type < TOLERANCE_TYPE_COUNT && rollBps != null);
    return ctx.write(connection -> {
      Phase9Endgame.require(Phase9Endgame.one(connection,
          "SELECT count(*) FROM p9_force WHERE owner=? AND cube>=0", ctx.who) > 0);
      exec(connection, "INSERT OR IGNORE INTO p9_tolerance VALUES(?,?,0)", ctx.who, type);
      int lvl =
          (int) one(connection, "SELECT lvl FROM p9_tolerance WHERE owner=? AND k=?", ctx.who, type);
      Phase9Endgame.require(lvl >= 0 && lvl < MAX_TOLERANCE_LEVEL);
      ctx.gold(connection, -enhanceGoldCost(lvl));
      ctx.consume(connection, "P9_Essence", enhanceEssenceCost(lvl));
      return applyEnhanceOutcome(connection, ctx.who, type, lvl, rollBps);
    });
  }

  private static EnhanceOutcome applyEnhanceOutcome(
      Connection connection, long owner, int type, int lvl, IntSupplier rollBps) throws SQLException {
    String pityKey = PITY_KEY_PREFIX + type;
    int pity = readPity(connection, owner, pityKey);
    int threshold = enhancePityThreshold(lvl);
    int roll = rollBps.getAsInt();
    Phase9Endgame.require(roll >= 0 && roll < BPS_SCALE);
    boolean upgraded = (pity + 1 >= threshold) || (roll < enhanceSuccessRateBps(lvl));
    if (upgraded) {
      exec(connection, "UPDATE p9_tolerance SET lvl=lvl+1 WHERE owner=? AND k=?", owner, type);
      if (pity > 0) {
        writePity(connection, owner, pityKey, 0);
      }
      return new EnhanceOutcome(lvl + 1, true);
    }
    writePity(connection, owner, pityKey, pity + 1);
    return new EnhanceOutcome(lvl, false);
  }

  private static int readPity(Connection connection, long owner, String pityKey) throws SQLException {
    if (!TradeModels.tableExists(connection, "p9_traits")) {
      return 0;
    }
    return (int) one(connection,
        "SELECT coalesce(sum(v),0) FROM p9_traits WHERE owner=? AND k=?", owner, pityKey);
  }

  private static void writePity(Connection connection, long owner, String pityKey, int value)
      throws SQLException {
    if (!TradeModels.tableExists(connection, "p9_traits")) {
      try (Statement st = connection.createStatement()) {
        st.execute(
            "CREATE TABLE IF NOT EXISTS p9_traits("
                + "owner INTEGER,k TEXT,v INTEGER NOT NULL CHECK(v>=0),PRIMARY KEY(owner,k))");
      }
    }
    exec(connection,
        "INSERT INTO p9_traits(owner,k,v) VALUES(?,?,?) ON CONFLICT(owner,k) DO UPDATE SET"
            + " v=excluded.v",
        owner, pityKey, value);
  }

  public static int dispatchOp(Phase9Endgame ctx, int opcode, int arg0, int arg1) throws Exception {
    if (!supports(opcode)) {
      throw new IllegalArgumentException(
          "Unsupported ForceSystem opcode: 0x" + Integer.toHexString(opcode));
    }
    return switch (opcode) {
      case 0x1259 -> {
        unlock(ctx, arg0);
        yield arg0;
      }
      case 0xD652 -> {
        activate(ctx, arg0, arg1);
        yield arg1;
      }
      case 0x1192 -> {
        change(ctx, arg0, arg1);
        yield arg1;
      }
      case 0xE6AA -> {
        save(ctx, arg0);
        yield arg0;
      }
      case 0x389B -> enhance(ctx, arg0);
      default -> throw new IllegalArgumentException("Unsupported ForceSystem opcode");
    };
  }

  public static ForceSnapshot querySnapshot(Database db, long characterId) throws SQLException {
    return querySnapshot(db, characterId, System.getProperty("jfzr.resourceRoot"));
  }

  /** 按静态目录（resourceRoot 可空）查询角色力量方块完整快照与已激活聚合属性加成。 */
  public static ForceSnapshot querySnapshot(Database db, long characterId, String resourceRoot)
      throws SQLException {
    Phase9ForceCatalog catalog =
        (resourceRoot == null || resourceRoot.isBlank()) ? null : Phase9ForceCatalog.from(resourceRoot);
    try (Connection conn = db.open()) {
      List<ForceEntryState> forces = readForces(conn, characterId);
      List<CubeState> cubes = readCubes(conn, characterId);
      Map<Integer, Integer> tol = readTolerance(conn, characterId);
      Map<String, Double> stats = aggregateStats(conn, characterId, forces, cubes, tol, catalog);
      return new ForceSnapshot(forces, cubes, tol, stats);
    }
  }

  /** 聚合查询角色所有已激活力量方块的总属性加成（回退默认 jfzr.resourceRoot）。 */
  public static Map<String, Double> aggregateActiveStats(Database db, long characterId)
      throws SQLException {
    return querySnapshot(db, characterId).aggregatedStats();
  }

  /** 聚合查询角色所有已激活力量方块的总属性加成（严格基于静态目录、强化等级与当前已确认词条，输出 DefaultStatusData 标准键名）。 */
  public static Map<String, Double> aggregateActiveStats(
      Database db, long characterId, String resourceRoot) throws SQLException {
    return querySnapshot(db, characterId, resourceRoot).aggregatedStats();
  }

  /** 旧键兼容入口（保留 cube.* 与 tolerance.* 前缀，供历史测试或外部工具对照）。 */
  public static Map<String, Double> aggregateActiveStatsLegacy(Database db, long characterId)
      throws SQLException {
    return aggregateActiveStatsLegacy(db, characterId, System.getProperty("jfzr.resourceRoot"));
  }

  /** 旧键兼容入口（保留 cube.* 与 tolerance.* 前缀）。 */
  public static Map<String, Double> aggregateActiveStatsLegacy(
      Database db, long characterId, String resourceRoot) throws SQLException {
    Phase9ForceCatalog catalog =
        (resourceRoot == null || resourceRoot.isBlank()) ? null : Phase9ForceCatalog.from(resourceRoot);
    try (Connection conn = db.open()) {
      List<ForceEntryState> forces = readForces(conn, characterId);
      List<CubeState> cubes = readCubes(conn, characterId);
      Map<Integer, Integer> tol = readTolerance(conn, characterId);
      return aggregateStats(conn, characterId, forces, cubes, tol, catalog, true);
    }
  }

  /** 查询角色各耐受强化类型的当前保底累计次数。 */
  public static Map<Integer, Integer> queryPityLevels(Database db, long characterId)
      throws SQLException {
    try (Connection conn = db.open()) {
      if (!TradeModels.tableExists(conn, "p9_traits")) {
        return Map.of();
      }
      Map<Integer, Integer> out = new TreeMap<>();
      for (int type = 0; type < TOLERANCE_TYPE_COUNT; type++) {
        int pity = readPity(conn, characterId, PITY_KEY_PREFIX + type);
        if (pity > 0) {
          out.put(type, pity);
        }
      }
      return Map.copyOf(out);
    }
  }

  private static List<ForceEntryState> readForces(Connection conn, long owner) throws SQLException {
    if (!TradeModels.tableExists(conn, "p9_force")) {
      return List.of();
    }
    String sql = "SELECT k,opt,saved,cube FROM p9_force WHERE owner=? ORDER BY k";
    List<ForceEntryState> out = new ArrayList<>();
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, owner);
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          out.add(new ForceEntryState(rs.getInt(1), rs.getInt(2), rs.getInt(3), rs.getInt(4)));
        }
      }
    }
    return List.copyOf(out);
  }

  private static List<CubeState> readCubes(Connection conn, long owner) throws SQLException {
    if (!TradeModels.tableExists(conn, "p9_cubes")) {
      return List.of();
    }
    String sql = "SELECT c.slot,c.grade,c.locked,coalesce(r.name,''),coalesce(r.value,0)"
        + " FROM p9_cubes c LEFT JOIN p9_cube_roll r ON r.owner=c.owner AND r.slot=c.slot"
        + " WHERE c.owner=? ORDER BY c.slot";
    List<CubeState> out = new ArrayList<>();
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, owner);
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          out.add(new CubeState(
              rs.getInt(1), rs.getInt(2), rs.getInt(3), rs.getString(4), rs.getFloat(5)));
        }
      }
    }
    return List.copyOf(out);
  }

  private static Map<Integer, Integer> readTolerance(Connection conn, long owner)
      throws SQLException {
    if (!TradeModels.tableExists(conn, "p9_tolerance")) {
      return Map.of();
    }
    String sql = "SELECT k,lvl FROM p9_tolerance WHERE owner=? ORDER BY k";
    Map<Integer, Integer> out = new TreeMap<>();
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, owner);
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          out.put(rs.getInt(1), rs.getInt(2));
        }
      }
    }
    return Map.copyOf(out);
  }

  private static Map<String, Double> aggregateStats(
      Connection conn,
      long owner,
      List<ForceEntryState> forces,
      List<CubeState> cubes,
      Map<Integer, Integer> tol,
      Phase9ForceCatalog catalog)
      throws SQLException {
    return aggregateStats(conn, owner, forces, cubes, tol, catalog, false);
  }

  private static Map<String, Double> aggregateStats(
      Connection conn,
      long owner,
      List<ForceEntryState> forces,
      List<CubeState> cubes,
      Map<Integer, Integer> tol,
      Phase9ForceCatalog catalog,
      boolean legacyKeys)
      throws SQLException {
    if (forces.isEmpty()) {
      return Map.of();
    }
    Map<String, Double> totals = new TreeMap<>();
    addActiveForceStats(conn, owner, catalog, totals);
    for (CubeState cube : cubes) {
      if (!cube.statName().isBlank() && cube.statValue() != 0.0f) {
        String key = legacyKeys ? ("cube." + cube.statName()) : normalizeCubeStatKey(cube.statName());
        totals.merge(key, (double) cube.statValue(), Double::sum);
      }
    }
    tol.forEach((type, lvl) -> {
      if (lvl > 0) {
        String key = legacyKeys ? ("tolerance." + type) : toleranceStatusKey(type);
        if (key != null) {
          totals.merge(key, (double) lvl, Double::sum);
        }
      }
    });
    return Map.copyOf(totals);
  }

  static String normalizeCubeStatKey(String statName) {
    return statName.startsWith("cube.") ? statName.substring(5) : statName;
  }

  static String toleranceStatusKey(int type) {
    return (type >= 0 && type < TOLERANCE_STATUS_KEYS.size())
        ? TOLERANCE_STATUS_KEYS.get(type)
        : null;
  }

  private static void addActiveForceStats(
      Connection conn, long owner, Phase9ForceCatalog catalog, Map<String, Double> totals)
      throws SQLException {
    if (!TradeModels.tableExists(conn, "p9_force_stats")) {
      return;
    }
    String sql =
        "SELECT s.k,s.name,s.applied FROM p9_force_stats s"
            + " INNER JOIN p9_force f ON f.owner=s.owner AND f.k=s.k"
            + " WHERE s.owner=?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, owner);
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          int forceKey = rs.getInt(1);
          String name = rs.getString(2);
          int applied = rs.getInt(3);
          if (applied <= 0) {
            continue;
          }
          Phase9ForceCatalog.Stat meta = catalog == null ? null : catalog.findStat(forceKey, name);
          if (meta == null && catalog != null && catalog.isXmlBacked()) {
            continue;
          }
          int bounded = meta == null ? applied : Math.min(applied, meta.cap());
          double scaled = meta == null ? bounded : bounded * meta.scale();
          if (scaled != 0.0) {
            totals.merge(name, scaled, Double::sum);
          }
        }
      }
    }
  }
}
