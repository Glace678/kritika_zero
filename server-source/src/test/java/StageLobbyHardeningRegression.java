// 【模块职责】验证 StageLobbyStateStore 与 StageVisitRequests 大厅状态机与 0x4214 掷骰防洪加固契约。
// 【上游入口与下游输出】在独立临时 SQLite 库中通过 P12WaveRouter 派发真实报文并校验落库与解包字段。
// 【线程模型与不变量】单 JVM 隔离临时库，测试结束恢复时钟与会话跟踪并清理临时文件。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更掷骰防洪、选关目录校验、取消原子清理或就绪/角色选择校验后运行本回归。

import io.netty.channel.embedded.EmbeddedChannel;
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
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.feature.P12CombatStageService;
import org.jfzr.feature.P12WaveRouter;
import org.jfzr.feature.StageLobbyStateStore;
import org.jfzr.protocol.FrameCodec;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.RoleListBuilder;
import org.jfzr.session.Session;

public final class StageLobbyHardeningRegression {
  private static int assertions;

  private StageLobbyHardeningRegression() {}

  private static void check(boolean condition, String label) {
    assertions++;
    if (!condition) {
      throw new AssertionError("StageLobbyHardeningRegression failed: " + label);
    }
  }

  private static int asInt(Map<String, Object> fields, String key) {
    Object val = fields.get(key);
    return val instanceof Number n ? n.intValue() : 0;
  }

  private static byte[] wrapNativeEnvelope(int opcode, byte[] payload, int sequence) {
    byte[] body = Arrays.copyOf(payload, payload.length + 3);
    body[payload.length] = (byte) sequence;
    byte[] frame = FrameCodec.packetBuffer(FrameCodec.HASH_NETSTREAM, opcode, body);
    int checksum = 0;
    for (int offset = 0; offset < frame.length - 2; offset++) {
      checksum ^= Byte.toUnsignedInt(frame[offset]) << 8;
      for (int bit = 0; bit < Byte.SIZE; bit++) {
        int poly = (checksum & 0x8000) == 0 ? 0 : 0x8005;
        checksum = ((checksum << 1) ^ poly) & 0xFFFF;
      }
    }
    body[payload.length + 1] = (byte) (checksum >>> 8);
    body[payload.length + 2] = (byte) checksum;
    return body;
  }

  private static Session makeSession(
      int charId, long accountId, int serial, String account, EmbeddedChannel channel) {
    Session session = new Session("lobby-hardening-" + charId, channel, null);
    session.characterId(charId);
    session.accountId(accountId);
    session.playerSerial(serial);
    session.account(account);
    return session;
  }

