/* 【模块职责】在隔离 SQLite 上验证 Wave 4 QuestSystem 五条辅助协议(0x1B6D/0x32B1/0x64AD/0x90A7/0xB46D)的真实校验、幂等发奖与失败推包构造。
 * 【上游入口与下游输出】创建临时 Database，经 P12ProgressionMiscService 与 P12WaveRouter 派发请求，校验 SQLite 持久态与 0x0CE1/0x1860 线协议解码。
 * 【线程模型与不变量】单测独占临时库并在结束时清理；不读取真实存档，严格验证事务回滚、防重领与空包零副作用。
 * 【安全修改指南（供人类与轻量 AI 阅读）】运行 python3 server-source/build.py 后编译并执行 org.jfzr.feature.QuestWave4AuxiliaryRegression。
 */

package org.jfzr.feature;

import io.netty.channel.embedded.EmbeddedChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.data.dao.QuestEligibilityRules;
import org.jfzr.data.dao.QuestRulesDao;
import org.jfzr.protocol.FrameCodec;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.session.Session;

public final class QuestWave4AuxiliaryRegression {
  private static final byte[] EMPTY = new byte[0];
  private static final int OP_EVENT_ACTIVATED = P12ProgressionMiscService.OP_QUEST_EVENT_ACTIVATED;
  private static final int OP_REGET_REWARD = P12ProgressionMiscService.OP_QUEST_REGET_ACCEPT_REWARD;
  private static final int OP_ACCEPTING_ITEM =
      P12ProgressionMiscService.OP_QUEST_REQUEST_ACCEPTING_ITEM;
  private static final int OP_TELEPORT = P12ProgressionMiscService.OP_QUEST_TELEPORT_VILLAGE;
  private static final int OP_DAILY_PVP = P12ProgressionMiscService.OP_QUEST_DAILY_PVP_REWARD;

  private final Database db;
  private final P12WaveStateDao dao;
  private int assertions;

  private QuestWave4AuxiliaryRegression(Database db) throws Exception {
    this.db = db;
    db.applySchema();
    initTablesAndFixtures(db);
    this.dao = new P12WaveStateDao(db, P12WaveRouter.batchEngineFor(db));
  }

  public static void main(String[] args) throws Exception {
    Path dbFile = Files.createTempFile("quest-wave4-aux-", ".db");
    try (Database database = new Database(dbFile.toString())) {
      QuestWave4AuxiliaryRegression suite = new QuestWave4AuxiliaryRegression(database);
      suite.runAll();
      P12WaveRouter.shutdownBatchEngine(database);
      System.out.println(
          "QuestWave4AuxiliaryRegression PASS (" + suite.assertions + " assertions)");
    } finally {
      Files.deleteIfExists(dbFile);
      Files.deleteIfExists(Path.of(dbFile + "-wal"));
      Files.deleteIfExists(Path.of(dbFile + "-shm"));
    }
  }

  private void runAll() throws Exception {
    testFailurePushRoundTripCodecs();
    testRegetAcceptRewardPositiveAndNegative();
    testRegetAcceptRewardPossessionAndDeficitGuards();
    testRequestAcceptingItemPositiveAndNegative();
    testRequestAcceptingItemEligibilityAndFallbackGuards();
    testNonDailyOnceCycleAndDailyCycleIdempotency();
    testArchivedCycleRenewalAndLegacyWeeklyCompat();
    testRepeatQuestCycleLockAndLimitGuard();
    testAcceptConditionLicensesAndAcceptingItemsNode();
    testRegetAcceptRewardAuthoritativeCycles();
    testDailyPvpRewardPositiveAndNegative();
    testDailyPvpFallbackWithoutHistoryTable();
    testTeleportToVillagePositiveAndNegative();
    testEventActivatedQuestsPositiveAndNegative();
    testEmptyProbesAndUnsupportedSystemZeroFakeCounters();
    testOnlineRouterFailurePushDelivery();
  }

  private void testFailurePushRoundTripCodecs() {
    Packet p0ce1 = P12ProgressionMiscService.buildRequestQuestAcceptingItemFailedPush(
        QuestWave4AuxiliaryService.FAIL_POSSESSION_LIMIT_OR_FULL);
    check(
        p0ce1.opcode() == P12ProgressionMiscService.S2C_QUEST_ACCEPTING_ITEM_FAILED,
        "0x0CE1 opcode matches");
    Map<String, Object> decoded0ce1 =
        P12BinaryWireCodec.decodeS2c(p0ce1.opcode(), p0ce1.body());
    check(decoded0ce1 != null, "0x0CE1 decoded non-null");
    check(
        ((Number) decoded0ce1.get("ResultType")).intValue()
            == QuestWave4AuxiliaryService.FAIL_POSSESSION_LIMIT_OR_FULL,
        "0x0CE1 ResultType round-trip matches");

    Packet p1860 = P12ProgressionMiscService.buildRegetAcceptRewardFailedPush();
    check(
        p1860.opcode() == P12ProgressionMiscService.S2C_QUEST_REGET_ACCEPT_REWARD_FAILED,
        "0x1860 opcode matches");
    check(p1860.bodyLength() == 0, "0x1860 body is empty");
    Map<String, Object> decoded1860 =
        P12BinaryWireCodec.decodeS2c(p1860.opcode(), p1860.body());
    check(decoded1860 != null, "0x1860 decoded non-null");
  }

  private void testRegetAcceptRewardPositiveAndNegative() throws Exception {
    Session s201 = offlineSession(201);
    byte[] qAccepted = encodeWString("Q_REGET_OK");
    byte[] qNotAccepted = encodeWString("Q_NOT_ACCEPTED");

    Map<String, Object> failUnaccepted = invokeQuestAux(s201, OP_REGET_REWARD, qNotAccepted);
    check(intVal(failUnaccepted, "Result") == 1, "unaccepted 0x32B1 rejected");
    assertFailurePush1860(failUnaccepted, "unaccepted 0x32B1 produces 0x1860");
    check(itemCount(201, "Quest_Accept_Potion") == 0, "unaccepted 0x32B1 grants 0 items");

    Map<String, Object> ok = invokeQuestAux(s201, OP_REGET_REWARD, qAccepted);
    check(intVal(ok, "Result") == 0, "accepted 0x32B1 succeeds");
    check(ok.get(P12StockSaveBridge.STOCK_ITEMS_SYNC_KEY) instanceof List<?> items && !items.isEmpty(),
        "0x32B1 populates STOCK_ITEMS_SYNC_KEY");
    check(itemCount(201, "Quest_Accept_Potion") == 2, "0x32B1 granted 2 Quest_Accept_Potion");
    check(
        countRows(
                "SELECT count(*) FROM character_quest_reward_event "
                    + "WHERE character_id=201 AND quest_id='Q_REGET_OK' AND event='REGET_ACCEPT'")
            == 1,
        "0x32B1 recorded REGET_ACCEPT receipt");

    Map<String, Object> dup = invokeQuestAux(s201, OP_REGET_REWARD, qAccepted);
    check(intVal(dup, "Result") == 1, "duplicate 0x32B1 rejected");
    assertFailurePush1860(dup, "duplicate 0x32B1 produces 0x1860");
    check(itemCount(201, "Quest_Accept_Potion") == 2, "duplicate 0x32B1 grants 0 extra items");

    // Max possession limit rollback check (Quest_Limited_Key has MaxPossessionLimit=1)
    Session s202 = offlineSession(202);
    executeSql(
        "INSERT INTO character_inventory(character_id,slot_key,slot_index,item_serial,"
            + "item_serial_hi,item_id,item_row_id,grade,durability,stack_count,equipped,tab) "
            + "VALUES(202,0,0,1001,0,'Quest_Limited_Key',3,'NORMAL',0,1,0,3)");
    Map<String, Object> full = invokeQuestAux(s202, OP_REGET_REWARD, encodeWString("Q_REGET_LIMIT"));
    check(intVal(full, "Result") == 1, "possession-limited 0x32B1 rejected");
    assertFailurePush1860(full, "possession-limited 0x32B1 produces 0x1860");
    check(
        countRows(
                "SELECT count(*) FROM character_quest_reward_event "
                    + "WHERE character_id=202 AND quest_id='Q_REGET_LIMIT'")
            == 0,
        "rolled back REGET_ACCEPT receipt on RewardInventory.Full");
    check(
        countRows("SELECT count(*) FROM p12_progression_state WHERE state_key LIKE 'quest_aux_%'")
            == 0,
        "zero quest_aux_* rows after 0x32B1");
  }

