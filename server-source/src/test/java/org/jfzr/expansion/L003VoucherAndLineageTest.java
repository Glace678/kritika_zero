/* 【模块职责】验证 L003 转职鉴权器的 7 母系全合法互转、SDB 优先、二转阶位一致与 8 类对抗拒单零脏写。
 * 【上游入口与下游输出】独立创建临时 SQLite 库，调用 L003ClassChangeAuthenticator 与 AwakeningProgressionDao。
 * 【线程模型与不变量】单线程隔离临时库运行；每次拒单均断言 character_inventory.stack_count 与 game_character.class_id 零变化。
 * 【安全修改指南（供人类与轻量 AI 阅读）】禁止放宽断言掩盖失败；新增职业或券种时补全合法矩阵与对抗用例。
 */

package org.jfzr.expansion;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.List;
import java.util.Map;
import org.jfzr.data.Database;
import org.jfzr.data.dao.AwakeningProgressionDao;
import org.jfzr.expansion.l003.L003ClassChangeAuthenticator;
import org.jfzr.expansion.l003.L003ClassChangeAuthenticator.AuthorizationReceipt;
import org.jfzr.expansion.l003.L003ClassChangeAuthenticator.Request;
import org.jfzr.expansion.l003.L003ErrorCode;
import org.jfzr.expansion.l003.L003RejectionException;
import org.jfzr.expansion.l003.L003VanillaLineageCatalog;
import org.jfzr.expansion.l003.L003VoucherCatalog;

public final class L003VoucherAndLineageTest {
  private record ClassSeed(int type, String id, String actionListId, String createable) {}

  private record FamilyCase(
      String family, String groupTicket, List<String> branches, Map<String, String> targetTickets) {}

  private static final List<ClassSeed> ALL_CLASSES =
      List.of(
          new ClassSeed(1, "WARRIOR", "WARRIOR", "true"),
          new ClassSeed(11, "GLADIBERSERKER", "WARRIOR", "false"),
          new ClassSeed(12, "DOOMBLADE", "WARRIOR", "false"),
          new ClassSeed(13, "GIGONGSA", "WARRIOR", "false"),
          new ClassSeed(111, "GLADIBERSERKER_EX", "WARRIOR", "false"),
          new ClassSeed(112, "DOOMBLADE_EX", "WARRIOR", "false"),
          new ClassSeed(2, "THIEF", "THIEF", "true"),
          new ClassSeed(21, "ASSASSIN", "THIEF", "false"),
          new ClassSeed(22, "RIPPER", "THIEF", "false"),
          new ClassSeed(23, "MISTRESSOFFENRIR", "THIEF", "false"),
          new ClassSeed(3, "MAGICGUNNER", "MAGICGUNNER", "true"),
          new ClassSeed(31, "DARKSTALKER", "MAGICGUNNER", "false"),
          new ClassSeed(32, "ICEMAGICIAN", "MAGICGUNNER", "false"),
          new ClassSeed(33, "ARCHITECT", "MAGICGUNNER", "false"),
          new ClassSeed(4, "F_SCYTHE_00", "F_SCYTHE_00", "true"),
          new ClassSeed(41, "F_SCYTHE_01", "F_SCYTHE_00", "false"),
          new ClassSeed(42, "F_SCYTHE_02", "F_SCYTHE_00", "false"),
          new ClassSeed(43, "F_SCYTHE_03", "F_SCYTHE_00", "false"),
          new ClassSeed(5, "F_LOLITA_00", "F_LOLITA_00", "true"),
          new ClassSeed(51, "F_LOLITA_01", "F_LOLITA_00", "false"),
          new ClassSeed(52, "F_LOLITA_02", "F_LOLITA_00", "false"),
          new ClassSeed(53, "F_LOLITA_03", "F_LOLITA_00", "false"),
          new ClassSeed(6, "MONK", "MONK", "true"),
          new ClassSeed(61, "BLACKLORD", "MONK", "false"),
          new ClassSeed(62, "GALAXYLORD", "MONK", "false"),
          new ClassSeed(63, "FIGHTER", "MONK", "false"),
          new ClassSeed(7, "F_WARRIOR", "F_WARRIOR", "true"),
          new ClassSeed(71, "F_DOOMBLADE", "F_WARRIOR", "false"),
          new ClassSeed(72, "F_GIGONGSA", "F_WARRIOR", "false"),
          new ClassSeed(81, "SIDECHARACTER1", "SIDECHARACTER1", "true"),
          new ClassSeed(811, "SIDECHARACTER1_EX", "SIDECHARACTER1", "false"),
          new ClassSeed(82, "SIDECHARACTER2", "SIDECHARACTER2", "true"),
          new ClassSeed(83, "SIDECHARACTER3", "SIDECHARACTER3", "true"),
          new ClassSeed(84, "SIDECHARACTER4", "SIDECHARACTER4", "true"),
          new ClassSeed(85, "SIDECHARACTER5", "SIDECHARACTER5", "true"));

