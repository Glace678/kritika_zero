/* 【模块职责】验证 Phase9 图鉴/力量方块/魂石实时面板回推（0x221A）、0xE990/0xE6AA/0x389B 修复及 p3_status_revision 触发器。
 * 【上游入口与下游输出】独立命令行回归入口，使用临时 SQLite 与临时 XML 目录，经 Phase9GameplayRouter.handle 实测 0x221A 回推。
 * 【线程模型与不变量】单线程隔离执行；不修改 PlayerStatusCalculator，验证失败路径严禁误推面板。
 * 【安全修改指南（供人类与轻量 AI 阅读）】调整 Phase9 路由、触发器或 Force 标准属性键后必须重新运行本回归。
 */

import io.netty.buffer.ByteBuf;
import io.netty.channel.embedded.EmbeddedChannel;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.Statement;
import java.time.Clock;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import org.jfzr.balance.SoloBalance;
import org.jfzr.config.ServerConfig;
import org.jfzr.data.Database;
import org.jfzr.data.dao.EquipmentSnapshot;
import org.jfzr.feature.Phase9Endgame;
import org.jfzr.feature.Phase9ForceActivities;
import org.jfzr.feature.Phase9GameplayRouter;
import org.jfzr.game.GameContext;
import org.jfzr.protocol.OpcodeHash;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.Phase9Wire;
import org.jfzr.protocol.StatusBundleCodec;
import org.jfzr.protocol.WaveSpawner;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

public final class Phase9StatusSyncAndForceKeyRegression {
  private static int assertions;

  private static void check(boolean ok, String message) {
    if (!ok) {
      throw new AssertionError("FAIL: " + message);
    }
    assertions++;
  }

  public static void main(String[] args) throws Exception {
    Path tmp = Files.createTempDirectory("p9-status-sync-");
    try {
      testOnlineCollectionForceSoulStatusSync(tmp);
      testInstallIdempotentWithoutRevisionTable(tmp);
      System.out.println("PASS Phase9StatusSyncAndForceKeyRegression assertions=" + assertions);
    } finally {
      try (var stream = Files.walk(tmp)) {
        stream.sorted((a, b) -> b.compareTo(a)).forEach(p -> p.toFile().delete());
      }
    }
  }

  private static void testOnlineCollectionForceSoulStatusSync(Path root) throws Exception {
    writeFixtures(root);
    SoloBalance solo = new SoloBalance(true, 0, 0, 0, 1, 150, 0);
    ServerConfig cfg =
        new ServerConfig(
            "127.0.0.1",
            39138,
            39136,
            39135,
            root.resolve("sync.db").toString(),
            root.toString(),
            ServerConfig.FrameMode.FRAMED,
            4096,
            "TestWorld",
            "OK",
            "127.0.0.1",
            "INFO",
            false,
            0,
            false,
            false,
            "",
            false,
            6,
            8,
            30,
            15,
            false,
            "",
            solo);
    try (Database db = new Database(cfg.databasePath(), solo)) {
      seedOnlineDatabase(db);
      var ctor =
          GameContext.class.getDeclaredConstructor(
              ServerConfig.class, Database.class, WaveSpawner.View.class);
      ctor.setAccessible(true);
      try (GameContext ctx =
          ctor.newInstance(cfg, db, WaveSpawner.prepareResourceRoot(root.toString()))) {
        Session session = onlineSession(ctx);
        // 预热首次基线面板（AttackPower = 100.0）
        org.jfzr.protocol.ActorEquipmentStatusSync.publish(ctx, session);
        List<Packet> baseline = drainFrames(session);
        check(countStatusBundles(baseline) == 1, "基线面板发布 0x221A");
        check(
            Math.abs(statusValue(baseline, "AttackPower") - 100.0) < 1e-6,
            "基线 AttackPower=100.0");

        verifyTownGateBlocksCollectionOutsideVillage(db, ctx, session);
        verifyCollectionValidationAndSync(db, ctx, session);
        verifyForceFullChainAndSaveGuard(db, ctx, session, root.toString());
        verifySoulEquipEnhanceSync(db, ctx, session);
        verifyCardReplyReadOnlyAndDeckSummaryTrigger(db, ctx, session);
      }
    }
  }