  private void testRegetAcceptRewardPossessionAndDeficitGuards() throws Exception {
    Session s201 = offlineSession(201);
    byte[] qAccepted = encodeWString("Q_REGET_OK");
    // Verify one-time MAIN quest recorded ONCE cycle
    check(
        countRows(
                "SELECT count(*) FROM character_quest_reward_event "
                    + "WHERE character_id=201 AND quest_id='Q_REGET_OK' "
                    + "AND event='REGET_ACCEPT' AND cycle='ONCE'")
            == 1,
        "one-time 0x32B1 recorded cycle='ONCE'");

    // Clear prior receipt to simulate next-day or reset attempt while still holding 2x potion
    executeSql(
        "DELETE FROM character_quest_reward_event "
            + "WHERE character_id=201 AND quest_id='Q_REGET_OK' AND event='REGET_ACCEPT'");
    check(itemCount(201, "Quest_Accept_Potion") == 2, "201 still holds 2 Quest_Accept_Potion");
    Map<String, Object> alreadyFull = invokeQuestAux(s201, OP_REGET_REWARD, qAccepted);
    check(intVal(alreadyFull, "Result") == 1, "already-held 0x32B1 rejected even without receipt");
    assertFailurePush1860(alreadyFull, "already-held 0x32B1 produces 0x1860");
    check(
        itemCount(201, "Quest_Accept_Potion") == 2,
        "already-held 0x32B1 does not double inventory to 4");

    // Partial deficit grant: character 205 holds 1 of 2 required Quest_Accept_Potion -> grants only 1
    Session s205 = offlineSession(205);
    executeSql(
        "INSERT INTO character_inventory(character_id,slot_key,slot_index,item_serial,"
            + "item_serial_hi,item_id,item_row_id,grade,durability,stack_count,equipped,tab) "
            + "VALUES(205,0,0,2001,0,'Quest_Accept_Potion',2,'NORMAL',0,1,0,3)");
    executeSql(
        "INSERT INTO character_quest(character_id,quest_id,state) "
            + "VALUES(205,'Q_REGET_OK','ACCEPTED')");
    Map<String, Object> deficitOk = invokeQuestAux(s205, OP_REGET_REWARD, qAccepted);
    check(intVal(deficitOk, "Result") == 0, "partial deficit 0x32B1 succeeds");
    check(
        itemCount(205, "Quest_Accept_Potion") == 2,
        "partial deficit 0x32B1 tops up to 2 (not 3)");
  }

  private void testRequestAcceptingItemEligibilityAndFallbackGuards() throws Exception {
    Session s206 = offlineSession(206); // level 1 character
    // 1. Level 1 character on COMPLETED level 70 quest with only AcceptReward.ItemsToGive
    Map<String, Object> lv1Completed =
        invokeQuestAux(s206, OP_ACCEPTING_ITEM, encodeWString("Q_LV70_COMPLETED_REWARD_ONLY"));
    check(intVal(lv1Completed, "Result") == 1, "lv1 0x64AD on completed lv70 quest rejected");
    Object rawPush = lv1Completed.get(QuestWave4AuxiliaryService.FAILURE_PUSH_PACKET_KEY);
    check(rawPush instanceof Packet, "lv1 0x64AD emits 0x0CE1 failure push");
    Map<String, Object> decoded =
        P12BinaryWireCodec.decodeS2c(((Packet) rawPush).opcode(), ((Packet) rawPush).body());
    int failType = ((Number) decoded.get("ResultType")).intValue();
    check(
        failType == QuestWave4AuxiliaryService.FAIL_INVALID_REQUEST
            || failType == QuestWave4AuxiliaryService.FAIL_NO_ACCEPTING_ITEM,
        "lv1 completed lv70 0x64AD failCode is FAIL_INVALID_REQUEST or FAIL_NO_ACCEPTING_ITEM");
    check(
        itemCount(206, "Quest_Accept_Potion") == 0,
        "lv1 completed lv70 0x64AD grants 0 items");

    // 2. Eligible level 50 character on quest with ONLY AcceptReward (no AcceptCondition.Items)
    Session s205 = offlineSession(205);
    Map<String, Object> noAcceptItem =
        invokeQuestAux(s205, OP_ACCEPTING_ITEM, encodeWString("Q_REWARD_ONLY_NO_ACCEPT_ITEM"));
    check(intVal(noAcceptItem, "Result") == 1, "0x64AD does not fallback to AcceptReward");
    assertFailurePush0ce1(
        noAcceptItem,
        QuestWave4AuxiliaryService.FAIL_NO_ACCEPTING_ITEM,
        "0x64AD without AcceptCondition.Items returns FAIL_NO_ACCEPTING_ITEM");
    check(
        itemCount(205, "Quest_Trigger_Scroll") == 0,
        "0x64AD without AcceptCondition.Items grants 0 items");

    // 3. Level 1 character on unaccepted level 70 quest WITH AcceptCondition.Items
    Map<String, Object> lv1Low =
        invokeQuestAux(s206, OP_ACCEPTING_ITEM, encodeWString("Q_LV70_ACCEPT_ITEM"));
    check(intVal(lv1Low, "Result") == 1, "lv1 0x64AD on lv70 quest rejected");
    assertFailurePush0ce1(
        lv1Low,
        QuestWave4AuxiliaryService.FAIL_INVALID_REQUEST,
        "lv1 0x64AD on lv70 quest returns FAIL_INVALID_REQUEST");
    check(itemCount(206, "Quest_Trigger_Scroll") == 0, "lv1 0x64AD grants 0 items");

    // 4. Eligible level 50 character missing PrecedingQuests -> rejected, then succeeds after completion
    Map<String, Object> missingPrior =
        invokeQuestAux(s205, OP_ACCEPTING_ITEM, encodeWString("Q_NEEDS_PRIOR"));
    check(intVal(missingPrior, "Result") == 1, "0x64AD without preceding quest rejected");
    assertFailurePush0ce1(
        missingPrior,
        QuestWave4AuxiliaryService.FAIL_INVALID_REQUEST,
        "0x64AD without preceding quest returns FAIL_INVALID_REQUEST");
    check(itemCount(205, "Quest_Trigger_Scroll") == 0, "missing prior 0x64AD grants 0 items");

    executeSql(
        "INSERT INTO character_quest(character_id,quest_id,state) "
            + "VALUES(205,'Q_PRIOR_DONE','COMPLETED')");
    Map<String, Object> withPrior =
        invokeQuestAux(s205, OP_ACCEPTING_ITEM, encodeWString("Q_NEEDS_PRIOR"));
    check(intVal(withPrior, "Result") == 0, "0x64AD with completed preceding quest succeeds");
    check(itemCount(205, "Quest_Trigger_Scroll") == 1, "0x64AD with prior granted 1 scroll");

    // 5. Exclusive quest active -> rejected
    executeSql("DELETE FROM character_inventory WHERE character_id=205 AND item_id='Quest_Trigger_Scroll'");
    Map<String, Object> exclusiveBlocked =
        invokeQuestAux(s205, OP_ACCEPTING_ITEM, encodeWString("Q_EXCLUSIVE_BLOCKED"));
    check(intVal(exclusiveBlocked, "Result") == 1, "0x64AD blocked by active InacceptableQuests");
    assertFailurePush0ce1(
        exclusiveBlocked,
        QuestWave4AuxiliaryService.FAIL_INVALID_REQUEST,
        "0x64AD exclusive quest returns FAIL_INVALID_REQUEST");

    // 6. Class mismatch -> rejected (205 has class_id=1 -> WARRIOR, quest requires MAGE)
    Map<String, Object> wrongClass =
        invokeQuestAux(s205, OP_ACCEPTING_ITEM, encodeWString("Q_MAGE_ONLY"));
    check(intVal(wrongClass, "Result") == 1, "0x64AD with wrong class rejected");
    assertFailurePush0ce1(
        wrongClass,
        QuestWave4AuxiliaryService.FAIL_INVALID_REQUEST,
        "0x64AD wrong class returns FAIL_INVALID_REQUEST");
  }

  private void testNonDailyOnceCycleAndDailyCycleIdempotency() throws Exception {
    // Verify Q_ACCEPT_ITEM_OK (SUB, repeatCount=0) recorded cycle='ONCE'
    check(
        countRows(
                "SELECT count(*) FROM character_quest_reward_event "
                    + "WHERE character_id=203 AND quest_id='Q_ACCEPT_ITEM_OK' "
                    + "AND event='ACCEPTING_ITEM' AND cycle='ONCE'")
            == 1,
        "one-time 0x64AD recorded cycle='ONCE'");

    // Simulate cross-day attempt: even if a date-stamped receipt is also present, ONCE blocks re-claim
    Session s203 = offlineSession(203);
    executeSql("DELETE FROM character_inventory WHERE character_id=203 AND item_id='Quest_Trigger_Scroll'");
    executeSql(
        "INSERT OR IGNORE INTO character_quest_reward_event"
            + "(character_id,quest_id,event,cycle,selected_item) "
            + "VALUES(203,'Q_ACCEPT_ITEM_OK','ACCEPTING_ITEM','2020-01-01','')");
    Map<String, Object> crossDayOnce =
        invokeQuestAux(s203, OP_ACCEPTING_ITEM, encodeWString("Q_ACCEPT_ITEM_OK"));
    check(intVal(crossDayOnce, "Result") == 1, "one-time 0x64AD stays blocked across days via ONCE");
    assertFailurePush0ce1(
        crossDayOnce,
        QuestWave4AuxiliaryService.FAIL_ALREADY_CLAIMED,
        "one-time 0x64AD cross-day returns FAIL_ALREADY_CLAIMED");

    // Verify DAILY quest uses businessDay cycle and allows re-claim after aging cycle to yesterday
    String today = DailyGrants.businessDay().toString();
    String yesterday = DailyGrants.businessDay().minusDays(1).toString();
    Map<String, Object> dailyOk =
        invokeQuestAux(s203, OP_ACCEPTING_ITEM, encodeWString("Q_DAILY_ACCEPT_ITEM"));
    check(intVal(dailyOk, "Result") == 0, "DAILY 0x64AD succeeds");
    check(
        countRows(
                "SELECT count(*) FROM character_quest_reward_event "
                    + "WHERE character_id=203 AND quest_id='Q_DAILY_ACCEPT_ITEM' "
                    + "AND event='ACCEPTING_ITEM' AND cycle='" + today + "'")
            == 1,
        "DAILY 0x64AD recorded businessDay cycle");
    executeSql("DELETE FROM character_inventory WHERE character_id=203 AND item_id='Quest_Trigger_Scroll'");
    executeSql(
        "UPDATE character_quest_reward_event SET cycle='" + yesterday + "' "
            + "WHERE character_id=203 AND quest_id='Q_DAILY_ACCEPT_ITEM' AND event='ACCEPTING_ITEM'");
    Map<String, Object> dailyNextDay =
        invokeQuestAux(s203, OP_ACCEPTING_ITEM, encodeWString("Q_DAILY_ACCEPT_ITEM"));
    check(intVal(dailyNextDay, "Result") == 0, "DAILY 0x64AD succeeds on next business day");
    // 清理本用例为角色 203 发放的测试道具，避免污染后续在线路由断言
    executeSql("DELETE FROM character_inventory WHERE character_id=203 AND item_id='Quest_Trigger_Scroll'");
  }

