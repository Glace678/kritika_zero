// 【模块职责】端到端回归验证 PVP/攻城/锦标赛入场下马与离城、受击/施法高频内存短路下马、切图窗 0x1089 拒绝及移动速率权威校验。
// 【上游入口与下游输出】在隔离临时 SQLite 库与 EmbeddedChannel 上调用 PvpMatchService、StageTargetDamage、CombatActionRouter、Phase8GameplayRouter 与 FairPlayReportBridge。
// 【线程模型与不变量】未骑乘受击与施法必须零 DB 开销（持写锁不阻塞）；非安全区/战斗态移速倍率恒为 1.0；切图进行中 0x1089 100% 拒绝且零写库。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改坐骑、PVP 入场、受击/施法或移动校验后运行 org.jfzr.hardening.PvpCombatDismountSpeedGateRegression。

package org.jfzr.hardening;

import io.netty.buffer.ByteBuf;
import io.netty.channel.embedded.EmbeddedChannel;
import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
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
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import org.jfzr.balance.SoloBalance;
import org.jfzr.config.ServerConfig;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.fairplay.FairPlayReportBridge;
import org.jfzr.fairplay.MovementConsistencyValidator;
import org.jfzr.fairplay.Signal;
import org.jfzr.feature.P12WaveRouter;
import org.jfzr.feature.Phase8GameplayRouter;
import org.jfzr.feature.VehicleValidationService;
import org.jfzr.game.GameContext;
import org.jfzr.handler.CombatActionRouter;
import org.jfzr.handler.GameHandler;
import org.jfzr.handler.StageLifecycleRouter;
import org.jfzr.protocol.FrameCodec;
import org.jfzr.protocol.OpcodeHash;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.StageCombatState;
import org.jfzr.pvp.PvpMatchService;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

public final class PvpCombatDismountSpeedGateRegression {
  private static final String VILLAGE = "Ep01Village01";
  private static final String BIKE_ID = "Vehicle_PvpGate_Bike";
  private static final Map<String, Float> SPEED_MAP = Map.of(BIKE_ID, 1.45f);
  private static final Clock FIXED_CLOCK =
      Clock.fixed(Instant.ofEpochSecond(1_700_000_000L), ZoneOffset.UTC);

  private static int assertions;

  private PvpCombatDismountSpeedGateRegression() {}

  public static void main(String[] args) throws Exception {
    Path root = Files.createTempDirectory("pvp-combat-dismount-gate-");
    try {
      verifyPvpStartRoomDismountAndLeaveVillage(root);
      verifyGuildSiegeEntryDismountAndLeaveVillage(root);
      verifyTournamentFinalsEntryDismountAndLeaveVillage(root);
      verifyDamagePlayerDismountAndUnmountedZeroDbFastPath(root);
      verifySkillCastDismountAndUnmountedZeroDbFastPath(root);
      verifyEntryInProgressBlocksMount100Percent(root);
      verifyMovementSpeedGateUsesQueryMoveSpeedMultiplier(root);
      System.out.println("PvpCombatDismountSpeedGateRegression PASS assertions=" + assertions);
    } finally {
      PvpMatchService.setOnlineSessionSupplier(null);
      PvpMatchService.setPushListenerForTest(null);
      deleteRecursively(root);
    }
  }

