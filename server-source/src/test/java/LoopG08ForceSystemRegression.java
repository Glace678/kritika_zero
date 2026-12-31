/* 【模块职责】验证 Loop G08 力量方块（ForceSystem）的解锁、双槽洗练、强化保底、激活聚合与协议边界校验。
 * 【上游入口与下游输出】独立命令行回归入口，使用临时 SQLite 与临时 XML 静态目录，不触碰生产库与现有资源。
 * 【线程模型与不变量】单线程隔离执行；严禁未洗练直接覆盖、越界参数放行或部分扣费不回滚。
 * 【安全修改指南（供人类与轻量 AI 阅读）】变更 ForceSystem 目录、强化曲线或协议编码后必须重新运行本回归。
 */

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.Statement;
import java.time.Clock;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;
import org.jfzr.feature.Phase9Endgame;
import org.jfzr.feature.Phase9ForceActivities;
import org.jfzr.feature.Phase9GameplayRouter;
import org.jfzr.protocol.ItemHash;
import org.jfzr.protocol.OpcodeHash;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.Phase9Wire;

public final class LoopG08ForceSystemRegression {
  private interface Action {
    void run() throws Exception;
  }

  private static int assertions;

  private static void check(boolean ok, String message) {
    if (!ok) {
      throw new AssertionError("FAIL: " + message);
    }
    assertions++;
  }

  private static void rejects(Action action, String message) throws Exception {
    try {
      action.run();
    } catch (IllegalArgumentException expected) {
      assertions++;
      return;
    }
    throw new AssertionError("FAIL (expected rejection): " + message);
  }

  public static void main(String[] args) throws Exception {
    Path tmp = Files.createTempDirectory("loop-g08-force-");
    try {
      writeForceXmlFixture(tmp);
      if (args.length == 2 && args[0].equals("--durable-enhance")) {
        testDurableEnhance(tmp, args[1]);
        System.out.println("DURABLE_FORCE " + args[1] + " PASS");
        return;
      }
      try (Database db = new Database(tmp.resolve("force.db").toString(),
          new SoloBalance(true, 0, 0, 0, 1, 150, 0))) {
        seedDatabase(db);
        var game = new Phase9Endgame(db, 1L, tmp.toString(), Clock.systemUTC());
        testUnlockPrerequisitesAndRollback(db, game);
        testRerollDualSlotStateMachine(db, game, tmp.toString());
        testResourceRootFallbackAndXmlWhitelist(db, tmp.toString(), tmp);
        testEnhancePityCurveAndRollback(db, game);
        testActivationSwitchAndAggregation(db, game, tmp.toString());
        testWireCodecAndBoundaryValidation(db, game);
        testActiveCubeBindingAndLockedSlotGuard(db, tmp.toString());
      }
      for (String mode : List.of("level-ignore", "level-rewrite", "pity-ignore", "pity-rewrite")) {
        testDurableEnhance(tmp, mode);
      }
      testEnhanceWhenP9TraitsMissing(tmp);
      testDisplacedDeactivateClearsPendingState(tmp);
      testSaveDeletesZeroAppliedZombieRows(tmp);
      System.out.println("PASS LoopG08ForceSystemRegression assertions=" + assertions);
    } finally {
      try (var stream = Files.walk(tmp)) {
        stream.sorted((a, b) -> b.compareTo(a)).forEach(p -> p.toFile().delete());
      }
    }
  }

