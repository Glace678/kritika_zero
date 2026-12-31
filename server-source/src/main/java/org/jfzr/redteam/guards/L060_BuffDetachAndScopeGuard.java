// 【模块职责】拦截客户端无授权 Buff 自净化请求，并将 0x7E42 状态广播严格收敛至同房间或目标会话。
// 【上下游】次日挂载于 P12CombatReports 四元组解除入口与 ServerListenerRun 调度器推送回调。
// 【线程模型与不变量】并发令牌表与白名单线程安全；默认拒绝非白名单/负面/全局状态解除，绝不信任客户端 detachGlobal。
// 【安全修改指南】修改规则后运行 BuffProjectileSpoofFuzzTest 与 server-source/build.py 验证。
package org.jfzr.redteam.guards;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import org.jfzr.combat.BuffTickScheduler;
import org.jfzr.protocol.P12ConditionalS2cCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.session.Session;
import org.jfzr.session.SessionManager;
import org.jfzr.session.Stage;
import org.jfzr.session.StageRoom;

/**
 * L060 零冲突防御胶囊：阻断客户端自净化负面/全局 Debuff，并将 {@code 0x7E42 ChangeBuffDuration}
 * 推送收敛到目标所属 {@link StageRoom}（或单播目标会话）。
 */
public final class L060_BuffDetachAndScopeGuard {
  public static final String BUFF_GUARD_PROP = "jfzr.l060.buffGuard";
  public static final String SCOPED_BROADCAST_PROP = "jfzr.l060.scopedBuffBroadcast";
  public static final int MAX_BUFF_ID_OR_CAT_CHARS = 128;
  public static final long CLEANSE_TOKEN_TTL_MS = 5_000L;
  public static final Set<String> DEFAULT_CLIENT_CANCELABLE_CATEGORIES =
      Set.of("BUFF_SELF_TOGGLE", "AURA_TOGGLE");

  private static final ConcurrentHashMap<Integer, Long> CLEANSE_TOKENS = new ConcurrentHashMap<>();
  private static final Set<String> EXTRA_CANCELABLE_CATEGORIES = ConcurrentHashMap.newKeySet();
  private static final ConcurrentHashMap<String, Boolean> PROTECTED_BUFF_IDS =
      new ConcurrentHashMap<>();
  private static final ConcurrentHashMap<String, Boolean> GLOBAL_BUFF_IDS =
      new ConcurrentHashMap<>();

  public record DetachDecision(boolean allowed, int removedCount, String reason) {}

  private L060_BuffDetachAndScopeGuard() {}

  public static boolean isBuffGuardEnabled() {
    return Boolean.parseBoolean(System.getProperty(BUFF_GUARD_PROP, "true"));
  }

  public static boolean isScopedBroadcastEnabled() {
    return Boolean.parseBoolean(System.getProperty(SCOPED_BROADCAST_PROP, "true"));
  }

  public static void registerCancelableCategory(String category) {
    if (isValidTokenText(category)) {
      EXTRA_CANCELABLE_CATEGORIES.add(category.trim().toUpperCase(Locale.ROOT));
    }
  }

  public static Set<String> cancelableCategories() {
    Set<String> merged = new HashSet<>(DEFAULT_CLIENT_CANCELABLE_CATEGORIES);
    merged.addAll(EXTRA_CANCELABLE_CATEGORIES);
    return Set.copyOf(merged);
  }

  public static void registerBuffSpec(BuffTickScheduler.BuffSpec spec) {
    if (spec == null || !isValidTokenText(spec.buffId())) {
      return;
    }
    String key = normalizeKey(spec.buffId());
    if (spec.dotPerStack() > 0.0 || spec.global()) {
      PROTECTED_BUFF_IDS.put(key, Boolean.TRUE);
    }
    if (spec.global()) {
      GLOBAL_BUFF_IDS.put(key, Boolean.TRUE);
    }
  }

  public static void authorizeCleanseToken(int actorSerial, long nowMs, long ttlMs) {
    if (actorSerial <= 0 || ttlMs <= 0L) {
      return;
    }
    long expiresAt = saturatingAdd(nowMs, ttlMs);
    CLEANSE_TOKENS.merge(actorSerial, expiresAt, Math::max);
  }

  public static void revokeCleanseToken(int actorSerial) {
    if (actorSerial > 0) {
      CLEANSE_TOKENS.remove(actorSerial);
    }
  }

