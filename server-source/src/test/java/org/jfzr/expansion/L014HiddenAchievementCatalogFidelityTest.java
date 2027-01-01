// 【模块职责】验证 L014 隐藏成就目录原版关卡 ID 校准、多称号子组门槛保护、缺失元数据 fail-closed 及 RolePlayerInfoNativeCodec 零崩溃门控。
// 【上游入口与下游输出】独立运行于临时 SQLite 库与 XML 夹具，校验目录加载器、判定器、账本与安全快照投影。
// 【线程模型与不变量】单线程确定性回归，断言零虚构关卡 ID、零单称号假子组、零自造属性与 0x04CE 往返 0 异常。
// 【安全修改指南（供人类与轻量 AI 阅读）】构建后用 javac + java 直接执行，全项 PASS 方可交付。

package org.jfzr.expansion;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.Statement;
import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;
import org.jfzr.expansion.l014.L014HiddenAchievementCatalog;
import org.jfzr.expansion.l014.L014HiddenAchievementCatalog.HiddenAchievementRule;
import org.jfzr.expansion.l014.L014HiddenAchievementCatalog.SubGroupRule;
import org.jfzr.expansion.l014.L014HiddenAchievementCatalog.SubGroupStepSpec;
import org.jfzr.expansion.l014.L014HiddenAchievementEvaluator;
import org.jfzr.expansion.l014.L014HiddenAchievementEvaluator.AuthoritativeCodexChangeEvent;
import org.jfzr.expansion.l014.L014HiddenAchievementEvaluator.AuthoritativeStageClearEvent;
import org.jfzr.expansion.l014.L014HiddenAchievementEvaluator.EvaluationOutcome;
import org.jfzr.expansion.l014.L014TitleSubGroupNotifier;
import org.jfzr.protocol.NativeWireCodec;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.RolePlayerInfoNativeCodec;
import org.jfzr.protocol.RoleProtocolDefaults;