  private static void verifyTownGateBlocksCollectionOutsideVillage(
      Database db, GameContext ctx, Session session) throws Exception {
    session.villageEntry(false);
    session.actorStatusPublishedRevision(null);
    try {
      List<Packet> blockedOut = sendOnline(ctx, session, 0xE990, "Pet1", "Pup", "", "Pup", 1, 0);
      check(blockedOut.isEmpty(), "villageEntry=false 时 0xE990 被城镇门禁拦截且无回包");
      check(countStatusBundles(blockedOut) == 0, "villageEntry=false 时 0xE990 不推 0x221A");
      check(session.actorStatusPublishedRevision() == null, "villageEntry=false 时未调用 publish");
      check(
          scalar(db, "SELECT count(*) FROM p4_account_collection WHERE account_id=1") == 0,
          "villageEntry=false 时 0xE990 不得写入图鉴记录");
    } finally {
      session.villageEntry(true);
    }
  }

  private static void verifyCollectionValidationAndSync(
      Database db, GameContext ctx, Session session) throws Exception {
    // 1. 仅持有穿戴中物品（equipped=1）时 0xE990 拒绝，不推 0x221A。
    execSql(
        db,
        "INSERT INTO character_inventory(id,character_id,item_id,stack_count,equipped,tab,"
            + "slot_index,expire_time) VALUES (101,1,'Pup',1,1,1,0,'')");
    List<Packet> equippedOut = sendOnline(ctx, session, 0xE990, "Pet1", "Pup", "", "Pup", 1, 0);
    check(firstStatus(equippedOut, 0x39E2) == 1, "0xE990 穿戴中物品返回 status=1");
    check(countStatusBundles(equippedOut) == 0, "0xE990 穿戴中物品被拒不推 0x221A");

    // 2. 仅持有已过期物品（expire_time='1999-12-31'）时 0xE990 拒绝，不推 0x221A。
    execSql(
        db,
        "UPDATE character_inventory SET equipped=0, expire_time='1999-12-31' WHERE id=101");
    List<Packet> expiredOut = sendOnline(ctx, session, 0xE990, "Pet1", "Pup", "", "Pup", 1, 0);
    check(firstStatus(expiredOut, 0x39E2) == 1, "0xE990 已过期物品返回 status=1");
    check(countStatusBundles(expiredOut) == 0, "0xE990 已过期物品被拒不推 0x221A");

    // 3. 未穿戴且未过期物品首次登记成功 -> 0x39E2 status=0 + 触发 0x221A + AttackPower 增加 4.5。
    execSql(
        db,
        "UPDATE character_inventory SET equipped=0, expire_time='2099-12-31' WHERE id=101");
    long revBefore = revision(db, 1L);
    List<Packet> okOut = sendOnline(ctx, session, 0xE990, "Pet1", "Pup", "", "Pup", 1, 0);
    check(firstStatus(okOut, 0x39E2) == 0, "0xE990 首次登记返回 status=0");
    check(revision(db, 1L) > revBefore, "0xE990 首次登记递增 p3_status_revision");
    check(countStatusBundles(okOut) == 1, "0xE990 首次登记实时回推 0x221A");
    check(
        Math.abs(statusValue(okOut, "AttackPower") - 104.5) < 1e-6,
        "0xE990 首次登记面板 AttackPower=104.5");

    // 4. 重复登记返回 status=1 且不误推 0x221A（即便清空已发布版本也不得触发 publish）。
    session.actorStatusPublishedRevision(null);
    List<Packet> dupOut = sendOnline(ctx, session, 0xE990, "Pet1", "Pup", "", "Pup", 1, 0);
    check(firstStatus(dupOut, 0x39E2) == 1, "0xE990 重复登记返回 status=1");
    check(countStatusBundles(dupOut) == 0, "0xE990 重复登记不误推 0x221A");
    check(session.actorStatusPublishedRevision() == null, "0xE990 重复登记未调用 publish");
  }

