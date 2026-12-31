// 【模块职责】回归验证攻略校验器在跨阶段套装件数统计时严格复核已穿装备的等级上限。
// 【上下游】使用隔离临时 SQLite 构造 StockBuildCatalog 与 CommunityBuildGuideService，不触碰线上库或原表文件。
// 【不变量】过期低级装备在后续更高等级阶段绝不计入有效套装件数；合法高上限装备及同部位替换仍可正常凑套。
// 【修改指南】验证入口为本类 main()，退出码 0 表示过期凑套拦截与合法跨阶段凑套断言全绿。
package org.jfzr.zenith;

import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.sql.Connection;
import java.sql.DriverManager;
import java.util.HexFormat;
import org.jfzr.feature.zenith.CommunityBuildGuideService;
import org.jfzr.feature.zenith.guides.StockBuildCatalog;

public final class L031GuideSecurityRegressionTest {
  private static final int CATALOG_APP_ID = 0x50313842;

  private static void check(boolean cond, String msg) {
    if (!cond) {
      throw new AssertionError("FAIL: " + msg);
    }
  }

  public static void main(String[] args) throws Exception {
    Path tempDir = Files.createTempDirectory("l031_guide_sec_reg_");
    try {
      verifyExpiredCrossStageSetRejected(tempDir);
      verifyValidHighMaxLevelCrossStageSetAccepted(tempDir);
      verifyBoundaryAndSameSlotReplacement(tempDir);
      System.out.println("L031_GUIDE_SECURITY_REGRESSION_PASSED");
    } finally {
      deleteTree(tempDir);
    }
  }

  private static void verifyExpiredCrossStageSetRejected(Path dir) throws Exception {
    Path catalogPath = dir.resolve("catalog_expired.sqlite");
    String sha = createCatalog(catalogPath, 30);
    Path shelfPath = dir.resolve("shelf_expired.sqlite");
    try (var catalog = new StockBuildCatalog(catalogPath, sha);
        var svc = new CommunityBuildGuideService(catalog, shelfPath)) {
      String guide = crossStageGuide("WARRIOR", "Expired Set Attempt", "Low_Sword", "High_Armor");
      try {
        svc.save("WARRIOR", guide);
        throw new AssertionError("Expected IllegalArgumentException for expired Low_Sword(1-30) at stage 70");
      } catch (IllegalArgumentException expected) {
        check(
            expected.getMessage() != null
                && expected.getMessage().contains("no original set threshold reached by distinct worn parts"),
            "Unexpected rejection message: " + expected.getMessage());
      }
      check(svc.list("WARRIOR").isEmpty(), "Rejected guide must not be persisted");
    }
    System.out.println("[PASS] Expired Low_Sword(1-30) + High_Armor(60-70) rejected for 2-piece CrossStageSet");
  }

  private static void verifyValidHighMaxLevelCrossStageSetAccepted(Path dir) throws Exception {
    Path catalogPath = dir.resolve("catalog_valid70.sqlite");
    String sha = createCatalog(catalogPath, 70);
    Path shelfPath = dir.resolve("shelf_valid70.sqlite");
    try (var catalog = new StockBuildCatalog(catalogPath, sha);
        var svc = new CommunityBuildGuideService(catalog, shelfPath)) {
      String guide = crossStageGuide("WARRIOR", "Valid Cross Stage 70", "Low_Sword", "High_Armor");
      String id = svc.save("WARRIOR", guide);
      check(id != null && !id.isBlank(), "Expected non-blank guide id when weapon max_level == 70");
    }

    Path catalogPath80 = dir.resolve("catalog_valid80.sqlite");
    String sha80 = createCatalog(catalogPath80, 80);
    Path shelfPath80 = dir.resolve("shelf_valid80.sqlite");
    try (var catalog = new StockBuildCatalog(catalogPath80, sha80);
        var svc = new CommunityBuildGuideService(catalog, shelfPath80)) {
      String guide = crossStageGuide("WARRIOR", "Valid Cross Stage 80", "Low_Sword", "High_Armor");
      String id = svc.save("WARRIOR", guide);
      check(id != null && !id.isBlank(), "Expected non-blank guide id when weapon max_level == 80");
    }
    System.out.println("[PASS] Weapon with max_level >= 70 + High_Armor(60-70) accepted for 2-piece CrossStageSet");
  }

