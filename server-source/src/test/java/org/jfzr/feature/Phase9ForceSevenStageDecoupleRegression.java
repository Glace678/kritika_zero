/* 【模块职责】验证 7 阶力量（Force01~Force07）洗练/保留/聚合与 5 魔方槽绑定解耦及阶数顺序初始化。
 * 【上游入口与下游输出】独立命令行回归入口，经 Phase9GameplayRouter.dispatch 与 Phase9Offline.dispatch 验证。
 * 【线程模型与不变量】单线程隔离执行；Force01~Force05 按阶数顺序绑定 cube=0..4，Force06/Force07 可洗练保存并计入聚合。
 * 【安全修改指南（供人类与轻量 AI 阅读）】变更 Phase9ForceActivities 或 Phase9Expansion 力量绑定逻辑后必须重跑本回归。
 */
package org.jfzr.feature;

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
import org.jfzr.protocol.FrameCodec;
import org.jfzr.protocol.OpcodeHash;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.Phase9Wire;

public final class Phase9ForceSevenStageDecoupleRegression {
  private static int assertions;

  private Phase9ForceSevenStageDecoupleRegression() {}

  private static void check(boolean ok, String message) {
    if (!ok) {
      throw new AssertionError("FAIL: " + message);
    }
    assertions++;
  }

  public static void main(String[] args) throws Exception {
    Path tmp = Files.createTempDirectory("p9-force-7stage-decouple-");
    try {
      writeForceXmlFixture(tmp);
      try (Database db =
          new Database(
              tmp.resolve("force-7stage.db").toString(),
              new SoloBalance(true, 0, 0, 0, 1, 150, 0))) {
        seedDatabase(db);
        String root = tmp.toString();
        testSevenStageOnlineFlowAndStageOrderBinding(db, root);
        testLegacyNoUnboundForceCubeActivateSafe(db, root);
        testPhase9OfflineCliActivateCompatibility(db, root);
      }
      System.out.println("PASS Phase9ForceSevenStageDecoupleRegression assertions=" + assertions);
    } finally {
      try (var stream = Files.walk(tmp)) {
        stream.sorted((a, b) -> b.compareTo(a)).forEach(p -> p.toFile().delete());
      }
    }
  }

