// 【模块职责】回归验证坐骑 fail-closed 场景/存活/PvP 纵深门禁、只读连接缺表安全降级、外键级联一致性、软删除隔离与重复下马广播抑制。
// 【上游入口与下游输出】在隔离临时 SQLite 库上验证 VehicleValidationService、VehicleRideStore 与 PermanentVehicleCollection。
// 【线程模型与不变量】只读连接与缺表查询零 DDL、零写锁、不吞错；非城镇/死亡/PvP PLAYING 一律拒绝上马、清库下马并返回 1.0f 移速。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改载具门禁或持久化表结构后运行 org.jfzr.feature.VehicleFailClosedReadonlyGuardsRegression。

package org.jfzr.feature;

import io.netty.channel.embedded.EmbeddedChannel;
import java.lang.reflect.Constructor;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Comparator;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;
import org.jfzr.balance.SoloBalance;
import org.jfzr.config.ServerConfig;
import org.jfzr.data.Database;
import org.jfzr.data.dao.PermanentVehicleCollection;
import org.jfzr.game.GameContext;
import org.jfzr.protocol.FrameCodec;
import org.jfzr.protocol.OpcodeHash;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

public final class VehicleFailClosedReadonlyGuardsRegression {
  private static final Clock FIXED_CLOCK =
      Clock.fixed(Instant.ofEpochSecond(1_700_000_000L), ZoneOffset.UTC);
  private static final String BIKE_ID = "Vehicle_Guard_Bike";
  private static final String COLLECTION_ID = "Vehicle_Collection_Only";
  private static final Map<String, Float> SPEED_MAP = Map.of(BIKE_ID, 1.35f);

  private static int assertions;

  private VehicleFailClosedReadonlyGuardsRegression() {}

  public static void main(String[] args) throws Exception {
    Path root = Files.createTempDirectory("vehicle-fail-closed-readonly-");
    try {
      verifyFailClosedGatesAndPvpPlaying(root);
      verifyReadOnlyConnectionMissingP14Tables(root);
      verifyVehicleRideStoreFkCascadeParity(root);
      verifySoftDeletedCharacterIsolation(root);
      verifyRepeatDismountSuppressesBroadcast(root);
      System.out.println("VehicleFailClosedReadonlyGuardsRegression PASS assertions=" + assertions);
    } finally {
      deleteRecursively(root);
    }
  }

