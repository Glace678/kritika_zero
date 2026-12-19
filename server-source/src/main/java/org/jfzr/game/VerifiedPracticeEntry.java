// 【模块职责】仅在显式启用时为已核验的原生练习场提供空扇区入场。
// 【上游入口与下游输出】DungeonEntry 保持原生许可检查；已授权房间复用现有业务帧与原生出生姿态。
// 【线程模型与不变量】一次用原 XML 与 SQL 核对首扇区；姿态随当前角色、房间、局号失效。
// 【安全修改指南（供人类与轻量 AI 阅读）】保持纯练习、原版任务演员与无普通怪物；禁止扩大到一般空关卡。
package org.jfzr.game;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.HexFormat;
import java.util.Objects;
import org.jfzr.protocol.SdbSectorReader;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;
import org.jfzr.session.StageRoom;

public final class VerifiedPracticeEntry {
  private static final String FLAG = "jfzr.p14.verifiedPracticeEntry";
  private static final String STAGE = "RgEvent_Training02";
  private static final String SECTOR = "Sector01";
  private static final String SOURCE = "Stage/EpEvent/RgEvent_Training02.xml";
  private static final String MAP = "/Maps/RgEvent/RgEvent_Training05.exportedmap";
  private static final String DIGEST = "b8c2eded10f66e0b29f7ce4c03453f458a21fda01b0024e488021ec0c91d591e";
  private static final String SQL = """
      SELECT t.row_id,e.row_id,t.StageType,t.StageSelectUIType,t.IsPractice,t.Practice_Enable,
             t.src_file,t.StartingSectorId,t.StartingPosition,t.StartingDirection,
             t.MinimumLevelToGetLicense,e.Id,e.SectorCenterPosition,e.SectorPath,e.src_file
      FROM StageInfo t JOIN Sector e
        ON e._parent_table='StageInfo' AND CAST(e._parent_row_id AS INTEGER)=t.row_id
      WHERE t.Id=? AND (SELECT count(*) FROM StageInfo c WHERE c.Id=t.Id)=1
      """;

  private static final String QUEST_NPCS = """
      SELECT q.QuestId,q.QuestType,q.Visible,q.MinimumDifficulty,q.level,
             f.Id,f.Position,f.Direction,f.Scale,f.Movement_MovementType,q.src_file,f.src_file
      FROM FixedNpcByQuest q LEFT JOIN FixedNpc f
        ON f._parent_table='FixedNpcByQuest' AND CAST(f._parent_row_id AS INTEGER)=q.row_id
      WHERE q._parent_table='Sector' AND CAST(q._parent_row_id AS INTEGER)=?
      ORDER BY q.QuestId,q.QuestType
      """;

  private VerifiedPracticeEntry() {}

  public record Pose(float x, float y, float z, float dx, float dy, float dz) {
    public float[] position() {
      return new float[] {x, y, z};
    }

    public float[] direction() {
      return new float[] {dx, dy, dz};
    }
  }

  /** Only a successful DungeonEntry dispatch can put this exact pose into a room. */
  public static final class RoomProof {
    private final Session owner;
    private final StageRoom room;
    private final long account;
    private final int character;
    private final String run;
    private final int difficulty;
    private final Pose pose;

    private RoomProof(Session owner, Pose pose) {
      this.owner = owner;
      this.room = owner.stageRoom();
      this.account = owner.accountId();
      this.character = owner.characterId();
      this.run = owner.dungeonRunId();
      this.difficulty = owner.dungeonDifficulty();
      this.pose = pose;
    }

    private boolean matches(Session actor) {
      return actor == owner && actor.stageRoom() == room && actor.stage() == Stage.GAME
          && actor.accountId() == account && actor.characterId() == character
          && actor.dungeonDifficulty() == difficulty && !actor.villageEntry()
          && !actor.shutdownRequested() && !actor.switchChannelRequested()
          && STAGE.equals(actor.currentStage()) && SECTOR.equals(actor.combatSector())
          && run != null && !run.isBlank() && run.equals(actor.dungeonRunId());
    }
  }

  static Pose authorizedPose(GameContext context, String stage, String sector) {
    if (!Boolean.getBoolean(FLAG) || !context.database().solo().enabled()
        || !STAGE.equals(stage) || !SECTOR.equals(sector)) {
      return null;
    }
    try (var db = context.database().open()) {
      if (exactSource(context) && exactGraph(context)) {
        return poseFromRows(db);
      }
    } catch (IOException | SQLException | IllegalArgumentException problem) {
      org.slf4j.LoggerFactory.getLogger(VerifiedPracticeEntry.class)
          .warn("Practice entry verification unavailable: {}", problem.getClass().getSimpleName());
    }
    return null;
  }

