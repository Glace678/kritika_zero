/* 【模块职责】封装 L020 18 条社交/公会/待办/成就/图鉴敏感帧脱敏判定、受众主体 OID 零信任断言与只读审计指标。
 * 【上游入口与下游输出】诊断日志调用 isSensitive/preview 脱敏；推帧链路经 bindSession/assertAudience/guardedSend 拦截错投后下发。
 * 【线程模型与不变量】线程安全（ConcurrentHashMap + AtomicLong）；严格 fail-closed，任何缺失 OID、失活或纪元不匹配均拒绝下发。
 * 【安全修改指南（供人类与轻量 AI 阅读）】增删敏感 opcode 或断言顺序后运行 L020FramePrivacyGuardTest 并核对 docs/expansion_wiring/L020_wiring.md。
 */

package org.jfzr.expansion.l020;

import io.netty.channel.Channel;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BiConsumer;
import org.jfzr.protocol.FramePrivacy;
import org.jfzr.protocol.Packet;
import org.jfzr.session.Session;

public final class L020FramePrivacyGuard_PR872 {
  public static final String REDACTED_TOKEN = "[redacted]";

  // 好友/挚友社交推帧（6 条）
  public static final int OP_CHANGE_FRIEND_INFO = 4532;
  public static final int OP_UPDATE_BEST_FRIEND_GIFT_COUNT = 6376;
  public static final int OP_BEST_FRIEND_LIST = 21816;
  public static final int OP_CHANGE_FRIEND_APPLY_INFO = 28430;
  public static final int OP_INIT_FRIEND = 40550;
  public static final int OP_UPDATE_BEST_FRIEND_ONLINE = 65135;

  // 公会推帧与机密公告（5 条）
  public static final int OP_MEMBER_INFO_CHANGED = 10534;
  public static final int OP_MY_GUILD_INFO_CHANGED = 15365;
  public static final int OP_GUILD_MASTER_CHANGED = 15682;
  public static final int OP_NOTICE_GUILD_CONTRIBUTION = 48785;
  public static final int OP_GUILD_NOTICE_CHANGED = 58171;

  // 每日待办推帧（3 条）
  public static final int OP_ACTIVE_DAILY_TODO_CHANGED = 3672;
  public static final int OP_DAILY_TODO_COMPLETE = 21892;
  public static final int OP_ACCEPTED_DAILY_TODO = 36658;

  // 成就与称号红点推帧（2 条）
  public static final int OP_PARTIAL_DAILY_TODO_ACHIEVEMENT = 16947;
  public static final int OP_CHANGE_TITLE_SUBGROUP_STEP_REWARD = 58618;

  // 图鉴收集同步推帧（2 条）
  public static final int OP_SYNC_ITEM_COLLECTION_INFO = 40885;
  public static final int OP_SUMMON_NPC_COLLECT_COUNTS_CHANGED = 43500;

  // 师徒状态推帧（2 条）
  public static final int OP_TOTAL_MENTORING_INFO_CHANGE = 48288;
  public static final int OP_OPPONENT_MENTORING_BREAK_DENIED = 57063;

  private static final Set<Integer> SENSITIVE_OPCODES = buildSensitiveOpcodeSet();
  private static final AtomicLong GLOBAL_REDACTION_HITS = new AtomicLong();

  private final ConcurrentHashMap<String, SessionBinding> bindings = new ConcurrentHashMap<>();
  private final AtomicLong epochSequence = new AtomicLong();
  private final AtomicLong allowedFrames = new AtomicLong();
  private final AtomicLong crossCharacterBlocked = new AtomicLong();
  private final AtomicLong crossAccountBlocked = new AtomicLong();
  private final AtomicLong staleOrInactiveBlocked = new AtomicLong();
  private final AtomicLong invalidSubjectBlocked = new AtomicLong();
  private final AtomicLong redactionHits = new AtomicLong();

  public record AudienceSubject(long accountId, int characterId, long sessionEpoch) {}

  public enum RejectReason {
    NONE,
    INVALID_SUBJECT,
    SESSION_INACTIVE,
    CROSS_ACCOUNT,
    CROSS_CHARACTER,
    STALE_EPOCH
  }

  public record AudienceDecision(boolean allowed, RejectReason reason) {
    public static AudienceDecision allow() {
      return new AudienceDecision(true, RejectReason.NONE);
    }