  private void testArchivedCycleRenewalAndLegacyWeeklyCompat() throws Exception {
    Session s205 = offlineSession(205);
    LocalDate today = DailyGrants.businessDay();
    String todayKey = today.toString();
    String yesterdayKey = today.minusDays(1).toString();
    String thisWeekKey = DailyGrants.businessWeek(today).toString();
    String lastWeekKey = DailyGrants.businessWeek(today).minusWeeks(1).toString();

    // 无 RepeatCount 的 DAILY / LIMIT_DAILY 任务首次完成归档至 character_quest_history 后：
    // 同营业日被拒，跨营业日后可正常续领接取道具
    for (String questId : List.of("Q_DAILY_ARCHIVE_RENEW", "Q_LIMIT_DAILY_ARCHIVE_RENEW")) {
      executeSql("DELETE FROM character_inventory WHERE character_id=205 AND item_id='Quest_Trigger_Scroll'");
      executeSql(
          "INSERT OR IGNORE INTO character_quest_history(character_id,quest_id,state) "
              + "VALUES(205,'" + questId + "','COMPLETED')");
      executeSql(
          "INSERT OR REPLACE INTO character_quest_reward_event"
              + "(character_id,quest_id,event,cycle,selected_item) "
              + "VALUES(205,'" + questId + "','COMPLETE','" + todayKey + "','')");
      Map<String, Object> sameDay = invokeQuestAux(s205, OP_ACCEPTING_ITEM, encodeWString(questId));
      check(intVal(sameDay, "Result") == 1, questId + " same-day completed 0x64AD rejected");
      assertFailurePush0ce1(
          sameDay,
          QuestWave4AuxiliaryService.FAIL_INVALID_REQUEST,
          questId + " same-day completed returns FAIL_INVALID_REQUEST");
      check(itemCount(205, "Quest_Trigger_Scroll") == 0, questId + " same-day grants 0 items");

      executeSql(
          "UPDATE character_quest_reward_event SET cycle='" + yesterdayKey + "' "
              + "WHERE character_id=205 AND quest_id='" + questId + "' AND event='COMPLETE'");
      Map<String, Object> nextDay = invokeQuestAux(s205, OP_ACCEPTING_ITEM, encodeWString(questId));
      check(intVal(nextDay, "Result") == 0, questId + " cross-day archived 0x64AD succeeds");
      check(itemCount(205, "Quest_Trigger_Scroll") == 1, questId + " cross-day granted 1 scroll");
      check(
          countRows(
                  "SELECT count(*) FROM character_quest_reward_event "
                      + "WHERE character_id=205 AND quest_id='" + questId + "' "
                      + "AND event='ACCEPTING_ITEM' AND cycle='" + todayKey + "'")
              == 1,
          questId + " recorded today businessDay cycle");
    }

    // 无 RepeatCount 的 WEEKLY 任务首次完成归档后：同营业周被拒，跨周四营业周后可续领
    executeSql("DELETE FROM character_inventory WHERE character_id=205 AND item_id='Quest_Trigger_Scroll'");
    executeSql(
        "INSERT OR IGNORE INTO character_quest_history(character_id,quest_id,state) "
            + "VALUES(205,'Q_WEEKLY_ARCHIVE_RENEW','COMPLETED')");
    executeSql(
        "INSERT OR REPLACE INTO character_quest_reward_event"
            + "(character_id,quest_id,event,cycle,selected_item) "
            + "VALUES(205,'Q_WEEKLY_ARCHIVE_RENEW','COMPLETE','" + thisWeekKey + "','')");
    Map<String, Object> sameWeek =
        invokeQuestAux(s205, OP_ACCEPTING_ITEM, encodeWString("Q_WEEKLY_ARCHIVE_RENEW"));
    check(intVal(sameWeek, "Result") == 1, "WEEKLY same-week completed 0x64AD rejected");
    assertFailurePush0ce1(
        sameWeek,
        QuestWave4AuxiliaryService.FAIL_INVALID_REQUEST,
        "WEEKLY same-week completed returns FAIL_INVALID_REQUEST");
    check(itemCount(205, "Quest_Trigger_Scroll") == 0, "WEEKLY same-week grants 0 items");

    executeSql(
        "UPDATE character_quest_reward_event SET cycle='" + lastWeekKey + "' "
            + "WHERE character_id=205 AND quest_id='Q_WEEKLY_ARCHIVE_RENEW' AND event='COMPLETE'");
    Map<String, Object> nextWeek =
        invokeQuestAux(s205, OP_ACCEPTING_ITEM, encodeWString("Q_WEEKLY_ARCHIVE_RENEW"));
    check(intVal(nextWeek, "Result") == 0, "WEEKLY cross-week archived 0x64AD succeeds");
    check(itemCount(205, "Quest_Trigger_Scroll") == 1, "WEEKLY cross-week granted 1 scroll");
    check(
        countRows(
                "SELECT count(*) FROM character_quest_reward_event "
                    + "WHERE character_id=205 AND quest_id='Q_WEEKLY_ARCHIVE_RENEW' "
                    + "AND event='ACCEPTING_ITEM' AND cycle='" + thisWeekKey + "'")
            == 1,
        "WEEKLY recorded Thursday businessWeek cycle");

    // WEEKLY 兼容旧周一周期锚点完成态拦截（2026-12-29 周二对应周四锚点 2026-12-24 与旧周一 2026-12-28）
    LocalDate tuesday = LocalDate.of(2026, 12, 29);
    LocalDate nextThursday = LocalDate.of(2026, 12, 31);
    executeSql(
        "INSERT OR REPLACE INTO character_quest_reward_event"
            + "(character_id,quest_id,event,cycle,selected_item) "
            + "VALUES(205,'Q_WEEKLY_LEGACY_COMPAT','COMPLETE','2026-12-28','')");
    try (Connection conn = db.open()) {
      QuestRulesDao.Rule weeklyRule = QuestRulesDao.find(conn, "Q_WEEKLY_LEGACY_COMPAT");
      String tueCycle = QuestEligibilityRules.cycle(conn, 205, weeklyRule, tuesday);
      check("2026-12-24".equals(tueCycle), "WEEKLY Tuesday derives Thursday anchor 2026-12-24");
      String legacyBlocked =
          QuestEligibilityRules.acceptingItemEligibilityFailure(conn, 205, weeklyRule, tueCycle, tuesday);
      check("QUEST_CYCLE_COMPLETED".equals(legacyBlocked), "WEEKLY blocks legacy Monday completion");
      String nextThuCycle = QuestEligibilityRules.cycle(conn, 205, weeklyRule, nextThursday);
      check("2026-12-31".equals(nextThuCycle), "WEEKLY next Thursday derives 2026-12-31");
      String nextThuAllowed =
          QuestEligibilityRules.acceptingItemEligibilityFailure(
              conn, 205, weeklyRule, nextThuCycle, nextThursday);
      check(nextThuAllowed.isEmpty(), "WEEKLY releases legacy Monday completion on next Thursday");
    }
    executeSql("DELETE FROM character_inventory WHERE character_id=205 AND item_id='Quest_Trigger_Scroll'");
  }

