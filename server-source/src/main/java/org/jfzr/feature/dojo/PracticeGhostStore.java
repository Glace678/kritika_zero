package org.jfzr.feature.dojo;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.*;
import java.util.HexFormat;
import java.util.zip.CRC32;
import org.jfzr.pvp.arena.DuelTimeline;
import org.jfzr.pvp.arena.PracticeDlrTape;

// 此独立 SQLite 只接本机匿名双席练习；不使用服务端角色库或现存登录帐号。
final class PracticeGhostStore implements AutoCloseable {
  private static final int APP = 0x50314748;
  private static final int DLR1_MAGIC = 0x31524c44;
  private static final int DLR1_HEADER_BYTES = 32;
  private static final int MAX_DLR_BYTES = 20000;
  private static final int MAX_FRAMES = 600;
  private static final String CORRUPT_RECORD = "original local ghost record differs";
  final Connection db;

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
    String uri = file.toAbsolutePath().toUri().toASCIIString();
    db = DriverManager.getConnection("jdbc:sqlite:" + uri);
    try (var s = db.createStatement()) {
      s.execute("PRAGMA trusted_schema=OFF");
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

  private static void validateDlr1(byte[] dlr, int firstTick, int lastTick) throws SQLException {
    if (dlr == null || dlr.length < DLR1_HEADER_BYTES || dlr.length > MAX_DLR_BYTES) {
      throw new SQLException(CORRUPT_RECORD);
    }
    var buf = ByteBuffer.wrap(dlr).order(ByteOrder.LITTLE_ENDIAN);
    int magic = buf.getInt();
    int declaredBytes = buf.getInt();
    int end = buf.getInt();
    int count = buf.getInt();
    int base = buf.getInt();
    int history = buf.getInt();
    int warm = buf.getInt();
    int headerCrc = buf.getInt();
    long expectedBytes =
        32L + (long) history * DuelTimeline.BYTES + ((long) count + warm) * 20L;
    if (magic != DLR1_MAGIC
        || declaredBytes != dlr.length
        || end != lastTick
        || count != lastTick - firstTick + 1
        || base < 0
        || history < 1
        || history > 10
        || warm < 0
        || expectedBytes != dlr.length) {
      throw new SQLException(CORRUPT_RECORD);
    }
    var crc = new CRC32();
    crc.update(dlr, 0, 28);
    crc.update(dlr, 32, dlr.length - 32);
    if ((int) crc.getValue() != headerCrc) {
      throw new SQLException(CORRUPT_RECORD);
    }
  }

  private static void validateProjection(byte[] projection, int frameCount) throws SQLException {
    if (frameCount < 1
        || frameCount > MAX_FRAMES
        || projection == null
        || projection.length != (long) frameCount * PracticeDlrTape.TRACK_BYTES) {
      throw new SQLException(CORRUPT_RECORD);
    }
    var buf = ByteBuffer.wrap(projection).order(ByteOrder.LITTLE_ENDIAN);
    for (int i = 0; i < frameCount; i++) {
      double leftX = buf.getDouble();
      double leftZ = buf.getDouble();
      double rightX = buf.getDouble();
      double rightZ = buf.getDouble();
      int leftHp = buf.getInt();
      int rightHp = buf.getInt();
      if (!Double.isFinite(leftX)
          || !Double.isFinite(leftZ)
          || !Double.isFinite(rightX)
          || !Double.isFinite(rightZ)
          || leftHp < 0
          || rightHp < 0) {
        throw new SQLException(CORRUPT_RECORD);
      }
    }
  }

  String save(String name, PracticeDlrTape t) throws SQLException {
    name = label(name);
    if (t == null
        || t.first() < 1
        || t.last() < t.first()
        || t.last() - t.first() >= MAX_FRAMES) {
      throw new SQLException(CORRUPT_RECORD);
    }
    validateDlr1(t.dlr(), t.first(), t.last());
    validateProjection(t.projection(), t.last() - t.first() + 1);
    try (var s = db.createStatement()) {
      if (number(s, "SELECT count(*) FROM p18_ghost_tapes") >= 96) {
        throw new SQLException("local gallery is full; no existing tapes were replaced");
      }
    }
    String sha = hash(t.dlr());
    try (var s =
        db.prepareStatement(
            "INSERT INTO"
                + " p18_ghost_tapes(label,first_tick,last_tick,dlr,projection,sha256,projection_sha256)"
                + " VALUES(?,?,?,?,?,?,?)")) {
      s.setString(1, name);
      s.setInt(2, t.first());
      s.setInt(3, t.last());
      s.setBytes(4, t.dlr());
      s.setBytes(5, t.projection());
      s.setString(6, sha);
      s.setString(7, hash(t.projection()));
      s.executeUpdate();
    }
    return sha;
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
            || b - a >= MAX_FRAMES
            || dlr == null
            || xy == null
            || xy.length != (b - a + 1) * PracticeDlrTape.TRACK_BYTES
            || !hash(dlr).equals(r.getString(5))
            || !hash(xy).equals(r.getString(6))) {
          throw new SQLException(CORRUPT_RECORD);
        }
        validateDlr1(dlr, a, b);
        validateProjection(xy, b - a + 1);
        return new PracticeDlrTape(a, b, dlr, xy);
      }
    }
  }

  public void close() throws SQLException {
    db.close();
  }
}