  private static void verifyPvpStartRoomDismountAndLeaveVillage(Path root) throws Exception {
    Path dbPath = root.resolve("pvp_start.db");
    int bikeHash = (int) OpcodeHash.hash(BIKE_ID);
    List<EmbeddedChannel> channels = new ArrayList<>();
    try (Database db = new Database(dbPath.toString())) {
      seedBaseTables(db, new long[] {101L, 102L});
      P12WaveStateDao dao = new P12WaveStateDao(db);

      EmbeddedChannel hostCh = newChannel(channels);
      EmbeddedChannel guestCh = newChannel(channels);
      Session host = makeSession("pvp-host", hostCh, 1L, 101, 2001, "HostUser", VILLAGE, true);
      Session guest = makeSession("pvp-guest", guestCh, 2L, 102, 2002, "GuestUser", VILLAGE, true);

      mountInTown(db, 101L, 2001, bikeHash);
      mountInTown(db, 102L, 2002, bikeHash);
      check(
          VehicleValidationService.queryMoveSpeedMultiplier(db, host, SPEED_MAP, FIXED_CLOCK) == 1.45f,
          "PVP 开局前主城骑乘移速倍率应为 1.45f");

      int roomSerial = PvpMatchService.createRoom(dao, 101, "HostUser", "GateRoom", "1V1", "Arena01", 2, 3, false);
      check(roomSerial > 0, "PVP 房间创建成功");
      check(PvpMatchService.joinRoom(dao, roomSerial, 102, "GuestUser", 2), "客队加入房间成功");
      // Mark guest ready
      Map<String, Object> readyOut = new HashMap<>();
      PvpMatchService.handlePacket(dao, 102, guest, new Packet(PvpMatchService.OP_READY, new byte[0]), readyOut);

      List<Map.Entry<Session, Packet>> pushed = new CopyOnWriteArrayList<>();
      PvpMatchService.setOnlineSessionSupplier(() -> List.of(host, guest));
      PvpMatchService.setPushListenerForTest((s, p) -> pushed.add(Map.entry(s, p)));
      try {
        Map<String, Object> startOut = new HashMap<>();
        PvpMatchService.handlePacket(dao, 101, host, new Packet(PvpMatchService.OP_START_PVP, new byte[0]), startOut);
        check(Integer.valueOf(0).equals(startOut.get("Result")), "OP_START_PVP 应返回 Result=0");
      } finally {
        PvpMatchService.setOnlineSessionSupplier(null);
        PvpMatchService.setPushListenerForTest(null);
        P12WaveRouter.shutdownBatchEngine(db);
      }

      check(!host.villageEntry(), "PVP 开局后房主 villageEntry 必须为 false");
      check(!guest.villageEntry(), "PVP 开局后客队 villageEntry 必须为 false");
      check(!isMountedInDb(db, 101L), "PVP 开局后房主 DB mounted 必须为 false");
      check(!isMountedInDb(db, 102L), "PVP 开局后客队 DB mounted 必须为 false");
      check(!VehicleValidationService.isMountedInMemory(101L), "房主内存骑乘态已清零");
      check(!VehicleValidationService.isMountedInMemory(102L), "客队内存骑乘态已清零");
      check(
          VehicleValidationService.queryMoveSpeedMultiplier(db, host, SPEED_MAP, FIXED_CLOCK) == 1.0f,
          "PVP 开局后房主移速倍率恒为 1.0f");
      check(
          VehicleValidationService.queryMoveSpeedMultiplier(db, guest, SPEED_MAP, FIXED_CLOCK) == 1.0f,
          "PVP 开局后客队移速倍率恒为 1.0f");
      check(
          hasDismountPacket(pushed, host, 2001) && hasDismountPacket(pushed, guest, 2002),
          "PVP 开局必须向参战双方广播 0x1089 下马包");
    } finally {
      closeChannels(channels);
    }
  }

  private static void verifyGuildSiegeEntryDismountAndLeaveVillage(Path root) throws Exception {
    Path dbPath = root.resolve("siege_entry.db");
    int bikeHash = (int) OpcodeHash.hash(BIKE_ID);
    List<EmbeddedChannel> channels = new ArrayList<>();
    try (Database db = new Database(dbPath.toString())) {
      seedBaseTables(db, new long[] {201L});
      try (Connection conn = db.open(); Statement st = conn.createStatement()) {
        st.execute("CREATE TABLE game_guild (id INTEGER PRIMARY KEY, level INTEGER NOT NULL, novice INTEGER NOT NULL DEFAULT 0)");
        st.execute("CREATE TABLE guild_member (character_id INTEGER PRIMARY KEY, guild_id INTEGER NOT NULL, grade TEXT NOT NULL, joined_at INTEGER NOT NULL DEFAULT 0)");
        st.execute("INSERT INTO game_guild(id, level, novice) VALUES (9001, 5, 0)");
        st.execute("INSERT INTO guild_member(character_id, guild_id, grade) VALUES (201, 9001, 'MASTER')");
      }
      P12WaveStateDao dao = new P12WaveStateDao(db);

      EmbeddedChannel ch = newChannel(channels);
      Session rider = makeSession("siege-rider", ch, 1L, 201, 3001, "SiegeMaster", VILLAGE, true);
      mountInTown(db, 201L, 3001, bikeHash);

      List<Map.Entry<Session, Packet>> pushed = new CopyOnWriteArrayList<>();
      PvpMatchService.setOnlineSessionSupplier(() -> List.of(rider));
      PvpMatchService.setPushListenerForTest((s, p) -> pushed.add(Map.entry(s, p)));
      try {
        byte[] body = new PacketWriter().u32(1).u64(9001L).u32(0).toByteArray();
        Map<String, Object> out = new HashMap<>();
        PvpMatchService.handlePacket(dao, 201, rider, new Packet(PvpMatchService.OP_JOIN_SIEGE_ENTRY, body), out);
        check(Integer.valueOf(0).equals(out.get("Result")), "OP_JOIN_SIEGE_ENTRY 应返回 Result=0");
      } finally {
        PvpMatchService.setOnlineSessionSupplier(null);
        PvpMatchService.setPushListenerForTest(null);
        P12WaveRouter.shutdownBatchEngine(db);
      }

      check(!rider.villageEntry(), "攻城入场后 villageEntry 必须为 false");
      check(!isMountedInDb(db, 201L), "攻城入场后 DB mounted 必须为 false");
      check(
          VehicleValidationService.queryMoveSpeedMultiplier(db, rider, SPEED_MAP, FIXED_CLOCK) == 1.0f,
          "攻城入场后 queryMoveSpeedMultiplier 恒为 1.0f");
      check(hasDismountPacket(pushed, rider, 3001), "攻城入场必须发送 0x1089 下马包");
    } finally {
      closeChannels(channels);
    }
  }