  private static void verifyBoundaryAndSameSlotReplacement(Path dir) throws Exception {
    Path catalogPath = dir.resolve("catalog_boundary69.sqlite");
    String sha = createCatalog(catalogPath, 69);
    Path shelfPath = dir.resolve("shelf_boundary69.sqlite");
    try (var catalog = new StockBuildCatalog(catalogPath, sha);
        var svc = new CommunityBuildGuideService(catalog, shelfPath)) {
      String expiredAt69 = crossStageGuide("WARRIOR", "Boundary 69 Rejected", "Low_Sword", "High_Armor");
      try {
        svc.save("WARRIOR", expiredAt69);
        throw new AssertionError("Expected rejection when weapon max_level == 69 at stage 70");
      } catch (IllegalArgumentException expected) {
        check(
            expected.getMessage() != null
                && expected.getMessage().contains("no original set threshold reached by distinct worn parts"),
            "Unexpected boundary rejection message: " + expected.getMessage());
      }

      String replacedInStage3 =
          "[1,\"WARRIOR\",\"Same Slot Replaced\",["
              + "[15,[[\"DoubleSlash\",1]],[\"Low_Sword\"],[],[]],"
              + "[50,[[\"DoubleSlash\",2]],[],[],[]],"
              + "[70,[[\"DoubleSlash\",3]],[\"High_Sword\",\"High_Armor\"],[],[\"CrossStageSet\"]]"
              + "]]";
      String id = svc.save("WARRIOR", replacedInStage3);
      check(id != null && !id.isBlank(), "Replacing expired weapon in stage 3 must satisfy 2-piece set");
    }
    System.out.println("[PASS] Boundary max_level=69 rejected and same-slot replacement in stage 3 accepted");
  }

  private static String createCatalog(Path file, int lowSwordMaxLevel) throws Exception {
    try (Connection conn = DriverManager.getConnection("jdbc:sqlite:" + file.toAbsolutePath());
        var st = conn.createStatement()) {
      st.execute("PRAGMA application_id=" + CATALOG_APP_ID);
      st.execute("PRAGMA user_version=1");
      st.execute("CREATE TABLE native_class(id TEXT)");
      st.execute("INSERT INTO native_class VALUES('WARRIOR')");
      st.execute(
          "CREATE TABLE skill(id TEXT,src TEXT,owner TEXT,min_level INTEGER,max_rank INTEGER,"
              + "learn_interval INTEGER,hits INTEGER,power_rate REAL,cooldown REAL)");
      st.execute("INSERT INTO skill VALUES('DoubleSlash','s1','WARRIOR',1,10,2,1,1.5,3.0)");
      st.execute("CREATE TABLE usable(id TEXT,src TEXT,class_id TEXT)");
      st.execute("INSERT INTO usable VALUES('DoubleSlash','s1','WARRIOR')");
      st.execute("CREATE TABLE prerequisite(id TEXT,src TEXT,prior TEXT,rank INTEGER)");
      st.execute("CREATE TABLE item(id TEXT,part TEXT,category TEXT,min_level INTEGER,max_level INTEGER)");
      st.execute("INSERT INTO item VALUES('Low_Sword','WEAPON','SWORD',1," + lowSwordMaxLevel + ")");
      st.execute("INSERT INTO item VALUES('High_Sword','WEAPON','SWORD',60,70)");
      st.execute("INSERT INTO item VALUES('High_Armor','ARMOR','PLATE',60,70)");
      st.execute("CREATE TABLE class_link(class_id TEXT,kind TEXT,target TEXT)");
      st.execute("INSERT INTO class_link VALUES('WARRIOR','category','SWORD')");
      st.execute("INSERT INTO class_link VALUES('WARRIOR','category','PLATE')");
      st.execute("CREATE TABLE imprint(id TEXT,target_class TEXT,target_skill TEXT)");
      st.execute("CREATE TABLE native_set(id TEXT,src TEXT)");
      st.execute("INSERT INTO native_set VALUES('CrossStageSet','set_src')");
      st.execute("CREATE TABLE set_member(set_id TEXT,src TEXT,item_id TEXT)");
      st.execute("INSERT INTO set_member VALUES('CrossStageSet','set_src','Low_Sword')");
      st.execute("INSERT INTO set_member VALUES('CrossStageSet','set_src','High_Sword')");
      st.execute("INSERT INTO set_member VALUES('CrossStageSet','set_src','High_Armor')");
      st.execute("CREATE TABLE set_threshold(set_id TEXT,src TEXT,pieces INTEGER)");
      st.execute("INSERT INTO set_threshold VALUES('CrossStageSet','set_src',2)");
      st.execute("CREATE TABLE preset(role TEXT,card TEXT)");
    }
    byte[] raw = Files.readAllBytes(file);
    return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(raw));
  }

  private static String crossStageGuide(String role, String title, String stage1Item, String stage3Item) {
    return "[1,\""
        + role
        + "\",\""
        + title
        + "\",["
        + "[15,[[\"DoubleSlash\",1]],[\""
        + stage1Item
        + "\"],[],[]],"
        + "[50,[[\"DoubleSlash\",2]],[],[],[]],"
        + "[70,[[\"DoubleSlash\",3]],[\""
        + stage3Item
        + "\"],[],[\"CrossStageSet\"]]"
        + "]]";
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
