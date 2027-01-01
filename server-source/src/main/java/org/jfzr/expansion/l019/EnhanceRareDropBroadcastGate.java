// 【模块职责】封装 +15 高强装备与稀有掉落的服务端硬门控、双层令牌桶及 0x2DBC/0x4E4A 全服通告分发。
// 【上游入口与下游输出】EnhanceSync 提交后或稀有掉落结算调用本类，输出 P12 线格式广播包至在线 Stage.GAME 会话。
// 【线程模型与不变量】无共享可变业务状态，节流器内部加锁；品阶/角色以服务端记录为准，单会话发送异常隔离不外抛。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改后运行 server-source/build.py、test.py --skip-probes 与 L019EnhanceRareDropBroadcastGateTest。

package org.jfzr.expansion.l019;

import java.time.Duration;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;
import java.util.function.BiConsumer;
import java.util.function.LongSupplier;
import org.jfzr.balance.EnhanceService;
import org.jfzr.economy.ChatSync;
import org.jfzr.feature.FeatureDb;
import org.jfzr.game.GameContext;
import org.jfzr.protocol.Packet;
import org.jfzr.session.Session;
import org.jfzr.session.SessionManager;
import org.jfzr.session.Stage;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class EnhanceRareDropBroadcastGate {
  private static final Logger log = LoggerFactory.getLogger(EnhanceRareDropBroadcastGate.class);

  public static final int MIN_ENHANCE_LEVEL = 15;
  public static final int OP_WORLD_NOTICE_BY_USER = 0x2DBC;
  public static final int OP_BROADCAST_TO_WORLD = ChatSync.OP_BROADCAST_TO_WORLD;
  public static final int NOTICE_TYPE_ENHANCE = 1;
  public static final int NOTICE_TYPE_RARE_DROP = 2;
  public static final String DEFAULT_WORLD_CHANNEL = "WORLD";
  public static final String RARE_THRESHOLD_GRADE = "RARE";
  public static final int MAX_PLAYER_NAME_CODE_POINTS = 32;
  public static final int MAX_ITEM_NAME_CODE_POINTS = 64;
  public static final int DEFAULT_CHAR_CAPACITY = 2;
  public static final long DEFAULT_CHAR_REFILL_NANOS = Duration.ofSeconds(30).toNanos();
  public static final int DEFAULT_GLOBAL_CAPACITY = 10;
  public static final long DEFAULT_GLOBAL_REFILL_NANOS = Duration.ofSeconds(3).toNanos();
  public static final int DEFAULT_MAX_CHAR_BUCKETS = 4096;
  public static final Set<String> DEFAULT_RARE_GRADES =
      Set.of("RARE", "RARE1", "RARE2", "EPIC", "UNIQUE", "LEGEND", "MYTH");

  private static final EnhanceRareDropBroadcastGate SHARED = new EnhanceRareDropBroadcastGate();

  public enum Decision {
    ALLOWED,
    REJECTED_NOT_IMPROVED,
    REJECTED_LEVEL_BELOW_15,
    REJECTED_GRADE_BELOW_THRESHOLD,
    REJECTED_INVALID_PAYLOAD,
    THROTTLED_CHARACTER,
    THROTTLED_GLOBAL
  }

  public record EnhanceEvent(
      int characterId,
      String playerName,
      long itemSerial,
      String itemId,
      String itemName,
      String grade,
      int targetLevel,
      boolean improved,
      List<String> gradeOrder) {
    public EnhanceEvent {
      gradeOrder = gradeOrder == null ? List.of() : List.copyOf(gradeOrder);
    }
  }

  public record RareDropEvent(
      int characterId,
      String playerName,
      long itemSerial,
      String itemId,
      String itemName,
      String grade,
      long gold) {}

  public record BroadcastResult(Decision decision, List<Packet> packets, int recipientsDelivered) {
    public BroadcastResult {
      Objects.requireNonNull(decision, "decision");
      packets = packets == null ? List.of() : List.copyOf(packets);
    }

    public boolean allowed() {
      return decision == Decision.ALLOWED;
    }
  }

  private final BroadcastRateLimiter limiter;
  private final Set<String> rareDropGrades;
  private final String worldChannel;
  private final ServerPushEventBroadcaster broadcaster;

  public EnhanceRareDropBroadcastGate() {
    this(
        DEFAULT_CHAR_CAPACITY,
        DEFAULT_CHAR_REFILL_NANOS,
        DEFAULT_GLOBAL_CAPACITY,
        DEFAULT_GLOBAL_REFILL_NANOS,
        DEFAULT_MAX_CHAR_BUCKETS,
        DEFAULT_RARE_GRADES,
        DEFAULT_WORLD_CHANNEL,
        System::nanoTime,
        null);
  }

  public EnhanceRareDropBroadcastGate(ServerPushEventBroadcaster broadcaster) {
    this(
        DEFAULT_CHAR_CAPACITY,
        DEFAULT_CHAR_REFILL_NANOS,
        DEFAULT_GLOBAL_CAPACITY,
        DEFAULT_GLOBAL_REFILL_NANOS,
        DEFAULT_MAX_CHAR_BUCKETS,
        DEFAULT_RARE_GRADES,
        DEFAULT_WORLD_CHANNEL,
        System::nanoTime,
        Objects.requireNonNull(broadcaster, "broadcaster"));
  }

  public EnhanceRareDropBroadcastGate(LongSupplier nanoClock) {
    this(
        DEFAULT_CHAR_CAPACITY,
        DEFAULT_CHAR_REFILL_NANOS,
        DEFAULT_GLOBAL_CAPACITY,
        DEFAULT_GLOBAL_REFILL_NANOS,
        DEFAULT_MAX_CHAR_BUCKETS,
        DEFAULT_RARE_GRADES,
        DEFAULT_WORLD_CHANNEL,
        nanoClock,
        null);
  }

  public EnhanceRareDropBroadcastGate(
      LongSupplier nanoClock, ServerPushEventBroadcaster broadcaster) {
    this(
        DEFAULT_CHAR_CAPACITY,
        DEFAULT_CHAR_REFILL_NANOS,
        DEFAULT_GLOBAL_CAPACITY,
        DEFAULT_GLOBAL_REFILL_NANOS,
        DEFAULT_MAX_CHAR_BUCKETS,
        DEFAULT_RARE_GRADES,
        DEFAULT_WORLD_CHANNEL,
        nanoClock,
        Objects.requireNonNull(broadcaster, "broadcaster"));
  }

  public EnhanceRareDropBroadcastGate(
      int charCapacity,
      long charRefillNanos,
      int globalCapacity,
      long globalRefillNanos,
      int maxCharacterBuckets,
      Set<String> rareDropGrades,
      String worldChannel,
      LongSupplier nanoClock) {
    this(
        charCapacity,
        charRefillNanos,
        globalCapacity,
        globalRefillNanos,
        maxCharacterBuckets,
        rareDropGrades,
        worldChannel,
        nanoClock,
        null);
  }

  public EnhanceRareDropBroadcastGate(
      int charCapacity,
      long charRefillNanos,
      int globalCapacity,
      long globalRefillNanos,
      int maxCharacterBuckets,
      Set<String> rareDropGrades,
      String worldChannel,
      LongSupplier nanoClock,
      ServerPushEventBroadcaster broadcaster) {
    this.limiter = new BroadcastRateLimiter(
        charCapacity, charRefillNanos, globalCapacity, globalRefillNanos,
        maxCharacterBuckets, nanoClock);
    this.rareDropGrades = normalizeGradeSet(rareDropGrades);
    String sanitizedChannel = BroadcastWireCodec.sanitizeText(worldChannel, 32);
    this.worldChannel = sanitizedChannel.isEmpty() ? DEFAULT_WORLD_CHANNEL : sanitizedChannel;
    this.broadcaster = broadcaster;
  }

  public static EnhanceRareDropBroadcastGate shared() {
    return SHARED;
  }

  public int trackedCharacterBucketCount() {
    return limiter.characterBucketCount();
  }

  public static Packet encodeWorldNotice(
      int noticeType, String playerName, int level, String itemName, long itemSerial, long gold) {
    return BroadcastWireCodec.encodeWorldNotice(
        noticeType, playerName, level, itemName, itemSerial, gold);
  }

  public static String sanitizeText(String raw, int maxCodePoints) {
    return BroadcastWireCodec.sanitizeText(raw, maxCodePoints);
  }

  public BroadcastResult evaluateEnhance(EnhanceEvent event) {
    if (event == null || event.characterId() <= 0) {
      return rejected(Decision.REJECTED_INVALID_PAYLOAD);
    }
    if (!event.improved()) {
      return rejected(Decision.REJECTED_NOT_IMPROVED);
    }
    if (event.targetLevel() < MIN_ENHANCE_LEVEL) {
      return rejected(Decision.REJECTED_LEVEL_BELOW_15);
    }
    String itemName = BroadcastWireCodec.sanitizeText(event.itemName(), MAX_ITEM_NAME_CODE_POINTS);
    if (BroadcastWireCodec.isBlank(event.itemId()) || itemName.isEmpty()) {
      return rejected(Decision.REJECTED_INVALID_PAYLOAD);
    }
    if (!meetsEnhanceGradeThreshold(event.grade(), event.gradeOrder())) {
      return rejected(Decision.REJECTED_GRADE_BELOW_THRESHOLD);
    }
    Decision rateDecision = limiter.tryAcquire(event.characterId());
    if (rateDecision != Decision.ALLOWED) {
      log.debug("[L019] Enhance broadcast throttled: char={} decision={}", event.characterId(), rateDecision);
      return rejected(rateDecision);
    }
    String playerName = BroadcastWireCodec.sanitizePlayerName(event.playerName(), event.characterId());
    List<Packet> packets = BroadcastWireCodec.buildEnhancePackets(
        worldChannel, playerName, event.targetLevel(), itemName, event.itemSerial());
    return new BroadcastResult(Decision.ALLOWED, packets, 0);
  }

  public BroadcastResult evaluateRareDrop(RareDropEvent event) {
    if (event == null || event.characterId() <= 0) {
      return rejected(Decision.REJECTED_INVALID_PAYLOAD);
    }
    String itemName = BroadcastWireCodec.sanitizeText(event.itemName(), MAX_ITEM_NAME_CODE_POINTS);
    if (BroadcastWireCodec.isBlank(event.itemId()) || itemName.isEmpty()) {
      return rejected(Decision.REJECTED_INVALID_PAYLOAD);
    }
    String normalizedGrade = normalizeGrade(event.grade());
    if (normalizedGrade.isEmpty() || !rareDropGrades.contains(normalizedGrade)) {
      return rejected(Decision.REJECTED_GRADE_BELOW_THRESHOLD);
    }
    Decision rateDecision = limiter.tryAcquire(event.characterId());
    if (rateDecision != Decision.ALLOWED) {
      log.debug("[L019] Rare drop broadcast throttled: char={} decision={}", event.characterId(), rateDecision);
      return rejected(rateDecision);
    }
    String playerName = BroadcastWireCodec.sanitizePlayerName(event.playerName(), event.characterId());
    List<Packet> packets = BroadcastWireCodec.buildRareDropPackets(
        worldChannel, playerName, itemName, event.itemSerial(), event.gold());
    return new BroadcastResult(Decision.ALLOWED, packets, 0);
  }

  public BroadcastResult broadcastEnhance(EnhanceEvent event) {
    return broadcastEnhance(event, this.broadcaster);
  }

  public BroadcastResult broadcastEnhance(
      EnhanceEvent event, ServerPushEventBroadcaster targetBroadcaster) {
    BroadcastResult evaluated = evaluateEnhance(event);
    if (!evaluated.allowed()) {
      return evaluated;
    }
    int delivered = dispatchViaBroadcaster(targetBroadcaster, evaluated.packets());
    return new BroadcastResult(Decision.ALLOWED, evaluated.packets(), delivered);
  }

  public BroadcastResult broadcastEnhance(
      EnhanceEvent event, SessionManager sessions, BiConsumer<Session, Packet> packetSink) {
    BroadcastResult evaluated = evaluateEnhance(event);
    if (!evaluated.allowed()) {
      return evaluated;
    }
    int delivered = dispatchPackets(sessions, packetSink, evaluated.packets());
    return new BroadcastResult(Decision.ALLOWED, evaluated.packets(), delivered);
  }

  public BroadcastResult broadcastRareDrop(RareDropEvent event) {
    return broadcastRareDrop(event, this.broadcaster);
  }

  public BroadcastResult broadcastRareDrop(
      RareDropEvent event, ServerPushEventBroadcaster targetBroadcaster) {
    BroadcastResult evaluated = evaluateRareDrop(event);
    if (!evaluated.allowed()) {
      return evaluated;
    }
    int delivered = dispatchViaBroadcaster(targetBroadcaster, evaluated.packets());
    return new BroadcastResult(Decision.ALLOWED, evaluated.packets(), delivered);
  }

  public BroadcastResult broadcastRareDrop(
      RareDropEvent event, SessionManager sessions, BiConsumer<Session, Packet> packetSink) {
    BroadcastResult evaluated = evaluateRareDrop(event);
    if (!evaluated.allowed()) {
      return evaluated;
    }
    int delivered = dispatchPackets(sessions, packetSink, evaluated.packets());
    return new BroadcastResult(Decision.ALLOWED, evaluated.packets(), delivered);
  }

  public BroadcastResult onEnhanceCommitted(
      GameContext ctx,
      Session clientSession,
      EnhanceService.Attempt attempt,
      List<FeatureDb.InvRow> inv,
      List<String> gradeOrder) {
    try {
      if (ctx == null || clientSession == null || attempt == null || clientSession.characterId() <= 0) {
        return rejected(Decision.REJECTED_INVALID_PAYLOAD);
      }
      if (!attempt.improved()) {
        return rejected(Decision.REJECTED_NOT_IMPROVED);
      }
      if (attempt.level() < MIN_ENHANCE_LEVEL) {
        return rejected(Decision.REJECTED_LEVEL_BELOW_15);
      }
      int charId = clientSession.characterId();
      var meta = BroadcastWireCodec.resolveCommittedItem(ctx.database(), charId, attempt.item(), inv);
      if (meta == null) {
        return rejected(Decision.REJECTED_GRADE_BELOW_THRESHOLD);
      }
      String playerName = BroadcastWireCodec.resolvePlayerName(ctx, charId);
      EnhanceEvent event = new EnhanceEvent(
          charId, playerName, attempt.item(), meta.itemId(), meta.itemName(),
          meta.grade(), attempt.level(), true, gradeOrder);
      return broadcastEnhance(event, resolveBroadcaster(ctx.sessions()));
    } catch (RuntimeException ex) {
      log.warn("[L019] Enhance broadcast hook failed safely without affecting commit", ex);
      return rejected(Decision.REJECTED_INVALID_PAYLOAD);
    }
  }

  public BroadcastResult onRareDropCommitted(
      GameContext ctx,
      Session clientSession,
      long itemSerial,
      String itemId,
      String itemName,
      String grade,
      long gold) {
    try {
      if (ctx == null || clientSession == null || clientSession.characterId() <= 0) {
        return rejected(Decision.REJECTED_INVALID_PAYLOAD);
      }
      int charId = clientSession.characterId();
      String playerName = BroadcastWireCodec.resolvePlayerName(ctx, charId);
      RareDropEvent event = new RareDropEvent(
          charId, playerName, itemSerial, itemId, itemName, grade, gold);
      return broadcastRareDrop(event, resolveBroadcaster(ctx.sessions()));
    } catch (RuntimeException ex) {
      log.warn("[L019] Rare drop broadcast hook failed safely without affecting commit", ex);
      return rejected(Decision.REJECTED_INVALID_PAYLOAD);
    }
  }

  private ServerPushEventBroadcaster resolveBroadcaster(SessionManager sessions) {
    if (this.broadcaster != null) {
      return this.broadcaster;
    }
    return sessions == null ? null : new ServerPushEventBroadcaster(sessions);
  }

  private int dispatchViaBroadcaster(
      ServerPushEventBroadcaster targetBroadcaster, List<Packet> packets) {
    if (targetBroadcaster == null || packets.isEmpty()) {
      return 0;
    }
    int delivered = Integer.MAX_VALUE;
    for (Packet packet : packets) {
      BroadcastReceipt receipt = targetBroadcaster.broadcastToAuthenticatedGame(packet);
      delivered = Math.min(delivered, receipt.written() + receipt.enqueued());
    }
    return delivered == Integer.MAX_VALUE ? 0 : delivered;
  }

  private int dispatchPackets(
      SessionManager sessions, BiConsumer<Session, Packet> packetSink, List<Packet> packets) {
    if (packets.isEmpty()) {
      return 0;
    }
    if (packetSink == null) {
      return dispatchViaBroadcaster(resolveBroadcaster(sessions), packets);
    }
    if (sessions == null) {
      return 0;
    }
    int deliveredSessions = 0;
    for (Session peer : sessions.byStage(Stage.GAME)) {
      if (isActiveGameSession(peer) && sendAllToSession(peer, packetSink, packets)) {
        deliveredSessions++;
      }
    }
    return deliveredSessions;
  }

  private static boolean sendAllToSession(
      Session peer, BiConsumer<Session, Packet> packetSink, List<Packet> packets) {
    try {
      for (Packet packet : packets) {
        packetSink.accept(peer, packet);
      }
      return true;
    } catch (RuntimeException ex) {
      log.warn("[L019] Failed to deliver world broadcast to session={} char={}",
          peer.id(), peer.characterId(), ex);
      return false;
    }
  }

  private static boolean isActiveGameSession(Session peer) {
    return ServerPushEventBroadcaster.isEligible(peer) && peer.channel().isWritable();
  }

  private static boolean meetsEnhanceGradeThreshold(String rawGrade, List<String> gradeOrder) {
    String normalized = normalizeGrade(rawGrade);
    if (normalized.isEmpty()) {
      return false;
    }
    if (gradeOrder != null && !gradeOrder.isEmpty()) {
      int rareIndex = indexOfNormalized(gradeOrder, RARE_THRESHOLD_GRADE);
      if (rareIndex >= 0) {
        return indexOfNormalized(gradeOrder, normalized) >= rareIndex;
      }
    }
    return DEFAULT_RARE_GRADES.contains(normalized);
  }

  private static int indexOfNormalized(List<String> order, String target) {
    for (int i = 0; i < order.size(); i++) {
      if (target.equals(normalizeGrade(order.get(i)))) {
        return i;
      }
    }
    return -1;
  }

  private static Set<String> normalizeGradeSet(Set<String> grades) {
    if (grades == null || grades.isEmpty()) {
      return DEFAULT_RARE_GRADES;
    }
    Set<String> normalized = new LinkedHashSet<>();
    for (String grade : grades) {
      String upper = normalizeGrade(grade);
      if (!upper.isEmpty()) {
        normalized.add(upper);
      }
    }
    return normalized.isEmpty() ? DEFAULT_RARE_GRADES : Set.copyOf(normalized);
  }

  private static String normalizeGrade(String raw) {
    return raw == null ? "" : raw.strip().toUpperCase(Locale.ROOT);
  }

  private static BroadcastResult rejected(Decision decision) {
    return new BroadcastResult(decision, List.of(), 0);
  }
}
