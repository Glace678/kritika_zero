/* 【模块职责】验证无发布人的引导任务接单、重复接单与合成会话重开，另验 NPC 拒绝及追踪回滚。
 * 【上游入口与下游输出】由 zenith_quest_guides.py 传入静态清单，经过真实 QuestSync 与内存通道，输出汇总计数。
 * 【线程模型与不变量】单 JVM 一份可丢弃副本，关闭上下文后重查同一角色；不模拟目标达成或授权。
 * 【安全修改指南（供人类与轻量 AI 阅读）】保留独立连接检查和原始 XML 对照；内存通道不等同于 TCP 或原客户端。
 */

package org.jfzr.world.quest;

import static org.jfzr.world.quest.QuestGuideData.check;
import static org.jfzr.world.quest.QuestGuideData.number;

import io.netty.channel.embedded.EmbeddedChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.sql.Connection;
import java.sql.DriverManager;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;
import org.jfzr.config.ServerConfig;
import org.jfzr.game.GameContext;
import org.jfzr.game.QuestSync;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.RoleListBuilder;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

public final class QuestGuideSessionRegression {
  private record Visit(GameContext game, Connection view, Session session, QuestSync service,
      QuestGuideWire wire, Map<String, QuestGuideData.Goal> goals, List<String> ids) {}

  private record Login(long role, long account, byte[] body, Map<String, byte[]> conditions) {}

  private QuestGuideSessionRegression() {}

  public static void main(String[] args) throws Exception {
    check(args.length == 23, "Expected Resource, static-only.db and 21 guide IDs");
    Path root = Path.of(args[0]).toRealPath();
    Path seed = Path.of(args[1]).toRealPath();
    Path work = Path.of(System.getProperty("java.io.tmpdir")).toRealPath();
    check(seed.getFileName().toString().equals("static-only.db"), "Expected static-only seed");
    check(!work.startsWith(root) && !seed.startsWith(work), "Separate work and inputs");
    try (var db = DriverManager.getConnection("jdbc:sqlite:" + seed.toUri().toASCIIString()
        + "?mode=ro&immutable=1")) {
      QuestGuideData.untouched(db, 0, 0);
    }
    Path scratch = Files.createTempDirectory(work, "guides-private-");
    Path file = scratch.resolve("fixture.db");
    try {
      try (var input = Files.newInputStream(seed)) {
        Files.copy(input, file);
      }
      run(file, root, List.of(args).subList(2, args.length));
    } finally {
      for (String suffix : List.of("", "-wal", "-shm", "-journal")) {
        Files.deleteIfExists(scratch.resolve("fixture.db" + suffix));
      }
      Files.deleteIfExists(scratch);
    }
  }

  private static void run(Path file, Path root, List<String> expected) throws Exception {
    System.setProperty("jfzr.db.path", file.toString());
    System.setProperty("jfzr.resource.root", root.toString());
    System.setProperty("jfzr.resourceRoot", root.toString());
    ServerConfig config = ServerConfig.load();
    check(Path.of(config.databasePath()).toRealPath().equals(file), "Wrong test database");
    Login first = visit(config, file, root, expected, null);
    Login reopened = visit(config, file, root, expected, first);
    check(Arrays.equals(first.body(), reopened.body()), "Reopened login frame changed");
    System.out.printf("guides=%d sessions=2 tracked=8 matches=%d history=0 awards=0%n",
        expected.size(), first.conditions().size());
  }

  private static Login visit(ServerConfig config, Path file, Path root, List<String> ids, Login first)
      throws Exception {
    var channel = new EmbeddedChannel();
    try (var game = GameContext.create(config); var view = game.database().open()) {
      boolean reopen = first != null;
      var goals = QuestGuideData.select(game, view, root, ids);
      check(List.copyOf(goals.keySet()).equals(ids), "Unsorted guide IDs");
      int expectedRows = reopen ? ids.size() : 0;
      QuestGuideData.untouched(view, reopen ? 1 : 0, expectedRows);
      var account = game.accounts().findOrCreate("GuideQA", UUID.randomUUID().toString());
      if (!reopen) {
        check(game.characters().create(account.id(), 0, "QGuide", 27) != null, "Role not created");
      }
      var role = game.characters().findByLoginAndName(account.login(), "QGuide");
      check(role != null && role.accountId() == account.id() && role.level() == 1, "Wrong initial owner");
      if (reopen) {
        check(role.id() == first.role() && role.accountId() == first.account(), "Different saved owner");
      }
      Session session = new Session("guide-qa", channel, Stage.GAME);
      session.account(account.login());
      session.accountId(account.id());
      session.selectCharacter(role);
      var conditions = reopen ? Map.copyOf(first.conditions()) : new TreeMap<String, byte[]>();
      var wire = new QuestGuideWire(channel, role, conditions);
      var visit = new Visit(game, view, session, new QuestSync(game), wire, goals, ids);
      registerAndCheckIssuer(visit, reopen);
      var notices = List.copyOf(ids.subList(1, 9));
      byte[] body;
      if (reopen) {
        body = wire.login(game, session, notices);
        visit.service().restore(session);
        wire.states(game, null, notices, true);
      } else {
        acceptAll(visit);
        body = wire.login(game, session, notices);
      }
      replay(visit, notices, reopen);
      QuestGuideData.persisted(game, view, role.id(), goals);
      QuestGuideData.inspect(file, view, account.id(), role.id(), goals);
      System.out.printf("guideSession=%s refusedNpc=1 replay=%d missingItems=6 foreignRefused=1 login=%d%n",
          reopen ? "reopened" : "initial", ids.size(), conditions.size());
      return new Login(role.id(), account.id(), body, Map.copyOf(conditions));
    } finally {
      channel.finishAndReleaseAll();
    }
  }

