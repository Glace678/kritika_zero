package org.jfzr.feature.dojo;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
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
  private static final int SCHEMA_V1 = 1;
  private static final int SCHEMA_V2 = 2;
  private static final int DLR1_MAGIC = 0x31524c44;
  private static final int DUEL_FRAME_MAGIC = 0x314c5544;
  private static final int DLR1_HEADER_BYTES = 32;
  private static final int INPUT_RECORD_BYTES = 20;
  private static final int MAX_DLR_BYTES = 20000;
  private static final int MAX_FRAMES = 600;
  private static final int MAX_LAST_TICK = 86400 * 60;
  private static final int MAX_GALLERY = 96;
  private static final int MAX_HP = 10000;
  private static final int MAX_TICK_DAMAGE = 600;
  private static final int LEFT_ACTOR_OFFSET = 48;
  private static final int RIGHT_ACTOR_OFFSET = 176;
  private static final double ARENA_EDGE = 12.0;
  private static final double MAX_DASH_SPEED = 9.0;
  private static final double MAX_CONTACT_PUSH = 0.76;
  private static final double STEP_EPSILON = 1e-6;
  private static final String CORRUPT_RECORD = "original local ghost record differs";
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

  private record ActorSnapshot(double x, double z, double vx, double vz, int hp) {}

  private record ProjectionFrame(double lx, double lz, double rx, double rz, int lhp, int rhp) {}

  private record DlrAnchor(
      int warm, ActorSnapshot left, ActorSnapshot right, boolean[] burstPressed) {}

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
      if (existing) {
        initializeExistingStore(s);
      } else {
        s.execute("PRAGMA application_id=" + APP);
        s.execute("PRAGMA user_version=" + SCHEMA_V2);
        s.execute(CREATE_TAPES_SQL);
        s.execute(CREATE_META_SQL);
      }
    } catch (Exception e) {
      db.close();
      throw e;
    }
  }

  private void initializeExistingStore(Statement s) throws SQLException {
    int version = number(s, "PRAGMA user_version");
    if (number(s, "PRAGMA application_id") != APP
        || (version != SCHEMA_V1 && version != SCHEMA_V2)) {
      throw new SQLException("not this offline ghost catalog");
    }
    if (version == SCHEMA_V1) {
      upgradeV1ToV2(s);
    }
    if (!hasMetaTable()) {
      throw new SQLException(CORRUPT_RECORD);
    }
  }

  private void upgradeV1ToV2(Statement s) throws SQLException {
    boolean inTx = false;
    try {
      s.execute("BEGIN IMMEDIATE");
      inTx = true;
      if (number(s, "PRAGMA user_version") == SCHEMA_V1) {
        ensureMetaTableInTx(s);
        s.execute("PRAGMA user_version=" + SCHEMA_V2);
      }
      s.execute("COMMIT");
      inTx = false;
    } catch (SQLException e) {
      if (inTx) {
        rollbackWithSuppressed(e);
      }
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

  private static boolean validArenaCoord(double value) {
    return Double.isFinite(value) && Math.abs(value) <= ARENA_EDGE;
  }

  private static boolean validHp(int hp) {
    return hp >= 0 && hp <= MAX_HP;
  }

  private static DlrAnchor validateDlr1(byte[] dlr, int firstTick, int lastTick)
      throws SQLException {
    if (dlr == null || dlr.length < DLR1_HEADER_BYTES || dlr.length > MAX_DLR_BYTES
        || firstTick < 1 || lastTick < firstTick || lastTick > MAX_LAST_TICK
        || lastTick - firstTick >= MAX_FRAMES) {
      throw new SQLException(CORRUPT_RECORD);
    }
    var buf = ByteBuffer.wrap(dlr).order(ByteOrder.LITTLE_ENDIAN);
    int magic = buf.getInt(), declaredBytes = buf.getInt();
    int end = buf.getInt(), count = buf.getInt();
    int base = buf.getInt(), history = buf.getInt(), warm = buf.getInt();
    int headerCrc = buf.getInt();
    long expectedBytes =
        32L + (long) history * DuelTimeline.BYTES + ((long) count + warm) * INPUT_RECORD_BYTES;
    if (magic != DLR1_MAGIC || declaredBytes != dlr.length || end != lastTick
        || count != lastTick - firstTick + 1 || base < 0 || base % 30 != 0
        || history < 1 || history > 10 || history != Math.min(10, firstTick)
        || warm < 0 || warm >= 30 || (long) base + history + warm != firstTick
        || expectedBytes != dlr.length) {
      throw new SQLException(CORRUPT_RECORD);
    }
    verifyDlrCrc(dlr, headerCrc);
    ActorSnapshot[] lastActors = validateDlrFrames(buf, base, history);
    int inputsStart = DLR1_HEADER_BYTES + history * DuelTimeline.BYTES;
    boolean[] burstPressed = validateDlrInputs(buf, inputsStart, count + warm);
    return new DlrAnchor(warm, lastActors[0], lastActors[1], burstPressed);
  }

  private static void verifyDlrCrc(byte[] dlr, int headerCrc) throws SQLException {
    var crc = new CRC32();
    crc.update(dlr, 0, 28);
    crc.update(dlr, 32, dlr.length - 32);
    if ((int) crc.getValue() != headerCrc) {
      throw new SQLException(CORRUPT_RECORD);
    }
  }

  private static ActorSnapshot[] validateDlrFrames(ByteBuffer buf, int base, int history)
      throws SQLException {
    ActorSnapshot lastLeft = null, lastRight = null;
    for (int i = 0; i < history; i++) {
      int frameOffset = DLR1_HEADER_BYTES + i * DuelTimeline.BYTES;
      if (buf.getInt(frameOffset) != DUEL_FRAME_MAGIC
          || buf.getLong(frameOffset + 4) != (long) base + i) {
        throw new SQLException(CORRUPT_RECORD);
      }
      lastLeft = validateActor(buf, frameOffset + LEFT_ACTOR_OFFSET);
      lastRight = validateActor(buf, frameOffset + RIGHT_ACTOR_OFFSET);
    }
    return new ActorSnapshot[] {lastLeft, lastRight};
  }

  private static ActorSnapshot validateActor(ByteBuffer buf, int offset) throws SQLException {
    double x = buf.getDouble(offset + 8), z = buf.getDouble(offset + 16);
    double y = buf.getDouble(offset + 24);
    double vx = buf.getDouble(offset + 32), vz = buf.getDouble(offset + 40);
    double vy = buf.getDouble(offset + 48);
    int hp = buf.getInt(offset + 56);
    if (!validArenaCoord(x) || !validArenaCoord(z)
        || !Double.isFinite(y) || y < 0.0 || y > ARENA_EDGE
        || !Double.isFinite(vx) || !Double.isFinite(vz) || !Double.isFinite(vy)
        || !validHp(hp)) {
      throw new SQLException(CORRUPT_RECORD);
    }
    return new ActorSnapshot(x, z, vx, vz, hp);
  }

  private static boolean validInputWord(int word) {
    return (word & 3) != 3
        && (word & 12) != 12
        && ((word >>> 8) & 2047) <= 2000
        && (word >>> 19) <= 100;
  }

  private static boolean[] validateDlrInputs(ByteBuffer buf, int start, int recordCount)
      throws SQLException {
    boolean[] burstPressed = new boolean[recordCount];
    for (int i = 0; i < recordCount; i++) {
      int offset = start + i * INPUT_RECORD_BYTES;
      int leftWord = buf.getInt(offset);
      int rightWord = buf.getInt(offset + 4);
      if (!validInputWord(leftWord) || !validInputWord(rightWord) || buf.getLong(offset + 12) < 0) {
        throw new SQLException(CORRUPT_RECORD);
      }
      burstPressed[i] =
          ((leftWord >>> 4) & DuelTimeline.BURST) != 0
              || ((rightWord >>> 4) & DuelTimeline.BURST) != 0;
    }
    return burstPressed;
  }

  private static void validateProjection(byte[] projection, int frameCount, DlrAnchor anchor)
      throws SQLException {
    if (frameCount < 1 || frameCount > MAX_FRAMES || projection == null
        || projection.length != (long) frameCount * PracticeDlrTape.TRACK_BYTES) {
      throw new SQLException(CORRUPT_RECORD);
    }
    var buf = ByteBuffer.wrap(projection).order(ByteOrder.LITTLE_ENDIAN);
    ProjectionFrame prev = null;
    for (int i = 0; i < frameCount; i++) {
      var frame =
          new ProjectionFrame(
              buf.getDouble(), buf.getDouble(), buf.getDouble(), buf.getDouble(),
              buf.getInt(), buf.getInt());
      if (!validArenaCoord(frame.lx()) || !validArenaCoord(frame.lz())
          || !validArenaCoord(frame.rx()) || !validArenaCoord(frame.rz())
          || !validHp(frame.lhp()) || !validHp(frame.rhp())) {
        throw new SQLException(CORRUPT_RECORD);
      }
      if (i == 0) {
        validateAnchorConsistency(anchor, frame);
      } else {
        validateStepConsistency(prev, frame, anchor.burstPressed()[anchor.warm() + i]);
      }
      prev = frame;
    }
  }

  private static void validateStepConsistency(
      ProjectionFrame prev, ProjectionFrame cur, boolean burstPressed) throws SQLException {
    if (cur.lhp() > prev.lhp() || prev.lhp() - cur.lhp() > MAX_TICK_DAMAGE
        || cur.rhp() > prev.rhp() || prev.rhp() - cur.rhp() > MAX_TICK_DAMAGE) {
      throw new SQLException(CORRUPT_RECORD);
    }
    if (isBurstEscapeFrame(burstPressed, prev.lhp(), prev.rhp(), cur)) {
      return;
    }
    double maxDelta = maxSingleTickDelta(MAX_DASH_SPEED);
    requireWithinDelta(cur, prev.lx(), prev.lz(), prev.rx(), prev.rz(), maxDelta);
  }

  private static void validateAnchorConsistency(DlrAnchor anchor, ProjectionFrame f)
      throws SQLException {
    long maxLoss = (long) MAX_TICK_DAMAGE * (anchor.warm() + 1L);
    if (f.lhp() > anchor.left().hp() || anchor.left().hp() - f.lhp() > maxLoss
        || f.rhp() > anchor.right().hp() || anchor.right().hp() - f.rhp() > maxLoss) {
      throw new SQLException(CORRUPT_RECORD);
    }
    if (anchor.warm() > 0) {
      if (!hasBurstInRange(anchor.burstPressed(), 0, anchor.warm())) {
        double maxDelta = (anchor.warm() + 1L) * maxSingleTickDelta(MAX_DASH_SPEED);
        requireWithinDelta(
            f, anchor.left().x(), anchor.left().z(), anchor.right().x(), anchor.right().z(), maxDelta);
      }
      return;
    }
    if (anchor.left().hp() == 0 || anchor.right().hp() == 0) {
      if (f.lx() != anchor.left().x() || f.lz() != anchor.left().z()
          || f.rx() != anchor.right().x() || f.rz() != anchor.right().z()
          || f.lhp() != anchor.left().hp() || f.rhp() != anchor.right().hp()) {
        throw new SQLException(CORRUPT_RECORD);
      }
      return;
    }
    if (isBurstEscapeFrame(anchor.burstPressed()[0], anchor.left().hp(), anchor.right().hp(), f)) {
      return;
    }
    if (Math.abs(f.lx() - anchor.left().x()) > maxSingleTickDelta(anchor.left().vx())
        || Math.abs(f.lz() - anchor.left().z()) > maxSingleTickDelta(anchor.left().vz())
        || Math.abs(f.rx() - anchor.right().x()) > maxSingleTickDelta(anchor.right().vx())
        || Math.abs(f.rz() - anchor.right().z()) > maxSingleTickDelta(anchor.right().vz())) {
      throw new SQLException(CORRUPT_RECORD);
    }
  }

  private static void requireWithinDelta(
      ProjectionFrame cur, double prevLx, double prevLz, double prevRx, double prevRz, double limit)
      throws SQLException {
    if (Math.abs(cur.lx() - prevLx) > limit
        || Math.abs(cur.lz() - prevLz) > limit
        || Math.abs(cur.rx() - prevRx) > limit
        || Math.abs(cur.rz() - prevRz) > limit) {
      throw new SQLException(CORRUPT_RECORD);
    }
  }

  private static boolean hasBurstInRange(boolean[] burstPressed, int from, int toInclusive) {
    for (int i = from; i <= toInclusive; i++) {
      if (burstPressed[i]) {
        return true;
      }
    }
    return false;
  }

  private static boolean isBurstEscapeFrame(
      boolean burstPressed, int prevLeftHp, int prevRightHp, ProjectionFrame f) {
    return burstPressed && f.lx() == -2.0 && f.lz() == 0.0 && f.rx() == 2.0 && f.rz() == 0.0
        && f.lhp() == prevLeftHp && f.rhp() == prevRightHp;
  }

  private static double maxSingleTickDelta(double velocity) {
    return (Math.abs(velocity) + MAX_DASH_SPEED) / 60.0 + MAX_CONTACT_PUSH + STEP_EPSILON;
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
      throw new SQLException(CORRUPT_RECORD);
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
    if (t == null
        || t.first() < 1
        || t.last() < t.first()
        || t.last() > MAX_LAST_TICK
        || t.last() - t.first() >= MAX_FRAMES) {
      throw new SQLException(CORRUPT_RECORD);
    }
    DlrAnchor anchor = validateDlr1(t.dlr(), t.first(), t.last());
    validateProjection(t.projection(), t.last() - t.first() + 1, anchor);
    String sha = hash(t.dlr());
    String projectionSha = hash(t.projection());
    String metaSha = metadataDigest(name, t.first(), t.last(), sha, projectionSha);
    saveInTransaction(name, t, sha, projectionSha, metaSha);
    return sha;
  }

  private void saveInTransaction(
      String name, PracticeDlrTape t, String sha, String projectionSha, String metaSha)
      throws SQLException {
    boolean inTx = false;
    try (var s = db.createStatement()) {
      s.execute("BEGIN IMMEDIATE");
      inTx = true;
      if (!hasMetaTable()) {
        throw new SQLException(CORRUPT_RECORD);
      }
      if (number(s, "SELECT count(*) FROM p18_ghost_tapes") >= MAX_GALLERY) {
        throw new SQLException(GALLERY_FULL);
      }
      insertTapeRow(name, t, sha, projectionSha);
      insertMetaRow(name, metaSha);
      s.execute("COMMIT");
      inTx = false;
    } catch (SQLException e) {
      if (inTx) {
        rollbackWithSuppressed(e);
      }
      throw e;
    }
  }

  private void insertTapeRow(String name, PracticeDlrTape t, String sha, String projectionSha)
      throws SQLException {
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
      s.setString(7, projectionSha);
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
        if (a < 1
            || b < a
            || b > MAX_LAST_TICK
            || b - a >= MAX_FRAMES
            || dlr == null
            || xy == null
            || xy.length != (b - a + 1) * PracticeDlrTape.TRACK_BYTES
            || !hash(dlr).equals(dlrSha)
            || !hash(xy).equals(projSha)) {
          throw new SQLException(CORRUPT_RECORD);
        }
        verifyMetadata(validatedLabel, a, b, dlrSha, projSha);
        DlrAnchor anchor = validateDlr1(dlr, a, b);
        validateProjection(xy, b - a + 1, anchor);
        return new PracticeDlrTape(a, b, dlr, xy);
      }
    }
  }

  public void close() throws SQLException {
    db.close();
  }
}
