/* 【模块职责】验证 L054_PreCharSecondPwdRouteGuard 选角前 9 项白名单、撤销/未绑定/非法业务包拒绝边界，并复现当前主干 P12WaveRouter 丢弃选角前 0x9E2C 缺陷。
 * 【上游入口与下游输出】独立 main 入口调用 L054_PreCharSecondPwdRouteGuard 与临时隔离 SQLite 上的 P12WaveRouter，不触碰正式存档或网络端口。
 * 【线程模型与不变量】单 JVM 串行执行；测试结束后回收 P12 批处理引擎、关闭上下文并清理临时文件。
 * 【安全修改指南（供人类与轻量 AI 阅读）】调整选角前白名单或主干接线后重新编译并运行本类 main，核对胶囊断言与基线对照输出。
 */

package org.jfzr.redteam.fuzz;

import io.netty.channel.embedded.EmbeddedChannel;
import java.lang.reflect.Constructor;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import org.jfzr.config.ServerConfig;
import org.jfzr.data.Database;
import org.jfzr.feature.P12WaveRouter;
import org.jfzr.game.GameContext;
import org.jfzr.protocol.Packet;
import org.jfzr.redteam.guards.L054_PreCharSecondPwdRouteGuard;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

public final class L054_PreCharSecondPwdRouteTest {
  private static final int OP_P12_BUSINESS_A177 = 0xA177;
  private static final int OP_P12_BUSINESS_B13B = 0xB13B;
  private static final int OP_SELECT_PLAYER = 0x8CAF;

  private static final int[] PRE_CHAR_WHITELIST = {
    L054_PreCharSecondPwdRouteGuard.OP_CREATE_SECOND_PWD, // 0x22E7
    L054_PreCharSecondPwdRouteGuard.OP_DELETE_SECOND_PWD_RESET, // 0x3B22
    L054_PreCharSecondPwdRouteGuard.OP_RESET_SECOND_PWD, // 0x6995
    L054_PreCharSecondPwdRouteGuard.OP_CHANGE_SECOND_PWD, // 0x85BE
    L054_PreCharSecondPwdRouteGuard.OP_AUTH_SECOND_PWD, // 0x9E2C
    L054_PreCharSecondPwdRouteGuard.OP_DELETE_SECOND_PWD, // 0xD30B
    L054_PreCharSecondPwdRouteGuard.OP_SWAP_SELECT_SLOT, // 0x3E07
    L054_PreCharSecondPwdRouteGuard.OP_SORT_SELECT_SLOT, // 0xE411
    L054_PreCharSecondPwdRouteGuard.OP_CREATE_SECURITY_KB // 0x841D
  };

  private static final int[] BLOCKED_PRE_CHAR_OPCODES = {
    OP_P12_BUSINESS_A177,
    OP_P12_BUSINESS_B13B,
    OP_SELECT_PLAYER,
    0xDEDD,
    0x0C66,
    0xE61E,
    0x0000,
    -1,
    0x19E2C,
    0x1841D,
    Integer.MIN_VALUE,
    Integer.MAX_VALUE
  };

  private static final AtomicInteger CHECKS = new AtomicInteger();

  private L054_PreCharSecondPwdRouteTest() {}

  public static void main(String[] args) throws Exception {
    verifyWhitelistExactNineOpcodes();
    verifyPreCharacterAllowedAndBlocked();
    verifyAccountBindingAndFailClosedBoundaries();
    verifyBaselineP12WaveRouterDropsPreCharSecondPwd();
    System.out.println(
        "PASS: L054_PreCharSecondPwdRouteTest (checks=" + CHECKS.get() + ")");
  }

