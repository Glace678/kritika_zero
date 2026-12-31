// 【模块职责】回归验证攻略点赞唯一真相源、单职业配额上限与角色 ID 入口鉴权。
// 【上下游】使用临时 SQLite 目录与迷你攻略索引验证 CommunityBuildGuideService 与 CharacterBuildGuides。
// 【不变量】严禁触碰真实存档目录；验证完成后清理临时文件与系统属性。
// 【修改指南】新增安全或配额边界时补充独立断言，不放宽已有拒绝条件。
package org.jfzr.zenith;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.sql.Connection;
import java.sql.DriverManager;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import org.jfzr.data.dao.CharacterDao;
import org.jfzr.data.dao.EquipmentSnapshot;
import org.jfzr.feature.zenith.CommunityBuildGuideService;
import org.jfzr.feature.zenith.guides.CharacterBuildGuides;
import org.jfzr.feature.zenith.guides.StockBuildCatalog;

public final class L031GuideSecurityRegressionTest_PR847 {
  public static void main(String[] args) throws Exception {
    Path dir = Files.createTempDirectory("l031-guide-security-");
    try {
      Path catalogPath = dir.resolve("catalog.sqlite");
      String sha = createMiniCatalog(catalogPath);
      verifyUnifiedLikeTruthSource(dir, catalogPath, sha);
      verifyCharacterBrowseLikeRouting(dir, catalogPath, sha);
      verifyPerRoleQuotaAndIdempotentReimport(dir, catalogPath, sha);
      verifyOwnerIdGuard(dir);
      System.out.println("L031_GUIDE_SECURITY_REGRESSION_PASSED");
    } finally {
      deleteTree(dir);
    }
  }

  private static void verifyUnifiedLikeTruthSource(Path dir, Path catalogPath, String sha)
      throws Exception {
    Path shelfPath = dir.resolve("likes-truth.sqlite");
    try (var catalog = new StockBuildCatalog(catalogPath, sha);
        var svc = new CommunityBuildGuideService(catalog, shelfPath)) {
      svc.ensureReference("WARRIOR");
      String id = svc.save("WARRIOR", guideJson("WARRIOR", "Truth Source Guide"));

      // Case 1: legacy like(true) -> toggleLike(1001L, true) -> toggleLike(1001L, false)
      check(svc.like("WARRIOR", id, true), "legacy like(true) must return true");
      var afterToggleOn = svc.toggleLike("WARRIOR", id, 1001L, true, 1000L);
      check(
          afterToggleOn.likeCount() == 1 && afterToggleOn.likedByActor(),
          "like(true) followed by toggleLike(1001L, true) must not inflate to 2, got "
              + afterToggleOn.likeCount());
      checkListedLikeCount(svc.list("WARRIOR"), id, 1);

      var afterToggleOff = svc.toggleLike("WARRIOR", id, 1001L, false, 2000L);
      check(
          afterToggleOff.likeCount() == 0 && !afterToggleOff.likedByActor(),
          "toggleLike(1001L, false) must drop count to 0 without ghost residual, got "
              + afterToggleOff.likeCount());
      checkListedLikeCount(svc.list("WARRIOR"), id, 0);

      // Case 2: toggleLike(1001L, true) -> legacy like(true) -> toggleLike(1001L, false)
      var t1 = svc.toggleLike("WARRIOR", id, 1001L, true, 3000L);
      check(t1.likeCount() == 1, "initial toggleLike should set count to 1");
      svc.like("WARRIOR", id, true);
      var summary = svc.reactionSummary("WARRIOR", id, 1001L);
      check(
          summary.likeCount() == 1,
          "legacy like(true) after toggleLike must not add ghost actor_id=0");
      var tOff = svc.toggleLike("WARRIOR", id, 1001L, false, 4000L);
      check(tOff.likeCount() == 0, "unliking actor 1001 must return count to 0");
      checkListedLikeCount(svc.list("WARRIOR"), id, 0);

      // Case 3: legacy like(true) -> direct toggleLike(1001L, false)
      svc.like("WARRIOR", id, true);
      var directOff = svc.toggleLike("WARRIOR", id, 1001L, false, 5000L);
      check(directOff.likeCount() == 0, "direct toggleLike(false) must clear legacy actor_id=0");
      checkListedLikeCount(svc.list("WARRIOR"), id, 0);

      // Case 4: multi-actor counts stay accurate
      svc.toggleLike("WARRIOR", id, 1001L, true, 6000L);
      svc.toggleLike("WARRIOR", id, 1002L, true, 6001L);
      checkListedLikeCount(svc.list("WARRIOR"), id, 2);
      var afterOneOff = svc.toggleLike("WARRIOR", id, 1001L, false, 6002L);
      check(afterOneOff.likeCount() == 1, "removing one of two actors must leave count 1");
      var afterAllOff = svc.toggleLike("WARRIOR", id, 1002L, false, 6003L);
      check(afterAllOff.likeCount() == 0, "removing last actor must leave count 0");
    }
    System.out.println("[PASS] Unified like truth source without actor_id=0 inflation");
  }

