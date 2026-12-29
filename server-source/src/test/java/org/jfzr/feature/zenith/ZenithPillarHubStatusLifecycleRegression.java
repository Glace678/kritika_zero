/* 【模块职责】ZenithPillarHub 真实健康态映射、CAS 活跃槽位与可控预热线程回归测试。
 * 【上游入口与下游输出】可独立 main() 或由 LoopG14ZenithPillarsRegression 调用，仅读写临时隔离目录。
 * 【线程模型与不变量】隔离创建并回收临时 ZenithPillarHub 实例，结束时必清活跃槽位与临时权限。
 * 【验证入口】编译后运行 org.jfzr.feature.zenith.ZenithPillarHubStatusLifecycleRegression 或 LoopG14ZenithPillarsRegression。
 */

package org.jfzr.feature.zenith;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.List;
import java.util.Map;

public final class ZenithPillarHubStatusLifecycleRegression {
  private static final List<String> CURVE_FIELDS = List.of(
      "AttackPower",
      "Armor",
      "MaxHp",
      "MaxMp",
      "CriticalRating",
      "CriticalDamageRatePlusToMonster",
      "CriticalDamageRate",
      "DamagePlus",
      "DamagePlusRate",
      "HitRating",
      "EvadeRating",
      "AttackSpeed",
      "MoveSpeed");

  public static void main(String[] args) throws Exception {
    Path tempDir = Files.createTempDirectory("zenith_hub_lifecycle_reg_");
    try {
      verifyAll(tempDir);
      System.out.println("ZENITH_PILLAR_HUB_STATUS_LIFECYCLE_REGRESSION_PASSED");
    } finally {
      deleteTree(tempDir);
    }
  }

  static void verifyAll(Path dir) throws Exception {
    Path root = Files.createDirectories(dir.resolve("zenith_hub_suite"));
    verifyInitializingToActiveTransition(root);
    verifyEmptyAndPartialDegradation(root);
    verifyFullPillar21AndExplorationActive(root);
    verifyExplorationFailureCached(root);
    verifyCasActiveSlotAndPrewarmInterrupt(root);
    System.out.println("[PASS] ZenithPillarHub truthful status, failure cache, CAS slot & prewarm interrupt");
  }

  private static void verifyInitializingToActiveTransition(Path dir) throws Exception {
    Path emptyRoot = Files.createDirectories(dir.resolve("init_empty"));
    ZenithPillarHub hub = ZenithPillarHub.createUnstarted(emptyRoot);
    List<Map<String, Object>> beforeRows = hub.pillarStatusRows();
    check(beforeRows.size() == 23, "Expected 23 rows before prewarm");
    Map<String, Object> p2Before = findPillar(beforeRows, "II");
    check("INITIALIZING".equals(p2Before.get("status")),
        "Pillar II must be INITIALIZING before scan, got " + p2Before.get("status"));
    check("indexing_async".equals(p2Before.get("detail")),
        "Pillar II detail must be indexing_async before scan, got " + p2Before.get("detail"));

    check(hub.explorationCatalog() != null, "Empty root scan should succeed");
    Map<String, Object> p2After = findPillar(hub.pillarStatusRows(), "II");
    check("ACTIVE".equals(p2After.get("status")),
        "Pillar II must be ACTIVE after scan, got " + p2After.get("status"));
    check(String.valueOf(p2After.get("detail")).startsWith("stages=0,effects=0,missing=0"),
        "Unexpected Pillar II detail: " + p2After.get("detail"));
  }