  private static void verifyTournamentFinalsEntryDismountAndLeaveVillage(Path root) throws Exception {
    Path dbPath = root.resolve("tourn_finals.db");
    int bikeHash = (int) OpcodeHash.hash(BIKE_ID);
    List<EmbeddedChannel> channels = new ArrayList<>();
    try (Database db = new Database(dbPath.toString())) {
      seedBaseTables(db, new long[] {301L, 302L});
      P12WaveStateDao dao = new P12WaveStateDao(db);
      try (Connection conn = db.open()) {
        PvpMatchService.ensureSchema(conn);
        try (Statement st = conn.createStatement()) {
          st.execute(
              "INSERT INTO pvp_tournament_entry(season_id, character_id, player_name, state, prelim_wins, room_serial, reward_claimed, updated_at) "
                  + "VALUES (1, 301, 'FinalistA', 'QUALIFIED_FINALS', 2, 0, 0, 1000), "
                  + "(1, 302, 'FinalistB', 'QUALIFIED_FINALS', 2, 0, 0, 1000)");
          st.execute(
              "INSERT INTO pvp_tournament_match(season_id, round_number, slot_index, red_character_id, red_player_name, blue_character_id, blue_player_name, room_serial, state, updated_at) "
                  + "VALUES (1, 1, 1, 301, 'FinalistA', 302, 'FinalistB', 0, 'SCHEDULED', 1000)");
        }
      }

      EmbeddedChannel chA = newChannel(channels);
      Session riderA = makeSession("tourn-a", chA, 1L, 301, 4001, "FinalistA", VILLAGE, true);
      mountInTown(db, 301L, 4001, bikeHash);

      List<Map.Entry<Session, Packet>> pushed = new CopyOnWriteArrayList<>();
      PvpMatchService.setOnlineSessionSupplier(() -> List.of(riderA));
      PvpMatchService.setPushListenerForTest((s, p) -> pushed.add(Map.entry(s, p)));
      try {
        Map<String, Object> out = new HashMap<>();
        PvpMatchService.handlePacket(dao, 301, riderA, new Packet(PvpMatchService.OP_JOIN_FINALS_ROOM, new byte[0]), out);
        check(Integer.valueOf(0).equals(out.get("Result")), "OP_JOIN_FINALS_ROOM 应返回 Result=0");
      } finally {
        PvpMatchService.setOnlineSessionSupplier(null);
        PvpMatchService.setPushListenerForTest(null);
        P12WaveRouter.shutdownBatchEngine(db);
      }

      check(!riderA.villageEntry(), "锦标赛决赛入场后 villageEntry 必须为 false");
      check(!isMountedInDb(db, 301L), "锦标赛决赛入场后 DB mounted 必须为 false");
      check(
          VehicleValidationService.queryMoveSpeedMultiplier(db, riderA, SPEED_MAP, FIXED_CLOCK) == 1.0f,
          "锦标赛决赛入场后 queryMoveSpeedMultiplier 恒为 1.0f");
      check(hasDismountPacket(pushed, riderA, 4001), "锦标赛决赛入场必须发送 0x1089 下马包");
    } finally {
      closeChannels(channels);
    }
  }

