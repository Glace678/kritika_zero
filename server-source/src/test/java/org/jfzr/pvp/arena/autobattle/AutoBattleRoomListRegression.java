/* 【模块职责】验证自走棋房间列表 0x4921 的只读并发、冷库零 DDL、软删零 DELETE、页长上限与超帧 break。
 * 【上游入口与下游输出】直接驱动 AutoBattleRooms.apply 与 RoomWire.listReadOnly，校验回包与 SQLite 状态。
 * 【线程模型与不变量】每个用例使用独立临时 WAL 库；列表读路径不得持有写锁、不得建表或删行。
 * 【安全修改指南（供人类与轻量 AI 阅读）】扩展列表过滤或分页逻辑后重跑本回归与 ZenithSocialRegression。
 */

package org.jfzr.pvp.arena.autobattle;

import static org.jfzr.feature.P12ProgressionMiscService.OP_AUTOBATTLE_ROOM_LIST;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.jfzr.admin.SqliteWriteBatchEngine;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.protocol.P12BinaryWireCodec.ContainerPayload;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.session.Session;
import org.jfzr.social.community.SocialBody;

public final class AutoBattleRoomListRegression {
  private AutoBattleRoomListRegression() {}

  private record DecodedRoom(
      int roomNumber, int cost, String title, String stage,
      String redName, int redLevel, String blueName, int blueLevel) {}

  public static void main(String[] args) throws Exception {
    Path work = Files.createTempDirectory("auto-room-list-");
    try {
      testReadOnlyUnderWalWriteLock(work.resolve("wal-lock.db"));
      testColdDatabaseZeroDdl(work.resolve("cold.db"));
      testSoftDeletedGuestZeroDelete(work.resolve("soft-delete.db"));
      testPageSizeLimit(work.resolve("page-limit.db"));
      testBatchPaginationAndFrameBreak(work.resolve("pagination.db"));
      testLegacySchemaWithoutPhaseColumnsZeroDdl(work.resolve("legacy-schema.db"));
      System.out.println("AutoBattleRoomListRegression passed=true cases=6");
    } finally {
      try (var paths = Files.walk(work)) {
        for (Path path : paths.sorted(Comparator.reverseOrder()).toList()) {
          Files.deleteIfExists(path);
        }
      }
    }
  }

  private static void testReadOnlyUnderWalWriteLock(Path dbPath) throws Exception {
    try (Database db = new Database(dbPath.toString());
        SqliteWriteBatchEngine engine = new SqliteWriteBatchEngine(db, 5, 2)) {
      initIdentityTables(db);
      seedCharacter(db, 101, 1001, "acc101", "HostOne", 50);
      initRoomSchema(db);
      insertRoom(db, 101, 1001, "WalRoom", "RgCd01_St01");

      P12WaveStateDao standaloneDao = new P12WaveStateDao(db);
      P12WaveStateDao batchDao = new P12WaveStateDao(db, engine);
      standaloneDao.runRead(c -> null);
      batchDao.runRead(c -> null);

      Session session = sessionFor(101, "acc101");
      try (Connection writer = db.open(); Statement st = writer.createStatement()) {
        st.execute("BEGIN IMMEDIATE");
        st.execute("INSERT INTO account(id, login, banned) VALUES(9999, 'lock_holder', 0)");
        try (ExecutorService pool = Executors.newSingleThreadExecutor()) {
          Future<Map<String, Object>> f1 = pool.submit(() -> list(standaloneDao, session, 1, 20, true));
          Map<String, Object> rep1 = f1.get(2, TimeUnit.SECONDS);
          check(!isRejected(rep1), "standalone read rejected under WAL write lock");
          check(decodeRooms(rep1).size() == 1, "standalone read room count mismatch");

          Future<Map<String, Object>> f2 = pool.submit(() -> list(batchDao, session, 1, 20, true));
          Map<String, Object> rep2 = f2.get(2, TimeUnit.SECONDS);
          check(!isRejected(rep2), "batch read rejected under WAL write lock");
          check(decodeRooms(rep2).size() == 1, "batch read room count mismatch");
        } finally {
          st.execute("ROLLBACK");
        }
      }
      check(engine.errors() == 0, "batch engine recorded unexpected SQL error");
    }
  }

