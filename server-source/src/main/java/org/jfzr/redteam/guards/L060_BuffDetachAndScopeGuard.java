// 【模块职责】拦截客户端无授权 Buff 自净化请求，并将 0x7E42 状态广播严格收敛至同房间或目标会话。
// 【上下游】次日挂载于 P12CombatReports 四元组解除入口与 ServerListenerRun 调度器推送回调。
// 【线程模型与不变量】并发令牌表与白名单线程安全；默认拒绝非白名单/负面/全局状态解除，绝不信任客户端 detachGlobal。
// 【安全修改指南】修改规则后运行 BuffProjectileSpoofFuzzTest 与 server-source/build.py 验证。
package org.jfzr.redteam.guards;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import org.jfzr.combat.BuffTickScheduler;
import org.jfzr.protocol.P12ConditionalS2cCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.protocol.StageCombatState;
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
  public static final int MAX_CLEANSE_TOKENS = 4096;
  public static final Set<String> DEFAULT_CLIENT_CANCELABLE_CATEGORIES =
      Set.of("BUFF_SELF_TOGGLE", "AURA_TOGGLE");

  private static final Object CLEANSE_TOKEN_LOCK = new Object();
  private static int cleanseTokenWrites;
  private static final ConcurrentHashMap<Integer, Long> CLEANSE_TOKENS = new ConcurrentHashMap<>();
  private static final Set<String> EXTRA_CANCELABLE_CATEGORIES = ConcurrentHashMap.newKeySet();
  private static final ConcurrentHashMap<String, Boolean> PROTECTED_BUFF_IDS =
      new ConcurrentHashMap<>();
  private static final ConcurrentHashMap<String, Boolean> GLOBAL_BUFF_IDS =
      new ConcurrentHashMap<>();
  private static final Field ACTOR_BUFFS_FIELD = resolveActorBuffsField();
  private static final Field ACTIVE_BUFF_SPEC_FIELD = resolveActiveBuffSpecField();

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
    synchronized (CLEANSE_TOKEN_LOCK) {
      if ((++cleanseTokenWrites & 63) == 0) {
        pruneExpiredCleanseTokens(nowMs);
      }
      if (!CLEANSE_TOKENS.containsKey(actorSerial) && CLEANSE_TOKENS.size() >= MAX_CLEANSE_TOKENS) {
        pruneExpiredCleanseTokens(nowMs);
        if (CLEANSE_TOKENS.size() >= MAX_CLEANSE_TOKENS) {
          evictEarliestCleanseToken();
        }
      }
      CLEANSE_TOKENS.merge(actorSerial, expiresAt, Math::max);
    }
  }

  public static int cleanseTokenCount() {
    return CLEANSE_TOKENS.size();
  }

  public static void revokeCleanseToken(int actorSerial) {
    if (actorSerial > 0) {
      CLEANSE_TOKENS.remove(actorSerial);
    }
  }

  public static void resetStateForTests() {
    synchronized (CLEANSE_TOKEN_LOCK) {
      CLEANSE_TOKENS.clear();
      cleanseTokenWrites = 0;
    }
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
    if (isClientCancelable(scheduler, targetSerial, target)) {
      int removed = scheduler.detachById(targetSerial, buffId, count, nowMs);
      return new DetachDecision(true, removed, "ALLOW_CLIENT_CANCELABLE_WHITELIST");
    }
    if (!isGlobalBuff(scheduler, targetSerial, target) && consumeCleanseToken(targetSerial, nowMs)) {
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
    if (isClientCancelable(scheduler, targetSerial, target)) {
      boolean ok = scheduler.detachBySerial(targetSerial, buffSerial, nowMs);
      return new DetachDecision(true, ok ? 1 : 0, "ALLOW_CLIENT_CANCELABLE_WHITELIST");
    }
    if (!isGlobalBuff(scheduler, targetSerial, target) && consumeCleanseToken(targetSerial, nowMs)) {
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
    List<BuffTickScheduler.BuffSnapshot> cleanable =
        findNonGlobalByCategory(scheduler, targetSerial, active, category);
    if (!cleanable.isEmpty() && consumeCleanseToken(targetSerial, nowMs)) {
      int removed = detachSnapshots(scheduler, targetSerial, cleanable, nowMs);
      return new DetachDecision(removed > 0, removed, "ALLOW_CLEANSE_TOKEN");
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
      emitNonPlayerScopedBuffPacket(sessions, actorSerial, packet, sender);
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

  private static boolean isClientCancelable(
      BuffTickScheduler scheduler, int targetSerial, BuffTickScheduler.BuffSnapshot snapshot) {
    if (snapshot == null || !isCancelableCategory(snapshot.category())) {
      return false;
    }
    String key = normalizeKey(snapshot.buffId());
    return !PROTECTED_BUFF_IDS.containsKey(key) && !isGlobalBuff(scheduler, targetSerial, snapshot);
  }

  private static boolean isGlobalBuff(
      BuffTickScheduler scheduler, int targetSerial, BuffTickScheduler.BuffSnapshot snapshot) {
    if (snapshot == null) {
      return false;
    }
    return isRegisteredGlobal(snapshot.buffId())
        || isGlobalInScheduler(scheduler, targetSerial, snapshot.buffSerial());
  }

  private static boolean isRegisteredGlobal(String buffId) {
    return buffId != null && GLOBAL_BUFF_IDS.containsKey(normalizeKey(buffId));
  }

  private static boolean isGlobalInScheduler(
      BuffTickScheduler scheduler, int actorSerial, int buffSerial) {
    if (scheduler == null || ACTOR_BUFFS_FIELD == null || ACTIVE_BUFF_SPEC_FIELD == null) {
      return true;
    }
    try {
      synchronized (scheduler) {
        @SuppressWarnings("unchecked")
        ConcurrentHashMap<Integer, Map<Integer, ?>> actorBuffs =
            (ConcurrentHashMap<Integer, Map<Integer, ?>>) ACTOR_BUFFS_FIELD.get(scheduler);
        Map<Integer, ?> map = actorBuffs == null ? null : actorBuffs.get(actorSerial);
        Object activeBuff = map == null ? null : map.get(buffSerial);
        if (activeBuff == null) {
          return false;
        }
        Object specObj = ACTIVE_BUFF_SPEC_FIELD.get(activeBuff);
        return specObj instanceof BuffTickScheduler.BuffSpec spec && spec.global();
      }
    } catch (ReflectiveOperationException failure) {
      return true;
    }
  }

  private static Field resolveActorBuffsField() {
    try {
      Field field = BuffTickScheduler.class.getDeclaredField("actorBuffs");
      field.setAccessible(true);
      return field;
    } catch (ReflectiveOperationException failure) {
      return null;
    }
  }

  private static Field resolveActiveBuffSpecField() {
    try {
      for (Class<?> nested : BuffTickScheduler.class.getDeclaredClasses()) {
        if ("ActiveBuff".equals(nested.getSimpleName())) {
          Field field = nested.getDeclaredField("spec");
          field.setAccessible(true);
          return field;
        }
      }
      return null;
    } catch (ReflectiveOperationException failure) {
      return null;
    }
  }

  private static void pruneExpiredCleanseTokens(long nowMs) {
    CLEANSE_TOKENS.entrySet().removeIf(entry -> entry.getValue() < nowMs);
  }

  private static void evictEarliestCleanseToken() {
    Integer victimKey = null;
    long earliestExpiry = Long.MAX_VALUE;
    for (Map.Entry<Integer, Long> entry : CLEANSE_TOKENS.entrySet()) {
      if (victimKey == null || entry.getValue() < earliestExpiry) {
        victimKey = entry.getKey();
        earliestExpiry = entry.getValue();
      }
    }
    if (victimKey != null) {
      CLEANSE_TOKENS.remove(victimKey);
    }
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
      if (isClientCancelable(scheduler, targetSerial, snap)) {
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

  private static List<BuffTickScheduler.BuffSnapshot> findNonGlobalByCategory(
      BuffTickScheduler scheduler,
      int targetSerial,
      List<BuffTickScheduler.BuffSnapshot> active,
      String category) {
    List<BuffTickScheduler.BuffSnapshot> matched = new ArrayList<>();
    for (BuffTickScheduler.BuffSnapshot snap : active) {
      if (category.equalsIgnoreCase(snap.category())
          && !isGlobalBuff(scheduler, targetSerial, snap)) {
        matched.add(snap);
      }
    }
    return matched;
  }

  private static int detachSnapshots(
      BuffTickScheduler scheduler,
      int targetSerial,
      List<BuffTickScheduler.BuffSnapshot> snapshots,
      long nowMs) {
    int removed = 0;
    for (BuffTickScheduler.BuffSnapshot snap : snapshots) {
      if (scheduler.detachBySerial(targetSerial, snap.buffSerial(), nowMs)) {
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

  private static void emitNonPlayerScopedBuffPacket(
      SessionManager sessions,
      int actorSerial,
      Packet packet,
      BiConsumer<Session, Packet> sender) {
    List<Session> gameSessions = sessions.byStage(Stage.GAME);
    List<Session> owners = findNonPlayerOwners(gameSessions, actorSerial);
    if (!owners.isEmpty()) {
      deliverToOwnerScopes(gameSessions, owners, packet, sender);
      return;
    }
    List<Session> dungeonTargets = collectActiveDungeonSessions(gameSessions);
    List<Session> recipients =
        dungeonTargets.isEmpty() ? collectCombatStageSessions(gameSessions) : dungeonTargets;
    for (Session recipient : recipients) {
      sender.accept(recipient, packet);
    }
  }

  private static List<Session> findNonPlayerOwners(List<Session> gameSessions, int actorSerial) {
    List<Session> owners = new ArrayList<>();
    for (Session candidate : gameSessions) {
      if (isDeliverableGameSession(candidate) && sessionOwnsNonPlayerActor(candidate, actorSerial)) {
        owners.add(candidate);
      }
    }
    return owners;
  }

  private static boolean sessionOwnsNonPlayerActor(Session session, int actorSerial) {
    if (session.questNpcId(actorSerial) != null || session.isTrialMentor(actorSerial)) {
      return true;
    }
    StageRoom room = session.stageRoom();
    StageCombatState.EntryRoster roster = room == null ? null : room.initialRoster();
    return roster != null && roster.actors().containsKey(actorSerial);
  }

  private static void deliverToOwnerScopes(
      List<Session> gameSessions,
      List<Session> owners,
      Packet packet,
      BiConsumer<Session, Packet> sender) {
    Set<String> deliveredIds = new HashSet<>();
    for (Session owner : owners) {
      StageRoom ownerRoom = owner.stageRoom();
      for (Session candidate : gameSessions) {
        if (!isDeliverableGameSession(candidate) || deliveredIds.contains(candidate.id())) {
          continue;
        }
        if (ownerRoom == null ? candidate == owner : isSameRoomScope(owner, ownerRoom, candidate)) {
          deliveredIds.add(candidate.id());
          sender.accept(candidate, packet);
        }
      }
    }
  }

  private static List<Session> collectActiveDungeonSessions(List<Session> gameSessions) {
    List<Session> targets = new ArrayList<>();
    for (Session candidate : gameSessions) {
      String runId = candidate.dungeonRunId();
      if (isDeliverableGameSession(candidate) && runId != null && !runId.isBlank()) {
        targets.add(candidate);
      }
    }
    return targets;
  }

  private static List<Session> collectCombatStageSessions(List<Session> gameSessions) {
    List<Session> targets = new ArrayList<>();
    for (Session candidate : gameSessions) {
      if (isDeliverableGameSession(candidate)
          && !candidate.villageEntry()
          && candidate.stageRoom() != null) {
        targets.add(candidate);
      }
    }
    return targets;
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