  private static void verifyDamagePlayerDismountAndUnmountedZeroDbFastPath(Path root) throws Exception {
    Path dbPath = root.resolve("damage_dismount.db");
    int bikeHash = (int) OpcodeHash.hash(BIKE_ID);
    List<EmbeddedChannel> channels = new ArrayList<>();
    try (Database db = new Database(dbPath.toString())) {
      seedBaseTables(db, new long[] {401L});
      EmbeddedChannel ch = newChannel(channels);
      Session rider = makeSession("hit-rider", ch, 1L, 401, 5001, "HitUser", VILLAGE, true);
      rider.actorStatusValues(Map.of("MaxHp", 1000.0));
      rider.combatPlayerHp(1000.0);

      mountInTown(db, 401L, 5001, bikeHash);
      check(VehicleValidationService.isMountedInMemory(401L), "受击前内存骑乘态应为 true");

      StageCombatState combat = rider.stageRoom().combat();
      Method damageTarget =
          Class.forName("org.jfzr.protocol.StageTargetDamage")
              .getDeclaredMethod(
                  "damageTarget",
                  StageCombatState.class,
                  Session.class,
                  int.class,
                  int.class,
                  double.class,
                  long.class);
      damageTarget.setAccessible(true);
      double hpAfter = (double) damageTarget.invoke(null, combat, rider, 5001, 9001, 50.0, 1_000_000_000L);
      check(hpAfter == 950.0, "受击后玩家 HP 应扣减至 950.0");
      check(!isMountedInDb(db, 401L), "受击后 DB mounted 必须为 false");
      check(!VehicleValidationService.isMountedInMemory(401L), "受击后内存骑乘态必须为 false");
      check(
          VehicleValidationService.queryMoveSpeedMultiplier(db, rider, SPEED_MAP, FIXED_CLOCK) == 1.0f,
          "受击后移速倍率恒为 1.0f");
      List<Packet> pkts = drainRidePackets(ch);
      check(pkts.size() == 1, "受击强制下马应向玩家下发 1 个 0x1089 包");
      checkRidePacket(pkts.get(0), VehicleValidationService.RESULT_OK, 5001, 0, "受击下马包");

      // Unmounted fast-path: hold exclusive SQLite write lock and verify damagePlayer hits 0 DB
      try (Connection lockConn = openWriteLock(dbPath)) {
        double hpAfter2 =
            (double) damageTarget.invoke(null, combat, rider, 5001, 9001, 25.0, 2_000_000_000L);
        check(hpAfter2 == 925.0, "未骑乘状态下持 DB 写锁受击必须零 DB 开销且不阻塞");
        check(drainRidePackets(ch).isEmpty(), "未骑乘受击不得重复发下马包");
        releaseWriteLock(lockConn);
      }
    } finally {
      closeChannels(channels);
    }
  }