  private static void verifyEmptyAndPartialDegradation(Path dir) throws Exception {
    Path emptyRoot = Files.createDirectories(dir.resolve("degraded_empty"));
    ZenithPillarHub emptyHub = ZenithPillarHub.create(emptyRoot);
    try {
      List<Map<String, Object>> rows = emptyHub.pillarStatusRows();
      check(rows.size() == 23, "Empty hub must return 23 rows");
      Map<String, Object> p21 = findPillar(rows, "XXI");
      check("DEGRADED".equals(p21.get("status")),
          "Empty hub Pillar XXI must be DEGRADED, got " + p21.get("status"));
      check("crossLevel=false,bossAvatar=false,returnee=false".equals(p21.get("detail")),
          "Unexpected empty Pillar XXI detail: " + p21.get("detail"));
    } finally {
      emptyHub.detachIfActive();
    }

    Path partialRoot = Files.createDirectories(dir.resolve("degraded_partial"));
    Path dbDir = Files.createDirectories(partialRoot.resolve("Common/Database"));
    writeReturneeXml(dbDir.resolve("ReturneeInfo.xml"));
    ZenithPillarHub partialHub = ZenithPillarHub.create(partialRoot);
    try {
      Map<String, Object> p21 = findPillar(partialHub.pillarStatusRows(), "XXI");
      check("DEGRADED".equals(p21.get("status")),
          "Partial Pillar XXI must be DEGRADED, got " + p21.get("status"));
      check("crossLevel=false,bossAvatar=false,returnee=true".equals(p21.get("detail")),
          "Unexpected partial Pillar XXI detail: " + p21.get("detail"));
    } finally {
      partialHub.detachIfActive();
    }
  }

  private static void verifyFullPillar21AndExplorationActive(Path dir) throws Exception {
    Path fullRoot = Files.createDirectories(dir.resolve("full_p21"));
    Path dbDir = Files.createDirectories(fullRoot.resolve("Common/Database"));
    Path stageDir = Files.createDirectories(dbDir.resolve("Stage"));
    writeCrossLevelXml(dbDir.resolve("StageCorrectSettingInfo.xml"));
    writeRoleCombatXml(dbDir.resolve("RoleCombatInfo.xml"));
    writeReturneeXml(dbDir.resolve("ReturneeInfo.xml"));
    Files.writeString(stageDir.resolve("sample.xml"), "<Stage id=\"S01\"/>");

    ZenithPillarHub hub = ZenithPillarHub.create(fullRoot);
    try {
      check(hub.explorationCatalog() != null, "Full root exploration catalog should load");
      check(hub.crossLevel() != null && hub.bossAvatar() != null && hub.returneeWishlist() != null,
          "All three Pillar XXI engines must load from valid XMLs");
      List<Map<String, Object>> rows = hub.pillarStatusRows();
      check(rows.size() == 23, "Full hub must return 23 rows");
      Map<String, Object> p2 = findPillar(rows, "II");
      Map<String, Object> p21 = findPillar(rows, "XXI");
      check("ACTIVE".equals(p2.get("status")),
          "Full hub Pillar II must be ACTIVE, got " + p2.get("status"));
      check(String.valueOf(p2.get("detail")).startsWith("stages=1,"),
          "Full hub Pillar II detail should show stages=1, got " + p2.get("detail"));
      check("ACTIVE".equals(p21.get("status")),
          "Full hub Pillar XXI must be ACTIVE, got " + p21.get("status"));
      check("crossLevel=true,bossAvatar=true,returnee=true".equals(p21.get("detail")),
          "Unexpected full Pillar XXI detail: " + p21.get("detail"));
    } finally {
      hub.detachIfActive();
    }
  }

  private static void verifyExplorationFailureCached(Path dir) throws Exception {
    Path failRoot = Files.createDirectories(dir.resolve("fail_scan"));
    Path stageDir = Files.createDirectories(failRoot.resolve("Common/Database/Stage"));
    Path blockedStage = stageDir.resolve("unreadable.xml");
    Files.writeString(blockedStage, "<Stage/>");
    Files.setPosixFilePermissions(blockedStage, PosixFilePermissions.fromString("---------"));

    ZenithPillarHub hub = ZenithPillarHub.create(failRoot);
    try {
      check(hub.explorationCatalog() == null, "Unreadable stage XML must fail scan and return null");
      Map<String, Object> p2Failed = findPillar(hub.pillarStatusRows(), "II");
      check("FAILED".equals(p2Failed.get("status")),
          "Pillar II must report FAILED on scan error, got " + p2Failed.get("status"));
      check(String.valueOf(p2Failed.get("detail")).startsWith("scan_failed: "),
          "Pillar II detail must start with scan_failed: , got " + p2Failed.get("detail"));

      // Restore read permission: cached FAILED state must prevent rescanning.
      Files.setPosixFilePermissions(blockedStage, PosixFilePermissions.fromString("rw-r--r--"));
      check(hub.explorationCatalog() == null,
          "Cached FAILED state must return null without rescanning");
      Map<String, Object> p2Cached = findPillar(hub.pillarStatusRows(), "II");
      check("FAILED".equals(p2Cached.get("status")),
          "Pillar II must remain FAILED after cached error, got " + p2Cached.get("status"));
    } finally {
      Files.setPosixFilePermissions(blockedStage, PosixFilePermissions.fromString("rw-r--r--"));
      hub.detachIfActive();
    }
  }