  private static final List<FamilyCase> CONVERTIBLE_FAMILIES =
      List.of(
          new FamilyCase(
              "WARRIOR",
              "CN_Ticket_ClassChange_Group_WA_01_Bind",
              List.of("GLADIBERSERKER", "DOOMBLADE", "GIGONGSA"),
              Map.of(
                  "GLADIBERSERKER", "CN_Ticket_ClassChange_Target_GB_01_Bind",
                  "DOOMBLADE", "CN_Ticket_ClassChange_Target_DB_01_Bind",
                  "GIGONGSA", "CN_Ticket_ClassChange_Target_GI_01_Bind")),
          new FamilyCase(
              "THIEF",
              "CN_Ticket_ClassChange_Group_TH_01_Bind",
              List.of("ASSASSIN", "RIPPER", "MISTRESSOFFENRIR"),
              Map.of(
                  "ASSASSIN", "CN_Ticket_ClassChange_Target_AS_01_Bind",
                  "RIPPER", "CN_Ticket_ClassChange_Target_RI_01_Bind",
                  "MISTRESSOFFENRIR", "CN_Ticket_ClassChange_Target_MF_01_Bind")),
          new FamilyCase(
              "MAGICGUNNER",
              "CN_Ticket_ClassChange_Group_MG_01_Bind",
              List.of("DARKSTALKER", "ICEMAGICIAN", "ARCHITECT"),
              Map.of(
                  "DARKSTALKER", "CN_Ticket_ClassChange_Target_DS_01_Bind",
                  "ICEMAGICIAN", "CN_Ticket_ClassChange_Target_IM_01_Bind",
                  "ARCHITECT", "CN_Ticket_ClassChange_Target_AR_01_Bind")),
          new FamilyCase(
              "F_SCYTHE_00",
              "CN_Ticket_ClassChange_Group_SC_01_Bind",
              List.of("F_SCYTHE_01", "F_SCYTHE_03"),
              Map.of(
                  "F_SCYTHE_01", "CN_Ticket_ClassChange_Target_TS_01_Bind",
                  "F_SCYTHE_03", "CN_Ticket_ClassChange_Target_VA_01_Bind")),
          new FamilyCase(
              "F_LOLITA_00",
              "CN_Ticket_ClassChange_Group_LO_01_Bind",
              List.of("F_LOLITA_01", "F_LOLITA_02", "F_LOLITA_03"),
              Map.of(
                  "F_LOLITA_01", "CN_Ticket_ClassChange_Target_L1_01_Bind",
                  "F_LOLITA_02", "CN_Ticket_ClassChange_Target_L2_01_Bind",
                  "F_LOLITA_03", "CN_Ticket_ClassChange_Target_L3_01_Bind")),
          new FamilyCase(
              "MONK",
              "CN_Ticket_ClassChange_Group_MO_01_Bind",
              List.of("BLACKLORD", "GALAXYLORD", "FIGHTER"),
              Map.of(
                  "BLACKLORD", "CN_Ticket_ClassChange_Target_M1_01_Bind",
                  "GALAXYLORD", "CN_Ticket_ClassChange_Target_M2_01_Bind",
                  "FIGHTER", "CN_Ticket_ClassChange_Target_M3_01_Bind")),
          new FamilyCase(
              "F_WARRIOR",
              "CN_Ticket_ClassChange_Group_FW_02_Bind",
              List.of("F_DOOMBLADE", "F_GIGONGSA"),
              Map.of(
                  "F_DOOMBLADE", "CN_Ticket_ClassChange_Target_FD_02_Bind",
                  "F_GIGONGSA", "CN_Ticket_ClassChange_Target_FG_02_Bind")));

  public static void main(String[] args) throws Exception {
    Path workDir = Files.createTempDirectory("l003-auth-test-");
    try {
      testAllSevenFamiliesPairwiseMatrix(workDir.resolve("matrix.db"));
      testExTierAndAwakeningParity(workDir.resolve("awakening.db"));
      testActivePromotionQuestAndNumericCreateable(workDir.resolve("quest-createable.db"));
      testSdbClassChangeItemInfoPriority(workDir.resolve("sdb.db"));
      testSdbMissingVoucherTypeGroupAndZeroBounds(workDir.resolve("sdb-group-zero.db"));
      testAdversarialSideAndBaseAndLineage(workDir.resolve("adversarial-lineage.db"));
      testAdversarialVouchersAndOwnership(workDir.resolve("adversarial-voucher.db"));
      System.out.println("L003VoucherAndLineageTest: ALL PASSED");
    } finally {
      deleteTree(workDir);
    }
  }

  private static void testAllSevenFamiliesPairwiseMatrix(Path dbPath) throws Exception {
    try (Database db = openInitializedDb(dbPath)) {
      long charId = 100L;
      int verifiedPairs = 0;
      for (FamilyCase family : CONVERTIBLE_FAMILIES) {
        for (String from : family.branches()) {
          for (String to : family.branches()) {
            if (!from.equals(to)) {
              verifyPairWithBothVouchers(db, charId++, family, from, to);
              verifiedPairs++;
            }
          }
        }
      }
      check(verifiedPairs == 34, "Expected 34 legal pairwise transitions, got " + verifiedPairs);
    }
  }

