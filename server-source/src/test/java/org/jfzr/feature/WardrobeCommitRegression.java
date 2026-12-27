// 【职责】从现有角色染色入口核对颜色、点数与回执；公会目录必须在所有规则写入后才可见。
// 【输入输出】PhaseB 的全新 SQLite、已选角色与真实本地 XML；读取己方测试频道的结算结果。
// 【不变量】忽略某一个 SQL 行不能扣钱、公布半套规则或给成功回执；随后重试只付一次。
// 【修改指南】同时保留忽略 INSERT / UPDATE 与正常重试；这里不是原版客户端或 TCP 验收。
package org.jfzr.feature;

import io.netty.buffer.ByteBuf;
import io.netty.channel.embedded.EmbeddedChannel;
import java.nio.file.Path;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.jfzr.data.Database;
import org.jfzr.game.GameContext;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.session.Session;

public final class WardrobeCommitRegression {
  private WardrobeCommitRegression() {}

  public static void run(String mode, GameContext context, Session session,
      EmbeddedChannel channel, Database db) throws Exception {
    var catalog = AppearanceCatalog.load(Path.of(System.getProperty("jfzr.test.resources")));
    if (mode.endsWith("config-rule") || mode.endsWith("config-level")) {
      checkConfigure(db, catalog, mode.endsWith("level"));
      return;
    }
    if (!mode.endsWith("dye-insert") && !mode.endsWith("dye-update")) {
      throw new IllegalArgumentException("Unknown wardrobe regression: " + mode);
    }
    sql(db, "DELETE FROM p3_guild_rule", "DELETE FROM p3_guild_level");
    SoloGuildProgress.configure(db, catalog);
    var colors = catalog.colors.keySet().stream().filter(n -> n > 0).sorted().limit(3).toList();
    require(colors.size() == 3, "Three known palette colors expected");
    seedDye(db, colors);
    checkDye(context, session, channel, db, colors, mode.endsWith("update"));
  }

  private static void checkConfigure(Database db, AppearanceCatalog rules, boolean level) throws Exception {
    sql(db, "DELETE FROM p3_guild_rule", "DELETE FROM p3_guild_level");
    var before = SoloGuildProgress.catalog(db);
    String target = level ? "p3_guild_level WHEN NEW.level=2" : "p3_guild_rule";
    sql(db, "CREATE TRIGGER ignore_rule BEFORE INSERT ON " + target + " BEGIN SELECT RAISE(IGNORE); END");
    boolean rejected = false;
    try {
      SoloGuildProgress.configure(db, rules);
    } catch (SQLException failure) {
      String expected = level ? "Guild level threshold was not saved" : "Guild rule was not saved";
      require(expected.equals(failure.getMessage()),
          "Unexpected configure error: " + failure);
      rejected = true;
    }
    long savedRules = scalar(db, "SELECT count(*) FROM p3_guild_rule");
    long savedLevels = scalar(db, "SELECT count(*) FROM p3_guild_level");
    boolean published = SoloGuildProgress.catalog(db) != before;
    System.out.printf("ignored guild row: rejected=%s rule=%d levels=%d published=%s%n",
        rejected, savedRules, savedLevels, published);
    require(rejected && savedRules == 0 && savedLevels == 0 && !published,
        "ignored guild configuration was published");
    sql(db, "DROP TRIGGER ignore_rule");
    SoloGuildProgress.configure(db, rules);
    SoloGuildProgress.configure(db, rules);
    require(SoloGuildProgress.catalog(db) == rules && scalar(db, "SELECT count(*) FROM p3_guild_rule") == 1
        && scalar(db, "SELECT count(*) FROM p3_guild_level") == rules.thresholds.size(),
        "catalog retry did not install all thresholds");
    System.out.println("PASS guild configuration rollback and replay " + rules.thresholds.size());
  }