  private static void verifyForceFullChainAndSaveGuard(
      Database db, GameContext ctx, Session session, String root) throws Exception {
    int f1 = (int) OpcodeHash.hash("Force01");
    int optLow = (int) OpcodeHash.hash("Force01_LOW");

    // 0x1259 UnlockForce
    long rev = revision(db, 1L);
    session.actorStatusPublishedRevision(null);
    List<Packet> unlockOut = sendOnline(ctx, session, 0x1259, f1);
    check(firstStatus(unlockOut, 0xA342) == 0, "0x1259 解锁成功返回 status=0");
    check(revision(db, 1L) > rev, "0x1259 触发 p9_force -> p3_status_revision 递增");
    check(countStatusBundles(unlockOut) == 1, "0x1259 触发 ActorEquipmentStatusSync.publish");

    // 0xD652 ActiveCube（复用 Phase9ForceActivities.ensureCubeBoundInTxn）
    rev = revision(db, 1L);
    session.actorStatusPublishedRevision(null);
    List<Packet> cubeOut = sendOnline(ctx, session, 0xD652, 0, 0, 0);
    check(firstStatus(cubeOut, 0x1306) == 0, "0xD652 激活魔方返回 status=0");
    check(revision(db, 1L) > rev, "0xD652 触发 p9_cubes/p9_cube_roll -> p3_status_revision 递增");
    check(countStatusBundles(cubeOut) == 1, "0xD652 触发 ActorEquipmentStatusSync.publish");

    // 0x1192 ChangeForce
    rev = revision(db, 1L);
    session.actorStatusPublishedRevision(null);
    List<Packet> changeOut = sendOnline(ctx, session, 0x1192, f1, optLow);
    check(firstStatus(changeOut, 0xE3FD) == 0, "0x1192 洗练返回 status=0");
    check(revision(db, 1L) > rev, "0x1192 触发 p9_force_stats -> p3_status_revision 递增");
    check(countStatusBundles(changeOut) == 1, "0x1192 触发 ActorEquipmentStatusSync.publish");

    // 0xE6AA SaveForce 成功（无业务回包，但必须触发 0x221A）
    rev = revision(db, 1L);
    session.actorStatusPublishedRevision(null);
    List<Packet> saveOkOut = sendOnline(ctx, session, 0xE6AA, f1);
    check(
        countStatusBundles(saveOkOut) == 1
            && saveOkOut.getFirst().opcode() == StatusBundleCodec.OPCODE,
        "0xE6AA 成功无业务回包但触发 ActorEquipmentStatusSync.publish");
    check(revision(db, 1L) > rev, "0xE6AA 成功递增 p3_status_revision");

    // 0xE6AA 失败（无 pending 词条 / 非法 forceHash）：严禁触发 0x221A
    session.actorStatusPublishedRevision(null);
    List<Packet> saveNoPendingOut = sendOnline(ctx, session, 0xE6AA, f1);
    check(saveNoPendingOut.isEmpty(), "0xE6AA 无 pending 失败严禁回推 0x221A");
    check(session.actorStatusPublishedRevision() == null, "0xE6AA 无 pending 失败未调用 publish");
    List<Packet> saveBadHashOut = sendOnline(ctx, session, 0xE6AA, 0x12345678);
    check(saveBadHashOut.isEmpty(), "0xE6AA 非法 forceHash 失败严禁回推 0x221A");
    check(session.actorStatusPublishedRevision() == null, "0xE6AA 非法 forceHash 失败未调用 publish");

    // 0x389B EnhanceTolerance 低阶 0->1 必成升级：status=0 + 递增 revision + 回推 0x221A
    rev = revision(db, 1L);
    session.actorStatusPublishedRevision(null);
    List<Packet> enhOkOut = sendOnline(ctx, session, 0x389B, 0);
    check(firstStatus(enhOkOut, 0xAE3A) == 0, "0x389B 升级成功返回 status=0");
    check(revision(db, 1L) > rev, "0x389B 升级触发 p9_tolerance -> p3_status_revision 递增");
    check(countStatusBundles(enhOkOut) == 1, "0x389B 升级成功触发 ActorEquipmentStatusSync.publish");

    // 验证标准属性键对齐（DefaultStatusData 原生键名）
    Map<String, Double> stdStats = Phase9ForceActivities.aggregateActiveStats(db, 1L, root);
    check(stdStats.containsKey("AttackPower"), "标准聚合包含 AttackPower");
    check(Math.abs(stdStats.getOrDefault("Resist_Fire", 0.0) - 1.0) < 1e-6, "标准聚合含 Resist_Fire=1");
    check(!stdStats.containsKey("tolerance.0"), "标准聚合不含 tolerance.0");
    check(stdStats.containsKey("CubeAttack_1") && !stdStats.containsKey("cube.CubeAttack_1"),
        "标准聚合去除 cube. 前缀");

    // 0x389B 高阶 lvl=10 未命中仅涨保底：返回 status=2（区别于非法请求 status=1）且不推 0x221A
    execSql(db, "UPDATE p9_tolerance SET lvl=10 WHERE owner=1 AND k=0");
    boolean sawMiss = false;
    for (int attempt = 0; attempt < 25; attempt++) {
      execSql(db, "UPDATE p9_tolerance SET lvl=10 WHERE owner=1 AND k=0");
      execSql(db, "DELETE FROM p9_traits WHERE owner=1 AND k='force_pity:0'");
      session.actorStatusPublishedRevision(null);
      List<Packet> out = sendOnline(ctx, session, 0x389B, 0);
      int status = firstStatus(out, 0xAE3A);
      if (status == 2) {
        check(countStatusBundles(out) == 0, "0x389B 未命中仅涨保底不推 0x221A");
        check(session.actorStatusPublishedRevision() == null, "0x389B 未命中未调用 publish");
        sawMiss = true;
        break;
      }
      check(status == 0 && countStatusBundles(out) == 1, "0x389B 命中升级返回 status=0 并推 0x221A");
    }
    check(sawMiss, "0x389B 高阶覆盖未命中 status=2 分支");

    // 0x389B 非法类型：status=1 且不推 0x221A
    session.actorStatusPublishedRevision(null);
    List<Packet> enhBadOut = sendOnline(ctx, session, 0x389B, 99);
    check(firstStatus(enhBadOut, 0xAE3A) == 1, "0x389B 越界类型返回 status=1");
    check(countStatusBundles(enhBadOut) == 0, "0x389B 越界类型不推 0x221A");
  }