  private void testRepeatQuestCycleLockAndLimitGuard() throws Exception {
    Session s205 = offlineSession(205);
    executeSql("DELETE FROM character_inventory WHERE character_id=205 AND item_id='Quest_Trigger_Scroll'");

    // 轮次 0（累计 COMPLETE=0）：首次领取成功并落库 cycle='0'
    Map<String, Object> round0Ok =
        invokeQuestAux(s205, OP_ACCEPTING_ITEM, encodeWString("Q_REPEAT_LIMIT_2"));
    check(intVal(round0Ok, "Result") == 0, "REPEAT round 0 0x64AD succeeds");
    check(itemCount(205, "Quest_Trigger_Scroll") == 1, "REPEAT round 0 granted 1 scroll");
    check(
        countRows(
                "SELECT count(*) FROM character_quest_reward_event "
                    + "WHERE character_id=205 AND quest_id='Q_REPEAT_LIMIT_2' "
                    + "AND event='ACCEPTING_ITEM' AND cycle='0'")
            == 1,
        "REPEAT round 0 recorded cycle='0'");

    // 轮次 0 未完成时跨日不能因日期变化重刷（cycle 仍为 '0'）
    executeSql("DELETE FROM character_inventory WHERE character_id=205 AND item_id='Quest_Trigger_Scroll'");
    executeSql(
        "INSERT OR IGNORE INTO character_quest_reward_event"
            + "(character_id,quest_id,event,cycle,selected_item) "
            + "VALUES(205,'Q_REPEAT_LIMIT_2','ACCEPTING_ITEM','2020-01-01','')");
    Map<String, Object> round0Dup =
        invokeQuestAux(s205, OP_ACCEPTING_ITEM, encodeWString("Q_REPEAT_LIMIT_2"));
    check(intVal(round0Dup, "Result") == 1, "REPEAT unfinished round 0 stays locked across days");
    assertFailurePush0ce1(
        round0Dup,
        QuestWave4AuxiliaryService.FAIL_ALREADY_CLAIMED,
        "REPEAT unfinished round 0 returns FAIL_ALREADY_CLAIMED");
    check(itemCount(205, "Quest_Trigger_Scroll") == 0, "REPEAT unfinished round 0 grants 0 items");

    // 完成第 1 轮并归档后进入轮次 1，允许领取第 2 轮道具并落库 cycle='1'
    executeSql(
        "INSERT OR IGNORE INTO character_quest_history(character_id,quest_id,state) "
            + "VALUES(205,'Q_REPEAT_LIMIT_2','COMPLETED')");
    executeSql(
        "INSERT INTO character_quest_reward_event(character_id,quest_id,event,cycle,selected_item) "
            + "VALUES(205,'Q_REPEAT_LIMIT_2','COMPLETE','0','')");
    Map<String, Object> round1Ok =
        invokeQuestAux(s205, OP_ACCEPTING_ITEM, encodeWString("Q_REPEAT_LIMIT_2"));
    check(intVal(round1Ok, "Result") == 0, "REPEAT round 1 0x64AD succeeds");
    check(itemCount(205, "Quest_Trigger_Scroll") == 1, "REPEAT round 1 granted 1 scroll");
    check(
        countRows(
                "SELECT count(*) FROM character_quest_reward_event "
                    + "WHERE character_id=205 AND quest_id='Q_REPEAT_LIMIT_2' "
                    + "AND event='ACCEPTING_ITEM' AND cycle='1'")
            == 1,
        "REPEAT round 1 recorded cycle='1'");

    // 完成第 2 轮达到 RepeatCount=2 上限后，后续调用恒被拒且零发奖
    executeSql("DELETE FROM character_inventory WHERE character_id=205 AND item_id='Quest_Trigger_Scroll'");
    executeSql(
        "INSERT INTO character_quest_reward_event(character_id,quest_id,event,cycle,selected_item) "
            + "VALUES(205,'Q_REPEAT_LIMIT_2','COMPLETE','1','')");
    Map<String, Object> limitReached =
        invokeQuestAux(s205, OP_ACCEPTING_ITEM, encodeWString("Q_REPEAT_LIMIT_2"));
    check(intVal(limitReached, "Result") == 1, "REPEAT at limit 0x64AD rejected");
    assertFailurePush0ce1(
        limitReached,
        QuestWave4AuxiliaryService.FAIL_INVALID_REQUEST,
        "REPEAT at limit returns FAIL_INVALID_REQUEST");
    check(itemCount(205, "Quest_Trigger_Scroll") == 0, "REPEAT at limit grants 0 items");
  }

  private void testAcceptConditionLicensesAndAcceptingItemsNode() throws Exception {
    Session s205 = offlineSession(205);
    executeSql("DELETE FROM character_inventory WHERE character_id=205 AND item_id='Quest_Trigger_Scroll'");

    // 缺少 AcceptCondition/Licenses 对应关卡许可证时必须拒领并推送 0x0CE1(FAIL_INVALID_REQUEST)
    Map<String, Object> missingLicense =
        invokeQuestAux(s205, OP_ACCEPTING_ITEM, encodeWString("Q_LICENSE_REQUIRED"));
    check(intVal(missingLicense, "Result") == 1, "0x64AD without required license rejected");
    assertFailurePush0ce1(
        missingLicense,
        QuestWave4AuxiliaryService.FAIL_INVALID_REQUEST,
        "0x64AD without required license returns FAIL_INVALID_REQUEST");
    check(itemCount(205, "Quest_Trigger_Scroll") == 0, "missing license 0x64AD grants 0 items");

    // 补发许可证后成功领取
    executeSql(
        "INSERT INTO character_stage_license"
            + "(character_id,stage_id,difficulty,oid,license_type,source) "
            + "VALUES(205,'Stage_License_Test','HARD',90001,0,'test')");
    Map<String, Object> withLicense =
        invokeQuestAux(s205, OP_ACCEPTING_ITEM, encodeWString("Q_LICENSE_REQUIRED"));
    check(intVal(withLicense, "Result") == 0, "0x64AD with required license succeeds");
    check(itemCount(205, "Quest_Trigger_Scroll") == 1, "0x64AD with required license granted 1 scroll");

    // 允许 AcceptCondition/AcceptingItems 节点而不触发 ACCEPT_CONDITION_UNSUPPORTED
    executeSql("DELETE FROM character_inventory WHERE character_id=205 AND item_id='Quest_Trigger_Scroll'");
    Map<String, Object> acceptingItemsNode =
        invokeQuestAux(s205, OP_ACCEPTING_ITEM, encodeWString("Q_ACCEPTING_ITEMS_NODE"));
    check(intVal(acceptingItemsNode, "Result") == 0, "0x64AD allows AcceptingItems node");
    check(itemCount(205, "Quest_Trigger_Scroll") == 1, "AcceptingItems node granted 1 scroll");
    executeSql("DELETE FROM character_inventory WHERE character_id=205 AND item_id='Quest_Trigger_Scroll'");
  }

  private void testRegetAcceptRewardAuthoritativeCycles() throws Exception {
    Session s205 = offlineSession(205);
    String thisWeekKey = DailyGrants.businessWeek(DailyGrants.businessDay()).toString();
    executeSql("DELETE FROM character_inventory WHERE character_id=205 AND item_id='Quest_Accept_Potion'");
    executeSql(
        "INSERT INTO character_quest(character_id,quest_id,state) "
            + "VALUES(205,'Q_REGET_WEEKLY','ACCEPTED')");
    Map<String, Object> weeklyOk =
        invokeQuestAux(s205, OP_REGET_REWARD, encodeWString("Q_REGET_WEEKLY"));
    check(intVal(weeklyOk, "Result") == 0, "WEEKLY 0x32B1 succeeds");
    check(
        countRows(
                "SELECT count(*) FROM character_quest_reward_event "
                    + "WHERE character_id=205 AND quest_id='Q_REGET_WEEKLY' "
                    + "AND event='REGET_ACCEPT' AND cycle='" + thisWeekKey + "'")
            == 1,
        "WEEKLY 0x32B1 recorded Thursday businessWeek cycle");

    executeSql("DELETE FROM character_inventory WHERE character_id=205 AND item_id='Quest_Accept_Potion'");
    executeSql(
        "INSERT INTO character_quest(character_id,quest_id,state) "
            + "VALUES(205,'Q_REGET_REPEAT','ACCEPTED')");
    Map<String, Object> repeatOk =
        invokeQuestAux(s205, OP_REGET_REWARD, encodeWString("Q_REGET_REPEAT"));
    check(intVal(repeatOk, "Result") == 0, "REPEAT 0x32B1 succeeds");
    check(
        countRows(
                "SELECT count(*) FROM character_quest_reward_event "
                    + "WHERE character_id=205 AND quest_id='Q_REGET_REPEAT' "
                    + "AND event='REGET_ACCEPT' AND cycle='0'")
            == 1,
        "REPEAT 0x32B1 recorded round cycle='0'");
  }

  private void testRequestAcceptingItemPositiveAndNegative() throws Exception {
    Session s203 = offlineSession(203);

    Map<String, Object> unknown =
        invokeQuestAux(s203, OP_ACCEPTING_ITEM, encodeWString("Q_UNKNOWN_404"));
    check(intVal(unknown, "Result") == 1, "unknown quest 0x64AD rejected");
    assertFailurePush0ce1(
        unknown,
        QuestWave4AuxiliaryService.FAIL_QUEST_NOT_FOUND,
        "unknown quest 0x64AD returns FAIL_QUEST_NOT_FOUND");

    Map<String, Object> ok =
        invokeQuestAux(s203, OP_ACCEPTING_ITEM, encodeWString("Q_ACCEPT_ITEM_OK"));
    check(intVal(ok, "Result") == 0, "valid 0x64AD succeeds");
    check(ok.get(P12StockSaveBridge.STOCK_ITEMS_SYNC_KEY) instanceof List<?> items && !items.isEmpty(),
        "0x64AD populates STOCK_ITEMS_SYNC_KEY");
    check(itemCount(203, "Quest_Trigger_Scroll") == 1, "0x64AD granted 1 Quest_Trigger_Scroll");

    Map<String, Object> overLimit =
        invokeQuestAux(s203, OP_ACCEPTING_ITEM, encodeWString("Q_ACCEPT_ITEM_OK"));
    check(intVal(overLimit, "Result") == 1, "already-held 0x64AD rejected");
    assertFailurePush0ce1(
        overLimit,
        QuestWave4AuxiliaryService.FAIL_POSSESSION_LIMIT_OR_FULL,
        "already-held 0x64AD returns FAIL_POSSESSION_LIMIT_OR_FULL");
    check(itemCount(203, "Quest_Trigger_Scroll") == 1, "rejected 0x64AD grants 0 extra items");

    // Delete item and retry same business day -> blocked by character_quest_reward_event
    executeSql("DELETE FROM character_inventory WHERE character_id=203 AND item_id='Quest_Trigger_Scroll'");
    Map<String, Object> dupDay =
        invokeQuestAux(s203, OP_ACCEPTING_ITEM, encodeWString("Q_ACCEPT_ITEM_OK"));
    check(intVal(dupDay, "Result") == 1, "same-day repeat 0x64AD rejected");
    assertFailurePush0ce1(
        dupDay,
        QuestWave4AuxiliaryService.FAIL_ALREADY_CLAIMED,
        "same-day repeat 0x64AD returns FAIL_ALREADY_CLAIMED");
    check(itemCount(203, "Quest_Trigger_Scroll") == 0, "same-day repeat 0x64AD grants 0 items");
  }

