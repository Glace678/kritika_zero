// 【模块职责】回归验证 SDB 催化剂区间校验、专属/非 ADD 词条池及 0xDAFF 跳过过期催化剂栈。
// 【上游入口与下游输出】直接覆盖 RepairAndOptionService、NativeEquipmentOptions、EquipmentIdentificationValues 与 EconomyPacketRouter。
// 【线程模型与不变量】所有测试均使用独立临时 SQLite 与临时 XML，不触碰任何真实存档或生产库。
// 【安全修改指南（供人类与轻量 AI 阅读）】每次变更后通过 javac/java 运行本类全部用例并验证回滚与防篡改边界。
package org.jfzr.economy;

import io.netty.buffer.ByteBuf;
import io.netty.channel.embedded.EmbeddedChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.util.ArrayList;
import java.util.List;
import java.util.Properties;
import org.jfzr.balance.SoloBalance;
import org.jfzr.config.ServerConfig;
import org.jfzr.data.Database;
import org.jfzr.game.GameContext;
import org.jfzr.protocol.FrameCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.RoleListBuilder;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

public final class CatalystRulesAndOptionPoolsRegression {
  public static void main(String[] args) throws Exception {
    Path tmp = Files.createTempDirectory("catalyst-sdb-reg-");
    Path res = seedResources(tmp.resolve("res"));
    testCatalystLimitsAndTargetTypes(tmp.resolve("limits.db"), res);
    testSpecializedCategoryAndNonAddPools(tmp.resolve("pools.db"), res);
    testRouterSkipsExpiredCatalystStack(tmp.resolve("router.db"), res);
    testModifierReidentifyPoolsAndSegmentedLimits(tmp.resolve("modifiers.db"), res);
    testAccessoryPartsAndModifierTargetConstraints(tmp.resolve("accessory.db"), res);
    System.out.println("ALL CATALYST SDB RULES & OPTION POOLS REGRESSION CHECKS PASSED!");
  }

  private static void testCatalystLimitsAndTargetTypes(Path dbPath, Path res) throws Exception {
    try (var db = new Database(dbPath.toString(), SoloBalance.from(new Properties()))) {
      createSchema(db);
      seedBaseLimitRows(db);
      var svc = new RepairAndOptionService(db, res);

      // 品级 (1,5) + 装备等级 (50,70) + 角色等级 (60,75) + TargetItemType=WEAPON -> RARE Lv60 武器成功
      svc.identify(1L, 101L, 201L, 11L);
      req(queryLong(db, "SELECT stack_count FROM character_inventory WHERE id=201") == 2,
          "grade (1,5) catalyst consumes 1 on RARE Lv60 weapon");
      // LEGENDARY(5) 在 (1,5) 内 -> 成功
      svc.identify(1L, 102L, 201L, 12L);
      req(queryLong(db, "SELECT stack_count FROM character_inventory WHERE id=201") == 1,
          "grade (1,5) catalyst consumes 1 on LEGENDARY Lv60 weapon");
      // MYTH(6) 超出 (1,5) -> 拒绝且不扣费
      String mythBefore = queryStats(db, 103L);
      expectReject(() -> svc.identify(1L, 103L, 201L, 13L), "MYTH out of (1,5)");
      req(queryLong(db, "SELECT stack_count FROM character_inventory WHERE id=201") == 1
          && mythBefore.equals(queryStats(db, 103L)), "MYTH reject preserves stack and stats");
      // Lv40 武器超出 TargetLimitItemLevel (50,70) -> 拒绝
      expectReject(() -> svc.identify(1L, 104L, 201L, 14L), "item level 40 out of (50,70)");
      // RING 超出 TargetItemType=WEAPON -> 拒绝
      expectReject(() -> svc.identify(1L, 105L, 201L, 15L), "RING rejected by WEAPON catalyst");
      // TargetItemType=PET 对武器 -> 拒绝
      expectReject(() -> svc.identify(1L, 101L, 202L, 16L), "PET catalyst rejected on weapon");
      // 角色等级 50 低于 LimitLevel (60,75) -> 拒绝
      exec(db, "UPDATE game_character SET level=50 WHERE id=1");
      expectReject(() -> svc.identify(1L, 101L, 201L, 17L), "char level 50 out of (60,75)");
      req(queryLong(db, "SELECT stack_count FROM character_inventory WHERE id=201") == 1,
          "all rejected attempts keep catalyst stack intact");
      // REIDENTIFY_ALL 命中普通 OptionDetails 池
      exec(db, "UPDATE game_character SET level=65 WHERE id=1");
      svc.identify(1L, 101L, 203L, 18L);
      req(queryStats(db, 101L).contains("NormalOpt=12.0"),
          "REIDENTIFY_ALL rolls OptionDetails pool");
    }
    System.out.println("PASS [1/3]: 催化剂品级/装备等级/角色等级/部位区间校验与回滚");
  }

  private static void testSpecializedCategoryAndNonAddPools(Path dbPath, Path res) throws Exception {
    try (var db = new Database(dbPath.toString(), SoloBalance.from(new Properties()))) {
      createSchema(db);
      seedPoolRows(db);
      var svc = new RepairAndOptionService(db, res);

      // SpecificIdentifyTableId 首次鉴定 + 重鉴定均命中专属池（含 RATE/MULTIPLY 非 ADD 与非零 EventOptionCountRange）
      var idRes = svc.identifyBag(1L, 0, 0, 21L);
      req(idRes.rolls().containsKey("CriticalDamageRate"), "specific table first identify rolls RATE");
      req(queryStats(db, 301L).contains("CriticalDamageRate=0.15"),
          "RATE option without base persists raw rate value");
      svc.identify(1L, 301L, 401L, 22L);
      String reidStats = queryStats(db, 301L);
      req(reidStats.contains("AttackPower=220.0") && reidStats.contains("BossDamageRate=0.25"),
          "specific table reidentify resolves RATE with base (100*(1+0.1)*2=220) and raw RATE: " + reidStats);

      // 缺失的 SpecificIdentifyTableId 严禁回退通用池
      expectReject(() -> svc.identifyBag(1L, 0, 1, 23L), "missing specific table must fail");
      req(queryStats(db, 302L).isEmpty(), "missing specific table leaves stats empty");

      // EquipCategory 专属池优先于通用池（含 MULTIPLY）
      svc.identify(1L, 303L, 401L, 24L);
      req(queryStats(db, 303L).contains("AttackPower=300.0"),
          "EquipCategory KATANA pool resolves MULTIPLY (100*1.5*2=300)");

      // 空词条池安全失败并回滚催化剂
      long catBefore = queryLong(db, "SELECT stack_count FROM character_inventory WHERE id=401");
      expectReject(() -> svc.identify(1L, 304L, 401L, 25L), "empty option pool must fail");
      req(queryLong(db, "SELECT stack_count FROM character_inventory WHERE id=401") == catBefore,
          "empty option pool rolls back catalyst consumption");
    }
    System.out.println("PASS [2/3]: 专属鉴定表/EquipCategory 池、非 ADD 词条与空池安全回滚");
  }