  private static void verifySoulEquipEnhanceSync(
      Database db, GameContext ctx, Session session) throws Exception {
    execSql(db, "INSERT INTO p9_souls(oid,owner,kind,identified,equipped,lvl) VALUES (501,1,'Soul_A',1,0,0)");
    // 0x4C4B EquipSoul
    long rev = revision(db, 1L);
    session.actorStatusPublishedRevision(null);
    List<Packet> equipOut = sendOnline(ctx, session, 0x4C4B, 501L);
    check(firstStatus(equipOut, 0x1AD1) == 0, "0x4C4B 装备魂石成功");
    check(revision(db, 1L) > rev, "0x4C4B 递增 p3_status_revision");
    check(countStatusBundles(equipOut) == 1, "0x4C4B 触发 ActorEquipmentStatusSync.publish");

    // 0x0BA8 EnhanceSoul
    rev = revision(db, 1L);
    session.actorStatusPublishedRevision(null);
    List<Packet> enhSoulOut = sendOnline(ctx, session, 0x0BA8, 501L);
    check(firstStatus(enhSoulOut, 0xE932) == 0, "0x0BA8 强化魂石成功");
    check(revision(db, 1L) > rev, "0x0BA8 递增 p3_status_revision");
    check(countStatusBundles(enhSoulOut) == 1, "0x0BA8 触发 ActorEquipmentStatusSync.publish");

    // 0x9D6A UnequipSoul
    rev = revision(db, 1L);
    session.actorStatusPublishedRevision(null);
    List<Packet> unequipOut = sendOnline(ctx, session, 0x9D6A, 501L);
    check(firstStatus(unequipOut, 0x1460) == 0, "0x9D6A 卸下魂石成功");
    check(revision(db, 1L) > rev, "0x9D6A 递增 p3_status_revision");
    check(countStatusBundles(unequipOut) == 1, "0x9D6A 触发 ActorEquipmentStatusSync.publish");
  }