  public static void resetStateForTests() {
    CLEANSE_TOKENS.clear();
    EXTRA_CANCELABLE_CATEGORIES.clear();
    PROTECTED_BUFF_IDS.clear();
    GLOBAL_BUFF_IDS.clear();
  }

  public static DetachDecision guardedDetachAll(
      Session session,
      BuffTickScheduler scheduler,
      int targetSerial,
      boolean clientRequestedGlobal,
      long nowMs) {
    if (scheduler == null || !isOwnedBySession(session, targetSerial)) {
      return new DetachDecision(false, 0, "DENY_OWNERSHIP_OR_NULL");
    }
    if (!isBuffGuardEnabled()) {
      int removed = scheduler.detachAll(targetSerial, clientRequestedGlobal, nowMs);
      return new DetachDecision(true, removed, "BYPASS_GUARD_DISABLED");
    }
    if (consumeCleanseToken(targetSerial, nowMs)) {
      // 始终忽略客户端传入的 clientRequestedGlobal，保护 global=true 状态不被清除。
      int removed = scheduler.detachAll(targetSerial, false, nowMs);
      return new DetachDecision(true, removed, "ALLOW_CLEANSE_TOKEN");
    }
    List<BuffTickScheduler.BuffSnapshot> active = scheduler.activeBuffs(targetSerial, nowMs);
    int removed = detachCancelableSnapshots(scheduler, targetSerial, active, null, nowMs);
    if (removed > 0) {
      return new DetachDecision(true, removed, "ALLOW_CLIENT_CANCELABLE_WHITELIST");
    }
    return new DetachDecision(false, 0, "DENY_NO_CANCELABLE_BUFF_OR_TOKEN");
  }

  public static DetachDecision guardedDetachById(
      Session session,
      BuffTickScheduler scheduler,
      int targetSerial,
      String buffId,
      int count,
      long nowMs) {
    if (scheduler == null || !isOwnedBySession(session, targetSerial)) {
      return new DetachDecision(false, 0, "DENY_OWNERSHIP_OR_NULL");
    }
    if (!isValidTokenText(buffId) || count <= 0) {
      return new DetachDecision(false, 0, "DENY_INVALID_ARGUMENT");
    }
    if (!isBuffGuardEnabled()) {
      int removed = scheduler.detachById(targetSerial, buffId, count, nowMs);
      return new DetachDecision(true, removed, "BYPASS_GUARD_DISABLED");
    }
    BuffTickScheduler.BuffSnapshot target =
        findById(scheduler.activeBuffs(targetSerial, nowMs), buffId);
    if (target == null) {
      return new DetachDecision(false, 0, "DENY_BUFF_NOT_FOUND");
    }
    if (isClientCancelable(target)) {
      int removed = scheduler.detachById(targetSerial, buffId, count, nowMs);
      return new DetachDecision(true, removed, "ALLOW_CLIENT_CANCELABLE_WHITELIST");
    }
    if (!isRegisteredGlobal(target.buffId()) && consumeCleanseToken(targetSerial, nowMs)) {
      int removed = scheduler.detachById(targetSerial, buffId, count, nowMs);
      return new DetachDecision(true, removed, "ALLOW_CLEANSE_TOKEN");
    }
    return new DetachDecision(false, 0, "DENY_PROTECTED_OR_UNAUTHORIZED_BUFF");
  }

  public static DetachDecision guardedDetachBySerial(
      Session session,
      BuffTickScheduler scheduler,
      int targetSerial,
      int buffSerial,
      long nowMs) {
    if (scheduler == null || !isOwnedBySession(session, targetSerial)) {
      return new DetachDecision(false, 0, "DENY_OWNERSHIP_OR_NULL");
    }
    if (!isBuffGuardEnabled()) {
      boolean ok = scheduler.detachBySerial(targetSerial, buffSerial, nowMs);
      return new DetachDecision(true, ok ? 1 : 0, "BYPASS_GUARD_DISABLED");
    }
    BuffTickScheduler.BuffSnapshot target =
        findBySerial(scheduler.activeBuffs(targetSerial, nowMs), buffSerial);
    if (target == null) {
      return new DetachDecision(false, 0, "DENY_BUFF_NOT_FOUND");
    }
    if (isClientCancelable(target)) {
      boolean ok = scheduler.detachBySerial(targetSerial, buffSerial, nowMs);
      return new DetachDecision(true, ok ? 1 : 0, "ALLOW_CLIENT_CANCELABLE_WHITELIST");
    }
    if (!isRegisteredGlobal(target.buffId()) && consumeCleanseToken(targetSerial, nowMs)) {
      boolean ok = scheduler.detachBySerial(targetSerial, buffSerial, nowMs);
      return new DetachDecision(true, ok ? 1 : 0, "ALLOW_CLEANSE_TOKEN");
    }
    return new DetachDecision(false, 0, "DENY_PROTECTED_OR_UNAUTHORIZED_BUFF");
  }

