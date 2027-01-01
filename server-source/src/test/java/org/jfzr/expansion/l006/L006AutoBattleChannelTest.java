/* 【模块职责】验证 L006 自动对战频道实时聚合、隐藏/私密/测试/幽灵房剔除、0xF9C3 爆破拦截与四路 S2C 逐字节往返。
 * 【上游入口与下游输出】独立运行 main 入口，使用临时 SQLite 库与可控时钟验证 org.jfzr.expansion.l006 全部契约。
 * 【线程模型与不变量】每个用例隔离独立临时库并清理；只读路径不得执行 DDL/DML，所有负向用例均须零未捕获异常。
 * 【安全修改指南（供人类与轻量 AI 阅读）】改动 L006 目录、聚合 SQL、守卫或编解码后，必须重跑本套件全绿。
 */

package org.jfzr.expansion.l006;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.expansion.l006.L006AutoBattleBroadcastCodec.BattleResultEntry;
import org.jfzr.expansion.l006.L006AutoBattleBroadcastCodec.ChannelEntry;
import org.jfzr.expansion.l006.L006AutoBattleBroadcastCodec.RemovePlayerFromRoomPayload;
import org.jfzr.expansion.l006.L006AutoBattleBroadcastCodec.RemovePlayerInStagePayload;
import org.jfzr.expansion.l006.L006AutoBattleChannelService.ChannelQueryResult;
import org.jfzr.expansion.l006.L006AutoBattleChannelService.ChannelSnapshot;
import org.jfzr.protocol.OpcodeHash;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.P12BinaryWireCodec.FieldSpec;
import org.jfzr.protocol.P12BinaryWireCodec.S2cSchema;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.protocol.PacketWriter;

/** Deterministic verification suite for L006 auto-battle channel aggregation, guards, and S2C codecs. */
public final class L006AutoBattleChannelTest {
  private L006AutoBattleChannelTest() {}

  public static void main(String[] args) throws Exception {
    Path workDir = Files.createTempDirectory("l006-autobattle-");
    try {
      testPublicChannelAggregationAndFiltering(workDir.resolve("aggregation.db"));
      testColdDbZeroDdlAndReadOnlyMode(workDir.resolve("cold.db"), workDir.resolve("readonly.db"));
      testRequestGuardAntiProbingAndRateLimit(workDir.resolve("guard.db"));
      testMalformedPayloadConsumesRateLimitSlot(workDir.resolve("malformed-rl.db"));
      testBoundedRateLimitUnderUniqueCharacterBurst();
      testDynamicAutoBattleRulesCatalogAndFiltering(
          workDir.resolve("dynamic-catalog.db"), workDir.resolve("dynamic-resources"));
      testCatalogAlignmentAndFourS2cCodecs();
      testCodecNegativeRejection();
      System.out.println("L006AutoBattleChannelTest passed=true cases=8");
    } finally {
      try (var walk = Files.walk(workDir)) {
        for (Path p : walk.sorted(Comparator.reverseOrder()).toList()) {
          Files.deleteIfExists(p);
        }
      }
    }
  }

  private static void testPublicChannelAggregationAndFiltering(Path dbPath) throws Exception {
    try (Database db = new Database(dbPath.toString())) {
      initSchema(db);
      seedCharacters(db);
      seedRoomsAndSeats(db);

      AtomicLong clock = new AtomicLong(10_000L);
      L006ChannelCatalog catalog = L006ChannelCatalog.defaultCatalog();
      L006AutoBattleChannelService service =
          new L006AutoBattleChannelService(catalog, new L006ChannelRequestGuard(catalog, clock::get));
      P12WaveStateDao dao = new P12WaveStateDao(db);

      ChannelQueryResult res = service.handleGetAutoBattleChannelList(dao, 101, new byte[0]);
      check(res.allowed(), "empty 0xF9C3 request must succeed");
      check(res.channels().size() == 4, "expected 4 public channels");
      check(res.totalChannels() == 4, "totalChannels mismatch");

      // Channel 101 (RgCd01_St01): room 1 (2 live players) + room 2 (1 live owner, 1 soft-deleted guest)
      // All TEST_/GM_/HIDDEN_/PRIVATE_/unknown stage/ghost rooms must be 100% excluded.
      ChannelSnapshot ch101 = res.channels().get(0);
      check(ch101.channelId() == 101, "channels must be sorted ascending by channelId");
      check(ch101.activeRooms() == 2, "ch101 activeRooms expected 2, got " + ch101.activeRooms());
      check(ch101.activePlayers() == 3, "ch101 activePlayers expected 3, got " + ch101.activePlayers());
      check(ch101.minCombatPower() == 0 && ch101.maxRooms() == 50, "ch101 metadata mismatch");

      // Channel 102 (RgCd01_St02): room 3 (1 live owner)
      ChannelSnapshot ch102 = res.channels().get(1);
      check(ch102.channelId() == 102, "ch102 order mismatch");
      check(ch102.activeRooms() == 1 && ch102.activePlayers() == 1, "ch102 counts mismatch");

      // Channel 103 & 104: 0 active rooms / 0 active players
      ChannelSnapshot ch103 = res.channels().get(2);
      ChannelSnapshot ch104 = res.channels().get(3);
      check(ch103.channelId() == 103 && ch103.activeRooms() == 0 && ch103.activePlayers() == 0,
          "ch103 should be empty");
      check(ch104.channelId() == 104 && ch104.activeRooms() == 0 && ch104.activePlayers() == 0,
          "ch104 should be empty");

      // Verify encoded 0xDB71 packet round-trips identically to snapshots.
      check(res.s2cPacket() != null && res.s2cPacket().opcode() == 0xDB71, "opcode must be 0xDB71");
      List<ChannelEntry> wire =
          L006AutoBattleBroadcastCodec.decodeGetAutoBattleChannels(res.s2cPacket().body());
      check(wire.size() == 4, "wire channel count mismatch");
      check(wire.get(0).channelId() == 101 && wire.get(0).activePlayers() == 3
          && wire.get(0).activeRooms() == 2, "wire ch101 mismatch");
      check(wire.get(1).channelId() == 102 && wire.get(1).activePlayers() == 1
          && wire.get(1).activeRooms() == 1, "wire ch102 mismatch");
    }
  }

