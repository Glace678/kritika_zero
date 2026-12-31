package org.jfzr.feature.dojo;

import static org.jfzr.feature.dojo.PracticeGhostTapeFormat.CORRUPT_RECORD;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.*;
import java.util.HexFormat;
import org.jfzr.pvp.arena.PracticeDlrTape;

// 此独立 SQLite 只接本机匿名双席练习；不使用服务端角色库或现存登录帐号。
final class PracticeGhostStore implements AutoCloseable {
  private static final int APP = 0x50314748;
  private static final int MAX_GALLERY = 96;
  private static final String GALLERY_FULL = "local gallery is full; no existing tapes were replaced";
  private static final String META_DOMAIN = "p18_ghost_meta_v1\0";
  private static final String CREATE_TAPES_SQL =
      "CREATE TABLE p18_ghost_tapes(label TEXT PRIMARY KEY,first_tick INTEGER NOT"
          + " NULL,last_tick INTEGER NOT NULL,dlr BLOB NOT NULL,projection BLOB NOT"
          + " NULL,sha256 TEXT NOT NULL,projection_sha256 TEXT NOT NULL,created_utc TEXT NOT"
          + " NULL DEFAULT CURRENT_TIMESTAMP)";
  private static final String CREATE_META_SQL =
      "CREATE TABLE IF NOT EXISTS p18_ghost_meta(label TEXT PRIMARY KEY,row_sha256 TEXT NOT NULL)";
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
      s.execute("PRAGMA busy_timeout=5000");
      if (existing
          && (number(s, "PRAGMA application_id") != APP || number(s, "PRAGMA user_version") != 1)) {
        throw new SQLException("not this offline ghost catalog");
      }
      if (!existing) {
        s.execute("PRAGMA application_id=" + APP);
        s.execute("PRAGMA user_version=1");
        s.execute(CREATE_TAPES_SQL);
        s.execute(CREATE_META_SQL);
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

  private static String metadataDigest(
      String name, int firstTick, int lastTick, String dlrSha, String projectionSha) {
    try {
      var digest = MessageDigest.getInstance("SHA-256");
      digest.update(META_DOMAIN.getBytes(StandardCharsets.UTF_8));
      updateLengthPrefixed(digest, name);
      updateInt(digest, firstTick);
      updateInt(digest, lastTick);
      updateLengthPrefixed(digest, dlrSha);
      updateLengthPrefixed(digest, projectionSha);
      return HexFormat.of().formatHex(digest.digest());
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException("JDK SHA-256 unavailable", e);
    }
  }

  private static void updateLengthPrefixed(MessageDigest digest, String text) {
    byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
    updateInt(digest, bytes.length);
    digest.update(bytes);
  }

  private static void updateInt(MessageDigest digest, int value) {
    var buf = ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(value);
    digest.update(buf.array());
  }

  private boolean hasMetaTable() throws SQLException {
    try (var s = db.createStatement();
        var r =
            s.executeQuery(
                "SELECT 1 FROM sqlite_master WHERE type='table' AND name='p18_ghost_meta'")) {
      return r.next();
    }
  }

  private void ensureMetaTableInTx(Statement s) throws SQLException {
    if (hasMetaTable()) {
      return;
    }
    s.execute(CREATE_META_SQL);
    try (var r =
            s.executeQuery(
                "SELECT label,first_tick,last_tick,sha256,projection_sha256 FROM p18_ghost_tapes");
        var ins =
            db.prepareStatement(
                "INSERT OR IGNORE INTO p18_ghost_meta(label,row_sha256) VALUES(?,?)")) {
      while (r.next()) {
        String existingLabel = r.getString(1);
        String digest =
            metadataDigest(
                existingLabel, r.getInt(2), r.getInt(3), r.getString(4), r.getString(5));
        ins.setString(1, existingLabel);
        ins.setString(2, digest);
        ins.executeUpdate();
      }
    }
  }

  private void verifyMetadata(
      String name, int firstTick, int lastTick, String dlrSha, String projectionSha)
      throws SQLException {
    if (!hasMetaTable()) {
      return;
    }
    String expected = metadataDigest(name, firstTick, lastTick, dlrSha, projectionSha);
    try (var s = db.prepareStatement("SELECT row_sha256 FROM p18_ghost_meta WHERE label=?")) {
      s.setString(1, name);
      try (var r = s.executeQuery()) {
        if (!r.next() || !expected.equals(r.getString(1))) {
          throw new SQLException(CORRUPT_RECORD);
        }
      }
    }
  }

  private void rollbackWithSuppressed(SQLException primary) {
    try (var s = db.createStatement()) {
      s.execute("ROLLBACK");
    } catch (SQLException rollbackError) {
      primary.addSuppressed(rollbackError);
    }
  }

  synchronized String save(String name, PracticeDlrTape t) throws SQLException {
    name = label(name);
    if (t == null || !PracticeGhostTapeFormat.validRange(t.first(), t.last())) {
      throw new SQLException(CORRUPT_RECORD);
    }
    byte[] dlr = t.dlr();
    byte[] projection = t.projection();
    PracticeGhostTapeFormat.validate(dlr, projection, t.first(), t.last());
    String sha = hash(dlr);
    String projectionSha = hash(projection);
    String metaSha = metadataDigest(name, t.first(), t.last(), sha, projectionSha);
    saveInTransaction(new TapeRow(name, t.first(), t.last(), dlr, projection, sha, projectionSha), metaSha);
    return sha;
  }

  private void saveInTransaction(TapeRow tape, String metaSha) throws SQLException {
    boolean inTx = false;
    try (var s = db.createStatement()) {
      s.execute("BEGIN IMMEDIATE");
      inTx = true;
      ensureMetaTableInTx(s);
      if (number(s, "SELECT count(*) FROM p18_ghost_tapes") >= MAX_GALLERY) {
        throw new SQLException(GALLERY_FULL);
      }
      insertTapeRow(tape);
      insertMetaRow(tape.label(), metaSha);
      verifySavedTape(tape, metaSha);
      s.execute("COMMIT");
      inTx = false;
    } catch (SQLException e) {
      if (inTx) {
        rollbackWithSuppressed(e);
      }
      throw e;
    }
  }

  private record TapeRow(String label, int first, int last, byte[] dlr, byte[] projection,
      String sha, String projectionSha) {
    void bind(PreparedStatement query) throws SQLException {
      query.setString(1, label);
      query.setInt(2, first);
      query.setInt(3, last);
      query.setBytes(4, dlr);
      query.setBytes(5, projection);
      query.setString(6, sha);
      query.setString(7, projectionSha);
    }
  }

  private void verifySavedTape(TapeRow tape, String metaSha) throws SQLException {
    String sql = """
        SELECT 1 FROM p18_ghost_tapes t JOIN p18_ghost_meta m USING(label)
        WHERE t.label=? AND t.first_tick=? AND t.last_tick=? AND t.dlr=? AND t.projection=?
        AND t.sha256=? AND t.projection_sha256=? AND m.row_sha256=?
        """;
    try (var query = db.prepareStatement(sql)) {
      tape.bind(query);
      query.setString(8, metaSha);
      try (var rows = query.executeQuery()) {
        if (!rows.next()) throw new SQLException("Practice tape or metadata was not persisted");
      }
    }
  }

  private void insertTapeRow(TapeRow tape) throws SQLException {
    try (var s =
        db.prepareStatement(
            "INSERT INTO"
                + " p18_ghost_tapes(label,first_tick,last_tick,dlr,projection,sha256,projection_sha256)"
                + " VALUES(?,?,?,?,?,?,?)")) {
      tape.bind(s);
      s.executeUpdate();
    }
  }

  private void insertMetaRow(String name, String metaSha) throws SQLException {
    try (var s =
        db.prepareStatement("INSERT INTO p18_ghost_meta(label,row_sha256) VALUES(?,?)")) {
      s.setString(1, name);
      s.setString(2, metaSha);
      s.executeUpdate();
    }
  }

  PracticeDlrTape load(String name) throws SQLException {
    String validatedLabel = label(name);
    try (var s =
        db.prepareStatement(
            "SELECT first_tick,last_tick,dlr,projection,sha256,projection_sha256 FROM"
                + " p18_ghost_tapes WHERE label=? AND length(dlr) BETWEEN 32 AND 20000 AND"
                + " length(projection) BETWEEN 40 AND 24000")) {
      s.setString(1, validatedLabel);
      try (var r = s.executeQuery()) {
        if (!r.next()) {
          throw new SQLException("requested practice ghost not available");
        }
        int a = r.getInt(1), b = r.getInt(2);
        byte[] dlr = r.getBytes(3), xy = r.getBytes(4);
        String dlrSha = r.getString(5), projSha = r.getString(6);
        if (!PracticeGhostTapeFormat.validRange(a, b)
            || dlr == null
            || xy == null
            || xy.length != (b - a + 1) * PracticeDlrTape.TRACK_BYTES
            || !hash(dlr).equals(dlrSha)
            || !hash(xy).equals(projSha)) {
          throw new SQLException(CORRUPT_RECORD);
        }
        verifyMetadata(validatedLabel, a, b, dlrSha, projSha);
        PracticeGhostTapeFormat.validate(dlr, xy, a, b);
        return new PracticeDlrTape(a, b, dlr, xy);
      }
    }
  }

  public void close() throws SQLException {
    db.close();
  }
}
