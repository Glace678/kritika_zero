// 【模块职责】回归验证空下马无锁只读短路（零写锁/零建表/零同图广播）及只读载具查询零建表与并发写锁安全。
// 【上游入口与下游输出】在隔离临时 SQLite 库与 EmbeddedChannel 上调用 VehicleValidationService 与 Phase8GameplayRouter。
// 【线程模型与不变量】写锁占用由独立 SQLite 连接持有 BEGIN IMMEDIATE；只读路径与未骑乘空下马严禁触发 SQLITE_BUSY、no such table 或创建 p14_* 表。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改 VehicleValidationService 或 VehicleRideStore 后运行 org.jfzr.hardening.L147VehicleReadonlyAndDismountTest。

package org.jfzr.hardening;

import io.netty.buffer.ByteBuf;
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
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.jfzr.balance.SoloBalance;
import org.jfzr.config.ServerConfig;
import org.jfzr.data.Database;
import org.jfzr.feature.Phase8GameplayRouter;
import org.jfzr.feature.VehicleValidationService;
import org.jfzr.game.GameContext;
import org.jfzr.protocol.FrameCodec;
import org.jfzr.protocol.OpcodeHash;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

public final class L147VehicleReadonlyAndDismountTest {
  private static final String VILLAGE = "Ep01Village01";
  private static final String DUNGEON = "ReentryStage01";
  private static final String BIKE_ID = "Vehicle_L147_Bike";
  private static final Clock FIXED_CLOCK =
      Clock.fixed(Instant.ofEpochSecond(1_700_000_000L), ZoneOffset.UTC);

  private static int assertions;

  private L147VehicleReadonlyAndDismountTest() {}

  public static void main(String[] args) throws Exception {
    Path root = Files.createTempDirectory("l147-vehicle-readonly-");
    try {
      verifyEmptyDbReadonlyAndEmptyDismount(root);
      verifyConcurrentReadonlyUnderWriteLock(root);
      verifyMountedStateMissingOwnershipTablesReadonly(root);
      verifyHandleRideVehicleEmptyAndRealDismount(root);
      System.out.println("L147VehicleReadonlyAndDismountTest PASS assertions=" + assertions);
    } finally {
      deleteRecursively(root);
    }
  }

  private static void verifyEmptyDbReadonlyAndEmptyDismount(Path root) throws Exception {
    Path dbPath = root.resolve("empty.db");
    int bikeHash = (int) OpcodeHash.hash(BIKE_ID);
    try (Database db = new Database(dbPath.toString())) {
      float speed =
          VehicleValidationService.queryMoveSpeedMultiplier(
              db, 101L, Map.of(BIKE_ID, 1.35f), FIXED_CLOCK);
      check(
          speed == VehicleValidationService.DEFAULT_MOVE_SPEED_MULTIPLIER,
          "空库 queryMoveSpeedMultiplier 应返回 1.0f");
      check(
          !VehicleValidationService.ownsVehicleHash(db, 101L, bikeHash, FIXED_CLOCK),
          "空库 ownsVehicleHash 应返回 false");
      var dismount =
          VehicleValidationService.validateAndBuild(db, 101L, 501, 0, false, false, FIXED_CLOCK);
      check(dismount.allowed() && dismount.vehicleHash() == 0, "空库空下马返回 RESULT_OK");
      checkRidePacket(
          dismount.replyPacket(), VehicleValidationService.RESULT_OK, 501, 0, "空库空下马包");
      check(countP14Tables(db) == 0, "空库只读查询与空下马严禁创建任何 p14_* 表");
    }
  }

  private static void verifyConcurrentReadonlyUnderWriteLock(Path root) throws Exception {
    Path dbPath = root.resolve("locked-readonly.db");
    int bikeHash = (int) OpcodeHash.hash(BIKE_ID);
    try (Database db = new Database(dbPath.toString())) {
      try (Connection conn = db.open();
          Statement st = conn.createStatement()) {
        st.execute(
            "CREATE TABLE game_character ("
                + "id INTEGER PRIMARY KEY, account_id INTEGER NOT NULL, delete_at TEXT)");
        st.execute("INSERT INTO game_character(id, account_id, delete_at) VALUES (101, 10, NULL)");
      }
      try (Connection lockConn = openLockConnection(dbPath)) {
        runConcurrentReadonlyChecks(db, bikeHash);
        var dismount =
            VehicleValidationService.validateAndBuild(db, 101L, 502, 0, true, true, FIXED_CLOCK);
        check(dismount.allowed() && dismount.vehicleHash() == 0, "写锁占用期间空下马不阻塞");
        check(
            !VehicleValidationService.clearRideStateOnSceneChange(db, 101L, true, FIXED_CLOCK),
            "写锁占用期间未骑乘跨主城切图不阻塞");
        rollbackQuietly(lockConn);
      }
      check(countP14Tables(db) == 0, "写锁占用期间只读查询与空下马不得创建 p14_* 表");
    }
  }

