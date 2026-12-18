// 【模块职责】确认查询公会远征记录不会伪造通关、创建分数或覆盖已存成绩。
// 【上游入口与下游输出】从正式 P12 分发表进入只读 UI 查询，比较旁路旧版与隔离 SQLite 快照。
// 【线程模型与不变量】单独网络事件循环和临时库；每次读取数据库见证前先等待写队列完成。
// 【安全修改指南（供人类与轻量 AI 阅读）】只核验正常用途，不把已有兼容回包等同于实机排行。

package org.jfzr.handler;

import io.netty.channel.MultiThreadIoEventLoopGroup;
import io.netty.channel.local.LocalChannel;
import io.netty.channel.local.LocalIoHandler;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.concurrent.TimeUnit;
import org.jfzr.data.Database;
import org.jfzr.data.dao.AccountDao;
import org.jfzr.data.dao.CharacterDao;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.feature.P12WaveRouter;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

public final class GuildExpeditionQueryRegression {
  private static final String SYSTEM = "GuildExpeditionSystem";
  private static final int[] QUERIES = {0x1E19, 0x2773, 0x6E65, 0xD65A};

  private GuildExpeditionQueryRegression() {}

  public static void main(String[] args) throws Exception {
    Path file = Path.of(args[0]);
    require(!Files.exists(file), "requires new DB");
    boolean old = args.length == 2 && args[1].equals("baseline");
    try (Database db = new Database(file.toString())) {
      db.applySchema();
      var owners = new AccountDao(db);
      var characters = new CharacterDao(db);
      var account = owners.findOrCreate("guild_expedition_fixture", "");
      var played = characters.create(account.id(), 0, "GuildRecordFixture", 11);
      var fresh = characters.create(account.id(), 1, "GuildBlankFixture", 11);
      var loop = new MultiThreadIoEventLoopGroup(1, LocalIoHandler.newFactory());
      var transport = new LocalChannel();
      loop.register(transport).syncUninterruptibly();
      try {
        Session session = new Session("guild-queries-fixture", transport, Stage.GAME);
        session.account("guild_expedition_fixture");
        exercise(db, session, played, fresh, old);
      } finally {
        P12WaveRouter.shutdownBatchEngine(db);
        transport.close().syncUninterruptibly();
        loop.shutdownGracefully(0, 2, TimeUnit.SECONDS).syncUninterruptibly();
      }
    }
  }

  private static void exercise(Database db, Session session, CharacterDao.Character played,
      CharacterDao.Character fresh, boolean old) throws Exception {
    int playedId = Math.toIntExact(played.id());
    int freshId = Math.toIntExact(fresh.id());
    var dao = new P12WaveStateDao(db);
    dao.upsertGuildCompetition(playedId, "EXPEDITION", 913, 7);
    dao.upsertGuildCompetition(playedId, "COMPETITION", 421, 4);
    String original = read(db, playedId, "EXPEDITION");
    String unrelated = read(db, playedId, "COMPETITION");
    require(original.startsWith("913,7,") && unrelated.startsWith("421,4,"), "fixture setup");
    session.selectCharacter(fresh);
    sendAndCheck(db, session, freshId, "absent", old, "fresh");
    session.selectCharacter(played);
    sendAndCheck(db, session, playedId, original, old, "played");
    require(read(db, playedId, "COMPETITION").equals(unrelated), "unrelated mode changed");
    String branch = old ? "baseline" : "fixed";
    System.out.println("guild_query_result=" + branch + " requests=8 isolated_accounts=1 selected_characters=2");
  }

  private static void sendAndCheck(Database db, Session session, int id, String original,
      boolean old, String actor) throws Exception {
    for (int opcode : QUERIES) {
      require("binary".equals(GameHandler.buildRoutes().resolve(opcode, true, false).name()), "real route");
      var shape = P12BinaryWireCodec.route(opcode);
      require(shape.systemName().equals(SYSTEM) && shape.c2sMessage().startsWith("Request"), "query mapping");
      List<Packet> replies = new ArrayList<>();
      require(P12WaveRouter.dispatch(db, session, new Packet(opcode, new byte[0]), replies::add), "dispatch");
      P12WaveRouter.flushBatchEngine(db);
      require(replies.size() == 1 && replies.get(0).opcode() == shape.s2cOpcode(), "compatibility reply");
      String value = read(db, id, "EXPEDITION");
      int score = opcode == 0x1E19 ? 100 : 50;
      boolean correct = old ? value.startsWith(score + ",1,") : value.equals(original);
      require(correct, "query changed or did not witness previous expedition progress");
      String[] fields = value.split(",");
      String observed = fields.length == 1 ? "absent" : fields[0] + "/" + fields[1];
      System.out.println("expedition_after=" + actor + ":" + opcode + ":" + observed);
      var digest = MessageDigest.getInstance("SHA-256").digest(replies.get(0).body());
      System.out.println("guild_reply=" + actor + ":" + opcode + ":" + HexFormat.of().formatHex(digest));
    }
  }

  private static String read(Database db, int id, String mode) throws SQLException {
    String sql = "SELECT score,stage_cleared,updated_at FROM p12_guild_competition WHERE character_id=? AND mode=?";
    try (var connection = db.open(); var query = connection.prepareStatement(sql)) {
      query.setInt(1, id);
      query.setString(2, mode);
      try (var rows = query.executeQuery()) {
        if (!rows.next()) {
          return "absent";
        }
        return rows.getInt(1) + "," + rows.getInt(2) + "," + rows.getLong(3);
      }
    }
  }

  private static void require(boolean value, String message) {
    if (!value) {
      throw new AssertionError(message);
    }
  }
}