  private static void verifySkillCastDismountAndUnmountedZeroDbFastPath(Path root) throws Exception {
    Path dbPath = root.resolve("skill_dismount.db");
    int bikeHash = (int) OpcodeHash.hash(BIKE_ID);
    SoloBalance solo = new SoloBalance(true, 0, 0, 0, 1, 150, 0);
    List<EmbeddedChannel> channels = new ArrayList<>();
    GameContext ctx = null;
    Database db = null;
    try {
      db = new Database(dbPath.toString(), solo);
      seedFullGameTables(db, new long[] {501L, 502L});
      ServerConfig cfg = buildConfig(dbPath, root.toString(), solo);
      ctx = constructContext(cfg, db);

      EmbeddedChannel casterCh = newChannel(channels);
      EmbeddedChannel peerCh = newChannel(channels);
      Session caster = registerCtxSession(ctx, casterCh, 1L, 501, 6001, "Caster", VILLAGE, true);
      registerCtxSession(ctx, peerCh, 2L, 502, 6002, "TownPeer", VILLAGE, true);

      // Mount via handleRideVehicle so ctx & broadcaster are captured
      final GameContext finalCtx = ctx;
      VehicleValidationService.handleRideVehicle(
          finalCtx,
          caster,
          rideRequest(bikeHash),
          (s, p) -> Phase8GameplayRouter.broadcastToSameStage(finalCtx, s, p));
      drainRidePackets(casterCh);
      drainRidePackets(peerCh);
      check(VehicleValidationService.isMountedInMemory(501L), "施法前内存骑乘态应为 true");

      GameHandler gameHandler = allocateGameHandlerWithCtx(ctx);
      Method applySkill =
          CombatActionRouter.class.getDeclaredMethod(
              "applySkillAndPublishMana", GameHandler.class, Session.class, Packet.class);
      applySkill.setAccessible(true);

      Packet skillPkt = buildUseSkillPacket(0x12345678);
      applySkill.invoke(null, gameHandler, caster, skillPkt);

      check(!isMountedInDb(db, 501L), "施法后 DB mounted 必须为 false");
      check(!VehicleValidationService.isMountedInMemory(501L), "施法后内存骑乘态必须为 false");
      check(
          VehicleValidationService.queryMoveSpeedMultiplier(db, caster, SPEED_MAP, FIXED_CLOCK) == 1.0f,
          "施法后移速倍率恒为 1.0f");
      List<Packet> casterPkts = drainRidePackets(casterCh);
      List<Packet> peerPkts = drainRidePackets(peerCh);
      check(casterPkts.size() == 1 && peerPkts.size() == 1, "施法下马应广播至本人与同图玩家");
      checkRidePacket(casterPkts.get(0), VehicleValidationService.RESULT_OK, 6001, 0, "施法者下马包");
      checkRidePacket(peerPkts.get(0), VehicleValidationService.RESULT_OK, 6001, 0, "同图观察者下马包");

      // Unmounted fast-path under SQLite write lock
      try (Connection lockConn = openWriteLock(dbPath)) {
        applySkill.invoke(null, gameHandler, caster, skillPkt);
        check(drainRidePackets(casterCh).isEmpty(), "未骑乘施法零 DB 开销且不发下马包");
        releaseWriteLock(lockConn);
      }
    } finally {
      closeChannels(channels);
      if (ctx != null) {
        ctx.close();
      } else if (db != null) {
        db.close();
      }
    }
  }

  private static void verifyEntryInProgressBlocksMount100Percent(Path root) throws Exception {
    Path dbPath = root.resolve("entry_progress.db");
    int bikeHash = (int) OpcodeHash.hash(BIKE_ID);
    SoloBalance solo = new SoloBalance(true, 0, 0, 0, 1, 150, 0);
    List<EmbeddedChannel> channels = new ArrayList<>();
    GameContext ctx = null;
    Database db = null;
    try {
      db = new Database(dbPath.toString(), solo);
      seedFullGameTables(db, new long[] {601L});
      ServerConfig cfg = buildConfig(dbPath, root.toString(), solo);
      ctx = constructContext(cfg, db);

      EmbeddedChannel riderCh = newChannel(channels);
      Session rider = registerCtxSession(ctx, riderCh, 1L, 601, 7001, "acc_601", VILLAGE, true);
      ctx.sessions().claimAccountOwnership(rider);

      Method tryAcquire = StageLifecycleRouter.class.getDeclaredMethod("tryAcquireEntry", Session.class);
      Method clearEntry = StageLifecycleRouter.class.getDeclaredMethod("clearEntryInProgress", Session.class);
      tryAcquire.setAccessible(true);
      clearEntry.setAccessible(true);
      Method routerHandle =
          Phase8GameplayRouter.class.getDeclaredMethod(
              "handle", GameContext.class, Session.class, Packet.class);
      routerHandle.setAccessible(true);

      check((boolean) tryAcquire.invoke(null, rider), "成功标记切图进行中");
      check(StageLifecycleRouter.isEntryInProgress(rider), "isEntryInProgress 应返回 true");
      try {
        boolean handled = (boolean) routerHandle.invoke(null, ctx, rider, rideRequest(bikeHash));
        check(!handled, "切图进行中发送 0x1089 必须被 Phase8GameplayRouter 100% 拒绝");
        check(!isMountedInDb(db, 601L), "切图进行中拒绝上马不得写库");
        check(drainRidePackets(riderCh).isEmpty(), "切图进行中拒绝上马不得广播");
      } finally {
        clearEntry.invoke(null, rider);
      }

      check(!StageLifecycleRouter.isEntryInProgress(rider), "清理后 isEntryInProgress 应为 false");
      boolean handledAfter = (boolean) routerHandle.invoke(null, ctx, rider, rideRequest(bikeHash));
      check(handledAfter, "切图完成后主城 0x1089 上马应正常放行");
      check(isMountedInDb(db, 601L), "切图完成后上马写入 DB 成功");
    } finally {
      closeChannels(channels);
      if (ctx != null) {
        ctx.close();
      } else if (db != null) {
        db.close();
      }
    }
  }