  private static void verifyPairWithBothVouchers(
      Database db, long charId, FamilyCase family, String from, String to) throws Exception {
    insertCharacter(db, charId, classTypeOf(from), 50);
    long groupRow = insertInventory(db, charId, 2, 0, family.groupTicket(), 2, 0, null);
    AuthorizationReceipt r1 =
        L003ClassChangeAuthenticator.authenticateAndConsume(
            db, new Request(charId, 2, 0, groupRow, to));
    check(r1.lineage().oldClassId().equals(from), "Old class mismatch");
    check(r1.lineage().nextClassId().equals(to), "Next class mismatch");
    check(r1.consumedItem().remaining() == 1, "Group voucher stack should decrement to 1");
    check(readStackCount(db, groupRow) == 1, "DB stack_count should be 1");

    String targetTicket = family.targetTickets().get(to);
    long targetRow = insertInventory(db, charId, 2, 1, targetTicket, 1, 0, "2099-01-01 00:00:00");
    AuthorizationReceipt r2 =
        L003ClassChangeAuthenticator.authenticateAndConsume(
            db, new Request(charId, 2, 1, targetRow, to));
    check(r2.consumedItem().remaining() == 0, "Target voucher should deplete to 0");
    check(readStackCount(db, targetRow) == -1, "Depleted voucher row should be deleted");
  }

  private static void testExTierAndAwakeningParity(Path dbPath) throws Exception {
    try (Database db = openInitializedDb(dbPath)) {
      insertCharacter(db, 201L, classTypeOf("GLADIBERSERKER"), 70);
      long row1 = insertInventory(db, 201L, 2, 0, "CN_Ticket_ClassChange_Group_WA_01_Bind", 3, 0, null);
      assertRejectedZeroMutation(
          db,
          new Request(201L, 2, 0, row1, "DOOMBLADE_EX"),
          L003ErrorCode.TIER_MISMATCH_FORBIDDEN,
          row1,
          3,
          201L,
          classTypeOf("GLADIBERSERKER"));

      insertCharacter(db, 202L, classTypeOf("GLADIBERSERKER_EX"), 70);
      long row2 = insertInventory(db, 202L, 2, 0, "CN_Ticket_ClassChange_Group_WA_01_Bind", 3, 0, null);
      assertRejectedZeroMutation(
          db,
          new Request(202L, 2, 0, row2, "DOOMBLADE"),
          L003ErrorCode.TIER_MISMATCH_FORBIDDEN,
          row2,
          3,
          202L,
          classTypeOf("GLADIBERSERKER_EX"));

      AuthorizationReceipt unawakenedExReceipt =
          L003ClassChangeAuthenticator.authenticateAndConsume(
              db, new Request(202L, 2, 0, row2, "DOOMBLADE_EX"));
      check(unawakenedExReceipt.lineage().promotionTier() == 2, "Expected tier 2 for unawakened EX");
      check(!unawakenedExReceipt.lineage().awakened(), "Unawakened EX must keep awakened=false");
      check(!AwakeningProgressionDao.read(db, 202L).awakened(), "DB awakening state must stay false");
      check(readStackCount(db, row2) == 2, "Unawakened EX voucher should decrement from 3 to 2");

      try (Connection conn = db.open()) {
        AwakeningProgressionDao.setAwakened(conn, 202L, true);
      }
      assertRejectedZeroMutation(
          db,
          new Request(202L, 2, 0, row2, "DOOMBLADE"),
          L003ErrorCode.TIER_MISMATCH_FORBIDDEN,
          row2,
          2,
          202L,
          classTypeOf("GLADIBERSERKER_EX"));

      AuthorizationReceipt exReceipt =
          L003ClassChangeAuthenticator.authenticateAndConsume(
              db, new Request(202L, 2, 0, row2, "DOOMBLADE_EX"));
      check(exReceipt.lineage().promotionTier() == 2, "Expected tier 2");
      check(exReceipt.lineage().awakened(), "Expected awakened state");
      check(readStackCount(db, row2) == 1, "EX voucher should decrement from 2 to 1");
    }
  }

