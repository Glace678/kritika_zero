// 【模块职责】负责自有网关阶段的连接接入和登录分派。
// 【上游入口与下游输出】网络层传入会话及已解析数据，网关登记登录成员并交接阶段。
// 【线程模型与不变量】事件循环按连接顺序运行，阶段和成员状态须一致。
// 【安全修改指南（供人类与轻量 AI 阅读）】仅用自有隔离客户端复验正常登录和会话释放。
package org.jfzr.handler;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.LocalDateTime;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.regex.Pattern;
import javax.crypto.SecretKeyFactory;
import javax.crypto.spec.PBEKeySpec;
import org.jfzr.data.Database;
import org.jfzr.feature.FeatureConfig;
import org.jfzr.feature.FeatureDb;
import org.jfzr.feature.FeaturePackets;
import org.jfzr.game.GameContext;
import org.jfzr.launcher.LauncherApi;
import org.jfzr.protocol.ClientLogon;
import org.jfzr.protocol.GameBatch;
import org.jfzr.protocol.LoginBusinessFrames;
import org.jfzr.protocol.Packet;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;
import org.jfzr.util.Hex;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class GatewayHandler implements StageHandler.RawObserver, StageHandler.DisconnectObserver {
  private static final Logger log = LoggerFactory.getLogger(GatewayHandler.class);
  public static final String ALLOW_TEST_AUTO_CREATE_PROP = "jfzr.auth.allowTestAutoCreate";
  private static final int PBKDF2_ITERATIONS = 210_000;
  private static final int PBKDF2_BITS = 256;
  private static final int SALT_BYTES = 16;
  private static final int MIN_PASSWORD_LEN = 6;
  private static final int MAX_PASSWORD_LEN = 128;
  private static final Pattern ACCOUNT_PATTERN = Pattern.compile("^[A-Za-z0-9_.-]{3,64}$");
  private static final SecureRandom SECURE_RANDOM = new SecureRandom();
  private static final int OP_LOGON = 28971;
  private static final int OP_LOGON_RESULT = 22454;
  private final GameContext ctx;
  private final LoginBusinessFrames loginFrames;

  public GatewayHandler(GameContext inputCtx) {
    this.ctx = inputCtx;
    this.loginFrames = inputCtx.loginFrames();
  }

  @Override
  public Stage stage() {
    return Stage.GATEWAY;
  }

  @Override
  public void onConnect(Session clientSession) {
    log.info(
        "[Gateway] \u5ba2\u6237\u7aef\u63a5\u5165 {} \u2014\u2014"
            + " \u7acb\u5373\u660e\u6587\u4e0b\u53d1 WhoAreYou",
        clientSession.remote());
    this.ctx.sendWhoAreYou(clientSession, 1);
  }

  @Override
  public void onRawData(Session clientSession, byte[] payload, int onRawDataIndex) {
    log.info("[Gateway] \u539f\u59cb {} \u5b57\u8282: {}", onRawDataIndex, "[omitted]");
  }

  @Override
  public void onPacket(Session clientSession, Packet packet) {
    try (GameBatch.Scope scope = GameBatch.forSession(this.ctx, clientSession)) {
      this.handlePacket(clientSession, packet);
    }
  }

  private void handlePacket(Session clientSession, Packet packet) {
    if (!clientSession.keepAliveStarted()) {
      clientSession.keepAliveStarted(true);
      this.ctx.startKeepAlive(clientSession);
      log.info(
          "[Gateway] 收到首个上行帧 op=0x{} —— 启动保活（{}s）",
          Integer.toHexString(packet.opcode()).toUpperCase(),
          this.ctx.config().keepAliveSec());
    }

    switch (packet.opcode()) {
      case 2151:
        this.onAccountOption(clientSession, packet);
        break;
      case 4761:
        this.onRequestSwitchChannel(clientSession, packet);
        break;
      case 10444:
        this.onKnownNoReply(clientSession, packet);
        break;
      case 33002:
        try {
          this.ctx.sendPacket(
              clientSession, this.loginFrames.requestedAccountOption(clientSession, packet));
        } catch (IllegalArgumentException rejected) {
          log.debug("[Gateway] Invalid account option query len={}", packet.bodyLength());
        }
        break;
      case 28971:
        this.handleLogOn(clientSession, packet);
        break;
      case 32119:
        if (FeatureConfig.GATEWAY_CASH_REPLY) {
          this.onRequestCashInfoGateway(clientSession);
        } else {
          this.onKnownNoReply(clientSession, packet);
        }
        break;
      case 38875:
        this.loginFrames.clearInputCommandReset(clientSession, packet);
        break;
      case 58185:
        log.info("[Gateway] 客户端请求关闭（0xE349 ShutDown）—— 会话正常收尾");
        clientSession.shutdownRequested(true);
        break;
      case 63239:
        this.onRequestChannelList(clientSession, packet);
        break;
      case 63849:
        try {
          this.loginFrames.updateAccountOption(clientSession, packet);
        } catch (IllegalArgumentException rejected) {
          log.debug("[Gateway] Invalid account option update len={}", packet.bodyLength());
        }
        break;
      default:
        this.ctx.recordUnhandledOpcode(packet.opcode());
        log.info(
            "[Gateway] \u672a\u5b9e\u73b0 op=0x{} body={}",
            Integer.toHexString(packet.opcode()).toUpperCase(),
            Hex.toHex(packet.body()));
    }
  }

  private void handleLogOn(Session clientSession, Packet packet) {
    try {
      ClientLogon clientLogon = ClientLogon.read(packet);
      String account = clientLogon.account() == null ? "" : clientLogon.account();
      String loginKey = clientLogon.loginKey() == null ? "" : clientLogon.loginKey().replace("\u0000", "");
      if (!isValidAccountName(account) || loginKey.isEmpty()) {
        rejectLogOn(clientSession, account, "invalid account or empty credential");
        return;
      }
      if (!LauncherApi.acceptNativeLogon(account, loginKey, false)) {
        rejectLogOn(clientSession, account, "missing/expired launcher authorization");
        return;
      }
      long accountId = resolveAuthenticatedAccountId(account, loginKey);
      if (accountId <= 0L) {
        rejectLogOn(clientSession, account, "invalid credentials or unknown account");
        return;
      }
      String remoteIp = extractRemoteIp(clientSession);
      var activeBan =
          org.jfzr.fairplay.FairPlayBanStore.activeBan(this.ctx.database(), account, accountId, remoteIp);
      if (activeBan != null) {
        log.warn(
            "[FairPlay] rejected suspended login account={} ip={} banId={} reason={}",
            account,
            remoteIp,
            activeBan.get("id"),
            activeBan.get("reason"));
        closeChannelQuietly(clientSession);
        return;
      }
      clientSession.account(account);
      clientSession.accountId(accountId);
      log.info("[Gateway] ★ LogOn: account='{}' accountId={} credential=redacted", account, accountId);
      this.ctx.observeReturneeLogin(clientSession);
      if (this.ctx.config().loginBatchReplayEnabled()) {
        this.replayLoginBatch(clientSession);
        publishLoginMembership(clientSession, account);
      } else {
        log.info("[Gateway] 响应模式（loginbatch.replay.enabled=false）—— 不回放登录批，等待客户端自主推进");
      }
    } catch (RuntimeException failure) {
      log.warn("[Gateway] LogOn 解析失败: {}", failure.toString());
      closeChannelQuietly(clientSession);
    }
  }

  private long resolveAuthenticatedAccountId(String account, String loginKey) {
    if (Boolean.getBoolean("jfzr.launcher.enabled")) {
      return lookupExistingAccountId(this.ctx.database(), account);
    }
    return authenticateOrCreateAccount(this.ctx.database(), account, loginKey);
  }

  private void publishLoginMembership(Session clientSession, String accountName) {
    try {
      long identifier = resolveSessionAccountId(clientSession, accountName);
      if (identifier <= 0L) {
        log.warn("[Gateway] 0x4637 跳过：未找到已验证账号 account={}", accountName);
        return;
      }
      FeatureDb.Vip currentVip = new FeatureDb(this.ctx.database()).vip(identifier);
      LocalDateTime localDateTime =
          FeaturePackets.parseExpire(
              org.jfzr.balance.SoloQuality.effectiveMembership(
                  this.ctx.database(), identifier, currentVip.membershipExpire()));
      boolean localEnabled = localDateTime != null && localDateTime.isAfter(LocalDateTime.now());
      byte[] membership = FeaturePackets.membership(0, localEnabled, localDateTime);
      this.ctx.sendPacket(clientSession, new Packet(17975, membership));
      log.info(
          "[vip] \u26050x4637 \u5df2\u4e0b\u53d1 active={} \u5230\u671f={} ({}B)",
          new Object[] {localEnabled, localDateTime, membership.length});
      FeatureDb featureDb = new FeatureDb(this.ctx.database());
      int cashPoint = featureDb.cashPoint(identifier);
      int boundCashPoint = featureDb.boundCashPoint(identifier);
      this.ctx.sendPacket(
          clientSession, new Packet(61256, FeaturePackets.cashInfo(cashPoint, boundCashPoint)));
      log.info(
          "[shop] \u26050xEF48 \u767b\u5f55\u671f\u4e0b\u53d1 \u70b9\u5238={}"
              + " \u7ed1\u5b9a\u70b9\u5238={}",
          cashPoint,
          boundCashPoint);
    } catch (RuntimeException runtimeException) {
      log.warn("[Gateway] 0x4637 \u4e0b\u53d1\u5931\u8d25: {}", runtimeException.getMessage());
    }
  }

  private void replayLoginBatch(Session clientSession) {
    List entries = this.ctx.config().replyIndices();
    if (entries.isEmpty()) {
      log.info(
          "[Gateway] loginbatch.reply.indices \u4e3a\u7a7a \u2014\u2014 \u4e0d\u4f5c\u5e94\u7b54");
    } else {
      int number = 0;

      for (int currentNumber : (java.lang.Iterable<Integer>) (java.lang.Iterable<?>) (entries)) {
        Packet packet = this.loginFrames.byIndex(clientSession, currentNumber);
        this.ctx.sendPacket(clientSession, packet);
        log.info(
            "[Gateway]   \u4e1a\u52a1\u5e94\u7b54 #{} op=0x{} ({}B)",
            new Object[] {
              currentNumber, Integer.toHexString(packet.opcode()), packet.body().length
            });
        number++;
      }

      log.info(
          "[Gateway] LogOn \u5e94\u7b54\u5b8c\u6210\uff1a{} \u5e27\uff08indices={}\uff09",
          number,
          entries);
      clientSession.loginBatchSent(true);
    }
  }

  private void onRequestChannelList(Session clientSession, Packet packet) {
    log.info(
        "[Gateway] RequestChannelList \u6536\u5230 body={} \u2192 \u56de AccountOption +"
            + " ChannelList",
        Hex.toHex(packet.body()));
    if (!clientSession.accountOptionSent()) {
      Packet currentPacket = this.loginFrames.byOpcode(clientSession, 2151);
      this.ctx.sendPacket(clientSession, currentPacket);
      clientSession.accountOptionSent(true);
      log.info(
          "[Gateway]   \u5148\u53d1 #15 AccountOption op=0x0867 ({}B)",
          currentPacket.body().length);
    } else {
      log.info("[Gateway]   AccountOption \u5df2\u53d1\u8fc7\uff0c\u8df3\u8fc7");
    }

    Packet localPacket = this.loginFrames.byOpcode(clientSession, 32267);
    this.ctx.sendPacket(clientSession, localPacket);
    log.info("[Gateway]   \u518d\u53d1 #16 ChannelList op=0x7E0B ({}B)", localPacket.body().length);
    this.ctx.startAutoAdvance(clientSession);
  }

  private void onRequestSwitchChannel(Session clientSession, Packet packet) {
    clientSession.switchChannelRequested(true);
    log.info(
        "[Gateway] RequestSwitchChannel \u6536\u5230 body={} \u2192 \u56de AllowSwitchChannel",
        Hex.toHex(packet.body()));
    this.ctx.sendPacket(clientSession, this.loginFrames.byOpcode(clientSession, 28780));
  }

  private void onRequestCashInfoGateway(Session clientSession) {
    try {
      long accountId = resolveSessionAccountId(clientSession, clientSession.account());
      if (accountId <= 0L) {
        log.warn("[shop] 网关点券应答拒绝：未找到已验证账号 account={}", clientSession.account());
        return;
      }
      FeatureDb featureDb = new FeatureDb(this.ctx.database());
      int cashPoint = featureDb.cashPoint(accountId);
      int boundCashPoint = featureDb.boundCashPoint(accountId);
      byte[] cashInfo = FeaturePackets.cashInfo(cashPoint, boundCashPoint);
      this.ctx.sendPacket(clientSession, new Packet(61256, cashInfo));
      log.info(
          "[shop] \u2605\u7f51\u5173 0x7D77 \u2192 0xEF48 \u70b9\u5238={}"
              + " \u7ed1\u5b9a\u70b9\u5238={} ({}B)",
          new Object[] {cashPoint, boundCashPoint, cashInfo.length});
    } catch (Exception failure) {
      log.warn("[shop] \u7f51\u5173\u70b9\u5238\u5e94\u7b54\u5931\u8d25: {}", failure.getMessage());
    }
  }

  private void onAccountOption(Session clientSession, Packet packet) {
    log.info(
        "[Gateway] AccountOption \u8bf7\u6c42 body={} \u2192 \u56de AccountOption",
        Hex.toHex(packet.body()));
    this.ctx.sendPacket(clientSession, this.loginFrames.byOpcode(clientSession, 2151));
  }

  private void onKnownNoReply(Session clientSession, Packet packet) {
    log.info(
        "[Gateway] {} 请求 op=0x{} body={} —— 官方不回包，仅记录",
        new Object[] {
          nameOf(packet.opcode()),
          Integer.toHexString(packet.opcode()).toUpperCase(),
          Hex.toHex(packet.body())
        });
  }

  private static String nameOf(int nameOfIndex) {
    return switch (nameOfIndex) {
      case 10444 -> "(0x28CC)";
      case 32119 -> "_RequestCashInfo";
      case 33002 -> "GetAccountOption";
      default -> "?";
    };
  }

  private long resolveSessionAccountId(Session clientSession, String accountName) {
    if (clientSession.accountId() > 0L) {
      return clientSession.accountId();
    }
    return lookupExistingAccountId(this.ctx.database(), accountName);
  }

  private static boolean isValidAccountName(String account) {
    return account != null && ACCOUNT_PATTERN.matcher(account).matches();
  }

  private static boolean allowTestAutoCreate() {
    return Boolean.parseBoolean(System.getProperty(ALLOW_TEST_AUTO_CREATE_PROP, "false"));
  }

  private static void rejectLogOn(Session clientSession, String account, String reason) {
    log.warn("[Gateway] rejected logon account='{}': {}", account, reason);
    closeChannelQuietly(clientSession);
  }

  private static void closeChannelQuietly(Session clientSession) {
    if (clientSession != null && clientSession.channel() != null) {
      clientSession.channel().close();
    }
  }

  private static String extractRemoteIp(Session clientSession) {
    if (clientSession == null || clientSession.channel() == null) {
      return "";
    }
    if (clientSession.channel().remoteAddress() instanceof InetSocketAddress isa) {
      return isa.getAddress().getHostAddress();
    }
    return "";
  }

  public static long lookupExistingAccountId(Database database, String account) {
    if (database == null || !isValidAccountName(account)) {
      return -1L;
    }
    try (Connection connection = database.open();
        PreparedStatement select =
            connection.prepareStatement("SELECT id, banned FROM account WHERE login = ?")) {
      select.setString(1, account);
      try (ResultSet rows = select.executeQuery()) {
        if (!rows.next() || rows.getInt(2) != 0) {
          return -1L;
        }
        return rows.getLong(1);
      }
    } catch (SQLException failure) {
      log.warn("[Gateway] account lookup failed account='{}': {}", account, failure.getMessage());
      return -1L;
    }
  }

  public static long authenticateOrCreateAccount(Database database, String account, String password) {
    if (database == null || !isValidAccountName(account) || password == null || password.isEmpty()) {
      return -1L;
    }
    if (password.length() > MAX_PASSWORD_LEN) {
      return -1L;
    }
    try (Connection connection = database.open()) {
      long existing = verifyExistingAccount(connection, account, password);
      if (existing != 0L) {
        return existing;
      }
      if (!allowTestAutoCreate() || password.length() < MIN_PASSWORD_LEN) {
        return -1L;
      }
      return createTestAccount(connection, account, password);
    } catch (SQLException | GeneralSecurityException failure) {
      log.warn("[Gateway] account auth failed account='{}': {}", account, failure.getMessage());
      return -1L;
    }
  }

  private static long verifyExistingAccount(Connection connection, String account, String password)
      throws SQLException, GeneralSecurityException {
    try (PreparedStatement select =
        connection.prepareStatement("SELECT id, password_hash, banned FROM account WHERE login = ?")) {
      select.setString(1, account);
      try (ResultSet rows = select.executeQuery()) {
        if (!rows.next()) {
          return 0L;
        }
        if (rows.getInt(3) != 0 || !verifySaltedPassword(password, rows.getString(2))) {
          return -1L;
        }
        return rows.getLong(1);
      }
    }
  }

  private static long createTestAccount(Connection connection, String account, String password)
      throws SQLException, GeneralSecurityException {
    String saltedHash = hashSaltedPassword(password);
    try (PreparedStatement insert =
        connection.prepareStatement(
            "INSERT INTO account(login, password_hash, publisher) VALUES(?, ?, 'tencent')"
                + " ON CONFLICT(login) DO NOTHING")) {
      insert.setString(1, account);
      insert.setString(2, saltedHash);
      insert.executeUpdate();
    }
    return verifyExistingAccount(connection, account, password);
  }

  public static String hashSaltedPassword(String password) throws GeneralSecurityException {
    if (password == null || password.isEmpty()) {
      throw new IllegalArgumentException("Password must not be empty");
    }
    byte[] salt = new byte[SALT_BYTES];
    SECURE_RANDOM.nextBytes(salt);
    byte[] derived = derivePbkdf2(password, salt, PBKDF2_ITERATIONS);
    return "pbkdf2$"
        + PBKDF2_ITERATIONS
        + "$"
        + Base64.getEncoder().encodeToString(salt)
        + "$"
        + Base64.getEncoder().encodeToString(derived);
  }

  public static boolean verifySaltedPassword(String password, String storedHash)
      throws GeneralSecurityException {
    if (password == null || password.isEmpty() || storedHash == null || storedHash.isBlank()) {
      return false;
    }
    if (storedHash.startsWith("pbkdf2$")) {
      return verifyPbkdf2(password, storedHash);
    }
    if (storedHash.startsWith("sha256$")) {
      return verifySaltedSha256(password, storedHash);
    }
    return false;
  }

  private static boolean verifyPbkdf2(String password, String storedHash)
      throws GeneralSecurityException {
    String[] parts = storedHash.split("\\$");
    if (parts.length != 4) {
      return false;
    }
    int iterations;
    byte[] salt;
    byte[] expected;
    try {
      iterations = Integer.parseInt(parts[1]);
      salt = Base64.getDecoder().decode(parts[2]);
      expected = Base64.getDecoder().decode(parts[3]);
    } catch (IllegalArgumentException malformed) {
      return false;
    }
    if (iterations < 10_000 || iterations > 2_000_000 || salt.length < 8) {
      return false;
    }
    return MessageDigest.isEqual(derivePbkdf2(password, salt, iterations), expected);
  }

  private static boolean verifySaltedSha256(String password, String storedHash)
      throws GeneralSecurityException {
    String[] parts = storedHash.split("\\$");
    if (parts.length != 3) {
      return false;
    }
    byte[] salt;
    try {
      salt = Base64.getDecoder().decode(parts[1]);
    } catch (IllegalArgumentException malformed) {
      return false;
    }
    if (salt.length < 8) {
      return false;
    }
    MessageDigest digest = MessageDigest.getInstance("SHA-256");
    digest.update(salt);
    byte[] actual = digest.digest(password.getBytes(StandardCharsets.UTF_8));
    String actualHex = HexFormat.of().formatHex(actual);
    return MessageDigest.isEqual(
        actualHex.getBytes(StandardCharsets.US_ASCII),
        parts[2].toLowerCase(java.util.Locale.ROOT).getBytes(StandardCharsets.US_ASCII));
  }

  private static byte[] derivePbkdf2(String password, byte[] salt, int iterations)
      throws GeneralSecurityException {
    PBEKeySpec spec = new PBEKeySpec(password.toCharArray(), salt, iterations, PBKDF2_BITS);
    try {
      return SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256")
          .generateSecret(spec)
          .getEncoded();
    } finally {
      spec.clearPassword();
    }
  }

  public static String accountDigest(String login) {
    try {
      MessageDigest digest = MessageDigest.getInstance("SHA-256");
      return HexFormat.of().formatHex(digest.digest((login == null ? "" : login).getBytes(StandardCharsets.UTF_8)));
    } catch (GeneralSecurityException failure) {
      throw new IllegalStateException("SHA-256 unavailable", failure);
    }
  }

  @Override
  public void onDisconnect(Session clientSession) {
    log.info("[Gateway] \u65ad\u5f00 account='{}'", clientSession.account());
  }
}