    public static AudienceDecision reject(RejectReason reason) {
      return new AudienceDecision(false, reason);
    }
  }

  public record AuditMetrics(
      long allowedFrames,
      long crossCharacterBlocked,
      long crossAccountBlocked,
      long staleOrInactiveBlocked,
      long invalidSubjectBlocked,
      long redactionHits) {
    public long totalBlocked() {
      return crossCharacterBlocked
          + crossAccountBlocked
          + staleOrInactiveBlocked
          + invalidSubjectBlocked;
    }
  }

  private record SessionBinding(Session session, long accountId, int characterId, long epoch) {}

  private static Set<Integer> buildSensitiveOpcodeSet() {
    LinkedHashSet<Integer> opcodes = new LinkedHashSet<>(24);
    opcodes.add(OP_CHANGE_FRIEND_INFO);
    opcodes.add(OP_UPDATE_BEST_FRIEND_GIFT_COUNT);
    opcodes.add(OP_BEST_FRIEND_LIST);
    opcodes.add(OP_CHANGE_FRIEND_APPLY_INFO);
    opcodes.add(OP_INIT_FRIEND);
    opcodes.add(OP_UPDATE_BEST_FRIEND_ONLINE);
    opcodes.add(OP_MEMBER_INFO_CHANGED);
    opcodes.add(OP_MY_GUILD_INFO_CHANGED);
    opcodes.add(OP_GUILD_MASTER_CHANGED);
    opcodes.add(OP_NOTICE_GUILD_CONTRIBUTION);
    opcodes.add(OP_GUILD_NOTICE_CHANGED);
    opcodes.add(OP_ACTIVE_DAILY_TODO_CHANGED);
    opcodes.add(OP_DAILY_TODO_COMPLETE);
    opcodes.add(OP_ACCEPTED_DAILY_TODO);
    opcodes.add(OP_PARTIAL_DAILY_TODO_ACHIEVEMENT);
    opcodes.add(OP_CHANGE_TITLE_SUBGROUP_STEP_REWARD);
    opcodes.add(OP_SYNC_ITEM_COLLECTION_INFO);
    opcodes.add(OP_SUMMON_NPC_COLLECT_COUNTS_CHANGED);
    opcodes.add(OP_TOTAL_MENTORING_INFO_CHANGE);
    opcodes.add(OP_OPPONENT_MENTORING_BREAK_DENIED);
    return Collections.unmodifiableSet(opcodes);
  }

  public static Set<Integer> sensitiveOpcodes() {
    return SENSITIVE_OPCODES;
  }

  public static boolean isSensitive(int op) {
    return SENSITIVE_OPCODES.contains(op);
  }

  public static String preview(int op, byte[] data) {
    if (isSensitive(op)) {
      GLOBAL_REDACTION_HITS.incrementAndGet();
      return REDACTED_TOKEN;
    }
    byte[] safeData = data == null ? new byte[0] : data;
    return FramePrivacy.preview(op, safeData);
  }

  public static long globalRedactionHits() {
    return GLOBAL_REDACTION_HITS.get();
  }

  public String inspectPreview(int op, byte[] data) {
    if (isSensitive(op)) {
      redactionHits.incrementAndGet();
      GLOBAL_REDACTION_HITS.incrementAndGet();
      return REDACTED_TOKEN;
    }
    byte[] safeData = data == null ? new byte[0] : data;
    return FramePrivacy.preview(op, safeData);
  }

  public AudienceSubject bindSession(Session session) {
    Optional<AudienceSubject> bound = tryBindSession(session);
    if (bound.isEmpty()) {
      throw new IllegalStateException("Cannot bind inactive or unbound session for L020 guard");
    }
    return bound.get();
  }

  public Optional<AudienceSubject> tryBindSession(Session session) {
    if (!isSessionActive(session)) {
      return Optional.empty();
    }
    String sessionId = session.id();
    long accountId = session.accountId();
    int characterId = session.characterId();
    if (sessionId == null || sessionId.isBlank() || accountId <= 0L || characterId <= 0) {
      return Optional.empty();
    }
    long epoch = epochSequence.incrementAndGet();
    bindings.put(sessionId, new SessionBinding(session, accountId, characterId, epoch));
    return Optional.of(new AudienceSubject(accountId, characterId, epoch));
  }

