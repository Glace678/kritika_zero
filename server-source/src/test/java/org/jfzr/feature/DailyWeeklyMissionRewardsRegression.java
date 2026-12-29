// 【职责】验证日切/周切统一边界、活跃度积分累计、多档日/周活跃宝箱发奖、幂等拒绝与事务回滚。
// 【上下游】在隔离 SQLite 与合成 DailyTodo XML 上直接驱动 DailyGrants、DailyTimer、DailyMissionRules、DailyMissionService 与 DailyMissionSync。
// 【线程模型与不变量】固定注入时钟单线程顺序执行；未达阈值或重复领取不得发奖，发奖失败须完整回滚无残留回执。
// 【修改后的验证入口】编译后运行 java org.jfzr.feature.DailyWeeklyMissionRewardsRegression，并联动既有日常回归。
package org.jfzr.feature;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;
import org.jfzr.data.dao.RewardInventory;
import org.jfzr.protocol.DailyMissionWire;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;

public final class DailyWeeklyMissionRewardsRegression {
  private static final long OWNER = 42L;
  private static final Instant WED_BEFORE_CUT = Instant.parse("2026-12-23T21:59:59Z");
  private static final Instant THU_AT_CUT = Instant.parse("2026-12-23T22:00:00Z");
  private static final Instant FRI_MORNING = Instant.parse("2026-12-25T02:00:00Z");
  private static final Instant NEXT_THU_AT_CUT = Instant.parse("2026-12-30T22:00:00Z");

  private DailyWeeklyMissionRewardsRegression() {}

  public static void main(String[] args) throws Exception {
    verifyTimeBoundaries();
    verifyWeeklyAndDailyBoxesFlow();
    verifyRollbackAndUnconfiguredGuards();
    verifyWireEncoding();
    System.out.println("PASS DailyWeeklyMissionRewardsRegression: boundaries, boxes, idempotency, rollback, wire");
  }

  private static void verifyTimeBoundaries() {
    expect(DailyGrants.businessDay(WED_BEFORE_CUT).equals(LocalDate.of(2026, 12, 23)), "wed business day");
    expect(DailyGrants.businessWeek(WED_BEFORE_CUT).equals(LocalDate.of(2026, 12, 17)), "wed business week");
    expect(DailyTimer.delayToNextCut(WED_BEFORE_CUT) == 1L, "daily delay 1s before cut");
    expect(DailyTimer.delayToNextWeeklyCut(WED_BEFORE_CUT) == 1L, "weekly delay 1s before cut");

    expect(DailyGrants.businessDay(THU_AT_CUT).equals(LocalDate.of(2026, 12, 24)), "thu business day");
    expect(DailyGrants.businessWeek(THU_AT_CUT).equals(LocalDate.of(2026, 12, 24)), "thu business week");
    expect(DailyTimer.delayToNextCut(THU_AT_CUT) == 86_400L, "daily delay at cut");
    expect(DailyTimer.delayToNextWeeklyCut(THU_AT_CUT) == 7L * 86_400L, "weekly delay at cut");

    expect(DailyGrants.businessDay(FRI_MORNING).equals(LocalDate.of(2026, 12, 25)), "fri business day");
    expect(DailyGrants.businessWeek(FRI_MORNING).equals(LocalDate.of(2026, 12, 24)), "fri same week");
  }