  public static DetachDecision guardedDetachByCategory(
      Session session,
      BuffTickScheduler scheduler,
      int targetSerial,
      String category,
      long nowMs) {
    if (scheduler == null || !isOwnedBySession(session, targetSerial)) {
      return new DetachDecision(false, 0, "DENY_OWNERSHIP_OR_NULL");
    }
    if (!isValidTokenText(category)) {
      return new DetachDecision(false, 0, "DENY_INVALID_ARGUMENT");
    }
    if (!isBuffGuardEnabled()) {
      int removed = scheduler.detachByCategory(targetSerial, category, nowMs);
      return new DetachDecision(true, removed, "BYPASS_GUARD_DISABLED");
    }
    List<BuffTickScheduler.BuffSnapshot> active = scheduler.activeBuffs(targetSerial, nowMs);
    if (isCancelableCategory(category)) {
      int removed = detachCancelableSnapshots(scheduler, targetSerial, active, category, nowMs);
      if (removed > 0) {
        return new DetachDecision(true, removed, "ALLOW_CLIENT_CANCELABLE_WHITELIST");
      }
      return new DetachDecision(false, 0, "DENY_NO_CANCELABLE_BUFF_OR_TOKEN");
    }
    if (consumeCleanseToken(targetSerial, nowMs)) {
      int removed = detachNonGlobalByCategory(scheduler, targetSerial, active, category, nowMs);
      return new DetachDecision(true, removed, "ALLOW_CLEANSE_TOKEN");
    }
    return new DetachDecision(false, 0, "DENY_CATEGORY_NOT_CANCELABLE");
  }

  public static int extractActorSerialFromBuffPacket(Packet packet) {
    if (packet == null
        || packet.opcode() != P12ConditionalS2cCodec.OP_CHANGE_BUFF_DURATION
        || packet.body() == null
        || packet.body().length < 4) {
      return 0;
    }
    return (int) new PacketReader(packet.body()).u32();
  }

  public static void emitScopedBuffPacket(
      SessionManager sessions,
      int actorSerial,
      Packet packet,
      BiConsumer<Session, Packet> sender) {
    if (sessions == null || packet == null || sender == null) {
      return;
    }
    if (!isScopedBroadcastEnabled()) {
      emitLegacyBroadcast(sessions, packet, sender);
      return;
    }
    if (actorSerial <= 0) {
      return;
    }
    Session target = findSessionByPlayerSerial(sessions, actorSerial);
    if (target == null) {
      return;
    }
    StageRoom targetRoom = target.stageRoom();
    if (targetRoom == null) {
      if (isDeliverableGameSession(target)) {
        sender.accept(target, packet);
      }
      return;
    }
    for (Session candidate : sessions.byStage(Stage.GAME)) {
      if (isDeliverableGameSession(candidate) && isSameRoomScope(target, targetRoom, candidate)) {
        sender.accept(candidate, packet);
      }
    }
  }

  public static Consumer<Packet> createScopedEmitter(
      SessionManager sessions, BiConsumer<Session, Packet> sender) {
    return packet -> {
      int actorSerial = extractActorSerialFromBuffPacket(packet);
      emitScopedBuffPacket(sessions, actorSerial, packet, sender);
    };
  }

  private static void emitLegacyBroadcast(
      SessionManager sessions, Packet packet, BiConsumer<Session, Packet> sender) {
    for (Session candidate : sessions.byStage(Stage.GAME)) {
      if (isDeliverableGameSession(candidate)) {
        sender.accept(candidate, packet);
      }
    }
  }

  private static boolean isOwnedBySession(Session session, int targetSerial) {
    return session != null && session.playerSerial() > 0 && session.playerSerial() == targetSerial;
  }

  private static boolean isValidTokenText(String text) {
    return text != null && !text.isBlank() && text.length() <= MAX_BUFF_ID_OR_CAT_CHARS;
  }