  private void testDailyPvpRewardPositiveAndNegative() throws Exception {
    Session s204 = offlineSession(204);
    byte[] req = encodeInt32(1);
    long goldBefore = goldOf(204);

    Map<String, Object> noMatch = invokeQuestAux(s204, OP_DAILY_PVP, req);
    check(intVal(noMatch, "Result") == 1, "0xB46D without match rejected");
    check(goldOf(204) == goldBefore, "0xB46D without match keeps gold unchanged");

    // Insert yesterday match (outside today's business day window)
    LocalDate today = DailyGrants.businessDay();
    long yesterdaySec = DailyGrants.dayStartEpochSecond(today) - 120L;
    executeSql(
        "INSERT INTO pvp_match_history(room_serial,season_id,mode,winner_id,loser_id,is_draw,"
            + "winner_rating_before,winner_rating_after,loser_rating_before,loser_rating_after,"
            + "winner_score,loser_score,mvp_id,settled_at) "
            + "VALUES(1,1,'ARENA',204,205,0,1500,1515,1500,1485,3,1,204,"
            + yesterdaySec
            + ")");
    Map<String, Object> oldMatch = invokeQuestAux(s204, OP_DAILY_PVP, req);
    check(intVal(oldMatch, "Result") == 1, "0xB46D with only yesterday match rejected");
    check(goldOf(204) == goldBefore, "yesterday match keeps gold unchanged");

    // Insert today match
    long todaySec = DailyGrants.dayStartEpochSecond(today) + 600L;
    executeSql(
        "INSERT INTO pvp_match_history(room_serial,season_id,mode,winner_id,loser_id,is_draw,"
            + "winner_rating_before,winner_rating_after,loser_rating_before,loser_rating_after,"
            + "winner_score,loser_score,mvp_id,settled_at) "
            + "VALUES(2,1,'ARENA',205,204,0,1500,1515,1500,1485,3,2,205,"
            + todaySec
            + ")");
    Map<String, Object> ok = invokeQuestAux(s204, OP_DAILY_PVP, req);
    check(intVal(ok, "Result") == 0, "0xB46D with today match succeeds");
    check(
        Boolean.TRUE.equals(ok.get(P12StockSaveBridge.STOCK_GOLD_SYNC_KEY)),
        "0xB46D marks STOCK_GOLD_SYNC_KEY");
    check(
        ok.get(P12StockSaveBridge.STOCK_ITEMS_SYNC_KEY) instanceof List<?> items && !items.isEmpty(),
        "0xB46D populates STOCK_ITEMS_SYNC_KEY");
    check(
        goldOf(204) == goldBefore + QuestWave4AuxiliaryService.DAILY_PVP_REWARD_GOLD,
        "0xB46D credited real gold");
    check(
        itemCount(204, QuestWave4AuxiliaryService.DAILY_PVP_REWARD_ITEM) == 1,
        "0xB46D granted daily pvp stone");
    check(
        countRows(
                "SELECT count(*) FROM progression_reward_claim "
                    + "WHERE character_id=204 AND reward_scope='DAILY_PVP_QUEST' AND reward_key='"
                    + today
                    + "'")
            == 1,
        "0xB46D recorded progression_reward_claim");

    // Second claim on same business day must be idempotently rejected
    Map<String, Object> dup = invokeQuestAux(s204, OP_DAILY_PVP, req);
    check(intVal(dup, "Result") == 1, "second 0xB46D same day rejected");
    check(
        goldOf(204) == goldBefore + QuestWave4AuxiliaryService.DAILY_PVP_REWARD_GOLD,
        "second 0xB46D does not double-credit gold");
    check(
        itemCount(204, QuestWave4AuxiliaryService.DAILY_PVP_REWARD_ITEM) == 1,
        "second 0xB46D does not double-grant item");
  }

  private void testDailyPvpFallbackWithoutHistoryTable() throws Exception {
    Path fallbackDbFile = Files.createTempFile("quest-wave4-pvp-fallback-", ".db");
    try (Database fallbackDb = new Database(fallbackDbFile.toString())) {
      fallbackDb.applySchema();
      try (Connection conn = fallbackDb.open(); Statement st = conn.createStatement()) {
        st.execute("INSERT INTO account(id,login,cash_point) VALUES(301,'fb_user',0)");
        st.execute(
            "INSERT INTO game_character(id,account_id,slot_index,name,level,gold) "
                + "VALUES(301,301,0,'FallbackHero',50,5000)");
      }
      P12WaveStateDao fallbackDao = new P12WaveStateDao(fallbackDb);
      fallbackDao.runAtomic(
          true,
          conn -> {
            long todaySec = DailyGrants.dayStartEpochSecond(DailyGrants.businessDay()) + 300L;
            try (PreparedStatement ps =
                conn.prepareStatement(
                    "INSERT INTO p12_pvp_match"
                        + "(character_id,mode,rating,wins,losses,room_state,updated_at) "
                        + "VALUES(301,'ARENA',1520,1,0,'SETTLED',?)")) {
              ps.setLong(1, todaySec);
              ps.executeUpdate();
            }
            return null;
          });
      Session s301 = offlineSession(301);
      Map<String, Object> overrides = new LinkedHashMap<>();
      overrides.put("Result", 0);
      P12ProgressionMiscService.handleWave4(
          fallbackDao, 301, s301, "QuestSystem", new Packet(OP_DAILY_PVP, encodeInt32(0)), overrides);
      check(intVal(overrides, "Result") == 0, "p12_pvp_match fallback 0xB46D succeeds");
      try (Connection conn = fallbackDb.open();
          PreparedStatement ps = conn.prepareStatement("SELECT gold FROM game_character WHERE id=301");
          ResultSet rs = ps.executeQuery()) {
        check(
            rs.next() && rs.getLong(1) == 5000L + QuestWave4AuxiliaryService.DAILY_PVP_REWARD_GOLD,
            "fallback 0xB46D credited gold");
      }
    } finally {
      Files.deleteIfExists(fallbackDbFile);
      Files.deleteIfExists(Path.of(fallbackDbFile + "-wal"));
      Files.deleteIfExists(Path.of(fallbackDbFile + "-shm"));
    }
  }

  private void testTeleportToVillagePositiveAndNegative() throws Exception {
    Session s201 = offlineSession(201);
    Map<String, Object> empty = invokeQuestAux(s201, OP_TELEPORT, EMPTY);
    check(intVal(empty, "Result") == 1, "empty 0x90A7 rejected");

    Map<String, Object> unaccepted =
        invokeQuestAux(s201, OP_TELEPORT, encodeTwoWStrings("Q_NOT_ACCEPTED", "Village_Wind"));
    check(intVal(unaccepted, "Result") == 1, "unaccepted quest 0x90A7 rejected");
    check(
        countRows(
                "SELECT count(*) FROM p12_progression_state "
                    + "WHERE character_id=201 AND state_key='quest_village_teleport'")
            == 0,
        "rejected 0x90A7 writes 0 rows");

    byte[] validBody = encodeTwoWStrings("Q_REGET_OK", "Village_Wind");
    Map<String, Object> ok1 = invokeQuestAux(s201, OP_TELEPORT, validBody);
    check(intVal(ok1, "Result") == 0, "valid 0x90A7 succeeds");
    Map<String, Object> ok2 = invokeQuestAux(s201, OP_TELEPORT, validBody);
    check(intVal(ok2, "Result") == 0, "repeated 0x90A7 succeeds idempotently");
    check(
        "Q_REGET_OK@Village_Wind".equals(
            dao.loadProgressionValue(201, QuestWave4AuxiliaryService.STATE_KEY_VILLAGE_TELEPORT, "")),
        "0x90A7 stores structured quest@village value");
    check(
        dao.loadProgressionLevel(201, QuestWave4AuxiliaryService.STATE_KEY_VILLAGE_TELEPORT, 0) == 1,
        "0x90A7 level_value stays 1 (not fake counter)");
  }

