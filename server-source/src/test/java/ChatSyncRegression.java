// 【模块职责】回归验证 ChatSync.route 仅单次调用 FairPlay 协议检测、超长文本触发 PHASE 与城镇场景守卫。
// 【上游入口与下游输出】使用独立临时 SQLite 与 EmbeddedChannel 驱动 ChatSync.sendChat，校验 FairPlayReportBridge.lastSignal 与 isHighRisk。
// 【线程模型与不变量】主线程同步运行并在每项测试结束清理 FairPlayReportBridge 会话状态与 EmbeddedChannel，不接触真实数据库。
// 【安全修改指南（供人类与轻量 AI 阅读）】优先通过 FairPlayReportBridge 公开接口验证单倍突发配额与 PHASE 契约，不放宽生产类可见性。

import io.netty.channel.embedded.EmbeddedChannel;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import org.jfzr.data.Database;
import org.jfzr.economy.ChatSync;
import org.jfzr.economy.ChatSync.Channel;
import org.jfzr.economy.ChatSync.ChatRequest;
import org.jfzr.economy.ChatSync.Status;
import org.jfzr.fairplay.EconomyAndProtocolValidator.Scene;
import org.jfzr.fairplay.FairPlayReportBridge;
import org.jfzr.fairplay.Signal;
import org.jfzr.session.Session;
import org.jfzr.session.SessionManager;
import org.jfzr.session.Stage;

public final class ChatSyncRegression {
  private static int passed;

  private static void check(boolean cond, String label) {
    if (!cond) {
      throw new AssertionError("断言失败: " + label);
    }
    passed++;
  }

  private static void insertPlayer(Database db, int id, String login, String charName)
      throws Exception {
    try (Connection conn = db.open();
        PreparedStatement acc =
            conn.prepareStatement(
                "INSERT INTO account(id,login,password_hash,publisher) VALUES(?,?,'h','t')");
        PreparedStatement ch =
            conn.prepareStatement(
                "INSERT INTO game_character(id,account_id,slot_index,name,class_id,level) VALUES(?,?,0,?,1,20)")) {
      acc.setInt(1, id);
      acc.setString(2, login);
      acc.executeUpdate();
      ch.setInt(1, id);
      ch.setInt(2, id);
      ch.setString(3, charName);
      ch.executeUpdate();
    }
  }

  private static Session makeSession(String id, int charId, String account, boolean villageEntry) {
    var ch = new EmbeddedChannel();
    var s = new Session(id, ch, Stage.GAME);
    s.account(account);
    s.characterId(charId);
    s.playerSerial(2000 + charId);
    s.villageEntry(villageEntry);
    s.currentStage("TownA");
    s.combatSector("S1");
    return s;
  }

  private static void cleanup(Session... sessions) {
    for (Session s : sessions) {
      if (s == null) {
        continue;
      }
      FairPlayReportBridge.clear(s);
      ((EmbeddedChannel) s.channel()).finishAndReleaseAll();
    }
  }

  private static void testSingleCountAndBurstQuota(Database db) {
    Session sender = makeSession("chat-fp-burst-1", 1, "burst_acc", true);
    try {
      SessionManager sm = new SessionManager();
      sm.add(sender);
      var first =
          ChatSync.sendChat(
              db,
              sm,
              sender,
              new ChatRequest(Channel.GLOBAL, "", "hello fairplay", ""),
              (peer, ch, name, text, design) -> {});
      check(first.status() == Status.OK, "第 1 条普通聊天应返回 OK");
      check(
          FairPlayReportBridge.lastSignal(sender) == Signal.OK,
          "第 1 条普通聊天后 FairPlay lastSignal 应为 OK");
      check(
          !FairPlayReportBridge.isHighRisk(sender),
          "第 1 条普通聊天后 FairPlay isHighRisk 应为 false");

      // 连续发送至第 57 次（原双倍扣减复现故障点）及第 80 次以内均不得提前触发 RATE 违规。
      for (int i = 2; i <= 80; i++) {
        var res =
            ChatSync.sendChat(
                db,
                sm,
                sender,
                new ChatRequest(Channel.GLOBAL, "", "burst-" + i, ""),
                (peer, ch, name, text, design) -> {});
        check(
            res.status() == Status.OK || res.status() == Status.RATE_LIMITED,
            "第 " + i + " 条普通聊天应返回 OK 或 RATE_LIMITED, got=" + res.status());
        if (i == 57 || i == 80) {
          check(
              FairPlayReportBridge.lastSignal(sender) == Signal.OK,
              "第 " + i + " 条普通聊天不得因双倍扣减提前触发 RATE 告警, got=" + FairPlayReportBridge.lastSignal(sender));
          check(
              !FairPlayReportBridge.isHighRisk(sender),
              "第 " + i + " 条普通聊天后 isHighRisk 仍应为 false");
        }
      }

      // 继续高速突发超出 80 令牌配额后应正常触发 RATE 信号，证明 FairPlay 观测仍保持生效。
      boolean rateTriggered = false;
      for (int i = 81; i <= 250; i++) {
        ChatSync.sendChat(
            db,
            sm,
            sender,
            new ChatRequest(Channel.GLOBAL, "", "overflow-" + i, ""),
            (peer, ch, name, text, design) -> {});
        if (FairPlayReportBridge.lastSignal(sender).kind() == Signal.Kind.RATE) {
          rateTriggered = true;
          break;
        }
      }
      check(rateTriggered, "超出 80 突发配额后仍应触发 FairPlay RATE 信号");
      check(FairPlayReportBridge.isHighRisk(sender), "触发 RATE 后 isHighRisk 应为 true");
    } finally {
      cleanup(sender);
    }
  }