  private static void verifyMovementSpeedGateUsesQueryMoveSpeedMultiplier(Path root) throws Exception {
    Path dbPath = root.resolve("speed_gate.db");
    int bikeHash = (int) OpcodeHash.hash(BIKE_ID);
    List<EmbeddedChannel> channels = new ArrayList<>();
    try (Database db = new Database(dbPath.toString())) {
      seedBaseTables(db, new long[] {701L});
      EmbeddedChannel ch = newChannel(channels);
      Session rider = makeSession("speed-rider", ch, 1L, 701, 8001, "SpeedRider", VILLAGE, true);
      mountInTown(db, 701L, 8001, bikeHash);

      MovementConsistencyValidator.Authority base =
          new MovementConsistencyValidator.Authority(500.0, 1.0, 1.0, 0.0, 200.0, 1000L);
      MovementConsistencyValidator.Authority inTownMounted =
          FairPlayReportBridge.applyVehicleSpeedMultiplier(db, rider, base, SPEED_MAP);
      check(
          Math.abs(inTownMounted.limit() - 500.0 * 1.45) < 0.01,
          "主城合法骑乘时 applyVehicleSpeedMultiplier 应应用配置倍率");

      // Switch to non-town (PVP / dungeon) -> strictly 1.0x even if DB row still existed
      rider.villageEntry(false);
      MovementConsistencyValidator.Authority inCombat =
          FairPlayReportBridge.applyVehicleSpeedMultiplier(db, rider, base, SPEED_MAP);
      check(
          Math.abs(inCombat.limit() - base.limit()) < 0.01,
          "非安全区/PVP 场景 applyVehicleSpeedMultiplier 必须严格归为 1.0x");

      // End-to-end checkPosition: baseline then extreme speed jump must trigger violation
      Signal s1 = FairPlayReportBridge.checkPosition(db, rider, new float[] {0f, 0f, 0f}, 1000L);
      check(s1.allowedEvent(), "初始位置锚点应放行");
      Signal s2 = FairPlayReportBridge.checkPosition(db, rider, new float[] {50000f, 0f, 0f}, 1100L);
      check(!s2.allowedEvent(), "超速位移必须被 FairPlayReportBridge.checkPosition 拦截");
      FairPlayReportBridge.clear(rider);
    } finally {
      closeChannels(channels);
    }
  }