  private static void testRouterSkipsExpiredCatalystStack(Path dbPath, Path res) throws Exception {
    String prevRoot = System.getProperty("jfzr.resourceRoot");
    System.setProperty("jfzr.resourceRoot", res.toString());
    try (var db = new Database(dbPath.toString(), SoloBalance.from(new Properties()))) {
      db.applySchema();
      org.jfzr.data.EquipmentMigration.apply(db);
      seedRouterDb(db);
      var ctor = GameContext.class.getDeclaredConstructor(ServerConfig.class, Database.class);
      ctor.setAccessible(true);
      try (GameContext ctx = ctor.newInstance(ServerConfig.load(), db)) {
        var channel = new EmbeddedChannel();
        try {
          var session = new Session("cat-skip-exp", channel, Stage.GAME);
          session.account("tester");
          session.accountId(10L);
          session.selectCharacter(ctx.characters().findById(101));
          session.playerSerial(101);
          session.villageEntry(true);
          session.combatPlayerHp(1000);

          // 槽位 0 为过期催化剂(stack=2)，槽位 1 为有效催化剂(stack=1, Grade(1,5) Lv(50,70))
          Packet reqPkt = buildReidentifyPacket("Cat_Limited_01", 0, 0);
          var replies = dispatchAndDrain(ctx, session, channel, reqPkt);
          req(findReidentifyResult(replies) == 0, "0xDAFF succeeds using unexpired stack in slot 1");
          req(queryLong(db, "SELECT stack_count FROM character_inventory WHERE id=6101") == 2,
              "expired stack in slot 0 must remain untouched");
          req(queryLong(db, "SELECT count(*) FROM character_inventory WHERE id=6102") == 0,
              "unexpired stack in slot 1 (count=1) must be consumed and deleted");
          req(queryStats(db, 6001L).contains("GoodOpt=50.0"),
              "0xDAFF updates target equipment options");
          req(queryLong(db, "SELECT count(*) FROM economy_ledger_tx WHERE reason_opcode=" + 0xDAFF) == 1,
              "0xDAFF writes ReforgeCatalystJournal transaction");

          // 仅剩过期催化剂时再次请求 -> 必须拒绝，不触碰过期行
          var failReplies = dispatchAndDrain(ctx, session, channel, reqPkt);
          req(findReidentifyResult(failReplies) == 1, "0xDAFF rejects when only expired stack remains");
          req(queryLong(db, "SELECT stack_count FROM character_inventory WHERE id=6101") == 2,
              "expired stack still untouched after rejection");
        } finally {
          channel.finishAndReleaseAll();
        }
      }
    } finally {
      restoreProperty("jfzr.resourceRoot", prevRoot);
    }
    System.out.println("PASS [3/4]: EconomyPacketRouter 0xDAFF 自动跳过前置过期催化剂并记账");
  }