  private static void testActivePromotionQuestAndNumericCreateable(Path dbPath) throws Exception {
    try (Database db = openInitializedDb(dbPath)) {
      exec(
          db,
          "CREATE TABLE character_quest("
              + "character_id INTEGER NOT NULL, quest_id TEXT NOT NULL, state TEXT NOT NULL, "
              + "quest_type TEXT)");
      exec(
          db,
          "CREATE TABLE quest_rule_definition("
              + "quest_id TEXT PRIMARY KEY, category TEXT, level INTEGER, definition_xml TEXT)");

      exec(
          db,
          "INSERT INTO quest_rule_definition VALUES("
              + "'Q_WARRIOR_TRIAL_01', 'MAIN', 65, "
              + "'<item><CompleteReward><ChangeClass value=\"GLADIBERSERKER_EX\"/></CompleteReward></item>')");
      exec(
          db,
          "INSERT INTO quest_rule_definition VALUES("
              + "'Q_DAILY_CLEAR_01', 'DAILY', 65, '<item><CompleteReward><Exp value=\"100\"/></CompleteReward></item>')");

      insertCharacter(db, 250L, classTypeOf("GLADIBERSERKER"), 65);
      long row250 = insertInventory(db, 250L, 2, 0, "CN_Ticket_ClassChange_Group_WA_01_Bind", 3, 0, null);
      exec(
          db,
          "INSERT INTO character_quest(character_id, quest_id, state, quest_type) "
              + "VALUES(250, 'Q_WARRIOR_TRIAL_01', 'ACCEPTED', '主线')");
      assertRejectedZeroMutation(
          db,
          new Request(250L, 2, 0, row250, "DOOMBLADE"),
          L003ErrorCode.ACTIVE_PROMOTION_QUEST_FORBIDDEN,
          row250,
          3,
          250L,
          classTypeOf("GLADIBERSERKER"));

      exec(
          db,
          "UPDATE character_quest SET state = 'COMPLETABLE' "
              + "WHERE character_id = 250 AND quest_id = 'Q_WARRIOR_TRIAL_01'");
      assertRejectedZeroMutation(
          db,
          new Request(250L, 2, 0, row250, "DOOMBLADE"),
          L003ErrorCode.ACTIVE_PROMOTION_QUEST_FORBIDDEN,
          row250,
          3,
          250L,
          classTypeOf("GLADIBERSERKER"));

      exec(
          db,
          "UPDATE character_quest SET state = 'COMPLETED' "
              + "WHERE character_id = 250 AND quest_id = 'Q_WARRIOR_TRIAL_01'");
      exec(
          db,
          "INSERT INTO character_quest(character_id, quest_id, state, quest_type) "
              + "VALUES(250, 'Q_AWAKENING_TRIAL', 'ACCEPTED', NULL)");
      assertRejectedZeroMutation(
          db,
          new Request(250L, 2, 0, row250, "DOOMBLADE"),
          L003ErrorCode.ACTIVE_PROMOTION_QUEST_FORBIDDEN,
          row250,
          3,
          250L,
          classTypeOf("GLADIBERSERKER"));

      exec(
          db,
          "UPDATE character_quest SET state = 'AVAILABLE' "
              + "WHERE character_id = 250 AND quest_id = 'Q_AWAKENING_TRIAL'");
      exec(
          db,
          "INSERT INTO character_quest(character_id, quest_id, state, quest_type) "
              + "VALUES(250, 'Q_DAILY_CLEAR_01', 'ACCEPTED', '每日')");
      AuthorizationReceipt okAfterQuests =
          L003ClassChangeAuthenticator.authenticateAndConsume(
              db, new Request(250L, 2, 0, row250, "DOOMBLADE"));
      check(okAfterQuests.lineage().nextClassId().equals("DOOMBLADE"), "Unrelated quest should pass");
      check(readStackCount(db, row250) == 2, "Voucher should decrement after clearing promo quests");

      exec(db, "UPDATE ClassInfo SET IsCreateableClass = '1' WHERE Id = 'WARRIOR'");
      insertCharacter(db, 251L, classTypeOf("WARRIOR"), 20);
      long row251 = insertInventory(db, 251L, 2, 0, "CN_Ticket_ClassChange_Group_WA_01_Bind", 2, 0, null);
      assertRejectedZeroMutation(
          db,
          new Request(251L, 2, 0, row251, "DOOMBLADE"),
          L003ErrorCode.UNPROMOTED_BASE_CLASS,
          row251,
          2,
          251L,
          classTypeOf("WARRIOR"));
      assertRejectedZeroMutation(
          db,
          new Request(250L, 2, 0, row250, "WARRIOR"),
          L003ErrorCode.TARGET_IS_BASE_CLASS,
          row250,
          2,
          250L,
          classTypeOf("GLADIBERSERKER"));
    }
  }