  private static void verifyCardReplyReadOnlyAndDeckSummaryTrigger(
      Database db, GameContext ctx, Session session) throws Exception {
    // 触发器覆盖 p9_card_deck_summary
    long rev = revision(db, 1L);
    execSql(
        db,
        "INSERT INTO p9_card_deck_summary(account_id,stat_key,stat_value,is_static_stat)"
            + " VALUES (1,'AttackPower',12.0,1)");
    check(revision(db, 1L) > rev, "p9_card_deck_summary INSERT 递增 p3_status_revision");

    // 0x9510 cardReply 读取 p9_traits points 走只读路径且编码完整
    execSql(db, "INSERT INTO account_login_card(account_id,card_id,count,level) VALUES (1,'Card_A',3,0)");
    List<Packet> cardOut = sendOnline(ctx, session, 0x9510, "Card_A", 1);
    int cardReplyOp =
        Phase9Wire.shapes().stream()
            .filter(s -> s.opcode() == 0x9510)
            .findFirst()
            .orElseThrow()
            .response();
    check(firstStatus(cardOut, cardReplyOp) == 0, "0x9510 只读 cardReply 正常返回 status=0");
  }

  private static void testInstallIdempotentWithoutRevisionTable(Path tmp) throws Exception {
    SoloBalance solo = new SoloBalance(true, 0, 0, 0, 1, 150, 0);
    try (Database db = new Database(tmp.resolve("lightweight.db").toString(), solo)) {
      db.applySchema();
      execSql(db, "DROP TABLE IF EXISTS p3_status_revision");
      Phase9Endgame.install(db);
      Phase9Endgame.install(db);
      check(
          scalar(
                  db,
                  "SELECT count(*) FROM sqlite_master WHERE type='trigger' AND name LIKE 'p9_rev_%'")
              == 0,
          "无 p3_status_revision 表时跳过安装触发器且不报错");
      // 写入 p9_force 不因缺表触发器崩溃
      execSql(db, "INSERT INTO account(id,login,password_hash) VALUES (1,'lite','')");
      execSql(db, "INSERT INTO game_character(id,account_id,slot_index,name,class_id,level,gold)"
          + " VALUES (1,1,0,'Lite',1,60,5000)");
      execSql(db, "INSERT INTO p9_force(owner,k) VALUES (1, 123)");
      check(scalar(db, "SELECT count(*) FROM p9_force WHERE owner=1") == 1, "轻量库正常写入 p9_force");

      // 后续补建 p3_status_revision 并再次 install，触发器幂等补齐生效
      execSql(
          db,
          "CREATE TABLE p3_status_revision(character_id INTEGER PRIMARY KEY,revision INTEGER NOT NULL)");
      Phase9Endgame.install(db);
      check(
          scalar(
                  db,
                  "SELECT count(*) FROM sqlite_master WHERE type='trigger' AND name LIKE 'p9_rev_%'")
              == 21,
          "补建 p3_status_revision 后再次 install 补齐 7 张表 x 3 触发器");
    }
  }

