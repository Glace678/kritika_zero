// 【模块职责】定向验证 19/19 入口统一守卫、0x4214 权威骰子轮次防刷、0x87C3/0x1B9D/0x749E/0xACDF 边界及观战/大厅并发原子性。
// 【上游入口与下游输出】独立临时 SQLite 库中驱动 P12CombatStageService / P12WaveRouter / StageLobbyStateStore，核对回包、DB 状态与断线零泄漏。
// 【线程模型与不变量】固定时钟与隔离临时库执行，退出前恢复时钟、关闭批引擎并清理全部静态表。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更 StageLobbyStateStore 或 StageVisitRequests 后必跑本回归测试。

import io.netty.channel.embedded.EmbeddedChannel;
import java.lang.reflect.Field;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.feature.P12CombatStageService;
import org.jfzr.feature.P12WaveRouter;
import org.jfzr.feature.StageG12LifecycleBridge;
import org.jfzr.feature.StageLobbyStateStore;
import org.jfzr.protocol.FrameCodec;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.RoleListBuilder;
import org.jfzr.redteam.guards.L100_StageLobbyLeakGuard;
import org.jfzr.session.Session;

public final class StageLobbyVisitDiceSecurityRegression {
  private static int assertions = 0;

  private StageLobbyVisitDiceSecurityRegression() {}

  private static void check(boolean condition, String label) {
    assertions++;
    if (!condition) {
      throw new AssertionError("StageLobbyVisitDiceSecurityRegression FAILED: " + label);
    }
  }

  private static int asInt(Map<String, Object> map, String key) {
    Object v = map.get(key);
    return v instanceof Number n ? n.intValue() : 0;
  }

  private static long asLong(Map<String, Object> map, String key) {
    Object v = map.get(key);
    return v instanceof Number n ? n.longValue() : 0L;
  }

  private static byte[] wrapNativeEnvelope(int opcode, byte[] payload, int seq) {
    byte[] safe = payload == null ? new byte[0] : payload;
    byte[] out = new byte[safe.length + 3];
    System.arraycopy(safe, 0, out, 0, safe.length);
    out[safe.length] = (byte) (seq & 0xFF);
    int total = FrameCodec.HEADER_LEN + out.length;
    int stream = FrameCodec.HASH_NETSTREAM;
    int crc = 0;
    crc = crcStep(crc, total);
    crc = crcStep(crc, total >>> 8);
    crc = crcStep(crc, stream);
    crc = crcStep(crc, stream >>> 8);
    crc = crcStep(crc, opcode);
    crc = crcStep(crc, opcode >>> 8);
    for (int i = 0; i < out.length - 2; i++) {
      crc = crcStep(crc, out[i]);
    }
    out[out.length - 2] = (byte) ((crc >>> 8) & 0xFF);
    out[out.length - 1] = (byte) (crc & 0xFF);
    return out;
  }

  private static int crcStep(int value, int input) {
    int cur = ((value >>> 8) ^ (input & 0xFF)) << 8;
    for (int bit = 0; bit < 8; bit++) {
      cur = ((cur << 1) ^ ((cur & 0x8000) != 0 ? 0x8005 : 0)) & 0xFFFF;
    }
    return ((value << 8) & 0xFFFF) ^ cur;
  }

  private static Session makeOnlineSession(
      EmbeddedChannel channel, int charId, long accountId, int serial, String account) {
    Session s = new Session("sec-on-" + charId, channel, null);
    s.characterId(charId);
    s.accountId(accountId);
    s.playerSerial(serial);
    s.account(account);
    return s;
  }

  private static Session makeOfflineSession(int charId, long accountId, int serial, String account) {
    Session s = new Session("sec-off-" + charId, null, null);
    s.characterId(charId);
    s.accountId(accountId);
    s.playerSerial(serial);
    s.account(account);
    return s;
  }

  private static Map<String, Object> dispatchAndDecode(
      Database db, Session session, int opcode, byte[] body) {
    List<Packet> sink = new ArrayList<>();
    boolean handled = P12WaveRouter.dispatch(db, session, new Packet(opcode, body), sink::add);
    check(handled, "dispatch handled op=0x" + Integer.toHexString(opcode));
    P12BinaryWireCodec.RouteSchema schema = P12BinaryWireCodec.route(opcode);
    if (!schema.emitsReply()) {
      return Map.of();
    }
    check(sink.size() == 1, "single reply for op=0x" + Integer.toHexString(opcode));
    return P12BinaryWireCodec.decodeReply(schema, sink.get(0).body());
  }

  private static int countDiceRows(Database db, int characterId) throws Exception {
    try (Connection conn = db.open()) {
      try (PreparedStatement checkTbl =
          conn.prepareStatement(
              "SELECT 1 FROM sqlite_master WHERE type='table' AND name='g12_dice_roll_log'")) {
        try (ResultSet rs = checkTbl.executeQuery()) {
          if (!rs.next()) {
            return 0;
          }
        }
      }
      try (PreparedStatement ps =
          conn.prepareStatement("SELECT COUNT(*) FROM g12_dice_roll_log WHERE character_id = ?")) {
        ps.setInt(1, characterId);
        try (ResultSet rs = ps.executeQuery()) {
          return rs.next() ? rs.getInt(1) : 0;
        }
      }
    }
  }

