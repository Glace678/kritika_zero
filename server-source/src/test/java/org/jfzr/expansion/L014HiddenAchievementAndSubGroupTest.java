// 【模块职责】回归验证 L014 授予称号同事务校验定义写元数据、0x746B 佩戴、过期排除子组、GM 审计唯一性与服务端权威时钟。
// 【上游入口与下游输出】独立运行于临时 SQLite 库，验证 Probe 4 修复、过期不计子组、重复 audit_id 回滚与时间窗防重放。
// 【线程模型与不变量】单线程隔离临时库并注入固定 Clock，不触碰生产存档，结束后自动清理临时目录。
// 【安全修改指南（供人类与轻量 AI 阅读）】构建后用 javac + java 执行，全项 PASS 方可交付。

package org.jfzr.expansion;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.Statement;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Comparator;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.concurrent.locks.ReentrantLock;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;
import org.jfzr.data.dao.QuestAuxiliaryDao;
import org.jfzr.expansion.l014.L014HiddenAchievementCatalog;
import org.jfzr.expansion.l014.L014HiddenAchievementCatalog.ConditionKind;
import org.jfzr.expansion.l014.L014HiddenAchievementCatalog.HiddenAchievementRule;
import org.jfzr.expansion.l014.L014HiddenAchievementCatalog.SubGroupRule;
import org.jfzr.expansion.l014.L014HiddenAchievementCatalog.SubGroupStepSpec;
import org.jfzr.expansion.l014.L014HiddenAchievementEvaluator;
import org.jfzr.expansion.l014.L014HiddenAchievementEvaluator.AuthoritativeMemorialEvent;
import org.jfzr.expansion.l014.L014HiddenAchievementEvaluator.AuthoritativeStageClearEvent;
import org.jfzr.expansion.l014.L014HiddenAchievementEvaluator.EvaluationOutcome;
import org.jfzr.expansion.l014.L014HiddenAchievementLedger;
import org.jfzr.expansion.l014.L014HiddenAchievementLedger.GmGrantAudit;
import org.jfzr.expansion.l014.L014TitleMetaGuard;
import org.jfzr.expansion.l014.L014TitleSyncCoordinator;
import org.jfzr.feature.TitleLifecycle;
import org.jfzr.feature.TitleSelection;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.protocol.RoleSnapshotProjector;

public final class L014HiddenAchievementAndSubGroupTest {
  private static final long BASE_NOW = 1_760_000_000L;
  private static final long THIRTY_DAYS_SEC = 30L * 86_400L;

  private static final String XML_TIMED_30_DAYS =
      "<item><PeriodOption><Days value=\"30\"/>"
          + "<Status type=\"associative_array\">"
          + "<item type=\"pair\"><key value=\"AttackPower\"/><value value=\"180\"/></item>"
          + "</Status></PeriodOption>"
          + "<Status type=\"associative_array\">"
          + "<item type=\"pair\"><key value=\"Strength\"/><value value=\"25\"/></item>"
          + "</Status></item>";

  private static final String XML_PERMANENT =
      "<item><Status type=\"associative_array\">"
          + "<item type=\"pair\"><key value=\"AttackPower\"/><value value=\"60\"/></item>"
          + "</Status></item>";

  private static final String XML_HUGE_DAYS =
      "<item><PeriodOption><Days value=\"999999999999999\"/></PeriodOption></item>";

  private static void check(boolean condition, String detail) {
    if (!condition) {
      throw new AssertionError("FAILED: " + detail);
    }
  }

  private static Database openSoloDb(Path dbPath) {
    Properties props = new Properties();
    props.setProperty("singleplayer.rebalance.phase4.enabled", "true");
    return new Database(dbPath.toString(), SoloBalance.from(props));
  }

