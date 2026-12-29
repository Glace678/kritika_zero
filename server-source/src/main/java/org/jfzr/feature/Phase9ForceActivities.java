// 【模块职责】力量方块的解锁、激活、变更及本地强化。
// 【上下游】由 Phase9Endgame 正常入口传递已确定的角色与事务；不修改协议或表。
// 【不变量】沿用现有写通道、价格、时钟和奖励条件；不向客户端委托判定。
// 【修改指南】同一业务在本文件内完成；新增情形先核合法来源及原有行为。
package org.jfzr.feature;

import static org.jfzr.feature.Phase9Endgame.*;

import java.sql.*;
import java.util.*;
import org.jfzr.data.Database;
import org.jfzr.protocol.OpcodeHash;

public final class Phase9ForceActivities {
  public static final Set<Integer> SUPPORTED_OPCODES = Set.of(0xD652, 0x1192, 0x389B, 0xE6AA, 0x1259);

  public record ForceEntryState(int key, int opt, int saved, int cube) {}

  public record CubeState(int slot, int grade, int locked, String statName, float statValue) {}

  public record ForceSnapshot(List<ForceEntryState> forces, List<CubeState> cubes,
      Map<Integer, Integer> toleranceLevels, Map<String, Double> aggregatedStats) {}

  private Phase9ForceActivities() {}

  public static boolean supports(int opcode) {
    return SUPPORTED_OPCODES.contains(opcode);
  }

  static void unlock(Phase9Endgame ctx, int hash) throws Exception {
    var entry = ctx.forces().resolve(hash);
    ctx.write(connection -> {
      int step = entry.stage();
      Phase9Endgame.require(
          Phase9Endgame.one(connection, "SELECT level FROM game_character WHERE id=?", ctx.who)
          >= step * 5);
      if (step > 1) {
        Phase9Endgame.require(one(connection, "SELECT count(*) FROM p9_force WHERE owner=? AND k=?",
                                  ctx.who, OpcodeHash.hash("Force0" + (step - 1)))
            == 1);
      }

      int inserted = exec(
          connection, "INSERT OR IGNORE INTO p9_force(owner,k) VALUES(?,?)", ctx.who, entry.key());
      if (inserted == 1 && entry.cost() > 0) {
        ctx.gold(connection, -entry.cost());
      }

      return inserted;
    });
  }

  static void activate(Phase9Endgame ctx, int hash, int cube) throws Exception {
    Phase9Endgame.require(cube >= 0 && cube < 5);
    int key = ctx.forces().resolve(hash).key();
    ctx.write(connection -> {
      exec(connection, "UPDATE p9_force SET cube=-1 WHERE owner=? AND cube=?", ctx.who, cube);
      Phase9Endgame.require(
          exec(connection, "UPDATE p9_force SET cube=? WHERE owner=? AND k=?", cube, ctx.who, key)
          == 1);
      return true;
    });
  }

  static void change(Phase9Endgame ctx, int hash, int opt) throws Exception {
    change(ctx, hash, opt, new Phase9ResponseData());
  }

  static void change(Phase9Endgame ctx, int hash, int opt, Phase9ResponseData out) throws Exception {
    var catalog = ctx.forces();
    var entry = catalog.resolve(hash);
    var option = catalog.resolve(entry, opt);
    ctx.write(connection -> {
      Phase9Endgame.require(
          exec(connection, "UPDATE p9_force SET opt=? WHERE owner=? AND k=? AND cube>=0",
              OpcodeHash.hash(option.id()), ctx.who, entry.key())
          == 1);
      catalog.roll(connection, ctx.who, entry, option, out);
      return true;
    });
  }

  static void save(Phase9Endgame ctx, int hash) throws Exception {
    int key = ctx.forces().resolve(hash).key();
    ctx.write(connection -> {
      Phase9Endgame.require(
          exec(connection,
              "UPDATE p9_force SET saved=opt WHERE owner=? AND k=? AND cube>=0 AND opt<>0", ctx.who,
              key)
          == 1);
      exec(connection, "UPDATE p9_force_stats SET applied=pending WHERE owner=? AND k=?", ctx.who,
          key);
      return true;
    });
  }

