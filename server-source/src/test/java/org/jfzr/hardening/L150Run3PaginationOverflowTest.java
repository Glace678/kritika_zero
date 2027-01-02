/* 【模块职责】覆盖 SafePagination、PvpMatchViews.listRooms、PvpPacketHandler 与 P12RaidQueries 分页偏移溢出的对抗边界测试。
 * 【上游入口与下游输出】独立运行 main 入口，使用临时 SQLite 库验证正常分页等价性与极端页码防回绕行为。
 * 【线程模型与不变量】单线程独立临时库，不污染仓内数据；极端超大页码与高位 u32 绝不回绕返回首页数据。
 * 【安全修改指南（供人类与轻量 AI 阅读）】修改 SafePagination、PvP 房间列表或团本申请分页逻辑后复跑本类。
 */
package org.jfzr.hardening;

import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.OptionalLong;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.feature.P12RaidQueries;
import org.jfzr.feature.P12RaidQueries.PagedRequesters;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.pvp.PvpMatchService;
import org.jfzr.util.SafePagination;

public final class L150Run3PaginationOverflowTest {
  private static int checks = 0;

  private L150Run3PaginationOverflowTest() {}

  public static void main(String[] args) throws Exception {
    verifySafePaginationUnit();
    verifyPvpMatchViewsListRooms();
    verifyPvpPacketHandlerRoomListWire();
    verifyRaidJoinRequestersPagination();
    System.out.println("PASS L150Run3PaginationOverflowTest checks=" + checks);
  }

  private static void verifySafePaginationUnit() {
    checkEq(0, SafePagination.saturateU32ToInt(-1L), "saturate negative");
    checkEq(0, SafePagination.saturateU32ToInt(0L), "saturate zero");
    checkEq(42949673, SafePagination.saturateU32ToInt(42949673L), "saturate normal u32");
    checkEq(Integer.MAX_VALUE, SafePagination.saturateU32ToInt(Integer.MAX_VALUE), "saturate INT_MAX");
    checkEq(Integer.MAX_VALUE, SafePagination.saturateU32ToInt(0x80000000L), "saturate u32 high bit");
    checkEq(Integer.MAX_VALUE, SafePagination.saturateU32ToInt(0xFFFFFFFFL), "saturate u32 max");

    checkEq(1, SafePagination.clampPageSize(0, 1, 50), "clamp min");
    checkEq(1, SafePagination.clampPageSize(-10, 1, 50), "clamp negative");
    checkEq(20, SafePagination.clampPageSize(20, 1, 50), "clamp in-range");
    checkEq(50, SafePagination.clampPageSize(500, 1, 50), "clamp max");

    checkEq(0, SafePagination.totalPages(0, 50), "totalPages zero");
    checkEq(0, SafePagination.totalPages(-5, 50), "totalPages negative");
    checkEq(1, SafePagination.totalPages(1, 50), "totalPages 1/50");
    checkEq(1, SafePagination.totalPages(50, 50), "totalPages 50/50");
    checkEq(2, SafePagination.totalPages(51, 50), "totalPages 51/50");
    checkEq(42949673, SafePagination.totalPages(Integer.MAX_VALUE, 50), "totalPages INT_MAX/50 no overflow");

    checkEq(OptionalLong.of(0L), SafePagination.offsetZeroBased(0, 50), "0-based page 0");
    checkEq(OptionalLong.of(50L), SafePagination.offsetZeroBased(1, 50), "0-based page 1");
    checkEq(OptionalLong.of(0L), SafePagination.offsetZeroBased(-1, 50), "0-based page -1 -> 0");
    checkEq(OptionalLong.of(0L), SafePagination.offsetZeroBased(Integer.MIN_VALUE, 50), "0-based MIN_VALUE -> 0");
    checkEq(OptionalLong.of(2147483600L), SafePagination.offsetZeroBased(42949672, 50), "0-based boundary valid");
    checkEq(OptionalLong.empty(), SafePagination.offsetZeroBased(42949673, 50), "0-based repro overflow");
    checkEq(OptionalLong.empty(), SafePagination.offsetZeroBased(Integer.MAX_VALUE, 50), "0-based INT_MAX overflow");

    checkEq(OptionalLong.empty(), SafePagination.offsetOneBased(1, 50, 0), "1-based empty total");
    checkEq(OptionalLong.of(0L), SafePagination.offsetOneBased(0, 50, 5), "1-based page 0 -> 1");
    checkEq(OptionalLong.of(0L), SafePagination.offsetOneBased(Integer.MIN_VALUE, 50, 5), "1-based MIN_VALUE -> 1");
    checkEq(OptionalLong.of(0L), SafePagination.offsetOneBased(1, 2, 5), "1-based page 1");
    checkEq(OptionalLong.of(4L), SafePagination.offsetOneBased(3, 2, 5), "1-based last page");
    checkEq(OptionalLong.empty(), SafePagination.offsetOneBased(4, 2, 5), "1-based past last page");
    checkEq(OptionalLong.empty(), SafePagination.offsetOneBased(42949674, 50, 5), "1-based repro overflow");
    checkEq(OptionalLong.empty(), SafePagination.offsetOneBased(Integer.MAX_VALUE, 50, 5), "1-based INT_MAX overflow");
  }