  private static void testSdbClassChangeItemInfoPriority(Path dbPath) throws Exception {
    try (Database db = openInitializedDb(dbPath)) {
      exec(
          db,
          "CREATE TABLE ClassChangeItemInfo("
              + "ItemId TEXT PRIMARY KEY, VoucherType TEXT, TargetClassId TEXT, "
              + "MinLevel INTEGER, MaxLevel INTEGER)");
      exec(
          db,
          "INSERT INTO ClassChangeItemInfo VALUES("
              + "'SDB_CUSTOM_DB_TICKET', 'TARGET', 'DOOMBLADE', 30, 60)");
      insertItemInfo(db, 9001L, "SDB_CUSTOM_DB_TICKET");

      insertCharacter(db, 301L, classTypeOf("GLADIBERSERKER"), 25);
      long rowLow = insertInventory(db, 301L, 2, 0, "SDB_CUSTOM_DB_TICKET", 1, 0, null);
      assertRejectedZeroMutation(
          db,
          new Request(301L, 2, 0, rowLow, "DOOMBLADE"),
          L003ErrorCode.VOUCHER_LEVEL_OUT_OF_RANGE,
          rowLow,
          1,
          301L,
          classTypeOf("GLADIBERSERKER"));

      insertCharacter(db, 302L, classTypeOf("GLADIBERSERKER"), 45);
      long rowOk = insertInventory(db, 302L, 2, 0, "SDB_CUSTOM_DB_TICKET", 2, 0, null);
      AuthorizationReceipt receipt =
          L003ClassChangeAuthenticator.authenticateAndConsume(
              db, new Request(302L, 2, 0, rowOk, "DOOMBLADE"));
      check(
          receipt.voucher().ruleSource() == L003VoucherCatalog.RuleSource.SDB_CLASS_CHANGE_ITEM_INFO,
          "Expected SDB rule source");
      check(readStackCount(db, rowOk) == 1, "SDB voucher should decrement to 1");

      long unlistedVanillaRow =
          insertInventory(db, 302L, 2, 1, "CN_Ticket_ClassChange_Group_WA_01_Bind", 2, 0, null);
      AuthorizationReceipt fallbackReceipt =
          L003ClassChangeAuthenticator.authenticateAndConsume(
              db, new Request(302L, 2, 1, unlistedVanillaRow, "DOOMBLADE"));
      check(
          fallbackReceipt.voucher().ruleSource() == L003VoucherCatalog.RuleSource.VANILLA_WHITELIST,
          "Partial SDB table must fall back to vanilla 72-voucher catalog");
      check(readStackCount(db, unlistedVanillaRow) == 1, "Fallback vanilla voucher should decrement");

      long nonVoucherRow = insertInventory(db, 302L, 2, 2, "HP_Potion_Small", 5, 0, null);
      assertRejectedZeroMutation(
          db,
          new Request(302L, 2, 2, nonVoucherRow, "DOOMBLADE"),
          L003ErrorCode.NOT_A_CLASS_CHANGE_VOUCHER,
          nonVoucherRow,
          5,
          302L,
          classTypeOf("GLADIBERSERKER"));
    }
  }

  private static void testSdbMissingVoucherTypeGroupAndZeroBounds(Path dbPath) throws Exception {
    try (Database db = openInitializedDb(dbPath)) {
      exec(
          db,
          "CREATE TABLE ClassChangeItemInfo("
              + "ItemId TEXT PRIMARY KEY, AllowedClasses TEXT, "
              + "LimitMinLevel INTEGER, LimitMaxLevel INTEGER)");
      exec(
          db,
          "INSERT INTO ClassChangeItemInfo VALUES("
              + "'SDB_GROUP_ZERO_BOUNDS', 'GLADIBERSERKER,DOOMBLADE,GIGONGSA', 0, 0)");
      insertItemInfo(db, 9002L, "SDB_GROUP_ZERO_BOUNDS");

      insertCharacter(db, 310L, classTypeOf("GLADIBERSERKER"), 70);
      long rowHigh = insertInventory(db, 310L, 2, 0, "SDB_GROUP_ZERO_BOUNDS", 2, 0, null);
      AuthorizationReceipt highReceipt =
          L003ClassChangeAuthenticator.authenticateAndConsume(
              db, new Request(310L, 2, 0, rowHigh, "DOOMBLADE"));
      check(
          highReceipt.voucher().ruleSource()
              == L003VoucherCatalog.RuleSource.SDB_CLASS_CHANGE_ITEM_INFO,
          "Expected SDB rule source for multi-target voucher without VoucherType");
      check(
          highReceipt.voucher().voucherKind() == L003VanillaLineageCatalog.VoucherKind.GROUP,
          "Multi-target AllowedClasses without VoucherType must infer GROUP");
      check(readStackCount(db, rowHigh) == 1, "Zero-bound GROUP voucher should decrement for Lv70");

      insertCharacter(db, 311L, classTypeOf("GLADIBERSERKER"), 10);
      long rowLow = insertInventory(db, 311L, 2, 0, "SDB_GROUP_ZERO_BOUNDS", 1, 0, null);
      AuthorizationReceipt lowReceipt =
          L003ClassChangeAuthenticator.authenticateAndConsume(
              db, new Request(311L, 2, 0, rowLow, "GIGONGSA"));
      check(
          lowReceipt.voucher().voucherKind() == L003VanillaLineageCatalog.VoucherKind.GROUP,
          "Zero LimitMinLevel should allow low-level promoted character");
      check(readStackCount(db, rowLow) == -1, "Depleted zero-bound voucher should be deleted");
    }
  }