  private static void seedDatabase(Database db) throws Exception {
    db.applySchema();
    Phase9Endgame.install(db);
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute("INSERT INTO account(id,login,password_hash) VALUES (1,'g08_user','')");
      // 初始角色等级 4 级（低于 Force01 的 5 级门槛），金币 500（低于 Force01 的 1000 解锁金币）。
      st.execute("INSERT INTO game_character(id,account_id,slot_index,name,class_id,level,gold)"
          + " VALUES (1,1,0,'ForceHero',1,4,500)");
    }
  }

  private static void writeForceXmlFixture(Path root) throws Exception {
    Path dbDir = Files.createDirectories(root.resolve("Common/Database"));
    StringBuilder forceXml = new StringBuilder("<allm><ForceInfo>");
    StringBuilder optionXml = new StringBuilder("<allm><ForceOptionInfo>");
    for (int i = 1; i <= 7; i++) {
      String id = "Force0" + i;
      String next = i < 7 ? "Force0" + (i + 1) : "";
      int gold = i * 1000;
      // Force02 额外配置 UnlockItemId/UnlockItemCount 以验证同事务解锁材料扣减与回滚。
      String matTags = (i == 2)
          ? "<UnlockItemId value=\"Force_Core\"/><UnlockItemCount value=\"2\"/>"
          : "";
      forceXml.append("<item>")
          .append("<Id value=\"").append(id).append("\"/>")
          .append("<NextForceId value=\"").append(next).append("\"/>")
          .append("<UnlockGold value=\"").append(gold).append("\"/>")
          .append(matTags)
          .append("<ForceStatuses>")
          .append("<item><key value=\"AttackPower\"/><value><MaxValue value=\"100\"/></value></item>")
          .append("<item><key value=\"CritRate\"/><value><MaxValue value=\"500\"/>"
              + "<NumberPointType value=\"POINT2\"/></value></item>")
          .append("</ForceStatuses></item>");
      for (String tier : List.of("_LOW", "_MIDDLE", "_HIGH")) {
        int delta = tier.equals("_LOW") ? 10 : (tier.equals("_MIDDLE") ? 20 : 30);
        // _HIGH 附加洗练消耗，覆盖洗练扣费与余额不足回滚。
        String changeCost = tier.equals("_HIGH")
            ? "<ChangeGold value=\"300\"/><ChangeItemId value=\"Force_Powder\"/>"
                + "<ChangeItemCount value=\"1\"/>"
            : "";
        optionXml.append("<item>")
            .append("<Id value=\"").append(id).append(tier).append("\"/>")
            .append("<MaxSelectStatusCount value=\"2\"/>")
            .append(changeCost)
            .append("<StatusInfos>")
            .append("<item><StatusId value=\"AttackPower\"/><Probability value=\"0.5\"/>"
                + "<DetailStatusInfos><item><Range value=\"(0,100)\"/><FluctuationProbabilities>"
                + "<item><Value value=\"(").append(delta).append(",").append(delta)
            .append(")\"/><Probability value=\"1.0\"/></item>"
                + "</FluctuationProbabilities></item></DetailStatusInfos></item>")
            .append("<item><StatusId value=\"CritRate\"/><Probability value=\"0.5\"/>"
                + "<DetailStatusInfos><item><Range value=\"(0,100)\"/><FluctuationProbabilities>"
                + "<item><Value value=\"(").append(delta * 5).append(",").append(delta * 5)
            .append(")\"/><Probability value=\"1.0\"/></item>"
                + "</FluctuationProbabilities></item></DetailStatusInfos></item>")
            .append("</StatusInfos></item>");
      }
    }
    forceXml.append("</ForceInfo></allm>");
    optionXml.append("</ForceOptionInfo></allm>");

    StringBuilder cubeXml = new StringBuilder("<allm><PowerOfChaosInfo><MaxCubeCount value=\"5\"/>"
        + "<RandomCubeStatus>");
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

  private static void testUnlockPrerequisitesAndRollback(Database db, Phase9Endgame game)
      throws Exception {
    int f1 = (int) OpcodeHash.hash("Force01");
    int f2 = (int) OpcodeHash.hash("Force02");

    // 等级不足（4 < 5）拒绝解锁。
    rejects(() -> Phase9ForceActivities.unlock(game, f1), "等级不足应拒绝解锁 Force01");
    execSql(db, "UPDATE game_character SET level=60 WHERE id=1");

    // 金币不足（500 < 1000）拒绝解锁并回滚。
    rejects(() -> Phase9ForceActivities.unlock(game, f1), "金币不足应拒绝解锁 Force01");
    check(scalar(db, "SELECT count(*) FROM p9_force WHERE owner=1") == 0, "失败回滚无残留记录");
    check(scalar(db, "SELECT gold FROM game_character WHERE id=1") == 500, "失败回滚金币不变");

    // 跳级解锁 Force02（Force01 未解锁）拒绝。
    execSql(db, "UPDATE game_character SET gold=50000 WHERE id=1");
    rejects(() -> Phase9ForceActivities.unlock(game, f2), "前置方块未解锁应拒绝 Force02");

    // 正常解锁 Force01 并校验重复解锁幂等（使用 ItemHash 别名不重复扣费）。
    Phase9ForceActivities.unlock(game, f1);
    check(scalar(db, "SELECT gold FROM game_character WHERE id=1") == 49000, "解锁 Force01 扣 1000 金币");
    Phase9ForceActivities.unlock(game, ItemHash.of("Force01"));
    check(scalar(db, "SELECT gold FROM game_character WHERE id=1") == 49000, "重复解锁幂等不重复扣费");

    // Force02 需要 2000 金币 + 2 个 Force_Core；材料不足时整笔回滚（金币和表都不变）。
    rejects(() -> Phase9ForceActivities.unlock(game, f2), "解锁材料不足应拒绝 Force02");
    check(scalar(db, "SELECT gold FROM game_character WHERE id=1") == 49000, "材料不足金币全额回滚");
    check(scalar(db, "SELECT count(*) FROM p9_force WHERE owner=1") == 1, "材料不足未写入 Force02");

    // 补足材料后解锁 Force02 成功，同事务扣减金币与材料。
    execSql(db, "INSERT INTO p9_goods(owner,item,n) VALUES (1,'Force_Core',3)");
    Phase9ForceActivities.unlock(game, f2);
    check(scalar(db, "SELECT gold FROM game_character WHERE id=1") == 47000, "Force02 扣 2000 金币");
    check(game.count("Force_Core") == 1, "Force02 扣 2 个 Force_Core 剩 1");
  }

  private static void testRerollDualSlotStateMachine(
      Database db, Phase9Endgame game, String root) throws Exception {
    int f1 = (int) OpcodeHash.hash("Force01");
    int optLow = (int) OpcodeHash.hash("Force01_LOW");
    int optHigh = (int) OpcodeHash.hash("Force01_HIGH");

    // 未激活方块时禁止洗练、保存、放弃。
    rejects(() -> Phase9ForceActivities.change(game, f1, optLow), "未激活禁止洗练");
    rejects(() -> Phase9ForceActivities.save(game, f1), "未激活禁止保存");
    rejects(() -> Phase9ForceActivities.discard(game, f1), "未激活禁止放弃");

    Phase9ForceActivities.activate(game, f1, 0);
    // 已激活但未洗练（opt==0）时禁止直接 save 或 discard。
    rejects(() -> Phase9ForceActivities.save(game, f1), "未洗练禁止直接覆盖当前词条");
    rejects(() -> Phase9ForceActivities.discard(game, f1), "无暂存词条禁止放弃");
    // 跨方块选项拒绝。
    rejects(() -> Phase9ForceActivities.change(game, f1, (int) OpcodeHash.hash("Force02_LOW")),
        "跨方块洗练选项应拒绝");

    // 洗练 _HIGH 材料不足时整笔回滚，金币与暂存槽均不变。
    long goldBefore = scalar(db, "SELECT gold FROM game_character WHERE id=1");
    rejects(() -> Phase9ForceActivities.change(game, f1, optHigh), "洗练材料不足应回滚");
    check(scalar(db, "SELECT gold FROM game_character WHERE id=1") == goldBefore, "洗练回滚金币不变");
    check(scalar(db, "SELECT opt FROM p9_force WHERE owner=1 AND k=" + f1) == 0, "洗练回滚暂存槽为 0");

    // 洗练 _LOW：写入暂存槽 opt 与 pending，不动 saved 与 applied，聚合属性不泄露未确认词条。
    Phase9ForceActivities.change(game, f1, optLow);
    check(scalar(db, "SELECT opt FROM p9_force WHERE owner=1 AND k=" + f1) == optLow, "暂存槽写入 LOW");
    check(scalar(db, "SELECT saved FROM p9_force WHERE owner=1 AND k=" + f1) == 0, "当前槽仍为 0");
    check(Phase9ForceActivities.aggregateActiveStats(db, 1L, root).isEmpty(), "未确认暂存词条不计入聚合属性");

    // 放弃暂存词条：清空 opt=0 并清理未应用暂存行，再次 discard/save 被拒绝。
    Phase9ForceActivities.discard(game, f1);
    check(scalar(db, "SELECT opt FROM p9_force WHERE owner=1 AND k=" + f1) == 0, "放弃后暂存槽清零");
    check(scalar(db, "SELECT count(*) FROM p9_force_stats WHERE owner=1 AND k=" + f1) == 0,
        "放弃后未应用行清理");
    rejects(() -> Phase9ForceActivities.save(game, f1), "放弃后无暂存词条禁止 save");
    rejects(() -> Phase9ForceActivities.discard(game, f1), "放弃后不可重复 discard");

    // 再次洗练 _LOW 并确认保留：saved=optLow、opt 清零、applied 生效。
    Phase9ForceActivities.change(game, f1, optLow);
    Phase9ForceActivities.save(game, f1);
    check(scalar(db, "SELECT saved FROM p9_force WHERE owner=1 AND k=" + f1) == optLow, "确认后 saved=LOW");
    check(scalar(db, "SELECT opt FROM p9_force WHERE owner=1 AND k=" + f1) == 0, "确认后暂存槽清零");
    rejects(() -> Phase9ForceActivities.save(game, f1), "确认清空暂存槽后禁止重复 save");

    // 补足洗练材料后洗练 _HIGH，再放弃：原有已确认词条（AttackPower=10, CritRate=0.50）必须完整保留。
    execSql(db, "INSERT INTO p9_goods(owner,item,n) VALUES (1,'Force_Powder',2)");
    Phase9ForceActivities.change(game, f1, optHigh);
    check(game.count("Force_Powder") == 1, "洗练 _HIGH 消耗 1 个 Force_Powder");
    check(scalar(db, "SELECT gold FROM game_character WHERE id=1") == goldBefore - 300,
        "洗练 _HIGH 消耗 300 金币");
    Phase9ForceActivities.discard(game, f1);
    Map<String, Double> afterDiscard = Phase9ForceActivities.aggregateActiveStats(db, 1L, root);
    check(Math.abs(afterDiscard.getOrDefault("AttackPower", 0.0) - 10.0) < 1e-6, "放弃后保留原 AttackPower=10");
    check(Math.abs(afterDiscard.getOrDefault("CritRate", 0.0) - 0.50) < 1e-6, "放弃后保留原 CritRate=0.50");
  }

  private static void testResourceRootFallbackAndXmlWhitelist(
      Database db, String root, Path tmp) throws Exception {
    int f1 = (int) OpcodeHash.hash("Force01");
    Path emptyRoot = Files.createDirectories(tmp.resolve("empty-res"));
    String prevRoot = System.getProperty("jfzr.resourceRoot");
    try {
      System.setProperty("jfzr.resourceRoot", root);
      Map<String, Double> snapStats = Phase9ForceActivities.querySnapshot(db, 1L).aggregatedStats();
      Map<String, Double> twoArgAgg = Phase9ForceActivities.aggregateActiveStats(db, 1L);
      Map<String, Double> threeArgAgg = Phase9ForceActivities.aggregateActiveStats(db, 1L, root);
      check(Math.abs(snapStats.getOrDefault("CritRate", 0.0) - 0.50) < 1e-6, "两参 querySnapshot 回退 jfzr.resourceRoot 缩放 CritRate=0.50");
      check(Math.abs(twoArgAgg.getOrDefault("CritRate", 0.0) - 0.50) < 1e-6, "两参 aggregateActiveStats 缩放 CritRate=0.50");
      check(Math.abs(threeArgAgg.getOrDefault("CritRate", 0.0) - 0.50) < 1e-6, "三参 aggregateActiveStats 缩放 CritRate=0.50");

      execSql(db, "INSERT INTO p9_force_stats(owner,k,name,applied,pending) VALUES (1," + f1 + ",'RogueStat',9999,9999)");
      execSql(db, "UPDATE p9_force_stats SET applied=999 WHERE owner=1 AND k=" + f1 + " AND name='AttackPower'");
      Map<String, Double> filtered = Phase9ForceActivities.querySnapshot(db, 1L).aggregatedStats();
      check(!filtered.containsKey("RogueStat"), "XML 模式过滤未登记脏词条 RogueStat");
      check(Math.abs(filtered.getOrDefault("AttackPower", 0.0) - 100.0) < 1e-6, "XML 模式超上限 AttackPower 裁剪至 cap=100");

      execSql(db, "INSERT INTO p9_force(owner,k,opt,saved,cube) VALUES (1,1001,2001,2001,4)");
      execSql(db, "INSERT INTO p9_force_stats(owner,k,name,applied,pending) VALUES (1,1001,'SynthStat',25,25)");
      check(!Phase9ForceActivities.querySnapshot(db, 1L).aggregatedStats().containsKey("SynthStat"), "XML 模式忽略未登记合成词条");
      System.setProperty("jfzr.resourceRoot", emptyRoot.toString());
      check(Math.abs(Phase9ForceActivities.querySnapshot(db, 1L).aggregatedStats().getOrDefault("SynthStat", 0.0) - 25.0) < 1e-6, "无 XML 最小夹具模式保留合成词条汇总");
      System.clearProperty("jfzr.resourceRoot");
      check(Math.abs(Phase9ForceActivities.querySnapshot(db, 1L).aggregatedStats().getOrDefault("SynthStat", 0.0) - 25.0) < 1e-6, "清除 resourceRoot 时保留合成词条汇总");
    } finally {
      execSql(db, "DELETE FROM p9_force_stats WHERE owner=1 AND (name='RogueStat' OR k=1001)");
      execSql(db, "DELETE FROM p9_force WHERE owner=1 AND k=1001");
      execSql(db, "UPDATE p9_force_stats SET applied=10 WHERE owner=1 AND k=" + f1 + " AND name='AttackPower'");
      if (prevRoot == null) {
        System.clearProperty("jfzr.resourceRoot");
      } else {
        System.setProperty("jfzr.resourceRoot", prevRoot);
      }
    }
  }

  private static void testEnhancePityCurveAndRollback(Database db, Phase9Endgame game)
      throws Exception {
    // 越界强化类型拒绝。
    rejects(() -> Phase9ForceActivities.enhance(game, -1), "负强化类型应拒绝");
    rejects(() -> Phase9ForceActivities.enhance(game, 4), "越界强化类型 4 应拒绝");

    // 材料不足时强化拒绝并回滚金币。
    long gold0 = scalar(db, "SELECT gold FROM game_character WHERE id=1");
    rejects(() -> Phase9ForceActivities.enhance(game, 0), "缺少 P9_Essence 应拒绝强化");
    check(scalar(db, "SELECT gold FROM game_character WHERE id=1") == gold0, "材料不足金币回滚");

    // 补充足够 P9_Essence，低阶 0->5 必成（即使 roll=9999 也必升）。
    execSql(db, "INSERT INTO p9_goods(owner,item,n) VALUES (1,'P9_Essence',50)");
    for (int expected = 1; expected <= 5; expected++) {
      int actual = Phase9ForceActivities.enhance(game, 0, () -> 9999);
      check(actual == expected, "低阶 0->5 必成至 " + expected);
    }
    check(Phase9ForceActivities.queryPityLevels(db, 1L).isEmpty(), "低阶必成后保底为 0");

    // 中阶 lvl=5（成功率 6000 bps，保底阈值 3）：连续 2 次 roll=9000 失败累计保底 1、2，第 3 次触发保底必升至 6。
    check(Phase9ForceActivities.enhance(game, 0, () -> 9000) == 5, "中阶第 1 次失败等级不变");
    check(Integer.valueOf(1).equals(Phase9ForceActivities.queryPityLevels(db, 1L).get(0)), "保底累计=1");
    check(Phase9ForceActivities.enhance(game, 0, () -> 9000) == 5, "中阶第 2 次失败等级不变");
    check(Integer.valueOf(2).equals(Phase9ForceActivities.queryPityLevels(db, 1L).get(0)), "保底累计=2");
    check(Phase9ForceActivities.enhance(game, 0, () -> 9999) == 6, "第 3 次触发保底必升至 6");
    check(Phase9ForceActivities.queryPityLevels(db, 1L).isEmpty(), "保底升级后保底清零");

    // 金币不足时回滚（材料与等级均不变）。
    long essenceBefore = game.count("P9_Essence");
    long savedGold = scalar(db, "SELECT gold FROM game_character WHERE id=1");
    execSql(db, "UPDATE game_character SET gold=50 WHERE id=1");
    rejects(() -> Phase9ForceActivities.enhance(game, 0, () -> 0), "金币不足应拒绝强化");
    check(game.count("P9_Essence") == essenceBefore, "金币不足材料回滚");
    check(scalar(db, "SELECT lvl FROM p9_tolerance WHERE owner=1 AND k=0") == 6, "金币不足等级不变");
    execSql(db, "UPDATE game_character SET gold=" + savedGold + " WHERE id=1");

    // 满级上限（15 级）保护。
    execSql(db, "UPDATE p9_tolerance SET lvl=15 WHERE owner=1 AND k=0");
    rejects(() -> Phase9ForceActivities.enhance(game, 0, () -> 0), "满级 15 级禁止继续强化");
    check(game.count("P9_Essence") == essenceBefore, "满级拒绝不扣材料");
  }

  private static void testDurableEnhance(Path tmp, String mode) throws Exception {
    try (Database db = new Database(tmp.resolve("force-receipt-" + mode + ".db").toString(),
        new SoloBalance(true, 0, 0, 0, 1, 150, 0))) {
      seedDatabase(db);
      execSql(db, "UPDATE game_character SET level=60, gold=50000 WHERE id=1");
      execSql(db, "INSERT INTO p9_goods(owner,item,n) VALUES (1,'P9_Essence',50)");
      var game = new Phase9Endgame(db, 1L, tmp.toString(), Clock.systemUTC());
      int force = (int) OpcodeHash.hash("Force01");
      Phase9ForceActivities.unlock(game, force);
      Phase9ForceActivities.activate(game, force, 0);
      boolean pity = mode.startsWith("pity");
      int level = pity ? 5 : 1;
      execSql(db, "INSERT OR REPLACE INTO p9_tolerance VALUES(1,0," + level + ")");
      String event = pity ? "INSERT ON p9_traits" : "UPDATE OF lvl ON p9_tolerance";
      String incorrect = pity ? "UPDATE p9_traits SET v=7 WHERE owner=1;"
          : "UPDATE p9_tolerance SET lvl=9 WHERE owner=1 AND k=0;";
      String body = mode.endsWith("ignore") ? "BEFORE " + event + " BEGIN SELECT RAISE(IGNORE); END"
          : "AFTER " + event + " BEGIN " + incorrect + " END";
      execSql(db, "CREATE TRIGGER lost_receipt " + body);
      long gold = scalar(db, "SELECT gold FROM game_character WHERE id=1");
      long material = game.count("P9_Essence");
      int roll = pity ? 9000 : 0;
      try {
        Phase9ForceActivities.enhance(game, 0, () -> roll);
        throw new AssertionError("Accepted non-durable resistance write: " + mode);
      } catch (java.sql.SQLException expected) {
        check(expected.getMessage().contains("did not persist"), "receipt root cause: " + mode);
      }
      check(scalar(db, "SELECT gold FROM game_character WHERE id=1") == gold, "gold rollback");
      check(game.count("P9_Essence") == material, "essence rollback");
      check(scalar(db, "SELECT lvl FROM p9_tolerance WHERE owner=1 AND k=0") == level, "level rollback");
      check(Phase9ForceActivities.queryPityLevels(db, 1L).isEmpty(), "pity rollback");
      execSql(db, "DROP TRIGGER lost_receipt");
      check(Phase9ForceActivities.enhance(game, 0, () -> roll) == (pity ? level : level + 1),
          "legitimate retry after storage recovers");
      check(scalar(db, "SELECT gold FROM game_character WHERE id=1") ==
          gold - Phase9ForceActivities.enhanceGoldCost(level), "one gold payment");
      check(game.count("P9_Essence") == material - Phase9ForceActivities.enhanceEssenceCost(level),
          "one essence payment");
      check(Phase9ForceActivities.queryPityLevels(db, 1L).getOrDefault(0, 0) == (pity ? 1 : 0),
          "retry pity matches the returned outcome");
    }
  }

  private static void testEnhanceWhenP9TraitsMissing(Path tmp) throws Exception {
    try (Database db = new Database(tmp.resolve("force-missing-traits.db").toString(),
        new SoloBalance(true, 0, 0, 0, 1, 150, 0))) {
      seedDatabase(db);
      execSql(db, "DROP TABLE p9_traits");
      execSql(db, "UPDATE game_character SET level=60, gold=50000 WHERE id=1");
      execSql(db, "INSERT INTO p9_goods(owner,item,n) VALUES (1,'P9_Essence',50)");
      var game = new Phase9Endgame(db, 1L, tmp.toString(), Clock.systemUTC());
      int f1 = (int) OpcodeHash.hash("Force01");
      Phase9ForceActivities.unlock(game, f1);
      Phase9ForceActivities.activate(game, f1, 0);

      String hasTraits = "SELECT count(*) FROM sqlite_master WHERE type='table' AND name='p9_traits'";
      check(scalar(db, hasTraits) == 0, "初始构造缺失 p9_traits 表");

      // 低阶 0->5 必成升级：pity==0 跳过 writePity，不崩溃且不建冗余表。
      for (int expected = 1; expected <= 5; expected++) {
        check(Phase9ForceActivities.enhance(game, 0, () -> 9999) == expected,
            "缺表低阶必成升至 " + expected);
      }
      check(scalar(db, hasTraits) == 0, "pity==0 升级跳过写入，不触发建表");
      check(Phase9ForceActivities.queryPityLevels(db, 1L).isEmpty(), "缺表查询保底为空");

      // 中阶失败累计保底：自动惰性建表并持久化 pity=1/2，第 3 次触发保底升级并清零。
      check(Phase9ForceActivities.enhance(game, 0, () -> 9000) == 5, "缺表中阶第 1 次失败等级不变");
      check(scalar(db, hasTraits) == 1, "首次写保底自动惰性建表 p9_traits");
      check(Integer.valueOf(1).equals(Phase9ForceActivities.queryPityLevels(db, 1L).get(0)),
          "惰性建表后持久化 pity=1");
      check(Phase9ForceActivities.enhance(game, 0, () -> 9000) == 5, "中阶第 2 次失败等级不变");
      check(Integer.valueOf(2).equals(Phase9ForceActivities.queryPityLevels(db, 1L).get(0)),
          "保底累计=2");
      check(Phase9ForceActivities.enhance(game, 0, () -> 9999) == 6, "第 3 次触发保底升级至 6");
      check(Phase9ForceActivities.queryPityLevels(db, 1L).isEmpty(), "保底触发后清零");
    }
  }

  private static void testActivationSwitchAndAggregation(
      Database db, Phase9Endgame game, String root) throws Exception {
    int f1 = (int) OpcodeHash.hash("Force01");
    int f2 = (int) OpcodeHash.hash("Force02");
    int f3 = (int) OpcodeHash.hash("Force03");

    // 未解锁方块与越界槽位拒绝激活。
    rejects(() -> Phase9ForceActivities.activate(game, f3, 1), "未解锁 Force03 禁止激活");
    rejects(() -> Phase9ForceActivities.activate(game, f2, -1), "负槽位禁止激活");
    rejects(() -> Phase9ForceActivities.activate(game, f2, 5), "越界槽位 5 禁止激活");

    // 激活 Force02 到槽位 1 并洗练确认 _MIDDLE（AttackPower=20, CritRate=100*0.01=1.00）。
    Phase9ForceActivities.activate(game, f2, 1);
    Phase9ForceActivities.change(game, f2, (int) OpcodeHash.hash("Force02_MIDDLE"));
    Phase9ForceActivities.save(game, f2);

    // 双激活聚合：Force01(10, 0.50) + Force02(20, 1.00) + 耐受 0（Resist_Fire=15）。
    Map<String, Double> both = Phase9ForceActivities.aggregateActiveStats(db, 1L, root);
    check(Math.abs(both.getOrDefault("AttackPower", 0.0) - 30.0) < 1e-6, "双激活 AttackPower=30");
    check(Math.abs(both.getOrDefault("CritRate", 0.0) - 1.50) < 1e-6, "双激活 CritRate=1.50");
    check(Math.abs(both.getOrDefault("Resist_Fire", 0.0) - 15.0) < 1e-6, "强化等级标准键 Resist_Fire=15");
    check(!both.containsKey("tolerance.0"), "标准聚合不输出非标准 tolerance.0 键");
    Map<String, Double> legacyBoth = Phase9ForceActivities.aggregateActiveStatsLegacy(db, 1L, root);
    check(Math.abs(legacyBoth.getOrDefault("tolerance.0", 0.0) - 15.0) < 1e-6, "旧键兼容方法保留 tolerance.0=15");

    // 将 Force02 切换到槽位 0（顶替 Force01）：Force01 变为 cube=-1，聚合结果仅含 Force02。
    Phase9ForceActivities.activate(game, f2, 0);
    check(scalar(db, "SELECT cube FROM p9_force WHERE owner=1 AND k=" + f1) == -1, "Force01 已被切换停用");
    check(scalar(db, "SELECT cube FROM p9_force WHERE owner=1 AND k=" + f2) == 0, "Force02 绑定槽位 0");
    Map<String, Double> onlyF2 = Phase9ForceActivities.aggregateActiveStats(db, 1L, root);
    check(Math.abs(onlyF2.getOrDefault("AttackPower", 0.0) - 20.0) < 1e-6, "切换后仅统计已激活 Force02 AttackPower=20");
    check(Math.abs(onlyF2.getOrDefault("CritRate", 0.0) - 1.00) < 1e-6, "切换后仅统计已激活 Force02 CritRate=1.00");
  }

  private static void testWireCodecAndBoundaryValidation(Database db, Phase9Endgame game)
      throws Exception {
    int f2 = (int) OpcodeHash.hash("Force02");

    // 正常 0xD652 ActiveCube：通过 Phase9BinaryVerifier 独立二进制校验。
    Packet activeOk = dispatchWire(game, 0xD652, 0, 0, 1);
    check(activeOk != null && activeOk.opcode() == 0x1306, "0xD652 正常回包 opcode=0x1306");
    check(Phase9BinaryVerifier.verify(0xD652, activeOk.body()), "0xD652 二进制格式完整有效");

    // 0xD652 越界槽位（5）与 locked=1/lockedSlot=-1 均 fail-closed 拒绝，且响应选中槽位归零不回显非法值。
    Packet badCube = dispatchWire(game, 0xD652, 5, 0, 0);
    check(badCube != null && readIntLe(badCube.body(), 0) == 1, "0xD652 越界槽位返回 status=1");
    check(readIntLe(badCube.body(), badCube.bodyLength() - 4) == 0, "0xD652 失败回包不回显越界槽位");

    Packet badLock = dispatchWire(game, 0xD652, 0, -1, 1);
    check(badLock != null && readIntLe(badLock.body(), 0) == 1, "0xD652 locked=1 且 slot=-1 拒绝");

    // 0x1192 ChangeForce：正常包通过二进制校验，非法/零 ID 返回 status=1 且 forceId 归零。
    Packet changeOk = dispatchWire(game, 0x1192, f2, (int) OpcodeHash.hash("Force02_LOW"));
    check(changeOk != null && changeOk.opcode() == 0xE3FD, "0x1192 正常回包 opcode=0xE3FD");
    check(Phase9BinaryVerifier.verify(0x1192, changeOk.body()), "0x1192 二进制格式完整有效");

    Packet changeBad = dispatchWire(game, 0x1192, 0, (int) OpcodeHash.hash("Force02_LOW"));
    check(changeBad != null && readIntLe(changeBad.body(), 0) == 1, "0x1192 非法零 ID 返回 status=1");
    check(readIntLe(changeBad.body(), 4) == 0, "0x1192 失败回包 forceId 归零");

    // 0xE6AA SaveForce：单向无回包，第 1 次确认生效，第 2 次无暂存词条静默拒绝且不改数据。
    check(dispatchWire(game, 0xE6AA, f2) == null, "0xE6AA 单向确认无回包");
    check(scalar(db, "SELECT opt FROM p9_force WHERE owner=1 AND k=" + f2) == 0, "0xE6AA 清空暂存槽");
    check(dispatchWire(game, 0xE6AA, f2) == null, "0xE6AA 重复提交静默拒绝");

    // 0x389B 越界类型返回 status=1；0x1259 未知 ID 返回 status=1。
    Packet enhanceBad = dispatchWire(game, 0x389B, 99);
    check(enhanceBad != null && readIntLe(enhanceBad.body(), 0) == 1, "0x389B 越界类型返回 status=1");
    Packet unlockBad = dispatchWire(game, 0x1259, 0x12345678);
    check(unlockBad != null && readIntLe(unlockBad.body(), 0) == 1, "0x1259 未知 ID 返回 status=1");

    // 协议底层负载边界：多余字节、截断字节、非法布尔标志均 fail-closed 拒绝。
    byte[] validActive = encodeWire(0xD652, 0, 0, 1);
    rejects(() -> Phase9Wire.parse(0xD652, Arrays.copyOf(validActive, validActive.length + 1)),
        "0xD652 多余字节应 fail-closed");
    rejects(() -> Phase9Wire.parse(0xD652, Arrays.copyOf(validActive, validActive.length - 1)),
        "0xD652 截断负载应 fail-closed");
    byte[] badBool = Arrays.copyOf(validActive, validActive.length);
    badBool[badBool.length - 1] = 2;
    rejects(() -> Phase9Wire.parse(0xD652, badBool), "0xD652 非法布尔值 2 应 fail-closed");
  }

  private static void testActiveCubeBindingAndLockedSlotGuard(Database db, String root)
      throws Exception {
    execSql(db, "INSERT INTO game_character(id,account_id,slot_index,name,class_id,level,gold)"
        + " VALUES (2,1,1,'CubeGuardHero',1,60,50000)");
    var peer = new Phase9Endgame(db, 2L, root, Clock.systemUTC());
    int f1 = (int) OpcodeHash.hash("Force01");
    int f2 = (int) OpcodeHash.hash("Force02");

    // 仅解锁 Force01 后激活槽位 0 成功并自动绑定 Force01。
    Phase9ForceActivities.unlock(peer, f1);
    Packet slot0Ok = dispatchWire(peer, 0xD652, 0, 0, 0);
    check(slot0Ok != null && readIntLe(slot0Ok.body(), 0) == 0, "仅解锁 Force01 激活槽位 0 成功");
    check(Phase9BinaryVerifier.verify(0xD652, slot0Ok.body()), "槽位 0 激活回包格式有效");
    check(scalar(db, "SELECT cube FROM p9_force WHERE owner=2 AND k=" + f1) == 0, "Force01 绑定槽位 0");

    // 无闲置力量方块时激活槽位 1 必须失败回滚，p9_cubes 与 p9_cube_roll 无槽位 1 残留。
    Packet noIdle = dispatchWire(peer, 0xD652, 1, 0, 0);
    check(noIdle != null && readIntLe(noIdle.body(), 0) == 1, "无闲置方块激活槽位 1 返回 status=1");
    check(scalar(db, "SELECT count(*) FROM p9_cubes WHERE owner=2 AND slot=1") == 0, "槽位 1 无 p9_cubes 残留");
    check(scalar(db, "SELECT count(*) FROM p9_cube_roll WHERE owner=2 AND slot=1") == 0, "槽位 1 无 p9_cube_roll 残留");

    // locked=1 且 lockedSlot=3（未激活）必须返回 status=1 且回滚，不改写槽位 0 的 locked。
    Packet badLockedSlot = dispatchWire(peer, 0xD652, 0, 3, 1);
    check(badLockedSlot != null && readIntLe(badLockedSlot.body(), 0) == 1, "未激活 lockedSlot=3 返回 status=1");
    check(scalar(db, "SELECT locked FROM p9_cubes WHERE owner=2 AND slot=0") == -1, "失败回滚保持 locked=-1");

    // 解锁 Force02 后激活槽位 1（锁定已激活槽位 0）成功，聚合属性同时包含两个魔方槽。
    execSql(db, "INSERT INTO p9_goods(owner,item,n) VALUES (2,'Force_Core',2)");
    Phase9ForceActivities.unlock(peer, f2);
    Packet slot1Ok = dispatchWire(peer, 0xD652, 1, 0, 1);
    check(slot1Ok != null && readIntLe(slot1Ok.body(), 0) == 0, "解锁 Force02 后激活槽位 1 成功");
    check(Phase9BinaryVerifier.verify(0xD652, slot1Ok.body()), "槽位 1 激活回包格式有效");
    check(scalar(db, "SELECT cube FROM p9_force WHERE owner=2 AND k=" + f2) == 1, "Force02 绑定槽位 1");
    Map<String, Double> stats = Phase9ForceActivities.aggregateActiveStats(db, 2L, root);
    check(Math.abs(stats.getOrDefault("CubeAttack_1", 0.0) - 10.0) < 1e-6, "标准聚合包含原生键 CubeAttack_1");
    check(Math.abs(stats.getOrDefault("CubeAttack_2", 0.0) - 10.0) < 1e-6, "标准聚合包含原生键 CubeAttack_2");
    check(!stats.containsKey("cube.CubeAttack_1"), "标准聚合不带 cube. 前缀");
    Map<String, Double> legacyStats = Phase9ForceActivities.aggregateActiveStatsLegacy(db, 2L, root);
    check(Math.abs(legacyStats.getOrDefault("cube.CubeAttack_1", 0.0) - 10.0) < 1e-6, "旧键兼容方法保留 cube.CubeAttack_1");
    check(Math.abs(legacyStats.getOrDefault("cube.CubeAttack_2", 0.0) - 10.0) < 1e-6, "旧键兼容方法保留 cube.CubeAttack_2");
  }

  private static void testDisplacedDeactivateClearsPendingState(Path tmp) throws Exception {
    int f1 = (int) OpcodeHash.hash("Force01");
    int f2 = (int) OpcodeHash.hash("Force02");
    int f1Low = (int) OpcodeHash.hash("Force01_LOW");
    int f1Mid = (int) OpcodeHash.hash("Force01_MIDDLE");
    int f2Low = (int) OpcodeHash.hash("Force02_LOW");

    try (Database db = new Database(tmp.resolve("force-displace.db").toString(),
        new SoloBalance(true, 0, 0, 0, 1, 150, 0))) {
      seedDatabase(db);
      execSql(db, "UPDATE game_character SET level=60,gold=50000 WHERE id=1");
      execSql(db, "INSERT INTO p9_goods(owner,item,n) VALUES (1,'Force_Core',2)");
      var game = new Phase9Endgame(db, 1L, tmp.toString(), Clock.systemUTC());
      Phase9ForceActivities.unlock(game, f1);
      Phase9ForceActivities.unlock(game, f2);

      // 场景 A1：Force01 首次洗练未确认 -> Force02 顶替槽位 0 -> 清理 opt=0 与 applied=0 暂存行。
      Phase9ForceActivities.activate(game, f1, 0);
      Phase9ForceActivities.change(game, f1, f1Low);
      check(scalar(db, "SELECT opt FROM p9_force WHERE owner=1 AND k=" + f1) == f1Low,
          "顶替前 Force01 存在暂存 opt");
      check(scalar(db, "SELECT count(*) FROM p9_force_stats WHERE owner=1 AND k=" + f1
          + " AND applied=0") > 0, "顶替前 Force01 存在 applied=0 候选行");

      Phase9ForceActivities.activate(game, f2, 0);
      check(scalar(db, "SELECT cube FROM p9_force WHERE owner=1 AND k=" + f1) == -1,
          "被顶替 Force01 cube=-1");
      check(scalar(db, "SELECT opt FROM p9_force WHERE owner=1 AND k=" + f1) == 0,
          "被顶替 Force01 opt=0");
      check(scalar(db, "SELECT count(*) FROM p9_force_stats WHERE owner=1 AND k=" + f1
          + " AND applied=0") == 0, "被顶替 Force01 无 applied=0 暂存行");

      Phase9ForceActivities.activate(game, f1, 1);
      rejects(() -> Phase9ForceActivities.save(game, f1), "被顶替清理后重新激活直接 save 必须被拒绝");

      // 场景 A2：Force01 已有已确认词条 + 新洗练未确认 -> 被 Force02 顶替 -> pending 复位为 applied。
      Phase9ForceActivities.change(game, f1, f1Low);
      Phase9ForceActivities.save(game, f1);
      Phase9ForceActivities.change(game, f1, f1Mid);
      check(scalar(db, "SELECT count(*) FROM p9_force_stats WHERE owner=1 AND k=" + f1
          + " AND pending<>applied") > 0, "二次洗练后存在 pending<>applied");

      Phase9ForceActivities.activate(game, f2, 1);
      check(scalar(db, "SELECT cube FROM p9_force WHERE owner=1 AND k=" + f1) == -1,
          "二次顶替 Force01 cube=-1");
      check(scalar(db, "SELECT opt FROM p9_force WHERE owner=1 AND k=" + f1) == 0,
          "二次顶替 Force01 opt=0");
      check(scalar(db, "SELECT count(*) FROM p9_force_stats WHERE owner=1 AND k=" + f1
          + " AND pending<>applied") == 0, "二次顶替后 pending 复位为 applied");
      Phase9ForceActivities.activate(game, f1, 2);
      rejects(() -> Phase9ForceActivities.save(game, f1), "二次顶替后重激活直接 save 必须被拒绝");

      // 场景 A3：同方块重复激活当前槽位不得破坏在途洗练态。
      Phase9ForceActivities.change(game, f2, f2Low);
      Phase9ForceActivities.activate(game, f2, 1);
      check(scalar(db, "SELECT opt FROM p9_force WHERE owner=1 AND k=" + f2) == f2Low,
          "同方块重复激活保留暂存 opt");
      Phase9ForceActivities.save(game, f2);
      check(scalar(db, "SELECT saved FROM p9_force WHERE owner=1 AND k=" + f2) == f2Low,
          "同方块重复激活后可正常 save");
    }
  }

  private static void testSaveDeletesZeroAppliedZombieRows(Path tmp) throws Exception {
    Path negRoot = Files.createDirectories(tmp.resolve("neg-fixture"));
    writeForceXmlFixture(negRoot);
    Path optionPath = negRoot.resolve("Common/Database/ForceOptionInfo.xml");
    String optionXml = Files.readString(optionPath);
    String target = "<Id value=\"Force01_MIDDLE\"/><MaxSelectStatusCount value=\"2\"/><StatusInfos>"
        + "<item><StatusId value=\"AttackPower\"/><Probability value=\"0.5\"/>"
        + "<DetailStatusInfos><item><Range value=\"(0,100)\"/><FluctuationProbabilities>"
        + "<item><Value value=\"(20,20)\"/><Probability value=\"1.0\"/></item>"
        + "</FluctuationProbabilities></item></DetailStatusInfos></item>";
    String replacement = "<Id value=\"Force01_MIDDLE\"/><MaxSelectStatusCount value=\"2\"/><StatusInfos>"
        + "<item><StatusId value=\"AttackPower\"/><Probability value=\"0.5\"/>"
        + "<DetailStatusInfos><item><Range value=\"(0,100)\"/><FluctuationProbabilities>"
        + "<item><Value value=\"(-50,-50)\"/><Probability value=\"1.0\"/></item>"
        + "</FluctuationProbabilities></item></DetailStatusInfos></item>";
    check(optionXml.contains(target), "Force01_MIDDLE fixture segment matched");
    Files.writeString(optionPath, optionXml.replace(target, replacement));

    int f1 = (int) OpcodeHash.hash("Force01");
    int f1Low = (int) OpcodeHash.hash("Force01_LOW");
    int f1Mid = (int) OpcodeHash.hash("Force01_MIDDLE");
    try (Database db = new Database(tmp.resolve("force-zero.db").toString(),
        new SoloBalance(true, 0, 0, 0, 1, 150, 0))) {
      seedDatabase(db);
      execSql(db, "UPDATE game_character SET level=60,gold=50000 WHERE id=1");
      var game = new Phase9Endgame(db, 1L, negRoot.toString(), Clock.systemUTC());
      Phase9ForceActivities.unlock(game, f1);
      Phase9ForceActivities.activate(game, f1, 0);

      // 先确认 AttackPower=10、CritRate=50。
      Phase9ForceActivities.change(game, f1, f1Low);
      Phase9ForceActivities.save(game, f1);
      check(scalar(db, "SELECT applied FROM p9_force_stats WHERE owner=1 AND k=" + f1
          + " AND name='AttackPower'") == 10, "初始确认 AttackPower=10");

      // 负向波动 -50 将 AttackPower 裁剪归零，save 后必须删除 applied<=0 僵尸行。
      Phase9ForceActivities.change(game, f1, f1Mid);
      Phase9ForceActivities.save(game, f1);
      check(scalar(db, "SELECT count(*) FROM p9_force_stats WHERE owner=1 AND k=" + f1
          + " AND applied<=0") == 0, "save 后无 applied<=0 僵尸行");
      check(scalar(db, "SELECT count(*) FROM p9_force_stats WHERE owner=1 AND k=" + f1
          + " AND name='AttackPower'") == 0, "归零词条 AttackPower 行已删除");
      check(scalar(db, "SELECT applied FROM p9_force_stats WHERE owner=1 AND k=" + f1
          + " AND name='CritRate'") == 150, "正值词条 CritRate 保留为 150");

      Map<String, Double> stats = Phase9ForceActivities.aggregateActiveStats(
          db, 1L, negRoot.toString());
      check(!stats.containsKey("AttackPower"), "aggregateActiveStats 不返回零值键 AttackPower");
      check(Math.abs(stats.getOrDefault("CritRate", 0.0) - 1.50) < 1e-6,
          "aggregateActiveStats 正确保留正值 CritRate=1.50");
    }
  }

  private static byte[] encodeWire(int op, Object... fields) {
    var shape = Phase9Wire.shapes().stream()
        .filter(s -> s.opcode() == op)
        .findFirst()
        .orElseThrow();
    return Phase9Wire.encode(new Phase9Wire.Request(shape, List.of(fields)));
  }

  private static Packet dispatchWire(Phase9Endgame game, int op, Object... fields)
      throws Exception {
    byte[] body = encodeWire(op, fields);
    Packet packet = Phase9EndgameAndWaterRegression.request(op, body);
    return Phase9GameplayRouter.dispatch(game, packet, null, 1, 100L);
  }

  private static int readIntLe(byte[] body, int offset) {
    return ByteBuffer.wrap(body, offset, 4).order(ByteOrder.LITTLE_ENDIAN).getInt();
  }

  private static void execSql(Database db, String sql) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.executeUpdate(sql);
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