  private static void verifyCasActiveSlotAndPrewarmInterrupt(Path dir) throws Exception {
    Path root1 = Files.createDirectories(dir.resolve("cas_hub1"));
    Path root2 = Files.createDirectories(dir.resolve("cas_hub2"));
    ZenithPillarHub hub1 = ZenithPillarHub.create(root1);
    ZenithPillarHub hub2 = ZenithPillarHub.create(root2);
    try {
      hub1.detachIfActive();
      List<Map<String, Object>> activeAfterHub1Detach = ZenithPillarHub.activeStatusRows();
      check(activeAfterHub1Detach.size() == 23,
          "Detaching stale hub1 must not clear hub2 active slot");
      hub1.prewarmThread().join(5_000L);
      check(!hub1.prewarmThread().isAlive(),
          "hub1 prewarm thread must terminate after detachIfActive");
    } finally {
      hub2.detachIfActive();
    }
    hub2.prewarmThread().join(5_000L);
    check(!hub2.prewarmThread().isAlive(),
        "hub2 prewarm thread must terminate after detachIfActive");
    check(ZenithPillarHub.activeStatusRows().isEmpty(),
        "Active slot must be empty after active hub2 detaches");
  }

  private static Map<String, Object> findPillar(List<Map<String, Object>> rows, String pillarId) {
    for (Map<String, Object> row : rows) {
      if (pillarId.equals(row.get("pillar"))) {
        return row;
      }
    }
    throw new AssertionError("Pillar row not found: " + pillarId);
  }

  private static void writeCrossLevelXml(Path path) throws Exception {
    StringBuilder xml = new StringBuilder();
    xml.append("<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n");
    xml.append("<Root><StageCorrectSettingList>\n");
    for (int level = CrossLevelBalanceEngine.MIN_LEVEL;
        level <= CrossLevelBalanceEngine.MAX_LEVEL;
        level++) {
      xml.append("<item><key value=\"").append(level).append("\"/><value>");
      for (String field : CURVE_FIELDS) {
        xml.append("<item><key value=\"").append(field)
            .append("\"/><value value=\"").append(level * 10.0).append("\"/></item>");
      }
      xml.append("</value></item>\n");
    }
    xml.append("</StageCorrectSettingList></Root>\n");
    Files.writeString(path, xml.toString());
  }

  private static void writeRoleCombatXml(Path path) throws Exception {
    Files.writeString(path, """
        <?xml version="1.0" encoding="UTF-8"?>
        <Root>
          <RoleCombatInfo>
            <item>
              <Id value="Boss_Test"/>
              <Role>
                <item><key value="WARRIOR"/><value value="Skill_Slash"/></item>
              </Role>
            </item>
          </RoleCombatInfo>
        </Root>
        """);
  }

  private static void writeReturneeXml(Path path) throws Exception {
    Files.writeString(path, """
        <?xml version="1.0" encoding="UTF-8"?>
        <ReturneeInfo>
          <IsEnableReturneeSystem value="true"/>
          <ExpBonusRateForReturnee value="1.5"/>
          <RewardItemCountForReturnee value="2"/>
          <ReturneeGradeInfos>
            <item>
              <value>
                <Id value="1"/>
                <ReturneePeriod value="14"/>
                <ReturneePreferentialDate value="30"/>
                <ReturneeGift value="Gift_Returnee_Box"/>
                <ReturneeGiftValue value="1"/>
              </value>
            </item>
          </ReturneeGradeInfos>
        </ReturneeInfo>
        """);
  }

  private static void check(boolean cond, String msg) {
    if (!cond) {
      throw new AssertionError("FAIL: " + msg);
    }
  }

  private static void deleteTree(Path root) throws Exception {
    if (!Files.exists(root)) {
      return;
    }
    try (var walk = Files.walk(root)) {
      var paths = walk.sorted((a, b) -> b.compareTo(a)).toList();
      for (Path p : paths) {
        Files.deleteIfExists(p);
      }
    }
  }
}