  private void testEventActivatedQuestsPositiveAndNegative() throws Exception {
    Session s201 = offlineSession(201);
    Map<String, Object> empty = invokeQuestAux(s201, OP_EVENT_ACTIVATED, EMPTY);
    check(intVal(empty, "Result") == 1, "empty 0x1B6D rejected");

    Map<String, Object> invalidOnly =
        invokeQuestAux(s201, OP_EVENT_ACTIVATED, encodeQuestIdArray(List.of("NO_SUCH_QUEST")));
    check(intVal(invalidOnly, "Result") == 1, "all-invalid 0x1B6D rejected");
    check(
        countRows(
                "SELECT count(*) FROM p12_progression_state "
                    + "WHERE character_id=201 AND state_key='quest_event_activated'")
            == 0,
        "rejected 0x1B6D writes 0 rows");

    Map<String, Object> mixed =
        invokeQuestAux(
            s201,
            OP_EVENT_ACTIVATED,
            encodeQuestIdArray(List.of("Q_REGET_OK", "NO_SUCH_QUEST", "Q_ACCEPT_ITEM_OK")));
    check(intVal(mixed, "Result") == 0, "mixed valid/invalid 0x1B6D succeeds");
    check(
        "Q_REGET_OK,Q_ACCEPT_ITEM_OK".equals(
            dao.loadProgressionValue(201, QuestWave4AuxiliaryService.STATE_KEY_EVENT_ACTIVATED, "")),
        "0x1B6D persisted only valid quest definitions");
    check(
        dao.loadProgressionLevel(201, QuestWave4AuxiliaryService.STATE_KEY_EVENT_ACTIVATED, 0) == 2,
        "0x1B6D recorded valid quest count");

    Session ghost = offlineSession(99999);
    Map<String, Object> badRole =
        invokeQuestAux(ghost, OP_EVENT_ACTIVATED, encodeWString("Q_REGET_OK"));
    check(intVal(badRole, "Result") == 1, "non-existent role 0x1B6D rejected");
  }

  private void testEmptyProbesAndUnsupportedSystemZeroFakeCounters() throws Exception {
    Session s205 = offlineSession(205);
    int[] allFive = {
      OP_EVENT_ACTIVATED, OP_REGET_REWARD, OP_ACCEPTING_ITEM, OP_TELEPORT, OP_DAILY_PVP
    };
    for (int opcode : allFive) {
      List<Packet> emitted = new ArrayList<>();
      boolean handled =
          P12WaveRouter.dispatch(db, s205, new Packet(opcode, EMPTY), emitted::add);
      check(handled, "P12WaveRouter handled empty probe op=0x" + Integer.toHexString(opcode));
      check(emitted.isEmpty(), "empty probe emitted 0 S2C packets op=0x" + Integer.toHexString(opcode));
    }

    Map<String, Object> unsupported = new LinkedHashMap<>();
    unsupported.put("Result", 0);
    P12ProgressionMiscService.handleWave4(
        dao, 205, s205, "UnknownWave4System", new Packet(0x1234, EMPTY), unsupported);
    check(intVal(unsupported, "Result") == 1, "unsupported Wave4 system rejected");
    check(
        countRows(
                "SELECT count(*) FROM p12_progression_state "
                    + "WHERE state_key LIKE 'quest_aux_%' OR state_key LIKE 'w4_%'")
            == 0,
        "zero quest_aux_* or w4_* fake counter rows in DB");
  }

  private void testOnlineRouterFailurePushDelivery() throws Exception {
    EmbeddedChannel ch201 = new EmbeddedChannel();
    EmbeddedChannel ch202 = new EmbeddedChannel();
    EmbeddedChannel ch203 = new EmbeddedChannel();
    EmbeddedChannel ch205 = new EmbeddedChannel();
    try {
      Session online201 = onlineSession(201, ch201);
      List<Packet> unaccepted =
          dispatchOnline(online201, OP_REGET_REWARD, encodeWString("Q_NOT_ACCEPTED"));
      assertSingleOnlinePush1860(unaccepted, "online unaccepted 0x32B1 emits 0x1860");

      List<Packet> dupReget =
          dispatchOnline(online201, OP_REGET_REWARD, encodeWString("Q_REGET_OK"));
      assertSingleOnlinePush1860(dupReget, "online duplicate 0x32B1 emits 0x1860");

      Session online202 = onlineSession(202, ch202);
      List<Packet> limitReget =
          dispatchOnline(online202, OP_REGET_REWARD, encodeWString("Q_REGET_LIMIT"));
      assertSingleOnlinePush1860(limitReget, "online possession-limited 0x32B1 emits 0x1860");

      Session online203 = onlineSession(203, ch203);
      List<Packet> unknownQuest =
          dispatchOnline(online203, OP_ACCEPTING_ITEM, encodeWString("Q_UNKNOWN_404"));
      assertSingleOnlinePush0ce1(
          unknownQuest,
          QuestWave4AuxiliaryService.FAIL_QUEST_NOT_FOUND,
          "online unknown quest 0x64AD emits 0x0CE1 FAIL_QUEST_NOT_FOUND");

      List<Packet> dupClaim =
          dispatchOnline(online203, OP_ACCEPTING_ITEM, encodeWString("Q_ACCEPT_ITEM_OK"));
      assertSingleOnlinePush0ce1(
          dupClaim,
          QuestWave4AuxiliaryService.FAIL_ALREADY_CLAIMED,
          "online duplicate 0x64AD emits 0x0CE1 FAIL_ALREADY_CLAIMED");

      Session online205 = onlineSession(205, ch205);
      List<Packet> firstGrant =
          dispatchOnline(online205, OP_ACCEPTING_ITEM, encodeWString("Q_ACCEPT_ITEM_OK"));
      check(firstGrant.isEmpty(), "online valid 0x64AD emits 0 failure push packets");
      List<Packet> overLimit =
          dispatchOnline(online205, OP_ACCEPTING_ITEM, encodeWString("Q_ACCEPT_ITEM_OK"));
      assertSingleOnlinePush0ce1(
          overLimit,
          QuestWave4AuxiliaryService.FAIL_POSSESSION_LIMIT_OR_FULL,
          "online already-held 0x64AD emits 0x0CE1 FAIL_POSSESSION_LIMIT_OR_FULL");

      List<Packet> emptyReget = dispatchOnline(online205, OP_REGET_REWARD, EMPTY);
      check(emptyReget.isEmpty(), "online empty 0x32B1 probe emits 0 packets");
      List<Packet> emptyAccept = dispatchOnline(online205, OP_ACCEPTING_ITEM, EMPTY);
      check(emptyAccept.isEmpty(), "online empty 0x64AD probe emits 0 packets");
    } finally {
      ch201.finishAndReleaseAll();
      ch202.finishAndReleaseAll();
      ch203.finishAndReleaseAll();
      ch205.finishAndReleaseAll();
    }
  }

  private List<Packet> dispatchOnline(Session session, int opcode, byte[] body) {
    List<Packet> emitted = new ArrayList<>();
    Packet packet = body.length == 0 ? new Packet(opcode, body) : nativeEnvelope(opcode, body);
    boolean handled = P12WaveRouter.dispatch(db, session, packet, emitted::add);
    check(handled, "P12WaveRouter handled online op=0x" + Integer.toHexString(opcode));
    return emitted;
  }

  private static Packet nativeEnvelope(int opcode, byte[] payload) {
    byte[] body = Arrays.copyOf(payload, payload.length + 3);
    byte[] frame = FrameCodec.packetBuffer(FrameCodec.HASH_NETSTREAM, opcode, body);
    int checksum = 0;
    for (int offset = 0; offset < frame.length - 2; offset++) {
      checksum ^= Byte.toUnsignedInt(frame[offset]) << 8;
      for (int bit = 0; bit < Byte.SIZE; bit++) {
        int poly = (checksum & 0x8000) == 0 ? 0 : 0x8005;
        checksum = ((checksum << 1) ^ poly) & 0xFFFF;
      }
    }
    body[payload.length + 1] = (byte) (checksum >>> 8);
    body[payload.length + 2] = (byte) checksum;
    return new Packet(opcode, body);
  }

  private void assertSingleOnlinePush1860(List<Packet> emitted, String msg) {
    check(emitted.size() == 1, msg + " (exactly 1 packet)");
    Packet push = emitted.get(0);
    check(
        push.opcode() == P12ProgressionMiscService.S2C_QUEST_REGET_ACCEPT_REWARD_FAILED,
        msg + " (opcode 0x1860)");
    check(push.bodyLength() == 0, msg + " (empty body)");
    Map<String, Object> decoded = P12BinaryWireCodec.decodeS2c(push.opcode(), push.body());
    check(decoded != null, msg + " (decodable)");
  }

  private void assertSingleOnlinePush0ce1(
      List<Packet> emitted, int expectedResultType, String msg) {
    check(emitted.size() == 1, msg + " (exactly 1 packet)");
    Packet push = emitted.get(0);
    check(
        push.opcode() == P12ProgressionMiscService.S2C_QUEST_ACCEPTING_ITEM_FAILED,
        msg + " (opcode 0x0CE1)");
    Map<String, Object> decoded = P12BinaryWireCodec.decodeS2c(push.opcode(), push.body());
    check(decoded != null, msg + " (decodable)");
    check(
        ((Number) decoded.get("ResultType")).intValue() == expectedResultType,
        msg + " (ResultType=" + expectedResultType + ")");
  }

  private Map<String, Object> invokeQuestAux(Session session, int opcode, byte[] body) {
    Map<String, Object> overrides = new LinkedHashMap<>();
    overrides.put("Result", 0);
    P12ProgressionMiscService.handleWave4(
        dao, session.characterId(), session, "QuestSystem", new Packet(opcode, body), overrides);
    return overrides;
  }