  private static void testModifierReidentifyPoolsAndSegmentedLimits(Path dbPath, Path res)
      throws Exception {
    try (var db = new Database(dbPath.toString(), SoloBalance.from(new Properties()))) {
      createSchema(db);
      seedBaseLimitRows(db);
      exec(db, "INSERT INTO ItemInfo VALUES"
          + "(13,'Cat_NormalSingle','CONSUME_TAB','','','1',0.0,'',NULL,NULL,'','REIDENTIFY','TargetItemType','WEAPON','(1,5)','(50,70)','(60,75)'),"
          + "(14,'Cat_GoodSingle','CONSUME_TAB','','','1',0.0,'',NULL,NULL,'','REIDENTIFY_GOOD','TargetItemType','WEAPON','(1,5)','(50,70)','(60,75)'),"
          + "(15,'Prot_Limited','CONSUME_TAB','','','1',0.0,'',NULL,NULL,'','REIDENTIFY_PROTECT','TargetItemType','WEAPON','(1,5)','(50,70)','(60,75)')");
      exec(db, "INSERT INTO character_inventory(id,character_id,slot_key,slot_index,item_serial,item_serial_hi,"
          + "item_id,item_row_id,grade,durability,stack_count,equipped,tab,option_choice,expire_time) VALUES"
          + "(204,1,3,3,2004,1,'Cat_NormalSingle',13,'RARE',0.0,3,0,1,NULL,'2099-01-01 00:00:00'),"
          + "(205,1,4,4,2005,1,'Cat_GoodSingle',14,'RARE',0.0,3,0,1,NULL,'2099-01-01 00:00:00'),"
          + "(206,1,5,5,2006,1,'Prot_Limited',15,'RARE',0.0,3,0,1,NULL,'2099-01-01 00:00:00')");
      var svc = new RepairAndOptionService(db, res);

      // REIDENTIFY_ALL via reidentifyWithModifiers without protector -> OptionDetails only, direct apply, no pending.
      var normalDirect = svc.reidentifyWithModifiers(
          1L, 0, 0, "Cat_Normal", new RepairAndOptionService.ReidentifyModifiers("", "", java.util.Map.of()), 31L, 0xD73C);
      req(!normalDirect.pending(), "no protector must not stage pending");
      req(queryStats(db, 101L).contains("NormalOpt=12.0") && !queryStats(db, 101L).contains("GoodOpt="),
          "REIDENTIFY_ALL via reidentifyWithModifiers must roll OptionDetails");
      req(queryLong(db, "SELECT count(*) FROM economy_ledger_tx WHERE reason_opcode=" + 0xD73C) == 1,
          "reidentifyWithModifiers with 0xD73C must record opcode 0xD73C in ReforgeCatalystJournal");

      // REIDENTIFY (segmented) with segmented protector -> OptionDetails only, staged pending.
      var normalStaged = svc.reidentifyWithModifiers(
          1L, 0, 0, "Cat_NormalSingle",
          new RepairAndOptionService.ReidentifyModifiers("Prot_Limited", "", java.util.Map.of()), 32L, 0xDAFF);
      req(normalStaged.pending() && normalStaged.candidateOptions().containsKey("NormalOpt")
          && !normalStaged.candidateOptions().containsKey("GoodOpt"),
          "REIDENTIFY with segmented protector must stage OptionDetails only");

      // REIDENTIFY_GOOD (segmented) without protector -> GoodOptionDetails, direct apply, clears pending.
      var goodDirect = svc.reidentifyWithModifiers(
          1L, 0, 0, "Cat_GoodSingle",
          new RepairAndOptionService.ReidentifyModifiers("", "", java.util.Map.of()), 33L, 0xDAFF);
      req(!goodDirect.pending() && queryStats(db, 101L).contains("GoodOpt=50.0"),
          "REIDENTIFY_GOOD must roll GoodOptionDetails directly without protector");
      req(queryLong(db, "SELECT count(*) FROM pending_reidentify_options WHERE character_id=1 AND instance_id=101") == 0,
          "direct reidentify without protector must clear stale pending row");

      // Segmented protector on RING (slot 4) with unlimited Cat_Normal -> reject & roll back both.
      long catBefore = queryLong(db, "SELECT stack_count FROM character_inventory WHERE id=203");
      long protBefore = queryLong(db, "SELECT stack_count FROM character_inventory WHERE id=206");
      expectReject(
          () -> svc.reidentifyWithModifiers(
              1L, 0, 4, "Cat_Normal",
              new RepairAndOptionService.ReidentifyModifiers("Prot_Limited", "", java.util.Map.of()), 34L, 0xD73C),
          "WEAPON-only segmented protector on RING must reject");
      req(queryLong(db, "SELECT stack_count FROM character_inventory WHERE id=203") == catBefore
          && queryLong(db, "SELECT stack_count FROM character_inventory WHERE id=206") == protBefore,
          "rejected modifier reidentify must atomically roll back catalyst and protector");
    }
    System.out.println("PASS [4/5]: 修饰重鉴定真实池模式、无保护石直落、分段保护石与 0xD73C 记账");
  }

