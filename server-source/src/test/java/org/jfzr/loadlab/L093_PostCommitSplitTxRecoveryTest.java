// 【模块职责】以 SQLite 故障注入复现 L093 提交后统计异常并验证隔离守卫恢复契约。
// 【上游入口与下游输出】独立 main 入口运行于临时 SQLite 库，校验 Phase9/P12 回包、同步帧与账本一致性。
// 【线程模型与不变量】每次运行使用独立临时目录并在 finally 清理，不触碰存量数据库或配置。
// 【安全修改指南（供人类与轻量 AI 阅读）】使用 javac --release 21 编译并以 java -ea 直接执行。

package org.jfzr.loadlab;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.UUID;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.feature.P12WaveHandlers;
import org.jfzr.feature.P12WaveRouter;
import org.jfzr.feature.Phase9Endgame;
import org.jfzr.feature.Phase9GameplayRouter;
import org.jfzr.protocol.FrameCodec;
import org.jfzr.protocol.NativeStructuredCodec;
import org.jfzr.protocol.OpcodeHash;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.redteam.guards.L093_PostCommitTelemetryIsolationGuard;
import org.jfzr.redteam.guards.L093_PostCommitTelemetryIsolationGuard.FailureRecord;
import org.jfzr.session.Session;

/**
 * Chaos fault-injection regression for L093 post-commit split-transaction telemetry isolation.
 *
 * <p>Covers:
 * 1. Baseline ReproE2 (unguarded): injecting SQLITE_IOERR on p9_wire_statistics throws SQLException
 *    and yields reply=null while gold (1000000 -> 999800) and stock (10 -> 9) already committed.
 * 2. Guarded Phase9 market buy (0x3356) under SQLITE_IOERR and SQLITE_BUSY: S2C reply delivered,
 *    guard counter incremented by 1 per fault, disk ledger zero discrepancy.
 * 3. Guarded Phase9 plant harvest (0x4C03) + plantAccountSync (0xC911) under SQLITE_IOERR and
 *    SQLITE_BUSY: both reply and sync frame delivered, counter incremented, zero discrepancy.
 * 4. P12 recordHit baseline vs guarded under SQLITE_IOERR and SQLITE_BUSY: unguarded drops
 *    replySink delivery after business write commits; guarded delivers replySink packet and
 *    records degraded failure count.
 * 5. Business rejection pass-through: BusinessRejectionException, IllegalArgumentException, and
 *    ArithmeticException propagate untouched without incrementing telemetry failure counter.
 */
public final class L093_PostCommitSplitTxRecoveryTest {
  private static final long FIXED_EPOCH_SECONDS = 1_720_000_000L;
  private static final long INITIAL_GOLD = 1_000_000L;
  private static final long OFFER_PRICE = 200L;
  private static final int INITIAL_STOCK = 10;
  private static final int OP_MARKET_BUY = 0x3356;
  private static final int S2C_MARKET_BUY = 0x5380;
  private static final int OP_PLANT_HARVEST = 0x4C03;
  private static final int S2C_PLANT_HARVEST = 0x044B;
  private static final int S2C_PLANT_ACCOUNT_SYNC = 0xC911;

  private static int assertions;

  private L093_PostCommitSplitTxRecoveryTest() {}

  public static void main(String[] args) throws Exception {
    Path tempDir = Files.createTempDirectory("l093-split-tx-recovery-");
    try {
      verifyBaselineReproE2Unguarded(tempDir);
      verifyGuardedPhase9MarketBuy(tempDir);
      verifyGuardedPhase9PlantHarvestAndAccountSync(tempDir);
      verifyP12RecordHitBaselineAndGuarded(tempDir);
      verifyBusinessRejectionPassThrough();
      System.out.println("L093_PostCommitSplitTxRecoveryTest PASSED (" + assertions + " assertions)");
    } finally {
      L093_PostCommitTelemetryIsolationGuard.resetForTest();
      deleteRecursively(tempDir);
    }
  }

  private static SoloBalance soloBalance() {
    Properties properties = new Properties();
    properties.setProperty("singleplayer.rebalance.enabled", "true");
    return SoloBalance.from(properties);
  }

