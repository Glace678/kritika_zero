// 【模块职责】本机自有匿名练习的保存与持久重开，不使用玩家角色库。
// 【上下游】PracticeTimeConsole 提交冻结的 DLR 与投影；SQLite 独立文件返回完整原始记录。
// 【线程模型与不变量】单工作线程写入；一次事务完成容量核对、保存和原始字节复核。
// 【复核】真实本机控制台保存/拒绝/再次保存及重开测试，不等同原版3D实机。
package org.jfzr.feature.dojo;

import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.*;
import java.util.HexFormat;
import org.jfzr.pvp.arena.PracticeDlrTape;
import org.jfzr.feature.WriteTxn;

// 此独立 SQLite 只接本机匿名双席练习；不使用服务端角色库或现存登录帐号。
final class PracticeGhostStore implements AutoCloseable {
  private static final int APP = 0x50314748;
  private final Connection db;

  PracticeGhostStore(Path directory) throws Exception {
    Path dir = directory.toRealPath();
    Path file = dir.resolve("p18_practice_ghosts.sqlite");
    if (!Files.isDirectory(dir) || Files.isSymbolicLink(file)) {
      throw new IllegalArgumentException("ordinary dedicated ghost directory required");
    }
    boolean existing = Files.exists(file);
    if (existing && !Files.isRegularFile(file)) {
      throw new IllegalArgumentException("ordinary practice catalog required");
    }
    db = DriverManager.getConnection("jdbc:sqlite:" + file);
    try (var s = db.createStatement()) {
      if (existing
          && (number(s, "PRAGMA application_id") != APP || number(s, "PRAGMA user_version") != 1)) {
        throw new SQLException("not this offline ghost catalog");
      }
      if (!existing) {
        s.execute("PRAGMA application_id=" + APP);
        s.execute("PRAGMA user_version=1");
        s.execute(
            "CREATE TABLE p18_ghost_tapes(label TEXT PRIMARY KEY,first_tick INTEGER NOT"
                + " NULL,last_tick INTEGER NOT NULL,dlr BLOB NOT NULL,projection BLOB NOT"
                + " NULL,sha256 TEXT NOT NULL,projection_sha256 TEXT NOT NULL,created_utc TEXT NOT"
                + " NULL DEFAULT CURRENT_TIMESTAMP)");
      }
    } catch (Exception e) {
      db.close();
      throw e;
    }
  }

  private static int number(Statement s, String query) throws SQLException {
    try (var r = s.executeQuery(query)) {
      return r.next() ? r.getInt(1) : -1;
    }
  }

  static String hash(byte[] data) {
    try {
      return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(data));
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException("JDK SHA-256 unavailable", e);
    }
  }

  static String label(String value) {
    if (value == null || !value.matches("[\\p{L}0-9_-]{1,32}")) {
      throw new IllegalArgumentException("use a 1..32 character local ghost name");
    }
    return value;
  }

  String save(String name, PracticeDlrTape tape) throws SQLException {
    String key = label(name);
    byte[] dlr = tape.dlr();
    byte[] projection = tape.projection();
    String sha = hash(dlr);
    String projectionSha = hash(projection);
    try (var transaction = new WriteTxn(db)) {
      requireAvailableSlot();
      writeTape(key, tape, dlr, projection, sha, projectionSha);
      verifySavedTape(key, tape, dlr, projection, sha, projectionSha);
      transaction.commit();
    }
    return sha;
  }

  private void requireAvailableSlot() throws SQLException {
    try (var statement = db.createStatement()) {
      if (number(statement, "SELECT count(*) FROM p18_ghost_tapes") >= 96) {
        throw new SQLException("local gallery is full; no existing tapes were replaced");
      }
    }
  }

  private void writeTape(String name, PracticeDlrTape tape, byte[] dlr, byte[] projection,
      String sha, String projectionSha) throws SQLException {
    String sql = """
        INSERT INTO p18_ghost_tapes(label,first_tick,last_tick,dlr,projection,sha256,projection_sha256)
        VALUES(?,?,?,?,?,?,?)
        """;
    try (var statement = db.prepareStatement(sql)) {
      bindTape(statement, name, tape, dlr, projection, sha, projectionSha);
      if (statement.executeUpdate() != 1) {
        throw new SQLException("practice ghost was not written");
      }
    }
  }

  private void verifySavedTape(String name, PracticeDlrTape tape, byte[] dlr, byte[] projection,
      String sha, String projectionSha) throws SQLException {
    String sql = """
        SELECT count(*) FROM p18_ghost_tapes WHERE label=? AND first_tick=? AND last_tick=?
        AND dlr=? AND projection=? AND sha256=? AND projection_sha256=?
        """;
    try (var statement = db.prepareStatement(sql)) {
      bindTape(statement, name, tape, dlr, projection, sha, projectionSha);
      try (var row = statement.executeQuery()) {
        if (!row.next() || row.getInt(1) != 1) {
          throw new SQLException("practice ghost was not persisted");
        }
      }
    }
  }

  private static void bindTape(PreparedStatement statement, String name, PracticeDlrTape tape,
      byte[] dlr, byte[] projection, String sha, String projectionSha) throws SQLException {
    statement.setString(1, name);
    statement.setInt(2, tape.first());
    statement.setInt(3, tape.last());
    statement.setBytes(4, dlr);
    statement.setBytes(5, projection);
    statement.setString(6, sha);
    statement.setString(7, projectionSha);
  }

  PracticeDlrTape load(String name) throws SQLException {
    try (var s =
        db.prepareStatement(
            "SELECT first_tick,last_tick,dlr,projection,sha256,projection_sha256 FROM"
                + " p18_ghost_tapes WHERE label=? AND length(dlr) BETWEEN 32 AND 20000 AND"
                + " length(projection) BETWEEN 40 AND 24000")) {
      s.setString(1, label(name));
      try (var r = s.executeQuery()) {
        if (!r.next()) {
          throw new SQLException("requested practice ghost not available");
        }
        int a = r.getInt(1), b = r.getInt(2);
        byte[] dlr = r.getBytes(3), xy = r.getBytes(4);
        if (a < 1
            || b < a
            || b - a >= 600
            || xy.length != (b - a + 1) * 40
            || !hash(dlr).equals(r.getString(5))
            || !hash(xy).equals(r.getString(6))) {
          throw new SQLException("original local ghost record differs");
        }
        return new PracticeDlrTape(a, b, dlr, xy);
      }
    }
  }

  public void close() throws SQLException {
    db.close();
  }
}