  private static void verifyWeeklyAndDailyBoxesFlow() throws Exception {
    Path home = Files.createTempDirectory("g10-daily-weekly-");
    try (var db = new Database(home.resolve("fixture.db").toString(), new SoloBalance(true, 0, 0, 0, 1, 150, 0))) {
      installSchema(db);
      var rules = writeFixture(home, true);
      var thu = new DailyMissionService(db, rules, Clock.fixed(THU_AT_CUT, ZoneOffset.UTC));
      var fri = new DailyMissionService(db, rules, Clock.fixed(FRI_MORNING, ZoneOffset.UTC));
      var nextThu = new DailyMissionService(db, rules, Clock.fixed(NEXT_THU_AT_CUT, ZoneOffset.UTC));

      expectThrows(() -> thu.claimDailyBox(OWNER, "DailyBox_1"), IllegalArgumentException.class, "daily box unmet");
      expectThrows(() -> thu.claimWeeklyReward(OWNER), IllegalArgumentException.class, "weekly box unmet");
      expectThrows(() -> thu.claim(OWNER, "Daily_Point_Rule"), IllegalArgumentException.class, "day point rule unmet");
      expectThrows(() -> thu.claim(OWNER, "Weekly_Point_Rule"), IllegalArgumentException.class, "week point rule unmet");

      // Thursday: complete Daily_Stage_A (2 pts, 50g)
      expect(thu.accept(OWNER, "Daily_Stage_A"), "accept Daily_Stage_A");
      thu.record(OWNER, "ev_stage_1", DailyMissionRules.Event.STAGE_CLEAR, "Stage_A");
      var c1 = thu.claim(OWNER, "Daily_Stage_A");
      expect(c1.granted() && c1.gold() == 150, "Daily_Stage_A grant");
      expect(thu.points(OWNER).equals(Map.of("DayPoint", 2, "WeekPoint", 2)), "pts after first daily");

      // DailyBox_1 unlocked at 2 pts -> 25g + 1x Reward_Potion
      var db1 = thu.claimDailyBox(OWNER, "DailyBox_1");
      expect(db1.granted() && db1.gold() == 175 && db1.items().size() == 1, "DailyBox_1 grant");
      expect(!thu.claimDailyBox(OWNER, "DailyBox_1").granted(), "DailyBox_1 duplicate rejected");
      expectThrows(() -> thu.claimDailyBox(OWNER, "DailyBox_2"), IllegalArgumentException.class, "DailyBox_2 unmet");
      expectThrows(() -> thu.claimWeeklyReward(OWNER), IllegalArgumentException.class, "WeeklyBox_1 unmet");

      // Thursday: complete Daily_Enhance_B (3 pts, 30g) -> DayPoint=5, WeekPoint=5
      expect(thu.accept(OWNER, "Daily_Enhance_B"), "accept Daily_Enhance_B");
      thu.record(OWNER, "ev_enh_1", DailyMissionRules.Event.ATTEMPT_ENHANCE, "*");
      var c2 = thu.claim(OWNER, "Daily_Enhance_B");
      expect(c2.granted() && c2.gold() == 205, "Daily_Enhance_B grant");
      expect(thu.points(OWNER).equals(Map.of("DayPoint", 5, "WeekPoint", 5)), "pts after second daily");

      // DailyBox_2 (5 pts -> 60g + 2x Reward_Potion) and Daily_Point_Rule (5 pts -> 40g)
      var db2 = thu.claimDailyBox(OWNER, "DailyBox_2");
      expect(db2.granted() && db2.gold() == 265, "DailyBox_2 grant");
      var dpr = thu.claim(OWNER, "Daily_Point_Rule");
      expect(dpr.granted() && dpr.gold() == 305, "Daily_Point_Rule auto-unlocked grant");
      expect(!thu.claim(OWNER, "Daily_Point_Rule").granted(), "Daily_Point_Rule duplicate rejected");

      // WeeklyBox_1 unlocked at 4 pts (5 >= 4) -> 150g + 1x Reward_Box
      var wk1 = thu.claimWeeklyReward(OWNER);
      expect(wk1.granted() && wk1.gold() == 455 && wk1.items().size() == 1, "WeeklyBox_1 grant");
      expect(!thu.claimWeeklyReward(OWNER).granted(), "WeeklyBox_1 duplicate rejected");
      var achThu = thu.achievement(OWNER);
      expect(achThu.weekReward() == 1 && achThu.weeklyRewardReceived(), "thu achievement weekly state");

      // Weekly mission accepted & claimed on Thursday (0 pts, 100g) -> stays claimed on Friday
      expect(thu.accept(OWNER, "Weekly_Clear_W"), "accept Weekly_Clear_W");
      thu.record(OWNER, "ev_wk_1", DailyMissionRules.Event.STAGE_CLEAR, "Stage_W");
      var wkMission = thu.claim(OWNER, "Weekly_Clear_W");
      expect(wkMission.granted() && wkMission.gold() == 555, "Weekly_Clear_W grant");

      // User reset once on Thursday (MaxUserResetCount = 1)
      expect(thu.resetDaily(OWNER), "first daily reset allowed");
      expect(!thu.resetDaily(OWNER), "second daily reset rejected");
      expect(thu.achievement(OWNER).userResetCount() == 1, "reset count tracked");

      // Cross-day rollover to Friday: DayPoint resets to 0, WeekPoint persists at 5
      expect(fri.points(OWNER).equals(Map.of("DayPoint", 0, "WeekPoint", 5)), "fri rollover points");
      expect(!fri.claim(OWNER, "Weekly_Clear_W").granted(), "weekly mission not reclaimable on fri");

      // Friday: complete Daily_Stage_A (+2 pts -> DayPoint=2, WeekPoint=7)
      expect(fri.accept(OWNER, "Daily_Stage_A"), "fri accept Daily_Stage_A");
      fri.record(OWNER, "ev_fri_stage_1", DailyMissionRules.Event.STAGE_CLEAR, "Stage_A");
      var c3 = fri.claim(OWNER, "Daily_Stage_A");
      expect(c3.granted() && c3.gold() == 605, "fri Daily_Stage_A grant");
      expect(fri.points(OWNER).equals(Map.of("DayPoint", 2, "WeekPoint", 7)), "fri pts reach 7");

      // WeeklyBox_2 unlocked at 7 pts -> only WeeklyBox_2 granted (300g + 2x Reward_Box)
      var wk2 = fri.claimWeeklyReward(OWNER);
      expect(wk2.granted() && wk2.gold() == 905 && wk2.items().size() == 1, "WeeklyBox_2 grant");
      expect(!fri.claimWeeklyReward(OWNER).granted(), "WeeklyBox_2 duplicate rejected");
      expect(fri.achievement(OWNER).weekReward() == 2, "fri achievement weekReward=2");

      // Weekly_Point_Rule unlocked at 7 pts -> 80g
      var wpr = fri.claim(OWNER, "Weekly_Point_Rule");
      expect(wpr.granted() && wpr.gold() == 985, "Weekly_Point_Rule grant");
      expect(!fri.claim(OWNER, "Weekly_Point_Rule").granted(), "Weekly_Point_Rule duplicate rejected");

      // Cross-week rollover to next Thursday: both DayPoint and WeekPoint reset to 0
      var achNext = nextThu.achievement(OWNER);
      expect(achNext.dayPoint() == 0 && achNext.weekPoint() == 0 && achNext.weekReward() == 0
          && !achNext.weeklyRewardReceived(), "next week full reset");
      expectThrows(() -> nextThu.claimWeeklyReward(OWNER), IllegalArgumentException.class, "next week unmet");
      expect(nextThu.accept(OWNER, "Weekly_Clear_W"), "new week accepts Weekly_Clear_W again");

      try (var conn = db.open()) {
        expect(RewardInventory.count(conn, OWNER, "Reward_Potion") == 3L, "total potions granted");
        expect(RewardInventory.count(conn, OWNER, "Reward_Box") == 3L, "total weekly boxes granted");
      }
    } finally {
      removeDir(home);
    }
  }