  private static void testAccessoryPartsAndModifierTargetConstraints(Path dbPath, Path res)
      throws Exception {
    try (var db = new Database(dbPath.toString(), SoloBalance.from(new Properties()))) {
      createSchema(db);
      seedBaseLimitRows(db);
      exec(db, "INSERT INTO ItemInfo VALUES"
          + "(31,'Neck_Rare_60','EQUIPMENT_TAB','NECK','','60',100.0,'true',NULL,NULL,'','','','','','',''),"
          + "(32,'Ear_Rare_60','EQUIPMENT_TAB','EAR','','60',100.0,'true',NULL,NULL,'','','','','','',''),"
          + "(33,'Finger_Rare_60','EQUIPMENT_TAB','FINGER','','60',100.0,'true',NULL,NULL,'','','','','','',''),"
          + "(34,'Head_Rare_60','EQUIPMENT_TAB','HEAD','','60',100.0,'true',NULL,NULL,'','','','','','',''),"
          + "(35,'Cat_Acc_Good','CONSUME_TAB','','','1',0.0,'',NULL,NULL,'','REIDENTIFY_ALL_GOOD','TargetItemType','ACCESSORY','(1,5)','(50,70)','(60,75)'),"
          + "(36,'Cat_Acc_Normal','CONSUME_TAB','','','1',0.0,'',NULL,NULL,'','REIDENTIFY_ALL','TargetItemType','ACCESSORY','(0,0)','(0,0)','(0,0)'),"
          + "(37,'Prot_Acc','CONSUME_TAB','','','1',0.0,'',NULL,NULL,'','REIDENTIFY_PROTECT','TargetItemType','ACCESSORY','(1,5)','(50,70)','(60,75)'),"
          + "(38,'Prot_All','CONSUME_TAB','','','1',0.0,'',NULL,NULL,'','REIDENTIFY_PROTECT','TargetItemType','ALL','(0,0)','(0,0)','(0,0)')");
      exec(db, "INSERT INTO character_inventory(id,character_id,slot_key,slot_index,item_serial,item_serial_hi,"
          + "item_id,item_row_id,grade,durability,stack_count,equipped,tab,option_choice,expire_time) VALUES"
          + "(106,1,5,5,1006,1,'Neck_Rare_60',31,'RARE',100.0,1,0,0,'p3:SDB-identify',NULL),"
          + "(107,1,6,6,1007,1,'Ear_Rare_60',32,'RARE',100.0,1,0,0,'p3:SDB-identify',NULL),"
          + "(108,1,7,7,1008,1,'Finger_Rare_60',33,'RARE',100.0,1,0,0,'p3:SDB-identify',NULL),"
          + "(109,1,8,8,1009,1,'Head_Rare_60',34,'RARE',100.0,1,0,0,'p3:SDB-identify',NULL),"
          + "(211,1,3,3,2011,1,'Cat_Acc_Good',35,'RARE',0.0,10,0,1,NULL,'2099-01-01 00:00:00'),"
          + "(212,1,4,4,2012,1,'Cat_Acc_Normal',36,'RARE',0.0,10,0,1,NULL,'2099-01-01 00:00:00'),"
          + "(213,1,5,5,2013,1,'Prot_Acc',37,'RARE',0.0,10,0,1,NULL,'2099-01-01 00:00:00'),"
          + "(214,1,6,6,2014,1,'Prot_All',38,'RARE',0.0,10,0,1,NULL,'2099-01-01 00:00:00')");
      exec(db, "INSERT INTO equipment_instance_status VALUES(109,'STATUS','AttackPower',77.0,'p3:SDB-identify')");
      var svc = new RepairAndOptionService(db, res);

      // 1. SDB accessory parts NECK / EAR / FINGER (empty EquipCategory) pass TargetItemType=ACCESSORY
      //    in both reidentifyBag and reidentifyWithModifiers.
      int[] accSlots = {5, 6, 7};
      long[] accIds = {106L, 107L, 108L};
      for (int i = 0; i < accSlots.length; i++) {
        svc.reidentifyBag(1L, 0, accSlots[i], "Cat_Acc_Normal", 40L + i);
        req(queryStats(db, accIds[i]).contains("NormalOpt=12.0"),
            "reidentifyBag ACCESSORY normal catalyst must accept SDB part slot " + accSlots[i]);
        var modRes = svc.reidentifyWithModifiers(
            1L, 0, accSlots[i], "Cat_Acc_Good",
            new RepairAndOptionService.ReidentifyModifiers("Prot_Acc", "", java.util.Map.of()),
            50L + i, 0xD73C);
        req(modRes.pending() && modRes.candidateOptions().containsKey("GoodOpt"),
            "reidentifyWithModifiers ACCESSORY catalyst+protector must accept SDB part slot " + accSlots[i]);
        svc.confirmPendingReidentify(1L, accIds[i], true);
        req(queryStats(db, accIds[i]).contains("GoodOpt=50.0"),
            "confirmed ACCESSORY modifier reidentify must persist GoodOpt for slot " + accSlots[i]);
      }

      // 2. TargetItemType=WEAPON catalyst on HEAD armor via reidentifyWithModifiers -> atomic reject.
      long wepCatBefore = queryLong(db, "SELECT stack_count FROM character_inventory WHERE id=201");
      long protAllBefore = queryLong(db, "SELECT stack_count FROM character_inventory WHERE id=214");
      String headBefore = queryStats(db, 109L);
      expectReject(
          () -> svc.reidentifyWithModifiers(
              1L, 0, 8, "Cat_Limited",
              new RepairAndOptionService.ReidentifyModifiers("Prot_All", "", java.util.Map.of()),
              61L, 0xD73C),
          "WEAPON catalyst on HEAD armor via reidentifyWithModifiers must reject");
      req(queryLong(db, "SELECT stack_count FROM character_inventory WHERE id=201") == wepCatBefore
          && queryLong(db, "SELECT stack_count FROM character_inventory WHERE id=214") == protAllBefore
          && headBefore.equals(queryStats(db, 109L)),
          "WEAPON catalyst on HEAD reject must roll back all items and preserve stats");

      // 3. Segmented (1,5)/(50,70)/(60,75) catalyst via reidentifyWithModifiers: in-range passes, out-of-range rejects.
      var inRange = svc.reidentifyWithModifiers(
          1L, 0, 0, "Cat_Limited",
          new RepairAndOptionService.ReidentifyModifiers("Prot_All", "", java.util.Map.of()),
          62L, 0xDAFF);
      req(inRange.pending() && inRange.candidateOptions().containsKey("GoodOpt"),
          "segmented (50,70) catalyst in reidentifyWithModifiers must pass on RARE Lv60 weapon");
      svc.confirmPendingReidentify(1L, 101L, false);

      long catAfterPass = queryLong(db, "SELECT stack_count FROM character_inventory WHERE id=201");
      long protAfterPass = queryLong(db, "SELECT stack_count FROM character_inventory WHERE id=214");
      // Lv40 weapon out of (50,70)
      expectReject(
          () -> svc.reidentifyWithModifiers(
              1L, 0, 3, "Cat_Limited",
              new RepairAndOptionService.ReidentifyModifiers("Prot_All", "", java.util.Map.of()),
              63L, 0xDAFF),
          "Lv40 weapon out of (50,70) via reidentifyWithModifiers must reject");
      // MYTH weapon out of (1,5)
      expectReject(
          () -> svc.reidentifyWithModifiers(
              1L, 0, 2, "Cat_Limited",
              new RepairAndOptionService.ReidentifyModifiers("Prot_All", "", java.util.Map.of()),
              64L, 0xDAFF),
          "MYTH weapon out of (1,5) via reidentifyWithModifiers must reject");
      // Character level 50 out of (60,75)
      exec(db, "UPDATE game_character SET level=50 WHERE id=1");
      expectReject(
          () -> svc.reidentifyWithModifiers(
              1L, 0, 0, "Cat_Limited",
              new RepairAndOptionService.ReidentifyModifiers("Prot_All", "", java.util.Map.of()),
              65L, 0xDAFF),
          "char level 50 out of (60,75) via reidentifyWithModifiers must reject");
      req(queryLong(db, "SELECT stack_count FROM character_inventory WHERE id=201") == catAfterPass
          && queryLong(db, "SELECT stack_count FROM character_inventory WHERE id=214") == protAfterPass,
          "out-of-range segmented catalyst rejects in reidentifyWithModifiers must not consume items");
    }
    System.out.println("PASS [5/5]: 原版 SDB 饰品部位 NECK/EAR/FINGER 与修饰路径跨部位/分段区间原子校验");
  }