  private static void verifyCharacterBrowseLikeRouting(Path dir, Path catalogPath, String sha)
      throws Exception {
    Path shelfPath = dir.resolve("character-1001.sqlite");
    CharacterDao.Character owner = dummyCharacter(1001L);
    Method browse =
        CharacterBuildGuides.class.getDeclaredMethod(
            "browse",
            CommunityBuildGuideService.class,
            String.class,
            String.class,
            String.class,
            CharacterDao.Character.class,
            EquipmentSnapshot.class);
    browse.setAccessible(true);

    String id;
    try (var catalog = new StockBuildCatalog(catalogPath, sha);
        var svc = new CommunityBuildGuideService(catalog, shelfPath)) {
      svc.ensureReference("WARRIOR");
      id = svc.save("WARRIOR", guideJson("WARRIOR", "In-Game Like Guide"));

      browse.invoke(null, svc, "WARRIOR", "like", id, owner, null);
      browse.invoke(null, svc, "WARRIOR", "like", id, owner, null);
      var summary = svc.reactionSummary("WARRIOR", id, 1001L);
      check(
          summary.likeCount() == 1 && summary.likedByActor(),
          "repeated /build like via CharacterBuildGuides must stay idempotent at 1");
      checkListedLikeCount(svc.list("WARRIOR"), id, 1);

      browse.invoke(null, svc, "WARRIOR", "unlike", id, owner, null);
      var afterUnlike = svc.reactionSummary("WARRIOR", id, 1001L);
      check(
          afterUnlike.likeCount() == 0 && !afterUnlike.likedByActor(),
          "/build unlike via CharacterBuildGuides must drop count to 0");
      checkListedLikeCount(svc.list("WARRIOR"), id, 0);
    }

    try (Connection conn = DriverManager.getConnection("jdbc:sqlite:" + shelfPath.toAbsolutePath());
        var st = conn.createStatement();
        var rs = st.executeQuery("SELECT COUNT(*) FROM p18_build_likes WHERE actor_id=0")) {
      check(rs.next() && rs.getInt(1) == 0, "in-game /build like must never write actor_id=0");
    }
    System.out.println("[PASS] CharacterBuildGuides /build like/unlike routes via owner.id()");
  }

  private static void verifyPerRoleQuotaAndIdempotentReimport(
      Path dir, Path catalogPath, String sha) throws Exception {
    Path shelfPath = dir.resolve("quota-shelf.sqlite");
    try (var catalog = new StockBuildCatalog(catalogPath, sha);
        var svc = new CommunityBuildGuideService(catalog, shelfPath)) {
      svc.ensureReference("WARRIOR");
      String firstId = null;
      String firstJson = null;
      for (int i = 1; i <= CommunityBuildGuideService.MAX_GUIDES_PER_ROLE; i++) {
        String json = guideJson("WARRIOR", "Custom Guide #" + i);
        String savedId = svc.save("WARRIOR", json);
        if (i == 1) {
          firstId = savedId;
          firstJson = json;
        }
      }
      check(
          svc.list("WARRIOR").size() == CommunityBuildGuideService.MAX_GUIDES_PER_ROLE + 1,
          "stock + MAX_GUIDES_PER_ROLE guides must be stored");

      String overflowJson =
          guideJson("WARRIOR", "Custom Guide #" + (CommunityBuildGuideService.MAX_GUIDES_PER_ROLE + 1));
      checkThrows(
          IllegalArgumentException.class,
          () -> svc.save("WARRIOR", overflowJson),
          "saving guide beyond MAX_GUIDES_PER_ROLE must throw IllegalArgumentException");

      // Re-saving and re-importing existing guide #1 must remain idempotent
      String resaved = svc.save("WARRIOR", firstJson);
      check(firstId.equals(resaved), "re-saving existing guide at quota must return original ID");
      String exported = svc.export("WARRIOR", firstId);
      String reimported = svc.importCode("WARRIOR", exported);
      check(firstId.equals(reimported), "re-importing existing guide at quota must return original ID");

      // Built-in stock reference remains idempotent at quota
      check("stock".equals(svc.ensureReference("WARRIOR")), "ensureReference must stay idempotent");

      // Separate role has independent quota
      svc.ensureReference("THIEF");
      String thiefId = svc.save("THIEF", guideJson("THIEF", "Thief Guide #1"));
      check(thiefId != null && !thiefId.isBlank(), "other role must have independent quota");
    }
    System.out.println("[PASS] Per-role guide quota enforcement and idempotent re-import");
  }