  private static Map<String, Object> dispatchAndDecode(
      Database db, Session session, int opcode, byte[] body) {
    List<Packet> sink = new ArrayList<>();
    boolean handled = P12WaveRouter.dispatch(db, session, new Packet(opcode, body), sink::add);
    check(handled, "dispatched op=0x" + Integer.toHexString(opcode));
    check(sink.size() == 1, "single reply for op=0x" + Integer.toHexString(opcode));
    P12BinaryWireCodec.RouteSchema schema = P12BinaryWireCodec.route(opcode);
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

  private static void verifyDiceRollHardening(Database db, P12WaveStateDao dao) throws Exception {
    Instant base = Instant.parse("2027-01-01T12:00:00Z");
    StageLobbyStateStore.useClock(Clock.fixed(base, ZoneOffset.UTC));
    try {
      Session hero = makeSession(9101, 9101L, 91010, "DiceTownHero", null);
      // 1. Untracked / empty stage rejected without writing DB
      Map<String, Object> noStage = dispatchAndDecode(
          db, hero, P12CombatStageService.OP_ROLL_DICE, new PacketWriter().u32(1).toByteArray());
      check(asInt(noStage, "Result") == 1 && asInt(noStage, "RandomNumber") == 0,
          "untracked session dice roll rejected");

      // 2. Town stage rejected without writing DB
      hero.currentStage("Ep01Village01");
      StageLobbyStateStore.observeSession(hero);
      Map<String, Object> townRoll = dispatchAndDecode(
          db, hero, P12CombatStageService.OP_ROLL_DICE, new PacketWriter().u32(1).toByteArray());
      check(asInt(townRoll, "Result") == 1 && asInt(townRoll, "RandomNumber") == 0,
          "town dice roll rejected");
      check(countDiceRows(db, 9101) == 0, "town dice roll does not write g12_dice_roll_log");

      // 3. In combat dungeon: roundId <= 0 and roundId > MAX_DICE_ROUND_ID rejected without DB write
      hero.currentStage("Ep03Stage02");
      hero.dungeonRunId("run-dice-1");
      Map<String, Object> overMax = dispatchAndDecode(
          db,
          hero,
          P12CombatStageService.OP_ROLL_DICE,
          new PacketWriter().u32(StageLobbyStateStore.MAX_DICE_ROUND_ID + 1).toByteArray());
      check(asInt(overMax, "Result") == 1 && asInt(overMax, "RandomNumber") == 0,
          "roundId above MAX_DICE_ROUND_ID rejected");
      check(countDiceRows(db, 9101) == 0, "out-of-range roundId does not write DB");

      // 4. Rate limit window throttles high-frequency flood
      int accepted = 0;
      for (int r = 1; r <= 10; r++) {
        Map<String, Object> rep = dispatchAndDecode(
            db, hero, P12CombatStageService.OP_ROLL_DICE, new PacketWriter().u32(r).toByteArray());
        if (asInt(rep, "Result") == 0) {
          accepted++;
          int val = asInt(rep, "RandomNumber");
          check(val >= 1 && val <= 100, "accepted dice roll in [1,100]");
        }
      }
      check(accepted == StageLobbyStateStore.MAX_DICE_ROLLS_PER_WINDOW,
          "window rate limit caps burst at MAX_DICE_ROLLS_PER_WINDOW");
      check(countDiceRows(db, 9101) == StageLobbyStateStore.MAX_DICE_ROLLS_PER_WINDOW,
          "throttled rolls do not write g12_dice_roll_log");

      // 5. Advance clock across windows until per-run cap is hit
      int totalAccepted = accepted;
      int nextRound = 100;
      for (int w = 1; w <= 5; w++) {
        StageLobbyStateStore.useClock(
            Clock.fixed(base.plusMillis(w * (StageLobbyStateStore.DICE_ROLL_WINDOW_MS + 500L)), ZoneOffset.UTC));
        for (int i = 0; i < StageLobbyStateStore.MAX_DICE_ROLLS_PER_WINDOW; i++) {
          Map<String, Object> rep = dispatchAndDecode(
              db, hero, P12CombatStageService.OP_ROLL_DICE, new PacketWriter().u32(nextRound++).toByteArray());
          if (asInt(rep, "Result") == 0) {
            totalAccepted++;
          }
        }
      }
      check(totalAccepted == StageLobbyStateStore.MAX_DICE_ROLLS_PER_RUN,
          "per-run cap limits total accepted rolls to MAX_DICE_ROLLS_PER_RUN");
      check(countDiceRows(db, 9101) == StageLobbyStateStore.MAX_DICE_ROLLS_PER_RUN,
          "g12_dice_roll_log bounded by MAX_DICE_ROLLS_PER_RUN");

      // 6. Online session rejects bare (unwrapped) dice packet, accepts enveloped packet in new run
      EmbeddedChannel ch = new EmbeddedChannel();
      try {
        Session online = makeSession(9102, 9102L, 91020, "OnlineDice", ch);
        online.currentStage("Ep03Stage02");
        online.dungeonRunId("run-online-1");
        StageLobbyStateStore.observeSession(online);
        Map<String, Object> bare = dispatchAndDecode(
            db, online, P12CombatStageService.OP_ROLL_DICE, new PacketWriter().u32(1).toByteArray());
        check(asInt(bare, "Result") == 1 && countDiceRows(db, 9102) == 0,
            "online bare 0x4214 rejected without DB write");
        byte[] env = wrapNativeEnvelope(
            P12CombatStageService.OP_ROLL_DICE, new PacketWriter().u32(1).toByteArray(), 1);
        Map<String, Object> okOnline =
            dispatchAndDecode(db, online, P12CombatStageService.OP_ROLL_DICE, env);
        check(asInt(okOnline, "Result") == 0 && countDiceRows(db, 9102) == 1,
            "online enveloped 0x4214 in dungeon accepted");
      } finally {
        StageLobbyStateStore.forgetSession(9102);
        ch.finishAndReleaseAll();
      }
    } finally {
      StageLobbyStateStore.forgetSession(9101);
      StageLobbyStateStore.resetClock();
    }
  }

  private static void verifyCombatSelectCancelReadyAndRoleHardening(Database db, P12WaveStateDao dao)
      throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute("CREATE TABLE IF NOT EXISTS StageInfo (Id TEXT PRIMARY KEY, StageType TEXT)");
      st.execute(
          "INSERT OR REPLACE INTO StageInfo(Id, StageType) VALUES "
              + "('Ep03Stage02', 'STAGE'), ('Ep01Village01', 'VILLAGE')");
    }