  private static void seedBaseLimitRows(Database db) throws Exception {
    exec(db, "INSERT INTO game_character VALUES(1, 50000, 65)");
    exec(db, "INSERT INTO equipment_level_status VALUES(60,'AttackPower',1.0),(60,'GoodOpt',1.0),(60,'NormalOpt',1.0)");
    exec(db, "INSERT INTO ItemInfo VALUES"
        + "(1,'Wep_Rare_60','EQUIPMENT_TAB','MAIN_WEAPON','','60',100.0,'true',NULL,NULL,'','','','','','',''),"
        + "(2,'Wep_Leg_60','EQUIPMENT_TAB','MAIN_WEAPON','','60',100.0,'true',NULL,NULL,'','','','','','',''),"
        + "(3,'Wep_Myth_60','EQUIPMENT_TAB','MAIN_WEAPON','','60',100.0,'true',NULL,NULL,'','','','','','',''),"
        + "(4,'Wep_Rare_40','EQUIPMENT_TAB','MAIN_WEAPON','','40',100.0,'true',NULL,NULL,'','','','','','',''),"
        + "(5,'Ring_Rare_60','EQUIPMENT_TAB','RING','','60',100.0,'true',NULL,NULL,'','','','','','',''),"
        + "(10,'Cat_Limited','CONSUME_TAB','','','1',0.0,'',NULL,NULL,'','REIDENTIFY_ALL_GOOD','TargetItemType','WEAPON','(1,5)','(50,70)','(60,75)'),"
        + "(11,'Cat_Pet','CONSUME_TAB','','','1',0.0,'',NULL,NULL,'','REIDENTIFY_ALL_GOOD','TargetItemType','PET','(0,0)','(0,0)','(0,0)'),"
        + "(12,'Cat_Normal','CONSUME_TAB','','','1',0.0,'',NULL,NULL,'','REIDENTIFY_ALL','TargetItemType','ALL','(0,0)','(0,0)','(0,0)')");
    exec(db, "INSERT INTO character_inventory(id,character_id,slot_key,slot_index,item_serial,item_serial_hi,"
        + "item_id,item_row_id,grade,durability,stack_count,equipped,tab,option_choice,expire_time) VALUES"
        + "(101,1,0,0,1001,1,'Wep_Rare_60',1,'RARE',100.0,1,0,0,'p3:SDB-identify',NULL),"
        + "(102,1,1,1,1002,1,'Wep_Leg_60',2,'LEGENDARY',100.0,1,0,0,'p3:SDB-identify',NULL),"
        + "(103,1,2,2,1003,1,'Wep_Myth_60',3,'MYTH',100.0,1,0,0,'p3:SDB-identify',NULL),"
        + "(104,1,3,3,1004,1,'Wep_Rare_40',4,'RARE',100.0,1,0,0,'p3:SDB-identify',NULL),"
        + "(105,1,4,4,1005,1,'Ring_Rare_60',5,'RARE',100.0,1,0,0,'p3:SDB-identify',NULL),"
        + "(201,1,0,0,2001,1,'Cat_Limited',10,'RARE',0.0,3,0,1,NULL,'2099-01-01 00:00:00'),"
        + "(202,1,1,1,2002,1,'Cat_Pet',11,'RARE',0.0,2,0,1,NULL,'2099-01-01 00:00:00'),"
        + "(203,1,2,2,2003,1,'Cat_Normal',12,'RARE',0.0,2,0,1,NULL,'2099-01-01 00:00:00')");
    exec(db, "INSERT INTO equipment_instance_status VALUES(103,'STATUS','AttackPower',99.0,'p3:SDB-identify')");
  }

  private static void seedPoolRows(Database db) throws Exception {
    exec(db, "INSERT INTO game_character VALUES(1, 50000, 70)");
    exec(db, "INSERT INTO equipment_level_status VALUES(60,'AttackPower',2.0)");
    exec(db, "INSERT INTO ItemInfo VALUES"
        + "(21,'Wep_Spec','EQUIPMENT_TAB','MAIN_WEAPON','','60',100.0,'false','AttackPower','100','SpecTable_Endgame','','','','','',''),"
        + "(22,'Wep_BadSpec','EQUIPMENT_TAB','MAIN_WEAPON','','60',100.0,'false',NULL,NULL,'SpecTable_Missing','','','','','',''),"
        + "(23,'Wep_Katana','EQUIPMENT_TAB','MAIN_WEAPON','KATANA','60',100.0,'true','AttackPower','100','','','','','','',''),"
        + "(24,'Wep_EmptyPool','EQUIPMENT_TAB','MAIN_WEAPON','','60',100.0,'true',NULL,NULL,'SpecTable_Empty','','','','','',''),"
        + "(25,'Cat_All','CONSUME_TAB','','','1',0.0,'',NULL,NULL,'','REIDENTIFY_ALL_GOOD','TargetItemType','ALL','(0,0)','(0,0)','(0,0)')");
    exec(db, "INSERT INTO character_inventory(id,character_id,slot_key,slot_index,item_serial,item_serial_hi,"
        + "item_id,item_row_id,grade,durability,stack_count,equipped,tab,option_choice,expire_time) VALUES"
        + "(301,1,0,0,3001,1,'Wep_Spec',21,'RARE',100.0,1,0,0,NULL,NULL),"
        + "(302,1,1,1,3002,1,'Wep_BadSpec',22,'RARE',100.0,1,0,0,NULL,NULL),"
        + "(303,1,2,2,3003,1,'Wep_Katana',23,'RARE',100.0,1,0,0,'p3:SDB-identify',NULL),"
        + "(304,1,3,3,3004,1,'Wep_EmptyPool',24,'RARE',100.0,1,0,0,'p3:SDB-identify',NULL),"
        + "(401,1,0,0,4001,1,'Cat_All',25,'RARE',0.0,5,0,1,NULL,'2099-01-01 00:00:00')");
  }

