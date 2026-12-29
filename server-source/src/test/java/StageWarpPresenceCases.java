// 【模块职责】隔离 SQLite 中的正常传送门进出、故障重试与生命周期回归。
// 【上游入口与下游输出】既有 Phase B 游戏入口用真实 GameHandler 和 EmbeddedChannel 调用。
// 【线程模型与不变量】不启动监听，不连接玩家，不改变原版目录。
// 【安全修改指南】保持测试夹具与生产角色、静态目录分离。
import io.netty.buffer.ByteBuf;
import io.netty.channel.embedded.EmbeddedChannel;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import org.jfzr.data.Database;
import org.jfzr.handler.GameHandler;
import org.jfzr.handler.StageSectorRouter;
import org.jfzr.protocol.PacketReader;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.RoleListBuilder;
import org.jfzr.session.Session;

final class StageWarpPresenceCases {
  private static final String GATE_STEP =
      "SELECT step_in FROM character_location_effect_state WHERE gate_id='WarpGate01'";
  private static final String CHAR_ROWS =
      "SELECT COUNT(*) FROM character_location_effect_state WHERE character_id=1";

  private record DecodedFrame(int opcode, byte[] body) {}

  private StageWarpPresenceCases() {}

  private static List<DecodedFrame> drainFrames(EmbeddedChannel channel) {
    channel.runPendingTasks();
    List<DecodedFrame> frames = new ArrayList<>();
    for (Object msg = channel.readOutbound(); msg != null; msg = channel.readOutbound()) {
      if (!(msg instanceof ByteBuf buf)) {
        continue;
      }
      try {
        byte[] bytes = new byte[buf.readableBytes()];
        buf.readBytes(bytes);
        for (int offset = 0; offset + 6 <= bytes.length; ) {
          int length = (bytes[offset] & 255) | ((bytes[offset + 1] & 255) << 8);
          if (length < 6 || length > bytes.length - offset) {
            break;
          }
          int opcode = (bytes[offset + 4] & 255) | ((bytes[offset + 5] & 255) << 8);
          byte[] body = new byte[length - 6];
          System.arraycopy(bytes, offset + 6, body, 0, body.length);
          frames.add(new DecodedFrame(opcode, body));
          offset += length;
        }
      } finally {
        buf.release();
      }
    }
    return frames;
  }

  private static String readWstr(PacketReader reader) {
    int chars = reader.u16();
    byte[] raw = reader.bytes(chars * 2);
    return new String(raw, StandardCharsets.UTF_16LE).replace("\u0000", "");
  }

  private static boolean visitGate(GameHandler handler, Session player, EmbeddedChannel channel,
      String gate, boolean entering) throws Exception {
    byte[] movement = new PacketWriter().bytes(RoleListBuilder.wstr("HeroB2"))
        .u8(entering ? 1 : 0).bytes(RoleListBuilder.wstr(gate)).toByteArray();
    PhaseBStageReplayRegression.dispatch(handler, player, 0x75AA, movement);
    return PhaseBStageReplayRegression.drainOpcodes(channel).contains(25479);
  }

  private static boolean atGate(String gate) {
    var active = StageSectorRouter.activeWarpGateState(1L, "Ep01Village01", "Sector01");
    return active != null && active.gateId().equals(gate);
  }

  static void gateExitOrder(GameHandler handler, Session player, EmbeddedChannel channel)
      throws Exception {
    PhaseBStageReplayRegression.check(visitGate(handler, player, channel,
        "WarpGate01", true), "entered first gate");
    PhaseBStageReplayRegression.check(visitGate(handler, player, channel,
        "WarpGate02", true), "entered second gate");
    PhaseBStageReplayRegression.check(visitGate(handler, player, channel,
        "WarpGate01", false), "left first gate");
    PhaseBStageReplayRegression.check(atGate("WarpGate02"),
        "leaving the old gate must not erase the current gate");
    PhaseBStageReplayRegression.check(visitGate(handler, player, channel,
        "WarpGate02", false), "left second gate");
    PhaseBStageReplayRegression.check(!atGate("WarpGate02"),
        "no active second gate after its own exit");
    PhaseBStageReplayRegression.check(visitGate(handler, player, channel,
        "WarpGate02", true), "re-enter before disconnect");
    handler.onDisconnect(player);
    PhaseBStageReplayRegression.check(!atGate("WarpGate02"),
        "normal disconnect releases this character's gate");
  }