  private static void testColdDbZeroDdlAndReadOnlyMode(Path coldPath, Path roPath) throws Exception {
    // 1. Cold DB without p14_auto_room / p14_auto_seat: zero DDL, returns 0 counts safely.
    try (Database coldDb = new Database(coldPath.toString())) {
      try (Connection conn = coldDb.open(); Statement st = conn.createStatement()) {
        st.execute("CREATE TABLE game_character(id INTEGER PRIMARY KEY, account_id INTEGER, name TEXT, delete_at INTEGER)");
      }
      L006AutoBattleChannelService service = new L006AutoBattleChannelService();
      try (Connection conn = coldDb.open()) {
        ChannelQueryResult res = service.handleGetAutoBattleChannelList(conn, 201, new byte[0]);
        check(res.allowed() && res.channels().size() == 4, "cold DB query must succeed");
        for (ChannelSnapshot snap : res.channels()) {
          check(snap.activeRooms() == 0 && snap.activePlayers() == 0, "cold DB counts must be 0");
        }
        int tableCount = scalarInt(conn,
            "SELECT COUNT(*) FROM sqlite_master WHERE type='table' AND name IN ('p14_auto_room','p14_auto_seat')");
        check(tableCount == 0, "cold DB read path must not execute DDL");
      }
    }

    // 2. Strict SQLite read-only connection (mode=ro) must succeed without write locks or DDL.
    try (Database roDb = new Database(roPath.toString())) {
      initSchema(roDb);
      seedCharacters(roDb);
      seedRoomsAndSeats(roDb);
    }
    String roUrl = "jdbc:sqlite:file:" + roPath.toAbsolutePath() + "?mode=ro";
    try (Connection roConn = DriverManager.getConnection(roUrl)) {
      L006AutoBattleChannelService service = new L006AutoBattleChannelService();
      ChannelQueryResult res = service.handleGetAutoBattleChannelList(roConn, 202, new byte[0]);
      check(res.allowed() && res.channels().get(0).activePlayers() == 3,
          "mode=ro aggregation must succeed with live counts");
    }
  }