  private static void writeFixtures(Path root) throws Exception {
    Path formula = Files.createDirectories(root.resolve("Common/Script/Formula"));
    Files.writeString(
        formula.resolve("PlayerStatus.lua"),
        "PlayerStatus[\"WARRIOR\"][\"MaxHp\"].Basis = 100;\n"
            + "PlayerStatus[\"WARRIOR\"][\"MaxHp\"].Increment = 10;\n"
            + "PlayerStatus[\"WARRIOR\"][\"AttackPower\"].Basis = 100;\n"
            + "PlayerStatus[\"WARRIOR\"][\"AttackPower\"].Increment = 0;\n");
    Files.writeString(
        formula.resolve("UpdateStatus.lua"),
        "local hasFloatStatusList = { \"AttackPower\" }\n"
            + "function CommonStatusInit(actor)\n"
            + "actor:SetFloat(\"AttackPower\", 100);\n"
            + "end\n"
            + "function CalculatePlayerStatus(actor)\n"
            + "actor:SetFloat(\"AttackPower\", 100);\n"
            + "end\n");
    Path dbDir = Files.createDirectories(root.resolve("Common/Database"));
    Files.writeString(
        dbDir.resolve("PetCollectionInfo_CN.xml"),
        "<allm><Collections><item><Id value=\"Pet1\"/><TargetItemIds><item value=\"Pup\"/>"
            + "</TargetItemIds><RewardStatus><item><key value=\"AttackPower\"/>"
            + "<value value=\"4.5\"/></item></RewardStatus></item></Collections></allm>");
    StringBuilder forceXml = new StringBuilder("<allm><ForceInfo>");
    StringBuilder optionXml = new StringBuilder("<allm><ForceOptionInfo>");
    for (int i = 1; i <= 7; i++) {
      String id = "Force0" + i;
      String next = i < 7 ? "Force0" + (i + 1) : "";
      forceXml.append("<item><Id value=\"").append(id).append("\"/><NextForceId value=\"")
          .append(next).append("\"/><UnlockGold value=\"100\"/><ForceStatuses>")
          .append("<item><key value=\"AttackPower\"/><value><MaxValue value=\"100\"/></value></item>")
          .append("</ForceStatuses></item>");
      for (String tier : List.of("_LOW", "_MIDDLE", "_HIGH")) {
        optionXml.append("<item><Id value=\"").append(id).append(tier)
            .append("\"/><MaxSelectStatusCount value=\"1\"/><StatusInfos>")
            .append("<item><StatusId value=\"AttackPower\"/><Probability value=\"1.0\"/>"
                + "<DetailStatusInfos><item><Range value=\"(0,100)\"/><FluctuationProbabilities>"
                + "<item><Value value=\"(10,10)\"/><Probability value=\"1.0\"/></item>"
                + "</FluctuationProbabilities></item></DetailStatusInfos></item>")
            .append("</StatusInfos></item>");
      }
    }
    forceXml.append("</ForceInfo></allm>");
    optionXml.append("</ForceOptionInfo></allm>");
    StringBuilder cubeXml =
        new StringBuilder("<allm><PowerOfChaosInfo><MaxCubeCount value=\"5\"/><RandomCubeStatus>");
    for (int slot = 1; slot <= 5; slot++) {
      cubeXml.append("<item><key value=\"").append(slot).append("\"/><value>")
          .append("<item><Id value=\"CubeAttack_").append(slot).append("\"/><Range>"
              + "<item><key value=\"MIDDLE\"/><value value=\"(10,10)\"/></item>"
              + "</Range></item></value></item>");
    }
    cubeXml.append("</RandomCubeStatus></PowerOfChaosInfo></allm>");
    Files.writeString(dbDir.resolve("ForceInfo.xml"), forceXml.toString());
    Files.writeString(dbDir.resolve("ForceOptionInfo.xml"), optionXml.toString());
    Files.writeString(dbDir.resolve("PowerOfChaosInfo.xml"), cubeXml.toString());
  }