  private void assertFailurePush1860(Map<String, Object> overrides, String msg) {
    Object raw = overrides.get(QuestWave4AuxiliaryService.FAILURE_PUSH_PACKET_KEY);
    check(raw instanceof Packet, msg + " (packet present)");
    Packet push = (Packet) raw;
    check(
        push.opcode() == P12ProgressionMiscService.S2C_QUEST_REGET_ACCEPT_REWARD_FAILED,
        msg + " (opcode 0x1860)");
    Map<String, Object> decoded = P12BinaryWireCodec.decodeS2c(push.opcode(), push.body());
    check(decoded != null, msg + " (decodable)");
  }

  private void assertFailurePush0ce1(
      Map<String, Object> overrides, int expectedResultType, String msg) {
    Object raw = overrides.get(QuestWave4AuxiliaryService.FAILURE_PUSH_PACKET_KEY);
    check(raw instanceof Packet, msg + " (packet present)");
    Packet push = (Packet) raw;
    check(
        push.opcode() == P12ProgressionMiscService.S2C_QUEST_ACCEPTING_ITEM_FAILED,
        msg + " (opcode 0x0CE1)");
    Map<String, Object> decoded = P12BinaryWireCodec.decodeS2c(push.opcode(), push.body());
    check(decoded != null, msg + " (decodable)");
    check(
        ((Number) decoded.get("ResultType")).intValue() == expectedResultType,
        msg + " (ResultType=" + expectedResultType + ")");
  }