  private static void exec(Database db, String sql) throws Exception {
    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      st.execute(sql);
    }
  }

  private static long queryLong(Database db, String sql) throws Exception {
    try (Connection conn = db.open();
        Statement st = conn.createStatement();
        var rs = st.executeQuery(sql)) {
      return rs.next() ? rs.getLong(1) : -999L;
    }
  }

  private static void seedSchema(Database db) throws Exception {
    exec(
        db,
        "CREATE TABLE game_character("
            + "id INTEGER PRIMARY KEY, account TEXT, name TEXT, delete_at TEXT)");
    exec(db, "INSERT INTO game_character VALUES(1001, 'acc1', 'Hero1', NULL)");
    exec(db, "INSERT INTO game_character VALUES(1002, 'acc2', 'Hero2', NULL)");
    exec(
        db,
        "CREATE TABLE quest_title_definition("
            + "title_id TEXT PRIMARY KEY, definition_xml TEXT NOT NULL)");
    exec(
        db,
        "CREATE TABLE character_quest_title("
            + "oid INTEGER PRIMARY KEY AUTOINCREMENT,"
            + "character_id INTEGER NOT NULL,"
            + "title_id TEXT NOT NULL,"
            + "source_quest TEXT NOT NULL,"
            + "UNIQUE(character_id, title_id))");
    exec(
        db,
        "CREATE TABLE p4_selected_title("
            + "character_id INTEGER NOT NULL,"
            + "slot INTEGER NOT NULL CHECK(slot BETWEEN 0 AND 4),"
            + "oid INTEGER NOT NULL REFERENCES character_quest_title(oid) ON DELETE CASCADE,"
            + "PRIMARY KEY(character_id, slot),"
            + "UNIQUE(character_id, oid))");
    exec(
        db,
        "CREATE TABLE TitleSubGroupInfo(row_id INT, Id TEXT, TitleList TEXT, src_file TEXT)");
    exec(
        db,
        "CREATE TABLE TitleGroupInfo(row_id INT, Id TEXT, TitleSubGroupList TEXT, src_file TEXT)");
    exec(
        db,
        "INSERT INTO TitleSubGroupInfo VALUES(1,'Title_HardCoreSet_1_01',"
            + "'Title_HardCore_1_05|Title_HardCore_2_05|TitleB_4_6','Title/TitleSubGroupInfo_CN.xml')");
    exec(
        db,
        "INSERT INTO TitleGroupInfo VALUES(1,'G_HC','Title_HardCoreSet_1_01','Title/TitleGroupInfo_CN.xml')");
    try (Connection conn = db.open()) {
      QuestAuxiliaryDao.ensureExtSchema(conn);
    }
  }

  private static void seedDefinition(Database db, String titleId, String xml) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps =
            conn.prepareStatement(
                "INSERT INTO quest_title_definition(title_id, definition_xml) VALUES(?,?)")) {
      ps.setString(1, titleId);
      ps.setString(2, xml);
      ps.executeUpdate();
    }
  }

  private static void testTimed30DayTitleEquip0x746BAndVisible0x23B5(Path tempDir)
      throws Exception {
    Path dbPath = tempDir.resolve("l014-timed-30d-equip.db");
    Clock fixedClock = Clock.fixed(Instant.ofEpochSecond(BASE_NOW), ZoneOffset.UTC);
    L014HiddenAchievementEvaluator evaluator = new L014HiddenAchievementEvaluator(fixedClock);

    try (Database db = openSoloDb(dbPath)) {
      seedSchema(db);
      seedDefinition(db, "Title_HardCore_1_05", XML_TIMED_30_DAYS);
      seedDefinition(db, "TitleB_4_6", XML_PERMANENT);

      EvaluationOutcome timedOutcome =
          evaluator.onAuthoritativeStageClear(
              db,
              new AuthoritativeStageClearEvent(
                  1001L, "Stage_HardCore_1", "MYTH", 180.0f, 0, 0, 300, 1, BASE_NOW));
      check(
          timedOutcome.committed()
              && timedOutcome.newlyGrantedTitles().equals(List.of("Title_HardCore_1_05")),
          "解锁 30 天限时隐藏称号 Title_HardCore_1_05 必须提交成功");

      long expectedExpiry = BASE_NOW + THIRTY_DAYS_SEC;
      long storedExpiry =
          queryLong(
              db,
              "SELECT expires_at FROM character_quest_title_meta"
                  + " WHERE character_id=1001 AND title_id='Title_HardCore_1_05'");
      check(
          storedExpiry == expectedExpiry,
          "同事务写入 character_quest_title_meta 应为 now+30d，实际=" + storedExpiry);

      // 立即调用 TitleSelection.setAt (0x746B) 佩戴必须成功（Probe 4 回归）
      TitleSelection.setAt(db, 1001L, 0, "Title_HardCore_1_05", BASE_NOW);
      List<TitleSelection.Entry> equipped = TitleSelection.selectedAt(db, 1001L, BASE_NOW);
      check(
          equipped.size() == 1 && "Title_HardCore_1_05".equals(equipped.get(0).id()),
          "0x746B 佩戴 30 天限时称号 Title_HardCore_1_05 必须成功");

      // 0x23B5 正常可见并携带真实微秒到期时间
      List<Packet> activePackets =
          L014TitleSyncCoordinator.buildActiveTitlePackets(db, 1001L, BASE_NOW);
      check(activePackets.size() == 1, "0x23B5 必须返回 1 个有效称号包");
      byte[] body = activePackets.get(0).body();
      long encodedMicros = new PacketReader(body, body.length - 8).u64();
      check(
          encodedMicros == RoleSnapshotProjector.appleMicrosFromEpochSec(expectedExpiry),
          "0x23B5 必须携带精确 30 天微秒到期时间");

      // 永久称号（空 PeriodOption）写入 expires_at=0 且可正常佩戴
      EvaluationOutcome permOutcome =
          evaluator.onAuthoritativeStageClear(
              db,
              new AuthoritativeStageClearEvent(
                  1001L, "Stage_Borg", "HERO", 200.0f, 3, 0, 200, 1, BASE_NOW));
      check(permOutcome.committed(), "永久隐藏称号 TitleB_4_6 必须提交成功");
      long permExpiry =
          queryLong(
              db,
              "SELECT expires_at FROM character_quest_title_meta"
                  + " WHERE character_id=1001 AND title_id='TitleB_4_6'");
      check(permExpiry == 0L, "空 PeriodOption 称号必须写入 expires_at=0");
      TitleSelection.setAt(db, 1001L, 1, "TitleB_4_6", BASE_NOW);
    }
    System.out.println("PASS Probe 4 回归: 30 天 Title_HardCore_1_05 落库写 meta、0x746B 佩戴成功且 0x23B5 可见");
  }

  private static void testMissingDefinitionFailClosedRollback(Path tempDir) throws Exception {
    Path dbPath = tempDir.resolve("l014-missing-def.db");
    Clock fixedClock = Clock.fixed(Instant.ofEpochSecond(BASE_NOW), ZoneOffset.UTC);
    L014HiddenAchievementEvaluator evaluator = new L014HiddenAchievementEvaluator(fixedClock);

    try (Database db = openSoloDb(dbPath)) {
      seedSchema(db);
      boolean threw = false;
      try {
        evaluator.onAuthoritativeStageClear(
            db,
            new AuthoritativeStageClearEvent(
                1001L, "Stage_HardCore_1", "MYTH", 150.0f, 0, 0, 100, 1, BASE_NOW));
      } catch (IllegalStateException expected) {
        threw = expected.getMessage().contains("quest_title_definition");
      }
      check(threw, "缺失 quest_title_definition 定义行必须 fail-closed 抛异常");
      check(
          queryLong(db, "SELECT COUNT(*) FROM character_quest_title") == 0L
              && queryLong(db, "SELECT COUNT(*) FROM character_quest_title_meta") == 0L
              && queryLong(db, "SELECT COUNT(*) FROM l014_hidden_achievement_claim") == 0L
              && queryLong(db, "SELECT COUNT(*) FROM l014_title_subgroup_step") == 0L,
          "缺定义回滚后不得残留悬空称号或成就凭证");
    }
    System.out.println("PASS 缺 quest_title_definition 定义严格 fail-closed 抛错回滚");
  }

  private static void testExpiredTimedTitleExcludedFromSubGroupCount(Path tempDir)
      throws Exception {
    Path dbPath = tempDir.resolve("l014-expired-subgroup.db");
    HiddenAchievementRule rule1 =
        new HiddenAchievementRule(
            "ACH_HC_1", "Title_HardCore_1_05", "SG_HC_PAIR", 1, ConditionKind.NO_HIT_SOLO_BOSS,
            "Stage_HardCore_1", Set.of("MYTH"), 0.0f, Integer.MAX_VALUE, 0, 0, 1,
            "", "", 0L, 0L, null);
    HiddenAchievementRule rule2 =
        new HiddenAchievementRule(
            "ACH_HC_2", "Title_HardCore_2_05", "SG_HC_PAIR", 1, ConditionKind.NO_HIT_SOLO_BOSS,
            "Stage_HardCore_2", Set.of("MYTH"), 0.0f, Integer.MAX_VALUE, 0, 0, 1,
            "", "", 0L, 0L, null);
    SubGroupRule pairGroup =
        new SubGroupRule(
            "SG_HC_PAIR",
            List.of("Title_HardCore_1_05", "Title_HardCore_2_05"),
            List.of(
                new SubGroupStepSpec(1, 1, null, Map.of("AttackPower", 100.0f)),
                new SubGroupStepSpec(2, 2, null, Map.of("AttackPower", 250.0f))));
    L014HiddenAchievementCatalog catalog =
        L014HiddenAchievementCatalog.of(List.of(rule1, rule2), List.of(pairGroup));

    try (Database db = openSoloDb(dbPath)) {
      seedSchema(db);
      seedDefinition(db, "Title_HardCore_1_05", XML_TIMED_30_DAYS);
      seedDefinition(db, "Title_HardCore_2_05", XML_TIMED_30_DAYS);

      // T0: 解锁第 1 个 30 天称号 -> 仅达成 step 1
      L014HiddenAchievementEvaluator evalT0 =
          new L014HiddenAchievementEvaluator(
              catalog, Clock.fixed(Instant.ofEpochSecond(BASE_NOW), ZoneOffset.UTC));
      EvaluationOutcome out1 =
          evalT0.onAuthoritativeStageClear(
              db,
              new AuthoritativeStageClearEvent(
                  1001L, "Stage_HardCore_1", "MYTH", 120.0f, 0, 0, 100, 1, BASE_NOW));
      check(
          out1.committed() && out1.newlyGrantedSteps().size() == 1
              && out1.newlyGrantedSteps().get(0).step() == 1
              && out1.completedSubGroups().isEmpty(),
          "首个有效限时称号应推进子组到 step 1");

      // T1 = T0 + 31 天（Title_HardCore_1_05 已过期）：解锁第 2 个称号时，过期称号必须被排除，不能达成 step 2
      long afterExpiry = BASE_NOW + 31L * 86_400L;
      L014HiddenAchievementEvaluator evalT1 =
          new L014HiddenAchievementEvaluator(
              catalog, Clock.fixed(Instant.ofEpochSecond(afterExpiry), ZoneOffset.UTC));
      EvaluationOutcome out2 =
          evalT1.onAuthoritativeStageClear(
              db,
              new AuthoritativeStageClearEvent(
                  1001L, "Stage_HardCore_2", "MYTH", 120.0f, 0, 0, 100, 1, afterExpiry));
      check(out2.committed(), "第 2 个称号自身应正常落库");
      check(
          out2.newlyGrantedSteps().isEmpty() && out2.completedSubGroups().isEmpty(),
          "已过期限时称号不得计入子组数量，不应解锁 step 2");
      check(
          queryLong(
                  db,
                  "SELECT MAX(step) FROM l014_title_subgroup_step"
                      + " WHERE character_id=1001 AND subgroup_id='SG_HC_PAIR'")
              == 1L,
          "子组最高阶梯应保持为 1");

      // 缺失 meta 的限时称号同样按 fail-closed 排除
      exec(
          db,
          "INSERT INTO character_quest_title(character_id, title_id, source_quest)"
              + " VALUES(1002, 'Title_HardCore_1_05', 'LEGACY_NO_META')");
      EvaluationOutcome outMissingMeta =
          evalT0.onAuthoritativeStageClear(
              db,
              new AuthoritativeStageClearEvent(
                  1002L, "Stage_HardCore_2", "MYTH", 120.0f, 0, 0, 100, 1, BASE_NOW));
      check(
          outMissingMeta.committed()
              && outMissingMeta.newlyGrantedSteps().size() == 1
              && outMissingMeta.newlyGrantedSteps().get(0).step() == 1
              && outMissingMeta.completedSubGroups().isEmpty(),
          "缺失 meta 的限时称号必须按 fail-closed 排除出子组统计");
    }
    System.out.println("PASS 过期及缺失 meta 的限时称号均从 countOwnedMemberTitles 排除");
  }

  private static void testDuplicateGmAuditIdRollback(Path tempDir) throws Exception {
    Path dbPath = tempDir.resolve("l014-dup-gm-audit.db");
    Clock outOfWindowClock = Clock.fixed(Instant.ofEpochSecond(BASE_NOW), ZoneOffset.UTC);
    L014HiddenAchievementEvaluator evaluator = new L014HiddenAchievementEvaluator(outOfWindowClock);

    try (Database db = openSoloDb(dbPath)) {
      seedSchema(db);
      seedDefinition(db, "ACBind_Title_Rare_OBT7", XML_PERMANENT);

      GmGrantAudit audit = new GmGrantAudit("GM-AUDIT-REUSE-001", "gm_root", "compensation");
      EvaluationOutcome first =
          evaluator.onAuthoritativeMemorialEvent(
              db,
              new AuthoritativeMemorialEvent(
                  1001L, "EVENT_OBT_7TH_ANNIVERSARY", "ACBind_Title_Rare_OBT7", BASE_NOW, audit));
      check(first.committed(), "首次使用唯一 GM audit_id 必须成功授予");

      boolean threw = false;
      try {
        evaluator.onAuthoritativeMemorialEvent(
            db,
            new AuthoritativeMemorialEvent(
                1002L, "EVENT_OBT_7TH_ANNIVERSARY", "ACBind_Title_Rare_OBT7", BASE_NOW, audit));
      } catch (IllegalStateException expected) {
        threw = expected.getMessage().contains("Duplicate GM audit_id");
      }
      check(threw, "复用已存在的 GM audit_id 必须抛出异常回滚");
      check(
          queryLong(db, "SELECT COUNT(*) FROM character_quest_title WHERE character_id=1002") == 0L
              && queryLong(
                      db, "SELECT COUNT(*) FROM character_quest_title_meta WHERE character_id=1002")
                  == 0L
              && queryLong(
                      db,
                      "SELECT COUNT(*) FROM l014_hidden_achievement_claim WHERE character_id=1002")
                  == 0L,
          "重复 audit_id 回滚后目标角色不得落库任何称号或成就凭证");
    }
    System.out.println("PASS 重复 GM audit_id 抛异常并完整回滚，称号未落库");
  }

  private static void testServerClockRejectsForgedMemorialTimestamp(Path tempDir) throws Exception {
    Path dbPath = tempDir.resolve("l014-server-clock.db");
    long windowStart = 1_625_097_600L;
    long windowEnd = 1_627_776_000L;
    long insideWindow = windowStart + 3600L;
    long outsideWindow = windowEnd + 86_400L;

    try (Database db = openSoloDb(dbPath)) {
      seedSchema(db);
      seedDefinition(db, "ACBind_Title_Rare_OBT7", XML_PERMANENT);

      // 服务端 Clock 在窗口外，即使调用方传入窗口内的伪造 occurredAtEpochSec 也必须拒绝
      L014HiddenAchievementEvaluator outsideEvaluator =
          new L014HiddenAchievementEvaluator(
              Clock.fixed(Instant.ofEpochSecond(outsideWindow), ZoneOffset.UTC));
      EvaluationOutcome forged =
          outsideEvaluator.onAuthoritativeMemorialEvent(
              db,
              new AuthoritativeMemorialEvent(
                  1001L,
                  "EVENT_OBT_7TH_ANNIVERSARY",
                  "ACBind_Title_Rare_OBT7",
                  insideWindow,
                  null));
      check(
          !forged.committed() && forged.newlyGrantedTitles().isEmpty(),
          "服务端 Clock 在窗口外时即使传入窗口内 occurredAtEpochSec 亦必须拒绝");
      check(
          queryLong(db, "SELECT COUNT(*) FROM character_quest_title") == 0L,
          "伪造时间窗重放绝不得落库称号");

      // 服务端 Clock 在窗口内时，以权威时钟判定允许正常授予
      L014HiddenAchievementEvaluator insideEvaluator =
          new L014HiddenAchievementEvaluator(
              Clock.fixed(Instant.ofEpochSecond(insideWindow), ZoneOffset.UTC));
      EvaluationOutcome valid =
          insideEvaluator.onAuthoritativeMemorialEvent(
              db,
              new AuthoritativeMemorialEvent(
                  1001L,
                  "EVENT_OBT_7TH_ANNIVERSARY",
                  "ACBind_Title_Rare_OBT7",
                  outsideWindow,
                  null));
      check(
          valid.committed()
              && valid.newlyGrantedTitles().equals(List.of("ACBind_Title_Rare_OBT7")),
          "服务端 Clock 在活动窗口内时必须按权威时钟正常授予");
    }
    System.out.println("PASS 服务端权威 Clock 拒绝伪造历史 occurredAtEpochSec 重放");
  }

  private static void testBoundedLockStripesAndMaxSafeExpiryClamp() {
    IdentityHashMap<ReentrantLock, Boolean> distinctLocks = new IdentityHashMap<>();
    for (long charId = -500L; charId < 5000L; charId++) {
      distinctLocks.put(L014HiddenAchievementLedger.lockForCharacter(charId), Boolean.TRUE);
    }
    distinctLocks.put(L014HiddenAchievementLedger.lockForCharacter(Long.MIN_VALUE), Boolean.TRUE);
    distinctLocks.put(L014HiddenAchievementLedger.lockForCharacter(Long.MAX_VALUE), Boolean.TRUE);
    check(
        distinctLocks.size() == L014HiddenAchievementLedger.LOCK_STRIPE_COUNT
            && distinctLocks.size() == 256,
        "角色分段条带锁必须严格有界为 256 个实例，实际=" + distinctLocks.size());

    long clamped = L014TitleMetaGuard.parsePeriodExpiry(XML_HUGE_DAYS, BASE_NOW);
    check(
        clamped == TitleLifecycle.MAX_SAFE_EXPIRES_AT_SEC,
        "超大 PeriodOption 天数必须封顶至 TitleLifecycle.MAX_SAFE_EXPIRES_AT_SEC");
    System.out.println("PASS 256 分段条带锁严格有界且到期秒数封顶 MAX_SAFE_EXPIRES_AT_SEC");
  }

  public static void main(String[] args) throws Exception {
    Path tempDir = Files.createTempDirectory("l014-ach-subgroup-test-");
    try {
      testTimed30DayTitleEquip0x746BAndVisible0x23B5(tempDir);
      testMissingDefinitionFailClosedRollback(tempDir);
      testExpiredTimedTitleExcludedFromSubGroupCount(tempDir);
      testDuplicateGmAuditIdRollback(tempDir);
      testServerClockRejectsForgedMemorialTimestamp(tempDir);
      testBoundedLockStripesAndMaxSafeExpiryClamp();
      System.out.println("ALL L014HiddenAchievementAndSubGroupTest CHECKS PASSED");
    } finally {
      try (var stream = Files.walk(tempDir)) {
        stream.sorted(Comparator.reverseOrder()).forEach(path -> path.toFile().delete());
      }
    }
  }
}