  static int enhance(Phase9Endgame ctx, int type) throws Exception {
    Phase9Endgame.require(type >= 0 && type < 4);
    return ctx.write(connection -> {
      Phase9Endgame.require(Phase9Endgame.one(connection,
                                "SELECT count(*) FROM p9_force WHERE owner=? AND cube>=0", ctx.who)
          > 0);
      exec(connection, "INSERT OR IGNORE INTO p9_tolerance VALUES(?,?,0)", ctx.who, type);
      int lvl =
          (int) one(connection, "SELECT lvl FROM p9_tolerance WHERE owner=? AND k=?", ctx.who, type);
      Phase9Endgame.require(lvl < 15);
      int cost = 1 + lvl / 5;
      String wallet = "SELECT n FROM p9_goods WHERE owner=? AND item=?";
      long essence = one(connection, wallet, ctx.who, "P9_Essence");
      ctx.consume(connection, "P9_Essence", cost);
      int changed = exec(connection, "UPDATE p9_tolerance SET lvl=lvl+1 WHERE owner=? AND k=?", ctx.who, type);
      if (changed != 1 || one(connection, "SELECT lvl FROM p9_tolerance WHERE owner=? AND k=?", ctx.who, type) != lvl + 1
          || one(connection, wallet, ctx.who, "P9_Essence") != essence - cost) {
        throw new SQLException("Force resistance enhancement did not persist its level and material cost");
      }
      return lvl + 1;
    });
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
    try (Connection conn = db.open()) {
      List<ForceEntryState> forces = readForces(conn, characterId);
      List<CubeState> cubes = readCubes(conn, characterId);
      Map<Integer, Integer> tol = readTolerance(conn, characterId);
      Map<String, Double> stats = aggregateStats(conn, characterId, cubes, tol);
      return new ForceSnapshot(forces, cubes, tol, stats);
    }
  }

  private static List<ForceEntryState> readForces(Connection conn, long owner) throws SQLException {
    if (!tableExists(conn, "p9_force")) {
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
    if (!tableExists(conn, "p9_cubes")) {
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
    if (!tableExists(conn, "p9_tolerance")) {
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

  private static Map<String, Double> aggregateStats(Connection conn, long owner,
      List<CubeState> cubes, Map<Integer, Integer> tol) throws SQLException {
    Map<String, Double> totals = new TreeMap<>();
    addAppliedStats(conn, owner, totals);
    for (CubeState cube : cubes) {
      if (!cube.statName().isBlank() && cube.statValue() != 0.0f) {
        totals.merge("cube." + cube.statName(), (double) cube.statValue(), Double::sum);
      }
    }
    tol.forEach((type, lvl) -> {
      if (lvl > 0) {
        totals.merge("tolerance." + type, (double) lvl, Double::sum);
      }
    });
    return Map.copyOf(totals);
  }

  private static void addAppliedStats(Connection connection, long owner, Map<String, Double> totals)
      throws SQLException {
    if (!tableExists(connection, "p9_force_stats")) {
      return;
    }
    String sql = "SELECT name,coalesce(sum(applied),0) FROM p9_force_stats WHERE owner=? GROUP BY name";
    try (PreparedStatement query = connection.prepareStatement(sql)) {
      query.setLong(1, owner);
      try (ResultSet rows = query.executeQuery()) {
        mergeAppliedRows(rows, totals);
      }
    }
  }

  private static void mergeAppliedRows(ResultSet rows, Map<String, Double> totals) throws SQLException {
    while (rows.next()) {
      double value = rows.getDouble(2);
      if (value != 0.0) {
        totals.merge(rows.getString(1), value, Double::sum);
      }
    }
  }

  private static boolean tableExists(Connection conn, String table) throws SQLException {
    String sql = "SELECT count(*) FROM sqlite_master WHERE type='table' AND name=?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setString(1, table);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() && rs.getInt(1) == 1;
      }
    }
  }
}