  private static void verifyPvpMatchViewsListRooms() throws Exception {
    Class<?> viewsCls = Class.forName("org.jfzr.pvp.PvpMatchViews");
    Method listRooms = viewsCls.getDeclaredMethod(
        "listRooms", P12WaveStateDao.class, int.class, int.class, boolean.class, String.class);
    listRooms.setAccessible(true);

    try (TempDb fx = new TempDb("l150-run3-pvp-")) {
      seedPvpRooms(fx, 5);
      P12WaveStateDao dao = new P12WaveStateDao(fx.db);

      // Normal pagination: ordered by room_serial DESC (5, 4, 3, 2, 1)
      List<?> p0 = (List<?>) listRooms.invoke(null, dao, 0, 2, false, "");
      List<?> p1 = (List<?>) listRooms.invoke(null, dao, 1, 2, false, "");
      List<?> p2 = (List<?>) listRooms.invoke(null, dao, 2, 2, false, "");
      List<?> p3 = (List<?>) listRooms.invoke(null, dao, 3, 2, false, "");
      checkEq(2, p0.size(), "pvp page 0 size");
      checkEq(2, p1.size(), "pvp page 1 size");
      checkEq(1, p2.size(), "pvp last page size");
      checkEq(0, p3.size(), "pvp past-last page empty");

      // Adversarial overflow inputs must return empty, never wrap to page 0
      List<?> repro = (List<?>) listRooms.invoke(null, dao, 42949673, 50, false, "");
      checkEq(0, repro.size(), "pvp repro page=42949673 size=50 returns empty");

      List<?> maxInt50 = (List<?>) listRooms.invoke(null, dao, Integer.MAX_VALUE, 50, false, "");
      checkEq(0, maxInt50.size(), "pvp page=INT_MAX size=50 returns empty");

      List<?> maxInt1 = (List<?>) listRooms.invoke(null, dao, Integer.MAX_VALUE, 1, false, "");
      checkEq(0, maxInt1.size(), "pvp page=INT_MAX size=1 returns empty");

      // Negative pages preserve original lower-bound clamp to page 0
      List<?> negOne = (List<?>) listRooms.invoke(null, dao, -1, 50, false, "");
      checkEq(5, negOne.size(), "pvp page=-1 clamps to page 0");

      List<?> minInt = (List<?>) listRooms.invoke(null, dao, Integer.MIN_VALUE, 50, false, "");
      checkEq(5, minInt.size(), "pvp page=INT_MIN clamps to page 0");
    }
  }

  private static void verifyPvpPacketHandlerRoomListWire() throws Exception {
    try (TempDb fx = new TempDb("l150-run3-pvp-wire-")) {
      seedPvpRooms(fx, 3);
      P12WaveStateDao dao = new P12WaveStateDao(fx.db);

      Map<String, Object> firstPage = sendRoomListPacket(dao, 0L, 50L);
      checkEq(Boolean.TRUE, firstPage.get("IsFirstPacket"), "wire page=0 IsFirstPacket=true");
      checkEq(3, ((List<?>) firstPage.get("RoomList")).size(), "wire page=0 returns 3 rooms");

      Map<String, Object> reproPage = sendRoomListPacket(dao, 42949673L, 50L);
      checkEq(Boolean.FALSE, reproPage.get("IsFirstPacket"), "wire page=42949673 IsFirstPacket=false");
      checkEq(0, ((List<?>) reproPage.get("RoomList")).size(), "wire page=42949673 returns empty");

      Map<String, Object> highBitPage = sendRoomListPacket(dao, 0x80000000L, 50L);
      checkEq(Boolean.FALSE, highBitPage.get("IsFirstPacket"), "wire u32 0x80000000 IsFirstPacket=false");
      checkEq(0, ((List<?>) highBitPage.get("RoomList")).size(), "wire u32 0x80000000 does not wrap to page 0");

      Map<String, Object> maxU32Page = sendRoomListPacket(dao, 0xFFFFFFFFL, 0xFFFFFFFFL);
      checkEq(Boolean.FALSE, maxU32Page.get("IsFirstPacket"), "wire u32 0xFFFFFFFF IsFirstPacket=false");
      checkEq(0, ((List<?>) maxU32Page.get("RoomList")).size(), "wire u32 0xFFFFFFFF returns empty");
    }
  }