  private static void testRequestGuardAntiProbingAndRateLimit(Path dbPath) throws Exception {
    try (Database db = new Database(dbPath.toString())) {
      initSchema(db);
      seedCharacters(db);
      seedRoomsAndSeats(db);

      AtomicLong clock = new AtomicLong(50_000L);
      L006ChannelCatalog catalog = L006ChannelCatalog.defaultCatalog();
      P12WaveStateDao dao = new P12WaveStateDao(db);

      // Default guard strictly enforces native 0-byte 0xF9C3 contract.
      L006ChannelRequestGuard defaultGuard = new L006ChannelRequestGuard(catalog, clock::get);
      L006AutoBattleChannelService defaultService =
          new L006AutoBattleChannelService(catalog, defaultGuard);
      checkRejected(
          defaultService.handleGetAutoBattleChannelList(
              dao, 101, buildFilter(101, 0, 50_000, 1, 10)),
          "non_empty_payload_not_allowed");
      clock.addAndGet(L006ChannelRequestGuard.RATE_LIMIT_WINDOW_MS);
      checkRejected(
          defaultService.handleGetAutoBattleChannelList(dao, 101, new byte[1]),
          "non_empty_payload_not_allowed");
      clock.addAndGet(L006ChannelRequestGuard.RATE_LIMIT_WINDOW_MS);
      ChannelQueryResult nativeZeroByte =
          defaultService.handleGetAutoBattleChannelList(dao, 101, new byte[0]);
      check(nativeZeroByte.allowed() && nativeZeroByte.channels().size() == 4,
          "default guard must allow native 0-byte 0xF9C3 payload");

      // Explicit debug-filter mode guard validates 20-byte structured filter payload.
      L006ChannelRequestGuard guard = new L006ChannelRequestGuard(catalog, clock::get, true);
      L006AutoBattleChannelService service = new L006AutoBattleChannelService(catalog, guard);

      // Invalid characterId (rejected before rate-limit table)
      checkRejected(service.handleGetAutoBattleChannelList(dao, 0, new byte[0]), "invalid_character_id");
      checkRejected(service.handleGetAutoBattleChannelList(dao, -5, new byte[0]), "invalid_character_id");

      // Oversized payload (> 256B, fast-rejected before rate-limit table)
      checkRejected(service.handleGetAutoBattleChannelList(dao, 101, new byte[257]), "payload_too_large");
      checkRejected(service.handleGetAutoBattleChannelList(dao, 101, new byte[2048]), "payload_too_large");

      // Malformed payload lengths (truncated / trailing garbage)
      checkRejected(service.handleGetAutoBattleChannelList(dao, 101, new byte[1]), "malformed_payload_length");
      clock.addAndGet(L006ChannelRequestGuard.RATE_LIMIT_WINDOW_MS);
      checkRejected(service.handleGetAutoBattleChannelList(dao, 101, new byte[19]), "malformed_payload_length");
      clock.addAndGet(L006ChannelRequestGuard.RATE_LIMIT_WINDOW_MS);
      checkRejected(service.handleGetAutoBattleChannelList(dao, 101, new byte[24]), "malformed_payload_length");

      // Hidden / non-whitelisted / negative channelId probing
      clock.addAndGet(L006ChannelRequestGuard.RATE_LIMIT_WINDOW_MS);
      checkRejected(service.handleGetAutoBattleChannelList(dao, 101, buildFilter(-1, 0, 100_000, 1, 10)),
          "invalid_channel_id");
      clock.addAndGet(L006ChannelRequestGuard.RATE_LIMIT_WINDOW_MS);
      checkRejected(service.handleGetAutoBattleChannelList(dao, 101, buildFilter(999, 0, 100_000, 1, 10)),
          "channel_not_in_whitelist");

      // Combat power out-of-bounds / inverted range
      clock.addAndGet(L006ChannelRequestGuard.RATE_LIMIT_WINDOW_MS);
      checkRejected(service.handleGetAutoBattleChannelList(dao, 101, buildFilter(0, -1, 10_000, 1, 10)),
          "combat_power_out_of_bounds");
      clock.addAndGet(L006ChannelRequestGuard.RATE_LIMIT_WINDOW_MS);
      checkRejected(service.handleGetAutoBattleChannelList(dao, 101, buildFilter(0, 0, 10_000_001, 1, 10)),
          "combat_power_out_of_bounds");
      clock.addAndGet(L006ChannelRequestGuard.RATE_LIMIT_WINDOW_MS);
      checkRejected(service.handleGetAutoBattleChannelList(dao, 101, buildFilter(0, 50_000, 10_000, 1, 10)),
          "combat_power_out_of_bounds");

      // Pagination out-of-bounds
      clock.addAndGet(L006ChannelRequestGuard.RATE_LIMIT_WINDOW_MS);
      checkRejected(service.handleGetAutoBattleChannelList(dao, 101, buildFilter(0, 0, 10_000_000, 0, 10)),
          "pagination_out_of_bounds");
      clock.addAndGet(L006ChannelRequestGuard.RATE_LIMIT_WINDOW_MS);
      checkRejected(service.handleGetAutoBattleChannelList(dao, 101, buildFilter(0, 0, 10_000_000, 101, 10)),
          "pagination_out_of_bounds");
      clock.addAndGet(L006ChannelRequestGuard.RATE_LIMIT_WINDOW_MS);
      checkRejected(service.handleGetAutoBattleChannelList(dao, 101, buildFilter(0, 0, 10_000_000, 1, 0)),
          "pagination_out_of_bounds");
      clock.addAndGet(L006ChannelRequestGuard.RATE_LIMIT_WINDOW_MS);
      checkRejected(service.handleGetAutoBattleChannelList(dao, 101, buildFilter(0, 0, 10_000_000, 1, 51)),
          "pagination_out_of_bounds");

      // Valid filtered query (channelId=101) succeeds after 500ms window
      clock.addAndGet(L006ChannelRequestGuard.RATE_LIMIT_WINDOW_MS);
      ChannelQueryResult valid = service.handleGetAutoBattleChannelList(
          dao, 101, buildFilter(101, 0, 50_000, 1, 10));
      check(valid.allowed() && valid.channels().size() == 1 && valid.channels().get(0).channelId() == 101,
          "valid channelId=101 filter must succeed");

      // Burst within 500ms for same characterId=101 must be rate-limited
      clock.addAndGet(499L);
      checkRejected(service.handleGetAutoBattleChannelList(dao, 101, new byte[0]), "rate_limited");

      // Independent characterId=102 is not blocked by characterId=101's window
      ChannelQueryResult otherChar = service.handleGetAutoBattleChannelList(
          dao, 102, buildFilter(0, 15_000, 60_000, 1, 10));
      check(otherChar.allowed() && otherChar.channels().size() == 2,
          "power filter [15000, 60000] should match channels 102 and 103");

      // After 500ms window passes, characterId=101 can query again; out-of-range page rejected
      clock.addAndGet(1L);
      checkRejected(service.handleGetAutoBattleChannelList(
          dao, 101, buildFilter(0, 0, 10_000_000, 3, 2)), "page_out_of_bounds");
    }
  }