    Session hero = makeSession(9201, 9201L, 92010, "LobbyGuardHero", null);

    // 1. Forged stageId & VILLAGE stageId rejected against StageInfo catalog
    byte[] forgedBody = new PacketWriter().bytes(RoleListBuilder.wstr("FakeStage_999")).u32(2).toByteArray();
    Map<String, Object> forged =
        dispatchAndDecode(db, hero, P12CombatStageService.OP_ROLE_COMBAT_SELECT, forgedBody);
    check(asInt(forged, "Result") == 1 && "".equals(dao.loadProgressionValue(9201, "role_combat_stage", "")),
        "forged stageId rejected against StageInfo");

    byte[] villageBody = new PacketWriter().bytes(RoleListBuilder.wstr("Ep01Village01")).u32(2).toByteArray();
    Map<String, Object> village =
        dispatchAndDecode(db, hero, P12CombatStageService.OP_ROLE_COMBAT_SELECT, villageBody);
    check(asInt(village, "Result") == 1 && "".equals(dao.loadProgressionValue(9201, "role_combat_stage", "")),
        "VILLAGE stageId rejected for combat select");

    // 2. Truncated difficulty packet rejected (no silent default to 1)
    byte[] truncatedNoDiff = RoleListBuilder.wstr("Ep03Stage02");
    Map<String, Object> trunc1 =
        dispatchAndDecode(db, hero, P12CombatStageService.OP_ROLE_COMBAT_SELECT, truncatedNoDiff);
    check(asInt(trunc1, "Result") == 1 && "".equals(dao.loadProgressionValue(9201, "role_combat_stage", "")),
        "truncated 0x4D2F without difficulty rejected");

    byte[] truncatedPartialDiff = new PacketWriter().bytes(RoleListBuilder.wstr("Ep03Stage02")).u16(1).toByteArray();
    Map<String, Object> trunc2 =
        dispatchAndDecode(db, hero, P12CombatStageService.OP_ROLE_COMBAT_SELECT, truncatedPartialDiff);
    check(asInt(trunc2, "Result") == 1 && "".equals(dao.loadProgressionValue(9201, "role_combat_stage", "")),
        "truncated 0x4D2F with 2-byte difficulty rejected");

    // 3. 0x749E rejected when no stage selected
    Map<String, Object> roleNoStage = dispatchAndDecode(
        db, hero, P12CombatStageService.OP_REQUEST_ROLE_SELECT, new PacketWriter().u32(2).toByteArray());
    check(asInt(roleNoStage, "Result") == 1 && dao.loadProgressionLevel(9201, "selected_role_type", 0) == 0,
        "0x749E rejected when no combat stage selected");

    // 4. Select valid stage from StageInfo
    byte[] validSelect = new PacketWriter().bytes(RoleListBuilder.wstr("Ep03Stage02")).u32(3).toByteArray();
    Map<String, Object> okSel =
        dispatchAndDecode(db, hero, P12CombatStageService.OP_ROLE_COMBAT_SELECT, validSelect);
    check(asInt(okSel, "Result") == 0 && "Ep03Stage02".equals(okSel.get("StageId"))
        && asInt(okSel, "DifficultyType") == 3,
        "valid StageInfo combat stage accepted");

    // 5. 0x749E rejects out-of-range roleType (0, -1, 7, 999) and accepts [1..6]
    for (int badRole : new int[] {0, -1, 7, 999}) {
      Map<String, Object> bad = dispatchAndDecode(
          db, hero, P12CombatStageService.OP_REQUEST_ROLE_SELECT, new PacketWriter().u32(badRole).toByteArray());
      check(asInt(bad, "Result") == 1 && dao.loadProgressionLevel(9201, "selected_role_type", 0) == 0,
          "0x749E rejects out-of-range roleType=" + badRole);
    }
    Map<String, Object> okRole6 = dispatchAndDecode(
        db, hero, P12CombatStageService.OP_REQUEST_ROLE_SELECT, new PacketWriter().u32(6).toByteArray());
    check(asInt(okRole6, "Result") == 0 && asInt(okRole6, "RoleType") == 6
        && dao.loadProgressionLevel(9201, "selected_role_type", 0) == 6,
        "0x749E accepts max valid roleType=6");