  private static void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("FAIL: " + message);
    }
    CHECKS.incrementAndGet();
  }

  private static Session makeSession(
      EmbeddedChannel channel, String id, long accountId, String account, int characterId) {
    Session session = new Session(id, channel, Stage.GAME);
    if (account != null && !account.isEmpty()) {
      session.account(account);
    }
    if (accountId > 0L) {
      session.accountId(accountId);
    }
    if (characterId != -1) {
      session.characterId(characterId);
    }
    return session;
  }

  private static void verifyWhitelistExactNineOpcodes() {
    check(L054_PreCharSecondPwdRouteGuard.OP_CREATE_SECOND_PWD == 0x22E7, "0x22E7 常量一致");
    check(L054_PreCharSecondPwdRouteGuard.OP_DELETE_SECOND_PWD_RESET == 0x3B22, "0x3B22 常量一致");
    check(L054_PreCharSecondPwdRouteGuard.OP_RESET_SECOND_PWD == 0x6995, "0x6995 常量一致");
    check(L054_PreCharSecondPwdRouteGuard.OP_CHANGE_SECOND_PWD == 0x85BE, "0x85BE 常量一致");
    check(L054_PreCharSecondPwdRouteGuard.OP_AUTH_SECOND_PWD == 0x9E2C, "0x9E2C 常量一致");
    check(L054_PreCharSecondPwdRouteGuard.OP_DELETE_SECOND_PWD == 0xD30B, "0xD30B 常量一致");
    check(L054_PreCharSecondPwdRouteGuard.OP_SWAP_SELECT_SLOT == 0x3E07, "0x3E07 常量一致");
    check(L054_PreCharSecondPwdRouteGuard.OP_SORT_SELECT_SLOT == 0xE411, "0xE411 常量一致");
    check(L054_PreCharSecondPwdRouteGuard.OP_CREATE_SECURITY_KB == 0x841D, "0x841D 常量一致");

    int allowedCount = 0;
    for (int opcode = 0; opcode <= 0xFFFF; opcode++) {
      if (L054_PreCharSecondPwdRouteGuard.isPreCharacterP12Allowed(opcode)) {
        allowedCount++;
      }
    }
    check(allowedCount == 9, "16 位操作码空间内选角前白名单必须严格等于 9 项，实际=" + allowedCount);

    for (int op : PRE_CHAR_WHITELIST) {
      check(
          L054_PreCharSecondPwdRouteGuard.isPreCharacterP12Allowed(op),
          "白名单必须放行 0x" + Integer.toHexString(op).toUpperCase());
    }
    for (int op : BLOCKED_PRE_CHAR_OPCODES) {
      check(
          !L054_PreCharSecondPwdRouteGuard.isPreCharacterP12Allowed(op),
          "非白名单操作码必须拒绝 0x" + Integer.toHexString(op).toUpperCase());
    }
  }

  private static void verifyPreCharacterAllowedAndBlocked() {
    EmbeddedChannel channel = new EmbeddedChannel();
    try {
      Session preCharNeg = makeSession(channel, "l054-pre-neg", 1001L, "l054_user", -1);
      Session preCharZero = makeSession(channel, "l054-pre-zero", 1002L, "l054_zero", 0);

      for (int op : PRE_CHAR_WHITELIST) {
        check(
            L054_PreCharSecondPwdRouteGuard.canEnterP12WaveRouter(preCharNeg, op),
            "characterId=-1 时胶囊必须放行 0x" + Integer.toHexString(op).toUpperCase());
        check(
            L054_PreCharSecondPwdRouteGuard.canEnterP12WaveRouter(preCharZero, op),
            "characterId=0 时胶囊必须放行 0x" + Integer.toHexString(op).toUpperCase());
      }
      for (int op : BLOCKED_PRE_CHAR_OPCODES) {
        check(
            !L054_PreCharSecondPwdRouteGuard.canEnterP12WaveRouter(preCharNeg, op),
            "characterId=-1 时胶囊必须拦截 0x" + Integer.toHexString(op).toUpperCase());
        check(
            !L054_PreCharSecondPwdRouteGuard.canEnterP12WaveRouter(preCharZero, op),
            "characterId=0 时胶囊必须拦截 0x" + Integer.toHexString(op).toUpperCase());
      }

      check(preCharNeg.characterId() == -1, "纯判定不得修改 characterId");
      check(!preCharNeg.secondPasswordAuthenticated(), "纯判定不得修改 secondPasswordAuthenticated");
      check(!preCharNeg.isRevoked(), "纯判定不得撤销会话");
    } finally {
      channel.finishAndReleaseAll();
    }
  }

  private static void verifyAccountBindingAndFailClosedBoundaries() {
    EmbeddedChannel channel = new EmbeddedChannel();
    try {
      Session idOnly = makeSession(channel, "l054-id-only", 2001L, "", -1);
      Session nameOnly = makeSession(channel, "l054-name-only", -1L, "l054_name_only", -1);
      Session postChar = makeSession(channel, "l054-post-char", 2002L, "l054_in_game", 88);
      Session unbound = makeSession(channel, "l054-unbound", -1L, "   ", -1);
      Session unboundWithChar = makeSession(channel, "l054-unbound-char", -1L, "", 88);
      Session revokedPreChar = makeSession(channel, "l054-revoked-pre", 2003L, "l054_rev1", -1);
      Session revokedPostChar = makeSession(channel, "l054-revoked-post", 2004L, "l054_rev2", 88);
      revokedPreChar.revoke();
      revokedPostChar.revoke();

      check(
          L054_PreCharSecondPwdRouteGuard.canEnterP12WaveRouter(idOnly, 0x9E2C)
              && L054_PreCharSecondPwdRouteGuard.canEnterP12WaveRouter(idOnly, 0x841D)
              && !L054_PreCharSecondPwdRouteGuard.canEnterP12WaveRouter(idOnly, OP_P12_BUSINESS_A177),
          "仅绑定 accountId>0 时应放行白名单并拒绝业务包");
      check(
          L054_PreCharSecondPwdRouteGuard.canEnterP12WaveRouter(nameOnly, 0x22E7)
              && L054_PreCharSecondPwdRouteGuard.canEnterP12WaveRouter(nameOnly, 0x3E07)
              && !L054_PreCharSecondPwdRouteGuard.canEnterP12WaveRouter(nameOnly, OP_SELECT_PLAYER),
          "仅绑定非空 account 时应放行白名单并拒绝选角包");
      check(
          L054_PreCharSecondPwdRouteGuard.canEnterP12WaveRouter(postChar, OP_P12_BUSINESS_A177)
              && L054_PreCharSecondPwdRouteGuard.canEnterP12WaveRouter(postChar, OP_P12_BUSINESS_B13B),
          "已选角活跃会话应放行常规 P12 业务包");

      for (int op : PRE_CHAR_WHITELIST) {
        check(!L054_PreCharSecondPwdRouteGuard.canEnterP12WaveRouter(null, op), "null 会话必须拒绝");
        check(!L054_PreCharSecondPwdRouteGuard.canEnterP12WaveRouter(unbound, op), "未绑定账号必须拒绝");
        check(
            !L054_PreCharSecondPwdRouteGuard.canEnterP12WaveRouter(unboundWithChar, op),
            "未绑定账号即使带 characterId 也必须拒绝");
        check(
            !L054_PreCharSecondPwdRouteGuard.canEnterP12WaveRouter(revokedPreChar, op),
            "已撤销选角前会话必须拒绝");
        check(
            !L054_PreCharSecondPwdRouteGuard.canEnterP12WaveRouter(revokedPostChar, op),
            "已撤销已选角会话必须拒绝");
      }
      check(
          !L054_PreCharSecondPwdRouteGuard.canEnterP12WaveRouter(
              revokedPostChar, OP_P12_BUSINESS_A177),
          "已撤销已选角会话不得进入常规业务路由");
    } finally {
      channel.finishAndReleaseAll();
    }
  }

  private static GameContext openIsolatedContext(Path dbPath, Database db) throws Exception {
    System.setProperty("jfzr.db.path", dbPath.toString());
    System.setProperty("jfzr.keepalive.enabled", "false");
    ServerConfig config = ServerConfig.load();
    Constructor<GameContext> ctor =
        GameContext.class.getDeclaredConstructor(ServerConfig.class, Database.class);
    ctor.setAccessible(true);
    return ctor.newInstance(config, db);
  }

  private static void verifyBaselineP12WaveRouterDropsPreCharSecondPwd() throws Exception {
    Path tempDir = Files.createTempDirectory("l054-prechar-route-");
    Path dbPath = tempDir.resolve("l054_baseline.db");
    Database db = new Database(dbPath.toString());
    EmbeddedChannel channel = new EmbeddedChannel();
    GameContext context = null;
    try {
      db.applySchema();
      context = openIsolatedContext(dbPath, db);
      Session preChar = makeSession(channel, "l054-baseline-pre", 3001L, "l054_baseline", -1);
      context.sessions().claimAccountOwnership(preChar);

      int[] baselineProbes = {
        L054_PreCharSecondPwdRouteGuard.OP_CREATE_SECURITY_KB, // 0x841D
        L054_PreCharSecondPwdRouteGuard.OP_AUTH_SECOND_PWD, // 0x9E2C
        L054_PreCharSecondPwdRouteGuard.OP_CREATE_SECOND_PWD, // 0x22E7
        L054_PreCharSecondPwdRouteGuard.OP_SWAP_SELECT_SLOT, // 0x3E07
        L054_PreCharSecondPwdRouteGuard.OP_SORT_SELECT_SLOT // 0xE411
      };
      for (int op : baselineProbes) {
        List<Packet> replies = new ArrayList<>();
        boolean dispatchHandled =
            P12WaveRouter.dispatch(db, preChar, new Packet(op, new byte[0]), replies::add);
        boolean tryHandleHandled =
            P12WaveRouter.tryHandle(context, preChar, new Packet(op, new byte[0]));
        boolean capsuleAllows =
            L054_PreCharSecondPwdRouteGuard.canEnterP12WaveRouter(preChar, op);
        System.out.printf(
            "[L054-BASELINE] op=0x%04X charId=%d tryHandle=%s dispatch=%s replies=%d capsule=%s%n",
            op, preChar.characterId(), tryHandleHandled, dispatchHandled, replies.size(), capsuleAllows);
        check(!tryHandleHandled, "基线 main@c76e293b7 tryHandle 应丢弃选角前 0x" + Integer.toHexString(op));
        check(!dispatchHandled, "基线 main@c76e293b7 dispatch 应丢弃选角前 0x" + Integer.toHexString(op));
        check(replies.isEmpty(), "基线 main@c76e293b7 选角前应为 0 回包 0x" + Integer.toHexString(op));
        check(capsuleAllows, "胶囊应对选角前合法包返回 true: 0x" + Integer.toHexString(op));
      }
    } finally {
      P12WaveRouter.shutdownBatchEngine(db);
      if (context != null) {
        context.close();
      }
      channel.finishAndReleaseAll();
      db.close();
      cleanupTempDir(tempDir);
    }
  }

  private static void cleanupTempDir(Path tempDir) {
    try (var walk = Files.walk(tempDir)) {
      walk.sorted((a, b) -> b.compareTo(a)).forEach(path -> {
        try {
          Files.deleteIfExists(path);
        } catch (Exception ignored) {
          // 临时测试目录尽力清理，避免掩盖主断言。
        }
      });
    } catch (Exception ignored) {
      // 临时测试目录尽力清理，避免掩盖主断言。
    }
  }
}