  private static Map<String, Object> sendRoomListPacket(P12WaveStateDao dao, long pageU32, long sizeU32) {
    List<Packet> pushes = new ArrayList<>();
    PvpMatchService.setPushListenerForTest((session, pkt) -> pushes.add(pkt));
    try {
      byte[] body = new PacketWriter().u32(pageU32).u32(sizeU32).u8(0).toByteArray();
      PvpMatchService.handlePacket(
          dao, 1, null, new Packet(PvpMatchService.OP_ROOM_LIST, body), new HashMap<>());
    } finally {
      PvpMatchService.setPushListenerForTest(null);
    }
    checkEq(1, pushes.size(), "wire room list emits 1 push packet");
    checkEq(PvpMatchService.OP_S2C_ROOM_LIST_APPENDING, pushes.getFirst().opcode(), "wire push opcode 0x6050");
    return PvpMatchService.decodeS2cPush(
        PvpMatchService.OP_S2C_ROOM_LIST_APPENDING, pushes.getFirst().body());
  }

  private static void verifyRaidJoinRequestersPagination() throws Exception {
    try (TempDb fx = new TempDb("l150-run3-raid-")) {
      seedRaidRequesters(fx, 100, 5);
      P12WaveStateDao dao = new P12WaveStateDao(fx.db);

      // Normal 1-based pagination with size=2 across 5 records (3 pages)
      PagedRequesters p1 = P12RaidQueries.listJoinRequestersReadOnly(dao, 100, "", 1, 2);
      checkEq(true, p1.tablePresent(), "raid p1 tablePresent");
      checkEq(2, p1.items().size(), "raid p1 size");
      checkEq(1, p1.currentPage(), "raid p1 currentPage");
      checkEq(3, p1.totalPages(), "raid p1 totalPages");
      checkEq(5, p1.totalCount(), "raid p1 totalCount");

      PagedRequesters p2 = P12RaidQueries.listJoinRequestersReadOnly(dao, 100, "", 2, 2);
      checkEq(2, p2.items().size(), "raid p2 size");

      PagedRequesters p3 = P12RaidQueries.listJoinRequestersReadOnly(dao, 100, "", 3, 2);
      checkEq(1, p3.items().size(), "raid last page size");

      PagedRequesters p4 = P12RaidQueries.listJoinRequestersReadOnly(dao, 100, "", 4, 2);
      checkEq(0, p4.items().size(), "raid past-last page empty");
      checkEq(3, p4.totalPages(), "raid past-last totalPages");
      checkEq(5, p4.totalCount(), "raid past-last totalCount");

      // Adversarial overflow inputs
      PagedRequesters repro = P12RaidQueries.listJoinRequestersReadOnly(dao, 100, "", 42949674, 50);
      checkEq(true, repro.tablePresent(), "raid repro tablePresent");
      checkEq(0, repro.items().size(), "raid repro page=42949674 size=50 returns empty");
      checkEq(1, repro.totalPages(), "raid repro totalPages=1");
      checkEq(5, repro.totalCount(), "raid repro totalCount=5");

      PagedRequesters maxInt = P12RaidQueries.listJoinRequestersReadOnly(dao, 100, "", Integer.MAX_VALUE, 50);
      checkEq(0, maxInt.items().size(), "raid page=INT_MAX size=50 returns empty");
      checkEq(1, maxInt.totalPages(), "raid INT_MAX totalPages=1");
      checkEq(5, maxInt.totalCount(), "raid INT_MAX totalCount=5");

      // Lower-bound inputs clamp to page 1
      PagedRequesters zeroPage = P12RaidQueries.listJoinRequestersReadOnly(dao, 100, "", 0, 50);
      checkEq(5, zeroPage.items().size(), "raid page=0 clamps to page 1");
      checkEq(1, zeroPage.currentPage(), "raid page=0 currentPage=1");
      checkEq(1, zeroPage.totalPages(), "raid page=0 totalPages=1");
      checkEq(5, zeroPage.totalCount(), "raid page=0 totalCount=5");

      PagedRequesters minInt = P12RaidQueries.listJoinRequestersReadOnly(dao, 100, "", Integer.MIN_VALUE, 50);
      checkEq(5, minInt.items().size(), "raid page=INT_MIN clamps to page 1");
      checkEq(1, minInt.currentPage(), "raid page=INT_MIN currentPage=1");
      checkEq(1, minInt.totalPages(), "raid page=INT_MIN totalPages=1");
      checkEq(5, minInt.totalCount(), "raid page=INT_MIN totalCount=5");

      // Empty query result set
      PagedRequesters empty = P12RaidQueries.listJoinRequestersReadOnly(dao, 999, "", 1, 50);
      checkEq(true, empty.tablePresent(), "raid empty tablePresent");
      checkEq(0, empty.items().size(), "raid empty items");
      checkEq(0, empty.totalPages(), "raid empty totalPages=0");
      checkEq(0, empty.totalCount(), "raid empty totalCount=0");
    }
  }