public final class L014HiddenAchievementCatalogFidelityTest {
  private static void check(boolean condition, String detail) {
    if (!condition) {
      throw new AssertionError("FAILED: " + detail);
    }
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
      return rs.next() ? rs.getLong(1) : -1L;
    }
  }

  private static void seedBaseTables(Database db) throws Exception {
    exec(db, "CREATE TABLE game_character(id INTEGER PRIMARY KEY, level INTEGER NOT NULL DEFAULT 70)");
    exec(db, "INSERT INTO game_character(id, level) VALUES(2001, 70)");
    exec(
        db,
        "CREATE TABLE character_quest_title("
            + "oid INTEGER PRIMARY KEY AUTOINCREMENT,"
            + "character_id INTEGER NOT NULL,"
            + "title_id TEXT NOT NULL,"
            + "source_quest TEXT NOT NULL,"
            + "UNIQUE(character_id, title_id))");
  }

  private static void seedAuthoritativeTitleSubGroupTables(Database db, boolean withSteps)
      throws Exception {
    exec(
        db,
        "CREATE TABLE TitleSubGroupInfo("
            + "row_id INTEGER PRIMARY KEY,"
            + "Id TEXT NOT NULL,"
            + "TitleList TEXT NOT NULL,"
            + "src_file TEXT NOT NULL)");
    exec(
        db,
        "INSERT INTO TitleSubGroupInfo VALUES("
            + "1,'TitleB_4','TitleB_4_1|TitleB_4_2|TitleB_4_3|TitleB_4_4|TitleB_4_5|TitleB_4_6',"
            + "'Title/TitleSubGroupInfo_CN.xml')");
    exec(
        db,
        "INSERT INTO TitleSubGroupInfo VALUES("
            + "2,'TitleB_5',"
            + "'TitleB_5_1|TitleB_5_2|TitleB_5_3|TitleB_5_4|TitleB_5_5|TitleB_5_6|TitleB_5_7|"
            + "TitleB_5_8|TitleB_5_9|TitleB_5_10|TitleB_5_11|TitleB_5_12|TitleB_5_13|TitleB_5_14|"
            + "TitleB_5_15|TitleB_5_16|TitleB_5_17|TitleB_5_18|TitleB_5_19',"
            + "'Title/TitleSubGroupInfo_CN.xml')");
    exec(
        db,
        "INSERT INTO TitleSubGroupInfo VALUES("
            + "3,'TitleB_6','TitleB_6_1|TitleB_6_2|TitleB_6_3',"
            + "'Title/TitleSubGroupInfo_CN.xml')");
    if (withSteps) {
      exec(
          db,
          "CREATE TABLE TitleSubGroupStepRewardInfo("
              + "SubGroupId TEXT NOT NULL,"
              + "Step INTEGER NOT NULL,"
              + "RequiredTitleCount INTEGER NOT NULL,"
              + "RewardItemId TEXT,"
              + "RewardItemQty INTEGER DEFAULT 0,"
              + "RewardStatus TEXT)");
      exec(
          db,
          "INSERT INTO TitleSubGroupStepRewardInfo VALUES("
              + "'TitleB_4', 1, 3, NULL, 0, 'AttackPower=50.0')");
      exec(
          db,
          "INSERT INTO TitleSubGroupStepRewardInfo VALUES("
              + "'TitleB_4', 2, 6, NULL, 0, 'AttackPower=100.0')");
      exec(
          db,
          "INSERT INTO TitleSubGroupStepRewardInfo VALUES("
              + "'TitleB_5', 1, 19, NULL, 0, 'CriticalRating=25.0')");
      exec(
          db,
          "INSERT INTO TitleSubGroupStepRewardInfo VALUES("
              + "'TitleB_6', 1, 3, NULL, 0, 'Strength=15.0')");
    }
  }

  private static void testDefaultCatalogStageIdsAndNoFabricatedRules(Path tempDir) throws Exception {
    L014HiddenAchievementCatalog catalog = L014HiddenAchievementCatalog.loadDefault();

    for (HiddenAchievementRule rule : catalog.rules()) {
      String stageId = rule.requiredStageId();
      check(
          stageId == null
              || (!stageId.contains("Stage_Borg") && !stageId.contains("Stage_HardCore_")),
          "fictional stage ID must not appear in default rules: " + stageId);
    }

    for (SubGroupRule sg : catalog.subGroupRules().values()) {
      check(sg.steps().isEmpty(), "default locale-only catalog must not fabricate steps: " + sg.subGroupId());
      for (SubGroupStepSpec step : sg.steps()) {
        check(step.requiredTitleCount() > 1, "fabricated requiredTitleCount=1 forbidden");
        check(step.statusBonuses().isEmpty(), "fabricated stat bonuses forbidden");
      }
    }

    check(catalog.subGroupRule("TitleB_4").completionThreshold() == 6, "TitleB_4 must have 6 members");
    check(catalog.subGroupRule("TitleB_5").completionThreshold() == 19, "TitleB_5 must have 19 members");
    check(catalog.subGroupRule("TitleB_6").completionThreshold() == 3, "TitleB_6 must have 3 members");
    check(
        catalog.subGroupRule("Title_HardCoreSet_1_01").completionThreshold() == 5,
        "Title_HardCoreSet_1_01 must have 5 members");

    Path dbPath = tempDir.resolve("l014-fidelity-stages.db");
    try (Database db = new Database(dbPath.toString(), SoloBalance.VANILLA)) {
      seedBaseTables(db);
      L014HiddenAchievementEvaluator evaluator = new L014HiddenAchievementEvaluator(catalog);

      // Fictional stage IDs must NEVER trigger any default rule
      EvaluationOutcome fakeBorg =
          evaluator.onAuthoritativeStageClear(
              db, new AuthoritativeStageClearEvent(2001L, "Stage_Borg", "CONQUER", 120f, 0, 0, 100, 1, 1_750_000_000L));
      check(!fakeBorg.committed(), "fictional Stage_Borg must not match default catalog");
      EvaluationOutcome fakeHc =
          evaluator.onAuthoritativeStageClear(
              db, new AuthoritativeStageClearEvent(2001L, "Stage_HardCore_1", "MYTH", 120f, 0, 0, 100, 1, 1_750_000_000L));
      check(!fakeHc.committed(), "fictional Stage_HardCore_1 must not match default catalog");

      // Authentic vanilla stage IDs must trigger exact corresponding titles
      EvaluationOutcome realBorg =
          evaluator.onAuthoritativeStageClear(
              db, new AuthoritativeStageClearEvent(2001L, "Rg07Stage42", "CONQUER", 210f, 5, 0, 150, 1, 1_750_000_000L));
      check(
          realBorg.committed() && realBorg.newlyGrantedTitles().equals(List.of("TitleB_4_6")),
          "real Rg07Stage42 clear must grant TitleB_4_6");

      String[][] realHardCoreStages = {
        {"Rg08_Ed16", "Title_HardCore_1_05"},
        {"Rg08_Ed17", "Title_HardCore_2_05"},
        {"Rg08_Ed18", "Title_HardCore_3_05"},
        {"Rg08_Ed19", "Title_HardCore_4_05"},
        {"Rg09_Ed01", "Title_HardCore_5_05"},
        {"Rg09_Ed02", "Title_HardCore_6_05"},
        {"Rg09_Ed04", "Title_HardCore_7_05"},
        {"Rg09_Ed05", "Title_HardCore_8_05"}
      };
      for (String[] pair : realHardCoreStages) {
        EvaluationOutcome out =
            evaluator.onAuthoritativeStageClear(
                db, new AuthoritativeStageClearEvent(2001L, pair[0], "MYTH", 180f, 0, 0, 100, 1, 1_750_000_000L));
        check(
            out.committed() && out.newlyGrantedTitles().equals(List.of(pair[1])),
            "real stage " + pair[0] + " must grant " + pair[1]);
      }

      // Also verify Rg08_Ed01 alias matches Title_HardCore_1_05 for another character
      exec(db, "INSERT INTO game_character(id, level) VALUES(2002, 70)");
      EvaluationOutcome ed01 =
          evaluator.onAuthoritativeStageClear(
              db, new AuthoritativeStageClearEvent(2002L, "Rg08_Ed01", "MYTH", 180f, 0, 0, 100, 1, 1_750_000_000L));
      check(
          ed01.committed() && ed01.newlyGrantedTitles().equals(List.of("Title_HardCore_1_05")),
          "real stage Rg08_Ed01 must grant Title_HardCore_1_05");
    }
    System.out.println("PASS default catalog stage IDs: all 9 real stages hit, fictional stages rejected, 0 fabricated rules");
  }

  private static void testMultiTitleSubGroupNoPremature0x297C(Path tempDir) throws Exception {
    Path dbPath = tempDir.resolve("l014-fidelity-multititle.db");
    try (Database db = new Database(dbPath.toString(), SoloBalance.VANILLA)) {
      seedBaseTables(db);
      seedAuthoritativeTitleSubGroupTables(db, true);

      L014HiddenAchievementCatalog dbCatalog = L014HiddenAchievementCatalog.loadFromDatabase(db);
      check(dbCatalog.subGroupRule("TitleB_4").completionThreshold() == 6, "DB TitleB_4 must have 6 members");
      check(dbCatalog.subGroupRule("TitleB_5").completionThreshold() == 19, "DB TitleB_5 must have 19 members");
      check(dbCatalog.subGroupRule("TitleB_6").completionThreshold() == 3, "DB TitleB_6 must have 3 members");
      check(dbCatalog.failClosedReason("TitleB_4") == null, "DB TitleB_4 with authoritative steps must not be fail-closed");

      L014HiddenAchievementEvaluator evaluator = new L014HiddenAchievementEvaluator(dbCatalog);

      // Single title unlock in TitleB_4 (1/6) + TitleB_5 (1/19) must NOT trigger 0x297C or 0xE4FA
      EvaluationOutcome singleBorgAndCombo =
          evaluator.onAuthoritativeStageClear(
              db, new AuthoritativeStageClearEvent(2001L, "Rg07Stage42", "CONQUER", 180f, 2, 0, 1200, 1, 1_750_000_000L));
      check(
          singleBorgAndCombo.committed()
              && singleBorgAndCombo.newlyGrantedTitles().containsAll(List.of("TitleB_4_6", "TitleB_5_1")),
          "single clear should unlock TitleB_4_6 and TitleB_5_1");
      check(
          singleBorgAndCombo.completedSubGroups().isEmpty()
              && singleBorgAndCombo.postCommitFrames().isEmpty(),
          "1/6 in TitleB_4 and 1/19 in TitleB_5 must NEVER emit 0x297C or 0xE4FA");

      // Pre-grant 2 of 3 titles in TitleB_6, then unlock the 3rd via codex -> NOW 0x297C fires!
      exec(
          db,
          "INSERT INTO character_quest_title(character_id,title_id,source_quest) VALUES"
              + "(2001,'TitleB_6_2','Q_2'),(2001,'TitleB_6_3','Q_3')");
      EvaluationOutcome completeB6 =
          evaluator.onAuthoritativeCodexChange(
              db, new AuthoritativeCodexChangeEvent(2001L, "CODEX_ALL", 100, 100, 1_750_000_000L));
      check(completeB6.committed(), "TitleB_6 completion must commit");
      check(
          completeB6.completedSubGroups().equals(List.of("TitleB_6")),
          "TitleB_6 should complete only at 3/3 titles");
      boolean saw297C = false;
      for (Packet pkt : completeB6.postCommitFrames()) {
        if (pkt.opcode() == L014TitleSubGroupNotifier.OPCODE_COMPLETE_TITLE_SUBGROUP) {
          Map<String, Object> decoded = P12BinaryWireCodec.decodeS2c(0x297C, pkt.body());
          check("TitleB_6".equals(decoded.get("SubGroupId")), "0x297C SubGroupId must be TitleB_6");
          saw297C = true;
        }
      }
      check(saw297C, "0x297C CompleteTitleSubGroup must be emitted once all 3/3 TitleB_6 members are owned");
    }

    // Verify read-only XML static source loader as well
    Path xmlPath = tempDir.resolve("TitleSubGroupInfo_CN.xml");
    String xml =
        """
        <?xml version="1.0" encoding="UTF-8"?>
        <Root>
          <Entry type="Apple::Sdb::TitleSubGroupInfo">
            <Id>TitleB_6</Id>
            <TitleList>TitleB_6_1|TitleB_6_2|TitleB_6_3</TitleList>
            <StepReward>
              <Step>1</Step>
              <RequiredTitleCount>3</RequiredTitleCount>
              <RewardStatus>Strength=15.0</RewardStatus>
            </StepReward>
          </Entry>
        </Root>
        """;
    Files.writeString(xmlPath, xml, StandardCharsets.UTF_8);
    L014HiddenAchievementCatalog xmlCatalog =
        L014HiddenAchievementCatalog.loadFromStaticSource(xmlPath);
    check(xmlCatalog.subGroupRule("TitleB_6").completionThreshold() == 3, "XML TitleB_6 must have 3 members");
    check(xmlCatalog.subGroupRule("TitleB_6").steps().size() == 1, "XML TitleB_6 must load authoritative step");
    System.out.println("PASS multi-title subgroup thresholds: 1-title never triggers 0x297C, full 3/3 triggers 0x297C, XML loader OK");
  }

  private static void testMissingAuthoritativeMetadataFailClosed(Path tempDir) throws Exception {
    Path dbPath = tempDir.resolve("l014-fidelity-failclosed.db");
    try (Database db = new Database(dbPath.toString(), SoloBalance.VANILLA)) {
      seedBaseTables(db);
      // TitleSubGroupInfo present, but NO authoritative step/bonus table
      seedAuthoritativeTitleSubGroupTables(db, false);

      L014HiddenAchievementCatalog catalog = L014HiddenAchievementCatalog.loadFromDatabase(db);
      check(
          catalog.failClosedReason("TitleB_4") != null,
          "TitleB_4 without authoritative steps must record fail-closed reason");

      L014HiddenAchievementEvaluator evaluator = new L014HiddenAchievementEvaluator(catalog);
      EvaluationOutcome out =
          evaluator.onAuthoritativeStageClear(
              db, new AuthoritativeStageClearEvent(2001L, "Rg07Stage42", "CONQUER", 190f, 3, 0, 200, 1, 1_750_000_000L));
      check(
          out.committed() && out.newlyGrantedTitles().equals(List.of("TitleB_4_6")),
          "achievement title itself must still unlock under fail-closed subgroup metadata");
      check(
          out.newlyGrantedSteps().isEmpty()
              && out.completedSubGroups().isEmpty()
              && out.postCommitFrames().isEmpty(),
          "fail-closed subgroup must skip step granting and emit 0 frames");
      check(
          queryLong(db, "SELECT COUNT(*) FROM l014_title_subgroup_step") == 0L,
          "fail-closed subgroup must not write l014_title_subgroup_step");
      try (Connection conn = db.open()) {
        check(
            L014TitleSubGroupNotifier.queryTitleSubGroupRewardStatus(conn, catalog, 2001L).isEmpty(),
            "fail-closed subgroup must yield 0 fabricated stat bonuses");
      }
    }
    System.out.println("PASS fail-closed missing metadata: title unlocked, 0 fabricated stats, 0 premature 0x297C/0xE4FA");
  }

  private static void testRolePlayerInfoNativeCodecZeroCrashGate(Path tempDir) throws Exception {
    Path dbPath = tempDir.resolve("l014-fidelity-codec-gate.db");
    try (Database db = new Database(dbPath.toString(), SoloBalance.VANILLA)) {
      seedBaseTables(db);
      seedAuthoritativeTitleSubGroupTables(db, true);
      L014HiddenAchievementCatalog catalog = L014HiddenAchievementCatalog.loadFromDatabase(db);
      L014HiddenAchievementEvaluator evaluator = new L014HiddenAchievementEvaluator(catalog);

      // Grant all 3 TitleB_6 titles so character 2001 has real claimed subgroup bonuses in ledger
      exec(
          db,
          "INSERT INTO character_quest_title(character_id,title_id,source_quest) VALUES"
              + "(2001,'TitleB_6_2','Q_2'),(2001,'TitleB_6_3','Q_3')");
      EvaluationOutcome out =
          evaluator.onAuthoritativeCodexChange(
              db, new AuthoritativeCodexChangeEvent(2001L, "CODEX_ALL", 100, 100, 1_750_000_000L));
      check(out.committed() && !out.completedSubGroups().isEmpty(), "TitleB_6 should complete");

      check(
          !L014TitleSubGroupNotifier.isSnapshotProjectionEnabled(),
          "snapshot projection gate must default to disabled (false)");

      try (Connection conn = db.open()) {
        // Combat power aggregation continues to return authoritative bonuses
        Map<String, Float> authoritativeBonuses =
            L014TitleSubGroupNotifier.queryTitleSubGroupRewardStatus(conn, catalog, 2001L);
        check(
            Float.compare(authoritativeBonuses.getOrDefault("Strength", 0.0f), 15.0f) == 0,
            "queryTitleSubGroupRewardStatus must still return authoritative Strength=15.0");

        // 1) Prove unsafe non-empty projection crashes unmodified RolePlayerInfoNativeCodec
        List<Map<String, Object>> unsafeEntries =
            L014TitleSubGroupNotifier.projectRewardStatusEntries(conn, catalog, 2001L);
        check(!unsafeEntries.isEmpty(), "unsafe projection should be non-empty");
        boolean threwOnUnsafe = false;
        try {
          RolePlayerInfoNativeCodec.encode(buildMinimalRolePlayerPayload(unsafeEntries, List.of()));
        } catch (IllegalArgumentException expected) {
          threwOnUnsafe = true;
        }
        check(
            threwOnUnsafe,
            "unmodified RolePlayerInfoNativeCodec must reject non-empty TitleSubGroupRewardStatus");

        // 2) Safe default projection returns empty list and round-trips with 0 exceptions
        List<Map<String, Object>> safeStatus =
            L014TitleSubGroupNotifier.projectRewardStatusEntriesSafe(conn, catalog, 2001L);
        List<Map<String, Object>> safeSteps =
            L014TitleSubGroupNotifier.projectStepRewardEntriesSafe(conn, 2001L);
        check(safeStatus.isEmpty() && safeSteps.isEmpty(), "default safe projection must return empty lists");

        byte[] encoded =
            RolePlayerInfoNativeCodec.encode(buildMinimalRolePlayerPayload(safeStatus, safeSteps));
        NativeWireCodec.Decoded decoded = RolePlayerInfoNativeCodec.decode(encoded);
        check(Long.valueOf(0L).equals(decoded.values().get("Result")), "0x04CE round-trip Result must be 0");

        // 3) Explicit opt-in returns projected entries once shared codec is upgraded
        List<Map<String, Object>> optInStatus =
            L014TitleSubGroupNotifier.projectRewardStatusEntriesSafe(conn, catalog, 2001L, true);
        List<Map<String, Object>> optInSteps =
            L014TitleSubGroupNotifier.projectStepRewardEntriesSafe(conn, 2001L, true);
        check(optInStatus.size() == 1 && optInSteps.size() == 1, "explicit opt-in must emit projected entries");
      }
    }
    System.out.println("PASS RolePlayerInfoNativeCodec gate: unsafe non-empty crashes as expected, safe gate round-trips 0 errors");
  }

  private static Map<String, Object> buildMinimalRolePlayerPayload(
      List<Map<String, Object>> rewardStatusEntries, List<Map<String, Object>> stepRewardEntries) {
    long epochMicros = RoleProtocolDefaults.micros(LocalDateTime.of(2025, 1, 1, 0, 0));
    Map<String, Object> etc = RoleProtocolDefaults.etc();
    Map<String, Object> player = new LinkedHashMap<>();
    player.put(
        "StaticInfo",
        Map.of(
            "PlayerName", "L014Tester",
            "PlayerSerial", 2001L,
            "PlayerGender", "MALE",
            "ClassType", "WARRIOR",
            "CreatedDateTime", epochMicros,
            "DeletedDateTime", epochMicros,
            "IsDeleted", 0L));
    player.put("DynamicInfo", RoleProtocolDefaults.dynamic());
    player.put("Skills", List.of());
    player.put("QuickSlots", List.of());
    player.put("Licenses", List.of());
    player.put("EquipItems", List.of());
    player.put("SubAvatarSlots", List.of());
    player.put("VisibleAvatars", List.of());
    player.put("Inventories", List.of());
    player.put("PlayerBankItemLockInfos", List.of());
    player.put("AvatarBankItemLockInfos", List.of());
    player.put("StashItemLockInfos", List.of());
    player.put("Buffs", Map.of("List", List.of(), "NextSerial", 0L));
    player.put("AcceptedQuests", List.of());
    player.put("PartyAcceptedQuests", List.of());
    player.put("QuestsOnNoticeList", List.of());
    player.put("CraftsOnNoticeList", List.of());
    player.put("UpgradesOnNoticeList", List.of());
    player.put("CompletedQuests", List.of());
    player.put("TitleSubGroupRewardStatus", rewardStatusEntries);
    player.put("TitleSubGroupStepReward", stepRewardEntries);
    player.put("TitleSubGroupStepRewardEventOption", List.of());
    player.put("ActiveTitles", List.of());
    player.put("SelectedTitles", List.of());
    player.put("Tutorials", List.of());
    player.put("CustomizingData", etc.get("CustomizingData"));
    player.put("EquipmentSets", List.of());
    player.put("Friends", List.of());
    player.put("SentRequests", List.of());
    player.put("ReceivedRequests", List.of());
    player.put("MyRankInfo", Map.of("RankValue1", 0L, "RankValue2", 0L, "LastUpdateDate", epochMicros));
    player.put("BlockingFriends", List.of());
    player.put("StageLimits", List.of());
    player.put("VolatileEventInfo", etc.get("VolatileEventInfo"));
    player.put("RebuyItems", List.of());
    player.put("AcceptedPvpMissions", List.of());
    player.put("AcceptedDailyToDoList", List.of());
    player.put("CompletedDailyToDoList", List.of());
    player.put(
        "DailyTodoAchievement",
        Map.of(
            "DayPoint", 0L,
            "WeekPoint", 0L,
            "WeekReward", 0L,
            "UserResetCount", 0L,
            "IsWeeklyRewardReceived", 0L));
    player.put("EventMissions", List.of());
    player.put("Abilities", List.of());
    for (String key :
        List.of(
            "MarketAccountUsage",
            "MarketCharacterUsage",
            "CashExchangeAccountUsage",
            "CashExchangeCharacterUsage",
            "MailAccountUsage",
            "MailCharacterUsage",
            "GoldTradeAccountUsage",
            "GoldTradeCharacterUsage",
            "PersonalTradeUsage",
            "ItemLockCount",
            "IsExistOldSkills")) {
      player.put(key, etc.get(key));
    }
    player.put("RecoveredFatigues", List.of());
    player.put("LimitedNpcShopItems", List.of());
    player.put("AccountLimitedNpcShopItems", List.of());
    player.put("TitleStepRewardItems", List.of());
    player.put("DailyItemUseCounts", List.of());
    player.put("Contracts", List.of());
    player.put("ItemEffectPeriods", List.of());
    player.put("Imprintings", List.of());
    player.put("ImprintingSlots", List.of());
    player.put("ActiveForces", List.of());
    player.put("PlantInfos", List.of());
    player.put("CrestInfos", List.of());
    player.put("CustomHudOffsets", List.of());
    player.put("EquipSouls", List.of());
    player.put("AffixBoard", List.of());
    player.put("AffixReward", List.of());
    player.put("Tolerances", List.of());
    player.put("ToleranceMaterials", List.of());
    player.put("MentorInfo", buildMinimalMentorInfo(epochMicros));
    player.put("AvatarQuickSlots", List.of());
    player.put("DamageFontInfo", List.of());
    player.put("PetStorageInfos", List.of());
    return Map.of("Result", 0L, "BlockExpiration", 0L, "Player", player);
  }

  private static Map<String, Object> buildMinimalMentorInfo(long epochMicros) {
    Map<String, Object> opponent = new LinkedHashMap<>();
    opponent.put("OidPlayer", 0L);
    opponent.put("CharacterName", "");
    opponent.put("ClassName", "");
    opponent.put("VillageDps", 0L);
    opponent.put("Level", 0L);
    opponent.put("Viability", 0L);
    opponent.put("Point", 0L);
    opponent.put("OnLine", 0L);
    opponent.put("IsOvercome", 0L);

    Map<String, Object> enrollment = new LinkedHashMap<>();
    enrollment.put("OidRegist", 0L);
    enrollment.put("OidPlayer", 0L);
    enrollment.put("ClassType", "");
    enrollment.put("CharacterName", "");
    enrollment.put("Title", "");
    enrollment.put("Message", "");
    enrollment.put("Level", 0L);
    enrollment.put("TimeType", 0L);
    enrollment.put("VillageDps", 0L);
    enrollment.put("IsOverCome", 0L);
    enrollment.put("ExpiredTime", epochMicros);

    Map<String, Object> mentor = new LinkedHashMap<>();
    mentor.put("Type", "NONE");
    mentor.put("MentorPoint", 0L);
    mentor.put("MenteePoint", 0L);
    mentor.put("TodayPoint", 0L);
    mentor.put("ReservedPoint", 0L);
    mentor.put("GraduateCount", 0L);
    mentor.put("IsGraduated", 0L);
    mentor.put("GraduateMentorName", "");
    mentor.put("PenaltyExpireDateTime", epochMicros);
    mentor.put("OpponentInfo", opponent);
    mentor.put("Enrollment", enrollment);
    mentor.put("ApplyRequestInfos", List.of());
    mentor.put("BreakRequest", Map.of("OidRequest", 0L, "OidPlayer", 0L, "ExpireDate", epochMicros));
    mentor.put("GraduateDateTime", epochMicros);
    return mentor;
  }

  public static void main(String[] args) throws Exception {
    Path tempDir = Files.createTempDirectory("l014-catalog-fidelity-");
    try {
      testDefaultCatalogStageIdsAndNoFabricatedRules(tempDir);
      testMultiTitleSubGroupNoPremature0x297C(tempDir);
      testMissingAuthoritativeMetadataFailClosed(tempDir);
      testRolePlayerInfoNativeCodecZeroCrashGate(tempDir);
      System.out.println("ALL L014HiddenAchievementCatalogFidelityTest CHECKS PASSED");
    } finally {
      try (var stream = Files.walk(tempDir)) {
        stream.sorted((a, b) -> b.compareTo(a)).forEach(p -> p.toFile().delete());
      }
    }
  }
}