  private static void verifyFailClosedGatesAndPvpPlaying(Path root) throws Exception {
    Path dbPath = root.resolve("gates.db");
    int bikeHash = (int) OpcodeHash.hash(BIKE_ID);
    try (Database db = new Database(dbPath.toString())) {
      db.applySchema();
      try (Connection conn = db.open();
          Statement st = conn.createStatement()) {
        VehicleValidationService.ensureSchema(conn);
        st.execute(
            "CREATE TABLE IF NOT EXISTS pvp_room ("
                + "room_serial INTEGER PRIMARY KEY, is_playing INTEGER NOT NULL, state TEXT NOT NULL)");
        st.execute(
            "CREATE TABLE IF NOT EXISTS pvp_room_member ("
                + "room_serial INTEGER NOT NULL, character_id INTEGER NOT NULL, "
                + "PRIMARY KEY (room_serial, character_id))");
        st.execute("INSERT INTO account(id, login, password_hash) VALUES (1, 'gate_acc', '')");
        st.execute(
            "INSERT INTO game_character(id, account_id, slot_index, name, class_id, level, gold) "
                + "VALUES (101, 1, 0, 'GateRider', 1, 60, 0)");
        st.execute(
            "INSERT INTO p14_permanent_vehicle(account_id, vehicle_id, source_uid) "
                + "VALUES (1, '" + BIKE_ID + "', 8001)");
      }

      // 1. Non-town and dead mount attempts rejected
      var nonTownMount =
          VehicleValidationService.validateAndBuild(
              db, 101L, 501, bikeHash, false, true, FIXED_CLOCK);
      check(
          !nonTownMount.allowed()
              && nonTownMount.result() == VehicleValidationService.RESULT_SCENE_FORBIDDEN,
          "non-town validateAndBuild rejected");
      var deadMount =
          VehicleValidationService.validateAndBuild(
              db, 101L, 501, bikeHash, true, false, FIXED_CLOCK);
      check(
          !deadMount.allowed()
              && deadMount.result() == VehicleValidationService.RESULT_PLAYER_DEAD,
          "dead validateAndBuild rejected");

      // 2. Mount in valid town & alive -> speed 1.35f; non-town/dead -> 1.0f
      var okMount =
          VehicleValidationService.validateAndBuild(
              db, 101L, 501, bikeHash, true, true, FIXED_CLOCK);
      check(okMount.allowed() && okMount.vehicleHash() == bikeHash, "valid town mount allowed");
      check(
          Math.abs(
                  VehicleValidationService.queryMoveSpeedMultiplier(
                          db, 101L, true, true, SPEED_MAP, FIXED_CLOCK)
                      - 1.35f)
              < 1e-6f,
          "valid town & alive speed multiplier is 1.35f");
      check(
          VehicleValidationService.queryMoveSpeedMultiplier(
                  db, 101L, false, true, SPEED_MAP, FIXED_CLOCK)
              == VehicleValidationService.DEFAULT_MOVE_SPEED_MULTIPLIER,
          "non-town speed multiplier is 1.0f");
      check(
          VehicleValidationService.queryMoveSpeedMultiplier(
                  db, 101L, true, false, SPEED_MAP, FIXED_CLOCK)
              == VehicleValidationService.DEFAULT_MOVE_SPEED_MULTIPLIER,
          "dead speed multiplier is 1.0f");

      // 3. restoreRideState(townScene=false, alive=true) clears DB and returns dismount packet
      var restoredNonTown =
          VehicleValidationService.restoreRideState(db, 101L, 502, false, true, FIXED_CLOCK);
      check(restoredNonTown.allowed() && restoredNonTown.vehicleHash() == 0, "non-town restore dismounts");
      checkRidePacket(restoredNonTown.replyPacket(), VehicleValidationService.RESULT_OK, 502, 0, "non-town restore");
      check("0:0:".equals(readRideState(db, 101L)), "non-town restore clears persisted ride state");

      // 4. Re-mount, then restoreRideState(townScene=true, alive=false) clears DB
      VehicleValidationService.validateAndBuild(db, 101L, 503, bikeHash, true, true, FIXED_CLOCK);
      var restoredDead =
          VehicleValidationService.restoreRideState(db, 101L, 504, true, false, FIXED_CLOCK);
      check(restoredDead.allowed() && restoredDead.vehicleHash() == 0, "dead restore dismounts");
      checkRidePacket(restoredDead.replyPacket(), VehicleValidationService.RESULT_OK, 504, 0, "dead restore");
      check("0:0:".equals(readRideState(db, 101L)), "dead restore clears persisted ride state");

      // 5. Re-mount, then enter pvp_room state='PLAYING' -> speed 1.0f, mount blocked, restore clears DB
      VehicleValidationService.validateAndBuild(db, 101L, 505, bikeHash, true, true, FIXED_CLOCK);
      try (Connection conn = db.open();
          Statement st = conn.createStatement()) {
        st.execute("INSERT INTO pvp_room(room_serial, is_playing, state) VALUES (77, 1, 'PLAYING')");
        st.execute("INSERT INTO pvp_room_member(room_serial, character_id) VALUES (77, 101)");
      }
      check(
          VehicleValidationService.queryMoveSpeedMultiplier(
                  db, 101L, true, true, SPEED_MAP, FIXED_CLOCK)
              == VehicleValidationService.DEFAULT_MOVE_SPEED_MULTIPLIER,
          "PvP PLAYING speed multiplier is 1.0f");
      var pvpMount =
          VehicleValidationService.validateAndBuild(
              db, 101L, 506, bikeHash, true, true, FIXED_CLOCK);
      check(
          !pvpMount.allowed()
              && pvpMount.result() == VehicleValidationService.RESULT_SCENE_FORBIDDEN,
          "PvP PLAYING validateAndBuild rejected");
      var restoredPvp =
          VehicleValidationService.restoreRideState(db, 101L, 507, true, true, FIXED_CLOCK);
      check(restoredPvp.allowed() && restoredPvp.vehicleHash() == 0, "PvP PLAYING restore dismounts");
      check("0:0:".equals(readRideState(db, 101L)), "PvP PLAYING restore clears persisted ride state");
    }
  }