  private static void seedRouterDb(Database db) throws Exception {
    try (Connection conn = db.open(); var st = conn.createStatement()) {
      st.execute("INSERT INTO account(id,login,password_hash) VALUES(10,'tester','')");
      st.execute("INSERT INTO game_character(id,account_id,slot_index,name,class_id,level,gold) "
          + "VALUES(101,10,0,'Hero',1,65,10000)");
      if (!TradeModels.columnExists(conn, "character_inventory", "expire_time")) {
        st.execute("ALTER TABLE character_inventory ADD COLUMN expire_time TEXT DEFAULT ''");
      }
      st.execute("DROP TABLE IF EXISTS ItemInfo");
      st.execute("CREATE TABLE ItemInfo(row_id INTEGER PRIMARY KEY, Id TEXT, InventoryTab TEXT, "
          + "EquipInfo_EquipPart TEXT, EquipInfo_EquipCategory TEXT DEFAULT '', ItemLevel TEXT, "
          + "EquipInfo_MaxDurability REAL, EquipInfo_Identified TEXT, EquipInfo_Status_key TEXT, "
          + "EquipInfo_Status_value TEXT, EquipInfo_SpecificIdentifyTableId TEXT, "
          + "UsableInfo_UseEffect TEXT, UsableInfo_Params_key TEXT, UsableInfo_Params_value TEXT, "
          + "UsableInfo_TargetLimitGrade TEXT, UsableInfo_TargetLimitItemLevel TEXT, "
          + "UsableInfo_LimitLevel TEXT, Grade TEXT, MaxStackCount INTEGER DEFAULT 1, "
          + "MaxPossessionLimit INTEGER DEFAULT 0, src_file TEXT DEFAULT '', "
          + "EquipInfo_BaseStatusId TEXT DEFAULT '')");
      st.execute("CREATE TABLE IF NOT EXISTS item_detail(equip_id INTEGER PRIMARY KEY, attack_power REAL)");
      st.execute("CREATE TABLE IF NOT EXISTS character_equipment(character_id INTEGER, instance_id INTEGER, slot TEXT)");
      st.execute("CREATE TABLE IF NOT EXISTS equipment_instance_status("
          + "instance_id INTEGER, kind TEXT, status_key TEXT, value REAL, source TEXT)");
      st.execute("CREATE TABLE IF NOT EXISTS equipment_level_status(level INTEGER, status_key TEXT, factor REAL)");
      st.execute("CREATE TABLE IF NOT EXISTS item_status_by_level(level INTEGER, attack_power REAL)");
      st.execute("INSERT INTO ItemInfo VALUES"
          + "(501,'Weapon_60','EQUIPMENT_TAB','MAIN_WEAPON','','60',100.0,'true',NULL,NULL,'','','','','','','','RARE',1,0,'',''),"
          + "(502,'Cat_Limited_01','CONSUME_TAB','','','1',0.0,'',NULL,NULL,'','REIDENTIFY_ALL_GOOD','TargetItemType','WEAPON','(1,5)','(50,70)','(60,75)','RARE',99,0,'','')");
      st.execute("INSERT INTO character_inventory(id,character_id,slot_key,item_serial,item_serial_hi,item_row_id,"
          + "item_id,tab,slot_index,stack_count,equipped,enhance_level,grade,durability,option_choice,expire_time) VALUES"
          + "(6001,101,0,96001,1,501,'Weapon_60',0,0,1,0,0,'RARE',100.0,'p3:SDB-identify',NULL),"
          + "(6101,101,0,96101,1,502,'Cat_Limited_01',1,0,2,0,0,'RARE',0,'','2020-01-01 00:00:00'),"
          + "(6102,101,1,96102,1,502,'Cat_Limited_01',1,1,1,0,0,'RARE',0,'','2099-01-01 00:00:00')");
    }
  }

  private static void createSchema(Database db) throws Exception {
    exec(db, "CREATE TABLE game_character(id INTEGER PRIMARY KEY, gold INT, level INT)");
    exec(db, "CREATE TABLE ItemInfo(row_id INTEGER PRIMARY KEY, Id TEXT, InventoryTab TEXT, "
        + "EquipInfo_EquipPart TEXT, EquipInfo_EquipCategory TEXT, ItemLevel TEXT, "
        + "EquipInfo_MaxDurability REAL, EquipInfo_Identified TEXT, EquipInfo_Status_key TEXT, "
        + "EquipInfo_Status_value TEXT, EquipInfo_SpecificIdentifyTableId TEXT, "
        + "UsableInfo_UseEffect TEXT, UsableInfo_Params_key TEXT, UsableInfo_Params_value TEXT, "
        + "UsableInfo_TargetLimitGrade TEXT, UsableInfo_TargetLimitItemLevel TEXT, UsableInfo_LimitLevel TEXT)");
    exec(db, "CREATE TABLE character_inventory(id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INT, "
        + "slot_key INT, slot_index INT, item_serial INT, item_serial_hi INT, item_id TEXT, "
        + "item_row_id INT, grade TEXT, durability REAL, stack_count INT, equipped INT, tab INT, "
        + "option_choice TEXT, expire_time TEXT)");
    exec(db, "CREATE TABLE character_equipment(character_id INT, slot TEXT, instance_id INT)");
    exec(db, "CREATE TABLE item_detail(equip_id INT, attack_power REAL)");
    exec(db, "CREATE TABLE equipment_instance_status(instance_id INT, kind TEXT, status_key TEXT, value REAL, source TEXT)");
    exec(db, "CREATE TABLE equipment_level_status(level INT, status_key TEXT, factor REAL)");
  }

