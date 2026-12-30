// 【模块职责】验证 0xA027 (OP_SERVANT_RIDE) 已从 P12WaveHandlers 排除且不再经由 ContractAndLuckyService 写入 e2_servant_state。
// 【上游入口与下游输出】在隔离临时 SQLite 库上调用 P12WaveRouter、P12WaveHandlers、ContractAndLuckyService 及权威服务校验读写边界。
// 【线程模型与不变量】单线程独立临时库，退出前关闭批处理引擎并清理临时目录；未拥有随从/坐骑发送 0xA027 严禁写入 e2_servant_state。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更 0xA027 或 0x1089 路由后运行 java -ea org.jfzr.feature.ServantRideRouteExclusionRegression。

package org.jfzr.feature;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.protocol.OpcodeHash;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.session.Session;

public final class ServantRideRouteExclusionRegression {
  private static final int UNOWNED_CHAR_ID = 9001;
  private static final int FORGED_VEHICLE_HASH = 0x12345678;
  private static final long NOW_EPOCH = 1_700_000_000L;

  private ServantRideRouteExclusionRegression() {}

  private static void check(boolean condition, String label) {
    if (!condition) {
      throw new AssertionError("ServantRideRouteExclusionRegression failed: " + label);
    }
  }

  public static void main(String[] args) throws Exception {
    Path tmpDir = Files.createTempDirectory("servant-ride-excl-");
    Path dbPath = tmpDir.resolve("servant_excl.db");
    try (Database db = new Database(dbPath.toString())) {
      try {
        seedSchema(db);
        verifyP12RouteExclusion(db);
        verifyContractServiceDirectRejection(db);
        verifyRideVehicleCompatibility(db);
        verifyAuthoritativeServicesRejectUnowned(db);
      } finally {
        P12WaveRouter.shutdownBatchEngine(db);
      }
      System.out.println("PASS ServantRideRouteExclusionRegression");
    } finally {
      try (var stream = Files.walk(tmpDir)) {
        stream.sorted((a, b) -> b.compareTo(a)).forEach(p -> p.toFile().delete());
      }
    }
  }