  private static void verifyReadOnlyConnectionMissingP14Tables(Path root) throws Exception {
    Path dbPath = root.resolve("readonly-no-p14.db");
    int collectionHash = (int) OpcodeHash.hash(COLLECTION_ID);
    int unownedHash = (int) OpcodeHash.hash("Vehicle_Not_Owned_RO");

    try (Database db = new Database(dbPath.toString())) {
      db.applySchema();
      try (Connection conn = db.open();
          Statement st = conn.createStatement()) {
        st.execute(
            "CREATE TABLE IF NOT EXISTS p4_account_collection ("
                + "account_id INTEGER NOT NULL, category TEXT NOT NULL, collection_id TEXT NOT NULL, "
                + "PRIMARY KEY (account_id, category, collection_id))");
        st.execute("INSERT INTO account(id, login, password_hash) VALUES (10, 'ro_acc', '')");
        st.execute(
            "INSERT INTO game_character(id, account_id, slot_index, name, class_id, level, gold) "
                + "VALUES (201, 10, 0, 'ReadOnlyHero', 1, 60, 0)");
        st.execute(
            "INSERT INTO p4_account_collection(account_id, category, collection_id) "
                + "VALUES (10, 'VEHICLE', '" + COLLECTION_ID + "')");
      }

      // Open genuine SQLite read-only JDBC connection
      String roUrl = "jdbc:sqlite:file:" + dbPath.toAbsolutePath() + "?mode=ro";
      try (Connection roConn = DriverManager.getConnection(roUrl)) {
        Optional<String> found =
            VehicleValidationService.resolveOwnedVehicleId(
                roConn, 201L, collectionHash, FIXED_CLOCK.instant().getEpochSecond());
        check(
            found.equals(Optional.of(COLLECTION_ID)),
            "read-only resolveOwnedVehicleId recognizes p4_account_collection without p14_* tables");

        Optional<String> missing =
            VehicleValidationService.resolveOwnedVehicleId(
                roConn, 201L, unownedHash, FIXED_CLOCK.instant().getEpochSecond());
        check(missing.isEmpty(), "read-only resolveOwnedVehicleId returns empty without no such table");

        VehicleRideStore.RideStateRow row = VehicleRideStore.loadRideState(roConn, 201L);
        check(row == null, "read-only loadRideState returns null without no such table");
      }

      // Database-level read-only calls must not create any p14_* tables
      check(
          VehicleValidationService.ownsVehicleHash(db, 201L, collectionHash, FIXED_CLOCK),
          "ownsVehicleHash recognizes p4_account_collection without p14_* tables");
      check(
          !VehicleValidationService.ownsVehicleHash(db, 201L, unownedHash, FIXED_CLOCK),
          "ownsVehicleHash returns false for unowned without p14_* tables");
      check(
          VehicleValidationService.queryMoveSpeedMultiplier(
                  db, 201L, true, true, Map.of(COLLECTION_ID, 1.4f), FIXED_CLOCK)
              == VehicleValidationService.DEFAULT_MOVE_SPEED_MULTIPLIER,
          "queryMoveSpeedMultiplier returns 1.0f without p14_* tables");
      var restored =
          VehicleValidationService.restoreRideState(db, 201L, 601, true, true, FIXED_CLOCK);
      check(restored.allowed() && restored.vehicleHash() == 0, "restoreRideState unmounted without p14_* tables");
      check(countP14Tables(db) == 0, "read-only queries and unmounted restore create 0 p14_* tables");
    }
  }