  private static void registerAndCheckIssuer(Visit v, boolean reopen) throws Exception {
    v.service().registerStageAvailable(v.session(), true);
    var listed = new ArrayList<String>();
    try (var sql = v.view().createStatement();
        var rows = sql.executeQuery("SELECT quest_id,state FROM character_quest ORDER BY quest_id")) {
      while (rows.next()) {
        String id = rows.getString(1);
        String expected = reopen && v.goals().containsKey(id) ? "ACCEPTED" : "AVAILABLE";
        check(expected.equals(rows.getString(2)), "Wrong registration state");
        listed.add(id);
      }
    }
    check(listed.containsAll(v.ids()) && listed.contains(QuestGuideData.NPC_CONTROL), "Missing issuer or guide");
    byte[] ids = String.join("\n", listed).getBytes(StandardCharsets.UTF_8);
    String hash = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(ids));
    System.out.printf("guideRegister=%s total=%d digest=%s%n", reopen ? "reopened" : "initial",
        listed.size(), hash);
    long version = number(v.view(), "PRAGMA data_version");
    check(!v.session().hasQuestNpc("PvpLobby_Board"), "Unexpected issuer");
    v.service().accept(v.session(), RoleListBuilder.wstr(QuestGuideData.NPC_CONTROL));
    v.wire().rejectedIssuer();
    check(number(v.view(), "PRAGMA data_version") == version, "Refused issuer changed persistence");
  }

  private static void acceptAll(Visit v) throws Exception {
    for (int i = 0; i < v.ids().size(); i++) {
      String id = v.ids().get(i);
      if (i == 8) {
        changeNotice(v, false);
      }
      var goal = v.goals().get(id);
      v.service().accept(v.session(), RoleListBuilder.wstr(id));
      v.wire().states(v.game(), goal, v.ids().subList(0, Math.min(8, i + 1)), i == 0);
      check("ACCEPTED".equals(v.game().quests().stateOf(v.session().characterId(), id)), "Not accepted");
      System.out.printf("guideId=%s objectives=%d stages=%d items=%d%n", id,
          goal.active().objectives().size(), goal.active().stages().size(), goal.items().size());
    }
    changeNotice(v, true);
  }

  private static void changeNotice(Visit v, boolean valid) throws Exception {
    String added = v.ids().get(8);
    String removed = v.ids().getFirst();
    String state = v.game().quests().stateOf(v.session().characterId(), added);
    check((valid ? "ACCEPTED" : "AVAILABLE").equals(state), "Unexpected notice candidate");
    byte[] request = new PacketWriter().u16(23000).u16(14652).u32(1).bytes(RoleListBuilder.wstr(added))
        .u16(58321).u16(14652).u32(1).bytes(RoleListBuilder.wstr(removed)).toByteArray();
    long version = number(v.view(), "PRAGMA data_version");
    v.service().updateNotice(v.session(), request);
    var expected = valid ? v.ids().subList(1, 9) : v.ids().subList(0, 8);
    v.wire().notice(expected, valid);
    check((number(v.view(), "PRAGMA data_version") != version) == valid, "Notice transaction mismatch");
    check(v.game().quests().snapshot(v.session().characterId()).notices().equals(expected), "Notice order");
    System.out.printf("guideNotice=%s changed=%s tracked=%d%n", state, valid, expected.size());
  }

  private static void replay(Visit v, List<String> notices, boolean reopen) throws Exception {
    long version = number(v.view(), "PRAGMA data_version");
    for (String id : v.ids()) {
      v.service().accept(v.session(), RoleListBuilder.wstr(id));
      v.wire().states(v.game(), null, notices, false);
      check(number(v.view(), "PRAGMA data_version") == version, "Replay wrote data, reopen=" + reopen);
    }
  }
}
