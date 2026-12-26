// 【职责】用正常展示入口核对活动 XML、SQLite 缺省值、签到、卡牌和活动提名。
// 【上游与输出】W03 隔离库只含测试角色；可选目录参数只读静态行并输出五种业务帧的指纹。
// 【不变量】不登录原版或启动监听，不读取玩家档，不修改静态目录。
// 【复核】同一真实目录在修改前后五帧必须逐字节一致，非法输入须报错。

package org.jfzr.protocol;

import java.nio.file.Path;
import java.security.MessageDigest;
import java.sql.Statement;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import javax.xml.parsers.DocumentBuilderFactory;
import org.jfzr.data.Database;
import org.jfzr.data.LoginConfigurationDao;
import org.w3c.dom.Element;

public final class LobbyEventViewsRegression {
  private static void require(boolean condition, String reason) {
    if (!condition) {
      throw new AssertionError(reason);
    }
  }

  private static Object declaredDefault(String kind, String value) {
    var row = new LoginConfigurationDao.Default(kind, value, "isolated fixture");
    return LoginConfigurationDao.value(Map.of("field", row), "field", kind);
  }

  private static Element element(String value) throws Exception {
    var dom = DocumentBuilderFactory.newInstance().newDocumentBuilder().newDocument();
    var field = dom.createElement("field");
    field.setAttribute("value", value);
    return field;
  }

  private static void rejects(Runnable operation, String description) {
    try {
      operation.run();
    } catch (IllegalArgumentException expected) {
      return;
    }
    throw new AssertionError("accepted invalid " + description);
  }

  private static void literalCases() throws Exception {
    for (String spelling : List.of("true", "false", "1", "0")) {
      boolean expected = spelling.equals("1") || spelling.equals("true");
      Object explicit = EventConfigXmlReader.fromXml(EventConfigSchema.BOOL, element(spelling), "field", null);
      require(Boolean.valueOf(expected).equals(explicit), "XML bool " + spelling);
      require(explicit.equals(declaredDefault("bool", spelling)), "SQLite bool differs from XML: " + spelling);
    }
    rejects(() -> declaredDefault("bool", "disabled?"), "SQLite bool");
    require(declaredDefault("int2", " 5, -2 ").equals(List.of(5L, -2L)), "signed pair");
    rejects(() -> declaredDefault("int2", "5,-2,"), "SQLite trailing comma");
    rejects(() -> declaredDefault("int2", "5,,"), "SQLite missing component");
    var pair = EventConfigurationCodec.vector((writer, value) -> writer.u32(((Number) value).longValue()), 2);
    var good = EventConfigXmlReader.fromXml(pair, element("(5,-2)"), "field", null);
    require(good.equals(declaredDefault("int2", "5,-2")), "XML/SQLite pair mismatch");
    var bad = element("(5,-2,)");
    rejects(() -> EventConfigXmlReader.fromXml(pair, bad, "field", null), "XML trailing comma");
  }

  private static void seed(Statement query) throws Exception {
    query.execute("CREATE TABLE account_login_attendance(account_id,kind,category,attend_time,attend_count,continue_attend_count)");
    query.execute("INSERT INTO account_login_attendance VALUES(7,'day',2,'',5,2),(7,'day',1,'',6,3),(8,'day',4,'',9,8)");
    query.execute("CREATE TABLE account_login_card(account_id,card_id,count,level,win_count,draw_count,lose_count)");
    query.execute("INSERT INTO account_login_card VALUES(7,'B',2,3,4,5,6),(7,'A',7,8,9,10,11),(8,'X',0,0,0,0,0)");
    query.execute("CREATE TABLE account_login_redraw_card(account_id,oid_card,card_hash,expiration_time,redraw_count)");
    query.execute("INSERT INTO account_login_redraw_card VALUES(7,22,13,'',4),(7,11,14,'',5)");
    query.execute("CREATE TABLE account_item_package_fever(account_id,package_id,point)");
    query.execute("INSERT INTO account_item_package_fever VALUES(7,3,40),(7,1,50),(8,9,80)");
    query.execute("CREATE TABLE account_event_nominee(account_id,event_id)");
    query.execute("INSERT INTO account_event_nominee VALUES(7,'event-b'),(8,'hidden'),(7,'event-a')");
    query.execute("CREATE TABLE login_protocol_config(key,value)");
    query.execute("INSERT INTO login_protocol_config VALUES('key','kept')");
  }