  private static void testColdDatabaseZeroDdl(Path dbPath) throws Exception {
    try (Database db = new Database(dbPath.toString())) {
      initIdentityTables(db);
      seedCharacter(db, 101, 1001, "acc101", "ColdPlayer", 30);
      P12WaveStateDao dao = new P12WaveStateDao(db);
      Session session = sessionFor(101, "acc101");

      Map<String, Object> page1 = list(dao, session, 1, 20, true);
      check(!isRejected(page1), "cold DB page=1 should succeed");
      check(Long.valueOf(0L).equals(page1.get("MaxPageCount")), "cold DB MaxPageCount != 0");
      check(Integer.valueOf(0).equals(page1.get("CurrentPageCount")), "cold DB CurrentPageCount != 0");
      check(decodeRooms(page1).isEmpty(), "cold DB should return empty RoomInfos");

      int tables = scalarInt(db,
          "SELECT COUNT(*) FROM sqlite_master WHERE type='table' AND name IN ('p14_auto_room','p14_auto_seat')");
      check(tables == 0, "cold DB read path unexpectedly created p14_auto tables");

      Map<String, Object> page2 = list(dao, session, 2, 20, true);
      check(isRejected(page2), "cold DB page=2 should be rejected");
    }
  }

  private static void testSoftDeletedGuestZeroDelete(Path dbPath) throws Exception {
    try (Database db = new Database(dbPath.toString())) {
      initIdentityTables(db);
      seedCharacter(db, 101, 1001, "acc101", "HostHero", 55);
      seedCharacter(db, 102, 1002, "acc102", "GhostGuest", 42);
      initRoomSchema(db);
      int roomId = insertRoom(db, 101, 1001, "SoftDeleteRoom", "RgCd01_St01");
      try (Connection conn = db.open(); Statement st = conn.createStatement()) {
        st.execute("INSERT INTO p14_auto_seat(character_id,account_id,room_id,seat,state) VALUES(102,1002,"
            + roomId + ",1,'WAITING')");
        st.execute("UPDATE game_character SET delete_at = 1700000000000 WHERE id = 102");
      }
      check(scalarInt(db, "SELECT COUNT(*) FROM p14_auto_seat") == 2, "expected 2 seat rows before list");

      P12WaveStateDao dao = new P12WaveStateDao(db);
      Session session = sessionFor(101, "acc101");
      for (boolean includeFull : new boolean[] {false, true}) {
        Map<String, Object> reply = list(dao, session, 1, 20, includeFull);
        check(!isRejected(reply), "soft-deleted guest list failed for all=" + includeFull);
        List<DecodedRoom> rooms = decodeRooms(reply);
        check(rooms.size() == 1, "expected 1 room for all=" + includeFull);
        DecodedRoom r = rooms.getFirst();
        check("HostHero".equals(r.redName()) && r.redLevel() == 55, "owner identity mismatch");
        check(r.blueName().isEmpty() && r.blueLevel() == 0, "soft-deleted guest not masked as empty");
      }
      check(scalarInt(db, "SELECT COUNT(*) FROM p14_auto_seat") == 2,
          "read path unexpectedly deleted rows from p14_auto_seat");
    }
  }

  private static void testPageSizeLimit(Path dbPath) throws Exception {
    try (Database db = new Database(dbPath.toString());
        SqliteWriteBatchEngine engine = new SqliteWriteBatchEngine(db, 5, 2)) {
      initIdentityTables(db);
      seedCharacter(db, 101, 1001, "acc101", "LimitTester", 60);
      initRoomSchema(db);
      insertRoom(db, 101, 1001, "LimitRoom", "RgCd01_St01");

      Session session = sessionFor(101, "acc101");
      for (P12WaveStateDao dao : List.of(new P12WaveStateDao(db), new P12WaveStateDao(db, engine))) {
        Map<String, Object> ok50 = list(dao, session, 1, 50, true);
        check(!isRejected(ok50), "size=50 should succeed");
        check(isRejected(list(dao, session, 1, 51, true)), "size=51 must be rejected");
        check(isRejected(list(dao, session, 1, 16382, true)), "size=16382 must be rejected");
      }
      check(engine.errors() == 0, "business rejections must not count as WAL SQL errors");
    }
  }