  private static Path seedResources(Path res) throws Exception {
    Path dbDir = res.resolve("Common/Database");
    Path itemDir = dbDir.resolve("Item");
    Path luaDir = res.resolve("Common/Script/Formula");
    Files.createDirectories(itemDir);
    Files.createDirectories(luaDir);
    Files.writeString(dbDir.resolve("GeneralInfo_CN.xml"),
        "<root><item><RepairFeeRateOfEquipmentPrice value=\"0.1\"/>"
            + "<WeaponDurabilityDecreasePerHit value=\"0.1\"/>"
            + "<ArmorDurabilityDecreasePerHit value=\"0.1\"/>"
            + "<AccessoryDurabilityDecreasePerHit value=\"0.1\"/></item></root>");
    Files.writeString(dbDir.resolve("IdentifyOptionList.xml"),
        "<root><item><item value=\"/Database/IdentifyPools.xml\"/></item></root>");
    Files.writeString(dbDir.resolve("IdentifyPools.xml"),
        "<root><item>"
            + "<item><EquipPart value=\"MAIN_WEAPON\"/><Grade value=\"RARE\"/><EquipCategory value=\"\"/><Id value=\"\"/>"
            + "<OptionDetails><item><LevelRange value=\"(1, 100)\"/><StatusCountRange value=\"(1, 1)\"/>"
            + "<Statuses><item><IncreaseType value=\"ADD\"/><Id value=\"NormalOpt\"/><ValueRange value=\"(12, 12)\"/><Probability value=\"1.0\"/></item></Statuses></item></OptionDetails>"
            + "<GoodOptionDetails><item><LevelRange value=\"(1, 100)\"/><StatusCountRange value=\"(1, 1)\"/>"
            + "<Statuses><item><IncreaseType value=\"ADD\"/><Id value=\"GoodOpt\"/><ValueRange value=\"(50, 50)\"/><Probability value=\"1.0\"/></item></Statuses></item></GoodOptionDetails></item>"
            + "<item><EquipPart value=\"MAIN_WEAPON\"/><Grade value=\"LEGENDARY\"/><EquipCategory value=\"\"/><Id value=\"\"/>"
            + "<OptionDetails/><GoodOptionDetails><item><LevelRange value=\"(1, 100)\"/><StatusCountRange value=\"(1, 1)\"/>"
            + "<Statuses><item><IncreaseType value=\"ADD\"/><Id value=\"GoodOpt\"/><ValueRange value=\"(80, 80)\"/><Probability value=\"1.0\"/></item></Statuses></item></GoodOptionDetails></item>"
            + "<item><EquipPart value=\"MAIN_WEAPON\"/><Grade value=\"MYTH\"/><EquipCategory value=\"\"/><Id value=\"\"/>"
            + "<OptionDetails/><GoodOptionDetails><item><LevelRange value=\"(1, 100)\"/><StatusCountRange value=\"(1, 1)\"/>"
            + "<Statuses><item><IncreaseType value=\"ADD\"/><Id value=\"GoodOpt\"/><ValueRange value=\"(99, 99)\"/><Probability value=\"1.0\"/></item></Statuses></item></GoodOptionDetails></item>"
            + "<item><EquipPart value=\"\"/><Grade value=\"\"/><EquipCategory value=\"\"/><Id value=\"SpecTable_Endgame\"/>"
            + "<OptionDetails><item><LevelRange value=\"(0, 0)\"/><StatusCountRange value=\"(1, 1)\"/><EventOptionCountRange value=\"(0, 1)\"/>"
            + "<Statuses><item><IncreaseType value=\"RATE\"/><Id value=\"CriticalDamageRate\"/><ValueRange value=\"(0.15, 0.15)\"/><Probability value=\"1.0\"/></item></Statuses></item></OptionDetails>"
            + "<GoodOptionDetails><item><LevelRange value=\"(1, 100)\"/><StatusCountRange value=\"(2, 2)\"/><MasteryStatusCountRange value=\"(0, 1)\"/>"
            + "<Statuses>"
            + "<item><IncreaseType value=\"RATE\"/><Id value=\"AttackPower\"/><ValueRange value=\"(0.10, 0.10)\"/><Probability value=\"1.0\"/></item>"
            + "<item><IncreaseType value=\"PERCENT\"/><Id value=\"BossDamageRate\"/><ValueRange value=\"(0.25, 0.25)\"/><Probability value=\"1.0\"/></item>"
            + "</Statuses></item></GoodOptionDetails></item>"
            + "<item><EquipPart value=\"\"/><Grade value=\"\"/><EquipCategory value=\"\"/><Id value=\"SpecTable_Empty\"/>"
            + "<OptionDetails/><GoodOptionDetails><item><LevelRange value=\"(1, 100)\"/><StatusCountRange value=\"(1, 1)\"/><Statuses/></item></GoodOptionDetails></item>"
            + "<item><EquipPart value=\"MAIN_WEAPON\"/><Grade value=\"RARE\"/><EquipCategory value=\"KATANA\"/><Id value=\"\"/>"
            + "<OptionDetails/><GoodOptionDetails><item><LevelRange value=\"(1, 100)\"/><StatusCountRange value=\"(1, 1)\"/>"
            + "<Statuses><item><IncreaseType value=\"MULTIPLY\"/><Id value=\"AttackPower\"/><ValueRange value=\"(1.5, 1.5)\"/><Probability value=\"1.0\"/></item></Statuses></item></GoodOptionDetails></item>"
            + "<item><EquipPart value=\"NECK\"/><Grade value=\"RARE\"/><EquipCategory value=\"\"/><Id value=\"\"/>"
            + "<OptionDetails><item><LevelRange value=\"(1, 100)\"/><StatusCountRange value=\"(1, 1)\"/>"
            + "<Statuses><item><IncreaseType value=\"ADD\"/><Id value=\"NormalOpt\"/><ValueRange value=\"(12, 12)\"/><Probability value=\"1.0\"/></item></Statuses></item></OptionDetails>"
            + "<GoodOptionDetails><item><LevelRange value=\"(1, 100)\"/><StatusCountRange value=\"(1, 1)\"/>"
            + "<Statuses><item><IncreaseType value=\"ADD\"/><Id value=\"GoodOpt\"/><ValueRange value=\"(50, 50)\"/><Probability value=\"1.0\"/></item></Statuses></item></GoodOptionDetails></item>"
            + "<item><EquipPart value=\"EAR\"/><Grade value=\"RARE\"/><EquipCategory value=\"\"/><Id value=\"\"/>"
            + "<OptionDetails><item><LevelRange value=\"(1, 100)\"/><StatusCountRange value=\"(1, 1)\"/>"
            + "<Statuses><item><IncreaseType value=\"ADD\"/><Id value=\"NormalOpt\"/><ValueRange value=\"(12, 12)\"/><Probability value=\"1.0\"/></item></Statuses></item></OptionDetails>"
            + "<GoodOptionDetails><item><LevelRange value=\"(1, 100)\"/><StatusCountRange value=\"(1, 1)\"/>"
            + "<Statuses><item><IncreaseType value=\"ADD\"/><Id value=\"GoodOpt\"/><ValueRange value=\"(50, 50)\"/><Probability value=\"1.0\"/></item></Statuses></item></GoodOptionDetails></item>"
            + "<item><EquipPart value=\"FINGER\"/><Grade value=\"RARE\"/><EquipCategory value=\"\"/><Id value=\"\"/>"
            + "<OptionDetails><item><LevelRange value=\"(1, 100)\"/><StatusCountRange value=\"(1, 1)\"/>"
            + "<Statuses><item><IncreaseType value=\"ADD\"/><Id value=\"NormalOpt\"/><ValueRange value=\"(12, 12)\"/><Probability value=\"1.0\"/></item></Statuses></item></OptionDetails>"
            + "<GoodOptionDetails><item><LevelRange value=\"(1, 100)\"/><StatusCountRange value=\"(1, 1)\"/>"
            + "<Statuses><item><IncreaseType value=\"ADD\"/><Id value=\"GoodOpt\"/><ValueRange value=\"(50, 50)\"/><Probability value=\"1.0\"/></item></Statuses></item></GoodOptionDetails></item>"
            + "<item><EquipPart value=\"HEAD\"/><Grade value=\"RARE\"/><EquipCategory value=\"\"/><Id value=\"\"/>"
            + "<OptionDetails><item><LevelRange value=\"(1, 100)\"/><StatusCountRange value=\"(1, 1)\"/>"
            + "<Statuses><item><IncreaseType value=\"ADD\"/><Id value=\"NormalOpt\"/><ValueRange value=\"(12, 12)\"/><Probability value=\"1.0\"/></item></Statuses></item></OptionDetails>"
            + "<GoodOptionDetails><item><LevelRange value=\"(1, 100)\"/><StatusCountRange value=\"(1, 1)\"/>"
            + "<Statuses><item><IncreaseType value=\"ADD\"/><Id value=\"GoodOpt\"/><ValueRange value=\"(50, 50)\"/><Probability value=\"1.0\"/></item></Statuses></item></GoodOptionDetails></item>"
            + "</item></root>");
    Files.writeString(itemDir.resolve("IdentifyUnsealCostInfo.xml"),
        "<root><item><IdentifyCost><item><CostType value=\"IDENTIFY\"/><Grade value=\"RARE\"/>"
            + "<LevelRange value=\"(1, 100)\"/><Gold value=\"100\"/><Materials/></item></IdentifyCost></item></root>");
    Files.writeString(luaDir.resolve("PriceTable.lua"), "PriceTable = {}\n");
    Files.writeString(luaDir.resolve("GetPrice.lua"), "function GetSellPrice(l,g) return 100 end\n");
    Files.writeString(luaDir.resolve("GetDisassembleFee.lua"), "function GetDisassembleFee(l,g) return 10 end\n");
    Files.writeString(luaDir.resolve("GetDisassembleOutputId.lua"), "function GetDisassembleOutputId(l,g) return 'Mat' end\n");
    return res;
  }