  private static void displayCases(Path file) throws Exception {
    try (var db = new Database(file.toString())) {
      try (var connection = db.open(); var query = connection.createStatement()) {
        seed(query);
      }
      var attendance = LobbyAccountViews.attendance(db, 7, "day");
      require(List.copyOf(attendance.keySet()).equals(List.of(1, 2)) && attendance.get(1).attendCount() == 6,
          "attendance order/count/account");
      require(LobbyAccountViews.attendance(db, 7, "other").isEmpty(), "other attendance kind");
      var cards = LobbyAccountViews.cards(db, 7);
      require(List.copyOf(cards.keySet()).equals(List.of("A", "B")) && cards.get("A").loseCount() == 11, "cards");
      var redraw = LobbyAccountViews.redrawCards(db, 7);
      require(redraw.equals(List.of(new LoginProtocolCodec.RedrawCard(11, 14, 0, 5),
          new LoginProtocolCodec.RedrawCard(22, 13, 0, 4))), "redraw identity or order");
      require(LobbyAccountViews.fever(db, 7).equals(Map.of(1, 50, 3, 40)), "fever");
      require(LobbyAccountViews.nominees(db, 7).equals(List.of("event-a", "event-b")), "nominee order/account");
      require(LobbyAccountViews.setting(db, "key").equals("kept"), "existing setting");
      try {
        LobbyAccountViews.setting(db, "absent");
        throw new AssertionError("missing setting returned a value");
      } catch (IllegalStateException expected) {
        require(expected.getMessage().contains("absent"), "missing setting evidence");
      }
    }
  }

  private static void printStaticFrames(Path input) throws Exception {
    try (var db = new Database(input.toString())) {
      for (int index : new int[]{4, 6, 8, 10, 11}) {
        int count = new LoginConfigurationDao(db).businessRows(index).size();
        var frame = LobbyAccountViews.configuration(db, index);
        var hash = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(frame.body()));
        System.out.println("FRAME " + index + " " + count + " " + frame.opcode()
            + " " + frame.bodyLength() + " " + hash);
      }
    }
  }

  private static void verifyOrdinaryGateway(Path privateDb) throws Exception {
    var config = org.jfzr.config.ServerConfig.load();
    Path selected = Path.of(config.databasePath()).toRealPath();
    require(selected.equals(privateDb.toRealPath()), "dedicated fixture DB required");
    try (var game = org.jfzr.game.GameContext.create(config)) {
      var channel = new io.netty.channel.embedded.EmbeddedChannel();
      try {
        var user = new org.jfzr.session.Session("ordinary-channel-demo", channel, org.jfzr.session.Stage.GATEWAY);
        var gateway = new org.jfzr.handler.GatewayHandler(game);
        // Public channel information and local preferences only. No credentials, customer account or login.
        gatewayStep(gateway, user, channel, 63239, "first-list");
        require(user.keepAliveStarted() && !user.accountOptionSent(), "guest must not receive account options");
        gatewayStep(gateway, user, channel, 63239, "next-list");
        gatewayStep(gateway, user, channel, 4761, "switch-channel");
        require(user.switchChannelRequested(), "channel transition was not recorded");
        gatewayStep(gateway, user, channel, 2151, "local-option");
        gatewayStep(gateway, user, channel, 10444, "acknowledged-without-reply");
        gatewayStep(gateway, user, channel, 58185, "normal-close");
        require(user.shutdownRequested(), "normal client close was not recorded");
      } finally {
        channel.finishAndReleaseAll();
      }
    }
  }

  private static void gatewayStep(org.jfzr.handler.GatewayHandler gateway, org.jfzr.session.Session user,
      io.netty.channel.embedded.EmbeddedChannel channel, int operation, String name) throws Exception {
    String outcome = "handled";
    try {
      gateway.onPacket(user, new Packet(operation, new byte[0]));
    } catch (IllegalArgumentException | IllegalStateException refused) {
      String reason = refused.getMessage();
      boolean accountRequired = "Authenticated account required".equals(reason);
      boolean transferDenied = "Cannot transfer an unauthenticated session".equals(reason);
      if (!accountRequired && !transferDenied) {
        throw refused;
      }
      outcome = "account-required";
    }
    channel.runPendingTasks();
    var sizes = new java.util.ArrayList<Integer>();
    var digest = MessageDigest.getInstance("SHA-256");
    Object outgoing;
    while ((outgoing = channel.readOutbound()) != null) {
      try {
        if (!(outgoing instanceof io.netty.buffer.ByteBuf bytes)) {
          throw new AssertionError("ordinary gateway returned an unexpected transport type");
        }
        byte[] copy = new byte[bytes.readableBytes()];
        bytes.getBytes(bytes.readerIndex(), copy);
        sizes.add(copy.length);
        digest.update(copy);
      } finally {
        io.netty.util.ReferenceCountUtil.release(outgoing);
      }
    }
    String fingerprint = HexFormat.of().formatHex(digest.digest());
    System.out.println("ORDINARY-GATEWAY " + name + " " + outcome + " " + sizes + " " + fingerprint);
  }

  public static void main(String[] args) throws Exception {
    if (args.length == 2 && args[0].equals("--ordinary-gateway")) {
      verifyOrdinaryGateway(Path.of(args[1]));
      return;
    }
    if (args.length == 2 && args[0].equals("--catalog")) {
      printStaticFrames(Path.of(args[1]));
      return;
    }
    displayCases(Path.of(args[0]));
    literalCases();
    System.out.println("PASS ordinary typed lobby views and strict shared event literals");
  }
}
