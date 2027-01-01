/* 【模块职责】提供全服/公会/团本定向扇出、内置定时状态预警去重与团本事件桥接的 S2C 主动推送调度器。
 * 【上游入口与下游输出】供 GameContext 生命周期及业务事件接线调用；通过受众解析将独立拷贝帧安全写出到目标会话。
 * 【线程模型与不变量】定时巡检在单线程守护调度器运行，pollAndDispatch 支持外部同步驱动；只读查库不建表，单会话异常隔离。
 * 【安全修改指南（供人类与轻量 AI 阅读）】修改受众过滤、去重指纹或监听器链后必须运行 L019BossRaidEventPushTest 全量验证。
 */

package org.jfzr.expansion.l019;

import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BiConsumer;
import java.util.function.Function;
import java.util.function.Supplier;
import org.jfzr.data.Database;
import org.jfzr.data.LoginConfigurationDao;
import org.jfzr.game.GameContext;
import org.jfzr.protocol.Packet;
import org.jfzr.pvp.RaidInstanceService;
import org.jfzr.session.Session;
import org.jfzr.session.SessionManager;
import org.jfzr.session.Stage;
import org.jfzr.world.zenithboss.WorldBossService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class WorldBossAndEventPushDispatcher implements AutoCloseable {
  private static final Logger log = LoggerFactory.getLogger(WorldBossAndEventPushDispatcher.class);
  private static final long DEFAULT_POLL_INTERVAL_MS = 5_000L;
  private static final long[] DEFAULT_WARNING_SECONDS = {300L, 60L};
  private static final ZoneId DEFAULT_SERVER_ZONE = ZoneOffset.ofHours(8);
  private static final int EVENT_NOTICE_MESSAGE_INDEX = 8;

  @FunctionalInterface
  public interface GuildMemberResolver {
    Set<Integer> resolveMembers(long guildId);
  }

  @FunctionalInterface
  public interface RaidMemberResolver {
    Set<Integer> resolveMembers(int raidSerial);
  }

  private final Database database;
  private final SessionManager sessionManager;
  private final ServerPushEventBroadcaster broadcaster;
  private final BiConsumer<Session, Packet> packetSender;
  private final Clock clock;
  private final ZoneId serverZone;
  private final long pollIntervalMillis;
  private final long[] warningThresholdsSec;
  private final GuildMemberResolver guildMemberResolver;
  private final RaidMemberResolver raidMemberResolver;
  private final Function<Instant, Optional<WorldBossService.BossInstance>> worldBossProvider;
  private final Supplier<List<Map<String, Object>>> eventNoticeProvider;

  private final AtomicBoolean started = new AtomicBoolean(false);
  private final AtomicBoolean closed = new AtomicBoolean(false);
  private final Map<Long, Long> lastGuildBossSpawnedAt = new ConcurrentHashMap<>();
  private final Object pollLock = new Object();

  private volatile ScheduledExecutorService scheduler;
  private volatile String lastWorldBossFingerprint;
  private volatile String lastEventNoticeDigest;
  private volatile RaidInstanceService.RaidEventListener previousRaidListener;
  private volatile RaidInstanceService.RaidEventListener installedRaidListener;

  public WorldBossAndEventPushDispatcher(GameContext context) {
    this(
        Objects.requireNonNull(context, "context"),
        new ServerPushEventBroadcaster(context.sessions()));
  }

  public WorldBossAndEventPushDispatcher(
      GameContext context, ServerPushEventBroadcaster broadcaster) {
    this(
        Objects.requireNonNull(context, "context").database(),
        context.sessions(),
        Objects.requireNonNull(broadcaster, "broadcaster"),
        Clock.systemUTC(),
        DEFAULT_SERVER_ZONE,
        DEFAULT_POLL_INTERVAL_MS,
        DEFAULT_WARNING_SECONDS,
        null, null, null, null);
  }

  public WorldBossAndEventPushDispatcher(
      Database database,
      SessionManager sessionManager,
      ServerPushEventBroadcaster broadcaster,
      Clock clock,
      ZoneId serverZone,
      long pollIntervalMillis,
      long[] warningThresholdsSec,
      GuildMemberResolver guildMemberResolver,
      RaidMemberResolver raidMemberResolver,
      Function<Instant, Optional<WorldBossService.BossInstance>> worldBossProvider,
      Supplier<List<Map<String, Object>>> eventNoticeProvider) {
    this(
        database,
        sessionManager,
        Objects.requireNonNull(broadcaster, "broadcaster"),
        broadcaster.asNoticeBroadcaster(),
        clock,
        serverZone,
        pollIntervalMillis,
        warningThresholdsSec,
        guildMemberResolver,
        raidMemberResolver,
        worldBossProvider,
        eventNoticeProvider);
  }

  public WorldBossAndEventPushDispatcher(
      Database database,
      SessionManager sessionManager,
      BiConsumer<Session, Packet> packetSender,
      Clock clock,
      ZoneId serverZone,
      long pollIntervalMillis,
      long[] warningThresholdsSec,
      GuildMemberResolver guildMemberResolver,
      RaidMemberResolver raidMemberResolver,
      Function<Instant, Optional<WorldBossService.BossInstance>> worldBossProvider,
      Supplier<List<Map<String, Object>>> eventNoticeProvider) {
    this(
        database,
        sessionManager,
        null,
        Objects.requireNonNull(packetSender, "packetSender"),
        clock,
        serverZone,
        pollIntervalMillis,
        warningThresholdsSec,
        guildMemberResolver,
        raidMemberResolver,
        worldBossProvider,
        eventNoticeProvider);
  }

  private WorldBossAndEventPushDispatcher(
      Database database,
      SessionManager sessionManager,
      ServerPushEventBroadcaster broadcaster,
      BiConsumer<Session, Packet> packetSender,
      Clock clock,
      ZoneId serverZone,
      long pollIntervalMillis,
      long[] warningThresholdsSec,
      GuildMemberResolver guildMemberResolver,
      RaidMemberResolver raidMemberResolver,
      Function<Instant, Optional<WorldBossService.BossInstance>> worldBossProvider,
      Supplier<List<Map<String, Object>>> eventNoticeProvider) {
    this.database = database;
    this.sessionManager = Objects.requireNonNull(sessionManager, "sessionManager");
    this.broadcaster = broadcaster;
    this.packetSender = Objects.requireNonNull(packetSender, "packetSender");
    this.clock = clock == null ? Clock.systemUTC() : clock;
    this.serverZone = serverZone == null ? DEFAULT_SERVER_ZONE : serverZone;
    this.pollIntervalMillis = Math.max(200L, pollIntervalMillis);
    this.warningThresholdsSec = normalizeThresholds(warningThresholdsSec);
    this.guildMemberResolver = guildMemberResolver != null
        ? guildMemberResolver
        : gid -> queryIntColumn("guild_member", "SELECT character_id FROM guild_member WHERE guild_id=?", gid);
    this.raidMemberResolver = raidMemberResolver != null
        ? raidMemberResolver
        : rs -> queryIntColumn("raid_member", "SELECT character_id FROM raid_member WHERE raid_serial=?", rs);
    this.worldBossProvider = worldBossProvider != null ? worldBossProvider : this::queryLatestWorldBossFromDb;
    this.eventNoticeProvider = eventNoticeProvider != null ? eventNoticeProvider : this::queryEventNoticesFromDb;
  }

  public void start() {
    if (closed.get() || !started.compareAndSet(false, true)) {
      return;
    }
    ScheduledExecutorService exec = Executors.newSingleThreadScheduledExecutor(runnable -> {
      Thread thread = new Thread(runnable, "l019-boss-event-push");
      thread.setDaemon(true);
      return thread;
    });
    this.scheduler = exec;
    exec.scheduleWithFixedDelay(this::safeScheduledPoll, 0L, pollIntervalMillis, TimeUnit.MILLISECONDS);
  }

  @Override
  public void close() {
    if (!closed.compareAndSet(false, true)) {
      return;
    }
    ScheduledExecutorService exec = this.scheduler;
    if (exec != null) {
      exec.shutdownNow();
      this.scheduler = null;
    }
    detachRaidEventListener();
  }

  public void attachRaidEventListener() {
    synchronized (pollLock) {
      if (installedRaidListener != null) {
        return;
      }
      RaidInstanceService.RaidEventListener prior = RaidInstanceService.eventListener();
      RaidInstanceService.RaidEventListener chained = event -> {
        invokePriorListener(prior, event);
        handleRaidEvent(event);
      };
      this.previousRaidListener = prior;
      this.installedRaidListener = chained;
      RaidInstanceService.setEventListener(chained);
    }
  }

  public void detachRaidEventListener() {
    synchronized (pollLock) {
      if (installedRaidListener == null) {
        return;
      }
      if (RaidInstanceService.eventListener() == installedRaidListener) {
        RaidInstanceService.setEventListener(previousRaidListener);
      }
      installedRaidListener = null;
      previousRaidListener = null;
    }
  }

  public void tick(Instant now) {
    pollAndDispatch(now);
  }

  public void pollAndDispatch(Instant now) {
    Instant sample = now == null ? clock.instant() : now;
    synchronized (pollLock) {
      pollWorldBoss(sample);
      pollEventNotices(sample);
      pollGuildBossSpawns();
    }
  }

  public int broadcastWorldBossSnapshot(WorldBossService.BossInstance instance) {
    return broadcastToAllGameSessions(L019S2cFrameCodec_PR897.encodeWorldBossInfo(instance, 0L));
  }

  public int pushGuildBossSummoned(long guildId) {
    if (guildId <= 0L) {
      return 0;
    }
    Set<Integer> members = guildMemberResolver.resolveMembers(guildId);
    if (members == null || members.isEmpty()) {
      return 0;
    }
    return sendToCharacters(members, 0, L019S2cFrameCodec_PR897.encodeNoticeGuildBossSummoned());
  }

  public int pushRaidSystemMessage(int raidSerial, int result, String message, int excludeCharacterId) {
    if (raidSerial <= 0) {
      return 0;
    }
    Set<Integer> members = raidMemberResolver.resolveMembers(raidSerial);
    if (members == null || members.isEmpty()) {
      return 0;
    }
    return sendToCharacters(members, excludeCharacterId, L019S2cFrameCodec_PR897.encodeRaidSystemMessage(result, message));
  }

  public int broadcastEventNoticeRefresh(List<? extends Map<String, ?>> rows, LocalDateTime serverTime) {
    LocalDateTime ts = serverTime != null ? serverTime : LocalDateTime.ofInstant(clock.instant(), serverZone);
    List<Packet> batch = L019S2cFrameCodec_PR897.encodeEventNoticeBatch(rows, ts);
    return broadcastToAllGameSessions(batch.toArray(Packet[]::new));
  }

  public boolean pushEventNoticeToSession(Session session) {
    return pushEventNoticeToSession(session, safeLoadEventNotices(), LocalDateTime.ofInstant(clock.instant(), serverZone));
  }

  public boolean pushEventNoticeToSession(Session session, List<? extends Map<String, ?>> rows, LocalDateTime serverTime) {
    if (!isDeliverableSession(session)) {
      return false;
    }
    LocalDateTime ts = serverTime != null ? serverTime : LocalDateTime.ofInstant(clock.instant(), serverZone);
    return deliverPacketsToSession(session, L019S2cFrameCodec_PR897.encodeEventNoticeBatch(rows, ts));
  }

  private void safeScheduledPoll() {
    try {
      pollAndDispatch(clock.instant());
    } catch (RuntimeException ex) {
      log.warn("[L019] Periodic poll failed: {}", ex.getMessage());
    }
  }

  private void pollWorldBoss(Instant now) {
    Optional<WorldBossService.BossInstance> opt = worldBossProvider.apply(now);
    if (opt == null || opt.isEmpty()) {
      return;
    }
    WorldBossService.BossInstance inst = opt.get();
    String stage = classifyWorldBossStage(inst, now);
    if (stage == null) {
      return;
    }
    String fingerprint = inst.instanceId() + ":" + inst.effectiveStatus(now) + ":" + stage;
    if (fingerprint.equals(lastWorldBossFingerprint)) {
      return;
    }
    lastWorldBossFingerprint = fingerprint;
    broadcastWorldBossSnapshot(inst);
  }

  private String classifyWorldBossStage(WorldBossService.BossInstance inst, Instant now) {
    String effective = inst.effectiveStatus(now);
    if ("KILLED".equals(effective) || "EXPIRED".equals(effective)) {
      return effective;
    }
    if ("ACTIVE".equals(effective)) {
      return "ACTIVE";
    }
    if (!"SCHEDULED".equals(effective)) {
      return null;
    }
    long remaining = inst.windowStartEpoch() - now.getEpochSecond();
    if (remaining <= 0L) {
      return "ACTIVE";
    }
    for (long threshold : warningThresholdsSec) {
      if (remaining <= threshold) {
        return "WARN_" + threshold;
      }
    }
    return null;
  }

  private void pollEventNotices(Instant now) {
    List<Map<String, Object>> rows = safeLoadEventNotices();
    byte[] raw = L019S2cFrameCodec_PR897.encodeEventNoticeRawPayload(rows);
    String digest = sha256Hex(raw);
    if (digest.equals(lastEventNoticeDigest)) {
      return;
    }
    boolean initialEmpty = lastEventNoticeDigest == null && rows.isEmpty();
    lastEventNoticeDigest = digest;
    if (initialEmpty) {
      return;
    }
    Packet infos = L019S2cFrameCodec_PR897.encodeEventNoticeInfosRaw(raw);
    Packet end = L019S2cFrameCodec_PR897.encodeEventNoticeInfoEnd(LocalDateTime.ofInstant(now, serverZone));
    broadcastToAllGameSessions(infos, end);
  }

  private void pollGuildBossSpawns() {
    if (database == null) {
      return;
    }
    for (Map.Entry<Long, Long> entry : queryActiveGuildBossSpawnsFromDb().entrySet()) {
      Long previous = lastGuildBossSpawnedAt.put(entry.getKey(), entry.getValue());
      if (previous == null || !previous.equals(entry.getValue())) {
        pushGuildBossSummoned(entry.getKey());
      }
    }
  }

  private int broadcastToAllGameSessions(Packet... packets) {
    List<Packet> list = List.of(packets);
    if (list.isEmpty()) {
      return 0;
    }
    if (broadcaster != null) {
      int delivered = Integer.MAX_VALUE;
      for (Packet packet : list) {
        BroadcastReceipt receipt = broadcaster.broadcastToAuthenticatedGame(packet);
        delivered = Math.min(delivered, receipt.written() + receipt.enqueued());
      }
      return delivered == Integer.MAX_VALUE ? 0 : delivered;
    }
    int delivered = 0;
    for (Session session : sessionManager.byStage(Stage.GAME)) {
      if (isDeliverableGameSession(session) && deliverPacketsToSession(session, list)) {
        delivered++;
      }
    }
    return delivered;
  }

  private int sendToCharacters(Set<Integer> memberIds, int excludeCharacterId, Packet packet) {
    List<Session> targets = new ArrayList<>();
    for (Session session : sessionManager.byStage(Stage.GAME)) {
      int cid = session.characterId();
      if (cid > 0 && cid != excludeCharacterId && memberIds.contains(cid)) {
        targets.add(session);
      }
    }
    if (targets.isEmpty()) {
      return 0;
    }
    if (broadcaster != null) {
      BroadcastReceipt receipt = broadcaster.broadcastToSessions(targets, packet);
      return receipt.written() + receipt.enqueued();
    }
    List<Packet> single = List.of(packet);
    int delivered = 0;
    for (Session session : targets) {
      if (isDeliverableGameSession(session) && deliverPacketsToSession(session, single)) {
        delivered++;
      }
    }
    return delivered;
  }

  private boolean deliverPacketsToSession(Session session, List<Packet> packets) {
    if (broadcaster != null) {
      boolean allDelivered = !packets.isEmpty();
      for (Packet packet : packets) {
        boolean sent =
            session.stage() == Stage.GAME
                ? broadcaster.deliverNotice(session, packet)
                : broadcaster.deliverAuthenticatedSession(session, packet);
        if (!sent) {
          allDelivered = false;
        }
      }
      return allDelivered;
    }
    try {
      for (Packet packet : packets) {
        packetSender.accept(session, L019S2cFrameCodec_PR897.detachedCopy(packet));
      }
      return true;
    } catch (RuntimeException ex) {
      log.warn("[L019] Failed to deliver push frame to session {}: {}", session, ex.getMessage());
      return false;
    }
  }

  private static boolean isDeliverableGameSession(Session session) {
    return ServerPushEventBroadcaster.isEligible(session) && session.channel().isWritable();
  }

  private static boolean isDeliverableSession(Session session) {
    return ServerPushEventBroadcaster.isAuthenticatedActive(session)
        && session.channel().isWritable();
  }

  private void handleRaidEvent(RaidInstanceService.RaidEvent event) {
    if (event == null || event.raidSerial() <= 0) {
      return;
    }
    int result = raidEventResultCode(event.type());
    if (result < 0) {
      return;
    }
    pushRaidSystemMessage(event.raidSerial(), result, formatRaidEventMessage(event), 0);
  }

  private static void invokePriorListener(
      RaidInstanceService.RaidEventListener prior, RaidInstanceService.RaidEvent event) {
    if (prior == null) {
      return;
    }
    try {
      prior.onEvent(event);
    } catch (RuntimeException ex) {
      log.warn("[L019] Prior RaidEventListener threw: {}", ex.getMessage());
    }
  }

  private static int raidEventResultCode(RaidInstanceService.RaidEventType type) {
    if (type == null) {
      return -1;
    }
    return switch (type) {
      case STARTED, STAGE_ADVANCED, CLEARED -> 0;
      case FAILED -> 1;
      case DISBANDED -> 2;
      default -> -1;
    };
  }

  private static String formatRaidEventMessage(RaidInstanceService.RaidEvent event) {
    String detail = event.detail() == null ? "" : event.detail().trim();
    return detail.isEmpty() ? event.type().name() : event.type().name() + ": " + detail;
  }

  private Set<Integer> queryIntColumn(String tableName, String sql, long key) {
    if (database == null) {
      return Set.of();
    }
    try (Connection conn = database.open()) {
      return tableExists(conn, tableName) ? readIntColumn(conn, sql, key) : Set.of();
    } catch (SQLException ex) {
      log.debug("[L019] Read-only query on {} degraded: {}", tableName, ex.getMessage());
      return Set.of();
    }
  }

  private static Set<Integer> readIntColumn(Connection conn, String sql, long key) throws SQLException {
    Set<Integer> ids = new HashSet<>();
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, key);
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          ids.add(rs.getInt(1));
        }
      }
    }
    return ids;
  }

  private Optional<WorldBossService.BossInstance> queryLatestWorldBossFromDb(Instant now) {
    if (database == null) {
      return Optional.empty();
    }
    try (Connection conn = database.open()) {
      return WorldBossService.latestInstance(conn, now);
    } catch (SQLException ex) {
      log.debug("[L019] WorldBoss read-only query degraded: {}", ex.getMessage());
      return Optional.empty();
    }
  }

  private List<Map<String, Object>> safeLoadEventNotices() {
    try {
      List<Map<String, Object>> rows = eventNoticeProvider.get();
      return rows == null ? List.of() : rows;
    } catch (RuntimeException ex) {
      log.debug("[L019] Event notice provider degraded: {}", ex.getMessage());
      return List.of();
    }
  }

  private List<Map<String, Object>> queryEventNoticesFromDb() {
    if (database == null) {
      return List.of();
    }
    try (Connection conn = database.open()) {
      if (!tableExists(conn, "login_configuration_definition")) {
        return List.of();
      }
    } catch (SQLException ex) {
      log.debug("[L019] Event notice table check degraded: {}", ex.getMessage());
      return List.of();
    }
    return new LoginConfigurationDao(database).businessRows(EVENT_NOTICE_MESSAGE_INDEX);
  }

  private Map<Long, Long> queryActiveGuildBossSpawnsFromDb() {
    String sql = "SELECT guild_id, spawned_at FROM guild_boss_spawn"
        + " WHERE state='ACTIVE' AND boss_remaining_hp > 0 AND spawned_at > 0";
    try (Connection conn = database.open()) {
      return tableExists(conn, "guild_boss_spawn") ? readLongMap(conn, sql) : Map.of();
    } catch (SQLException ex) {
      log.debug("[L019] guild_boss_spawn read-only query degraded: {}", ex.getMessage());
      return Map.of();
    }
  }

  private static Map<Long, Long> readLongMap(Connection conn, String sql) throws SQLException {
    Map<Long, Long> result = new HashMap<>();
    try (PreparedStatement ps = conn.prepareStatement(sql); ResultSet rs = ps.executeQuery()) {
      while (rs.next()) {
        result.put(rs.getLong(1), rs.getLong(2));
      }
    }
    return result;
  }

  private static boolean tableExists(Connection conn, String tableName) throws SQLException {
    try (PreparedStatement ps = conn.prepareStatement("SELECT 1 FROM sqlite_master WHERE type='table' AND name=?")) {
      ps.setString(1, tableName);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next();
      }
    }
  }

  private static long[] normalizeThresholds(long[] thresholds) {
    long[] source = thresholds == null || thresholds.length == 0 ? DEFAULT_WARNING_SECONDS : thresholds;
    long[] sorted = Arrays.stream(source).filter(v -> v > 0L).distinct().sorted().toArray();
    return sorted.length == 0 ? new long[] {60L, 300L} : sorted;
  }

  private static String sha256Hex(byte[] payload) {
    try {
      return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(payload));
    } catch (NoSuchAlgorithmException ex) {
      throw new IllegalStateException("SHA-256 unavailable", ex);
    }
  }
}