  private static int countProgressionRows(Database db, int characterId) throws Exception {
    try (Connection conn = db.open()) {
      try (PreparedStatement checkTbl =
          conn.prepareStatement(
              "SELECT 1 FROM sqlite_master WHERE type='table' AND name='p12_progression_state'")) {
        try (ResultSet rs = checkTbl.executeQuery()) {
          if (!rs.next()) {
            return 0;
          }
        }
      }
      try (PreparedStatement ps =
          conn.prepareStatement(
              "SELECT COUNT(*) FROM p12_progression_state WHERE character_id = ?")) {
        ps.setInt(1, characterId);
        try (ResultSet rs = ps.executeQuery()) {
          return rs.next() ? rs.getInt(1) : 0;
        }
      }
    }
  }

  private static String readWatchRoomState(Database db, long roomNumber) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps =
            conn.prepareStatement(
                "SELECT state FROM g12_watchable_stage_room WHERE room_number = ?")) {
      ps.setLong(1, roomNumber);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getString(1) : "";
      }
    }
  }

  private static void verifyDiceAntiDosAndRoundStateMachine(Database db, P12WaveStateDao dao)
      throws Exception {
    Instant t0 = Instant.parse("2026-12-30T10:00:00Z");
    StageLobbyStateStore.useClock(Clock.fixed(t0, ZoneOffset.UTC));
    EmbeddedChannel ch = new EmbeddedChannel();
    int charId = 9101;
    int offlineCharId = 9102;
    try {
      Session online = makeOnlineSession(ch, charId, 9101L, 91010, "DiceAttacker");
      online.currentStage("Ep05Stage01");
      // 模拟经由 StageVisitRequests 观测到的在线会话
      StageLobbyStateStore.observeSession(online);

      // 1. 未登记活跃轮次时连续递增 roundId 发送 200 次 0x4214 -> 全部拒绝且 SQLite 0 新增行
      for (int i = 1; i <= 200; i++) {
        byte[] wrapped =
            wrapNativeEnvelope(
                P12CombatStageService.OP_ROLL_DICE, new PacketWriter().u32(i).toByteArray(), i);
        Map<String, Object> rep =
            dispatchAndDecode(db, online, P12CombatStageService.OP_ROLL_DICE, wrapped);
        check(
            asInt(rep, "Result") == 1 && asInt(rep, "RandomNumber") == 0,
            "unregistered online 0x4214 #" + i + " rejected with Result=1 RandomNumber=0");
      }
      dao.flush();
      check(countDiceRows(db, charId) == 0, "200 forged online 0x4214 insert 0 rows");
      check("".equals(dao.getPreference(charId, "last_dice_roll", "")), "no last_dice_roll written");

      // 推进时钟越过频控窗口，验证城镇场景即使登记轮次也拒绝
      StageLobbyStateStore.useClock(Clock.fixed(t0.plusSeconds(20), ZoneOffset.UTC));
      StageLobbyStateStore.openDiceRound(charId, 5001, 60_000L);
      online.currentStage("Ep01Village01");
      byte[] round5001 =
          wrapNativeEnvelope(
              P12CombatStageService.OP_ROLL_DICE, new PacketWriter().u32(5001).toByteArray(), 1);
      Map<String, Object> townRoll =
          dispatchAndDecode(db, online, P12CombatStageService.OP_ROLL_DICE, round5001);
      check(
          asInt(townRoll, "Result") == 1 && asInt(townRoll, "RandomNumber") == 0,
          "online 0x4214 rejected in town even with open round");

      // 2. 合法副本场景 + 合法信封 + 活跃轮次 5001 -> 成功返回 [1,100]，重放返回 Result=1 与原值，偏好表一致
      online.currentStage("Ep05Stage01");
      Map<String, Object> okRoll =
          dispatchAndDecode(db, online, P12CombatStageService.OP_ROLL_DICE, round5001);
      int rolled = asInt(okRoll, "RandomNumber");
      check(
          asInt(okRoll, "Result") == 0 && rolled >= 1 && rolled <= 100,
          "authorized online 0x4214 succeeds with RandomNumber in [1,100]");
      Map<String, Object> replayRoll =
          dispatchAndDecode(db, online, P12CombatStageService.OP_ROLL_DICE, round5001);
      check(
          asInt(replayRoll, "Result") == 1 && asInt(replayRoll, "RandomNumber") == rolled,
          "replayed round 5001 returns Result=1 and original roll");
      dao.flush();
      check(countDiceRows(db, charId) == 1, "g12_dice_roll_log has exactly 1 row for round 5001");
      check(
          Integer.toString(rolled).equals(dao.getPreference(charId, "last_dice_roll", "")),
          "p12_player_preferences.last_dice_roll matches g12_dice_roll_log");

      // 3. 轮次过期后拒绝
      StageLobbyStateStore.useClock(Clock.fixed(t0.plusSeconds(100), ZoneOffset.UTC));
      Map<String, Object> expiredRoll =
          dispatchAndDecode(db, online, P12CombatStageService.OP_ROLL_DICE, round5001);
      check(
          asInt(expiredRoll, "Result") == 1 && asInt(expiredRoll, "RandomNumber") == 0,
          "expired dice round rejected");

      // 4. 未观测会话（离线 4 参路径）受频控与单位窗口落库上限（64）约束
      Session unobserved = makeOfflineSession(offlineCharId, 9102L, 91020, "OfflineSpammer");
      int acceptedOffline = 0;
      long baseSec = 200L;
      for (int batch = 0; batch < 10; batch++) {
        // 每 11 秒跨过 10s 频控窗，但在 60s 离线配额窗内累计尝试超过 64 次
        StageLobbyStateStore.useClock(Clock.fixed(t0.plusSeconds(baseSec + batch * 5L), ZoneOffset.UTC));
        for (int j = 1; j <= 10; j++) {
          int rId = batch * 100 + j;
          Map<String, Object> rep =
              dispatchAndDecode(
                  db,
                  unobserved,
                  P12CombatStageService.OP_ROLL_DICE,
                  new PacketWriter().u32(rId).toByteArray());
          if (asInt(rep, "Result") == 0) {
            acceptedOffline++;
          }
        }
      }
      dao.flush();
      check(
          acceptedOffline > 0 && acceptedOffline <= 64 && countDiceRows(db, offlineCharId) == acceptedOffline,
          "unobserved offline 0x4214 bounded by rate limit and 64/window quota (accepted=" + acceptedOffline + ")");
    } finally {
      StageLobbyStateStore.forgetSession(charId);
      StageLobbyStateStore.forgetSession(offlineCharId);
      StageLobbyStateStore.resetClock();
      ch.finishAndReleaseAll();
    }
    System.out.println("PASS: verifyDiceAntiDosAndRoundStateMachine");
  }

  private static void verifyBoundarySanitizationAndTestStageWatchClose(
      Database db, P12WaveStateDao dao) throws Exception {
    EmbeddedChannel onlineCh = new EmbeddedChannel();
    int offChar = 9201;
    int onChar = 9202;
    int watcherChar = 9203;
    try {
      Session off = makeOfflineSession(offChar, 9201L, 92010, "BoundaryOff");
      Session online = makeOnlineSession(onlineCh, onChar, 9202L, 92020, "BoundaryOn");
      Session watcher = makeOfflineSession(watcherChar, 9203L, 92030, "BoundaryWatcher");

      // 1. 0x87C3: 合法白名单通过，65 字符超长与 \n/\r/\0 注入被拒（离线空串，在线抑制回包）
      Map<String, Object> okCmd =
          dispatchAndDecode(
              db, off, P12CombatStageService.OP_ADD_ACTION_COMMAND, RoleListBuilder.wstr("CMD_OK-1.2"));
      check("CMD_OK-1.2".equals(okCmd.get("CommandId")), "0x87C3 accepts valid CommandId");

      String over65 = "A".repeat(65);
      for (String bad : List.of(over65, "CMD\nINJ", "CMD\rINJ", "CMD\0INJ", "CMD;DROP")) {
        Map<String, Object> offBad =
            dispatchAndDecode(
                db, off, P12CombatStageService.OP_ADD_ACTION_COMMAND, RoleListBuilder.wstr(bad));
        check("".equals(offBad.get("CommandId")), "offline 0x87C3 rejects bad CommandId");

        List<Packet> onSink = new ArrayList<>();
        P12WaveRouter.dispatch(
            db,
            online,
            new Packet(
                P12CombatStageService.OP_ADD_ACTION_COMMAND,
                wrapNativeEnvelope(
                    P12CombatStageService.OP_ADD_ACTION_COMMAND, RoleListBuilder.wstr(bad), 1)),
            onSink::add);
        check(onSink.isEmpty(), "online 0x87C3 suppresses reply for bad CommandId");
      }

      // 2. 0x1B9D: 空包体与 body[0]=2 返回 Result=1, IsReady=false
      byte[] stageSel =
          new PacketWriter().bytes(RoleListBuilder.wstr("Ep02Stage01")).u32(2).toByteArray();
      check(
          asInt(dispatchAndDecode(db, off, P12CombatStageService.OP_ROLE_COMBAT_SELECT, stageSel), "Result")
              == 0,
          "select stage before 0x1B9D check");
      Map<String, Object> emptyReady =
          dispatchAndDecode(db, off, P12CombatStageService.OP_ROLE_CHANGE_READY, new byte[0]);
      check(
          asInt(emptyReady, "Result") == 1
              && Boolean.FALSE.equals(emptyReady.get("IsReady"))
              && dao.loadProgressionLevel(offChar, "role_change_ready", 0) == 0,
          "0x1B9D empty body rejected with Result=1 IsReady=false");
      Map<String, Object> invalidByteReady =
          dispatchAndDecode(db, off, P12CombatStageService.OP_ROLE_CHANGE_READY, new byte[] {2});
      check(
          asInt(invalidByteReady, "Result") == 1
              && Boolean.FALSE.equals(invalidByteReady.get("IsReady"))
              && dao.loadProgressionLevel(offChar, "role_change_ready", 0) == 0,
          "0x1B9D body[0]=2 rejected with Result=1 IsReady=false");

      // 3. 0x749E: roleType=999 / 17 被拒且不覆盖既有角色类型
      Map<String, Object> role3 =
          dispatchAndDecode(
              db, off, P12CombatStageService.OP_REQUEST_ROLE_SELECT, new PacketWriter().u32(3).toByteArray());
      check(asInt(role3, "Result") == 0 && asInt(role3, "RoleType") == 3, "0x749E accepts roleType=3");
      Map<String, Object> role999 =
          dispatchAndDecode(
              db, off, P12CombatStageService.OP_REQUEST_ROLE_SELECT, new PacketWriter().u32(999).toByteArray());
      check(
          asInt(role999, "Result") == 1
              && asInt(role999, "RoleType") == 3
              && dao.loadProgressionLevel(offChar, "selected_role_type", 0) == 3,
          "0x749E rejects roleType=999 and preserves existing roleType=3");
      Map<String, Object> role17 =
          dispatchAndDecode(
              db, off, P12CombatStageService.OP_REQUEST_ROLE_SELECT, new PacketWriter().u32(17).toByteArray());
      check(
          asInt(role17, "Result") == 1 && asInt(role17, "RoleType") == 3,
          "0x749E rejects roleType=17 above MAX_ROLE_TYPE=16");

      // 4. 0xACDF: 合法进入测试副本后关闭观战房并清空观众列表
      long roomNo = StageG12LifecycleBridge.resolveWatchableRoomNumber(off, offChar);
      StageLobbyStateStore.registerWatchableRoom(
          dao, roomNo, offChar, 0x4444, "TestHostSec", 2, 0, false);
      Map<String, Object> watchJoin =
          dispatchAndDecode(
              db, watcher, P12CombatStageService.OP_WATCH_STAGE, new PacketWriter().u32((int) roomNo).toByteArray());
      check(
          asLong(watchJoin, "RoomNumber") == roomNo
              && StageLobbyStateStore.spectatorsForRoom(roomNo).contains(watcherChar),
          "watcher joined room before 0xACDF");

      System.setProperty("jfzr.stage.allowTestCommands", "true");
      try {
        byte[] testStageBody =
            new PacketWriter().u32(101).bytes(RoleListBuilder.wstr("TestSector07")).u32(2).toByteArray();
        dispatchAndDecode(db, off, P12CombatStageService.OP_JOIN_TEST_STAGE, testStageBody);
      } finally {
        System.clearProperty("jfzr.stage.allowTestCommands");
      }
      dao.flush();
      check(
          "TestSector07".equals(dao.loadProgressionValue(offChar, "last_test_stage", "")),
          "0xACDF persisted last_test_stage");
      check(
          "CLOSED".equals(readWatchRoomState(db, roomNo))
              && StageLobbyStateStore.spectatorsForRoom(roomNo).isEmpty(),
          "0xACDF closed watchable room and cleared spectators");
    } finally {
      StageLobbyStateStore.forgetSession(offChar);
      StageLobbyStateStore.forgetSession(onChar);
      StageLobbyStateStore.forgetSession(watcherChar);
      onlineCh.finishAndReleaseAll();
    }
    System.out.println("PASS: verifyBoundarySanitizationAndTestStageWatchClose");
  }

  private record EntrySpec(String system, int opcode, byte[] validPayload, int rateLimit) {}

  private static void verifyAll19EntryUnifiedGuardMatrix(Database db, P12WaveStateDao dao)
      throws Exception {
    Instant t0 = Instant.parse("2026-12-30T11:00:00Z");
    StageLobbyStateStore.useClock(Clock.fixed(t0, ZoneOffset.UTC));

    List<EntrySpec> entries =
        List.of(
            // 8 StageLobbyStateStore entries
            new EntrySpec("StageSystem", P12CombatStageService.OP_WATCH_STAGE, new PacketWriter().u32(7777).toByteArray(), 6),
            new EntrySpec("StageSystem", P12CombatStageService.OP_ROLE_COMBAT_SELECT, new PacketWriter().bytes(RoleListBuilder.wstr("Ep01Stage01")).u32(2).toByteArray(), 16),
            new EntrySpec("StageSystem", P12CombatStageService.OP_TRANSFORM_MONSTER, new PacketWriter().bytes(RoleListBuilder.wstr("Mob_Goblin")).u8(1).toByteArray(), 12),
            new EntrySpec("StageSystem", P12CombatStageService.OP_REQUEST_RECHALLENGE, new byte[0], 4),
            new EntrySpec("StageSystem", P12CombatStageService.OP_ROLE_COMBAT_CANCEL, new byte[0], 16),
            new EntrySpec("StageSystem", P12CombatStageService.OP_SELECT_CHAOS_DIFFICULTY, new PacketWriter().u32(1).toByteArray(), 10),
            new EntrySpec("ActionSystem", P12CombatStageService.OP_ROLL_DICE, new PacketWriter().u32(5501).toByteArray(), 8),
            new EntrySpec("StatusSystem", P12CombatStageService.OP_CHANGE_VILLAGE_DPS, new PacketWriter().u64(12345L).toByteArray(), 10),
            // 11 StageVisitRequests entries
            new EntrySpec("StageSystem", P12CombatStageService.OP_AVAILABLE_START_STAGE, new byte[0], 10),
            new EntrySpec("StageSystem", P12CombatStageService.OP_ROLE_CHANGE_READY, new byte[] {0}, 16),
            new EntrySpec("StageSystem", P12CombatStageService.OP_STAGE_RESTART_READY, new PacketWriter().u32(1).toByteArray(), 10),
            new EntrySpec("StageSystem", P12CombatStageService.OP_REQUEST_ROLE_SELECT, new PacketWriter().u32(2).toByteArray(), 16),
            new EntrySpec("StageSystem", P12CombatStageService.OP_ADD_ACTION_COMMAND, RoleListBuilder.wstr("CMD_OK"), 10),
            new EntrySpec("StageSystem", P12CombatStageService.OP_JOIN_TEST_VILLAGE, RoleListBuilder.wstr("Ep01Village01"), 10),
            new EntrySpec("StageSystem", P12CombatStageService.OP_JOIN_TEST_STAGE, new PacketWriter().u32(1).bytes(RoleListBuilder.wstr("Sec01")).u32(1).toByteArray(), 10),
            new EntrySpec("StageSystem", P12CombatStageService.OP_RENEW_PRACTICE, new byte[0], 10),
            new EntrySpec("StageSystem", P12CombatStageService.OP_TELEPORT_GUIDE_POPUP, new byte[0], 3),
            new EntrySpec("StageSystem", P12CombatStageService.OP_INTRUSION_NPC_POP, new byte[0], 60),
            new EntrySpec("StageSystem", P12CombatStageService.OP_RENEW_NPC_SUMMON, new byte[0], 3));
    check(entries.size() == 19, "matrix covers all 19/19 client entries");

    // 准备一个可观战房间供 0xB88A 测试
    EmbeddedChannel hostCh = new EmbeddedChannel();
    Session host = makeOnlineSession(hostCh, 9300, 9300L, 93000, "MatrixHost");
    host.currentStage("Ep05Stage01");
    StageLobbyStateStore.observeSession(host);
    StageLobbyStateStore.registerWatchableRoom(dao, 7777L, 9300, 0x1111, "HostSec", 2, 0, false);

    System.setProperty("jfzr.stage.allowTestCommands", "true");
    try {
      int idx = 0;
      for (EntrySpec spec : entries) {
        idx++;
        int charId = 9300 + idx;
        EmbeddedChannel ch = new EmbeddedChannel();
        try {
          Session s = makeOnlineSession(ch, charId, charId, charId * 10, "MatrixUser" + idx);
          s.currentStage("Ep01Village01");
          StageLobbyStateStore.observeSession(s);
          StageLobbyStateStore.openDiceRound(charId, 5501, 60_000L);

          byte[] wrapped = wrapNativeEnvelope(spec.opcode(), spec.validPayload(), 1);
          byte[] corrupted = wrapped.clone();
          corrupted[corrupted.length - 1] ^= (byte) 0xFF;

          // (a) 未绑定账号 -> 拒绝且零落盘
          s.account("");
          Map<String, Object> unboundOut = new LinkedHashMap<>();
          invokeEntry(dao, charId, s, spec.system(), spec.opcode(), wrapped, unboundOut);
          assertRejected(spec.opcode(), unboundOut, "unbound account op=0x" + Integer.toHexString(spec.opcode()));

          // (b) 篡改 characterId != session.characterId() -> 拒绝且零落盘
          s.account("MatrixUser" + idx);
          Map<String, Object> mismatchOut = new LinkedHashMap<>();
          invokeEntry(dao, charId + 50000, s, spec.system(), spec.opcode(), wrapped, mismatchOut);
          assertRejected(spec.opcode(), mismatchOut, "charId mismatch op=0x" + Integer.toHexString(spec.opcode()));

          // (c) 缺失信封与损坏校验尾 -> 拒绝且零落盘
          Map<String, Object> bareOut = new LinkedHashMap<>();
          invokeEntry(dao, charId, s, spec.system(), spec.opcode(), spec.validPayload(), bareOut);
          assertRejected(spec.opcode(), bareOut, "bare payload op=0x" + Integer.toHexString(spec.opcode()));

          Map<String, Object> badCrcOut = new LinkedHashMap<>();
          invokeEntry(dao, charId, s, spec.system(), spec.opcode(), corrupted, badCrcOut);
          assertRejected(spec.opcode(), badCrcOut, "corrupted envelope op=0x" + Integer.toHexString(spec.opcode()));

          dao.flush();
          check(
              countProgressionRows(db, charId) == 0 && countDiceRows(db, charId) == 0,
              "zero DB writes after guard rejections for op=0x" + Integer.toHexString(spec.opcode()));

          // (d) 超频突发包 -> 超过 rateLimit 后必然被守卫拒绝
          for (int k = 0; k < spec.rateLimit(); k++) {
            Map<String, Object> sink = new LinkedHashMap<>();
            invokeEntry(dao, charId, s, spec.system(), spec.opcode(), wrapped, sink);
          }
          int beforeRows = countProgressionRows(db, charId) + countDiceRows(db, charId);
          Map<String, Object> throttledOut = new LinkedHashMap<>();
          invokeEntry(dao, charId, s, spec.system(), spec.opcode(), wrapped, throttledOut);
          assertRejected(spec.opcode(), throttledOut, "rate-limited op=0x" + Integer.toHexString(spec.opcode()));
          dao.flush();
          int afterRows = countProgressionRows(db, charId) + countDiceRows(db, charId);
          check(
              afterRows == beforeRows,
              "rate-limited request writes 0 new DB rows for op=0x" + Integer.toHexString(spec.opcode()));
        } finally {
          StageLobbyStateStore.forgetSession(charId);
          ch.finishAndReleaseAll();
        }
      }
    } finally {
      System.clearProperty("jfzr.stage.allowTestCommands");
      StageLobbyStateStore.closeWatchableRoom(dao, 7777L);
      StageLobbyStateStore.forgetSession(9300);
      StageLobbyStateStore.resetClock();
      hostCh.finishAndReleaseAll();
    }
    System.out.println("PASS: verifyAll19EntryUnifiedGuardMatrix");
  }

  private static void invokeEntry(
      P12WaveStateDao dao,
      int characterId,
      Session session,
      String system,
      int opcode,
      byte[] body,
      Map<String, Object> overrides) {
    if (opcode == P12CombatStageService.OP_ROLL_DICE) {
      StageLobbyStateStore.handleRollDice(dao, characterId, session, new Packet(opcode, body), overrides);
      return;
    }
    P12CombatStageService.handleWave1(
        dao, characterId, session, system, new Packet(opcode, body), overrides);
  }

  private static void assertRejected(int opcode, Map<String, Object> overrides, String label) {
    if (opcode == P12CombatStageService.OP_WATCH_STAGE) {
      check(
          asLong(overrides, "RoomNumber") == 0L
              && Boolean.TRUE.equals(overrides.get("zenith.suppressUnresolvedReply")),
          label);
      return;
    }
    if (opcode == P12CombatStageService.OP_TRANSFORM_MONSTER) {
      check(Boolean.FALSE.equals(overrides.get("IsValiationPass")), label);
      return;
    }
    if (opcode == P12CombatStageService.OP_ADD_ACTION_COMMAND) {
      check(
          "".equals(overrides.get("CommandId"))
              && Boolean.TRUE.equals(overrides.get("zenith.suppressUnresolvedReply")),
          label);
      return;
    }
    if (opcode == P12CombatStageService.OP_RENEW_NPC_SUMMON
        || opcode == P12CombatStageService.OP_RENEW_PRACTICE) {
      check(Boolean.TRUE.equals(overrides.get("zenith.suppressUnresolvedReply")), label);
      return;
    }
    if (opcode == P12CombatStageService.OP_CHANGE_VILLAGE_DPS) {
      check(asLong(overrides, "Value") == 0L, label);
      return;
    }
    if (opcode == P12CombatStageService.OP_SELECT_CHAOS_DIFFICULTY
        || opcode == P12CombatStageService.OP_JOIN_TEST_VILLAGE
        || opcode == P12CombatStageService.OP_JOIN_TEST_STAGE) {
      check(overrides.isEmpty(), label);
      return;
    }
    check(asInt(overrides, "Result") == 1, label);
  }

  private static void verifyConcurrentWatchRoomAndLobbyAtomicity(Database db, P12WaveStateDao dao)
      throws Exception {
    ExecutorService pool = Executors.newFixedThreadPool(12);
    try {
      // 1. 40 名观众并发加入同一观战房 -> 最多 32 人成功，关房后零悬挂
      long capRoom = 95001L;
      StageLobbyStateStore.registerWatchableRoom(dao, capRoom, 9500, 0x9500, "CapSec", 3, 0, false);
      CountDownLatch capStart = new CountDownLatch(1);
      AtomicInteger joinedCount = new AtomicInteger(0);
      List<Future<?>> capFutures = new ArrayList<>();
      for (int i = 0; i < 40; i++) {
        final int specChar = 9501 + i;
        capFutures.add(
            pool.submit(
                () -> {
                  Session sp = makeOfflineSession(specChar, specChar, specChar * 10, "CapSpec" + specChar);
                  await(capStart);
                  Map<String, Object> rep =
                      dispatchAndDecode(
                          db,
                          sp,
                          P12CombatStageService.OP_WATCH_STAGE,
                          new PacketWriter().u32((int) capRoom).toByteArray());
                  if (asLong(rep, "RoomNumber") == capRoom) {
                    joinedCount.incrementAndGet();
                  }
                }));
      }
      capStart.countDown();
      for (Future<?> f : capFutures) {
        f.get();
      }
      check(
          joinedCount.get() == StageLobbyStateStore.MAX_SPECTATORS_PER_ROOM
              && StageLobbyStateStore.spectatorsForRoom(capRoom).size()
                  == StageLobbyStateStore.MAX_SPECTATORS_PER_ROOM,
          "40 concurrent spectators capped strictly at 32 (got " + joinedCount.get() + ")");
      StageLobbyStateStore.closeWatchableRoom(dao, capRoom);
      check(
          StageLobbyStateStore.spectatorsForRoom(capRoom).isEmpty(),
          "closing room clears all 32 spectators");
      for (int i = 0; i < 40; i++) {
        StageLobbyStateStore.forgetSession(9501 + i);
      }

      // 2. 100 轮并发 handleWatchStage vs closeWatchableRoom / purgeExpiredWatchableRooms
      Instant base = Instant.parse("2026-12-30T12:00:00Z");
      for (int round = 0; round < 100; round++) {
        long roomId = 96000L + round;
        int hostId = 96000 + round;
        int specA = 97000 + round * 2;
        int specB = 97001 + round * 2;
        StageLobbyStateStore.useClock(Clock.fixed(base.plusSeconds(round * 10L), ZoneOffset.UTC));
        StageLobbyStateStore.registerWatchableRoom(dao, roomId, hostId, 0x9600, "RaceSec", 2, 0, false);

        CountDownLatch start = new CountDownLatch(1);
        final long purgeAtMs =
            base.plusSeconds(round * 10L).toEpochMilli()
                + StageLobbyStateStore.WATCHABLE_ROOM_TTL_MS
                + 1000L;
        List<Future<?>> fs =
            List.of(
                pool.submit(
                    () -> {
                      Session s = makeOfflineSession(specA, specA, specA * 10, "RaceA" + specA);
                      await(start);
                      dispatchAndDecode(
                          db,
                          s,
                          P12CombatStageService.OP_WATCH_STAGE,
                          new PacketWriter().u32((int) roomId).toByteArray());
                    }),
                pool.submit(
                    () -> {
                      Session s = makeOfflineSession(specB, specB, specB * 10, "RaceB" + specB);
                      await(start);
                      dispatchAndDecode(
                          db,
                          s,
                          P12CombatStageService.OP_WATCH_STAGE,
                          new PacketWriter().u32((int) roomId).toByteArray());
                    }),
                pool.submit(
                    () -> {
                      await(start);
                      StageLobbyStateStore.closeWatchableRoom(dao, roomId);
                    }),
                pool.submit(
                    () -> {
                      await(start);
                      StageLobbyStateStore.purgeExpiredWatchableRooms(dao, purgeAtMs);
                    }));
        start.countDown();
        for (Future<?> f : fs) {
          f.get();
        }
        StageLobbyStateStore.closeWatchableRoom(dao, roomId);
        check(
            StageLobbyStateStore.spectatorsForRoom(roomId).isEmpty()
                && "CLOSED".equals(readWatchRoomState(db, roomId)),
            "zero dangling spectators after concurrent watch/close/purge round " + round);
        StageLobbyStateStore.forgetSession(specA);
        StageLobbyStateStore.forgetSession(specB);
        StageLobbyStateStore.forgetSession(hostId);
      }

      // 3. 多线程并发大厅准备/取消/难度/DPS 状态一致性
      int lobbyChar = 98001;
      Session racer = makeOfflineSession(lobbyChar, lobbyChar, lobbyChar * 10, "LobbyAtomicHero");
      racer.currentStage("Ep01Village01");
      dao.upsertProgressionState(lobbyChar, "chaos_tower_max_difficulty", "8", 8);
      dao.upsertProgressionState(lobbyChar, "village_dps_peak", "50000", 50000);
      byte[] selA = new PacketWriter().bytes(RoleListBuilder.wstr("Ep04Stage01")).u32(2).toByteArray();
      byte[] selB = new PacketWriter().bytes(RoleListBuilder.wstr("Ep04Stage02")).u32(3).toByteArray();
      for (int r = 0; r < 30; r++) {
        StageLobbyStateStore.useClock(Clock.fixed(base.plusSeconds(2000L + r * 20L), ZoneOffset.UTC));
        dispatchAndDecode(db, racer, P12CombatStageService.OP_ROLE_CHANGE_READY, new byte[] {0});
        dispatchAndDecode(db, racer, P12CombatStageService.OP_ROLE_COMBAT_SELECT, selA);
        int targetChaos = 1 + (r % 8);
        CountDownLatch start = new CountDownLatch(1);
        List<Future<?>> fs =
            List.of(
                pool.submit(() -> { await(start); P12WaveRouter.dispatch(db, racer, new Packet(P12CombatStageService.OP_ROLE_CHANGE_READY, new byte[] {1}), p -> {}); }),
                pool.submit(() -> { await(start); P12WaveRouter.dispatch(db, racer, new Packet(P12CombatStageService.OP_ROLE_COMBAT_CANCEL, new byte[0]), p -> {}); }),
                pool.submit(() -> { await(start); P12WaveRouter.dispatch(db, racer, new Packet(P12CombatStageService.OP_ROLE_COMBAT_SELECT, selB), p -> {}); }),
                pool.submit(() -> { await(start); P12WaveRouter.dispatch(db, racer, new Packet(P12CombatStageService.OP_SELECT_CHAOS_DIFFICULTY, new PacketWriter().u32(targetChaos).toByteArray()), p -> {}); }),
                pool.submit(() -> { await(start); P12WaveRouter.dispatch(db, racer, new Packet(P12CombatStageService.OP_CHANGE_VILLAGE_DPS, new PacketWriter().u64(999999L).toByteArray()), p -> {}); }));
        start.countDown();
        for (Future<?> f : fs) {
          f.get();
        }
        dao.flush();
        int ready = dao.loadProgressionLevel(lobbyChar, "role_change_ready", 0);
        String stage = dao.loadProgressionValue(lobbyChar, "role_combat_stage", "");
        check(
            !(ready != 0 && (stage == null || stage.isBlank())),
            "lobby invariant holds round=" + r);
        String prefChaos = dao.getPreference(lobbyChar, "chaos_tower_difficulty", "");
        String progChaos = dao.loadProgressionValue(lobbyChar, "chaos_tower_difficulty", "");
        check(
            prefChaos.equals(progChaos),
            "chaos_tower_difficulty consistent across preference and progression round=" + r);
        long peak = Long.parseLong(dao.loadProgressionValue(lobbyChar, "village_dps_peak", "0"));
        check(peak >= 50000L, "village_dps_peak monotonic non-decreasing round=" + r);
      }
      StageLobbyStateStore.forgetSession(lobbyChar);
    } finally {
      StageLobbyStateStore.resetClock();
      pool.shutdownNow();
    }

    // 4. 断线清理后 L100_StageLobbyLeakGuard 与新增静态缓存残余严格为 0
    check(
        L100_StageLobbyLeakGuard.snapshotResidualCount() == 0,
        "L100_StageLobbyLeakGuard residual count is strictly 0");
    check(
        staticMapSize("RATE_LIMIT_WINDOWS") == 0
            && staticMapSize("ACTIVE_DICE_ROUNDS") == 0
            && staticMapSize("OFFLINE_DICE_QUOTA") == 0,
        "new static caches strictly empty after forgetSession");
    System.out.println("PASS: verifyConcurrentWatchRoomAndLobbyAtomicity");
  }

  private static int staticMapSize(String fieldName) throws Exception {
    Field f = StageLobbyStateStore.class.getDeclaredField(fieldName);
    f.setAccessible(true);
    return ((Map<?, ?>) f.get(null)).size();
  }

  private static void await(CountDownLatch latch) {
    try {
      latch.await();
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
    }
  }

  public static void main(String[] args) throws Exception {
    Path dir = Files.createTempDirectory("jfzr-stage-lobby-security-");
    Path dbPath = dir.resolve("sec.db");
    Database db = new Database(dbPath.toString());
    try {
      P12WaveStateDao dao = new P12WaveStateDao(db, P12WaveRouter.batchEngineFor(db));
      verifyDiceAntiDosAndRoundStateMachine(db, dao);
      verifyBoundarySanitizationAndTestStageWatchClose(db, dao);
      verifyAll19EntryUnifiedGuardMatrix(db, dao);
      verifyConcurrentWatchRoomAndLobbyAtomicity(db, dao);
      System.out.println(
          "{\"stageLobbyVisitDiceSecurityAssertions\":" + assertions + ",\"status\":\"PASS\"}");
    } finally {
      P12WaveRouter.shutdownBatchEngine(db);
      db.close();
      Files.deleteIfExists(dbPath);
      Files.deleteIfExists(Path.of(dbPath + "-wal"));
      Files.deleteIfExists(Path.of(dbPath + "-shm"));
      Files.deleteIfExists(dir);
    }
  }
}