  private static void seedOnlineDatabase(Database db) throws Exception {
    db.applySchema();
    for (String sql :
        List.of(
            "CREATE TABLE IF NOT EXISTS p3_status_revision(character_id INTEGER PRIMARY KEY,"
                + "revision INTEGER NOT NULL)",
            "CREATE TABLE IF NOT EXISTS p4_account_collection(account_id INTEGER NOT NULL,"
                + "category TEXT NOT NULL,collection_id TEXT NOT NULL,"
                + "PRIMARY KEY(account_id,category,collection_id))",
            "CREATE TABLE IF NOT EXISTS character_quest_title(oid INTEGER PRIMARY KEY,"
                + "character_id INTEGER,title_id TEXT,expire_time TEXT)",
            "CREATE TABLE IF NOT EXISTS quest_title_definition(title_id TEXT PRIMARY KEY,"
                + "definition_xml TEXT)",
            "CREATE TABLE IF NOT EXISTS p4_selected_title(character_id INTEGER NOT NULL,"
                + "slot INTEGER NOT NULL,oid INTEGER NOT NULL,PRIMARY KEY(character_id,slot))",
            "CREATE TRIGGER IF NOT EXISTS p4_rev_collection_INSERT AFTER INSERT ON"
                + " p4_account_collection BEGIN INSERT INTO p3_status_revision SELECT ch.id,1"
                + " FROM game_character ch WHERE ch.account_id=new.account_id"
                + " ON CONFLICT(character_id) DO UPDATE SET revision=revision+1; END",
            "CREATE TABLE IF NOT EXISTS ClassInfo(row_id INTEGER PRIMARY KEY,ClassType INTEGER,"
                + "Id TEXT,BaseStatusId TEXT)",
            "CREATE TABLE IF NOT EXISTS DefaultStatusData(row_id INTEGER PRIMARY KEY,Key TEXT,"
                + "StatusType TEXT,Range TEXT)",
            "CREATE TABLE IF NOT EXISTS character_inventory(id INTEGER PRIMARY KEY,"
                + "character_id INTEGER,item_id TEXT,stack_count INTEGER,equipped INTEGER DEFAULT 0,"
                + "tab INTEGER DEFAULT 0,slot_index INTEGER DEFAULT 0,expire_time TEXT DEFAULT '',"
                + "item_row_id INTEGER DEFAULT 0,item_serial INTEGER DEFAULT 0,"
                + "item_serial_hi INTEGER DEFAULT 0,grade INTEGER DEFAULT 0,"
                + "durability INTEGER DEFAULT 0,enhance_level INTEGER DEFAULT 0)",
            "CREATE TABLE IF NOT EXISTS character_equipment(character_id INTEGER,slot TEXT,"
                + "equip_id INTEGER,instance_id INTEGER)",
            "CREATE TABLE IF NOT EXISTS character_quest_permanent_stat(character_id INTEGER,"
                + "status_key TEXT,value INTEGER)",
            "CREATE TABLE IF NOT EXISTS account_vip(account_id INTEGER,membership_expire TEXT,"
                + "vip_point INTEGER)",
            "CREATE TABLE IF NOT EXISTS vip_effect_status(status_key TEXT,status_value REAL,"
                + "vip_step TEXT,step_level INTEGER)",
            "CREATE TABLE IF NOT EXISTS vip_level_rule(level INTEGER,min_point INTEGER,tier TEXT,"
                + "sub INTEGER)",
            "CREATE TABLE IF NOT EXISTS account_login_card(account_id INTEGER,card_id TEXT,"
                + "count INTEGER,level INTEGER DEFAULT 0,PRIMARY KEY(account_id,card_id))",
            "CREATE TABLE IF NOT EXISTS RandomCardInfo(Id TEXT,Grade TEXT)",
            "CREATE TABLE IF NOT EXISTS stage_combat_power_setting(key TEXT PRIMARY KEY, value REAL)",
            "INSERT OR REPLACE INTO stage_combat_power_setting VALUES"
                + "('percent',100.0),('primary_step',20.0),('primary_linear',0.0005),"
                + "('primary_step_bonus',0.03),('attack_factor',1.0),('critical_BaseProbability',1.0),"
                + "('critical_DeltaPerValueDiff',1.0),('critical_Min',0.0),('critical_Max',6.0)",
            "CREATE TABLE IF NOT EXISTS stage_combat_power_critical_requirement(level INT PRIMARY KEY, required_rating REAL)",
            "INSERT OR REPLACE INTO stage_combat_power_critical_requirement VALUES(60, 1800.0)",
            "INSERT INTO ClassInfo VALUES(1,1,'WARRIOR','')",
            "INSERT INTO DefaultStatusData VALUES(1,'AttackPower','Float',''),"
                + "(2,'MaxHp','Int64',''),(3,'Resist_Fire','Float','')",
            "INSERT INTO RandomCardInfo VALUES('Card_A','LOW')",
            "INSERT INTO account(id,login,password_hash) VALUES (1,'p9_sync_user','x')",
            "INSERT INTO game_character(id,account_id,slot_index,name,class_id,level,exp,gold)"
                + " VALUES (1,1,0,'SyncHero',1,60,0,500000)")) {
      execSql(db, sql);
    }
    Phase9Endgame.install(db);
    execSql(db, "INSERT INTO p9_goods(owner,item,n) VALUES (1,'P9_Essence',200)");
  }