  private static void verifyVehicleRideStoreFkCascadeParity(Path root) throws Exception {
    Path dbPath = root.resolve("fk-parity.db");
    try (Database db = new Database(dbPath.toString())) {
      db.applySchema();
      try (Connection conn = db.open();
          Statement st = conn.createStatement()) {
        VehicleValidationService.ensureSchema(conn);
        check(
            PermanentVehicleCollection.hasAccountCascadeForeignKey(conn),
            "VehicleRideStore.ensureSchema creates p14_permanent_vehicle with ON DELETE CASCADE FK");

        st.execute("INSERT INTO account(id, login, password_hash) VALUES (30, 'fk_acc', '')");
        st.execute(
            "INSERT INTO p14_permanent_vehicle(account_id, vehicle_id, source_uid) "
                + "VALUES (30, '" + BIKE_ID + "', 30001)");
        st.execute("DELETE FROM account WHERE id=30");
        try (var rs =
            st.executeQuery("SELECT count(*) FROM p14_permanent_vehicle WHERE account_id=30")) {
          check(rs.next() && rs.getInt(1) == 0, "account delete cascades to p14_permanent_vehicle");
        }
      }
    }
  }

  private static void verifySoftDeletedCharacterIsolation(Path root) throws Exception {
    Path dbPath = root.resolve("soft-delete.db");
    try (Database db = new Database(dbPath.toString())) {
      db.applySchema();
      try (Connection conn = db.open();
          Statement st = conn.createStatement()) {
        PermanentVehicleCollection.ensurePermanentVehicleTable(conn);
        st.execute("INSERT INTO account(id, login, password_hash) VALUES (40, 'soft_acc', '')");
        st.execute(
            "INSERT INTO game_character(id, account_id, slot_index, name, class_id, level, gold, delete_at) "
                + "VALUES (401, 40, 0, 'ActiveChar', 1, 60, 0, NULL)");
        st.execute(
            "INSERT INTO game_character(id, account_id, slot_index, name, class_id, level, gold, delete_at) "
                + "VALUES (402, 40, 1, 'DeletedChar', 1, 60, 0, '2026-01-01T00:00:00Z')");
        st.execute(
            "INSERT INTO p14_permanent_vehicle(account_id, vehicle_id, source_uid) "
                + "VALUES (40, '" + BIKE_ID + "', 40001)");
      }
      var scope = new PermanentVehicleCollection.Scope(40L, root);
      check(
          PermanentVehicleCollection.registered(db, scope, 401L, BIKE_ID),
          "active character sees registered permanent vehicle");
      check(
          !PermanentVehicleCollection.registered(db, scope, 402L, BIKE_ID),
          "soft-deleted character must NOT match PermanentVehicleCollection.registered");
    }
  }

  private static void verifyRepeatDismountSuppressesBroadcast(Path root) throws Exception {
    Path dbPath = root.resolve("repeat-dismount.db");
    SoloBalance solo = new SoloBalance(true, 0, 0, 0, 1, 150, 0);
    EmbeddedChannel ch = new EmbeddedChannel();
    GameContext ctx = null;
    Database db = null;
    try {
      db = new Database(dbPath.toString(), solo);
      db.applySchema();
      ServerConfig cfg =
          new ServerConfig(
              "127.0.0.1", 23333, 23332, 23331,
              dbPath.toString(), root.toString(), ServerConfig.FrameMode.FRAMED, 4096,
              "TestWorld", "COMFORTABLE", "127.0.0.1", "INFO",
              false, 65389, false, false, "13", false, 6, 8, 30, 15, false, "",
              solo);
      Constructor<GameContext> ctor =
          GameContext.class.getDeclaredConstructor(ServerConfig.class, Database.class);
      ctor.setAccessible(true);
      ctx = ctor.newInstance(cfg, db);

      Session session = new Session("repeat-dismount", ch, Stage.GAME);
      session.account("repeat_acc");
      session.accountId(50L);
      session.characterId(501);
      session.playerSelected(true);
      session.playerSerial(9001);
      session.villageEntry(true);
      session.currentStage("Ep01Village01");
      session.combatPlayerHp(1000.0);

      AtomicInteger broadcasts = new AtomicInteger();
      var outcome =
          VehicleValidationService.handleRideVehicle(
              ctx, session, rideRequest(0), (s, p) -> broadcasts.incrementAndGet());
      check(outcome.allowed() && outcome.vehicleHash() == 0, "unmounted repeat dismount succeeds");
      check(broadcasts.get() == 0, "unmounted repeat dismount must NOT trigger town broadcast");
    } finally {
      ch.finishAndReleaseAll();
      if (ctx != null) {
        ctx.close();
      } else if (db != null) {
        db.close();
      }
    }
  }