  private static void testAdversarialSideAndBaseAndLineage(Path dbPath) throws Exception {
    try (Database db = openInitializedDb(dbPath)) {
      long cid = 400L;
      for (String side :
          List.of(
              "SIDECHARACTER1",
              "SIDECHARACTER1_EX",
              "SIDECHARACTER2",
              "SIDECHARACTER3",
              "SIDECHARACTER4",
              "SIDECHARACTER5")) {
        insertCharacter(db, cid, classTypeOf(side), 60);
        long row = insertInventory(db, cid, 2, 0, "CN_Ticket_ClassChange_Group_WA_01_Bind", 2, 0, null);
        assertRejectedZeroMutation(
            db,
            new Request(cid, 2, 0, row, "DOOMBLADE"),
            L003ErrorCode.SIDE_CHARACTER_FORBIDDEN,
            row,
            2,
            cid,
            classTypeOf(side));
        cid++;
      }

      for (FamilyCase family : CONVERTIBLE_FAMILIES) {
        insertCharacter(db, cid, classTypeOf(family.family()), 20);
        long row = insertInventory(db, cid, 2, 0, family.groupTicket(), 2, 0, null);
        assertRejectedZeroMutation(
            db,
            new Request(cid, 2, 0, row, family.branches().get(0)),
            L003ErrorCode.UNPROMOTED_BASE_CLASS,
            row,
            2,
            cid,
            classTypeOf(family.family()));
        cid++;
      }

      insertCharacter(db, 450L, classTypeOf("DOOMBLADE"), 50);
      long row = insertInventory(db, 450L, 2, 0, "CN_Ticket_ClassChange_Group_WA_01_Bind", 4, 0, null);
      assertRejectedZeroMutation(
          db, new Request(450L, 2, 0, row, "ARCHITECT"),
          L003ErrorCode.CROSS_LINEAGE_FORBIDDEN, row, 4, 450L, classTypeOf("DOOMBLADE"));
      assertRejectedZeroMutation(
          db, new Request(450L, 2, 0, row, "DOOMBLADE"),
          L003ErrorCode.SAME_CLASS_FORBIDDEN, row, 4, 450L, classTypeOf("DOOMBLADE"));
      assertRejectedZeroMutation(
          db, new Request(450L, 2, 0, row, "WARRIOR"),
          L003ErrorCode.TARGET_IS_BASE_CLASS, row, 4, 450L, classTypeOf("DOOMBLADE"));

      insertCharacter(db, 451L, classTypeOf("F_SCYTHE_01"), 50);
      long scRow = insertInventory(db, 451L, 2, 0, "CN_Ticket_ClassChange_Group_SC_01_Bind", 2, 0, null);
      assertRejectedZeroMutation(
          db, new Request(451L, 2, 0, scRow, "F_SCYTHE_02"),
          L003ErrorCode.UNSUPPORTED_CLASS_BRANCH, scRow, 2, 451L, classTypeOf("F_SCYTHE_01"));
    }
  }