  private static void verifyBaselineReproE2Unguarded(Path rootDir) throws Exception {
    Path dbPath = rootDir.resolve("repro_e2_baseline.db");
    Clock clock = Clock.fixed(Instant.ofEpochSecond(FIXED_EPOCH_SECONDS), ZoneOffset.UTC);
    try (Database db = new Database(dbPath.toString(), soloBalance())) {
      seedPhase9Fixture(rootDir, db, 1001L);
      installStatisticsFaultTrigger(db, "SQLITE_IOERR: injected disk I/O error on p9_wire_statistics");
      Phase9Endgame game = new Phase9Endgame(db, 1L, rootDir.toString(), clock);
      Packet buyRequest =
          buildNativeRequest(OP_MARKET_BUY, new PacketWriter().u64(1001L).u16(1).toByteArray());

      Packet reply = null;
      Throwable caught = null;
      try {
        reply = Phase9GameplayRouter.dispatch(game, buyRequest, null, 1, 0L);
      } catch (Throwable failure) {
        caught = failure;
      }

      check(caught instanceof SQLException, "ReproE2 baseline must throw SQLException");
      check(
          caught.getMessage() != null && caught.getMessage().contains("SQLITE_IOERR"),
          "ReproE2 baseline SQLException must carry SQLITE_IOERR");
      check(reply == null, "ReproE2 baseline must lose S2C reply (reply=null)");
      check(queryGold(db, 1L) == 999_800L, "ReproE2 baseline gold must already be 999800 on disk");
      check(queryStock(db, 1001L) == 9, "ReproE2 baseline stock must already be 9 on disk");
    }
  }

  private static void verifyGuardedPhase9MarketBuy(Path rootDir) throws Exception {
    L093_PostCommitTelemetryIsolationGuard.resetForTest();
    List<FailureRecord> warnings = new ArrayList<>();
    L093_PostCommitTelemetryIsolationGuard.setWarningCallback((record, err) -> warnings.add(record));

    Path dbPath = rootDir.resolve("p9_market_guarded.db");
    Clock clock = Clock.fixed(Instant.ofEpochSecond(FIXED_EPOCH_SECONDS), ZoneOffset.UTC);
    try (Database db = new Database(dbPath.toString(), soloBalance())) {
      seedPhase9Fixture(rootDir, db, 1002L);
      Phase9Endgame game = new Phase9Endgame(db, 1L, rootDir.toString(), clock);

      runGuardedMarketBuyFaultCase(
          db, game, 1002L, "SQLITE_IOERR: injected p9_wire_statistics IO failure", 1L, 999_800L, 9);
      runGuardedMarketBuyFaultCase(
          db, game, 1002L, "SQLITE_BUSY: database is locked on p9_wire_statistics", 2L, 999_600L, 8);

      check(warnings.size() == 2, "Market guarded path must emit 2 warning callbacks");
      check("p9.observe.expansion".equals(warnings.get(0).channelTag()), "First warning channel tag");
      check(warnings.get(0).message().contains("SQLITE_IOERR"), "First warning reason SQLITE_IOERR");
      check(warnings.get(1).message().contains("SQLITE_BUSY"), "Second warning reason SQLITE_BUSY");
      check(
          L093_PostCommitTelemetryIsolationGuard.lastFailureSummary().contains("SQLITE_BUSY"),
          "Last failure summary must reflect SQLITE_BUSY");
    }
  }

  private static void runGuardedMarketBuyFaultCase(
      Database db,
      Phase9Endgame game,
      long offerId,
      String faultMessage,
      long expectedFailures,
      long expectedGold,
      int expectedStock)
      throws Exception {
    installStatisticsFaultTrigger(db, faultMessage);
    game.buy(offerId, 1, UUID.randomUUID());

    Packet reply =
        L093_PostCommitTelemetryIsolationGuard.guardPostCommit(
            "p9.observe.expansion",
            () -> new Packet(S2C_MARKET_BUY, new PacketWriter().u32(0).toByteArray()),
            () -> writeWireStatistics(db, 1L, OP_MARKET_BUY, true, FIXED_EPOCH_SECONDS));

    check(reply != null && reply.opcode() == S2C_MARKET_BUY, "Guarded market reply must be non-null");
    check(reply.bodyLength() >= 4 && reply.body()[0] == 0, "Guarded market reply must indicate success");
    check(
        L093_PostCommitTelemetryIsolationGuard.failedTelemetryWrites() == expectedFailures,
        "Guard failure counter must equal " + expectedFailures);
    check(queryGold(db, 1L) == expectedGold, "Disk gold must match committed buy: " + expectedGold);
    check(
        queryStock(db, offerId) == expectedStock,
        "Disk stock must match committed buy: " + expectedStock);
  }

