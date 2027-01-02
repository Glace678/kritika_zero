// 【模块职责】验证混沌之塔难度鉴权的新号最低档回退、老号选层优先、未解锁高层拒绝与非正角色编号 fail-closed 拒绝。
// 【上游入口与下游输出】直接调用 ChaosTowerPlanFiles.resolveAuthorizedDifficulty 与临时 SQLite/XML 配置。
// 【线程模型与不变量】单线程隔离临时目录与 SQLite 库，结束时清理临时文件。
// 【安全修改指南（供人类与轻量 AI 阅读）】调整难度解析边界时运行本测试，覆盖非 1 起步档位与异常角色 ID。

package org.jfzr.combat;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.List;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;

public final class ChaosTowerPlanFilesDifficultyAuthTest {
  private ChaosTowerPlanFilesDifficultyAuthTest() {}

  public static void main(String[] args) throws Exception {
    Path work = Files.createTempDirectory("chaos-tower-auth-test-");
    try {
      Path resDir = work.resolve("resources");
      seedTowerXml(resDir, List.of(109, 4, 1009));
      ChaosTower.Plan plan = ChaosTower.plan(resDir);

      Path dbPath = work.resolve("auth-test.sqlite");
      try (Database db = new Database(dbPath.toString())) {
        db.applySchema();
        P12WaveStateDao dao = new P12WaveStateDao(db);

        testNonPositiveCharacterIdFailClosed(db, plan);
        testFreshCharacterFallbackToMinDifficulty(db, plan, 101);
        testPersistedDifficultyTakesPrecedence(db, dao, plan, 102);
        testFreshCharacterFallbackToMinDifficulty(db, plan, 105);
        testStalePersistedFallsBackToMinDifficulty(db, dao, plan, 103);
        testNullDatabaseFailClosed(plan, 104);
        testEmptyPlanThrows(db);
      }
      System.out.println("CHAOS_TOWER_PLAN_FILES_DIFFICULTY_AUTH_TEST OK");
    } finally {
      deleteRecursively(work);
    }
  }

  private static void testNonPositiveCharacterIdFailClosed(Database db, ChaosTower.Plan plan) {
    int[] invalidIds = {0, -1, Integer.MIN_VALUE};
    int[] requests = {0, 1, 4, 109, 1009};
    for (int charId : invalidIds) {
      for (int req : requests) {
        int resolved = ChaosTowerPlanFiles.resolveAuthorizedDifficulty(db, plan, charId, req);
        check(
            resolved == -1,
            "characterId=" + charId + " req=" + req + " must fail-closed (-1), got " + resolved);
      }
    }
  }

  private static void testFreshCharacterFallbackToMinDifficulty(
      Database db, ChaosTower.Plan plan, int charId) {
    checkEq(
        4,
        ChaosTowerPlanFiles.resolveAuthorizedDifficulty(db, plan, charId, 0),
        "fresh char req=0 must fallback to minDifficulty=4");
    checkEq(
        4,
        ChaosTowerPlanFiles.resolveAuthorizedDifficulty(db, plan, charId, 1),
        "fresh char req=1 must fallback to minDifficulty=4");
    checkEq(
        4,
        ChaosTowerPlanFiles.resolveAuthorizedDifficulty(db, plan, charId, 4),
        "fresh char req=4 must be authorized");
    checkEq(
        -1,
        ChaosTowerPlanFiles.resolveAuthorizedDifficulty(db, plan, charId, 109),
        "fresh char req=109 (locked) must be rejected (-1)");
    checkEq(
        -1,
        ChaosTowerPlanFiles.resolveAuthorizedDifficulty(db, plan, charId, 1009),
        "fresh char req=1009 (locked) must be rejected (-1)");
    checkEq(
        -1,
        ChaosTowerPlanFiles.resolveAuthorizedDifficulty(db, plan, charId, 999),
        "fresh char req=999 (unconfigured) must be rejected (-1)");
  }

  private static void testPersistedDifficultyTakesPrecedence(
      Database db, P12WaveStateDao dao, ChaosTower.Plan plan, int charId) {
    dao.upsertProgressionState(charId, "chaos_tower_max_difficulty", "109", 109);
    dao.upsertProgressionState(charId, "chaos_tower_difficulty", "109", 109);

    checkEq(
        109,
        ChaosTowerPlanFiles.resolveAuthorizedDifficulty(db, plan, charId, 0),
        "veteran char req=0 must use valid persisted=109");
    checkEq(
        109,
        ChaosTowerPlanFiles.resolveAuthorizedDifficulty(db, plan, charId, 1),
        "veteran char req=1 must use valid persisted=109");
    checkEq(
        4,
        ChaosTowerPlanFiles.resolveAuthorizedDifficulty(db, plan, charId, 4),
        "veteran char explicit req=4 must be honored");
    checkEq(
        -1,
        ChaosTowerPlanFiles.resolveAuthorizedDifficulty(db, plan, charId, 1009),
        "veteran char req=1009 above maxUnlocked=109 must be rejected (-1)");
  }