  private static void verifyOwnerIdGuard(Path dir) throws Exception {
    Path shelvesDir = Files.createDirectories(dir.resolve("shelves"));
    String prevShelves = System.getProperty("jfzr.guide.shelves");
    System.setProperty("jfzr.guide.shelves", shelvesDir.toString());
    try (var guides = new CharacterBuildGuides(null)) {
      AtomicBoolean replied = new AtomicBoolean(false);
      check(
          !guides.submit(null, null, "/build list", lines -> replied.set(true)),
          "submit(null owner) must return false");
      check(
          !guides.submit(dummyCharacter(0L), null, "/build list", lines -> replied.set(true)),
          "submit(owner.id()==0) must return false");
      check(
          !guides.submit(dummyCharacter(-5L), null, "/build list", lines -> replied.set(true)),
          "submit(owner.id()<0) must return false");
      check(!replied.get(), "rejected submit must not invoke reply callback");

      Method command =
          CharacterBuildGuides.class.getDeclaredMethod(
              "command", CharacterDao.Character.class, EquipmentSnapshot.class, String.class);
      command.setAccessible(true);
      for (CharacterDao.Character bad :
          new CharacterDao.Character[] {null, dummyCharacter(0L), dummyCharacter(-5L)}) {
        checkInvocationThrowsIllegalArgument(
            () -> command.invoke(guides, bad, null, "/build list"),
            "command() must reject invalid owner " + (bad == null ? "null" : bad.id()));
      }

      check(
          !Files.exists(shelvesDir.resolve("character-0.sqlite"))
              && !Files.exists(shelvesDir.resolve("character--5.sqlite")),
          "invalid owner IDs must not create character-0.sqlite or negative shelf files");
    } finally {
      if (prevShelves == null) {
        System.clearProperty("jfzr.guide.shelves");
      } else {
        System.setProperty("jfzr.guide.shelves", prevShelves);
      }
    }
    System.out.println("[PASS] CharacterBuildGuides owner != null && owner.id() > 0 guard");
  }

  private static CharacterDao.Character dummyCharacter(long id) {
    return new CharacterDao.Character(
        id, 1L, 0, "TestHero", 1, 70, 0L, 0L, 0L, new int[7], new int[7]);
  }

  private static void checkListedLikeCount(
      List<Map<String, Object>> rows, String id, int expected) {
    for (var row : rows) {
      if (id.equals(row.get("id"))) {
        int likeCount = ((Number) row.get("like_count")).intValue();
        int liked = ((Number) row.get("liked")).intValue();
        check(
            likeCount == expected && liked == expected,
            "expected like_count=" + expected + " and liked=" + expected
                + " for " + id + ", got like_count=" + likeCount + " liked=" + liked);
        return;
      }
    }
    throw new AssertionError("guide not found in list: " + id);
  }

  @FunctionalInterface
  private interface ThrowingRunnable {
    void run() throws Exception;
  }

  private static void checkThrows(
      Class<? extends Throwable> expected, ThrowingRunnable action, String message) {
    try {
      action.run();
    } catch (Throwable t) {
      if (expected.isInstance(t)) {
        return;
      }
      throw new AssertionError(message + " (got " + t.getClass().getName() + ")", t);
    }
    throw new AssertionError(message + " (no exception thrown)");
  }