  private static void testAdversarialVouchersAndOwnership(Path dbPath) throws Exception {
    try (Database db = openInitializedDb(dbPath)) {
      insertCharacter(db, 501L, classTypeOf("GLADIBERSERKER"), 50);
      insertCharacter(db, 502L, classTypeOf("GLADIBERSERKER"), 50);
      insertCharacter(db, 503L, classTypeOf("GLADIBERSERKER"), 14);
      insertCharacter(db, 504L, classTypeOf("GLADIBERSERKER"), 76);

      long potionRow = insertInventory(db, 501L, 2, 0, "HP_Potion_Small", 10, 0, null);
      assertRejectedZeroMutation(
          db, new Request(501L, 2, 0, potionRow, "DOOMBLADE"),
          L003ErrorCode.NOT_A_CLASS_CHANGE_VOUCHER, potionRow, 10, 501L, classTypeOf("GLADIBERSERKER"));

      long matRow = insertInventory(db, 501L, 2, 1, "Bound_Enhancement_Stone", 5, 0, null);
      assertRejectedZeroMutation(
          db, new Request(501L, 2, 1, matRow, "DOOMBLADE"),
          L003ErrorCode.NOT_A_CLASS_CHANGE_VOUCHER, matRow, 5, 501L, classTypeOf("GLADIBERSERKER"));

      long boxRow = insertInventory(db, 501L, 2, 2, "CN_Box_ClassChange_Choice_01_Bind", 1, 0, null);
      assertRejectedZeroMutation(
          db, new Request(501L, 2, 2, boxRow, "DOOMBLADE"),
          L003ErrorCode.NOT_A_CLASS_CHANGE_VOUCHER, boxRow, 1, 501L, classTypeOf("GLADIBERSERKER"));

      long expiredRow =
          insertInventory(db, 501L, 2, 3, "CN_Ticket_ClassChange_Target_DB_01_Bind", 2, 0, "2020-01-01 00:00:00");
      assertRejectedZeroMutation(
          db, new Request(501L, 2, 3, expiredRow, "DOOMBLADE"),
          L003ErrorCode.VOUCHER_EXPIRED, expiredRow, 2, 501L, classTypeOf("GLADIBERSERKER"));

      long badExpireRow =
          insertInventory(db, 501L, 2, 4, "CN_Ticket_ClassChange_Target_DB_01_Bind", 2, 0, "NOT_A_DATE");
      assertRejectedZeroMutation(
          db, new Request(501L, 2, 4, badExpireRow, "DOOMBLADE"),
          L003ErrorCode.VOUCHER_EXPIRED, badExpireRow, 2, 501L, classTypeOf("GLADIBERSERKER"));

      long equippedRow =
          insertInventory(db, 501L, 2, 5, "CN_Ticket_ClassChange_Target_DB_01_Bind", 1, 1, null);
      assertRejectedZeroMutation(
          db, new Request(501L, 2, 5, equippedRow, "DOOMBLADE"),
          L003ErrorCode.INVENTORY_ITEM_EQUIPPED, equippedRow, 1, 501L, classTypeOf("GLADIBERSERKER"));

      long wrongTargetRow =
          insertInventory(db, 501L, 2, 6, "CN_Ticket_ClassChange_Target_GI_01_Bind", 3, 0, null);
      assertRejectedZeroMutation(
          db, new Request(501L, 2, 6, wrongTargetRow, "DOOMBLADE"),
          L003ErrorCode.VOUCHER_TARGET_MISMATCH, wrongTargetRow, 3, 501L, classTypeOf("GLADIBERSERKER"));

      long ownedBy501 =
          insertInventory(db, 501L, 2, 7, "CN_Ticket_ClassChange_Target_DB_01_Bind", 2, 0, null);
      assertRejectedZeroMutation(
          db, new Request(502L, 2, 7, ownedBy501, "DOOMBLADE"),
          L003ErrorCode.INVENTORY_OWNERSHIP_MISMATCH, ownedBy501, 2, 502L, classTypeOf("GLADIBERSERKER"));

      long lowLvlRow =
          insertInventory(db, 503L, 2, 0, "CN_Ticket_ClassChange_AllLevel_Target_DB_01_Bind", 2, 0, null);
      assertRejectedZeroMutation(
          db, new Request(503L, 2, 0, lowLvlRow, "DOOMBLADE"),
          L003ErrorCode.VOUCHER_LEVEL_OUT_OF_RANGE, lowLvlRow, 2, 503L, classTypeOf("GLADIBERSERKER"));

      long highLvlRow =
          insertInventory(db, 504L, 2, 0, "CN_Ticket_ClassChange_AllLevel_Target_DB_01_Bind", 2, 0, null);
      assertRejectedZeroMutation(
          db, new Request(504L, 2, 0, highLvlRow, "DOOMBLADE"),
          L003ErrorCode.VOUCHER_LEVEL_OUT_OF_RANGE, highLvlRow, 2, 504L, classTypeOf("GLADIBERSERKER"));

      long tamperedRow =
          insertInventory(db, 501L, 2, 8, "CN_Ticket_ClassChange_Target_DB_01_Bind", 2, 0, null);
      exec(db, "UPDATE character_inventory SET item_row_id = 999999 WHERE id = " + tamperedRow);
      assertRejectedZeroMutation(
          db, new Request(501L, 2, 8, tamperedRow, "DOOMBLADE"),
          L003ErrorCode.ITEM_METADATA_MISMATCH, tamperedRow, 2, 501L, classTypeOf("GLADIBERSERKER"));
    }
  }

  private static void assertRejectedZeroMutation(
      Database db,
      Request request,
      L003ErrorCode expectedCode,
      long invRowId,
      int expectedStack,
      long characterId,
      int expectedClassId)
      throws Exception {
    try {
      L003ClassChangeAuthenticator.authenticateAndConsume(db, request);
      throw new AssertionError("Expected rejection " + expectedCode + " but succeeded");
    } catch (L003RejectionException rejected) {
      check(
          rejected.errorCode() == expectedCode,
          "Expected " + expectedCode + " but got " + rejected.errorCode() + ": " + rejected.getMessage());
    }
    check(readStackCount(db, invRowId) == expectedStack, "stack_count mutated after rejection");
    check(readClassId(db, characterId) == expectedClassId, "class_id mutated after rejection");
  }

  private static Database openInitializedDb(Path dbPath) throws Exception {
    Database db = new Database(dbPath.toString());
    exec(
        db,
        "CREATE TABLE game_character(id INTEGER PRIMARY KEY, class_id INTEGER NOT NULL, level INTEGER NOT NULL)");
    exec(
        db,
        "CREATE TABLE ClassInfo(row_id INTEGER PRIMARY KEY, Id TEXT NOT NULL, ClassType TEXT NOT NULL, "
            + "ActionListId TEXT NOT NULL, IsCreateableClass TEXT NOT NULL)");
    exec(db, "CREATE TABLE ItemInfo(row_id INTEGER PRIMARY KEY, Id TEXT NOT NULL UNIQUE)");
    exec(
        db,
        "CREATE TABLE character_inventory("
            + "id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER NOT NULL, "
            + "slot_key INTEGER NOT NULL DEFAULT 0, slot_index INTEGER NOT NULL, "
            + "item_serial INTEGER NOT NULL DEFAULT 1, item_id TEXT NOT NULL, "
            + "item_row_id INTEGER NOT NULL DEFAULT 0, stack_count INTEGER NOT NULL DEFAULT 1, "
            + "equipped INTEGER NOT NULL DEFAULT 0, expire_time TEXT, tab INTEGER NOT NULL DEFAULT 0)");
    seedClassesAndItems(db);
    return db;
  }

