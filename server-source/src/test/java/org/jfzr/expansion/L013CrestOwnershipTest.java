// 【模块职责】验证账号共享纹章解锁与角色独享强化(0x2267)/成长(0xAA10)/重置(0x70E6)的归属一致性与隔离。
// 【上游入口与下游输出】直接调用 L013CrestOwnershipResolver、L013CrestProgressionService 与 L013ScopedPassiveCache。
// 【线程模型与不变量】使用临时目录与隔离 SQLite 库，验证跨角色共享解锁、同账号进阶隔离、跨账号拒绝与旧库降级。
// 【安全修改指南（供人类与轻量 AI 阅读）】运行前先执行 JAVA_TOOL_OPTIONS=-Xmx2g python3 server-source/build.py。
package org.jfzr.expansion;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.Map;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;
import org.jfzr.expansion.l013.L013CrestOwnershipResolver;
import org.jfzr.expansion.l013.L013CrestOwnershipResolver.CharacterCrestProgress;
import org.jfzr.expansion.l013.L013CrestOwnershipResolver.OwnershipDecision;
import org.jfzr.expansion.l013.L013CrestOwnershipResolver.Source;
import org.jfzr.expansion.l013.L013CrestProgressionService;
import org.jfzr.expansion.l013.L013CrestProgressionService.ProgressionResult;
import org.jfzr.expansion.l013.L013PartialCrestSnapshotBuilder;
import org.jfzr.expansion.l013.L013PartialCrestSnapshotBuilder.CrestInfo;
import org.jfzr.expansion.l013.L013ScopedPassiveCache;

public final class L013CrestOwnershipTest {
  private static int assertions;

  private L013CrestOwnershipTest() {}

  public static void main(String[] args) throws Exception {
    Path tempDir = Files.createTempDirectory("l013-crest-ownership-");
    try {
      verifyAltCharacterProgression(tempDir.resolve("ownership.db"));
      verifyLegacySchemaFallback(tempDir.resolve("legacy.db"));
      System.out.println("PASS L013CrestOwnershipTest (" + assertions + " assertions)");
    } finally {
      deleteTree(tempDir);
    }
  }