  private static void testMalformedPayloadConsumesRateLimitSlot(Path dbPath) throws Exception {
    try (Database db = new Database(dbPath.toString())) {
      initSchema(db);
      seedCharacters(db);
      seedRoomsAndSeats(db);

      AtomicLong clock = new AtomicLong(80_000L);
      L006ChannelCatalog catalog = L006ChannelCatalog.defaultCatalog();
      P12WaveStateDao dao = new P12WaveStateDao(db);

      // 1. Default 0B guard: 1st non-empty payload rejected, 2nd consecutive packet hits rate_limited.
      L006AutoBattleChannelService defaultService =
          new L006AutoBattleChannelService(catalog, new L006ChannelRequestGuard(catalog, clock::get));
      checkRejected(
          defaultService.handleGetAutoBattleChannelList(dao, 101, new byte[5]),
          "non_empty_payload_not_allowed");
      clock.addAndGet(100L);
      checkRejected(
          defaultService.handleGetAutoBattleChannelList(dao, 101, new byte[5]), "rate_limited");
      checkRejected(
          defaultService.handleGetAutoBattleChannelList(dao, 101, new byte[0]), "rate_limited");
      clock.addAndGet(400L);
      check(
          defaultService.handleGetAutoBattleChannelList(dao, 101, new byte[0]).allowed(),
          "character must recover after 500ms window");

      // 2. Debug-filter guard: malformed / enum-probing packet consumes rate-limit slot immediately.
      L006AutoBattleChannelService debugService =
          new L006AutoBattleChannelService(
              catalog, new L006ChannelRequestGuard(catalog, clock::get, true));
      checkRejected(
          debugService.handleGetAutoBattleChannelList(dao, 102, buildFilter(999, 0, 100_000, 1, 10)),
          "channel_not_in_whitelist");
      clock.addAndGet(50L);
      checkRejected(
          debugService.handleGetAutoBattleChannelList(dao, 102, buildFilter(998, 0, 100_000, 1, 10)),
          "rate_limited");
    }
  }

  private static void testBoundedRateLimitUnderUniqueCharacterBurst() {
    AtomicLong clock = new AtomicLong(100_000L);
    L006ChannelCatalog catalog = L006ChannelCatalog.defaultCatalog();
    L006ChannelRequestGuard guard = new L006ChannelRequestGuard(catalog, clock::get);

    int burstUniqueCharacters = L006ChannelRequestGuard.MAX_TRACKED_CHARACTERS + 4_000;
    for (int charId = 1; charId <= burstUniqueCharacters; charId++) {
      L006ChannelRequestGuard.GuardResult res = guard.validateAndAcquire(charId, new byte[0]);
      check(res.allowed(), "first request for charId=" + charId + " must succeed");
    }
    int tracked = guard.trackedCharacterCount();
    check(
        tracked > 0 && tracked <= L006ChannelRequestGuard.MAX_TRACKED_CHARACTERS,
        "tracked characters must stay strictly bounded <= 16384, got " + tracked);

    // Most recently tracked character must still be rate-limited inside the same 500ms window.
    L006ChannelRequestGuard.GuardResult repeat =
        guard.validateAndAcquire(burstUniqueCharacters, new byte[0]);
    check(
        !repeat.allowed() && "rate_limited".equals(repeat.rejectReason()),
        "recent character inside 500ms window must be rate_limited");

    // Advance past 500ms window and verify expired eviction keeps size bounded on next wave.
    clock.addAndGet(L006ChannelRequestGuard.RATE_LIMIT_WINDOW_MS);
    for (int charId = burstUniqueCharacters + 1; charId <= burstUniqueCharacters + 2_000; charId++) {
      check(guard.validateAndAcquire(charId, new byte[0]).allowed(), "post-window burst must succeed");
    }
    check(
        guard.trackedCharacterCount() <= L006ChannelRequestGuard.MAX_TRACKED_CHARACTERS,
        "post-window tracked characters must remain strictly bounded <= 16384");
  }