  static void bind(Session owner, Pose pose) {
    var proof = new RoomProof(owner, pose);
    if (!proof.matches(owner)) {
      throw new IllegalStateException("Practice pose no longer belongs to the accepted room");
    }
    owner.stageRoom().bindPractice(proof);
  }

  public static Pose currentPose(Session actor) {
    // The flag gates new admissions. A previously admitted room may finish its load.
    if (!STAGE.equals(actor.currentStage())) {
      return null;
    }
    var proof = actor.stageRoom().practice();
    if (proof == null || !proof.matches(actor)) {
      return null;
    }
    return proof.pose;
  }

  private static boolean exactSource(GameContext context) throws IOException {
    Path base = Path.of(context.config().effectiveResourceRoot()).resolve("Common/Database").toRealPath();
    Path file = base.resolve(SOURCE);
    if (!Files.isRegularFile(file) || !file.equals(file.toRealPath()) || Files.size(file) > 32768) {
      return false;
    }
    byte[] bytes;
    try (var input = Files.newInputStream(file)) {
      bytes = input.readNBytes(32769);
    }
    try {
      return DIGEST.equals(HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes)));
    } catch (java.security.NoSuchAlgorithmException impossible) {
      throw new IllegalStateException(impossible);
    }
  }

  private static boolean exactGraph(GameContext context) {
    var catalog = context.stageInfos().catalog();
    var scene = catalog.stage(STAGE);
    if (scene == null || catalog.ambiguousIds().contains(STAGE)
        || !SECTOR.equals(scene.start()) || scene.randomLimit() != 0 || scene.sectors().size() != 1
        || !scene.links().isEmpty()) {
      return false;
    }
    var area = scene.sectors().get(SECTOR);
    return area != null && MAP.equals(area.map()) && !area.boss()
        && area.initial().isEmpty() && area.triggers().isEmpty()
        && area.gates().isEmpty() && area.locations().isEmpty();
  }

  private static Pose poseFromRows(Connection db) throws SQLException {
    try (var query = db.prepareStatement(SQL)) {
      query.setString(1, STAGE);
      try (var rows = query.executeQuery()) {
        if (!rows.next()) {
          return null;
        }
        String[] expected = {"STAGE", "TRAIN", "true", null, SOURCE, SECTOR,
            "(15.776660,43.204510)", "(1.00,0.00,0.02)", "3", SECTOR, "(32.44,0.00,45.37)", MAP, SOURCE};
        if (!matches(rows, expected, 3)) {
          return null;
        }
        long sectorRow = rows.getLong(2);
        double[] spawn = SdbSectorReader.parseVec(rows.getString(9));
        double[] direction = SdbSectorReader.parseVec(rows.getString(10));
        if (spawn == null || spawn.length != 2 || direction == null || direction.length != 3 || rows.next()
            || !SdbSectorReader.popInfos(db, sectorRow).isEmpty()
            || !noChildren(db, "FixedNpc", sectorRow) || !exactQuestNpcRows(db, sectorRow)
            || !noChildren(db, "WarpGate", sectorRow)) {
          return null;
        }
        return new Pose((float) spawn[0], 0, (float) spawn[1],
            (float) direction[0], (float) direction[1], (float) direction[2]);
      }
    }
  }

  private static boolean exactQuestNpcRows(Connection db, long sector) throws SQLException {
    try (var query = db.prepareStatement(QUEST_NPCS)) {
      query.setLong(1, sector);
      try (var rows = query.executeQuery()) {
        for (int row = 0; row < 4; row++) {
          String quest = "PVP_Tournament_Guide_00" + (1 + row / 2);
          String state = row % 2 == 0 ? "QUEST_ACCEPT" : "QUEST_COMPLETE";
          String[] expected = {quest, state, Boolean.toString(row != 3), "NORMAL", "(0, 99)",
              "PVP_Tournament_Scalupo", "(48.264740,62.404000)", "(-0.83,0.00,-0.56)",
              "(1.00,1.00,1.00)", "NONE", SOURCE, SOURCE};
          if (!rows.next() || !matches(rows, expected, 1)) {
            return false;
          }
        }
        return !rows.next();
      }
    }
  }

  private static boolean matches(java.sql.ResultSet rows, String[] expected, int offset)
      throws SQLException {
    for (int col = 0; col < expected.length; col++) {
      if (!Objects.equals(expected[col], rows.getString(col + offset))) {
        return false;
      }
    }
    return true;
  }

  private static boolean noChildren(Connection db, String table, long row) throws SQLException {
    try (var query = db.prepareStatement(
        "SELECT 1 FROM " + table + " WHERE _parent_table='Sector' AND _parent_row_id=? LIMIT 1")) {
      query.setString(1, Long.toString(row));
      try (var values = query.executeQuery()) {
        return !values.next();
      }
    }
  }
}