  private static void verifyAltCharacterProgression(Path dbPath) throws Exception {
    SoloBalance solo = new SoloBalance(true, 0, 0, 0, 1, 150, 0);
    L013ScopedPassiveCache cache = new L013ScopedPassiveCache();
    try (Database db = new Database(dbPath.toString(), solo)) {
      setupAccountSchema(db);
      L013CrestProgressionService.ensureSchema(db);

      // 角色 101 登记纹章 crest_north 到账号权威表 p4_account_collection，角色 102 无 p9_traits 行
      OwnershipDecision mainDecision = L013CrestOwnershipResolver.resolve(db, 101L, "crest_north");
      OwnershipDecision altDecision = L013CrestOwnershipResolver.resolve(db, 102L, "crest_north");
      check(mainDecision.allowed() && mainDecision.source() == Source.ACCOUNT_COLLECTION,
          "char 101 unlocked via account collection");
      check(altDecision.allowed() && altDecision.accountId() == 1L
              && altDecision.source() == Source.ACCOUNT_COLLECTION,
          "alt char 102 shares account unlock for crest_north");

      long initialMainEpoch = cache.characterEpoch(1L, 101L);
      long initialAltEpoch = cache.characterEpoch(1L, 102L);
      long initialAccountEpoch = cache.accountEpoch(1L);

      // 角色 102 执行 0x2267 强化与 0xAA10 成长
      ProgressionResult enhance1 =
          L013CrestProgressionService.enhanceCrest(db, 102L, "crest_north", 3, cache);
      check(enhance1.opcode() == L013CrestProgressionService.OPCODE_ENHANCE_CREST
              && enhance1.newLevel() == 3,
          "alt char 102 0x2267 first enhance persisted");
      ProgressionResult enhance2 =
          L013CrestProgressionService.enhanceCrest(db, 102L, "crest_north", 2, cache);
      check(enhance2.newLevel() == 5, "alt char 102 0x2267 cumulative enhance = 5");

      ProgressionResult growth1 =
          L013CrestProgressionService.growCrest(db, 102L, "crest_north", 1, 4, cache);
      check(growth1.opcode() == L013CrestProgressionService.OPCODE_GROWTH_CREST
              && growth1.newLevel() == 4,
          "alt char 102 0xAA10 first growth persisted");
      ProgressionResult growth2 =
          L013CrestProgressionService.growCrest(db, 102L, "crest_north", 2, 6, cache);
      check(growth2.newLevel() == 10, "alt char 102 0xAA10 cumulative growth = 10");

      // 验证持久层：账号级 l013_crest_advancement 唯一事实来源与同账号 p9_traits 镜像同步一致
      check(readTrait(db, 102L, "enhance:crest_north") == 5, "db persist enhance=5 for char 102");
      check(readTrait(db, 102L, "growth:crest_north") == 10, "db persist growth=10 for char 102");
      check(readTrait(db, 101L, "enhance:crest_north") == 5, "char 101 enhance synced with account");
      check(readTrait(db, 101L, "growth:crest_north") == 10, "char 101 growth synced with account");

      CrestInfo mainSnapBeforeReset =
          L013PartialCrestSnapshotBuilder.loadCrestInfos(db, 1L, 101L).get(0);
      CrestInfo altSnapBeforeReset =
          L013PartialCrestSnapshotBuilder.loadCrestInfos(db, 1L, 102L).get(0);
      check(
          mainSnapBeforeReset.enhanceLevel() == 5
              && mainSnapBeforeReset.growthStage() == 10
              && altSnapBeforeReset.enhanceLevel() == 5
              && altSnapBeforeReset.growthStage() == 10,
          "main and alt 0xA78D crest infos match account enhance=5 growth=10");

      // 验证角色层版本戳仅递增操作角色 102，不影响账号层
      check(cache.characterEpoch(1L, 102L) == initialAltEpoch + 4, "alt charEpoch bumped 4 times");
      check(cache.characterEpoch(1L, 101L) == initialMainEpoch, "main charEpoch unchanged");
      check(cache.accountEpoch(1L) == initialAccountEpoch, "accountEpoch unchanged");

      // 验证 0x70E6 重置成长清空同账号全角色 growth，保留 enhance
      ProgressionResult reset =
          L013CrestProgressionService.resetCrestGrowth(db, 102L, "crest_north", cache);
      check(reset.opcode() == L013CrestProgressionService.OPCODE_GROWTH_RESET_CREST
              && reset.delta() == 1 && reset.newLevel() == 0,
          "alt char 102 0x70E6 growth reset succeeded");
      check(readTrait(db, 102L, "growth:crest_north") == 0, "char 102 growth cleared after 0x70E6");
      check(readTrait(db, 101L, "growth:crest_north") == 0, "char 101 growth cleared after 0x70E6");
      check(readTrait(db, 102L, "enhance:crest_north") == 5, "char 102 enhance preserved after 0x70E6");
      check(readTrait(db, 101L, "enhance:crest_north") == 5, "char 101 enhance preserved after 0x70E6");
      CrestInfo mainSnapAfterReset =
          L013PartialCrestSnapshotBuilder.loadCrestInfos(db, 1L, 101L).get(0);
      check(
          mainSnapAfterReset.enhanceLevel() == 5 && mainSnapAfterReset.growthStage() == 0,
          "char 101 snapshot growth=0 enhance=5 after char 102 reset");

      verifyReadOnlyProgressionAndRejections(db, cache);
    }
  }

  private static void verifyReadOnlyProgressionAndRejections(
      Database db, L013ScopedPassiveCache cache) throws Exception {
    try (Connection conn = db.open()) {
      Map<String, CharacterCrestProgress> altProgress =
          L013CrestOwnershipResolver.readCharacterProgression(conn, 1L, 102L);
      check(altProgress.size() == 1 && altProgress.get("crest_north").enhanceLevel() == 5
              && altProgress.get("crest_north").growthLevel() == 0,
          "readCharacterProgression reflects persisted state");
    }

    // 跨账号角色 201 必须被拒绝且零脏写
    expectRejected(
        () -> L013CrestProgressionService.enhanceCrest(db, 201L, "crest_north", 2, cache),
        "cross-account char 201 enhance rejected");
    expectRejected(
        () -> L013CrestProgressionService.growCrest(db, 201L, "crest_north", 0, 3, cache),
        "cross-account char 201 growth rejected");
    expectRejected(
        () -> L013CrestProgressionService.resetCrestGrowth(db, 201L, "crest_north", cache),
        "cross-account char 201 reset rejected");
    check(readTrait(db, 201L, "enhance:crest_north") == 0, "zero dirty enhance for char 201");
    check(readTrait(db, 201L, "growth:crest_north") == 0, "zero dirty growth for char 201");

    // 同账号未解锁纹章与非法参数必须被拒绝
    expectRejected(
        () -> L013CrestProgressionService.enhanceCrest(db, 102L, "crest_unowned", 1, cache),
        "unowned crest rejected");
    expectRejected(
        () -> L013CrestProgressionService.enhanceCrest(db, 102L, "crest_north", 0, cache),
        "non-positive enhance count rejected");
    expectRejected(
        () -> L013CrestProgressionService.growCrest(db, 102L, "crest_north", 4, 1, cache),
        "out-of-range growth tier rejected");
    expectRejected(
        () -> L013CrestProgressionService.growCrest(db, 102L, "crest_north", 1, 11, cache),
        "out-of-range growth amount rejected");
  }