  static void gatePersistenceRetry(GameHandler handler, Session player, EmbeddedChannel channel,
      Database db) throws Exception {
    PhaseBStageReplayRegression.check(visitGate(handler, player, channel,
        "WarpGate02", true), "start from another gate");
    try (var connection = db.open(); var statement = connection.createStatement()) {
      statement.execute("CREATE TRIGGER private_gate_write BEFORE INSERT ON character_location_effect_state "
          + "WHEN new.gate_id='WarpGate01' AND new.step_in=1 BEGIN SELECT RAISE(ABORT,'private fixture'); END");
    }
    PhaseBStageReplayRegression.check(!visitGate(handler, player, channel,
        "WarpGate01", true), "no success reply on failed storage");
    PhaseBStageReplayRegression.check(atGate("WarpGate02"),
        "failed storage must not publish a new active gate");
    PhaseBStageReplayRegression.check(PhaseBStageReplayRegression.queryInt(db, GATE_STEP) == 0,
        "the initial leave remains persisted");
    try (var connection = db.open(); var statement = connection.createStatement()) {
      statement.execute("DROP TRIGGER private_gate_write");
    }
    PhaseBStageReplayRegression.check(visitGate(handler, player, channel,
        "WarpGate01", true), "normal retry acknowledged");
    PhaseBStageReplayRegression.check(atGate("WarpGate01"), "successful retry becomes active");
    PhaseBStageReplayRegression.check(PhaseBStageReplayRegression.queryInt(db, GATE_STEP) == 1,
        "retry stored the same state that was acknowledged");
  }

  private static void verifyInvalidPayloadsRejected(
      GameHandler handler, Session session, EmbeddedChannel channel, Database db) throws Exception {
    int beforeRows = PhaseBStageReplayRegression.queryInt(db, CHAR_ROWS);
    byte[] fakeGate = new PacketWriter()
        .bytes(RoleListBuilder.wstr("HeroB2")).u8(1).bytes(RoleListBuilder.wstr("FakeGate999")).toByteArray();
    PhaseBStageReplayRegression.dispatch(handler, session, 0x75AA, fakeGate);
    PhaseBStageReplayRegression.check(
        !PhaseBStageReplayRegression.drainOpcodes(channel).contains(25479),
        "unknown gate FakeGate999 rejected without 25479");
    PhaseBStageReplayRegression.check(atGate("WarpGate01"),
        "unknown gate did not mutate activeWarpGateState");
    PhaseBStageReplayRegression.check(
        PhaseBStageReplayRegression.queryInt(db, CHAR_ROWS) == beforeRows,
        "unknown gate did not insert SQLite rows");

    byte[] otherStageGate = new PacketWriter()
        .bytes(RoleListBuilder.wstr("HeroB2")).u8(1).bytes(RoleListBuilder.wstr("OtherStageGate")).toByteArray();
    PhaseBStageReplayRegression.dispatch(handler, session, 0x75AA, otherStageGate);
    PhaseBStageReplayRegression.check(
        !PhaseBStageReplayRegression.drainOpcodes(channel).contains(25479),
        "other-stage gate rejected without 25479");
    PhaseBStageReplayRegression.check(atGate("WarpGate01"),
        "other-stage gate did not mutate activeWarpGateState");
    PhaseBStageReplayRegression.check(
        PhaseBStageReplayRegression.queryInt(db, CHAR_ROWS) == beforeRows,
        "other-stage gate did not insert SQLite rows");

    int oversizedChars = 300;
    byte[] legacyOversized = new byte[15 + 2 + oversizedChars * 2];
    legacyOversized[0] = (byte) 0xFF;
    legacyOversized[1] = (byte) 0x7F;
    legacyOversized[15] = (byte) (oversizedChars & 0xFF);
    legacyOversized[16] = (byte) ((oversizedChars >>> 8) & 0xFF);
    for (int i = 0; i < oversizedChars; i++) {
      legacyOversized[17 + i * 2] = 'A';
    }
    PhaseBStageReplayRegression.dispatch(handler, session, 0x75AA, legacyOversized);
    PhaseBStageReplayRegression.check(
        !PhaseBStageReplayRegression.drainOpcodes(channel).contains(25479),
        "oversized legacy 0x75AA payload rejected without 25479");
    PhaseBStageReplayRegression.check(atGate("WarpGate01"),
        "oversized legacy payload did not mutate activeWarpGateState");
    PhaseBStageReplayRegression.check(
        PhaseBStageReplayRegression.queryInt(db, CHAR_ROWS) == beforeRows,
        "oversized legacy payload did not insert SQLite rows");
  }