  private static void verifyRollbackAndUnconfiguredGuards() throws Exception {
    Path home = Files.createTempDirectory("g10-rollback-");
    try (var db = new Database(home.resolve("fixture.db").toString(), new SoloBalance(true, 0, 0, 0, 1, 150, 0))) {
      installSchema(db);
      var unconfigured = writeFixture(home, false);
      var plain = new DailyMissionService(db, unconfigured, Clock.fixed(THU_AT_CUT, ZoneOffset.UTC));
      expectThrows(() -> plain.claimWeeklyReward(OWNER), IllegalArgumentException.class, "unconfigured weekly rejects");
      expect(!plain.resetDaily(OWNER), "unconfigured reset rejects");

      var configured = writeFixture(home, true);
      var svc = new DailyMissionService(db, configured, Clock.fixed(THU_AT_CUT, ZoneOffset.UTC));
      expect(svc.accept(OWNER, "Daily_Stage_A"), "accept for rollback test");
      svc.record(OWNER, "ev_rb_1", DailyMissionRules.Event.STAGE_CLEAR, "Stage_A");
      expect(svc.claim(OWNER, "Daily_Stage_A").granted(), "claim for 2 pts");
      expect(svc.accept(OWNER, "Daily_Enhance_B"), "accept enhance for rollback test");
      svc.record(OWNER, "ev_rb_2", DailyMissionRules.Event.ATTEMPT_ENHANCE, "*");
      expect(svc.claim(OWNER, "Daily_Enhance_B").granted(), "claim for 5 pts");

      // 1) Rollback on RewardInventory.Full (MaxPossessionLimit exceeded)
      try (var conn = db.open(); var sql = conn.createStatement()) {
        sql.execute("UPDATE ItemInfo SET MaxPossessionLimit=0 WHERE Id='Reward_Box'");
        sql.execute("UPDATE ItemInfo SET MaxPossessionLimit=1 WHERE Id='Reward_Box'");
        sql.execute("INSERT INTO character_inventory(character_id,slot_key,slot_index,item_serial,item_serial_hi,"
            + "item_id,item_row_id,grade,durability,stack_count,equipped,tab) VALUES(42,0,0,1,0,'Reward_Box',2,'NORMAL',0,1,0,1)");
      }
      long goldBefore = readGold(db);
      expectThrows(() -> svc.claimWeeklyReward(OWNER), RewardInventory.Full.class, "weekly box bag full");
      expect(readGold(db) == goldBefore, "gold rolled back on bag full");
      expect(svc.achievement(OWNER).weekReward() == 0, "receipt rolled back on bag full");

      // 2) Rollback on SQLite trigger fault during wallet update on claimDailyBox
      try (var conn = db.open(); var sql = conn.createStatement()) {
        sql.execute("CREATE TRIGGER abort_gold BEFORE UPDATE OF gold ON game_character"
            + " BEGIN SELECT RAISE(ABORT,'simulated wallet write fault'); END");
      }
      expectThrows(() -> svc.claimDailyBox(OWNER, "DailyBox_1"), java.sql.SQLException.class, "daily box sql fault");
      expect(readGold(db) == goldBefore, "gold rolled back on sql fault");
      try (var conn = db.open()) {
        expect(RewardInventory.count(conn, OWNER, "Reward_Potion") == 0L, "items rolled back on sql fault");
        expect(DailyGrants.countPrefix(conn, OWNER, "DAILY_BOX:", "2026-12-24") == 0, "daily receipt rolled back");
      }
    } finally {
      removeDir(home);
    }
  }