  private static Packet buildReidentifyPacket(String catalystId, int tab, int slot) {
    byte[] payload =
        new PacketWriter()
            .bytes(RoleListBuilder.wstr(catalystId))
            .bytes(RoleListBuilder.wstr(""))
            .u32(tab)
            .u16(slot)
            .bytes(RoleListBuilder.wstr(""))
            .fieldTag("ChangeOptions")
            .u16(org.jfzr.protocol.Phase8EconomyCodec.MAP_TAG)
            .u32(0)
            .toByteArray();
    byte[] body = new byte[payload.length + 3];
    System.arraycopy(payload, 0, body, 0, payload.length);
    int total = FrameCodec.HEADER_LEN + body.length;
    int stream = FrameCodec.HASH_NETSTREAM;
    int crc = crcStep(crcStep(crcStep(crcStep(crcStep(crcStep(0, total), total >>> 8),
        stream), stream >>> 8), 0xDAFF), 0xDAFF >>> 8);
    for (int i = 0; i < body.length - 2; i++) {
      crc = crcStep(crc, body[i]);
    }
    body[body.length - 2] = (byte) ((crc >>> 8) & 0xFF);
    body[body.length - 1] = (byte) (crc & 0xFF);
    return new Packet(0xDAFF, body);
  }

  private static int crcStep(int crc, int b) {
    int c = crc ^ ((b & 0xFF) << 8);
    for (int i = 0; i < 8; i++) {
      c = (c & 0x8000) != 0 ? ((c << 1) ^ 0x8005) & 0xFFFF : (c << 1) & 0xFFFF;
    }
    return c;
  }

  private static List<Packet> dispatchAndDrain(
      GameContext ctx, Session session, EmbeddedChannel channel, Packet uplink) {
    req(EconomyPacketRouter.tryHandle(ctx, session, uplink), "EconomyPacketRouter handled 0xDAFF");
    var out = new ArrayList<Packet>();
    for (ByteBuf data = channel.readOutbound(); data != null; data = channel.readOutbound()) {
      try {
        int len = data.readUnsignedShortLE();
        data.readUnsignedShortLE();
        int op = data.readUnsignedShortLE();
        byte[] body = new byte[len - FrameCodec.HEADER_LEN];
        data.readBytes(body);
        out.add(new Packet(op, body));
      } finally {
        data.release();
      }
    }
    return out;
  }

  private static int findReidentifyResult(List<Packet> packets) {
    for (Packet p : packets) {
      if (p.opcode() == 0x3234) {
        return (int) new PacketReader(p.body()).u32();
      }
    }
    return -1;
  }

  private static void exec(Database db, String sql) throws Exception {
    try (var c = db.open(); var st = c.createStatement()) {
      st.execute(sql);
    }
  }

  private static long queryLong(Database db, String sql) throws Exception {
    try (var c = db.open(); var st = c.createStatement(); var rs = st.executeQuery(sql)) {
      return rs.next() ? rs.getLong(1) : -1L;
    }
  }

  private static String queryStats(Database db, long instanceId) throws Exception {
    var sb = new StringBuilder();
    try (var c = db.open();
        var ps = c.prepareStatement(
            "SELECT status_key,value FROM equipment_instance_status "
                + "WHERE instance_id=? AND kind='STATUS' AND source='p3:SDB-identify' ORDER BY status_key")) {
      ps.setLong(1, instanceId);
      try (var rs = ps.executeQuery()) {
        while (rs.next()) {
          sb.append(rs.getString(1)).append('=').append(rs.getDouble(2)).append(';');
        }
      }
    }
    return sb.toString();
  }

  @FunctionalInterface
  private interface ThrowingRun {
    void run() throws Exception;
  }

  private static void expectReject(ThrowingRun action, String label) {
    try {
      action.run();
    } catch (IllegalArgumentException expected) {
      return;
    } catch (Exception other) {
      throw new AssertionError(label + " threw unexpected " + other, other);
    }
    throw new AssertionError(label + " should have thrown IllegalArgumentException");
  }

  private static void restoreProperty(String key, String previous) {
    if (previous == null) {
      System.clearProperty(key);
    } else {
      System.setProperty(key, previous);
    }
  }

  private static void req(boolean ok, String msg) {
    if (!ok) {
      throw new AssertionError("FAILED: " + msg);
    }
  }
}