  private static void testDynamicAutoBattleRulesCatalogAndFiltering(Path dbPath, Path resourceRoot)
      throws Exception {
    String previousRoot = System.getProperty("jfzr.resourceRoot");
    try {
      // 1. Offline / missing AutoBattleInfo.xml must gracefully fall back to 4 default channels.
      System.setProperty("jfzr.resourceRoot", resourceRoot.resolve("nonexistent").toString());
      L006ChannelCatalog fallback = L006ChannelCatalog.fromConfiguredAutoBattleRules();
      check(fallback.channels().size() == 4, "offline fallback must keep 4 default channels");
      check(fallback.channelIdForStage("RgCd03_St01") == null, "fallback must not include extra stage");

      // 2. Write synthetic AutoBattleInfo.xml with extra valid stages and blocked-prefix stages.
      Path dbFolder = resourceRoot.resolve("Common/Database");
      Files.createDirectories(dbFolder);
      String xml =
          """
          <allm><AutoBattleInfo>
            <Cards><item><key value='CardA'/><value><NpcId value='NpcA'/>
            <AttackType value='MELEE'/><BattleCost value='2'/></value></item></Cards>
            <Stages>
              <item><key value='RgCd01_St01'/><value><RedTeam/><BlueTeam/></value></item>
              <item><key value='RgCd03_St01'/><value><RedTeam/><BlueTeam/></value></item>
              <item><key value='Stage_Arena_Ext'/><value><RedTeam/><BlueTeam/></value></item>
              <item><key value='TEST_Arena01'/><value><RedTeam/><BlueTeam/></value></item>
              <item><key value='GM_Arena02'/><value><RedTeam/><BlueTeam/></value></item>
              <item><key value='HIDDEN_Arena03'/><value><RedTeam/><BlueTeam/></value></item>
              <item><key value='PRIVATE_Arena04'/><value><RedTeam/><BlueTeam/></value></item>
            </Stages>
            <MaxCardCostInRounds><item><key value='1'/><value value='9'/></item></MaxCardCostInRounds>
            <PositionTableWidth value='8'/><PositionTableHeight value='3'/><MaxSelectableCardsCount value='5'/>
            <StartingBattleCost value='15'/><RandomStageId value='Dummy'/>
          </AutoBattleInfo></allm>
          """;
      Files.writeString(dbFolder.resolve("AutoBattleInfo.xml"), xml);
      System.setProperty("jfzr.resourceRoot", resourceRoot.toString());

      L006ChannelCatalog dynamicCatalog = L006ChannelCatalog.fromConfiguredAutoBattleRules();
      check(dynamicCatalog.channels().size() == 5, "dynamic catalog must include expansion channel 105");
      check(
          Integer.valueOf(L006ChannelCatalog.EXPANSION_CHANNEL_ID)
              .equals(dynamicCatalog.channelIdForStage("RgCd03_St01")),
          "RgCd03_St01 must map to expansion channel 105");
      check(
          Integer.valueOf(L006ChannelCatalog.EXPANSION_CHANNEL_ID)
              .equals(dynamicCatalog.channelIdForStage("Stage_Arena_Ext")),
          "Stage_Arena_Ext must map to expansion channel 105");
      check(dynamicCatalog.channelIdForStage("TEST_Arena01") == null, "TEST_ stage must be blocked");
      check(dynamicCatalog.channelIdForStage("GM_Arena02") == null, "GM_ stage must be blocked");
      check(dynamicCatalog.channelIdForStage("HIDDEN_Arena03") == null, "HIDDEN_ stage must be blocked");
      check(dynamicCatalog.channelIdForStage("PRIVATE_Arena04") == null, "PRIVATE_ stage must be blocked");

      // 3. Verify rooms on expansion stages are aggregated into 0xDB71 while blocked/ghost rooms stay excluded.
      try (Database db = new Database(dbPath.toString())) {
        initSchema(db);
        seedCharacters(db);
        try (Connection conn = db.open()) {
          insertRoom(conn, 21, "扩展图公开房1", "RgCd03_St01", 101);
          insertSeat(conn, 101, 1001, 21, 0, "READY");
          insertSeat(conn, 102, 1002, 21, 1, "READY");

          insertRoom(conn, 22, "扩展图公开房2", "Stage_Arena_Ext", 103);
          insertSeat(conn, 103, 1003, 22, 0, "WAITING");

          // Blocked title / stage / ghost rooms on dynamic stages must never leak.
          insertRoom(conn, 23, "HIDDEN_秘密房", "RgCd03_St01", 108);
          insertSeat(conn, 108, 1008, 23, 0, "WAITING");

          insertRoom(conn, 24, "正常标题", "TEST_Arena01", 106);
          insertSeat(conn, 106, 1006, 24, 0, "WAITING");

          insertRoom(conn, 25, "幽灵房", "RgCd03_St01", 111);
          insertSeat(conn, 111, 1011, 25, 0, "WAITING");
        }

        AtomicLong clock = new AtomicLong(200_000L);
        L006AutoBattleChannelService service =
            new L006AutoBattleChannelService(
                dynamicCatalog, new L006ChannelRequestGuard(dynamicCatalog, clock::get));
        P12WaveStateDao dao = new P12WaveStateDao(db);

        ChannelQueryResult res = service.handleGetAutoBattleChannelList(dao, 101, new byte[0]);
        check(res.allowed() && res.channels().size() == 5, "dynamic catalog query must return 5 channels");
        ChannelSnapshot ch105 = res.channels().get(4);
        check(ch105.channelId() == L006ChannelCatalog.EXPANSION_CHANNEL_ID, "5th channel must be 105");
        check(ch105.activeRooms() == 2, "ch105 activeRooms expected 2, got " + ch105.activeRooms());
        check(ch105.activePlayers() == 3, "ch105 activePlayers expected 3, got " + ch105.activePlayers());

        List<ChannelEntry> wire =
            L006AutoBattleBroadcastCodec.decodeGetAutoBattleChannels(res.s2cPacket().body());
        check(wire.size() == 5 && wire.get(4).channelId() == 105
            && wire.get(4).activeRooms() == 2 && wire.get(4).activePlayers() == 3,
            "0xDB71 wire payload must carry expansion channel 105 stats");
      }
    } finally {
      if (previousRoot == null) {
        System.clearProperty("jfzr.resourceRoot");
      } else {
        System.setProperty("jfzr.resourceRoot", previousRoot);
      }
    }
  }