  private static void runConcurrentReadonlyChecks(Database db, int bikeHash) throws Exception {
    ExecutorService pool = Executors.newFixedThreadPool(4);
    try {
      List<Callable<Boolean>> tasks = new ArrayList<>();
      for (int i = 0; i < 4; i++) {
        tasks.add(
            () -> {
              float speed =
                  VehicleValidationService.queryMoveSpeedMultiplier(
                      db, 101L, Map.of(BIKE_ID, 1.35f), FIXED_CLOCK);
              boolean owned =
                  VehicleValidationService.ownsVehicleHash(db, 101L, bikeHash, FIXED_CLOCK);
              return speed == VehicleValidationService.DEFAULT_MOVE_SPEED_MULTIPLIER && !owned;
            });
      }
      for (Future<Boolean> future : pool.invokeAll(tasks)) {
        check(Boolean.TRUE.equals(future.get()), "写锁占用期间并发只读查询返回 1.0f 与 false");
      }
    } finally {
      pool.shutdownNow();
    }
  }

  private static void verifyMountedStateMissingOwnershipTablesReadonly(Path root) throws Exception {
    Path dbPath = root.resolve("partial-mounted.db");
    int bikeHash = (int) OpcodeHash.hash(BIKE_ID);
    try (Database db = new Database(dbPath.toString())) {
      try (Connection conn = db.open();
          Statement st = conn.createStatement()) {
        st.execute(
            "CREATE TABLE game_character ("
                + "id INTEGER PRIMARY KEY, account_id INTEGER NOT NULL, delete_at TEXT)");
        st.execute("INSERT INTO game_character(id, account_id, delete_at) VALUES (101, 10, NULL)");
        st.execute(
            "CREATE TABLE p14_vehicle_ride_state ("
                + "character_id INTEGER PRIMARY KEY, vehicle_hash INTEGER NOT NULL,"
                + " vehicle_id TEXT NOT NULL, mounted INTEGER NOT NULL, updated_at INTEGER NOT NULL)");
        st.execute(
            "INSERT INTO p14_vehicle_ride_state VALUES (101, "
                + bikeHash
                + ", '"
                + BIKE_ID
                + "', 1, 1000)");
      }
      try (Connection lockConn = openLockConnection(dbPath)) {
        float speed =
            VehicleValidationService.queryMoveSpeedMultiplier(
                db, 101L, Map.of(BIKE_ID, 1.35f), FIXED_CLOCK);
        check(
            speed == VehicleValidationService.DEFAULT_MOVE_SPEED_MULTIPLIER,
            "缺少持有表时 queryMoveSpeedMultiplier 应安全降级返回 1.0f 且不抛 no such table");
        rollbackQuietly(lockConn);
      }
      check(countP14Tables(db) == 1, "只读降级路径不得补建缺失的 p14_* 持有表");
    }
  }

  private static void verifyHandleRideVehicleEmptyAndRealDismount(Path root) throws Exception {
    Path dbPath = root.resolve("handle-dismount.db");
    SoloBalance solo = new SoloBalance(true, 0, 0, 0, 1, 150, 0);
    List<EmbeddedChannel> channels = new ArrayList<>();
    GameContext ctx = null;
    Database db = null;
    try {
      db = new Database(dbPath.toString(), solo);
      seedMinimalGameDb(db);
      ServerConfig cfg = buildConfig(dbPath, root.toString(), solo);
      ctx = constructContext(cfg, db);

      EmbeddedChannel riderCh = newChannel(channels);
      EmbeddedChannel townPeerCh = newChannel(channels);
      EmbeddedChannel dungeonPeerCh = newChannel(channels);
      Session rider = registerSession(ctx, riderCh, 1L, 1001, VILLAGE, true, null, 1000.0);
      registerSession(ctx, townPeerCh, 2L, 1002, VILLAGE, true, null, 1000.0);
      registerSession(ctx, dungeonPeerCh, 3L, 1003, DUNGEON, false, "run-L147", 1000.0);

      verifyUnmountedEmptyDismountUnderLock(ctx, dbPath, rider, riderCh, townPeerCh, dungeonPeerCh);
      verifyRealMountThenDismountAndRepeat(ctx, db, dbPath, rider, riderCh, townPeerCh);
      verifyTownSceneChangeValidUnderLockAndExpiredBroadcast(
          ctx, db, dbPath, rider, riderCh, townPeerCh);
    } finally {
      for (EmbeddedChannel ch : channels) {
        ch.finishAndReleaseAll();
      }
      if (ctx != null) {
        ctx.close();
      } else if (db != null) {
        db.close();
      }
    }
  }

