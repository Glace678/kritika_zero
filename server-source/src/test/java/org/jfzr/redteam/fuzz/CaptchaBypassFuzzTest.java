/* 【模块职责】灰盒复现已配置二级密码账号未认证直发 OP_SELECT_PLAYER 绕过，并对 L054 门控胶囊做全量模糊与状态机断言。
 * 【上游入口与下游输出】在隔离临时 SQLite 上驱动真实 GameHandler、SessionValuesDao 与 L054_SecondPasswordGateGuard；输出 JSON 验证报告。
 * 【线程模型与不变量】单 JVM 嵌入式通道顺序执行；不触碰正式数据库、端口或任何存量业务源码。
 * 【安全修改指南（供人类与轻量 AI 阅读）】次日完成单行接线后，可将实弹绕过检测断言切换为接线后阻断回归断言。
 */

package org.jfzr.redteam.fuzz;

import io.netty.buffer.ByteBuf;
import io.netty.channel.embedded.EmbeddedChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.atomic.AtomicInteger;
import org.jfzr.config.ServerConfig;
import org.jfzr.data.Database;
import org.jfzr.data.dao.AccountDao;
import org.jfzr.data.dao.CharacterDao;
import org.jfzr.data.dao.SessionValuesDao;
import org.jfzr.feature.P12EventSessionService;
import org.jfzr.feature.P12WaveRouter;
import org.jfzr.game.GameContext;
import org.jfzr.handler.GameHandler;
import org.jfzr.protocol.FrameCodec;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.RoleListBuilder;
import org.jfzr.redteam.guards.L054_SecondPasswordGateGuard;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

public final class CaptchaBypassFuzzTest {
  private static final int OP_SELECT_PLAYER = L054_SecondPasswordGateGuard.OP_SELECT_PLAYER;
  private static final AtomicInteger CHECKS = new AtomicInteger();

  private CaptchaBypassFuzzTest() {}