  private static boolean isCancelableCategory(String category) {
    if (category == null || category.isBlank()) {
      return false;
    }
    String normalized = category.trim().toUpperCase(Locale.ROOT);
    return DEFAULT_CLIENT_CANCELABLE_CATEGORIES.contains(normalized)
        || EXTRA_CANCELABLE_CATEGORIES.contains(normalized);
  }

  private static boolean isClientCancelable(BuffTickScheduler.BuffSnapshot snapshot) {
    if (snapshot == null || !isCancelableCategory(snapshot.category())) {
      return false;
    }
    String key = normalizeKey(snapshot.buffId());
    return !PROTECTED_BUFF_IDS.containsKey(key) && !GLOBAL_BUFF_IDS.containsKey(key);
  }

  private static boolean isRegisteredGlobal(String buffId) {
    return buffId != null && GLOBAL_BUFF_IDS.containsKey(normalizeKey(buffId));
  }

  private static String normalizeKey(String raw) {
    return raw == null ? "" : raw.trim().toUpperCase(Locale.ROOT);
  }

  private static boolean consumeCleanseToken(int actorSerial, long nowMs) {
    AtomicBoolean consumed = new AtomicBoolean(false);
    CLEANSE_TOKENS.computeIfPresent(
        actorSerial,
        (ignored, expiryMs) -> {
          if (nowMs <= expiryMs) {
            consumed.set(true);
          }
          return null;
        });
    return consumed.get();
  }

  private static int detachCancelableSnapshots(
      BuffTickScheduler scheduler,
      int targetSerial,
      List<BuffTickScheduler.BuffSnapshot> active,
      String categoryFilter,
      long nowMs) {
    List<Integer> serials = new ArrayList<>();
    for (BuffTickScheduler.BuffSnapshot snap : active) {
      if (categoryFilter != null && !categoryFilter.equalsIgnoreCase(snap.category())) {
        continue;
      }
      if (isClientCancelable(snap)) {
        serials.add(snap.buffSerial());
      }
    }
    int removed = 0;
    for (int buffSerial : serials) {
      if (scheduler.detachBySerial(targetSerial, buffSerial, nowMs)) {
        removed++;
      }
    }
    return removed;
  }

  private static int detachNonGlobalByCategory(
      BuffTickScheduler scheduler,
      int targetSerial,
      List<BuffTickScheduler.BuffSnapshot> active,
      String category,
      long nowMs) {
    int removed = 0;
    for (BuffTickScheduler.BuffSnapshot snap : active) {
      if (category.equalsIgnoreCase(snap.category())
          && !isRegisteredGlobal(snap.buffId())
          && scheduler.detachBySerial(targetSerial, snap.buffSerial(), nowMs)) {
        removed++;
      }
    }
    return removed;
  }

  private static BuffTickScheduler.BuffSnapshot findById(
      List<BuffTickScheduler.BuffSnapshot> active, String buffId) {
    for (BuffTickScheduler.BuffSnapshot snap : active) {
      if (buffId.equals(snap.buffId())) {
        return snap;
      }
    }
    return null;
  }

  private static BuffTickScheduler.BuffSnapshot findBySerial(
      List<BuffTickScheduler.BuffSnapshot> active, int buffSerial) {
    for (BuffTickScheduler.BuffSnapshot snap : active) {
      if (snap.buffSerial() == buffSerial) {
        return snap;
      }
    }
    return null;
  }

  private static Session findSessionByPlayerSerial(SessionManager sessions, int actorSerial) {
    for (Session session : sessions.byStage(Stage.GAME)) {
      if (session.playerSerial() == actorSerial) {
        return session;
      }
    }
    return null;
  }

  private static boolean isDeliverableGameSession(Session session) {
    return session != null
        && session.stage() == Stage.GAME
        && session.characterId() > 0
        && !session.isRevoked()
        && session.channel() != null
        && session.channel().isActive();
  }

  private static boolean isSameRoomScope(
      Session target, StageRoom targetRoom, Session candidate) {
    if (candidate == target) {
      return true;
    }
    if (candidate.stageRoom() == targetRoom) {
      return true;
    }
    String runId = target.dungeonRunId();
    return runId != null && !runId.isBlank() && runId.equals(candidate.dungeonRunId());
  }

  private static long saturatingAdd(long base, long delta) {
    long sum = base + delta;
    if (((base ^ sum) & (delta ^ sum)) < 0L) {
      return delta >= 0L ? Long.MAX_VALUE : Long.MIN_VALUE;
    }
    return sum;
  }
}