  private static void seedClassesAndItems(Database db) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps =
            conn.prepareStatement(
                "INSERT INTO ClassInfo(row_id, Id, ClassType, ActionListId, IsCreateableClass) "
                    + "VALUES(?, ?, ?, ?, ?)")) {
      int rowId = 1;
      for (ClassSeed seed : ALL_CLASSES) {
        ps.setInt(1, rowId++);
        ps.setString(2, seed.id());
        ps.setString(3, String.valueOf(seed.type()));
        ps.setString(4, seed.actionListId());
        ps.setString(5, seed.createable());
        ps.executeUpdate();
      }
    }
    long itemRowId = 1L;
    for (FamilyCase family : CONVERTIBLE_FAMILIES) {
      insertItemInfo(db, itemRowId++, family.groupTicket());
      for (String ticket : family.targetTickets().values()) {
        insertItemInfo(db, itemRowId++, ticket);
      }
    }
    insertItemInfo(db, itemRowId++, "CN_Ticket_ClassChange_AllLevel_Target_DB_01_Bind");
    insertItemInfo(db, itemRowId++, "CN_Box_ClassChange_Choice_01_Bind");
    insertItemInfo(db, itemRowId++, "HP_Potion_Small");
    insertItemInfo(db, itemRowId, "Bound_Enhancement_Stone");
  }

  private static void insertItemInfo(Database db, long rowId, String itemId) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps =
            conn.prepareStatement("INSERT OR IGNORE INTO ItemInfo(row_id, Id) VALUES(?, ?)")) {
      ps.setLong(1, rowId);
      ps.setString(2, itemId);
      ps.executeUpdate();
    }
  }

  private static void insertCharacter(Database db, long id, int classId, int level) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps =
            conn.prepareStatement("INSERT INTO game_character(id, class_id, level) VALUES(?, ?, ?)")) {
      ps.setLong(1, id);
      ps.setInt(2, classId);
      ps.setInt(3, level);
      ps.executeUpdate();
    }
  }

  private static long insertInventory(
      Database db,
      long characterId,
      int tab,
      int slot,
      String itemId,
      int stack,
      int equipped,
      String expireTime)
      throws Exception {
    long itemRowId = lookupItemRowId(db, itemId);
    try (Connection conn = db.open();
        PreparedStatement ps =
            conn.prepareStatement(
                "INSERT INTO character_inventory("
                    + "character_id, slot_index, item_id, item_row_id, stack_count, equipped, expire_time, tab) "
                    + "VALUES(?, ?, ?, ?, ?, ?, ?, ?)",
                Statement.RETURN_GENERATED_KEYS)) {
      ps.setLong(1, characterId);
      ps.setInt(2, slot);
      ps.setString(3, itemId);
      ps.setLong(4, itemRowId);
      ps.setInt(5, stack);
      ps.setInt(6, equipped);
      ps.setString(7, expireTime);
      ps.setInt(8, tab);
      ps.executeUpdate();
      try (ResultSet keys = ps.getGeneratedKeys()) {
        check(keys.next(), "Failed to retrieve inventory row id");
        return keys.getLong(1);
      }
    }
  }

  private static long lookupItemRowId(Database db, String itemId) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement("SELECT row_id FROM ItemInfo WHERE Id = ?")) {
      ps.setString(1, itemId);
      try (ResultSet rows = ps.executeQuery()) {
        check(rows.next(), "Missing ItemInfo seed for " + itemId);
        return rows.getLong(1);
      }
    }
  }

  private static int readStackCount(Database db, long rowId) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps =
            conn.prepareStatement("SELECT stack_count FROM character_inventory WHERE id = ?")) {
      ps.setLong(1, rowId);
      try (ResultSet rows = ps.executeQuery()) {
        return rows.next() ? rows.getInt(1) : -1;
      }
    }
  }

  private static int readClassId(Database db, long characterId) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps =
            conn.prepareStatement("SELECT class_id FROM game_character WHERE id = ?")) {
      ps.setLong(1, characterId);
      try (ResultSet rows = ps.executeQuery()) {
        check(rows.next(), "Character missing: " + characterId);
        return rows.getInt(1);
      }
    }
  }

  private static int classTypeOf(String classId) {
    for (ClassSeed seed : ALL_CLASSES) {
      if (seed.id().equals(classId)) {
        return seed.type();
      }
    }
    throw new IllegalArgumentException("Unknown seed class: " + classId);
  }

  private static void exec(Database db, String sql) throws Exception {
    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      st.execute(sql);
    }
  }

  private static void check(boolean ok, String message) {
    if (!ok) {
      throw new AssertionError(message);
    }
  }

  private static void deleteTree(Path root) throws Exception {
    try (var walk = Files.walk(root)) {
      var paths = walk.sorted((a, b) -> b.compareTo(a)).toList();
      for (Path p : paths) {
        Files.deleteIfExists(p);
      }
    }
  }
}