  private static void verifyUnmountedEmptyDismountUnderLock(
      GameContext ctx,
      Path dbPath,
      Session rider,
      EmbeddedChannel riderCh,
      EmbeddedChannel townPeerCh,
      EmbeddedChannel dungeonPeerCh)
      throws Exception {
    try (Connection lockConn = openLockConnection(dbPath)) {
      // 主城未骑乘空下马：不阻塞写锁、单播发送者、0 同城广播
      VehicleValidationService.handleRideVehicle(
          ctx, rider, rideRequest(0), (s, p) -> Phase8GameplayRouter.broadcastToSameStage(ctx, s, p));
      checkSingleOkDismountNoPeerBroadcast(riderCh, townPeerCh, 1001, "主城未骑乘空下马");

      // 副本未骑乘空下马：不阻塞写锁、单播发送者、0 同副本广播
      rider.villageEntry(false);
      rider.currentStage(DUNGEON);
      rider.dungeonRunId("run-L147");
      VehicleValidationService.handleRideVehicle(
          ctx, rider, rideRequest(0), (s, p) -> Phase8GameplayRouter.broadcastToSameStage(ctx, s, p));
      checkSingleOkDismountNoPeerBroadcast(riderCh, dungeonPeerCh, 1001, "副本未骑乘空下马");

      // 死亡态未骑乘空下马：不阻塞写锁、单播发送者、0 同城广播
      rider.villageEntry(true);
      rider.currentStage(VILLAGE);
      rider.dungeonRunId(null);
      rider.combatPlayerHp(0.0);
      VehicleValidationService.handleRideVehicle(
          ctx, rider, rideRequest(0), (s, p) -> Phase8GameplayRouter.broadcastToSameStage(ctx, s, p));
      checkSingleOkDismountNoPeerBroadcast(riderCh, townPeerCh, 1001, "死亡态未骑乘空下马");
      rider.combatPlayerHp(1000.0);
      rollbackQuietly(lockConn);
    }
    check(countP14Tables(ctx.database()) == 1, "未骑乘空下马不应建 p14_vehicle_ride_state");
  }

  private static void verifyRealMountThenDismountAndRepeat(
      GameContext ctx,
      Database db,
      Path dbPath,
      Session rider,
      EmbeddedChannel riderCh,
      EmbeddedChannel townPeerCh)
      throws Exception {
    int bikeHash = (int) OpcodeHash.hash(BIKE_ID);
    VehicleValidationService.handleRideVehicle(
        ctx,
        rider,
        rideRequest(bikeHash),
        (s, p) -> Phase8GameplayRouter.broadcastToSameStage(ctx, s, p));
    List<Packet> mountSender = drainRidePackets(riderCh);
    List<Packet> mountPeer = drainRidePackets(townPeerCh);
    check(mountSender.size() == 1 && mountPeer.size() == 1, "主城合法上马应广播发送者与同城队友");
    checkRidePacket(mountPeer.get(0), VehicleValidationService.RESULT_OK, 1001, bikeHash, "上马广播");

    // 真实骑乘态下马 -> 清库 mounted=0 并向同城队友广播 1 条下马包
    VehicleValidationService.handleRideVehicle(
        ctx, rider, rideRequest(0), (s, p) -> Phase8GameplayRouter.broadcastToSameStage(ctx, s, p));
    List<Packet> dismountSender = drainRidePackets(riderCh);
    List<Packet> dismountPeer = drainRidePackets(townPeerCh);
    check(dismountSender.size() == 1, "真实骑乘下马发送者收到 1 条响应");
    check(dismountPeer.size() == 1, "真实骑乘下马同城队友收到 1 条广播");
    checkRidePacket(
        dismountPeer.get(0), VehicleValidationService.RESULT_OK, 1001, 0, "真实下马广播");
    check("0:0:".equals(readRideState(db, 1L)), "真实骑乘下马后持久化 mounted=0");

    // 再次发送空下马（写锁占用期间）-> 短路零写锁、单播 1 条、队友 0 条广播
    try (Connection lockConn = openLockConnection(dbPath)) {
      VehicleValidationService.handleRideVehicle(
          ctx, rider, rideRequest(0), (s, p) -> Phase8GameplayRouter.broadcastToSameStage(ctx, s, p));
      checkSingleOkDismountNoPeerBroadcast(riderCh, townPeerCh, 1001, "重复空下马短路");
      rollbackQuietly(lockConn);
    }
  }