  private static void seedDatabase(Database db) throws Exception {
    db.applySchema();
    Phase9Endgame.install(db);
    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      st.execute("INSERT INTO account(id,login,password_hash) VALUES (1,'p9_7stage','')");
      st.execute(
          "INSERT INTO game_character(id,account_id,slot_index,name,class_id,level,gold)"
              + " VALUES (1,1,0,'HeroSeven',1,70,500000),"
              + "(2,1,1,'HeroLegacy',1,70,500000)");
      st.execute("INSERT INTO p9_goods(owner,item,n) VALUES (1,'Force_Powder',20)");
    }
  }

  private static void writeForceXmlFixture(Path root) throws Exception {
    Path dbDir = Files.createDirectories(root.resolve("Common/Database"));
    StringBuilder forceXml = new StringBuilder("<allm><ForceInfo>");
    StringBuilder optionXml = new StringBuilder("<allm><ForceOptionInfo>");
    for (int i = 1; i <= 7; i++) {
      String id = "Force0" + i;
      String next = i < 7 ? "Force0" + (i + 1) : "";
      int delta = i * 10;
      forceXml
          .append("<item><Id value=\"")
          .append(id)
          .append("\"/><NextForceId value=\"")
          .append(next)
          .append("\"/><UnlockGold value=\"100\"/>")
          .append("<ForceStatuses>")
          .append("<item><key value=\"AttackPower\"/><value><MaxValue value=\"1000\"/></value></item>")
          .append("</ForceStatuses></item>");
      for (String tier : List.of("_LOW", "_MIDDLE", "_HIGH")) {
        String costTags =
            tier.equals("_HIGH")
                ? "<ChangeGold value=\"200\"/><ChangeItemId value=\"Force_Powder\"/>"
                    + "<ChangeItemCount value=\"1\"/>"
                : "";
        optionXml
            .append("<item><Id value=\"")
            .append(id)
            .append(tier)
            .append("\"/><MaxSelectStatusCount value=\"1\"/>")
            .append(costTags)
            .append("<StatusInfos><item><StatusId value=\"AttackPower\"/><Probability value=\"1.0\"/>")
            .append("<DetailStatusInfos><item><Range value=\"(0,100)\"/>")
            .append("<FluctuationProbabilities><item><Value value=\"(")
            .append(delta)
            .append(",")
            .append(delta)
            .append(")\"/><Probability value=\"1.0\"/></item></FluctuationProbabilities>")
            .append("</item></DetailStatusInfos></item></StatusInfos></item>");
      }
    }
    forceXml.append("</ForceInfo></allm>");
    optionXml.append("</ForceOptionInfo></allm>");

    StringBuilder cubeXml =
        new StringBuilder("<allm><PowerOfChaosInfo><MaxCubeCount value=\"5\"/><RandomCubeStatus>");
    for (int slot = 1; slot <= 5; slot++) {
      cubeXml
          .append("<item><key value=\"")
          .append(slot)
          .append("\"/><value><item><Id value=\"CubeAttack_")
          .append(slot)
          .append("\"/><Range><item><key value=\"MIDDLE\"/><value value=\"(10,10)\"/>")
          .append("</item></Range></item></value></item>");
    }
    cubeXml.append("</RandomCubeStatus></PowerOfChaosInfo></allm>");

    Files.writeString(dbDir.resolve("ForceInfo.xml"), forceXml.toString());
    Files.writeString(dbDir.resolve("ForceOptionInfo.xml"), optionXml.toString());
    Files.writeString(dbDir.resolve("PowerOfChaosInfo.xml"), cubeXml.toString());
  }

  private static void testSevenStageOnlineFlowAndStageOrderBinding(Database db, String root)
      throws Exception {
    var game = new Phase9Endgame(db, 1L, root, Clock.systemUTC());

    // 1. 在线 0x1259 依次解锁 Force01~Force07。
    for (int stage = 1; stage <= 7; stage++) {
      int hash = (int) OpcodeHash.hash("Force0" + stage);
      Packet unlockReply = dispatchWire(game, 0x1259, hash);
      check(
          unlockReply != null && unlockReply.opcode() == 0xA342 && readIntLe(unlockReply.body(), 0) == 0,
          "0x1259 解锁 Force0" + stage + " 返回 status=0");
    }
    check(scalar(db, "SELECT count(*) FROM p9_force WHERE owner=1") == 7, "7 阶力量全部落库");

    // 2. 在线 0xD652 激活 cube=0..4，验证严格按阶数顺序绑定 Force01..Force05，Force06/Force07 保持 cube=-1。
    for (int cube = 0; cube < 5; cube++) {
      Packet activeReply = dispatchWire(game, 0xD652, cube, -1, 0);
      check(
          activeReply != null && activeReply.opcode() == 0x1306 && readIntLe(activeReply.body(), 0) == 0,
          "0xD652 激活 cube=" + cube + " 返回 status=0");
    }
    for (int stage = 1; stage <= 5; stage++) {
      int hash = (int) OpcodeHash.hash("Force0" + stage);
      check(
          scalar(db, "SELECT cube FROM p9_force WHERE owner=1 AND k=" + hash) == stage - 1,
          "Force0" + stage + " 按阶数顺序绑定到 cube=" + (stage - 1));
    }
    int f6 = (int) OpcodeHash.hash("Force06");
    int f7 = (int) OpcodeHash.hash("Force07");
    check(scalar(db, "SELECT cube FROM p9_force WHERE owner=1 AND k=" + f6) == -1, "Force06 保持 cube=-1");
    check(scalar(db, "SELECT cube FROM p9_force WHERE owner=1 AND k=" + f7) == -1, "Force07 保持 cube=-1");

    // 3. 对 Force06 与 Force07 依次发送 0x1192（洗练）和 0xE6AA（保留），断言均成功并计入聚合属性。
    long goldBefore = scalar(db, "SELECT gold FROM game_character WHERE id=1");
    int f6High = (int) OpcodeHash.hash("Force06_HIGH");
    int f7Low = (int) OpcodeHash.hash("Force07_LOW");

    Packet change6 = dispatchWire(game, 0x1192, f6, f6High);
    check(
        change6 != null && change6.opcode() == 0xE3FD && readIntLe(change6.body(), 0) == 0,
        "Force06 0x1192 洗练返回 status=0");
    check(
        scalar(db, "SELECT gold FROM game_character WHERE id=1") == goldBefore - 200,
        "Force06 _HIGH 洗练原子扣减 200 金币");
    check(game.count("Force_Powder") == 19, "Force06 _HIGH 洗练原子扣减 1 个 Force_Powder");
    check(scalar(db, "SELECT opt FROM p9_force WHERE owner=1 AND k=" + f6) == f6High, "Force06 写入暂存槽");
    check(
        !Phase9ForceActivities.aggregateActiveStats(db, 1L, root).containsKey("AttackPower"),
        "Force06 未确认前不提前计入 AttackPower");

    check(dispatchWire(game, 0xE6AA, f6) == null, "Force06 0xE6AA 单向确认无业务回包");
    check(scalar(db, "SELECT saved FROM p9_force WHERE owner=1 AND k=" + f6) == f6High, "Force06 saved 更新");
    check(scalar(db, "SELECT opt FROM p9_force WHERE owner=1 AND k=" + f6) == 0, "Force06 确认后清空暂存槽");
    check(
        scalar(db, "SELECT applied FROM p9_force_stats WHERE owner=1 AND k=" + f6 + " AND name='AttackPower'")
            == 60,
        "Force06 applied=60");

    // 确认后 opt==0，重复 save 必须被保护拒绝。
    boolean dupSaveRejected = false;
    try {
      Phase9ForceActivities.save(game, f6);
    } catch (IllegalArgumentException expected) {
      dupSaveRejected = true;
    }
    check(dupSaveRejected, "Force06 opt==0 时重复 save 被拒绝");

    // Force07 洗练并保留，AttackPower 累加 70（总计 60 + 70 = 130）。
    Packet change7 = dispatchWire(game, 0x1192, f7, f7Low);
    check(
        change7 != null && change7.opcode() == 0xE3FD && readIntLe(change7.body(), 0) == 0,
        "Force07 0x1192 洗练返回 status=0");
    check(dispatchWire(game, 0xE6AA, f7) == null, "Force07 0xE6AA 单向确认无业务回包");
    check(
        scalar(db, "SELECT applied FROM p9_force_stats WHERE owner=1 AND k=" + f7 + " AND name='AttackPower'")
            == 70,
        "Force07 applied=70");

    // 验证 Force07 再次洗练后调用 discard 可正常清理暂存槽且保留原有 applied=70。
    Phase9ForceActivities.change(game, f7, (int) OpcodeHash.hash("Force07_MIDDLE"));
    Phase9ForceActivities.discard(game, f7);
    check(scalar(db, "SELECT opt FROM p9_force WHERE owner=1 AND k=" + f7) == 0, "Force07 discard 清空暂存槽");

    Map<String, Double> stats = Phase9ForceActivities.aggregateActiveStats(db, 1L, root);
    check(
        Math.abs(stats.getOrDefault("AttackPower", 0.0) - 130.0) < 1e-6,
        "aggregateActiveStats 包含 Force06(60)+Force07(70)=130 AttackPower");
    for (int slot = 1; slot <= 5; slot++) {
      check(
          Math.abs(stats.getOrDefault("CubeAttack_" + slot, 0.0) - 10.0) < 1e-6,
          "aggregateActiveStats 包含魔方槽词条 CubeAttack_" + slot);
    }
  }

  private static void testLegacyNoUnboundForceCubeActivateSafe(Database db, String root)
      throws Exception {
    var legacyGame = new Phase9Endgame(db, 2L, root, Clock.systemUTC());
    int f1 = (int) OpcodeHash.hash("Force01");
    int f2 = (int) OpcodeHash.hash("Force02");

    // 仅解锁 Force01，未解锁 Force02 时洗练 Force02 必须被拒绝。
    Packet unlock1 = dispatchWire(legacyGame, 0x1259, f1);
    check(unlock1 != null && readIntLe(unlock1.body(), 0) == 0, "角色 2 解锁 Force01 成功");
    Packet changeLocked = dispatchWire(legacyGame, 0x1192, f2, (int) OpcodeHash.hash("Force02_LOW"));
    check(changeLocked != null && readIntLe(changeLocked.body(), 0) == 1, "未解锁 Force02 洗练返回 status=1");

    // 激活 cube=0 绑定 Force01；再激活 cube=1（无未绑定力量）安全放行不抛异常。
    Packet c0 = dispatchWire(legacyGame, 0xD652, 0, -1, 0);
    check(c0 != null && readIntLe(c0.body(), 0) == 0, "角色 2 激活 cube=0 成功");
    check(scalar(db, "SELECT cube FROM p9_force WHERE owner=2 AND k=" + f1) == 0, "Force01 绑定 cube=0");

    Packet c1 = dispatchWire(legacyGame, 0xD652, 1, -1, 0);
    check(c1 != null && readIntLe(c1.body(), 0) == 0, "无未绑定力量时激活 cube=1 安全放行返回 status=0");
    check(scalar(db, "SELECT count(*) FROM p9_cubes WHERE owner=2 AND slot=1") == 1, "cube=1 落库 p9_cubes");
    check(scalar(db, "SELECT count(*) FROM p9_cube_roll WHERE owner=2 AND slot=1") == 1, "cube=1 落库 p9_cube_roll");
  }

  private static void testPhase9OfflineCliActivateCompatibility(Database db, String root)
      throws Exception {
    var game = new Phase9Endgame(db, 1L, root, Clock.systemUTC());
    int f1 = (int) OpcodeHash.hash("Force01");
    int f6 = (int) OpcodeHash.hash("Force06");

    // 通过 Phase9Offline CLI activate 将 Force06 绑定到 cube=0（顶替 Force01），不违反 p9_cube 唯一索引。
    Phase9Offline.dispatch(game, new String[] {"cli", "activate", String.valueOf(f6), "0"});
    check(scalar(db, "SELECT cube FROM p9_force WHERE owner=1 AND k=" + f6) == 0, "CLI activate 绑定 Force06 到 cube=0");
    check(scalar(db, "SELECT cube FROM p9_force WHERE owner=1 AND k=" + f1) == -1, "CLI activate 顶替 Force01 为 cube=-1");
    check(
        scalar(db, "SELECT count(*) FROM p9_force WHERE owner=1 AND cube=0") == 1,
        "p9_cube 唯一索引保持仅 1 行绑定 cube=0");

    Map<String, Double> statsAfterCli = Phase9ForceActivities.aggregateActiveStats(db, 1L, root);
    check(
        Math.abs(statsAfterCli.getOrDefault("AttackPower", 0.0) - 130.0) < 1e-6,
        "CLI activate 切换后已解锁 Force06+Force07 属性汇总仍为 130");
  }

  private static Packet dispatchWire(Phase9Endgame game, int op, Object... fields)
      throws Exception {
    var shape =
        Phase9Wire.shapes().stream().filter(s -> s.opcode() == op).findFirst().orElseThrow();
    byte[] body = Phase9Wire.encode(new Phase9Wire.Request(shape, List.of(fields)));
    return Phase9GameplayRouter.dispatch(game, request(op, body), null, 1, 100L);
  }

  private static Packet request(int op, byte[] payload) {
    byte[] framed = Arrays.copyOf(payload, payload.length + 3);
    int crc = 0;
    var header =
        new PacketWriter()
            .u16(FrameCodec.HEADER_LEN + framed.length)
            .u16(FrameCodec.HASH_NETSTREAM)
            .u16(op);
    for (byte v : header.bytes(payload).u8(0).toByteArray()) {
      crc ^= (v & 255) << 8;
      for (int i = 0; i < 8; i++) {
        crc = ((crc << 1) ^ ((crc & 32768) != 0 ? 0x8005 : 0)) & 65535;
      }
    }
    framed[framed.length - 2] = (byte) (crc >>> 8);
    framed[framed.length - 1] = (byte) crc;
    return new Packet(op, framed);
  }

  private static int readIntLe(byte[] body, int offset) {
    return ByteBuffer.wrap(body, offset, 4).order(ByteOrder.LITTLE_ENDIAN).getInt();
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