  private static void checkInvocationThrowsIllegalArgument(
      ThrowingRunnable action, String message) {
    try {
      action.run();
    } catch (InvocationTargetException e) {
      if (e.getCause() instanceof IllegalArgumentException) {
        return;
      }
      throw new AssertionError(message + " (cause=" + e.getCause() + ")", e);
    } catch (Throwable t) {
      throw new AssertionError(message + " (unexpected " + t + ")", t);
    }
    throw new AssertionError(message + " (no exception thrown)");
  }

  private static void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError(message);
    }
  }

  private static String createMiniCatalog(Path file) throws Exception {
    try (Connection conn = DriverManager.getConnection("jdbc:sqlite:" + file.toAbsolutePath());
        var st = conn.createStatement()) {
      st.execute("PRAGMA application_id=" + 0x50313842);
      st.execute("PRAGMA user_version=1");
      st.execute("CREATE TABLE native_class(id TEXT)");
      st.execute("INSERT INTO native_class VALUES('WARRIOR'),('THIEF')");
      st.execute(
          "CREATE TABLE skill(id TEXT,src TEXT,owner TEXT,min_level INTEGER,max_rank INTEGER,"
              + "learn_interval INTEGER,hits INTEGER,power_rate REAL,cooldown REAL)");
      st.execute("INSERT INTO skill VALUES('DoubleSlash','s1','WARRIOR',1,10,2,1,1.5,3.0)");
      st.execute("INSERT INTO skill VALUES('QuickCut','s2','THIEF',1,10,2,1,1.2,2.0)");
      st.execute("CREATE TABLE usable(id TEXT,src TEXT,class_id TEXT)");
      st.execute("INSERT INTO usable VALUES('DoubleSlash','s1','WARRIOR')");
      st.execute("INSERT INTO usable VALUES('QuickCut','s2','THIEF')");
      st.execute("CREATE TABLE prerequisite(id TEXT,src TEXT,prior TEXT,rank INTEGER)");
      st.execute(
          "CREATE TABLE item(id TEXT,part TEXT,category TEXT,min_level INTEGER,max_level INTEGER)");
      st.execute("INSERT INTO item VALUES('Default_Equip_SWORD','WEAPON','SWORD',1,70)");
      st.execute("INSERT INTO item VALUES('Default_Equip_KNIFE','WEAPON','KNIFE',1,70)");
      st.execute("CREATE TABLE class_link(class_id TEXT,kind TEXT,target TEXT)");
      st.execute("INSERT INTO class_link VALUES('WARRIOR','category','SWORD')");
      st.execute("INSERT INTO class_link VALUES('THIEF','category','KNIFE')");
      st.execute("CREATE TABLE imprint(id TEXT,target_class TEXT,target_skill TEXT)");
      st.execute("CREATE TABLE native_set(id TEXT,src TEXT)");
      st.execute("CREATE TABLE set_member(set_id TEXT,src TEXT,item_id TEXT)");
      st.execute("CREATE TABLE set_threshold(set_id TEXT,src TEXT,pieces INTEGER)");
      st.execute("CREATE TABLE preset(role TEXT,card TEXT)");
      st.execute(
          "INSERT INTO preset VALUES('WARRIOR','" + guideJson("WARRIOR", "Stock Warrior") + "')");
      st.execute(
          "INSERT INTO preset VALUES('THIEF','" + guideJson("THIEF", "Stock Thief") + "')");
    }
    byte[] raw = Files.readAllBytes(file);
    return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(raw));
  }

  private static String guideJson(String role, String title) {
    String skill = "THIEF".equals(role) ? "QuickCut" : "DoubleSlash";
    String item = "THIEF".equals(role) ? "Default_Equip_KNIFE" : "Default_Equip_SWORD";
    return "[1,\""
        + role
        + "\",\""
        + title
        + "\",["
        + "[15,[[\""
        + skill
        + "\",1]],[\""
        + item
        + "\"],[],[]],"
        + "[50,[[\""
        + skill
        + "\",2]],[\""
        + item
        + "\"],[],[]],"
        + "[70,[[\""
        + skill
        + "\",3]],[\""
        + item
        + "\"],[],[]]"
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