  private static void verifyTownSceneChangeValidUnderLockAndExpiredBroadcast(
      GameContext ctx,
      Database db,
      Path dbPath,
      Session rider,
      EmbeddedChannel riderCh,
      EmbeddedChannel townPeerCh)
      throws Exception {
    int bikeHash = (int) OpcodeHash.hash(BIKE_ID);
    var mountPerm =
        VehicleValidationService.validateAndBuild(db, 1L, 1001, bikeHash, true, true, FIXED_CLOCK);
    check(mountPerm.allowed(), "合法永久坐骑上马用于写锁跨主城检查");

    // 写锁占用期间，合法永久坐骑跨主城切图不阻塞、返回 false 且保留骑乘态
    try (Connection lockConn = openLockConnection(dbPath)) {
      boolean cleared =
          VehicleValidationService.clearRideStateOnSceneChange(db, 1L, true, FIXED_CLOCK);
      check(!cleared, "写锁占用期间有效永久坐骑跨主城切图返回 false 且不阻塞");
      rollbackQuietly(lockConn);
    }
    check(
        ("1:" + bikeHash + ":" + BIKE_ID).equals(readRideState(db, 1L)),
        "有效永久坐骑跨主城切图保留持久化状态");

    // 端到端 CrossStageTransfer 路径：限时坐骑 (expire_at=1000) 于 t=500 上马，t=1500 跨主城触发下马广播
    String timedId = "Vehicle_L147_Timed";
    int timedHash = (int) OpcodeHash.hash(timedId);
    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      st.execute(
          "INSERT INTO p14_character_vehicle(character_id, vehicle_id, expire_at) "
              + "VALUES (1, '"
              + timedId
              + "', 1000)");
    }
    Clock t500 = Clock.fixed(Instant.ofEpochSecond(500L), ZoneOffset.UTC);
    Clock t1500 = Clock.fixed(Instant.ofEpochSecond(1500L), ZoneOffset.UTC);
    var mountTimed =
        VehicleValidationService.validateAndBuild(db, 1L, 1001, timedHash, true, true, t500);
    check(mountTimed.allowed(), "限时坐骑在 t=500 上马成功");
    check(
        ("1:" + timedHash + ":" + timedId).equals(readRideState(db, 1L)),
        "限时坐骑在 t=500 已持久化骑乘态");

    boolean dismounted =
        VehicleValidationService.dismountOnSceneChange(
            ctx,
            rider,
            true,
            (s, p) -> Phase8GameplayRouter.broadcastToSameStage(ctx, s, p),
            t1500);
    check(dismounted, "t=1500 跨主城切图应清算过期限时坐骑并返回 true");
    check("0:0:".equals(readRideState(db, 1L)), "t=1500 跨主城清算后持久化状态归零");
    List<Packet> senderPkts = drainRidePackets(riderCh);
    List<Packet> peerPkts = drainRidePackets(townPeerCh);
    check(senderPkts.size() == 1 && peerPkts.size() == 1, "过期跨主城清算向本人与同城广播 1 条 0x1089");
    checkRidePacket(
        peerPkts.get(0), VehicleValidationService.RESULT_OK, 1001, 0, "过期跨主城 0x1089 下马广播");