  private static void testStalePersistedFallsBackToMinDifficulty(
      Database db, P12WaveStateDao dao, ChaosTower.Plan plan, int charId) {
    dao.upsertProgressionState(charId, "chaos_tower_max_difficulty", "4", 4);
    dao.upsertProgressionState(charId, "chaos_tower_difficulty", "1009", 1009);

    checkEq(
        4,
        ChaosTowerPlanFiles.resolveAuthorizedDifficulty(db, plan, charId, 0),
        "stale persisted=1009 with maxUnlocked=4 req=0 must fallback to minDifficulty=4");
    checkEq(
        4,
        ChaosTowerPlanFiles.resolveAuthorizedDifficulty(db, plan, charId, 1),
        "stale persisted=1009 with maxUnlocked=4 req=1 must fallback to minDifficulty=4");
    checkEq(
        -1,
        ChaosTowerPlanFiles.resolveAuthorizedDifficulty(db, plan, charId, 1009),
        "stale persisted=1009 with maxUnlocked=4 explicit req=1009 must be rejected (-1)");
  }

  private static void testNullDatabaseFailClosed(ChaosTower.Plan plan, int charId) {
    for (int req : new int[] {0, 1, 4, 109, 1009}) {
      checkEq(
          -1,
          ChaosTowerPlanFiles.resolveAuthorizedDifficulty(null, plan, charId, req),
          "null db req=" + req + " must fail-closed (-1)");
    }
  }

  private static void testEmptyPlanThrows(Database db) {
    boolean threw = false;
    try {
      ChaosTowerPlanFiles.resolveAuthorizedDifficulty(db, null, 101, 4);
    } catch (IllegalArgumentException expected) {
      threw = true;
    }
    check(threw, "null plan must throw IllegalArgumentException");
  }

  private static void seedTowerXml(Path resDir, List<Integer> tiers) throws Exception {
    Path dbDir = Files.createDirectories(resDir.resolve("Common/Database"));
    Path buffDir = Files.createDirectories(dbDir.resolve("Buff"));
    Files.writeString(buffDir.resolve("StageBuff.xml"), "<Root/>");
    Files.writeString(dbDir.resolve("StatusDeltaInfo.xml"), "<Root/>");
    StringBuilder floors = new StringBuilder();
    for (int floor = 1; floor <= 20; floor++) {
      floors
          .append("<item><key value=\"")
          .append(floor)
          .append("\"/><value><NpcStatusBonus>")
          .append("<item><key value=\"AttackPower\"/><value value=\"1.0\"/></item>")
          .append("<item><key value=\"MaxHp\"/><value value=\"1.0\"/></item>")
          .append("<item><key value=\"DamageMinusRate\"/><value value=\"0.0\"/></item>")
          .append("</NpcStatusBonus><RewardId value=\"R1\"/></value></item>");
    }
    StringBuilder floorInfos = new StringBuilder();
    for (int tier : tiers) {
      floorInfos
          .append("<item><key value=\"")
          .append(tier)
          .append("\"/><value>")
          .append(floors)
          .append("</value></item>");
    }
    String xml =
        "<Root><ChaosTowerInfo>"
            + "<StageId value=\""
            + ChaosTower.ID
            + "\"/>"
            + "<Enable value=\"true\"/><NpcLevel value=\"60\"/>"
            + "<CandidateStageInfos><item><key value=\"Ep01Stage01\"/><value value=\"Sector01\"/></item></CandidateStageInfos>"
            + "<FloorInfos>"
            + floorInfos
            + "</FloorInfos>"
            + "<RewardTable><item><key value=\"R1\"/><value>"
            + "<item><key value=\"Gold\"/><value value=\"1\"/></item></value></item></RewardTable>"
            + "<SelectBuffListOnFloor/><BuffTable/></ChaosTowerInfo></Root>";
    Files.writeString(dbDir.resolve("ChaosTowerInfo_CN.xml"), xml);
  }

  private static void checkEq(int expected, int actual, String message) {
    if (expected != actual) {
      throw new AssertionError(message + " (expected=" + expected + ", actual=" + actual + ")");
    }
  }

  private static void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError(message);
    }
  }

  private static void deleteRecursively(Path root) {
    if (root == null || !Files.exists(root)) {
      return;
    }
    try (var stream = Files.walk(root)) {
      stream.sorted(Comparator.reverseOrder()).forEach(path -> {
        try {
          Files.deleteIfExists(path);
        } catch (Exception ignored) {
          // best-effort temp cleanup
        }
      });
    } catch (Exception ignored) {
      // best-effort temp cleanup
    }
  }
}