  private static void verifyLegacySchemaFallback(Path dbPath) throws Exception {
    SoloBalance solo = new SoloBalance(true, 0, 0, 0, 1, 150, 0);
    try (Database db = new Database(dbPath.toString(), solo);
        Connection conn = db.open();
        Statement st = conn.createStatement()) {
      st.execute("CREATE TABLE game_character(id INTEGER PRIMARY KEY, account_id INTEGER)");
      st.execute("INSERT INTO game_character VALUES(101, 1), (102, 1)");
      st.execute("CREATE TABLE p9_traits(owner INTEGER, k TEXT, v INTEGER NOT NULL CHECK(v>=0),"
          + " PRIMARY KEY(owner, k))");
      st.execute("INSERT INTO p9_traits VALUES(101, 'crest:legacy_c', 1)");

      OwnershipDecision owner = L013CrestOwnershipResolver.resolve(conn, 101L, "legacy_c");
      OwnershipDecision alt = L013CrestOwnershipResolver.resolve(conn, 102L, "legacy_c");
      check(owner.allowed() && owner.source() == Source.LEGACY_CHARACTER_TRAIT,
          "legacy schema falls back to p9_traits for char 101");
      check(!alt.allowed() && alt.source() == Source.NONE,
          "legacy schema without p4_account_collection keeps fail-closed for char 102");
    }
  }

  private static void setupAccountSchema(Database db) throws Exception {
    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      st.execute("CREATE TABLE game_character(id INTEGER PRIMARY KEY, account_id INTEGER)");
      st.execute("INSERT INTO game_character VALUES(101, 1), (102, 1), (201, 2)");
      st.execute("CREATE TABLE p4_account_collection("
          + "account_id INTEGER, category TEXT, collection_id TEXT,"
          + " PRIMARY KEY(account_id, category, collection_id))");
      st.execute("INSERT INTO p4_account_collection VALUES(1, 'CREST', 'crest_north')");
      st.execute("CREATE TABLE p9_traits(owner INTEGER, k TEXT, v INTEGER NOT NULL CHECK(v>=0),"
          + " PRIMARY KEY(owner, k))");
      st.execute("INSERT INTO p9_traits VALUES(101, 'crest:crest_north', 1)");
    }
  }

  private static int readTrait(Database db, long owner, String key) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps =
            conn.prepareStatement("SELECT coalesce(sum(v),0) FROM p9_traits WHERE owner=? AND k=?")) {
      ps.setLong(1, owner);
      ps.setString(2, key);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : 0;
      }
    }
  }

  @FunctionalInterface
  private interface ThrowingAction {
    void run() throws Exception;
  }

  private static void expectRejected(ThrowingAction action, String label) throws Exception {
    try {
      action.run();
    } catch (IllegalArgumentException expected) {
      assertions++;
      return;
    }
    throw new AssertionError("Expected IllegalArgumentException: " + label);
  }

  private static void check(boolean ok, String label) {
    if (!ok) {
      throw new AssertionError("L013CrestOwnershipTest failed: " + label);
    }
    assertions++;
  }

  private static void deleteTree(Path root) throws Exception {
    if (root == null || !Files.exists(root)) {
      return;
    }
    try (var stream = Files.walk(root)) {
      for (Path p : stream.sorted((a, b) -> b.compareTo(a)).toList()) {
        Files.deleteIfExists(p);
      }
    }
  }
}