  private static void testBatchPaginationAndFrameBreak(Path dbPath) throws Exception {
    try (Database db = new Database(dbPath.toString())) {
      initIdentityTables(db);
      initRoomSchema(db);
      for (int i = 1; i <= 120; i++) {
        seedCharacter(db, i, 1000L + i, "acc" + i, "Host" + i, 10 + (i % 50));
        insertRoom(db, i, 1000L + i, "Room_" + i, "RgCd01_St01");
      }
      P12WaveStateDao dao = new P12WaveStateDao(db);
      Session session = sessionFor(1, "acc1");

      List<Integer> seenIds = new ArrayList<>();
      int[] expectedSizes = {50, 50, 20};
      for (int page = 1; page <= 3; page++) {
        Map<String, Object> reply = list(dao, session, page, 50, true);
        check(!isRejected(reply), "pagination page=" + page + " failed");
        check(Long.valueOf(3L).equals(reply.get("MaxPageCount")), "MaxPageCount != 3");
        check(Integer.valueOf(page).equals(reply.get("CurrentPageCount")), "CurrentPageCount mismatch");
        List<DecodedRoom> rooms = decodeRooms(reply);
        check(rooms.size() == expectedSizes[page - 1], "page=" + page + " item count mismatch");
        for (DecodedRoom r : rooms) {
          seenIds.add(r.roomNumber());
        }
      }
      check(seenIds.size() == 120, "expected 120 total rooms across 3 pages");
      for (int i = 1; i < seenIds.size(); i++) {
        check(seenIds.get(i) > seenIds.get(i - 1), "room IDs not strictly increasing");
      }
      check(isRejected(list(dao, session, 4, 50, true)), "page=4 out of bounds must be rejected");

      verifyFrameLimitBreak(db);
    }
  }

  private static void testLegacySchemaWithoutPhaseColumnsZeroDdl(Path dbPath) throws Exception {
    try (Database db = new Database(dbPath.toString())) {
      initIdentityTables(db);
      seedCharacter(db, 101, 1001, "acc101", "LegacyHost", 45);
      try (Connection conn = db.open(); Statement st = conn.createStatement()) {
        st.execute("CREATE TABLE p14_auto_room("
            + "id INTEGER PRIMARY KEY AUTOINCREMENT, title TEXT NOT NULL, stage_id TEXT NOT NULL,"
            + " owner_id INTEGER NOT NULL UNIQUE, cost INTEGER NOT NULL CHECK(cost=0))");
        st.execute("CREATE TABLE p14_auto_seat("
            + "character_id INTEGER PRIMARY KEY, account_id INTEGER NOT NULL,"
            + " room_id INTEGER NOT NULL REFERENCES p14_auto_room(id) ON DELETE CASCADE,"
            + " seat INTEGER NOT NULL CHECK(seat IN(0,1)), state TEXT NOT NULL,"
            + " UNIQUE(room_id,seat), UNIQUE(room_id,account_id))");
        st.execute("INSERT INTO p14_auto_room(id,title,stage_id,owner_id,cost) VALUES(1,'LegacyRoom','RgCd01_St01',101,0)");
        st.execute("INSERT INTO p14_auto_seat(character_id,account_id,room_id,seat,state) VALUES(101,1001,1,0,'WAITING')");
      }
      P12WaveStateDao dao = new P12WaveStateDao(db);
      Session session = sessionFor(101, "acc101");
      Map<String, Object> reply = list(dao, session, 1, 20, true);
      check(!isRejected(reply), "legacy schema read should succeed");
      List<DecodedRoom> rooms = decodeRooms(reply);
      check(rooms.size() == 1 && "LegacyRoom".equals(rooms.getFirst().title()),
          "legacy schema room decode mismatch");
      try (Connection conn = db.open()) {
        check(!RoomSql.hasRoomColumn(conn, "phase"), "read path must not ALTER legacy table to add phase");
        check(!RoomSql.hasRoomColumn(conn, "round_no"), "read path must not ALTER legacy table to add round_no");
      }
    }
  }

  private static void verifyFrameLimitBreak(Database db) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute("DELETE FROM p14_auto_room");
      insertRoom(db, 1, 1001, "R1", "RgCd01_St01");
      insertRoom(db, 2, 1002, "L".repeat(200), "RgCd01_St01");
      insertRoom(db, 3, 1003, "R3", "RgCd01_St01");

      List<RoomSql.Room> three = RoomSql.listPublicRooms(conn, true, 10, 0);
      check(three.size() == 3, "expected 3 rooms for frame break test");
      List<byte[]> r1Only = RoomWire.encodeRooms(List.of(three.get(0)), 65529);
      List<byte[]> r3Only = RoomWire.encodeRooms(List.of(three.get(2)), 65529);
      int smallLimit = 20 + (4 + r1Only.getFirst().length) + (4 + r3Only.getFirst().length) + 8;