  private static void verifyGuardedPhase9PlantHarvestAndAccountSync(Path rootDir) throws Exception {
    L093_PostCommitTelemetryIsolationGuard.resetForTest();
    List<FailureRecord> warnings = new ArrayList<>();
    L093_PostCommitTelemetryIsolationGuard.setWarningCallback((record, err) -> warnings.add(record));

    Path dbPath = rootDir.resolve("p9_plant_sync_guarded.db");
    Clock clock = Clock.fixed(Instant.ofEpochSecond(FIXED_EPOCH_SECONDS), ZoneOffset.UTC);
    try (Database db = new Database(dbPath.toString(), soloBalance())) {
      seedPhase9Fixture(rootDir, db, 1003L);
      Phase9Endgame game = new Phase9Endgame(db, 1L, rootDir.toString(), clock);

      runGuardedPlantHarvestCase(
          db, game, 0, "SQLITE_IOERR: injected p9_wire_statistics IO failure", 1L);
      runGuardedPlantHarvestCase(
          db, game, 1, "SQLITE_BUSY: database is locked on p9_wire_statistics", 2L);

      check(warnings.size() == 2, "Plant guarded path must emit 2 warning callbacks");
      check("p9.observe.supported".equals(warnings.get(0).channelTag()), "Plant warning channel tag");
      check(game.count("P9_Essence") >= 4, "Harvested P9_Essence must match two committed harvests");
    }
  }