  private static void verifySectorPruningAndRowBounds(
      GameHandler handler, Session session, EmbeddedChannel channel, Database db) throws Exception {
    session.currentStage("Ep02Village02");
    session.combatSector("Sector01");
    PhaseBStageReplayRegression.check(visitGate(handler, session, channel,
        "OtherStageGate", true), "valid gate in Ep02Village02 accepted");
    PhaseBStageReplayRegression.check(
        PhaseBStageReplayRegression.queryInt(db,
            "SELECT COUNT(*) FROM character_location_effect_state WHERE character_id=1 AND stage_id='Ep01Village01'") == 0,
        "persisting in new stage pruned old stage rows");
    PhaseBStageReplayRegression.check(
        PhaseBStageReplayRegression.queryInt(db, CHAR_ROWS) == 1,
        "only current stage row remains after scene switch");

    session.currentStage("Ep01Village01");
    session.combatSector("Sector01");
    try (var conn = db.open(); var st = conn.createStatement()) {
      for (int i = 0; i < 20; i++) {
        st.execute("INSERT OR REPLACE INTO character_location_effect_state VALUES(1,'Ep01Village01','Sector01','SyntheticGate"
            + i + "',1,'EFF'," + (1000L + i) + ")");
      }
    }
    PhaseBStageReplayRegression.check(visitGate(handler, session, channel,
        "WarpGate01", true), "valid gate write triggers row-cap enforcement");
    PhaseBStageReplayRegression.check(
        PhaseBStageReplayRegression.queryInt(db, CHAR_ROWS) <= 16,
        "character_location_effect_state capped at <= 16 rows per character");
    try (var conn = db.open(); var st = conn.createStatement()) {
      st.execute("DELETE FROM character_location_effect_state WHERE character_id=1 AND gate_id LIKE 'SyntheticGate%'");
    }
  }

  static void testStepInWarpGate(
      GameHandler handler, Session session, EmbeddedChannel channel, Database db) throws Exception {
    org.jfzr.handler.StageGateLabelRegression.check();
    session.currentStage("Ep01Village01");
    session.combatSector("Sector01");
    session.villageEntry(true);
    byte[] stepIn = new PacketWriter()
        .bytes(RoleListBuilder.wstr("SpoofedName")).u8(1).bytes(RoleListBuilder.wstr("WarpGate01")).toByteArray();
    PhaseBStageReplayRegression.dispatch(handler, session, 0x75AA, stepIn);
    List<DecodedFrame> frames = drainFrames(channel);
    DecodedFrame reply = frames.stream().filter(f -> f.opcode() == 25479).findFirst().orElse(null);
    PhaseBStageReplayRegression.check(reply != null,
        "0x75AA emitted 0x6387 StepInWarpGate reply");
    PacketReader reader = new PacketReader(reply.body());
    String echoedPlayer = readWstr(reader);
    int echoedStepIn = reader.u8();
    String echoedGate = readWstr(reader);
    PhaseBStageReplayRegression.check("HeroB2".equals(echoedPlayer),
        "0x75AA reply echoes authoritative character name instead of spoofed playerId: " + echoedPlayer);
    PhaseBStageReplayRegression.check(echoedStepIn == 1 && "WarpGate01".equals(echoedGate),
        "0x75AA reply preserves stepIn and gateId");
    var active = StageSectorRouter.activeWarpGateState(1L, "Ep01Village01", "Sector01");
    PhaseBStageReplayRegression.check(
        active != null && active.stepIn() && "Ep01Village01_Loc01".equals(active.locationEffect()),
        "0x75AA active gate state & location effect updated");
    PhaseBStageReplayRegression.check(
        PhaseBStageReplayRegression.queryInt(db, GATE_STEP + " AND character_id=1") == 1,
        "0x75AA step_in=1 persisted in SQLite");
    PhaseBStageReplayRegression.check(
        PhaseBStageReplayRegression.queryInt(db, CHAR_ROWS) == 1,
        "0x75AA persisted only the valid gate row");

    verifyInvalidPayloadsRejected(handler, session, channel, db);
    verifySectorPruningAndRowBounds(handler, session, channel, db);

    byte[] stepOut = new PacketWriter()
        .bytes(RoleListBuilder.wstr("HeroB2")).u8(0).bytes(RoleListBuilder.wstr("WarpGate01")).toByteArray();
    PhaseBStageReplayRegression.dispatch(handler, session, 0x75AA, stepOut);
    PhaseBStageReplayRegression.drainOpcodes(channel);
    PhaseBStageReplayRegression.check(StageSectorRouter.activeWarpGateState(1L,
        "Ep01Village01", "Sector01") == null, "0x75AA stepOut cleared active state");
    PhaseBStageReplayRegression.check(
        PhaseBStageReplayRegression.queryInt(db, GATE_STEP + " AND character_id=1") == 0,
        "0x75AA step_in=0 persisted in SQLite");
  }
}