  private static void initTablesAndFixtures(Database db) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute(
          "CREATE TABLE IF NOT EXISTS character_inventory_expansion("
              + "character_id INT, paid_expand_level INT)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS character_inventory("
              + "id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INT, slot_key INT, "
              + "slot_index INT, item_serial INT, item_serial_hi INT, item_id TEXT, "
              + "item_row_id INT, grade TEXT, durability REAL, stack_count INT, equipped INT, "
              + "tab INT, enhance_level INT DEFAULT 0, option_choice TEXT, "
              + "UNIQUE(character_id, tab, slot_index))");
      st.execute(
          "CREATE TABLE IF NOT EXISTS inventory_tab_map(code TEXT, tab_value INT, scope TEXT)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS InventoryExtendLevelInfo("
              + "ExpandLevel INT, SlotSize INT, CashInventoryNumber INT, src_file TEXT)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS ItemInfo("
              + "row_id INTEGER PRIMARY KEY, Id TEXT, InventoryTab TEXT, MaxStackCount INT, "
              + "MaxPossessionLimit INT, Grade TEXT, EquipInfo_MaxDurability REAL, "
              + "EquipInfo_EquipPart TEXT, ItemLevel TEXT, UsableInfo_UseEffect TEXT, "
              + "EquipInfo_InitialEnhanceLevel TEXT, EnhanceInfo_InitialEnhanceLevel TEXT)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS quest_rule_definition("
              + "quest_id TEXT PRIMARY KEY, category TEXT NOT NULL, level INTEGER NOT NULL, "
              + "definition_xml TEXT NOT NULL, source TEXT NOT NULL)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS character_quest_reward_event("
              + "character_id INTEGER NOT NULL, quest_id TEXT NOT NULL, event TEXT NOT NULL, "
              + "cycle TEXT NOT NULL, selected_item TEXT NOT NULL DEFAULT '', "
              + "created_at TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP, "
              + "PRIMARY KEY(character_id, quest_id, event, cycle))");
      st.execute(
          "CREATE TABLE IF NOT EXISTS ClassInfo("
              + "row_id INTEGER PRIMARY KEY, Id TEXT, ClassType TEXT, EquipCategories TEXT DEFAULT '')");
      st.execute("INSERT OR IGNORE INTO ClassInfo VALUES(1,'WARRIOR','1','SWORD')");
      st.execute("INSERT OR IGNORE INTO ClassInfo VALUES(2,'MAGE','2','STAFF')");
      st.execute(
          "CREATE TABLE IF NOT EXISTS character_stage_license("
              + "character_id INTEGER NOT NULL, stage_id TEXT NOT NULL, difficulty TEXT NOT NULL, "
              + "oid INTEGER NOT NULL, license_type INTEGER NOT NULL DEFAULT 0, source TEXT NOT NULL, "
              + "granted_at TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP, "
              + "PRIMARY KEY(character_id, stage_id, difficulty), UNIQUE(oid))");
      st.execute(
          "CREATE TABLE IF NOT EXISTS pvp_match_history("
              + "match_id INTEGER PRIMARY KEY AUTOINCREMENT, room_serial INTEGER NOT NULL, "
              + "season_id INTEGER NOT NULL, mode TEXT NOT NULL, winner_id INTEGER NOT NULL, "
              + "loser_id INTEGER NOT NULL, is_draw INTEGER NOT NULL, "
              + "winner_rating_before INTEGER NOT NULL, winner_rating_after INTEGER NOT NULL, "
              + "loser_rating_before INTEGER NOT NULL, loser_rating_after INTEGER NOT NULL, "
              + "winner_score INTEGER NOT NULL, loser_score INTEGER NOT NULL, "
              + "mvp_id INTEGER NOT NULL, settled_at INTEGER NOT NULL)");
      st.execute("INSERT OR IGNORE INTO inventory_tab_map VALUES('MATERIAL_TAB',3,'ROLE')");
      st.execute(
          "INSERT OR IGNORE INTO InventoryExtendLevelInfo VALUES(1,32,0,'GeneralInfo_CN.xml')");
      st.execute(
          "INSERT OR IGNORE INTO ItemInfo VALUES("
              + "1,'Event_Bind_EnhanceStone','MATERIAL_TAB',999,999,'NORMAL',0,'','1','','','')");
      st.execute(
          "INSERT OR IGNORE INTO ItemInfo VALUES("
              + "2,'Quest_Accept_Potion','MATERIAL_TAB',99,99,'NORMAL',0,'','1','','','')");
      st.execute(
          "INSERT OR IGNORE INTO ItemInfo VALUES("
              + "3,'Quest_Limited_Key','MATERIAL_TAB',1,1,'NORMAL',0,'','1','','','')");
      st.execute(
          "INSERT OR IGNORE INTO ItemInfo VALUES("
              + "4,'Quest_Trigger_Scroll','MATERIAL_TAB',10,10,'NORMAL',0,'','1','','','')");
      for (int id = 201; id <= 205; id++) {
        st.execute("INSERT INTO account(id,login,cash_point) VALUES(" + id + ",'q_user_" + id + "',0)");
        st.execute(
            "INSERT INTO game_character(id,account_id,slot_index,name,class_id,level,gold) VALUES("
                + id + "," + id + ",0,'QuestHero" + id + "',1,50,10000)");
      }
      st.execute("INSERT INTO account(id,login,cash_point) VALUES(206,'q_user_206',0)");
      st.execute(
          "INSERT INTO game_character(id,account_id,slot_index,name,class_id,level,gold) "
              + "VALUES(206,206,0,'LowLvHero206',1,1,1000)");
      st.execute(
          "INSERT INTO quest_rule_definition VALUES('Q_REGET_OK','MAIN',10,"
              + "'<Quest><AcceptReward><ItemsToGive>"
              + "<Element type=\"pair\"><key value=\"Quest_Accept_Potion\"/><value value=\"2\"/></Element>"
              + "</ItemsToGive></AcceptReward></Quest>','test')");
      st.execute(
          "INSERT INTO quest_rule_definition VALUES('Q_REGET_LIMIT','MAIN',10,"
              + "'<Quest><AcceptReward><ItemsToGive>"
              + "<Element type=\"pair\"><key value=\"Quest_Limited_Key\"/><value value=\"1\"/></Element>"
              + "</ItemsToGive></AcceptReward></Quest>','test')");
      st.execute(
          "INSERT INTO quest_rule_definition VALUES('Q_NOT_ACCEPTED','MAIN',10,"
              + "'<Quest><AcceptReward><ItemsToGive>"
              + "<Element type=\"pair\"><key value=\"Quest_Accept_Potion\"/><value value=\"1\"/></Element>"
              + "</ItemsToGive></AcceptReward></Quest>','test')");
      st.execute(
          "INSERT INTO quest_rule_definition VALUES('Q_ACCEPT_ITEM_OK','SUB',10,"
              + "'<Quest><AcceptCondition><Items>"
              + "<Element type=\"pair\"><key value=\"Quest_Trigger_Scroll\"/><value value=\"1\"/></Element>"
              + "</Items></AcceptCondition></Quest>','test')");
      st.execute(
          "INSERT INTO quest_rule_definition VALUES('Q_LV70_COMPLETED_REWARD_ONLY','MAIN',70,"
              + "'<Quest><AcceptCondition><Level value=\"70,70\"/></AcceptCondition>"
              + "<AcceptReward><ItemsToGive>"
              + "<Element type=\"pair\"><key value=\"Quest_Accept_Potion\"/><value value=\"2\"/></Element>"
              + "</ItemsToGive></AcceptReward></Quest>','test')");
      st.execute(
          "INSERT INTO quest_rule_definition VALUES('Q_REWARD_ONLY_NO_ACCEPT_ITEM','SUB',10,"
              + "'<Quest><AcceptReward><ItemsToGive>"
              + "<Element type=\"pair\"><key value=\"Quest_Trigger_Scroll\"/><value value=\"1\"/></Element>"
              + "</ItemsToGive></AcceptReward></Quest>','test')");
      st.execute(
          "INSERT INTO quest_rule_definition VALUES('Q_LV70_ACCEPT_ITEM','SUB',70,"
              + "'<Quest><AcceptCondition><Level value=\"70,70\"/><Items>"
              + "<Element type=\"pair\"><key value=\"Quest_Trigger_Scroll\"/><value value=\"1\"/></Element>"
              + "</Items></AcceptCondition></Quest>','test')");
      st.execute(
          "INSERT INTO quest_rule_definition VALUES('Q_NEEDS_PRIOR','SUB',10,"
              + "'<Quest><AcceptCondition><PrecedingQuests><Element value=\"Q_PRIOR_DONE\"/></PrecedingQuests>"
              + "<Items><Element type=\"pair\"><key value=\"Quest_Trigger_Scroll\"/><value value=\"1\"/></Element>"
              + "</Items></AcceptCondition></Quest>','test')");
      st.execute(
          "INSERT INTO quest_rule_definition VALUES('Q_EXCLUSIVE_BLOCKED','SUB',10,"
              + "'<Quest><AcceptCondition><InacceptableQuests><Element value=\"Q_REGET_OK\"/></InacceptableQuests>"
              + "<Items><Element type=\"pair\"><key value=\"Quest_Trigger_Scroll\"/><value value=\"1\"/></Element>"
              + "</Items></AcceptCondition></Quest>','test')");
      st.execute(
          "INSERT INTO quest_rule_definition VALUES('Q_MAGE_ONLY','SUB',10,"
              + "'<Quest><AcceptCondition><Classes><Element value=\"MAGE\"/></Classes>"
              + "<Items><Element type=\"pair\"><key value=\"Quest_Trigger_Scroll\"/><value value=\"1\"/></Element>"
              + "</Items></AcceptCondition></Quest>','test')");
      st.execute(
          "INSERT INTO quest_rule_definition VALUES('Q_DAILY_ACCEPT_ITEM','DAILY',10,"
              + "'<Quest><AcceptCondition><Items>"
              + "<Element type=\"pair\"><key value=\"Quest_Trigger_Scroll\"/><value value=\"1\"/></Element>"
              + "</Items></AcceptCondition></Quest>','test')");
      st.execute(
          "INSERT INTO quest_rule_definition VALUES('Q_DAILY_ARCHIVE_RENEW','DAILY',10,"
              + "'<Quest><AcceptCondition><Items>"
              + "<Element type=\"pair\"><key value=\"Quest_Trigger_Scroll\"/><value value=\"1\"/></Element>"
              + "</Items></AcceptCondition></Quest>','test')");
      st.execute(
          "INSERT INTO quest_rule_definition VALUES('Q_LIMIT_DAILY_ARCHIVE_RENEW','LIMIT_DAILY',10,"
              + "'<Quest><AcceptCondition><Items>"
              + "<Element type=\"pair\"><key value=\"Quest_Trigger_Scroll\"/><value value=\"1\"/></Element>"
              + "</Items></AcceptCondition></Quest>','test')");
      st.execute(
          "INSERT INTO quest_rule_definition VALUES('Q_WEEKLY_ARCHIVE_RENEW','WEEKLY',10,"
              + "'<Quest><AcceptCondition><Items>"
              + "<Element type=\"pair\"><key value=\"Quest_Trigger_Scroll\"/><value value=\"1\"/></Element>"
              + "</Items></AcceptCondition></Quest>','test')");
      st.execute(
          "INSERT INTO quest_rule_definition VALUES('Q_WEEKLY_LEGACY_COMPAT','WEEKLY',10,"
              + "'<Quest><AcceptCondition><Items>"
              + "<Element type=\"pair\"><key value=\"Quest_Trigger_Scroll\"/><value value=\"1\"/></Element>"
              + "</Items></AcceptCondition></Quest>','test')");
      st.execute(
          "INSERT INTO quest_rule_definition VALUES('Q_REPEAT_LIMIT_2','REPEAT',10,"
              + "'<Quest><AcceptCondition><RepeatCount value=\"2\"/><Items>"
              + "<Element type=\"pair\"><key value=\"Quest_Trigger_Scroll\"/><value value=\"1\"/></Element>"
              + "</Items></AcceptCondition></Quest>','test')");
      st.execute(
          "INSERT INTO quest_rule_definition VALUES('Q_LICENSE_REQUIRED','SUB',10,"
              + "'<Quest><AcceptCondition><Licenses>"
              + "<Element type=\"pair\"><key value=\"Stage_License_Test\"/><value value=\"HARD\"/></Element>"
              + "</Licenses><Items>"
              + "<Element type=\"pair\"><key value=\"Quest_Trigger_Scroll\"/><value value=\"1\"/></Element>"
              + "</Items></AcceptCondition></Quest>','test')");
      st.execute(
          "INSERT INTO quest_rule_definition VALUES('Q_ACCEPTING_ITEMS_NODE','SUB',10,"
              + "'<Quest><AcceptCondition><AcceptingItems>"
              + "<Element type=\"pair\"><key value=\"Quest_Trigger_Scroll\"/><value value=\"1\"/></Element>"
              + "</AcceptingItems></AcceptCondition></Quest>','test')");
      st.execute(
          "INSERT INTO quest_rule_definition VALUES('Q_REGET_WEEKLY','WEEKLY',10,"
              + "'<Quest><AcceptReward><ItemsToGive>"
              + "<Element type=\"pair\"><key value=\"Quest_Accept_Potion\"/><value value=\"1\"/></Element>"
              + "</ItemsToGive></AcceptReward></Quest>','test')");
      st.execute(
          "INSERT INTO quest_rule_definition VALUES('Q_REGET_REPEAT','REPEAT',10,"
              + "'<Quest><AcceptCondition><RepeatCount value=\"2\"/></AcceptCondition>"
              + "<AcceptReward><ItemsToGive>"
              + "<Element type=\"pair\"><key value=\"Quest_Accept_Potion\"/><value value=\"1\"/></Element>"
              + "</ItemsToGive></AcceptReward></Quest>','test')");
      st.execute(
          "INSERT INTO character_quest(character_id,quest_id,state) VALUES(201,'Q_REGET_OK','ACCEPTED')");
      st.execute(
          "INSERT INTO character_quest(character_id,quest_id,state) VALUES(201,'Q_NOT_ACCEPTED','AVAILABLE')");
      st.execute(
          "INSERT INTO character_quest(character_id,quest_id,state) VALUES(202,'Q_REGET_LIMIT','ACCEPTED')");
      st.execute(
          "INSERT INTO character_quest(character_id,quest_id,state) "
              + "VALUES(206,'Q_LV70_COMPLETED_REWARD_ONLY','COMPLETED')");
    }
  }

  private static Session offlineSession(int characterId) {
    Session session = new Session("q-offline-" + characterId, null, null);
    session.characterId(characterId);
    session.accountId(characterId);
    session.account("q_user_" + characterId);
    session.playerSerial(1000 + characterId);
    return session;
  }

  private static Session onlineSession(int characterId, EmbeddedChannel channel) {
    Session session = new Session("q-online-" + characterId, channel, null);
    session.characterId(characterId);
    session.accountId(characterId);
    session.account("q_user_" + characterId);
    session.playerSerial(1000 + characterId);
    return session;
  }

  private static byte[] encodeWString(String text) {
    PacketWriter writer = new PacketWriter();
    writeWString(writer, text);
    return writer.toByteArray();
  }

  private static byte[] encodeTwoWStrings(String first, String second) {
    PacketWriter writer = new PacketWriter();
    writeWString(writer, first);
    writeWString(writer, second);
    return writer.toByteArray();
  }

  private static byte[] encodeQuestIdArray(List<String> ids) {
    PacketWriter writer = new PacketWriter();
    writer.u32(ids.size());
    for (String id : ids) {
      writeWString(writer, id);
    }
    return writer.toByteArray();
  }

  private static byte[] encodeInt32(int value) {
    PacketWriter writer = new PacketWriter();
    writer.u32(value);
    return writer.toByteArray();
  }

  private static void writeWString(PacketWriter writer, String text) {
    byte[] utf16 = text.getBytes(StandardCharsets.UTF_16LE);
    writer.u16((utf16.length / 2) + 1);
    writer.bytes(utf16);
    writer.u16(0);
  }

  private long itemCount(int characterId, String itemId) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps =
            conn.prepareStatement(
                "SELECT COALESCE(SUM(stack_count),0) FROM character_inventory "
                    + "WHERE character_id=? AND item_id=?")) {
      ps.setInt(1, characterId);
      ps.setString(2, itemId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getLong(1) : 0L;
      }
    }
  }

  private long goldOf(int characterId) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement("SELECT gold FROM game_character WHERE id=?")) {
      ps.setInt(1, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getLong(1) : -1L;
      }
    }
  }

  private int countRows(String sql) throws Exception {
    try (Connection conn = db.open();
        Statement st = conn.createStatement();
        ResultSet rs = st.executeQuery(sql)) {
      return rs.next() ? rs.getInt(1) : 0;
    }
  }

  private void executeSql(String sql) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute(sql);
    }
  }

  private static int intVal(Map<String, Object> map, String key) {
    Object val = map.get(key);
    return val instanceof Number num ? num.intValue() : -1;
  }

  private void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("FAIL: " + message);
    }
    assertions++;
  }
}