  private static void seedDye(Database db, List<Integer> colors) throws Exception {
    sql(db, "INSERT INTO ItemInfo(row_id,Id,Grade,Dyeable,EquipInfo_EquipPart)"
            + " VALUES(5841,'OwnedColorFixture','OWNED_GRADE','true','OWNED_PART')",
        "INSERT INTO character_inventory(id,character_id,slot_key,slot_index,item_serial,item_row_id,item_id,tab,equipped)"
            + " VALUES(5841,1,1,1,5841,5841,'OwnedColorFixture',4,1)",
        "INSERT INTO p3_worn(character_id,tab,slot,instance) VALUES(1,1,1,5841)",
        "INSERT OR REPLACE INTO account_dye_point(account_id,points) VALUES(1,100)",
        "INSERT INTO AvatarDyePaletteInfo(IsNormal,PaletteColorTable,RequiredDyePoint)"
            + " VALUES('true','" + colors.get(0) + "','7'),('true','" + colors.get(1) + "','11')");
  }

  private static void checkDye(GameContext context, Session session, EmbeddedChannel channel,
      Database db, List<Integer> colors, boolean update) throws Exception {
    if (update) {
      sql(db, "INSERT INTO p3_dye(instance,channel,color) VALUES(5841,2," + colors.get(2) + ")");
    }
    var previous = AvatarDyes.palette(db, 5841);
    String operation = update ? "UPDATE OF color" : "INSERT";
    sql(db, "CREATE TRIGGER ignore_color BEFORE " + operation + " ON p3_dye WHEN NEW.channel=2 "
        + "BEGIN SELECT RAISE(IGNORE); END");
    var action = new Packet(0xB566, dyeBody(colors.get(0), colors.get(1)));
    var rejected = submit(context, session, channel, action);
    long points = scalar(db, "SELECT points FROM account_dye_point WHERE account_id=1");
    var actual = AvatarDyes.palette(db, 5841);
    System.out.printf("ignored %s: reply=%s points=%d before=%s actual=%s%n",
        operation, rejected, points, previous, actual);
    require(rejected.equals(List.of(1)) && points == 100 && previous.equals(actual),
        "ignored dye write charged or returned success");
    sql(db, "DROP TRIGGER ignore_color");
    require(submit(context, session, channel, action).equals(List.of(0)), "retry response");
    require(submit(context, session, channel, action).equals(List.of(0)), "repeat response");
    require(AvatarDyes.palette(db, 5841).equals(Map.of(1, colors.get(0), 2, colors.get(1)))
        && scalar(db, "SELECT points FROM account_dye_point WHERE account_id=1") == 82,
        "retry/replay must set both channels and charge exactly 18");
    System.out.println("PASS original owned dye entry rollback and one charge 100->82");
  }

  private static byte[] dyeBody(int first, int second) {
    return new PacketWriter().fieldTag("DyeAvatarInfos").u16(14652).u32(1)
        .fieldTag("item_0").fieldTag("7ce804c3ad055c82c36ff80e34bab0c5").u32(1).u32(1)
        .fieldTag("DyeChannelInfos").u16(52878).u32(2).u32(1).u32(first).u32(2).u32(second)
        .toByteArray();
  }

  private static List<Integer> submit(GameContext context, Session session, EmbeddedChannel channel,
      Packet action) {
    DyePointService.apply(context, session, action);
    channel.runPendingTasks();
    var results = new ArrayList<Integer>();
    ByteBuf buffer;
    while ((buffer = channel.readOutbound()) != null) {
      try {
        readResults(buffer, results);
      } finally {
        buffer.release();
      }
    }
    return results;
  }

  private static void readResults(ByteBuf buffer, List<Integer> results) {
    while (buffer.isReadable()) {
      int at = buffer.readerIndex();
      int size = buffer.getUnsignedShortLE(at);
      require(size >= 6 && size <= buffer.readableBytes(), "incomplete owned frame");
      if (buffer.getUnsignedShortLE(at + 4) == 0xE237) {
        require(size >= 10, "short dye response");
        results.add(buffer.getIntLE(at + 6));
      }
      buffer.skipBytes(size);
    }
  }

  private static long scalar(Database db, String query) throws Exception {
    try (var connection = db.open();
        var statement = connection.createStatement();
        var rows = statement.executeQuery(query)) {
      require(rows.next(), "missing expected row");
      return rows.getLong(1);
    }
  }

  private static void sql(Database db, String... statements) throws Exception {
    try (var connection = db.open(); var statement = connection.createStatement()) {
      for (String sql : statements) {
        statement.execute(sql);
      }
    }
  }

  private static void require(boolean passed, String reason) {
    if (!passed) {
      throw new AssertionError(reason);
    }
  }
}
