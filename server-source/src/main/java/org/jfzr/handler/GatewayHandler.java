// 【模块职责】负责自有网关阶段的连接接入和登录分派。
// 【上游入口与下游输出】网络层传入会话及已解析数据，网关登记登录成员并交接阶段。
// 【线程模型与不变量】事件循环按连接顺序运行，阶段和成员状态须一致。
// 【安全修改指南（供人类与轻量 AI 阅读）】仅用自有隔离客户端复验正常登录和会话释放。
package org.jfzr.handler;

import io.netty.channel.Channel;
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
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Pattern;
import javax.crypto.SecretKeyFactory;
import javax.crypto.spec.PBEKeySpec;
import org.jfzr.data.Database;
import org.jfzr.fairplay.FairPlayBanStore;
import org.jfzr.feature.FeatureConfig;
import org.jfzr.feature.FeatureDb;
import org.jfzr.feature.FeaturePackets;
import org.jfzr.game.GameContext;
import org.jfzr.launcher.LauncherApi;
import org.jfzr.protocol.ClientLogon;
import org.jfzr.protocol.GameBatch;
import org.jfzr.protocol.LoginBusinessFrames;
import org.jfzr.protocol.Packet;
import org.jfzr.session.LoginRateLimiter;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class GatewayHandler
    implements StageHandler.RawObserver, StageHandler.DisconnectObserver, AutoCloseable {
  private static final Logger log = LoggerFactory.getLogger(GatewayHandler.class);
  public static final String ALLOW_TEST_AUTO_CREATE_PROP = "jfzr.auth.allowTestAutoCreate";
  public static final String MAX_IN_FLIGHT_PER_ACCOUNT_PROP = "jfzr.auth.maxInFlightPerAccount";
  public static final String MAX_IN_FLIGHT_PER_IP_PROP = "jfzr.auth.maxInFlightPerIp";
  public static final int DEFAULT_MAX_IN_FLIGHT_PER_ACCOUNT = 2;
  public static final int DEFAULT_MAX_IN_FLIGHT_PER_IP = 8;
  private static final int PBKDF2_ITERATIONS = 210_000;
  private static final int PBKDF2_BITS = 256;
  private static final int SALT_BYTES = 16;
  private static final int MIN_PASSWORD_LEN = 6;
  private static final int MAX_PASSWORD_LEN = 128;
  private static final int AUTH_QUEUE_CAPACITY = 256;
  private static final Pattern ACCOUNT_PATTERN = Pattern.compile("^[A-Za-z0-9_]{3,32}$");
  private static final SecureRandom SECURE_RANDOM = new SecureRandom();
  private static final AtomicInteger AUTH_THREAD_SEQ = new AtomicInteger();
  private static final int OP_LOGON = 28971;
  private static final int OP_LOGON_RESULT = 22454;
  private final GameContext ctx;
  private final LoginBusinessFrames loginFrames;
  private final GatewayBusinessRequests requests;
  private final ExecutorService authExecutor;
  private final boolean ownsAuthExecutor;
  private final LoginRateLimiter loginRateLimiter;
  private final int maxInFlightPerAccount;
  private final int maxInFlightPerIp;
  private final Set<Session> authInFlight = ConcurrentHashMap.newKeySet();
  private final ConcurrentHashMap<String, Integer> inFlightByAccount = new ConcurrentHashMap<>();
  private final ConcurrentHashMap<String, Integer> inFlightByIp = new ConcurrentHashMap<>();

  public GatewayHandler(GameContext inputCtx) {
    this(
        inputCtx,
        createDefaultAuthExecutor(),
        true,
        new LoginRateLimiter(),
        resolveQuotaProperty(MAX_IN_FLIGHT_PER_ACCOUNT_PROP, DEFAULT_MAX_IN_FLIGHT_PER_ACCOUNT),
        resolveQuotaProperty(MAX_IN_FLIGHT_PER_IP_PROP, DEFAULT_MAX_IN_FLIGHT_PER_IP));
  }

  public GatewayHandler(
      GameContext inputCtx, ExecutorService authExecutor, LoginRateLimiter loginRateLimiter) {
    this(
        inputCtx,
        authExecutor,
        loginRateLimiter,
        resolveQuotaProperty(MAX_IN_FLIGHT_PER_ACCOUNT_PROP, DEFAULT_MAX_IN_FLIGHT_PER_ACCOUNT),
        resolveQuotaProperty(MAX_IN_FLIGHT_PER_IP_PROP, DEFAULT_MAX_IN_FLIGHT_PER_IP));
  }

  public GatewayHandler(
      GameContext inputCtx,
      ExecutorService authExecutor,
      LoginRateLimiter loginRateLimiter,
      int maxInFlightPerAccount,
      int maxInFlightPerIp) {
    this(
        inputCtx,
        Objects.requireNonNull(authExecutor, "authExecutor"),
        false,
        Objects.requireNonNull(loginRateLimiter, "loginRateLimiter"),
        maxInFlightPerAccount,
        maxInFlightPerIp);
  }

  private GatewayHandler(
      GameContext inputCtx,
      ExecutorService authExecutor,
      boolean ownsAuthExecutor,
      LoginRateLimiter loginRateLimiter,
      int maxInFlightPerAccount,
      int maxInFlightPerIp) {
    if (maxInFlightPerAccount <= 0 || maxInFlightPerIp <= 0) {
      throw new IllegalArgumentException(
          "maxInFlightPerAccount and maxInFlightPerIp must be positive");
    }
    this.ctx = inputCtx;
    this.loginFrames = inputCtx.loginFrames();
    this.requests = new GatewayBusinessRequests(inputCtx, loginFrames);
    this.authExecutor = authExecutor;
    this.ownsAuthExecutor = ownsAuthExecutor;
    this.loginRateLimiter = loginRateLimiter;
    this.maxInFlightPerAccount = maxInFlightPerAccount;
    this.maxInFlightPerIp = maxInFlightPerIp;
    org.jfzr.fairplay.FairPlayBanStore.bindSessions(inputCtx.database(), inputCtx.sessions());
  }

  private static int resolveQuotaProperty(String propName, int defaultValue) {
    String raw = System.getProperty(propName);
    if (raw == null || raw.isBlank()) {
      return defaultValue;
    }
    try {
      int parsed = Integer.parseInt(raw.trim());
      return parsed > 0 ? parsed : defaultValue;
    } catch (NumberFormatException ignored) {
      return defaultValue;
    }
  }

  private static ThreadPoolExecutor createDefaultAuthExecutor() {
    int threads = Math.max(2, Math.min(4, Runtime.getRuntime().availableProcessors()));
    ThreadPoolExecutor pool =
        new ThreadPoolExecutor(
            threads,
            threads,
            60L,
            TimeUnit.SECONDS,
            new ArrayBlockingQueue<>(AUTH_QUEUE_CAPACITY),
            runnable -> {
              Thread thread =
                  new Thread(runnable, "gateway-auth-" + AUTH_THREAD_SEQ.incrementAndGet());
              thread.setDaemon(true);
              return thread;
            },
            new ThreadPoolExecutor.AbortPolicy());
    pool.allowCoreThreadTimeOut(true);
    return pool;
  }

  @Override
  public void close() {
    if (this.ownsAuthExecutor) {
      this.authExecutor.shutdownNow();
    }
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
    if (clientSession.isRevoked() || clientSession.shutdownRequested()) {
      closeChannelQuietly(clientSession);
      return;
    }
    try (GameBatch.Scope scope = GameBatch.forSession(this.ctx, clientSession)) {
      this.handlePacket(clientSession, packet);
    }
  }

  private void handlePacket(Session clientSession, Packet packet) {
    if (clientSession.isRevoked() || clientSession.shutdownRequested()) {
      closeChannelQuietly(clientSession);
      return;
    }
    if (this.authInFlight.contains(clientSession)) {
      rejectLogOn(clientSession, "", "packet received while authentication in progress");
      return;
    }
    if (clientSession.account().isEmpty() && packet.opcode() != OP_LOGON) {
      log.warn(
          "[Gateway] rejected unauthenticated packet op=0x{} session={}",
          Integer.toHexString(packet.opcode()).toUpperCase(),
          clientSession.id());
      clientSession.revoke();
      closeChannelQuietly(clientSession);
      return;
    }
    if (!clientSession.account().isEmpty() && packet.opcode() != OP_LOGON) {
      if (this.loginFrames.resolveActiveAccount(clientSession) == null) {
        revokeBannedGatewaySession(clientSession, packet.opcode());
        return;
      }
      var activeBan =
          org.jfzr.fairplay.FairPlayBanStore.checkLiveSessionBan(
              this.ctx.database(), clientSession);
      if (activeBan != null) {
        log.warn(
            "[FairPlay] disconnected banned gateway session account={} op=0x{} banId={} reason={}",
            clientSession.account(),
            Integer.toHexString(packet.opcode()).toUpperCase(),
            activeBan.get("id"),
            activeBan.get("reason"));
        clientSession.revoke();
        closeChannelQuietly(clientSession);
        return;
      }
    }
    this.requests.beginPacket(clientSession, packet);
    switch (packet.opcode()) {
      case OP_LOGON:
        this.handleLogOn(clientSession, packet);
        break;
      case 32119:
        if (FeatureConfig.GATEWAY_CASH_REPLY) {
          this.onRequestCashInfoGateway(clientSession);
        } else {
          this.requests.onKnownNoReply(clientSession, packet);
        }
        break;
      default:
        this.requests.handle(clientSession, packet);
    }
  }

  private void revokeBannedGatewaySession(Session clientSession, int opcode) {
    String account = clientSession.account();
    log.warn(
        "[Gateway] rejected banned/revoked session packet op=0x{} account='{}' session={}",
        Integer.toHexString(opcode).toUpperCase(),
        account,
        clientSession.id());
    clientSession.revoke();
    this.loginFrames.revokeSwitchTickets(account);
    this.ctx.sessions().revokeAccountSessions(account);
    closeChannelQuietly(clientSession);
  }

  private void handleLogOn(Session clientSession, Packet packet) {
    if (!clientSession.account().isEmpty()) {
      rejectLogOn(clientSession, clientSession.account(), "duplicate logon on authenticated session");
      return;
    }
    ClientLogon clientLogon;
    try {
      clientLogon = ClientLogon.read(packet);
    } catch (RuntimeException failure) {
      log.warn("[Gateway] LogOn 解析失败: {}", failure.toString());
      closeChannelQuietly(clientSession);
      return;
    }
    String account = clientLogon.account() == null ? "" : clientLogon.account();
    String loginKey =
        clientLogon.loginKey() == null ? "" : clientLogon.loginKey().replace("\u0000", "");
    if (!isValidAccountName(account) || loginKey.isEmpty()) {
      rejectLogOn(clientSession, account, "invalid account or empty credential");
      return;
    }
    String canonicalAccount = LoginRateLimiter.normalizeAccount(account);
    String remoteIp = extractRemoteIp(clientSession);
    Map<String, Object> preAuthBan =
        FairPlayBanStore.activeBan(this.ctx.database(), canonicalAccount, 0L, remoteIp);
    if (preAuthBan != null) {
      rejectBannedLogOn(clientSession, account, remoteIp, preAuthBan);
      return;
    }
    String lockoutReason = this.loginRateLimiter.checkLockout(canonicalAccount, remoteIp);
    if (lockoutReason != null) {
      rejectLogOn(clientSession, account, lockoutReason);
      return;
    }
    if (!LauncherApi.acceptNativeLogon(account, loginKey, false)) {
      this.loginRateLimiter.recordFailure(canonicalAccount, remoteIp);
      rejectLogOn(clientSession, account, "missing/expired launcher authorization");
      return;
    }
    submitAsyncLogOn(clientSession, account, canonicalAccount, loginKey, remoteIp);
  }

  private final class InFlightPermit {
    private final String canonicalAccount;
    private final String normalizedIp;
    private final AtomicBoolean released = new AtomicBoolean(false);

    private InFlightPermit(String canonicalAccount, String normalizedIp) {
      this.canonicalAccount = canonicalAccount;
      this.normalizedIp = normalizedIp;
    }

    private void release() {
      if (this.released.compareAndSet(false, true)) {
        decrementQuota(inFlightByAccount, this.canonicalAccount);
        decrementQuota(inFlightByIp, this.normalizedIp);
      }
    }
  }

  private InFlightPermit tryAcquireInFlightPermit(String canonicalAccount, String remoteIp) {
    if (!tryIncrementQuota(this.inFlightByAccount, canonicalAccount, this.maxInFlightPerAccount)) {
      return null;
    }
    String normalizedIp = LoginRateLimiter.normalizeIp(remoteIp);
    if (!normalizedIp.isEmpty()
        && !tryIncrementQuota(this.inFlightByIp, normalizedIp, this.maxInFlightPerIp)) {
      decrementQuota(this.inFlightByAccount, canonicalAccount);
      return null;
    }
    return new InFlightPermit(canonicalAccount, normalizedIp);
  }

  private static boolean tryIncrementQuota(
      ConcurrentHashMap<String, Integer> map, String key, int maxInFlight) {
    if (key == null || key.isEmpty()) {
      return false;
    }
    AtomicBoolean acquired = new AtomicBoolean(false);
    map.compute(
        key,
        (ignored, current) -> {
          int count = current == null ? 0 : current;
          if (count >= maxInFlight) {
            return current;
          }
          acquired.set(true);
          return count + 1;
        });
    return acquired.get();
  }

  private static void decrementQuota(ConcurrentHashMap<String, Integer> map, String key) {
    if (key == null || key.isEmpty()) {
      return;
    }
    map.computeIfPresent(key, (ignored, current) -> current <= 1 ? null : current - 1);
  }

  int inFlightAccountCount(String account) {
    String canonical = LoginRateLimiter.normalizeAccount(account);
    return canonical.isEmpty() ? 0 : this.inFlightByAccount.getOrDefault(canonical, 0);
  }

  int inFlightIpCount(String remoteIp) {
    String normalized = LoginRateLimiter.normalizeIp(remoteIp);
    return normalized.isEmpty() ? 0 : this.inFlightByIp.getOrDefault(normalized, 0);
  }

  int trackedInFlightAccountKeys() {
    return this.inFlightByAccount.size();
  }

  int trackedInFlightIpKeys() {
    return this.inFlightByIp.size();
  }

  private void submitAsyncLogOn(
      Session clientSession,
      String account,
      String canonicalAccount,
      String loginKey,
      String remoteIp) {
    if (!this.authInFlight.add(clientSession)) {
      rejectLogOn(clientSession, account, "duplicate logon while authentication in progress");
      return;
    }
    InFlightPermit permit = tryAcquireInFlightPermit(canonicalAccount, remoteIp);
    if (permit == null) {
      this.authInFlight.remove(clientSession);
      rejectLogOn(clientSession, account, "too many concurrent logins");
      return;
    }
    try {
      this.authExecutor.execute(
          () ->
              executeAsyncLogOn(
                  clientSession, account, canonicalAccount, loginKey, remoteIp, permit));
    } catch (RejectedExecutionException rejected) {
      permit.release();
      this.authInFlight.remove(clientSession);
      rejectLogOn(clientSession, account, "authentication queue full");
    } catch (Throwable failure) {
      permit.release();
      this.authInFlight.remove(clientSession);
      throw failure;
    }
  }

  private void executeAsyncLogOn(
      Session clientSession,
      String account,
      String canonicalAccount,
      String loginKey,
      String remoteIp,
      InFlightPermit permit) {
    try {
      if (!isSessionActiveForLogOn(clientSession)) {
        this.authInFlight.remove(clientSession);
        return;
      }
      String lockoutReason = this.loginRateLimiter.checkLockout(canonicalAccount, remoteIp);
      if (lockoutReason != null) {
        finishOnEventLoop(
            clientSession, () -> rejectLogOn(clientSession, account, lockoutReason));
        return;
      }
      long accountId = resolveAuthenticatedAccountId(account, loginKey);
      if (accountId <= 0L) {
        this.loginRateLimiter.recordFailure(canonicalAccount, remoteIp);
        finishOnEventLoop(
            clientSession,
            () -> rejectLogOn(clientSession, account, "invalid credentials or unknown account"));
        return;
      }
      String resolvedCanonical =
          resolveCanonicalLogin(this.ctx.database(), accountId, canonicalAccount);
      Map<String, Object> postAuthBan = findPostAuthBan(resolvedCanonical, accountId, remoteIp);
      if (postAuthBan != null) {
        finishOnEventLoop(
            clientSession,
            () -> rejectBannedLogOn(clientSession, resolvedCanonical, remoteIp, postAuthBan));
        return;
      }
      finishOnEventLoop(
          clientSession,
          () -> completeAuthenticatedLogOn(clientSession, account, resolvedCanonical, accountId));
    } catch (Throwable failure) {
      log.warn("[Gateway] 异步认证异常 account='{}': {}", account, failure.toString());
      finishOnEventLoop(
          clientSession,
          () -> {
            clientSession.revoke();
            closeChannelQuietly(clientSession);
          });
    } finally {
      permit.release();
    }
  }

  private Map<String, Object> findPostAuthBan(
      String canonicalAccount, long accountId, String remoteIp) {
    Map<String, Object> activeBan =
        FairPlayBanStore.activeBan(this.ctx.database(), canonicalAccount, 0L, remoteIp);
    if (activeBan != null) {
      return activeBan;
    }
    return FairPlayBanStore.activeBan(this.ctx.database(), Long.toString(accountId), 0L, "");
  }

  private void finishOnEventLoop(Session clientSession, Runnable completion) {
    Channel channel = clientSession.channel();
    Runnable wrapped =
        () -> {
          try {
            completion.run();
          } finally {
            this.authInFlight.remove(clientSession);
          }
        };
    if (channel == null || channel.eventLoop() == null) {
      wrapped.run();
      return;
    }
    try {
      channel.eventLoop().execute(wrapped);
    } catch (RejectedExecutionException rejected) {
      this.authInFlight.remove(clientSession);
      clientSession.revoke();
      closeChannelQuietly(clientSession);
    }
  }

  private void completeAuthenticatedLogOn(
      Session clientSession, String account, String canonicalAccount, long accountId) {
    if (!isSessionActiveForLogOn(clientSession)) {
      return;
    }
    this.loginRateLimiter.recordSuccess(canonicalAccount);
    try (GameBatch.Scope scope = GameBatch.forSession(this.ctx, clientSession)) {
      clientSession.account(canonicalAccount);
      clientSession.accountId(accountId);
      log.info(
          "[Gateway] ★ LogOn: account='{}' accountId={} credential=redacted",
          canonicalAccount,
          accountId);
      this.ctx.observeReturneeLogin(clientSession);
      if (this.ctx.config().loginBatchReplayEnabled()) {
        this.replayLoginBatch(clientSession);
        publishLoginMembership(clientSession, canonicalAccount);
      } else {
        log.info("[Gateway] 响应模式（loginbatch.replay.enabled=false）—— 不回放登录批，等待客户端自主推进");
      }
    } catch (RuntimeException failure) {
      log.warn("[Gateway] LogOn 完成回调失败 account='{}': {}", account, failure.toString());
      if (clientSession != null) {
        clientSession.revoke();
      }
      closeChannelQuietly(clientSession);
    }
  }

  private static boolean isSessionActiveForLogOn(Session clientSession) {
    if (clientSession == null || clientSession.isRevoked()) {
      return false;
    }
    Channel channel = clientSession.channel();
    return channel != null && channel.isActive();
  }

  private static void rejectBannedLogOn(
      Session clientSession, String account, String remoteIp, Map<String, Object> activeBan) {
    log.warn(
        "[FairPlay] rejected suspended login account={} ip={} banId={} reason={}",
        account,
        remoteIp,
        activeBan.get("id"),
        activeBan.get("reason"));
    clientSession.revoke();
    closeChannelQuietly(clientSession);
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

  private long resolveSessionAccountId(Session clientSession, String accountName) {
    if (clientSession.accountId() > 0L) {
      return clientSession.accountId();
    }
    return lookupExistingAccountId(this.ctx.database(), accountName);
  }

  public static boolean isValidAccountName(String account) {
    return account != null && ACCOUNT_PATTERN.matcher(account).matches();
  }

  private static boolean allowTestAutoCreate() {
    return Boolean.parseBoolean(System.getProperty(ALLOW_TEST_AUTO_CREATE_PROP, "false"));
  }

  private static void rejectLogOn(Session clientSession, String account, String reason) {
    log.warn("[Gateway] rejected logon account='{}': {}", account, reason);
    if (clientSession != null) {
      clientSession.revoke();
    }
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
    if (clientSession.channel().remoteAddress() instanceof InetSocketAddress isa
        && isa.getAddress() != null) {
      return isa.getAddress().getHostAddress();
    }
    return "";
  }

  static String resolveCanonicalLogin(Database database, long accountId, String fallback) {
    if (database == null || accountId <= 0L) {
      return fallback;
    }
    try (Connection connection = database.open();
        PreparedStatement select =
            connection.prepareStatement("SELECT login FROM account WHERE id = ? LIMIT 1")) {
      select.setLong(1, accountId);
      try (ResultSet rows = select.executeQuery()) {
        if (rows.next()) {
          String login = rows.getString(1);
          if (login != null && !login.isBlank()) {
            return login;
          }
        }
      }
    } catch (SQLException failure) {
      log.warn(
          "[Gateway] canonical login lookup failed accountId={}: {}",
          accountId,
          failure.getMessage());
    }
    return fallback;
  }

  private record AuthenticatedAccount(long id, String login) {}

  public static long lookupExistingAccountId(Database database, String account) {
    AuthenticatedAccount found = lookupExistingAccount(database, account);
    return found == null ? -1L : found.id();
  }

  private static AuthenticatedAccount lookupExistingAccount(Database database, String account) {
    if (database == null || !isValidAccountName(account)) {
      return null;
    }
    try (Connection connection = database.open();
        PreparedStatement select =
            connection.prepareStatement("SELECT id, login, banned FROM account WHERE LOWER(login) = ?")) {
      select.setString(1, account.toLowerCase(java.util.Locale.ROOT));
      try (ResultSet rows = select.executeQuery()) {
        if (!rows.next() || rows.getInt(3) != 0) {
          return null;
        }
        String canonicalLogin = rows.getString(2);
        if (canonicalLogin == null || canonicalLogin.isBlank()) {
          return null;
        }
        return new AuthenticatedAccount(rows.getLong(1), canonicalLogin);
      }
    } catch (SQLException failure) {
      log.warn("[Gateway] account lookup failed account='{}': {}", account, failure.getMessage());
      return null;
    }
  }

  public static long authenticateOrCreateAccount(Database database, String account, String password) {
    AuthenticatedAccount found = authenticateOrCreateAccountRecord(database, account, password);
    return found == null ? -1L : found.id();
  }

  private static AuthenticatedAccount authenticateOrCreateAccountRecord(
      Database database, String account, String password) {
    if (database == null || !isValidAccountName(account) || password == null || password.isEmpty()) {
      return null;
    }
    if (password.length() > MAX_PASSWORD_LEN) {
      return null;
    }
    try (Connection connection = database.open()) {
      AuthenticatedAccount existing = verifyExistingAccount(connection, account, password);
      if (existing.id() > 0L) {
        return existing;
      }
      if (existing.id() < 0L) {
        return null;
      }
      if (!allowTestAutoCreate() || password.length() < MIN_PASSWORD_LEN) {
        return null;
      }
      AuthenticatedAccount created = createTestAccount(connection, account, password);
      return created.id() > 0L ? created : null;
    } catch (SQLException | GeneralSecurityException failure) {
      log.warn("[Gateway] account auth failed account='{}': {}", account, failure.getMessage());
      return null;
    }
  }

  private static AuthenticatedAccount verifyExistingAccount(
      Connection connection, String account, String password)
      throws SQLException, GeneralSecurityException {
    try (PreparedStatement select =
        connection.prepareStatement(
            "SELECT id, login, password_hash, banned FROM account WHERE LOWER(login) = ?")) {
      select.setString(1, account.toLowerCase(java.util.Locale.ROOT));
      try (ResultSet rows = select.executeQuery()) {
        if (!rows.next()) {
          return new AuthenticatedAccount(0L, "");
        }
        String canonicalLogin = rows.getString(2);
        if (rows.getInt(4) != 0
            || canonicalLogin == null
            || canonicalLogin.isBlank()
            || !verifySaltedPassword(password, rows.getString(3))) {
          return new AuthenticatedAccount(-1L, "");
        }
        return new AuthenticatedAccount(rows.getLong(1), canonicalLogin);
      }
    }
  }

  private static AuthenticatedAccount createTestAccount(
      Connection connection, String account, String password)
      throws SQLException, GeneralSecurityException {
    String saltedHash = hashSaltedPassword(password);
    try (PreparedStatement insert =
        connection.prepareStatement(
            "INSERT INTO account(login, password_hash, publisher) VALUES(?, ?, 'tencent')"
                + " ON CONFLICT DO NOTHING")) {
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
    this.authInFlight.remove(clientSession);
    org.jfzr.fairplay.FairPlayBanStore.clearSessionRecheck(clientSession);
    log.info("[Gateway] \u65ad\u5f00 account='{}'", clientSession.account());
  }
}