  private static void runGuardedPlantHarvestCase(
      Database db, Phase9Endgame game, int slot, String faultMessage, long expectedFailures)
      throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps =
            conn.prepareStatement(
                "INSERT INTO p9_garden(owner,slot,kind,ready) VALUES(?,?,?,?)")) {
      ps.setLong(1, 1L);
      ps.setInt(2, slot);
      ps.setString(3, "Plant_Drogon_Egg");
      ps.setLong(4, FIXED_EPOCH_SECONDS - 10L);
      ps.executeUpdate();
    }
    installStatisticsFaultTrigger(db, faultMessage);

    game.harvest(slot);
    List<Packet> frames =
        L093_PostCommitTelemetryIsolationGuard.guardPostCommit(
            "p9.observe.supported",
            () ->
                List.of(
                    new Packet(
                        S2C_PLANT_HARVEST,
                        new PacketWriter().u32(0).u8(slot == 0 ? 1 : 0).u32(slot).toByteArray()),
                    buildPlantAccountSyncPacket(db, 1L)),
            () -> writeWireStatistics(db, 1L, OP_PLANT_HARVEST, true, FIXED_EPOCH_SECONDS));

    check(frames != null && frames.size() == 2, "Harvest reply + plantAccountSync must both emit");
    check(frames.get(0).opcode() == S2C_PLANT_HARVEST && frames.get(0).body()[0] == 0, "Harvest S2C ok");
    check(
        frames.get(1).opcode() == S2C_PLANT_ACCOUNT_SYNC && frames.get(1).bodyLength() > 0,
        "plantAccountSync 0xC911 frame must be non-empty");
    check(
        L093_PostCommitTelemetryIsolationGuard.failedTelemetryWrites() == expectedFailures,
        "Plant guard failure counter must equal " + expectedFailures);
    check(queryGardenSlotCount(db, 1L, slot) == 0, "Harvested garden slot must be cleared on disk");
  }

  private static void verifyP12RecordHitBaselineAndGuarded(Path rootDir) throws Exception {
    L093_PostCommitTelemetryIsolationGuard.resetForTest();
    List<FailureRecord> warnings = new ArrayList<>();
    L093_PostCommitTelemetryIsolationGuard.setWarningCallback((record, err) -> warnings.add(record));

    Path dbPath = rootDir.resolve("p12_record_hit.db");
    int opcode = P12WaveHandlers.OP_ROLL_DICE;
    P12BinaryWireCodec.RouteSchema routeSchema = P12BinaryWireCodec.route(opcode);
    check(routeSchema != null && routeSchema.emitsReply(), "P12 OP_ROLL_DICE must emit S2C reply");

    try (Database db = new Database(dbPath.toString(), soloBalance())) {
      try {
        P12WaveStateDao stateDao = new P12WaveStateDao(db, null);
        try (Connection conn = db.open()) {
          stateDao.ensureSchema(conn);
        }
        Session session = new Session("l093-p12", null, null);
        session.characterId(7001);
        session.playerSerial(42001);
        session.account("L093Tester");

        // Control group (unguarded): standalone P12WaveStateDao (batchEngine=null) runs recordHit
        // synchronously after applyBusinessLogic commits, throwing IllegalStateException before
        // replySink.accept(replyPacket) can run.
        installP12AuditFaultTrigger(db, "SQLITE_IOERR: injected p12_wave_audit_log IO failure");
        List<Packet> baselineReplies = new ArrayList<>();
        Throwable baselineFailure = null;
        Packet baselineReq = new Packet(opcode, new PacketWriter().u32(101).toByteArray());
        try {
          Map<String, Object> baselineOverrides =
              P12WaveHandlers.applyBusinessLogic(null, stateDao, session, routeSchema, baselineReq);
          stateDao.recordHit(
              session.characterId(),
              routeSchema.wave(),
              routeSchema.systemName(),
              routeSchema.c2sOpcode(),
              routeSchema.s2cOpcode(),
              baselineReq.bodyLength());
          baselineReplies.add(P12BinaryWireCodec.encodeReply(routeSchema, baselineOverrides));
        } catch (Throwable failure) {
          baselineFailure = failure;
        }
        check(
            baselineFailure instanceof IllegalStateException,
            "P12 unguarded synchronous recordHit must fail with IllegalStateException on IOERR");
        check(baselineReplies.isEmpty(), "P12 unguarded path must drop replySink packet");
        check(
            !"unset".equals(stateDao.getPreference(7001, "last_dice_roll", "unset")),
            "P12 business state must already be committed on disk despite recordHit failure");

        // Guarded group: SQLITE_IOERR and SQLITE_BUSY isolated, replySink receives full S2C packet.
        runGuardedP12Case(
            db, stateDao, session, routeSchema, 102,
            "SQLITE_IOERR: injected p12_wave_audit_log IO failure", 1L);
        runGuardedP12Case(
            db, stateDao, session, routeSchema, 103,
            "SQLITE_BUSY: database is locked on p12_wave_audit_log", 2L);

        check(warnings.size() == 2, "P12 guarded path must emit 2 warning callbacks");
        check("p12.recordHit".equals(warnings.get(0).channelTag()), "P12 warning channel tag");
        check(warnings.get(0).message().contains("SQLITE_IOERR"), "P12 warning reason SQLITE_IOERR");
        check(warnings.get(1).message().contains("SQLITE_BUSY"), "P12 warning reason SQLITE_BUSY");
      } finally {
        P12WaveRouter.shutdownBatchEngine(db);
      }
    }
  }

  private static void runGuardedP12Case(
      Database db,
      P12WaveStateDao stateDao,
      Session session,
      P12BinaryWireCodec.RouteSchema routeSchema,
      int roundId,
      String faultMessage,
      long expectedFailures)
      throws Exception {
    installP12AuditFaultTrigger(db, faultMessage);
    Packet request = new Packet(routeSchema.c2sOpcode(), new PacketWriter().u32(roundId).toByteArray());
    List<Packet> replySink = new ArrayList<>();

    Map<String, Object> overrides =
        P12WaveHandlers.applyBusinessLogic(null, stateDao, session, routeSchema, request);
    L093_PostCommitTelemetryIsolationGuard.runBestEffort(
        "p12.recordHit",
        () ->
            stateDao.recordHit(
                session.characterId(),
                routeSchema.wave(),
                routeSchema.systemName(),
                routeSchema.c2sOpcode(),
                routeSchema.s2cOpcode(),
                request.bodyLength()));
    Packet replyPacket = P12BinaryWireCodec.encodeReply(routeSchema, overrides);
    replySink.add(replyPacket);

    check(replySink.size() == 1 && replySink.get(0) != null, "Guarded P12 replySink must receive packet");
    check(
        replySink.get(0).opcode() == routeSchema.s2cOpcode(),
        "Guarded P12 reply opcode must match route schema");
    check(
        L093_PostCommitTelemetryIsolationGuard.failedTelemetryWrites() == expectedFailures,
        "P12 guard failure counter must equal " + expectedFailures);
    String expectedRoll = String.valueOf(overrides.get("RandomNumber"));
    check(
        expectedRoll.equals(stateDao.getPreference(7001, "last_dice_roll", "unset")),
        "P12 persisted roll must match committed override " + expectedRoll);
  }

  private static void verifyBusinessRejectionPassThrough() {
    L093_PostCommitTelemetryIsolationGuard.resetForTest();
    assertRethrown(
        P12WaveStateDao.BusinessRejectionException.class,
        "inventory full",
        () ->
            L093_PostCommitTelemetryIsolationGuard.runBestEffort(
                "p12.business",
                () -> {
                  throw new P12WaveStateDao.BusinessRejectionException("inventory full");
                }));
    assertRethrown(
        IllegalArgumentException.class,
        "invalid slot",
        () ->
            L093_PostCommitTelemetryIsolationGuard.runBestEffort(
                "p9.business",
                () -> {
                  throw new IllegalArgumentException("invalid slot");
                }));
    assertRethrown(
        ArithmeticException.class,
        "gold overflow",
        () ->
            L093_PostCommitTelemetryIsolationGuard.guardPostCommit(
                "p9.reply",
                () -> {
                  throw new ArithmeticException("gold overflow");
                },
                () -> {}));
    check(
        L093_PostCommitTelemetryIsolationGuard.failedTelemetryWrites() == 0L,
        "Business rejections must never increment telemetry failure counter");
  }

  private static <T extends Throwable> void assertRethrown(
      Class<T> expectedType, String expectedMsg, L093_PostCommitTelemetryIsolationGuard.ThrowingRunnable action) {
    try {
      action.run();
    } catch (Throwable thrown) {
      check(expectedType.isInstance(thrown), "Must rethrow " + expectedType.getSimpleName());
      check(expectedMsg.equals(thrown.getMessage()), "Must preserve exception message");
      return;
    }
    throw new AssertionError("Expected " + expectedType.getSimpleName() + " to be rethrown");
  }

  private static void seedPhase9Fixture(Path rootDir, Database db, long offerId) throws Exception {
    Path sdb = Files.createDirectories(rootDir.resolve("Common/Database"));
    Files.writeString(
        sdb.resolve("PlantInfo_CN.xml"),
        "<allm><Objects><item><Id value=\"Plant_Drogon_Egg\"/></item></Objects></allm>");
    db.applySchema();
    Phase9Endgame.install(db);
    long epoch = FIXED_EPOCH_SECONDS / 1800L;
    try (Connection conn = db.open();
        Statement stmt = conn.createStatement()) {
      stmt.execute("INSERT INTO account(id,login,password_hash) VALUES(10,'l093_player','')");
      stmt.execute(
          "INSERT INTO game_character(id,account_id,slot_index,name,class_id,level,gold)"
              + " VALUES(1,10,0,'L093Hero',1,60," + INITIAL_GOLD + ")");
      stmt.execute("CREATE TABLE IF NOT EXISTS ItemInfo(row_id INTEGER PRIMARY KEY,Id TEXT)");
      stmt.execute("INSERT INTO ItemInfo(Id) VALUES('Material_A')");
      stmt.execute(
          "INSERT INTO p9_market(oid,epoch,item,price,stock) VALUES("
              + offerId + "," + epoch + ",'Material_A'," + OFFER_PRICE + "," + INITIAL_STOCK + ")");
    }
  }

  private static void installStatisticsFaultTrigger(Database db, String faultMessage)
      throws SQLException {
    try (Connection conn = db.open();
        Statement stmt = conn.createStatement()) {
      stmt.execute("DROP TRIGGER IF EXISTS l093_fault_p9_wire_statistics");
      stmt.execute(
          "CREATE TRIGGER l093_fault_p9_wire_statistics BEFORE INSERT ON p9_wire_statistics "
              + "BEGIN SELECT RAISE(ABORT, '" + faultMessage.replace("'", "''") + "'); END");
    }
  }

  private static void installP12AuditFaultTrigger(Database db, String faultMessage)
      throws SQLException {
    try (Connection conn = db.open();
        Statement stmt = conn.createStatement()) {
      stmt.execute("DROP TRIGGER IF EXISTS l093_fault_p12_audit_log");
      stmt.execute(
          "CREATE TRIGGER l093_fault_p12_audit_log BEFORE INSERT ON p12_wave_audit_log "
              + "BEGIN SELECT RAISE(ABORT, '" + faultMessage.replace("'", "''") + "'); END");
    }
  }

  private static void writeWireStatistics(
      Database db, long owner, int opcode, boolean accepted, long nowSec) throws SQLException {
    try (Connection conn = db.open();
        PreparedStatement ps =
            conn.prepareStatement(
                "INSERT INTO p9_wire_statistics VALUES(?,?,?,?,?) "
                    + "ON CONFLICT(owner,op) DO UPDATE SET "
                    + "accepted=accepted+excluded.accepted,denied=denied+excluded.denied,"
                    + "last_at=excluded.last_at")) {
      ps.setLong(1, owner);
      ps.setInt(2, opcode);
      ps.setInt(3, accepted ? 1 : 0);
      ps.setInt(4, accepted ? 0 : 1);
      ps.setLong(5, nowSec);
      ps.executeUpdate();
    }
  }

  private static Packet buildPlantAccountSyncPacket(Database db, long characterId) throws Exception {
    List<Map<String, Object>> harvested = new ArrayList<>();
    try (Connection conn = db.open();
        PreparedStatement ps =
            conn.prepareStatement(
                "SELECT p.plant_id, p.harvest_count FROM p9_plant_harvest p "
                    + "JOIN game_character c ON c.account_id = p.account_id WHERE c.id = ?")) {
      ps.setLong(1, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          long keyHash = OpcodeHash.hash(rs.getString(1));
          harvested.add(Map.of("Key", keyHash, "Value", rs.getInt(2)));
        }
      }
    }
    Map<String, Object> state = new LinkedHashMap<>();
    state.put("HarvestedPlants", harvested);
    state.put("RewardedPlantCollectionIndices", List.of());
    return new Packet(S2C_PLANT_ACCOUNT_SYNC, NativeStructuredCodec.encode(S2C_PLANT_ACCOUNT_SYNC, state));
  }

  private static Packet buildNativeRequest(int op, byte[] payload) {
    byte[] wrapped = Arrays.copyOf(payload, payload.length + 3);
    int crc = 0;
    PacketWriter header =
        new PacketWriter()
            .u16(FrameCodec.HEADER_LEN + wrapped.length)
            .u16(FrameCodec.HASH_NETSTREAM)
            .u16(op);
    for (byte v : header.bytes(payload).u8(0).toByteArray()) {
      crc ^= (v & 0xFF) << 8;
      for (int i = 0; i < 8; i++) {
        crc = ((crc << 1) ^ ((crc & 0x8000) != 0 ? 0x8005 : 0)) & 0xFFFF;
      }
    }
    wrapped[wrapped.length - 2] = (byte) (crc >>> 8);
    wrapped[wrapped.length - 1] = (byte) crc;
    return new Packet(op, wrapped);
  }

  private static long queryGold(Database db, long characterId) throws SQLException {
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement("SELECT gold FROM game_character WHERE id=?")) {
      ps.setLong(1, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        check(rs.next(), "Character row must exist");
        return rs.getLong(1);
      }
    }
  }

  private static int queryStock(Database db, long offerId) throws SQLException {
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement("SELECT stock FROM p9_market WHERE oid=?")) {
      ps.setLong(1, offerId);
      try (ResultSet rs = ps.executeQuery()) {
        check(rs.next(), "Market offer row must exist");
        return rs.getInt(1);
      }
    }
  }

  private static int queryGardenSlotCount(Database db, long owner, int slot) throws SQLException {
    try (Connection conn = db.open();
        PreparedStatement ps =
            conn.prepareStatement("SELECT count(*) FROM p9_garden WHERE owner=? AND slot=?")) {
      ps.setLong(1, owner);
      ps.setInt(2, slot);
      try (ResultSet rs = ps.executeQuery()) {
        check(rs.next(), "Count query must return a row");
        return rs.getInt(1);
      }
    }
  }

  private static void check(boolean condition, String label) {
    assertions++;
    if (!condition) {
      throw new AssertionError("L093 assertion #" + assertions + " failed: " + label);
    }
  }

  private static void deleteRecursively(Path root) {
    try (var walk = Files.walk(root)) {
      walk.sorted((a, b) -> b.compareTo(a)).forEach(p -> {
        try {
          Files.deleteIfExists(p);
        } catch (Exception ignored) {
          // Best-effort temp cleanup.
        }
      });
    } catch (Exception ignored) {
      // Best-effort temp cleanup.
    }
  }
}