  private static void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("FAIL: " + message);
    }
    CHECKS.incrementAndGet();
  }

  private static GameContext openTestContext(ServerConfig config, Database db) throws Exception {
    var ctor = GameContext.class.getDeclaredConstructor(ServerConfig.class, Database.class);
    ctor.setAccessible(true);
    return ctor.newInstance(config, db);
  }

  private static void bootstrapTables(Database db) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute(
          "CREATE TABLE IF NOT EXISTS account_secondary_password_state("
              + "account_id INTEGER PRIMARY KEY,"
              + "is_configured INTEGER NOT NULL DEFAULT 0 CHECK(is_configured IN(0,1)))");
      st.execute(
          "CREATE TABLE IF NOT EXISTS account_protocol_option("
              + "account_id INTEGER PRIMARY KEY,"
              + "json_value TEXT NOT NULL,"
              + "input_command_reset INTEGER NOT NULL DEFAULT 0,"
              + "source TEXT NOT NULL DEFAULT 'test',"
              + "updated_at TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS account_login_profile("
              + "account_id INTEGER PRIMARY KEY,"
              + "second_password_reset TEXT)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS ClassInfo("
              + "row_id INTEGER PRIMARY KEY, ClassType TEXT, Id TEXT, DefaultStage TEXT)");
      st.execute(
          "INSERT OR IGNORE INTO ClassInfo(ClassType, Id, DefaultStage)"
              + " VALUES ('11', 'WARRIOR', 'FixtureStage')");
      st.execute(
          "CREATE TABLE IF NOT EXISTS StageInfo("
              + "row_id INTEGER PRIMARY KEY, Id TEXT, src_file TEXT, StageType TEXT,"
              + " DefaultSector TEXT, ClearExp INTEGER, ClearGold INTEGER)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS Quest("
              + "row_id INTEGER PRIMARY KEY, Id TEXT, Category TEXT, src_file TEXT)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS gameplay_setting(key TEXT PRIMARY KEY, value TEXT)");
      st.execute(
          "INSERT OR IGNORE INTO gameplay_setting(key, value) VALUES ('default_village', 'FixtureVillage')");
      st.execute(
          "CREATE TABLE IF NOT EXISTS class_skill("
              + "class_code TEXT, skill_id TEXT, source TEXT, sort_idx INTEGER)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS Skill("
              + "Id TEXT, OwnerClassType TEXT, UsableClassTypeList TEXT,"
              + " SkillDetailInfo_MinLevelToLearn INTEGER)");
    }
  }

  private static void seedAccountRows(Database db, long accountId) throws Exception {
    try (Connection conn = db.open()) {
      try (PreparedStatement ps =
          conn.prepareStatement(
              "INSERT OR IGNORE INTO account_protocol_option(account_id,json_value,input_command_reset,source)"
                  + " VALUES(?, '{\"OP\":[{\"Name\":\"SecondPassword_NotUse\",\"Value\":\"true\"}]}', 0, 'test')")) {
        ps.setLong(1, accountId);
        ps.executeUpdate();
      }
      try (PreparedStatement ps =
          conn.prepareStatement(
              "INSERT OR IGNORE INTO account_login_profile(account_id, second_password_reset) VALUES(?, NULL)")) {
        ps.setLong(1, accountId);
        ps.executeUpdate();
      }
    }
  }

  private static List<Packet> drainPackets(EmbeddedChannel channel) {
    List<Packet> packets = new ArrayList<>();
    for (Object msg = channel.readOutbound(); msg != null; msg = channel.readOutbound()) {
      if (msg instanceof ByteBuf buf) {
        try {
          byte[] raw = new byte[buf.readableBytes()];
          buf.readBytes(raw);
          int offset = 0;
          while (offset < raw.length) {
            var verdict = FrameCodec.validate(raw, offset, raw.length - offset);
            check(verdict.ok(), "有效出站协议帧");
            int end = offset + verdict.header().totalLength();
            byte[] body = Arrays.copyOfRange(raw, offset + FrameCodec.HEADER_LEN, end);
            packets.add(new Packet(verdict.header().opcode(), body));
            offset = end;
          }
        } finally {
          buf.release();
        }
      }
    }
    return packets;
  }

  private static Map<String, Object> sendP12(
      GameHandler handler, EmbeddedChannel channel, Session session, int opcode, byte[] body) {
    drainPackets(channel);
    handler.onPacket(session, new Packet(opcode, body));
    List<Packet> replies = drainPackets(channel);
    var route = P12BinaryWireCodec.route(opcode);
    for (Packet reply : replies) {
      if (reply.opcode() == route.s2cOpcode()) {
        return P12BinaryWireCodec.decodeReply(route, reply.body());
      }
    }
    throw new AssertionError("未收到预期回包: c2s=0x" + Integer.toHexString(opcode));
  }

  private static Session bindSession(
      GameContext ctx, EmbeddedChannel channel, String id, long accountId, String login) {
    Session session = new Session(id, channel, Stage.GAME);
    session.account(login);
    session.accountId(accountId);
    ctx.sessions().add(session);
    ctx.sessions().claimAccountOwnership(session);
    return session;
  }

  private static void verifyUnpatchedBypassReproduction(
      GameContext ctx,
      GameHandler handler,
      SessionValuesDao dao,
      long accountId,
      String login,
      CharacterDao.Character targetChar) {
    EmbeddedChannel channel = new EmbeddedChannel();
    try {
      Session session = bindSession(ctx, channel, "l054-exploit-repro", accountId, login);
      Map<String, Object> createReply =
          sendP12(
              handler,
              channel,
              session,
              P12EventSessionService.OP_CREATE_SECOND_PWD,
              RoleListBuilder.wstr("246810"));
      check(((Number) createReply.get("Result")).intValue() == 0, "二级密码创建成功");

      int state = dao.secondPasswordState(accountId);
      boolean spConfigured = L054_SecondPasswordGateGuard.isSecondPasswordConfigured(state);
      boolean beforeAuth = session.secondPasswordAuthenticated();
      int beforeCharId = session.characterId();
      check(spConfigured, "账号已配置二级密码 (state == 0)");
      check(!beforeAuth, "选角前未认证 (beforeAuth == false)");
      check(beforeCharId == -1, "选角前未绑定角色 (beforeCharId == -1)");

      // 实弹复现：未发送 OP_AUTH_SECOND_PWD，直发 OP_SELECT_PLAYER(0x8CAF)
      handler.onPacket(session, new Packet(OP_SELECT_PLAYER, RoleListBuilder.wstr(targetChar.name())));
      int afterSelectCharId = session.characterId();
      boolean afterAuth = session.secondPasswordAuthenticated();
      check(afterSelectCharId == targetChar.id(), "未接线基线下直发 OP_SELECT_PLAYER 绕过选角成功绑定角色");
      check(!afterAuth, "绕过选角后 secondPasswordAuthenticated 仍为 false");
      System.out.println(
          "L054_PROBE spConfigured="
              + spConfigured
              + " beforeAuth="
              + beforeAuth
              + " beforeCharId="
              + beforeCharId
              + " afterSelectCharId="
              + afterSelectCharId
              + " afterAuth="
              + afterAuth);
    } finally {
      channel.finishAndReleaseAll();
    }
  }

  private static void verifyGuardBlocksFuzzedOpcodesAndSelect(
      GameContext ctx,
      GameHandler handler,
      SessionValuesDao dao,
      long accountId,
      String login,
      CharacterDao.Character targetChar) {
    EmbeddedChannel channel = new EmbeddedChannel();
    try {
      Session session = bindSession(ctx, channel, "l054-guard-fuzz", accountId, login);
      int state = dao.secondPasswordState(accountId);
      check(state == SessionValuesDao.SECOND_PASSWORD_STATE_CONFIGURED, "处于已配置二级密码状态");
      check(!session.secondPasswordAuthenticated(), "新会话未认证");

      // 门控拦截直发 OP_SELECT_PLAYER
      boolean selectAllowed =
          L054_SecondPasswordGateGuard.requireAuthenticatedForSelect(session, state);
      check(!selectAllowed, "胶囊必须 100% 阻断未认证选角");
      if (selectAllowed) {
        handler.onPacket(
            session, new Packet(OP_SELECT_PLAYER, RoleListBuilder.wstr(targetChar.name())));
      }
      check(session.characterId() == -1, "被胶囊阻断后 characterId 保持 -1");

      // 确定性 16-bit 模糊扫描：2048 个随机 Opcode + 关键业务 Opcode
      Random rng = new Random(0x4C303534L);
      int blockedCount = 0;
      for (int i = 0; i < 2048; i++) {
        int opcode = rng.nextInt(0x10000);
        boolean expected =
            L054_SecondPasswordGateGuard.isWhitelistedPreSecondPasswordOpcode(opcode);
        boolean actual =
            L054_SecondPasswordGateGuard.allowPacketBeforeSecondPassword(session, state, opcode);
        check(actual == expected, "模糊矩阵 Opcode=0x" + Integer.toHexString(opcode) + " 判定一致");
        if (!actual) {
          blockedCount++;
        }
      }
      check(blockedCount > 2000, "非白名单模糊业务包被 100% 阻断");
    } finally {
      channel.finishAndReleaseAll();
    }
  }

  private static void verifyAuthPassAndResetRelock(
      GameContext ctx,
      GameHandler handler,
      SessionValuesDao dao,
      long accountId,
      String login,
      CharacterDao.Character targetChar) {
    EmbeddedChannel channel = new EmbeddedChannel();
    try {
      Session session = bindSession(ctx, channel, "l054-auth-lifecycle", accountId, login);
      int state = dao.secondPasswordState(accountId);

      // 1. 认证通过后 100% 放行选角与业务包
      Map<String, Object> authOk =
          sendP12(
              handler,
              channel,
              session,
              P12EventSessionService.OP_AUTH_SECOND_PWD,
              RoleListBuilder.wstr("246810"));
      check(((Number) authOk.get("Result")).intValue() == 0, "OP_AUTH_SECOND_PWD 认证成功");
      check(session.secondPasswordAuthenticated(), "认证后 secondPasswordAuthenticated == true");
      check(
          L054_SecondPasswordGateGuard.requireAuthenticatedForSelect(session, state),
          "认证后胶囊放行选角");
      check(
          L054_SecondPasswordGateGuard.allowPacketBeforeSecondPassword(
              session, state, OP_SELECT_PLAYER),
          "认证后胶囊放行 OP_SELECT_PLAYER");
      handler.onPacket(session, new Packet(OP_SELECT_PLAYER, RoleListBuilder.wstr(targetChar.name())));
      check(session.characterId() == targetChar.id(), "认证后选角正常绑定角色");

      // 2. 改密后会话标志复位 -> 必须再次阻断，直到用新密码重新认证
      byte[] changeBody =
          new PacketWriter()
              .bytes(RoleListBuilder.wstr("246810"))
              .bytes(RoleListBuilder.wstr("654321"))
              .toByteArray();
      Map<String, Object> changeOk =
          sendP12(
              handler, channel, session, P12EventSessionService.OP_CHANGE_SECOND_PWD, changeBody);
      check(((Number) changeOk.get("Result")).intValue() == 0, "OP_CHANGE_SECOND_PWD 改密成功");
      session.secondPasswordAuthenticated(false);
      check(
          !L054_SecondPasswordGateGuard.requireAuthenticatedForSelect(
              session, dao.secondPasswordState(accountId)),
          "改密重置标志后胶囊必须再次阻断选角");

      Map<String, Object> reAuthOk =
          sendP12(
              handler,
              channel,
              session,
              P12EventSessionService.OP_AUTH_SECOND_PWD,
              RoleListBuilder.wstr("654321"));
      check(((Number) reAuthOk.get("Result")).intValue() == 0, "新密码重新认证成功");
      check(session.secondPasswordAuthenticated(), "新密码认证后恢复放行标志");

      // 3. 删密 -> 自动清空认证标志且状态转为未配置(3) -> 重新创建后再次阻断
      Map<String, Object> deleteOk =
          sendP12(
              handler,
              channel,
              session,
              P12EventSessionService.OP_DELETE_SECOND_PWD,
              RoleListBuilder.wstr("654321"));
      check(((Number) deleteOk.get("Result")).intValue() == 0, "OP_DELETE_SECOND_PWD 删密成功");
      check(!session.secondPasswordAuthenticated(), "删密后 secondPasswordAuthenticated 自动置 false");
      check(
          dao.secondPasswordState(accountId) == SessionValuesDao.SECOND_PASSWORD_STATE_NOT_CONFIGURED,
          "删密后账号状态回到未配置(3)");
      check(
          L054_SecondPasswordGateGuard.requireAuthenticatedForSelect(
              session, dao.secondPasswordState(accountId)),
          "删密后未配置账号零误杀");

      Map<String, Object> recreateOk =
          sendP12(
              handler,
              channel,
              session,
              P12EventSessionService.OP_CREATE_SECOND_PWD,
              RoleListBuilder.wstr("135790"));
      check(((Number) recreateOk.get("Result")).intValue() == 0, "重新设置二级密码成功");
      check(
          !L054_SecondPasswordGateGuard.requireAuthenticatedForSelect(
              session, dao.secondPasswordState(accountId)),
          "重新设置二级密码且未认证时胶囊立即重新阻断");

      // 4. 登出 (OP_LOGOFF) -> 自动清空认证标志 -> 胶囊再次阻断
      Map<String, Object> authBeforeLogoff =
          sendP12(
              handler,
              channel,
              session,
              P12EventSessionService.OP_AUTH_SECOND_PWD,
              RoleListBuilder.wstr("135790"));
      check(((Number) authBeforeLogoff.get("Result")).intValue() == 0, "登出前认证成功");
      handler.onPacket(session, new Packet(P12EventSessionService.OP_LOGOFF, new byte[0]));
      check(!session.secondPasswordAuthenticated(), "OP_LOGOFF 必须清空 secondPasswordAuthenticated");
      check(
          !L054_SecondPasswordGateGuard.requireAuthenticatedForSelect(
              session, dao.secondPasswordState(accountId)),
          "登出重置标志后胶囊必须再次阻断选角");
    } finally {
      channel.finishAndReleaseAll();
    }
  }

  private static void verifyUnconfiguredAccountZeroFalsePositive(
      GameContext ctx,
      GameHandler handler,
      SessionValuesDao dao,
      long accountId,
      String login,
      CharacterDao.Character targetChar) {
    EmbeddedChannel channel = new EmbeddedChannel();
    try {
      Session session = bindSession(ctx, channel, "l054-unconfigured", accountId, login);
      int state = dao.secondPasswordState(accountId);
      check(
          state == SessionValuesDao.SECOND_PASSWORD_STATE_NOT_CONFIGURED,
          "未配置账号状态为 SECOND_PASSWORD_STATE_NOT_CONFIGURED(3)");
      check(!session.secondPasswordAuthenticated(), "未配置账号会话认证态为 false");
      check(
          L054_SecondPasswordGateGuard.requireAuthenticatedForSelect(session, state),
          "未配置账号选角零误杀");
      check(
          L054_SecondPasswordGateGuard.allowPacketBeforeSecondPassword(
              session, state, OP_SELECT_PLAYER),
          "未配置账号放行 OP_SELECT_PLAYER");
      handler.onPacket(session, new Packet(OP_SELECT_PLAYER, RoleListBuilder.wstr(targetChar.name())));
      check(session.characterId() == targetChar.id(), "未配置账号正常选角进入游戏零阻碍");
    } finally {
      channel.finishAndReleaseAll();
    }
  }

  public static void main(String[] args) throws Exception {
    Path tempDir = Files.createTempDirectory("l054-bypass-fuzz-");
    Path dbPath = tempDir.resolve("l054-fuzz.db");
    Path resRoot = Path.of("resource-minimal").toAbsolutePath();
    System.setProperty("jfzr.db.path", dbPath.toString());
    System.setProperty("jfzr.resource.root", resRoot.toString());
    System.setProperty("jfzr.keepalive.enabled", "false");
    ServerConfig config = ServerConfig.load();
    try (Database db = new Database(dbPath.toString(), config.soloBalance())) {
      db.applySchema();
      bootstrapTables(db);
      try (GameContext ctx = openTestContext(config, db)) {
        AccountDao accountDao = new AccountDao(db);
        var accConfigured = accountDao.findOrCreate("l054_acc_cfg", "");
        var accPlain = accountDao.findOrCreate("l054_acc_plain", "");
        seedAccountRows(db, accConfigured.id());
        seedAccountRows(db, accPlain.id());

        CharacterDao charDao = new CharacterDao(db);
        CharacterDao.Character cfgHero = charDao.create(accConfigured.id(), 0, "L054CfgHero", 11);
        CharacterDao.Character plainHero = charDao.create(accPlain.id(), 0, "L054PlainHero", 11);
        check(cfgHero.id() > 0 && plainHero.id() > 0, "靶场测试角色创建成功");

        SessionValuesDao dao = new SessionValuesDao(db);
        GameHandler handler = new GameHandler(ctx);
        try {
          verifyUnpatchedBypassReproduction(
              ctx, handler, dao, accConfigured.id(), accConfigured.login(), cfgHero);
          verifyGuardBlocksFuzzedOpcodesAndSelect(
              ctx, handler, dao, accConfigured.id(), accConfigured.login(), cfgHero);
          verifyAuthPassAndResetRelock(
              ctx, handler, dao, accConfigured.id(), accConfigured.login(), cfgHero);
          verifyUnconfiguredAccountZeroFalsePositive(
              ctx, handler, dao, accPlain.id(), accPlain.login(), plainHero);
          P12WaveRouter.flushBatchEngine(db);
        } finally {
          P12WaveRouter.shutdownBatchEngine(db);
        }
      }
    } finally {
      Files.deleteIfExists(dbPath);
      Files.deleteIfExists(Path.of(dbPath + "-wal"));
      Files.deleteIfExists(Path.of(dbPath + "-shm"));
      Files.deleteIfExists(tempDir);
    }
    System.out.println(
        "{\"suite\":\"CaptchaBypassFuzzTest\",\"assertions\":"
            + CHECKS.get()
            + ",\"status\":\"PASS\"}");
  }
}