  private static void verifyWireEncoding() {
    var ach = new DailyMissionService.Achievement(5, 7, 2, 1, true);
    Packet pkt = DailyMissionSync.achievementPacket(ach);
    expect(pkt.opcode() == 0x0069, "0x0069 opcode");
    var r = new PacketReader(pkt.body());
    r.u16(); // fieldTag("Achievement")
    expect(r.u16() == 30598, "DailyTodoAchievement type tag");
    expect(r.u32() == 5 && r.u32() == 7 && r.u32() == 2 && r.u32() == 1 && r.u8() == 1, "0x0069 payload fields");
    expect(r.remaining() == 0, "0x0069 exact length");

    Packet legacy = DailyMissionWire.points(Map.of("DayPoint", 5, "WeekPoint", 7));
    expect(legacy.opcode() == 0x0069 && legacy.body().length == pkt.body().length, "DailyMissionWire compatibility");
  }

  private static DailyMissionRules writeFixture(Path home, boolean includeSupport) throws Exception {
    Path dir = home.resolve("Common/Database/DailyTodo");
    Files.createDirectories(dir);
    Files.writeString(dir.resolve("DailyTodoInfo.xml"), """
        <allm><DailyTodoInfo>
          <item><Id value="Daily_Stage_A"/><MissionType value="REPEAT"/><ResetType value="DAILY"/>
            <AcceptCondition><Enable value="true"/><Level value="1"/></AcceptCondition>
            <ExcludeCondition><Enable value="false"/></ExcludeCondition>
            <CompleteCondition><DetailConditionCompleteType value="OR"/><StageClearCount value="1"/>
              <StageConditions><item><key value="Stage_A"/><value><ClearCount value="1"/></value></item></StageConditions>
            </CompleteCondition>
            <CompleteReward><Gold value="50"/><DailyTodoAchievementPoint value="2"/></CompleteReward>
          </item>
          <item><Id value="Daily_Enhance_B"/><MissionType value="REPEAT"/><ResetType value="DAILY"/>
            <AcceptCondition><Enable value="true"/><Level value="1"/></AcceptCondition>
            <ExcludeCondition><Enable value="false"/></ExcludeCondition>
            <CompleteCondition><AttemptEnhanceCount value="1"/></CompleteCondition>
            <CompleteReward><Gold value="30"/><DailyTodoAchievementPoint value="3"/></CompleteReward>
          </item>
          <item><Id value="Weekly_Clear_W"/><MissionType value="GROUP"/><ResetType value="WEEKLY"/>
            <AcceptCondition><Enable value="true"/><Level value="1"/></AcceptCondition>
            <ExcludeCondition><Enable value="false"/></ExcludeCondition>
            <CompleteCondition><DetailConditionCompleteType value="OR"/><StageClearCount value="1"/>
              <StageConditions><item><key value="Stage_W"/><value><ClearCount value="1"/></value></item></StageConditions>
            </CompleteCondition>
            <CompleteReward><Gold value="100"/></CompleteReward>
          </item>
          <item><Id value="Daily_Point_Rule"/><MissionType value="REPEAT"/><ResetType value="DAILY"/>
            <AcceptCondition><Enable value="true"/><Level value="1"/></AcceptCondition>
            <ExcludeCondition><Enable value="false"/></ExcludeCondition>
            <CompleteCondition><DayPoint value="5"/></CompleteCondition>
            <CompleteReward><Gold value="40"/></CompleteReward>
          </item>
          <item><Id value="Weekly_Point_Rule"/><MissionType value="WEEKLY"/><ResetType value="WEEKLY"/>
            <AcceptCondition><Enable value="true"/><Level value="1"/></AcceptCondition>
            <ExcludeCondition><Enable value="false"/></ExcludeCondition>
            <CompleteCondition><WeekPoint value="7"/></CompleteCondition>
            <CompleteReward><Gold value="80"/></CompleteReward>
          </item>
        </DailyTodoInfo></allm>
        """);
    Files.writeString(dir.resolve("DailyTodoInfo_CN.xml"), "<allm><DailyTodoInfo/></allm>");
    Path support = dir.resolve("DailyTodoSupportInfo.xml");
    if (includeSupport) {
      Files.writeString(support, """
          <allm><DailyTodoSupportInfo>
            <MaxUserResetCount value="1"/>
            <DailyRewards>
              <item><Id value="DailyBox_1"/><RequiredPoint value="2"/>
                <CompleteReward><Gold value="25"/><ItemsToGive><item><key value="Reward_Potion"/><value value="1"/></item></ItemsToGive></CompleteReward>
              </item>
              <item><Id value="DailyBox_2"/><RequiredPoint value="5"/>
                <CompleteReward><Gold value="60"/><ItemsToGive><item><key value="Reward_Potion"/><value value="2"/></item></ItemsToGive></CompleteReward>
              </item>
            </DailyRewards>
            <WeeklyRewards>
              <item><Id value="WeeklyBox_1"/><RequiredPoint value="4"/>
                <CompleteReward><Gold value="150"/><ItemsToGive><item><key value="Reward_Box"/><value value="1"/></item></ItemsToGive></CompleteReward>
              </item>
              <item><Id value="WeeklyBox_2"/><RequiredPoint value="7"/>
                <CompleteReward><Gold value="300"/><ItemsToGive><item><key value="Reward_Box"/><value value="2"/></item></ItemsToGive></CompleteReward>
              </item>
            </WeeklyRewards>
          </DailyTodoSupportInfo></allm>
          """);
    } else {
      Files.deleteIfExists(support);
    }
    return DailyMissionRules.load(home);
  }

