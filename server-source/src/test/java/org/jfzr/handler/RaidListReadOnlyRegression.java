// 【模块职责】验证团本列表的已注册路由、不变回执及零写入。
// 【上游入口与下游输出】全新隔离 SQLite 和真实 Dispatcher；无客户端网络构造。
// 【线程模型与不变量】单 JVM 夹具验证已选与未选角色；测试不使用真实玩家。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更回包需证明原生语义，不得填充假成员。
package org.jfzr.handler;

import io.netty.channel.MultiThreadIoEventLoopGroup;
import io.netty.channel.local.LocalChannel;
import io.netty.channel.local.LocalIoHandler;
import java.util.concurrent.TimeUnit;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HexFormat;
import org.jfzr.data.Database;
import org.jfzr.data.dao.AccountDao;
import org.jfzr.data.dao.CharacterDao;
import org.jfzr.feature.P12SocialService;
import org.jfzr.feature.P12WaveRouter;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

public final class RaidListReadOnlyRegression {
  private static final int REQUEST = 0xA177;
  private static final int RESPONSE = 0x6AC6;

  private RaidListReadOnlyRegression() {}

  public static void main(String[] args) throws Exception {
    Path file = Path.of(args[0]);
    check(!Files.exists(file), "requires a new database");
    boolean baseline = args.length == 2 && "baseline".equals(args[1]);
    var routes = GameHandler.buildRoutes();
    check("binary".equals(routes.resolve(REQUEST, true, false).name()), "missing real solo fallback route");
    try (var db = new Database(file.toString())) {
      db.applySchema();
      check(scalar(db, "SELECT count(*) FROM account") == 0, "not an empty player fixture");
      var owner = new AccountDao(db).findOrCreate("raid_observer_fixture", "");
      var actor = new CharacterDao(db).create(owner.id(), 0, "RaidObserverFixture", 11);
      check(actor.id() > 0, "fixture creation failed");
      try {
        exercise(db, actor, baseline);
      } finally {
        P12WaveRouter.shutdownBatchEngine(db);
      }
    }
    System.out.println("RaidList read-only route witness completed");
  }

  private static void exercise(Database db, CharacterDao.Character actor, boolean baseline) throws Exception {
    long schemaBefore = scalar(db, "SELECT count(*) FROM sqlite_master");
    int character = Math.toIntExact(actor.id());
    var group = new MultiThreadIoEventLoopGroup(1, LocalIoHandler.newFactory());
    LocalChannel channel = new LocalChannel();
    group.register(channel).syncUninterruptibly();
    try {
      Session session = new Session("raid-regression", channel, Stage.GAME);
      session.account("raid_observer_fixture");
      var preCharReplies = new ArrayList<Packet>();
      check(
          !P12WaveRouter.dispatch(db, session, new Packet(REQUEST, new byte[0]), preCharReplies::add)
              && preCharReplies.isEmpty(),
          "unselected session must be rejected by P12WaveRouter");
      session.selectCharacter(actor);
      for (int repeat = 0; repeat < 3; repeat++) {
        send(db, session);
      }
      if (baseline) {
        P12WaveRouter.flushBatchEngine(db);
        check(P12SocialService.currentPartyRoster(character) != null, "old in-memory mutation not seen");
        check(scalar(db, "SELECT count(*) FROM p12_party_roster") == 2, "old persistent mutation not seen");
        check(scalar(db, "SELECT sum(hit_count) FROM p12_wave_audit_log") == 4, "old audit writes not seen");
      } else {
        check(P12WaveRouter.batchEngineFor(db) == null, "query must not start batch engine");
        check(P12SocialService.currentPartyRoster(character) == null, "party created in memory");
        check(P12SocialService.currentPartyRoster(0) == null, "unselected session acquired a party");
        check(scalar(db, "SELECT count(*) FROM sqlite_master") == schemaBefore, "query initialized tables");
        preserveExistingParty(db, session, character);
      }
    } finally {
      channel.close().syncUninterruptibly();
      group.shutdownGracefully(0, 2, TimeUnit.SECONDS).syncUninterruptibly();
    }
  }

  private static void preserveExistingParty(Database db, Session session, int character) throws Exception {
    Packet create = new Packet(P12SocialService.OP_PARTY_CREATE, new byte[0]);
    check(
        !P12WaveRouter.dispatch(db, session, create, reply -> {}),
        "direct-owned party create must be rejected by P12WaveRouter");
    try (var connection = db.open(); var query = connection.createStatement()) {
      long before = revision(query);
      send(db, session);
      P12WaveRouter.flushBatchEngine(db);
      check(before == revision(query), "query committed a SQLite transaction");
    }
    check(P12SocialService.currentPartyRoster(character) == null, "query created a party");
    check(P12WaveRouter.batchEngineFor(db) == null, "query started batch engine");
  }

  private static long revision(java.sql.Statement query) throws Exception {
    try (var result = query.executeQuery("PRAGMA data_version")) {
      check(result.next(), "SQLite revision missing");
      return result.getLong(1);
    }
  }

  private static void send(Database db, Session session) {
    var replies = new ArrayList<Packet>();
    var request = new Packet(REQUEST, new byte[0]);
    check(P12WaveRouter.dispatch(db, session, request, replies::add), "normal dispatcher did not handle");
    check(replies.size() == 1 && replies.get(0).opcode() == RESPONSE, "missing existing response");
    byte[] payload = replies.get(0).body();
    var read = new PacketReader(payload);
    check(read.u8() == 0, "changed unavailable result");
    check(read.u16() == 37753 && read.u16() == 14652, "native array tags");
    check(read.u32() == 0 && read.u32() == 0 && read.u32() == 0, "unexpected list statistics");
    check(read.remaining() == 0, "unexpected response data");
    System.out.println("raid_list_wire=" + HexFormat.of().formatHex(payload));
  }

  private static long scalar(Database db, String sql) throws Exception {
    try (var connection = db.open();
        var statement = connection.createStatement();
        var rows = statement.executeQuery(sql)) {
      check(rows.next(), "count missing");
      return rows.getLong(1);
    }
  }

  private static void check(boolean condition, String reason) {
    if (!condition) {
      throw new AssertionError(reason);
    }
  }
}