  public void unbindSession(Session session) {
    if (session == null || session.id() == null) {
      return;
    }
    bindings.computeIfPresent(
        session.id(), (id, existing) -> existing.session() == session ? null : existing);
  }

  public long currentEpoch(Session session) {
    if (session == null || session.id() == null) {
      return 0L;
    }
    SessionBinding binding = bindings.get(session.id());
    if (binding == null || binding.session() != session) {
      return 0L;
    }
    return binding.epoch();
  }

  public AudienceDecision assertAudience(Session target, AudienceSubject expected) {
    AudienceDecision decision = evaluateAudience(target, expected);
    if (!decision.allowed()) {
      recordRejection(decision.reason());
    }
    return decision;
  }

  public boolean guardedSend(
      Session target,
      AudienceSubject expected,
      int opcode,
      byte[] payload,
      BiConsumer<Session, Packet> sender) {
    if (payload == null) {
      invalidSubjectBlocked.incrementAndGet();
      return false;
    }
    return guardedSend(target, expected, new Packet(opcode, payload), sender);
  }

  public boolean guardedSend(
      Session target,
      AudienceSubject expected,
      Packet packet,
      BiConsumer<Session, Packet> sender) {
    if (packet == null || sender == null) {
      invalidSubjectBlocked.incrementAndGet();
      return false;
    }
    AudienceDecision decision = evaluateAudience(target, expected);
    if (!decision.allowed()) {
      recordRejection(decision.reason());
      return false;
    }
    allowedFrames.incrementAndGet();
    sender.accept(target, packet);
    return true;
  }

  public AuditMetrics metrics() {
    return new AuditMetrics(
        allowedFrames.get(),
        crossCharacterBlocked.get(),
        crossAccountBlocked.get(),
        staleOrInactiveBlocked.get(),
        invalidSubjectBlocked.get(),
        redactionHits.get());
  }

  private AudienceDecision evaluateAudience(Session target, AudienceSubject expected) {
    if (!isValidSubject(expected)) {
      return AudienceDecision.reject(RejectReason.INVALID_SUBJECT);
    }
    if (!isSessionActive(target)) {
      return AudienceDecision.reject(RejectReason.SESSION_INACTIVE);
    }
    if (target.accountId() <= 0L || target.characterId() <= 0) {
      return AudienceDecision.reject(RejectReason.INVALID_SUBJECT);
    }
    if (target.accountId() != expected.accountId()) {
      return AudienceDecision.reject(RejectReason.CROSS_ACCOUNT);
    }
    if (target.characterId() != expected.characterId()) {
      return AudienceDecision.reject(RejectReason.CROSS_CHARACTER);
    }
    if (!matchesBoundEpoch(target, expected)) {
      return AudienceDecision.reject(RejectReason.STALE_EPOCH);
    }
    return AudienceDecision.allow();
  }

  private boolean matchesBoundEpoch(Session target, AudienceSubject expected) {
    String sessionId = target.id();
    if (sessionId == null || sessionId.isBlank()) {
      return false;
    }
    SessionBinding binding = bindings.get(sessionId);
    if (binding == null || binding.session() != target) {
      return false;
    }
    return binding.accountId() == expected.accountId()
        && binding.characterId() == expected.characterId()
        && binding.epoch() == expected.sessionEpoch();
  }

  private static boolean isValidSubject(AudienceSubject subject) {
    return subject != null
        && subject.accountId() > 0L
        && subject.characterId() > 0
        && subject.sessionEpoch() > 0L;
  }

  private static boolean isSessionActive(Session session) {
    if (session == null || session.isRevoked()) {
      return false;
    }
    Channel channel = session.channel();
    return channel != null && channel.isActive();
  }

  private void recordRejection(RejectReason reason) {
    switch (reason) {
      case CROSS_CHARACTER -> crossCharacterBlocked.incrementAndGet();
      case CROSS_ACCOUNT -> crossAccountBlocked.incrementAndGet();
      case SESSION_INACTIVE, STALE_EPOCH -> staleOrInactiveBlocked.incrementAndGet();
      case INVALID_SUBJECT -> invalidSubjectBlocked.incrementAndGet();
      case NONE -> {}
    }
  }
}