      Map<String, Object> reply = new HashMap<>();
      byte[] req = new PacketWriter().u32(1).u32(10).u32(0).u8(1).toByteArray();
      RoomWire.listReadOnly(conn, new SocialBody(new Packet(OP_AUTOBATTLE_ROOM_LIST, req)), reply, smallLimit);
      List<DecodedRoom> encoded = decodeRooms(reply);
      check(encoded.size() == 1 && "R1".equals(encoded.getFirst().title()),
          "frame overflow must break immediately instead of skipping R2 to append R3");
    }
  }

  private static Map<String, Object> list(
      P12WaveStateDao dao, Session session, int page, int size, boolean all) {
    byte[] req = new PacketWriter().u32(page).u32(size).u32(0).u8(all ? 1 : 0).toByteArray();
    Map<String, Object> reply = new HashMap<>();
    AutoBattleRooms.apply(dao, session.characterId(), session, new Packet(OP_AUTOBATTLE_ROOM_LIST, req), reply);
    return reply;
  }

  private static boolean isRejected(Map<String, Object> reply) {
    return Integer.valueOf(1).equals(reply.get("Result"));
  }

  private static List<DecodedRoom> decodeRooms(Map<String, Object> reply) {
    ContainerPayload payload = (ContainerPayload) reply.get("RoomInfos");
    check(payload != null, "missing RoomInfos payload");
    List<DecodedRoom> out = new ArrayList<>();
    for (byte[] item : payload.arrayItems()) {
      SocialBody b = new SocialBody(new Packet(0, item));
      b.bit();
      b.bit();
      int roomNumber = b.number();
      int cost = b.number();
      String title = b.text();
      String stage = b.text();
      b.u16();
      b.u16();
      String redName = b.text();
      int redLevel = b.number();
      b.u16();
      b.u16();
      String blueName = b.text();
      int blueLevel = b.number();
      b.done();
      out.add(new DecodedRoom(roomNumber, cost, title, stage, redName, redLevel, blueName, blueLevel));
    }
    return out;
  }

  private static Session sessionFor(int characterId, String login) {
    Session s = new Session("test-" + characterId, null, null);
    s.characterId(characterId);
    s.account(login);
    return s;
  }

  private static void initIdentityTables(Database db) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute("CREATE TABLE IF NOT EXISTS account("
          + "id INTEGER PRIMARY KEY, login TEXT NOT NULL UNIQUE, banned INTEGER NOT NULL DEFAULT 0)");
      st.execute("CREATE TABLE IF NOT EXISTS game_character("
          + "id INTEGER PRIMARY KEY, account_id INTEGER NOT NULL, name TEXT NOT NULL,"
          + " level INTEGER NOT NULL, delete_at INTEGER)");
    }
  }

  private static void initRoomSchema(Database db) throws Exception {
    try (Connection conn = db.open()) {
      new RoomSql(conn);
    }
  }

  private static void seedCharacter(
      Database db, int charId, long accountId, String login, String name, int level) throws Exception {
    try (Connection conn = db.open()) {
      try (PreparedStatement ps = conn.prepareStatement(
          "INSERT INTO account(id, login, banned) VALUES(?, ?, 0)")) {
        ps.setLong(1, accountId);
        ps.setString(2, login);
        ps.executeUpdate();
      }
      try (PreparedStatement ps = conn.prepareStatement(
          "INSERT INTO game_character(id, account_id, name, level, delete_at) VALUES(?, ?, ?, ?, NULL)")) {
        ps.setInt(1, charId);
        ps.setLong(2, accountId);
        ps.setString(3, name);
        ps.setInt(4, level);
        ps.executeUpdate();
      }
    }
  }

  private static int insertRoom(
      Database db, int ownerId, long accountId, String title, String stage) throws Exception {
    try (Connection conn = db.open()) {
      int roomId;
      try (PreparedStatement ps = conn.prepareStatement(
          "INSERT INTO p14_auto_room(title, stage_id, owner_id, cost) VALUES(?, ?, ?, 0) RETURNING id")) {
        ps.setString(1, title);
        ps.setString(2, stage);
        ps.setInt(3, ownerId);
        try (ResultSet rs = ps.executeQuery()) {
          check(rs.next(), "failed to insert room");
          roomId = rs.getInt(1);
        }
      }
      try (PreparedStatement ps = conn.prepareStatement(
          "INSERT INTO p14_auto_seat(character_id, account_id, room_id, seat, state) VALUES(?, ?, ?, 0, 'WAITING')")) {
        ps.setInt(1, ownerId);
        ps.setLong(2, accountId);
        ps.setInt(3, roomId);
        ps.executeUpdate();
      }
      return roomId;
    }
  }

  private static int scalarInt(Database db, String sql) throws Exception {
    try (Connection conn = db.open();
        Statement st = conn.createStatement();
        ResultSet rs = st.executeQuery(sql)) {
      check(rs.next(), "empty scalar result: " + sql);
      return rs.getInt(1);
    }
  }

  private static void check(boolean ok, String message) {
    if (!ok) {
      throw new AssertionError(message);
    }
  }
}