  private static void testOversizedRawLengthTriggersPhase(Database db) {
    Session sender = makeSession("chat-fp-phase-2", 2, "phase_acc", true);
    try {
      SessionManager sm = new SessionManager();
      sm.add(sender);
      String oversized = "a".repeat(500);
      var res =
          ChatSync.sendChat(
              db,
              sm,
              sender,
              new ChatRequest(Channel.GLOBAL, "", oversized, ""),
              (peer, ch, name, text, design) -> {});
      check(res.status() == Status.INVALID_TEXT, "超长原始文本应返回 INVALID_TEXT, got=" + res.status());
      Signal sig = FairPlayReportBridge.lastSignal(sender);
      check(sig.kind() == Signal.Kind.PHASE, "超长原始文本应触发 PHASE 信号, got=" + sig);
      check(FairPlayReportBridge.isHighRisk(sender), "触发 PHASE 信号后 isHighRisk 应为 true");
    } finally {
      cleanup(sender);
    }
  }

  private static void testTownSceneGuard() throws Exception {
    Session townWithResidualStage = makeSession("chat-fp-town-3", 3, "town_acc", true);
    Session stageSession = makeSession("chat-fp-stage-4", 4, "stage_acc", false);
    try {
      check(
          townWithResidualStage.villageEntry() && townWithResidualStage.stageRoom() != null,
          "前置条件：城镇会话 villageEntry=true 且存在非空 stageRoom");
      check(
          !stageSession.villageEntry() && stageSession.stageRoom() != null,
          "前置条件：副本会话 villageEntry=false 且存在非空 stageRoom");

      Method resolveScene = ChatSync.class.getDeclaredMethod("resolveScene", Session.class);
      resolveScene.setAccessible(true);
      Scene townScene = (Scene) resolveScene.invoke(null, townWithResidualStage);
      Scene stageScene = (Scene) resolveScene.invoke(null, stageSession);
      check(townScene == Scene.TOWN, "villageEntry=true 且 stageRoom!=null 时场景应为 Scene.TOWN, got=" + townScene);
      check(stageScene == Scene.STAGE, "villageEntry=false 且 stageRoom!=null 时场景应为 Scene.STAGE, got=" + stageScene);
    } finally {
      cleanup(townWithResidualStage, stageSession);
    }
  }

  public static void main(String[] args) throws Exception {
    Path tmpDir = Files.createTempDirectory("chat-sync-regression-");
    Path dbPath = tmpDir.resolve("chat-sync.db");
    try (Database db = new Database(dbPath.toString())) {
      db.applySchema();
      insertPlayer(db, 1, "burst_acc", "BurstHero");
      insertPlayer(db, 2, "phase_acc", "PhaseHero");
      testSingleCountAndBurstQuota(db);
      testOversizedRawLengthTriggersPhase(db);
      testTownSceneGuard();
    } finally {
      Files.deleteIfExists(dbPath);
      Files.deleteIfExists(tmpDir);
    }
    System.out.println("PASS: ChatSyncRegression assertions=" + passed);
  }
}