  private static int countP14Tables(Database db) throws Exception {
    try (Connection conn = db.open();
        var ps =
            conn.prepareStatement(
                "SELECT count(*) FROM sqlite_master WHERE type='table' AND name LIKE 'p14_%'");
        var rs = ps.executeQuery()) {
      return rs.next() ? rs.getInt(1) : 0;
    }
  }

  private static String readRideState(Database db, long charId) throws Exception {
    try (Connection conn = db.open();
        var ps =
            conn.prepareStatement(
                "SELECT mounted, vehicle_hash, vehicle_id FROM p14_vehicle_ride_state WHERE character_id=?")) {
      ps.setLong(1, charId);
      try (var rs = ps.executeQuery()) {
        if (!rs.next()) {
          return "NONE";
        }
        return rs.getInt(1) + ":" + rs.getInt(2) + ":" + rs.getString(3);
      }
    }
  }

  private static Packet rideRequest(int vehicleHash) {
    byte[] payload = new PacketWriter().u32(0).u32(999999).u32(vehicleHash).toByteArray();
    byte[] body = new byte[payload.length + 3];
    System.arraycopy(payload, 0, body, 0, payload.length);
    body[payload.length] = 0;
    int crc = computeEnvelopeCrc(VehicleValidationService.OP_RIDE_VEHICLE, body);
    body[body.length - 2] = (byte) ((crc >>> 8) & 0xFF);
    body[body.length - 1] = (byte) (crc & 0xFF);
    return new Packet(VehicleValidationService.OP_RIDE_VEHICLE, body);
  }

  private static int computeEnvelopeCrc(int opcode, byte[] body) {
    int[] table = new int[256];
    for (int i = 0; i < 256; i++) {
      int v = i << 8;
      for (int b = 0; b < 8; b++) {
        v = ((v << 1) ^ ((v & 0x8000) != 0 ? 0x8005 : 0)) & 0xFFFF;
      }
      table[i] = v;
    }
    int total = FrameCodec.HEADER_LEN + body.length;
    int stream = FrameCodec.HASH_NETSTREAM;
    int crc = 0;
    int[] header = {
      total & 0xFF, (total >>> 8) & 0xFF,
      stream & 0xFF, (stream >>> 8) & 0xFF,
      opcode & 0xFF, (opcode >>> 8) & 0xFF
    };
    for (int h : header) {
      crc = ((crc << 8) & 0xFFFF) ^ table[(crc >>> 8) ^ h];
    }
    for (int i = 0; i < body.length - 2; i++) {
      crc = ((crc << 8) & 0xFFFF) ^ table[(crc >>> 8) ^ (body[i] & 0xFF)];
    }
    return crc;
  }

  private static void checkRidePacket(
      Packet pkt, int expectedResult, int expectedSerial, int expectedHash, String label) {
    check(
        pkt != null && pkt.opcode() == VehicleValidationService.OP_RIDE_VEHICLE,
        label + " opcode");
    PacketReader reader = new PacketReader(pkt.body());
    int result = (int) reader.u32();
    int serial = (int) reader.u32();
    int hash = (int) reader.u32();
    check(reader.remaining() == 0, label + " 12-byte body");
    check(result == expectedResult, label + " result");
    check(serial == expectedSerial, label + " serial");
    check(hash == expectedHash, label + " hash");
  }

  private static void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("FAIL: " + message);
    }
    assertions++;
  }

  private static void deleteRecursively(Path root) {
    try (var stream = Files.walk(root)) {
      stream
          .sorted(Comparator.reverseOrder())
          .forEach(
              path -> {
                try {
                  Files.deleteIfExists(path);
                } catch (Exception ignored) {
                  // Best-effort temp cleanup.
                }
              });
    } catch (Exception ignored) {
      // Best-effort temp cleanup.
    }
  }
}