  private static void testCatalogAlignmentAndFourS2cCodecs() {
    // Verify p12_s2c_catalog.tsv alignment for all 4 S2C opcodes
    assertCatalogField(0xDB71, 0, "Channels", "array", 14449, 14652);
    assertCatalogField(0x5A13, 0, "PlayerId", "wstring", 0, 0);
    assertCatalogField(0x5A13, 1, "IsRoomOwner", "bool", 0, 0);
    assertCatalogField(0x9D9F, 0, "result", "array", 52541, 14652);
    assertCatalogField(0xC7A8, 0, "PlayerId", "wstring", 0, 0);
    check(OpcodeHash.hash16("Channels") == 14449, "Channels hash16 mismatch");
    check(OpcodeHash.hash16("result") == 52541, "result hash16 mismatch");

    // 1. 0xDB71 GetAutoBattleChannels (empty + populated)
    Packet emptyChannels = L006AutoBattleBroadcastCodec.encodeGetAutoBattleChannels(List.of());
    check(emptyChannels.opcode() == 0xDB71 && emptyChannels.body().length == 8,
        "empty 0xDB71 must be 8 bytes (tag16+type16+u32 count)");
    check(L006AutoBattleBroadcastCodec.decodeGetAutoBattleChannels(emptyChannels.body()).isEmpty(),
        "empty 0xDB71 decode mismatch");

    List<ChannelEntry> sampleChannels = List.of(
        new ChannelEntry(101, "新手自动对战频道", 0, 12, 6, 50),
        new ChannelEntry(104, "巅峰自动对战频道", 120_000, 4, 2, 30));
    Packet chPacket = L006AutoBattleBroadcastCodec.encodeGetAutoBattleChannels(sampleChannels);
    PacketReader chHeader = new PacketReader(chPacket.body());
    check(chHeader.u16() == 14449 && chHeader.u16() == 14652 && chHeader.u32() == 2L,
        "0xDB71 raw header bytes mismatch");
    List<ChannelEntry> decodedChannels =
        L006AutoBattleBroadcastCodec.decodeGetAutoBattleChannels(chPacket.body());
    check(sampleChannels.equals(decodedChannels), "0xDB71 round-trip mismatch");

    // 2. 0x5A13 RemovePlayerInStage (owner=true & owner=false)
    Packet rmStageOwner = L006AutoBattleBroadcastCodec.encodeRemovePlayerInStage("剑魔一号", true);
    check(rmStageOwner.opcode() == 0x5A13, "0x5A13 opcode mismatch");
    RemovePlayerInStagePayload decOwner =
        L006AutoBattleBroadcastCodec.decodeRemovePlayerInStage(rmStageOwner.body());
    check("剑魔一号".equals(decOwner.playerId()) && decOwner.isRoomOwner(), "0x5A13 owner round-trip failed");

    Packet rmStageGuest = L006AutoBattleBroadcastCodec.encodeRemovePlayerInStage("GuestHero", false);
    RemovePlayerInStagePayload decGuest =
        L006AutoBattleBroadcastCodec.decodeRemovePlayerInStage(rmStageGuest.body());
    check("GuestHero".equals(decGuest.playerId()) && !decGuest.isRoomOwner(), "0x5A13 guest round-trip failed");

    // 3. 0x9D9F SyncBattleResult (empty + multi-round)
    Packet emptySync = L006AutoBattleBroadcastCodec.encodeSyncBattleResult(List.of());
    check(emptySync.opcode() == 0x9D9F && emptySync.body().length == 8, "empty 0x9D9F must be 8 bytes");
    check(L006AutoBattleBroadcastCodec.decodeSyncBattleResult(emptySync.body()).isEmpty(),
        "empty 0x9D9F decode mismatch");

    List<BattleResultEntry> sampleResults = List.of(
        new BattleResultEntry(1, 0, "房主勇者", 1, 0, true),
        new BattleResultEntry(2, 1, "挑战者B", 1, 1, false));
    Packet syncPacket = L006AutoBattleBroadcastCodec.encodeSyncBattleResult(sampleResults);
    PacketReader syncHeader = new PacketReader(syncPacket.body());
    check(syncHeader.u16() == 52541 && syncHeader.u16() == 14652 && syncHeader.u32() == 2L,
        "0x9D9F raw header bytes mismatch");
    List<BattleResultEntry> decodedResults =
        L006AutoBattleBroadcastCodec.decodeSyncBattleResult(syncPacket.body());
    check(sampleResults.equals(decodedResults), "0x9D9F round-trip mismatch");

    // 4. 0xC7A8 RemovePlayerFromRoom
    Packet rmRoom = L006AutoBattleBroadcastCodec.encodeRemovePlayerFromRoom("离场玩家");
    check(rmRoom.opcode() == 0xC7A8, "0xC7A8 opcode mismatch");
    RemovePlayerFromRoomPayload decRoom =
        L006AutoBattleBroadcastCodec.decodeRemovePlayerFromRoom(rmRoom.body());
    check("离场玩家".equals(decRoom.playerId()), "0xC7A8 round-trip mismatch");
  }