  private static void seedFullGameTables(Database db, long[] charIds) throws Exception {
    db.applySchema();
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute("CREATE TABLE IF NOT EXISTS StageInfo (Id TEXT PRIMARY KEY, StageType TEXT)");
      st.execute("INSERT OR REPLACE INTO StageInfo(Id, StageType) VALUES ('" + VILLAGE + "', 'VILLAGE')");
      VehicleValidationService.ensureSchema(conn);
      for (int i = 0; i < charIds.length; i++) {
        long cid = charIds[i];
        long accId = i + 1L;
        st.execute("INSERT OR IGNORE INTO account(id, login, password_hash) VALUES (" + accId + ", 'acc_" + cid + "', '')");
        st.execute(
            "INSERT OR IGNORE INTO game_character(id, account_id, slot_index, name, class_id, level, gold) "
                + "VALUES (" + cid + ", " + accId + ", 0, 'Hero" + cid + "', 1, 60, 1000)");
        st.execute("INSERT OR REPLACE INTO p14_permanent_vehicle(account_id, vehicle_id, source_uid) VALUES (" + accId + ", '" + BIKE_ID + "', " + (10000 + cid) + ")");
      }
    }
  }

  private static void seedBaseTables(Database db, long[] charIds) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute("CREATE TABLE IF NOT EXISTS game_character (id INTEGER PRIMARY KEY, account_id INTEGER NOT NULL, delete_at TEXT)");
      st.execute("CREATE TABLE IF NOT EXISTS StageInfo (Id TEXT PRIMARY KEY, StageType TEXT)");
      st.execute("INSERT OR REPLACE INTO StageInfo(Id, StageType) VALUES ('" + VILLAGE + "', 'VILLAGE')");
      VehicleValidationService.ensureSchema(conn);
      for (int i = 0; i < charIds.length; i++) {
        long cid = charIds[i];
        long accId = i + 1L;
        st.execute("INSERT OR REPLACE INTO game_character(id, account_id, delete_at) VALUES (" + cid + ", " + accId + ", NULL)");
        st.execute("INSERT OR REPLACE INTO p14_permanent_vehicle(account_id, vehicle_id, source_uid) VALUES (" + accId + ", '" + BIKE_ID + "', " + (10000 + cid) + ")");
      }
    }
  }

  private static void mountInTown(Database db, long charId, int serial, int bikeHash) {
    var outcome = VehicleValidationService.validateAndBuild(db, charId, serial, bikeHash, true, true, FIXED_CLOCK);
    check(outcome.allowed() && outcome.vehicleHash() == bikeHash, "初始主城上马应成功 char=" + charId);
  }

  private static boolean isMountedInDb(Database db, long charId) throws Exception {
    try (Connection conn = db.open();
        var ps = conn.prepareStatement("SELECT mounted FROM p14_vehicle_ride_state WHERE character_id=?")) {
      ps.setLong(1, charId);
      try (var rs = ps.executeQuery()) {
        return rs.next() && rs.getInt(1) != 0;
      }
    }
  }

  private static boolean hasDismountPacket(
      List<Map.Entry<Session, Packet>> pushed, Session target, int expectedSerial) {
    for (var entry : pushed) {
      if (entry.getKey() == target
          && entry.getValue() != null
          && entry.getValue().opcode() == VehicleValidationService.OP_RIDE_VEHICLE) {
        PacketReader r = new PacketReader(entry.getValue().body());
        if (r.u32() == VehicleValidationService.RESULT_OK
            && (int) r.u32() == expectedSerial
            && r.u32() == 0L) {
          return true;
        }
      }
    }
    return false;
  }

  private static Session makeSession(
      String id, EmbeddedChannel ch, long accId, int charId, int serial, String account,
      String stage, boolean village) {
    Session s = new Session(id, ch, Stage.GAME);
    s.account(account);
    s.accountId(accId);
    s.characterId(charId);
    s.playerSelected(true);
    s.playerSerial(serial);
    s.currentStage(stage);
    s.villageEntry(village);
    s.combatPlayerHp(1000.0);
    return s;
  }

  private static Session registerCtxSession(
      GameContext ctx, EmbeddedChannel ch, long accId, int charId, int serial, String account,
      String stage, boolean village) {
    Session s = makeSession("ctx-" + charId, ch, accId, charId, serial, account, stage, village);
    ctx.sessions().add(s);
    return s;
  }

  private static GameHandler allocateGameHandlerWithCtx(GameContext ctx) throws Exception {
    var unsafeField = sun.misc.Unsafe.class.getDeclaredField("theUnsafe");
    unsafeField.setAccessible(true);
    sun.misc.Unsafe unsafe = (sun.misc.Unsafe) unsafeField.get(null);
    GameHandler gh = (GameHandler) unsafe.allocateInstance(GameHandler.class);
    var ctxField = GameHandler.class.getDeclaredField("ctx");
    ctxField.setAccessible(true);
    ctxField.set(gh, ctx);
    return gh;
  }

  private static Packet buildUseSkillPacket(int skillHash) {
    byte[] payload = new PacketWriter().u32(skillHash).u32(0).u32(0).u32(0).u16(0).toByteArray();
    return wrapNativeEnvelope(0xE9E0, payload);
  }

  private static Packet rideRequest(int vehicleHash) {
    byte[] payload = new PacketWriter().u32(0).u32(999999).u32(vehicleHash).toByteArray();
    return wrapNativeEnvelope(VehicleValidationService.OP_RIDE_VEHICLE, payload);
  }

  private static Packet wrapNativeEnvelope(int opcode, byte[] payload) {
    byte[] body = new byte[payload.length + 3];
    System.arraycopy(payload, 0, body, 0, payload.length);
    body[payload.length] = 0;
    int crc = computeEnvelopeCrc(opcode, body);
    body[body.length - 2] = (byte) ((crc >>> 8) & 0xFF);
    body[body.length - 1] = (byte) (crc & 0xFF);
    return new Packet(opcode, body);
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
      crc = ((crc << 8) & 0xFFFF) ^ table[(crc >>> 8) ^ (h & 0xFF)];
    }
    for (int i = 0; i < body.length - 2; i++) {
      crc = ((crc << 8) & 0xFFFF) ^ table[(crc >>> 8) ^ (body[i] & 0xFF)];
    }
    return crc;
  }

  private static List<Packet> drainRidePackets(EmbeddedChannel ch) {
    List<Packet> out = new ArrayList<>();
    Object msg;
    while ((msg = ch.readOutbound()) != null) {
      if (msg instanceof ByteBuf buf) {
        try {
          byte[] bytes = new byte[buf.readableBytes()];
          buf.readBytes(bytes);
          int pos = 0;
          while (pos + FrameCodec.HEADER_LEN <= bytes.length) {
            int frameLen = (bytes[pos] & 0xFF) | ((bytes[pos + 1] & 0xFF) << 8);
            if (frameLen < FrameCodec.HEADER_LEN || pos + frameLen > bytes.length) {
              break;
            }
            int op = (bytes[pos + 4] & 0xFF) | ((bytes[pos + 5] & 0xFF) << 8);
            byte[] body = new byte[frameLen - FrameCodec.HEADER_LEN];
            System.arraycopy(bytes, pos + FrameCodec.HEADER_LEN, body, 0, body.length);
            if (op == VehicleValidationService.OP_RIDE_VEHICLE) {
              out.add(new Packet(op, body));
            }
            pos += frameLen;
          }
        } finally {
          buf.release();
        }
      }
    }
    return out;
  }

  private static void checkRidePacket(
      Packet pkt, int expectedResult, int expectedSerial, int expectedHash, String label) {
    check(pkt != null && pkt.opcode() == VehicleValidationService.OP_RIDE_VEHICLE, label + " opcode");
    PacketReader r = new PacketReader(pkt.body());
    check((int) r.u32() == expectedResult, label + " result");
    check((int) r.u32() == expectedSerial, label + " serial");
    check((int) r.u32() == expectedHash, label + " hash");
  }

  private static Connection openWriteLock(Path dbPath) throws Exception {
    Connection conn = DriverManager.getConnection("jdbc:sqlite:" + dbPath);
    try (Statement st = conn.createStatement()) {
      st.execute("BEGIN IMMEDIATE");
    }
    return conn;
  }

  private static void releaseWriteLock(Connection conn) {
    if (conn == null) {
      return;
    }
    try (Statement st = conn.createStatement()) {
      st.execute("ROLLBACK");
    } catch (Exception ignored) {
    }
  }

  private static EmbeddedChannel newChannel(List<EmbeddedChannel> channels) {
    EmbeddedChannel ch = new EmbeddedChannel();
    channels.add(ch);
    return ch;
  }

  private static void closeChannels(List<EmbeddedChannel> channels) {
    for (EmbeddedChannel ch : channels) {
      ch.finishAndReleaseAll();
    }
  }

  private static ServerConfig buildConfig(Path dbPath, String resourceRoot, SoloBalance solo) {
    return new ServerConfig(
        "127.0.0.1", 23333, 23332, 23331, dbPath.toString(), resourceRoot,
        ServerConfig.FrameMode.FRAMED, 4096, "TestWorld", "COMFORTABLE", "127.0.0.1",
        "INFO", false, 65389, false, false, "13", false, 6, 8, 30, 15, false, "", solo);
  }

  private static GameContext constructContext(ServerConfig config, Database db) throws Exception {
    Constructor<GameContext> ctor =
        GameContext.class.getDeclaredConstructor(ServerConfig.class, Database.class);
    ctor.setAccessible(true);
    return ctor.newInstance(config, db);
  }

  private static void deleteRecursively(Path dir) throws Exception {
    if (dir == null || !Files.exists(dir)) {
      return;
    }
    try (var walk = Files.walk(dir)) {
      walk.sorted(Comparator.reverseOrder()).forEach(p -> {
        try {
          Files.deleteIfExists(p);
        } catch (Exception ignored) {
        }
      });
    }
  }

  private static void check(boolean cond, String message) {
    if (!cond) {
      throw new AssertionError("FAIL: " + message);
    }
    assertions++;
  }
}