  private static void seedSchema(Database db) throws Exception {
    ContractAndLuckyService.ensureSchema(db);
    PetAndServantLifecycleService.ensureSchema(db);
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      VehicleValidationService.ensureSchema(conn);
      st.execute(
          "CREATE TABLE IF NOT EXISTS game_character ("
              + "id INTEGER PRIMARY KEY, account_id INTEGER NOT NULL, name TEXT NOT NULL, delete_at TEXT)");
      st.execute(
          "INSERT INTO game_character(id, account_id, name) VALUES ("
              + UNOWNED_CHAR_ID + ", 1, 'NoMountHero'), ("
              + (UNOWNED_CHAR_ID + 1) + ", 1, 'VehicleHero')");
    }
  }

  private static void verifyP12RouteExclusion(Database db) throws Exception {
    Session session = new Session("servant-excl-test", null, null);
    session.characterId(UNOWNED_CHAR_ID);
    session.playerSerial(70001);
    session.account("NoMountHero");

    byte[] forgedMountBody = new PacketWriter().u32(FORGED_VEHICLE_HASH).u8(1).toByteArray();
    Packet mountPacket = new Packet(ContractAndLuckyService.OP_SERVANT_RIDE, forgedMountBody);
    List<Packet> replies = new ArrayList<>();
    check(P12WaveRouter.dispatch(db, session, mountPacket, replies::add), "0xA027 dispatched");
    check(replies.isEmpty(), "0xA027 has no S2C reply");
    check(countServantStateRows(db, UNOWNED_CHAR_ID) == 0,
        "P12WaveRouter dispatch of 0xA027 must not write e2_servant_state");

    P12WaveStateDao dao = new P12WaveStateDao(db, P12WaveRouter.batchEngineFor(db));
    P12BinaryWireCodec.RouteSchema schema =
        P12BinaryWireCodec.route(ContractAndLuckyService.OP_SERVANT_RIDE);
    check(schema != null, "0xA027 schema exists");
    P12WaveHandlers.applyBusinessLogic(dao, session, schema, mountPacket);
    check(countServantStateRows(db, UNOWNED_CHAR_ID) == 0,
        "P12WaveHandlers.applyBusinessLogic of 0xA027 must not write e2_servant_state");
  }

  private static void verifyContractServiceDirectRejection(Database db) throws Exception {
    byte[] forgedMountBody = new PacketWriter().u32(FORGED_VEHICLE_HASH).u8(1).toByteArray();
    var pktRes = ContractAndLuckyService.handlePacket(
        db, UNOWNED_CHAR_ID, new Packet(ContractAndLuckyService.OP_SERVANT_RIDE, forgedMountBody),
        NOW_EPOCH);
    check(!pktRes.accepted(), "ContractAndLuckyService.handlePacket rejects 0xA027");
    check("use_authoritative_servant_service".equals(pktRes.reason()), "explicit rejection reason");

    var opMountRes = ContractAndLuckyService.handleServantOp(
        db, UNOWNED_CHAR_ID, ContractAndLuckyService.OP_SERVANT_RIDE,
        FORGED_VEHICLE_HASH, true, NOW_EPOCH);
    check(!opMountRes.accepted(), "handleServantOp rejects 0xA027 mount");

    var opDismountRes = ContractAndLuckyService.handleServantOp(
        db, UNOWNED_CHAR_ID, ContractAndLuckyService.OP_SERVANT_RIDE, 0, false, NOW_EPOCH);
    check(!opDismountRes.accepted(), "handleServantOp rejects 0xA027 dismount");

    check(countServantStateRows(db, UNOWNED_CHAR_ID) == 0,
        "Direct 0xA027 calls must never write e2_servant_state");
  }

  private static void verifyRideVehicleCompatibility(Database db) throws Exception {
    check(ContractAndLuckyService.SUPPORTED_OPCODES.size() == 16,
        "SUPPORTED_OPCODES size remains 16");
    var zeroRejected = ContractAndLuckyService.handleServantOp(
        db, UNOWNED_CHAR_ID + 1, ContractAndLuckyService.OP_SERVANT_RIDE_VEHICLE,
        0, true, NOW_EPOCH);
    check(!zeroRejected.accepted(), "OP_SERVANT_RIDE_VEHICLE rejects zero vehicleHash");

    var mounted = ContractAndLuckyService.handleServantOp(
        db, UNOWNED_CHAR_ID + 1, ContractAndLuckyService.OP_SERVANT_RIDE_VEHICLE,
        777, true, NOW_EPOCH);
    check(mounted.accepted(), "OP_SERVANT_RIDE_VEHICLE legacy test call remains compatible");
  }

  private static void verifyAuthoritativeServicesRejectUnowned(Database db) {
    PetAndServantLifecycleService lifecycle = new PetAndServantLifecycleService(db);
    boolean servantRejected = false;
    try {
      lifecycle.mountServant(UNOWNED_CHAR_ID, "Servant_Unowned", 999L);
    } catch (PetAndServantLifecycleService.LifecycleException ex) {
      servantRejected = ex.reason() == PetAndServantLifecycleService.Reason.SERVANT_NOT_AUTHORIZED;
    }
    check(servantRejected, "PetAndServantLifecycleService rejects unauthorized servant");
    check(lifecycle.getServantRideState(UNOWNED_CHAR_ID).isEmpty(),
        "No authoritative servant ride state persisted for unauthorized mount");

    int unownedHash = (int) OpcodeHash.hash("Vehicle_Unowned_Forged");
    var vehicleOutcome = VehicleValidationService.validateAndBuild(
        db, UNOWNED_CHAR_ID, 70001, unownedHash);
    check(!vehicleOutcome.allowed()
            && vehicleOutcome.result() == VehicleValidationService.RESULT_NOT_OWNED,
        "VehicleValidationService rejects unowned vehicle");
  }

  private static int countServantStateRows(Database db, long characterId) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps =
            conn.prepareStatement("SELECT count(*) FROM e2_servant_state WHERE character_id=?")) {
      ps.setLong(1, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : 0;
      }
    }
  }
}