  private static Session onlineSession(GameContext ctx) {
    Session session = new Session("sync-1", new EmbeddedChannel(), Stage.GAME);
    session.account("p9_sync_user");
    session.characterId(1);
    session.playerSerial(1001);
    session.equipmentSnapshot(new EquipmentSnapshot(1L, List.of(), "equip-0", Map.of()));
    session.villageEntry(true);
    ctx.sessions().add(session);
    ctx.sessions().claimAccountOwnership(session);
    return session;
  }

  private static List<Packet> sendOnline(
      GameContext ctx, Session session, int opcode, Object... fields) {
    var shape =
        Phase9Wire.shapes().stream().filter(s -> s.opcode() == opcode).findFirst().orElseThrow();
    byte[] payload = Phase9Wire.encode(new Phase9Wire.Request(shape, List.of(fields)));
    Packet packet = Phase9EndgameAndWaterRegression.request(opcode, payload);
    boolean handled = Phase9GameplayRouter.handle(ctx, session, packet);
    check(handled, "Phase9GameplayRouter.handle 受理 0x" + Integer.toHexString(opcode));
    return drainFrames(session);
  }

  private static List<Packet> drainFrames(Session session) {
    var channel = (EmbeddedChannel) session.channel();
    channel.runPendingTasks();
    List<Packet> packets = new ArrayList<>();
    for (Object out = channel.readOutbound(); out != null; out = channel.readOutbound()) {
      ByteBuf buf = (ByteBuf) out;
      try {
        byte[] frame = new byte[buf.readableBytes()];
        buf.readBytes(frame);
        int opcode = (frame[4] & 255) | ((frame[5] & 255) << 8);
        packets.add(new Packet(opcode, Arrays.copyOfRange(frame, 6, frame.length)));
      } finally {
        buf.release();
      }
    }
    return packets;
  }

  private static int countStatusBundles(List<Packet> packets) {
    return (int) packets.stream().filter(p -> p.opcode() == StatusBundleCodec.OPCODE).count();
  }

  private static double statusValue(List<Packet> packets, String key) {
    Packet bundlePacket =
        packets.stream()
            .filter(p -> p.opcode() == StatusBundleCodec.OPCODE)
            .findFirst()
            .orElseThrow();
    var bundle = StatusBundleCodec.parse(bundlePacket.body());
    return bundle.values().getOrDefault(StatusBundleCodec.statusKey(key), Double.NaN);
  }

  private static int firstStatus(List<Packet> packets, int replyOpcode) {
    Packet reply =
        packets.stream().filter(p -> p.opcode() == replyOpcode).findFirst().orElseThrow();
    return ByteBuffer.wrap(reply.body(), 0, 4).order(ByteOrder.LITTLE_ENDIAN).getInt();
  }

  private static long revision(Database db, long characterId) throws Exception {
    return scalar(
        db,
        "SELECT coalesce((SELECT revision FROM p3_status_revision WHERE character_id="
            + characterId
            + "),0)");
  }

  private static void execSql(Database db, String sql) throws Exception {
    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      st.execute(sql);
    }
  }

  private static long scalar(Database db, String sql) throws Exception {
    try (Connection conn = db.open();
        Statement st = conn.createStatement();
        var rs = st.executeQuery(sql)) {
      check(rs.next(), "scalar row exists: " + sql);
      return rs.getLong(1);
    }
  }
}
