// 【模块职责】经正常关卡结算入口核对角色暂不可读、恢复重试与重复结算。
// 【上游入口与下游输出】PhaseBStageReplayRegression 的隔离 SQLite、GameHandler 与内存频道。
// 【线程模型与不变量】临时库单写；村庄应答不计奖，副本不可假报，恢复后每局仅一次。
// 【安全修改指南】只操作测试创建的角色和库，不读取人物母库。
import io.netty.channel.embedded.EmbeddedChannel;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.List;
import org.jfzr.data.Database;
import org.jfzr.handler.GameHandler;
import org.jfzr.session.Session;

final class StageClearPublicationCases {
  private StageClearPublicationCases() {}

  private static void unavailableCharacterRead(
      GameHandler game, Session session, EmbeddedChannel channel, Database db, byte[] body) throws Exception {
    try (var connection = db.open(); var sql = connection.createStatement()) {
      sql.execute("ALTER TABLE game_character RENAME COLUMN part_eye TO temporary_unreadable_eye");
      try {
        session.villageEntry(true);
        PhaseBStageReplayRegression.dispatch(game, session, 0x3BBF, body);
        var village = PhaseBStageReplayRegression.drainOpcodes(channel);
        PhaseBStageReplayRegression.check(village.contains(8773), "ordinary village acknowledgement");
        session.villageEntry(false);
        PhaseBStageReplayRegression.dispatch(game, session, 0x3BBF, body);
        var dungeon = PhaseBStageReplayRegression.drainOpcodes(channel);
        PhaseBStageReplayRegression.check(!dungeon.contains(8773),
            "unreadable role falsely acknowledged dungeon clear");
        int gold = PhaseBStageReplayRegression.queryInt(db, "SELECT gold FROM game_character WHERE id=1");
        PhaseBStageReplayRegression.check(gold == 100, "failed role lookup changed gold");
      } finally {
        session.villageEntry(false);
        sql.execute("ALTER TABLE game_character RENAME COLUMN temporary_unreadable_eye TO part_eye");
      }
    }
  }

  static void verify(
      GameHandler handler, Session session, EmbeddedChannel channel, Database db) throws Exception {
    session.currentStage("Ep01Stage01");
    session.combatSector("Sector01");
    session.villageEntry(false);
    session.dungeonDifficulty(1);
    session.dungeonRunId("run-b2-clear-001");
    byte[] clearBody = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN).putFloat(42.5F).putInt(0).array();
    unavailableCharacterRead(handler, session, channel, db, clearBody);
    PhaseBStageReplayRegression.dispatch(handler, session, 0x3BBF, clearBody);
    List<Integer> ops1 = PhaseBStageReplayRegression.drainOpcodes(channel);
    PhaseBStageReplayRegression.check(ops1.contains(8773), "0x3BBF emitted 0x2245 ack");
    PhaseBStageReplayRegression.check(PhaseBStageReplayRegression.queryInt(db, "SELECT gold FROM game_character WHERE id=1") == 600, "0x3BBF granted 500 gold (100->600)");
    PhaseBStageReplayRegression.check(PhaseBStageReplayRegression.queryInt(db, "SELECT exp FROM game_character WHERE id=1") == 122, "0x3BBF granted 122 exp (240*(1-0.49))");
    PhaseBStageReplayRegression.check(PhaseBStageReplayRegression.queryInt(db, "SELECT COUNT(*) FROM stage_clear_commit WHERE character_id=1 AND run_id='run-b2-clear-001'") == 1,
        "stage_clear_commit row persisted");
    PhaseBStageReplayRegression.check(PhaseBStageReplayRegression.queryInt(db, "SELECT COUNT(*) FROM character_stage_clear WHERE character_id=1 AND run_id='run-b2-clear-001'") == 1,
        "character_stage_clear row persisted");

    PhaseBStageReplayRegression.dispatch(handler, session, 0x3BBF, clearBody);
    List<Integer> ops2 = PhaseBStageReplayRegression.drainOpcodes(channel);
    PhaseBStageReplayRegression.check(ops2.contains(8773), "duplicate 0x3BBF still returned 0x2245 ack");
    PhaseBStageReplayRegression.check(PhaseBStageReplayRegression.queryInt(db, "SELECT gold FROM game_character WHERE id=1") == 600, "duplicate 0x3BBF did not double-grant gold");
    PhaseBStageReplayRegression.check(PhaseBStageReplayRegression.queryInt(db, "SELECT exp FROM game_character WHERE id=1") == 122, "duplicate 0x3BBF did not double-grant exp");
  }
}