    // 6. 0x1B9D empty body rejected (Result=1, IsReady=false), never treated as ready=true
    Map<String, Object> emptyReady =
        dispatchAndDecode(db, hero, P12CombatStageService.OP_ROLE_CHANGE_READY, new byte[0]);
    check(asInt(emptyReady, "Result") == 1 && Boolean.FALSE.equals(emptyReady.get("IsReady"))
        && dao.loadProgressionLevel(9201, "role_change_ready", 0) == 0,
        "empty 0x1B9D rejected with Result=1 IsReady=false");

    // 7. Set ready=true, then 0x6516 atomically clears stage, ready, AND selected_role_type
    Map<String, Object> setReady =
        dispatchAndDecode(db, hero, P12CombatStageService.OP_ROLE_CHANGE_READY, new byte[] {1});
    check(asInt(setReady, "Result") == 0 && Boolean.TRUE.equals(setReady.get("IsReady")),
        "valid 0x1B9D(1) accepted");
    Map<String, Object> cancel =
        dispatchAndDecode(db, hero, P12CombatStageService.OP_ROLE_COMBAT_CANCEL, new byte[0]);
    check(asInt(cancel, "Result") == 0
        && "".equals(dao.loadProgressionValue(9201, "role_combat_stage", "X"))
        && dao.loadProgressionLevel(9201, "role_change_ready", 1) == 0
        && dao.loadProgressionLevel(9201, "selected_role_type", 6) == 0,
        "0x6516 atomically clears role_combat_stage, role_change_ready, and selected_role_type");

    // 8. Online 3-byte native envelope tail (empty business body) on 0x1B9D rejected
    EmbeddedChannel onlineCh = new EmbeddedChannel();
    try {
      Session online = makeSession(9202, 9202L, 92020, "OnlineLobbyHero", onlineCh);
      byte[] envSelect = wrapNativeEnvelope(P12CombatStageService.OP_ROLE_COMBAT_SELECT, validSelect, 1);
      check(asInt(dispatchAndDecode(db, online, P12CombatStageService.OP_ROLE_COMBAT_SELECT, envSelect), "Result") == 0,
          "online enveloped 0x4D2F accepted");
      byte[] envEmptyReady = wrapNativeEnvelope(P12CombatStageService.OP_ROLE_CHANGE_READY, new byte[0], 2);
      check(envEmptyReady.length == 3, "online empty 0x1B9D is 3-byte envelope tail");
      Map<String, Object> onlineEmptyReady =
          dispatchAndDecode(db, online, P12CombatStageService.OP_ROLE_CHANGE_READY, envEmptyReady);
      check(asInt(onlineEmptyReady, "Result") == 1 && Boolean.FALSE.equals(onlineEmptyReady.get("IsReady"))
          && dao.loadProgressionLevel(9202, "role_change_ready", 0) == 0,
          "online 3-byte tail 0x1B9D rejected instead of ready=true");

      byte[] envReadyTrue = wrapNativeEnvelope(P12CombatStageService.OP_ROLE_CHANGE_READY, new byte[] {1}, 3);
      Map<String, Object> onlineReadyOk =
          dispatchAndDecode(db, online, P12CombatStageService.OP_ROLE_CHANGE_READY, envReadyTrue);
      check(asInt(onlineReadyOk, "Result") == 0 && Boolean.TRUE.equals(onlineReadyOk.get("IsReady"))
          && dao.loadProgressionLevel(9202, "role_change_ready", 0) == 1,
          "online enveloped 0x1B9D(1) accepted");
    } finally {
      StageLobbyStateStore.forgetSession(9202);
      onlineCh.finishAndReleaseAll();
    }
    StageLobbyStateStore.forgetSession(9201);
  }

  public static void main(String[] args) throws Exception {
    Path dir = Files.createTempDirectory("jfzr-stage-lobby-hardening-");
    Path dbPath = dir.resolve("lobby-hardening.db");
    Database db = new Database(dbPath.toString());
    try {
      P12WaveStateDao dao = new P12WaveStateDao(db);
      verifyDiceRollHardening(db, dao);
      verifyCombatSelectCancelReadyAndRoleHardening(db, dao);
      System.out.println("{\"stageLobbyHardeningAssertions\":" + assertions + ",\"status\":\"PASS\"}");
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