  private static void seedPvpRooms(TempDb fx, int count) throws Exception {
    fx.exec("CREATE TABLE IF NOT EXISTS pvp_room ("
        + "room_serial INTEGER PRIMARY KEY AUTOINCREMENT, room_name TEXT NOT NULL, "
        + "host_id INTEGER NOT NULL, mode TEXT NOT NULL, battle_type TEXT NOT NULL, "
        + "map_id TEXT NOT NULL, max_players INTEGER NOT NULL, fight_end_score INTEGER NOT NULL, "
        + "is_ranked INTEGER NOT NULL, is_playing INTEGER NOT NULL, "
        + "red_score INTEGER NOT NULL DEFAULT 0, blue_score INTEGER NOT NULL DEFAULT 0, "
        + "state TEXT NOT NULL, updated_at INTEGER NOT NULL, "
        + "password TEXT NOT NULL DEFAULT '', is_secret INTEGER NOT NULL DEFAULT 0, "
        + "closed_slots_mask INTEGER NOT NULL DEFAULT 0)");
    fx.exec("CREATE TABLE IF NOT EXISTS pvp_room_member ("
        + "room_serial INTEGER NOT NULL, character_id INTEGER NOT NULL, "
        + "player_name TEXT NOT NULL, team INTEGER NOT NULL, slot_index INTEGER NOT NULL, "
        + "PRIMARY KEY (room_serial, character_id))");
    for (int i = 1; i <= count; i++) {
      fx.exec("INSERT INTO pvp_room(room_serial, room_name, host_id, mode, battle_type, map_id, "
          + "max_players, fight_end_score, is_ranked, is_playing, state, updated_at) "
          + "VALUES(" + i + ", 'Room" + i + "', " + i + ", '1V1', '1V1', 'MAP_1', 4, 5, 0, 0, 'WAITING', 1000)");
      fx.exec("INSERT INTO pvp_room_member(room_serial, character_id, player_name, team, slot_index) "
          + "VALUES(" + i + ", " + i + ", 'Host" + i + "', 0, 0)");
    }
  }

  private static void seedRaidRequesters(TempDb fx, int raidSerial, int count) throws Exception {
    fx.exec("CREATE TABLE IF NOT EXISTS raid_join_requester ("
        + "raid_serial INTEGER NOT NULL, character_id INTEGER NOT NULL, "
        + "account_id INTEGER NOT NULL, player_name TEXT NOT NULL, "
        + "region_id TEXT NOT NULL, level INTEGER NOT NULL, class_type INTEGER NOT NULL, "
        + "requested_at INTEGER NOT NULL, PRIMARY KEY (raid_serial, character_id))");
    for (int i = 1; i <= count; i++) {
      fx.exec("INSERT INTO raid_join_requester(raid_serial, character_id, account_id, player_name, "
          + "region_id, level, class_type, requested_at) VALUES("
          + raidSerial + ", " + (1000 + i) + ", " + (2000 + i) + ", 'Req" + i
          + "', 'RgRd01', 70, 1, " + (1000L + i) + ")");
    }
  }

  private static void checkEq(Object expected, Object actual, String msg) {
    if (!Objects.equals(expected, actual)) {
      throw new AssertionError("FAILED " + msg + ": expected=" + expected + " actual=" + actual);
    }
    checks++;
  }

  private static final class TempDb implements AutoCloseable {
    final Path dir;
    final Database db;

    TempDb(String prefix) throws Exception {
      this.dir = Files.createTempDirectory(prefix);
      this.db = new Database(
          dir.resolve("test.db").toString(),
          new org.jfzr.balance.SoloBalance(true, 0, 0, 0, 1, 150, 0));
      this.db.applySchema();
    }

    void exec(String sql) throws Exception {
      try (Connection conn = db.open(); Statement st = conn.createStatement()) {
        st.execute(sql);
      }
    }

    @Override
    public void close() throws Exception {
      db.close();
      try (var stream = Files.walk(dir)) {
        stream.sorted(Comparator.reverseOrder()).forEach(p -> p.toFile().delete());
      }
    }
  }
}
