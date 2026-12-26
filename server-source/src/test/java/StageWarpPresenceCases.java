// 【模块职责】隔离 SQLite 中的正常传送门进出、故障重试与生命周期回归。
// 【上游入口与下游输出】既有 Phase B 游戏入口用真实 GameHandler 和 EmbeddedChannel 调用。
// 【线程模型与不变量】不启动监听，不连接玩家，不改变原版目录。
// 【安全修改指南】保持测试夹具与生产角色、静态目录分离。
import io.netty.channel.embedded.EmbeddedChannel;
import java.util.List;
import org.jfzr.data.Database;
import org.jfzr.handler.GameHandler;
import org.jfzr.handler.StageSectorRouter;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.RoleListBuilder;
import org.jfzr.session.Session;

final class StageWarpPresenceCases {
  private static final String GATE_STEP =
      "SELECT step_in FROM character_location_effect_state WHERE gate_id='WarpGate01'";
  private StageWarpPresenceCases() {}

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

  static void testStepInWarpGate(
      GameHandler handler, Session session, EmbeddedChannel channel, Database db) throws Exception {
    org.jfzr.handler.StageGateLabelRegression.check();
    session.currentStage("Ep01Village01");
    session.combatSector("Sector01");
    session.villageEntry(true);
    byte[] stepIn = new PacketWriter()
        .bytes(RoleListBuilder.wstr("HeroB2")).u8(1).bytes(RoleListBuilder.wstr("WarpGate01")).toByteArray();
    PhaseBStageReplayRegression.dispatch(handler, session, 0x75AA, stepIn);
    List<Integer> ops = PhaseBStageReplayRegression.drainOpcodes(channel);
    PhaseBStageReplayRegression.check(ops.contains(25479),
        "0x75AA emitted 0x6387 StepInWarpGate reply");
    var active = StageSectorRouter.activeWarpGateState(1L, "Ep01Village01", "Sector01");
    PhaseBStageReplayRegression.check(
        active != null && active.stepIn() && "Ep01Village01_Loc01".equals(active.locationEffect()),
        "0x75AA active gate state & location effect updated");
    PhaseBStageReplayRegression.check(
        PhaseBStageReplayRegression.queryInt(db, GATE_STEP + " AND character_id=1") == 1,
        "0x75AA step_in=1 persisted in SQLite");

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