  private static void testCodecNegativeRejection() {
    // Corrupted tag16 on 0xDB71
    byte[] badTag = new PacketWriter().u16(9999).u16(14652).u32(0).toByteArray();
    expectIllegalArg(() -> L006AutoBattleBroadcastCodec.decodeGetAutoBattleChannels(badTag), "bad tag16");

    // Trailing garbage byte on 0x9D9F
    byte[] trailing = new PacketWriter().u16(52541).u16(14652).u32(0).u8(0x7F).toByteArray();
    expectIllegalArg(() -> L006AutoBattleBroadcastCodec.decodeSyncBattleResult(trailing), "trailing bytes");

    // Invalid bool value (2) on 0x5A13
    byte[] validRmStage = L006AutoBattleBroadcastCodec.encodeRemovePlayerInStage("A", true).body();
    validRmStage[validRmStage.length - 1] = 2;
    expectIllegalArg(() -> L006AutoBattleBroadcastCodec.decodeRemovePlayerInStage(validRmStage), "bad bool");
  }

  private static void initSchema(Database db) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute(
          "CREATE TABLE game_character(id INTEGER PRIMARY KEY, account_id INTEGER NOT NULL, "
              + "name TEXT NOT NULL, level INTEGER NOT NULL DEFAULT 60, delete_at INTEGER)");
      st.execute(
          "CREATE TABLE p14_auto_room(id INTEGER PRIMARY KEY, title TEXT NOT NULL, "
              + "stage_id TEXT NOT NULL, owner_id INTEGER NOT NULL, cost INTEGER NOT NULL DEFAULT 0, "
              + "phase TEXT NOT NULL DEFAULT 'LOBBY', round_no INTEGER NOT NULL DEFAULT 1)");
      st.execute(
          "CREATE TABLE p14_auto_seat(character_id INTEGER PRIMARY KEY, account_id INTEGER NOT NULL, "
              + "room_id INTEGER NOT NULL, seat INTEGER NOT NULL, state TEXT NOT NULL)");
    }
  }

  private static void seedCharacters(Database db) throws Exception {
    String sql = "INSERT INTO game_character(id, account_id, name, level, delete_at) VALUES(?,?,?,?,?)";
    try (Connection conn = db.open(); PreparedStatement ps = conn.prepareStatement(sql)) {
      insertChar(ps, 101, 1001, "HostA", null);
      insertChar(ps, 102, 1002, "GuestA", null);
      insertChar(ps, 103, 1003, "HostB", null);
      insertChar(ps, 104, 1004, "DeletedGuest", 1700000000L);
      insertChar(ps, 105, 1005, "HostC", null);
      insertChar(ps, 106, 1006, "TestOwner", null);
      insertChar(ps, 107, 1007, "GmOwner", null);
      insertChar(ps, 108, 1008, "HiddenOwner", null);
      insertChar(ps, 109, 1009, "PrivateOwner", null);
      insertChar(ps, 110, 1010, "UnknownStageOwner", null);
      insertChar(ps, 111, 1011, "DeletedOwner", 1700000001L);
      insertChar(ps, 112, 1012, "NoSeatOwner", null);
    }
  }

  private static void seedRoomsAndSeats(Database db) throws Exception {
    try (Connection conn = db.open()) {
      // Valid public room 1 on channel 101 (2 live players)
      insertRoom(conn, 1, "公开休闲房", "RgCd01_St01", 101);
      insertSeat(conn, 101, 1001, 1, 0, "READY");
      insertSeat(conn, 102, 1002, 1, 1, "READY");

      // Valid public room 2 on channel 101 (1 live owner + 1 soft-deleted guest -> 1 live player)
      insertRoom(conn, 2, "萌新切磋", "RgCd01_St01", 103);
      insertSeat(conn, 103, 1003, 2, 0, "WAITING");
      insertSeat(conn, 104, 1004, 2, 1, "WAITING");

      // Valid public room 3 on channel 102 (1 live owner)
      insertRoom(conn, 3, "进阶对战", "RgCd01_St02", 105);
      insertSeat(conn, 105, 1005, 3, 0, "WAITING");

      // Filtered: TEST_ title prefix (lowercase + leading space)
      insertRoom(conn, 4, "  test_qa_room", "RgCd01_St01", 106);
      insertSeat(conn, 106, 1006, 4, 0, "WAITING");

      // Filtered: GM_ title prefix
      insertRoom(conn, 5, "GM_inspect", "RgCd01_St01", 107);
      insertSeat(conn, 107, 1007, 5, 0, "WAITING");

      // Filtered: HIDDEN_ title prefix
      insertRoom(conn, 6, "HIDDEN_secret", "RgCd01_St02", 108);
      insertSeat(conn, 108, 1008, 6, 0, "WAITING");

      // Filtered: PRIVATE_ stage_id prefix
      insertRoom(conn, 7, "正常标题", "PRIVATE_Arena99", 109);
      insertSeat(conn, 109, 1009, 7, 0, "WAITING");

      // Filtered: non-whitelisted stage_id
      insertRoom(conn, 8, "未公开地图房", "Stage_Dev_999", 110);
      insertSeat(conn, 110, 1010, 8, 0, "WAITING");

      // Filtered: ghost room with soft-deleted owner
      insertRoom(conn, 9, "幽灵房主", "RgCd01_St01", 111);
      insertSeat(conn, 111, 1011, 9, 0, "WAITING");

      // Filtered: ghost room with owner missing from seat=0
      insertRoom(conn, 10, "无座幽灵房", "RgCd01_St01", 112);
    }
  }

  private static void insertChar(
      PreparedStatement ps, int id, long accountId, String name, Long deleteAt) throws Exception {
    ps.setInt(1, id);
    ps.setLong(2, accountId);
    ps.setString(3, name);
    ps.setInt(4, 60);
    if (deleteAt == null) {
      ps.setNull(5, java.sql.Types.BIGINT);
    } else {
      ps.setLong(5, deleteAt);
    }
    ps.executeUpdate();
  }

  private static void insertRoom(
      Connection conn, int id, String title, String stageId, int ownerId) throws Exception {
    String sql = "INSERT INTO p14_auto_room(id, title, stage_id, owner_id, cost) VALUES(?,?,?,?,0)";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, id);
      ps.setString(2, title);
      ps.setString(3, stageId);
      ps.setInt(4, ownerId);
      ps.executeUpdate();
    }
  }

  private static void insertSeat(
      Connection conn, int charId, long accountId, int roomId, int seat, String state)
      throws Exception {
    String sql = "INSERT INTO p14_auto_seat(character_id, account_id, room_id, seat, state) VALUES(?,?,?,?,?)";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, charId);
      ps.setLong(2, accountId);
      ps.setInt(3, roomId);
      ps.setInt(4, seat);
      ps.setString(5, state);
      ps.executeUpdate();
    }
  }

  private static byte[] buildFilter(
      int channelId, int minPower, int maxPower, int page, int pageSize) {
    return new PacketWriter()
        .u32(channelId)
        .u32(minPower)
        .u32(maxPower)
        .u32(page)
        .u32(pageSize)
        .toByteArray();
  }

  private static void assertCatalogField(
      int opcode, int fieldIndex, String name, String type, int tag16, int type16) {
    S2cSchema schema = P12BinaryWireCodec.s2cSchema(opcode);
    check(schema != null, "missing S2C catalog schema for opcode 0x" + Integer.toHexString(opcode));
    FieldSpec spec = schema.fields().get(fieldIndex);
    check(name.equals(spec.name()) && type.equals(spec.type())
        && spec.tag16() == tag16 && spec.type16() == type16,
        "catalog mismatch for opcode 0x" + Integer.toHexString(opcode) + " field " + name);
  }

  private static int scalarInt(Connection conn, String sql) throws Exception {
    try (PreparedStatement ps = conn.prepareStatement(sql); ResultSet rs = ps.executeQuery()) {
      check(rs.next(), "scalar query returned empty");
      return rs.getInt(1);
    }
  }

  private static void checkRejected(ChannelQueryResult result, String expectedReason) {
    check(!result.allowed(), "expected rejection " + expectedReason + " but was allowed");
    check(expectedReason.equals(result.rejectReason()),
        "expected rejectReason=" + expectedReason + ", got=" + result.rejectReason());
    check(result.s2cPacket() == null, "rejected query must not emit S2C packet");
  }

  private static void expectIllegalArg(Runnable action, String label) {
    try {
      action.run();
    } catch (IllegalArgumentException expected) {
      return;
    }
    throw new AssertionError("expected IllegalArgumentException for " + label);
  }

  private static void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError(message);
    }
  }
}
