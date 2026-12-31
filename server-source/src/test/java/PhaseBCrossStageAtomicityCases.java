// 【模块职责】普通跨村/副本传送记录与目的地进度应在同一SQLite事务内。
// 【上下游】PhaseB原正常传送门入口、真实临时SQLite和EmbeddedChannel；核对失败重试。
// 【线程模型与不变量】故障只发生在新独立库，不能先提交标记，也不能提前切换会话。
// 【验证】正常许可证和业务响应保持不变，故障清除后只推进一次。
import io.netty.channel.embedded.EmbeddedChannel;
import java.util.List;
import org.jfzr.data.Database;
import org.jfzr.handler.GameHandler;
import org.jfzr.session.Session;

final class PhaseBCrossStageAtomicityCases {
  private PhaseBCrossStageAtomicityCases() {}

  static void run(String mode, GameHandler handler, Session session, EmbeddedChannel channel, Database db)
      throws Exception {
    session.currentStage("Ep01Village01");
    session.combatSector("Sector01");
    session.villageEntry(true);
    session.dungeonDifficulty(1);
    boolean dungeon = mode.endsWith("dungeon-ignored");
    String gate = dungeon ? "LockedStageGate" : "WarpGate01";
    String destination = dungeon ? "Ep01Stage01" : "Ep02Village02";
    setup(db, mode);
    int visits = PhaseBStageReplayRegression.queryInt(db,
        "SELECT enter_count FROM character_progress WHERE character_id=1");
    int departures = PhaseBStageReplayRegression.queryInt(db,
        "SELECT count(*) FROM character_dungeon_entry WHERE character_id=1");

    List<Integer> failed = transfer(handler, session, channel, gate);
    check("Ep01Village01".equals(session.currentStage()) && session.villageEntry(),
        "failed transition changed the active scene");
    check(!failed.contains(42021) && !failed.contains(60229),
        "failed transition emitted ordinary destination frames");
    verifyBefore(db, visits, departures);
    try (var connection = db.open(); var sql = connection.createStatement()) {
      sql.execute("DROP TRIGGER cross_stage_fixture_fault");
    }
    List<Integer> succeeded = transfer(handler, session, channel, gate);
    check(destination.equals(session.currentStage()) && session.villageEntry() != dungeon,
        "normal retry did not enter the destination");
    check(succeeded.contains(60229), "normal retry missing standard scene clock");
    check(PhaseBStageReplayRegression.queryInt(db,
        "SELECT count(*) FROM character_warp_transition WHERE character_id=1 AND to_stage='"
            + destination + "' AND from_stage='Ep01Village01' AND transitioned_at>7") == 1,
        "normal retry missing exact persisted cross-stage marker");
    check(PhaseBStageReplayRegression.queryInt(db,
        "SELECT enter_count FROM character_progress WHERE character_id=1") == visits + (dungeon ? 0 : 1),
        "village progress did not advance exactly once");
    check(PhaseBStageReplayRegression.queryInt(db,
        "SELECT count(*) FROM character_dungeon_entry WHERE character_id=1") == departures + (dungeon ? 1 : 0),
        "dungeon entry did not advance exactly once");
    System.out.println("PASS ordinary cross-stage marker and destination atomic rollback/retry: " + mode);
  }

  private static void setup(Database db, String mode) throws Exception {
    try (var connection = db.open(); var sql = connection.createStatement()) {
      sql.execute("""
          CREATE TABLE character_warp_transition(
            character_id INTEGER PRIMARY KEY, from_stage TEXT NOT NULL, from_sector TEXT NOT NULL,
            from_gate TEXT NOT NULL, to_stage TEXT NOT NULL, to_sector TEXT NOT NULL,
            to_gate TEXT NOT NULL, transition_type TEXT NOT NULL, transitioned_at INTEGER NOT NULL)
          """);
      sql.execute("INSERT INTO character_warp_transition VALUES(1,'from-old','sector-old','gate-old',"
          + "'previous-stage','sector-prior','gate-prior','VILLAGE',7)");
      String fault = switch (mode) {
        case "--ordinary-cross-stage-atomic-village-ignored" ->
            "BEFORE INSERT ON character_progress WHEN NEW.current_village='Ep02Village02'"
                + " BEGIN SELECT RAISE(IGNORE); END";
        case "--ordinary-cross-stage-atomic-dungeon-ignored" ->
            "BEFORE INSERT ON character_dungeon_entry WHEN NEW.character_id=1"
                + " BEGIN SELECT RAISE(IGNORE); END";
        case "--ordinary-cross-stage-atomic-marker-ignored" ->
            "BEFORE UPDATE ON character_warp_transition WHEN NEW.character_id=1"
                + " BEGIN SELECT RAISE(IGNORE); END";
        case "--ordinary-cross-stage-atomic-marker-rewrite" ->
            "AFTER UPDATE ON character_warp_transition WHEN NEW.character_id=1"
                + " BEGIN UPDATE character_warp_transition SET to_stage='fixture-wrong' WHERE character_id=1; END";
        case "--ordinary-cross-stage-atomic-marker-delete" ->
            "AFTER UPDATE ON character_warp_transition WHEN NEW.character_id=1"
                + " BEGIN DELETE FROM character_warp_transition WHERE character_id=1; END";
        default -> throw new IllegalArgumentException("Unknown ordinary cross-stage failure: " + mode);
      };
      sql.execute("CREATE TRIGGER cross_stage_fixture_fault " + fault);
    }
  }

  private static void verifyBefore(Database db, int visits, int departures) throws Exception {
    check(PhaseBStageReplayRegression.queryInt(db,
        "SELECT count(*) FROM character_warp_transition WHERE character_id=1"
            + " AND from_stage='from-old' AND to_stage='previous-stage' AND transitioned_at=7") == 1,
        "failed destination write left a committed or changed transition marker");
    check(PhaseBStageReplayRegression.queryInt(db,
        "SELECT enter_count FROM character_progress WHERE character_id=1") == visits,
        "failed marker changed village visit count");
    check(PhaseBStageReplayRegression.queryInt(db,
        "SELECT count(*) FROM character_dungeon_entry WHERE character_id=1") == departures,
        "failed marker changed dungeon history");
  }

  private static List<Integer> transfer(GameHandler handler, Session player, EmbeddedChannel channel,
      String gate) {
    PhaseBStageReplayRegression.dispatch(handler, player, 0xD753,
        PhaseBStageReplayRegression.buildChangeSectorBody(gate));
    return PhaseBStageReplayRegression.drainOpcodes(channel);
  }

  private static void check(boolean condition, String reason) {
    PhaseBStageReplayRegression.check(condition, reason);
  }
}