  private static void installSchema(Database db) throws Exception {
    try (var conn = db.open(); var sql = conn.createStatement()) {
      sql.execute("CREATE TABLE game_character(id INTEGER PRIMARY KEY,level INTEGER,gold INTEGER,delete_at TEXT)");
      sql.execute("INSERT INTO game_character VALUES(42,70,100,NULL)");
      sql.execute("CREATE TABLE inventory_tab_map(code TEXT PRIMARY KEY,tab_value INTEGER,scope TEXT)");
      sql.execute("INSERT INTO inventory_tab_map VALUES('CONSUME',1,'SHARED')");
      sql.execute("CREATE TABLE ItemInfo(row_id INTEGER PRIMARY KEY,Id TEXT,InventoryTab TEXT,"
          + "MaxStackCount INTEGER,MaxPossessionLimit INTEGER,Grade TEXT,EquipInfo_MaxDurability REAL)");
      sql.execute("INSERT INTO ItemInfo VALUES(1,'Reward_Potion','CONSUME',99,0,'NORMAL',0)");
      sql.execute("INSERT INTO ItemInfo VALUES(2,'Reward_Box','CONSUME',99,0,'RARE',0)");
      sql.execute("CREATE TABLE character_inventory(id INTEGER PRIMARY KEY AUTOINCREMENT,character_id INTEGER,"
          + "slot_key INTEGER,slot_index INTEGER,item_serial INTEGER,item_serial_hi INTEGER,item_id TEXT,"
          + "item_row_id INTEGER,grade TEXT,durability REAL,stack_count INTEGER,equipped INTEGER,tab INTEGER,"
          + "option_choice TEXT DEFAULT '')");
      Phase4FeatureSchema.apply(conn);
    }
  }

  private static long readGold(Database db) throws Exception {
    try (var conn = db.open(); var st = conn.createStatement();
        var rs = st.executeQuery("SELECT gold FROM game_character WHERE id=42")) {
      rs.next();
      return rs.getLong(1);
    }
  }

  @FunctionalInterface
  private interface Action {
    void run() throws Exception;
  }

  private static void expectThrows(Action action, Class<? extends Throwable> expected, String label) {
    try {
      action.run();
    } catch (Throwable ex) {
      if (expected.isInstance(ex)) {
        return;
      }
      throw new AssertionError(label + ": expected " + expected.getSimpleName() + ", got " + ex, ex);
    }
    throw new AssertionError(label + ": expected " + expected.getSimpleName() + " but succeeded");
  }

  private static void expect(boolean ok, String label) {
    if (!ok) {
      throw new AssertionError("Failed assertion: " + label);
    }
  }

  private static void removeDir(Path dir) throws Exception {
    try (var walk = Files.walk(dir)) {
      for (var path : walk.sorted(Comparator.reverseOrder()).toList()) {
        Files.delete(path);
      }
    }
  }
}