    boolean repeat =
        VehicleValidationService.dismountOnSceneChange(
            ctx,
            rider,
            true,
            (s, p) -> Phase8GameplayRouter.broadcastToSameStage(ctx, s, p),
            t1500);
    check(!repeat, "过期清算后二次跨主城切图幂等返回 false");
    check(
        drainRidePackets(riderCh).isEmpty() && drainRidePackets(townPeerCh).isEmpty(),
        "二次跨主城切图零广播");
  }

  private static void checkSingleOkDismountNoPeerBroadcast(
      EmbeddedChannel senderCh, EmbeddedChannel peerCh, int serial, String label) {
    List<Packet> senderPackets = drainRidePackets(senderCh);
    List<Packet> peerPackets = drainRidePackets(peerCh);
    check(senderPackets.size() == 1, label + " 发送者应收到 1 条 RESULT_OK");
    checkRidePacket(senderPackets.get(0), VehicleValidationService.RESULT_OK, serial, 0, label);
    check(peerPackets.isEmpty(), label + " 同图队友应收到 0 条广播");
  }

  private static Connection openLockConnection(Path dbPath) throws Exception {
    Connection conn = DriverManager.getConnection("jdbc:sqlite:" + dbPath.toAbsolutePath());
    try (Statement st = conn.createStatement()) {
      st.execute("BEGIN IMMEDIATE");
    }
    return conn;
  }

  private static void rollbackQuietly(Connection conn) throws Exception {
    try (Statement st = conn.createStatement()) {
      st.execute("ROLLBACK");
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

  private static void seedMinimalGameDb(Database db) throws Exception {
    db.applySchema();
    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      st.execute(
          """
          CREATE TABLE IF NOT EXISTS p14_permanent_vehicle (
            account_id INTEGER NOT NULL,
            vehicle_id TEXT NOT NULL,
            source_uid INTEGER NOT NULL UNIQUE,
            PRIMARY KEY (account_id, vehicle_id)
          )
          """);
      for (int i = 1; i <= 3; i++) {
        st.execute(
            "INSERT OR IGNORE INTO account(id, login, password_hash) VALUES ("
                + i
                + ", 'l147_"
                + i
                + "', '')");
        st.execute(
            "INSERT OR IGNORE INTO game_character(id, account_id, slot_index, name, class_id, level, gold) "
                + "VALUES ("
                + i
                + ", "
                + i
                + ", 0, 'Hero"
                + i
                + "', 1, 60, 1000)");
      }
      st.execute(
          "INSERT INTO p14_permanent_vehicle(account_id, vehicle_id, source_uid) "
              + "VALUES (1, '"
              + BIKE_ID
              + "', 9147)");
    }
  }

  private static EmbeddedChannel newChannel(List<EmbeddedChannel> channels) {
    EmbeddedChannel ch = new EmbeddedChannel();
    channels.add(ch);
    return ch;
  }

  private static Session registerSession(
      GameContext ctx,
      EmbeddedChannel channel,
      long charId,
      int serial,
      String stage,
      boolean village,
      String runId,
      double hp) {
    Session session = new Session("l147-" + charId, channel, Stage.GAME);
    session.account("l147_" + charId);
    session.accountId(charId);
    session.characterId((int) charId);
    session.playerSelected(true);
    session.playerSerial(serial);
    session.currentStage(stage);
    session.villageEntry(village);
    session.dungeonRunId(runId);
    session.combatPlayerHp(hp);
    ctx.sessions().add(session);
    return session;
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

  private static List<Packet> drainRidePackets(EmbeddedChannel channel) {
    List<Packet> ride = new ArrayList<>();
    Object msg;
    while ((msg = channel.readOutbound()) != null) {
      if (msg instanceof ByteBuf buf) {
        try {
          byte[] bytes = new byte[buf.readableBytes()];
          buf.readBytes(bytes);
          extractRidePackets(bytes, ride);
        } finally {
          buf.release();
        }
      }
    }
    return ride;
  }

  private static void extractRidePackets(byte[] bytes, List<Packet> target) {
    int pos = 0;
    while (pos + 6 <= bytes.length) {
      int frameLen = (bytes[pos] & 0xFF) | ((bytes[pos + 1] & 0xFF) << 8);
      if (frameLen < 6 || pos + frameLen > bytes.length) {
        break;
      }
      int op = (bytes[pos + 4] & 0xFF) | ((bytes[pos + 5] & 0xFF) << 8);
      if (op == VehicleValidationService.OP_RIDE_VEHICLE) {
        byte[] body = new byte[frameLen - 6];
        System.arraycopy(bytes, pos + 6, body, 0, body.length);
        target.add(new Packet(op, body));
      }
      pos += frameLen;
    }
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

  private static ServerConfig buildConfig(Path dbPath, String resourceRoot, SoloBalance solo) {
    return new ServerConfig(
        "127.0.0.1", 23333, 23332, 23331,
        dbPath.toString(), resourceRoot, ServerConfig.FrameMode.FRAMED, 4096,
        "TestWorld", "COMFORTABLE", "127.0.0.1", "INFO",
        false, 65389, false, false, "13", false, 6, 8, 30, 15, false, "",
        solo);
  }

  private static GameContext constructContext(ServerConfig config, Database db) throws Exception {
    Constructor<GameContext> ctor =
        GameContext.class.getDeclaredConstructor(ServerConfig.class, Database.class);
    ctor.setAccessible(true);
    return ctor.newInstance(config, db);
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
