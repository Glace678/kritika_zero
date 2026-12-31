/* 【模块职责】单一权威 L020 隐私与受众零信任门禁：覆盖全部 23 条敏感协议（18 条 L020 目标协议 + 5 条关联社交/公会/成就协议）的诊断日志脱敏、受众 OID 零信任断言与只读审计计数。
 * 【上游入口与下游输出】FramePrivacy 诊断日志委派 isSensitive/preview 脱敏；L020SocialPushFacade 及 4 套 L020 推送模块共享同一实例，所有出队帧经 guardedSend/authorize 校验后下发。
 * 【线程模型与不变量】线程安全（ConcurrentHashMap + AtomicLong）；严格 fail-closed，任何缺失 OID、失活会话、跨账号、跨角色或旧纪元帧一律拒绝并递增审计计数。
 * 【安全修改指南（供人类与轻量 AI 阅读）】增删敏感 opcode 或调整受众断言顺序后运行 L020FramePrivacyGuardTest 与 L020TitleCollectionPushTest，并核对 docs/expansion_wiring/L020_wiring.md。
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

/**
 * Single authoritative privacy redaction and zero-trust audience guard for all 23 L020 sensitive
 * opcodes (18 L020 target opcodes + 5 retained related social/guild/achievement opcodes).
 */
public final class L020FramePrivacyGuard {
  public static final String REDACTED_TOKEN = "[redacted]";

  // =========================================================================
  // L020 目标协议（18 条）
  // =========================================================================

  // 1. 好友与师徒目标推帧（4 条）
  public static final int OP_CHANGE_FRIEND_INFO = 0x11B4; // 4532 FriendSystem::ChangeFriendInfo
  public static final int OP_CHANGE_FRIEND_APPLY_INFO = 0x6F0E; // 28430 FriendSystem::ChangeFriendApplyInfo
  public static final int OP_UPDATE_BEST_FRIEND_ONLINE = 0xFE6F; // 65135 FriendSystem::UpdateBestFriendOnLine
  public static final int OP_MENTORING_INFO_CHANGE = 0xEBEA; // 60394 FriendSystem::MentoringInfoChange

  // 2. 公会轻量实时目标推帧（4 条）
  public static final int OP_MEMBER_INFO_CHANGED = 0x2926; // 10534 GuildSystem::MemberInfoChanged
  public static final int OP_MY_GUILD_INFO_CHANGED = 0x3C05; // 15365 GuildSystem::MyGuildInfoChanged
  public static final int OP_NOTICE_GUILD_CONTRIBUTION = 0xBE91; // 48785 GuildSystem::NoticeGuildContribution
  public static final int OP_GUILD_NOTICE_CHANGED = 0xE33B; // 58171 GuildSystem::GuildNoticeChanged

  // 3. 每日待办与战令目标推帧（4 条）
  public static final int OP_ACTIVE_DAILY_TODO_CHANGED = 0x0E58; // 3672 DailyTodoSystem::ActiveDailyTodoChanged
  public static final int OP_DAILY_TODO_COMPLETE = 0x5584; // 21892 DailyTodoSystem::DailyTodoComplete
  public static final int OP_ACCEPTED_DAILY_TODO = 0x8F32; // 36658 DailyTodoSystem::AcceptedDailyTodo
  public static final int OP_SYNC_BATTLE_PASS = 0xF95E; // 63838 BattlePassSystem::SyncBattlePass

  // 4. 称号与图鉴目标推帧（6 条）
  public static final int OP_COMPLETE_TITLE_SUB_GROUP = 0x297C; // 10620 TitleSystem::CompleteTitleSubGroup
  public static final int OP_CHANGE_TITLE_SUBGROUP_STEP_REWARD = 0xE4FA; // 58618 TitleSystem::ChangeTitleSubGroupStepReward
  public static final int OP_PARTIAL_LIST_PLAYERS_ACTIVE_TITLES = 0xEC12; // 60434 (Root)::PartialListPlayersActiveTitles
  public static final int OP_SYNC_ITEM_COLLECTION_INFO = 0x9FB5; // 40885 CollectionSystem::SyncItemCollectionInfo
  public static final int OP_SYNC_APPEARANCE_CHANGE_COLLECTION_INFO = 0xE093; // 57491 CollectionSystem::SyncAppearanceChangeCollectionInfo
  public static final int OP_SUMMON_NPC_COLLECT_COUNTS_CHANGED = 0xA9EC; // 43500 CollectionSystem::SummonNpcCollectCountsChanged

  // =========================================================================
  // 关联保留的社交/公会/成就敏感协议（5 条）
  // =========================================================================
  public static final int OP_UPDATE_BEST_FRIEND_GIFT_COUNT = 0x18E8; // 6376 FriendSystem::UpdateBestFriendGiftCount
  public static final int OP_BEST_FRIEND_LIST = 0x5538; // 21816 FriendSystem::BestFriendList
  public static final int OP_INIT_FRIEND = 0x9E66; // 40550 FriendSystem::InitFriend
  public static final int OP_GUILD_MASTER_CHANGED = 0x3D42; // 15682 GuildSystem::GuildMasterChanged
  public static final int OP_PARTIAL_DAILY_TODO_ACHIEVEMENT = 0x4233; // 16947 (Root)::PartialListPlayersDailyTodoAchievement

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

  public record SessionAudience(
      String sessionId, long accountOid, int characterOid, long bindingEpoch) {}

  public record OutgoingFrame(
      String sessionId,
      long accountOid,
      int characterOid,
      long bindingEpoch,
      long eventSeq,
      Packet packet) {}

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

  private record SessionBinding(
      Session session, String sessionId, long accountId, int characterId, long epoch) {}

  private static Set<Integer> buildSensitiveOpcodeSet() {
    LinkedHashSet<Integer> opcodes = new LinkedHashSet<>(32);
    // L020 目标协议（18 条）
    opcodes.add(OP_CHANGE_FRIEND_INFO);
    opcodes.add(OP_CHANGE_FRIEND_APPLY_INFO);
    opcodes.add(OP_UPDATE_BEST_FRIEND_ONLINE);
    opcodes.add(OP_MENTORING_INFO_CHANGE);
    opcodes.add(OP_MEMBER_INFO_CHANGED);
    opcodes.add(OP_MY_GUILD_INFO_CHANGED);
    opcodes.add(OP_NOTICE_GUILD_CONTRIBUTION);
    opcodes.add(OP_GUILD_NOTICE_CHANGED);
    opcodes.add(OP_ACTIVE_DAILY_TODO_CHANGED);
    opcodes.add(OP_DAILY_TODO_COMPLETE);
    opcodes.add(OP_ACCEPTED_DAILY_TODO);
    opcodes.add(OP_SYNC_BATTLE_PASS);
    opcodes.add(OP_COMPLETE_TITLE_SUB_GROUP);
    opcodes.add(OP_CHANGE_TITLE_SUBGROUP_STEP_REWARD);
    opcodes.add(OP_PARTIAL_LIST_PLAYERS_ACTIVE_TITLES);
    opcodes.add(OP_SYNC_ITEM_COLLECTION_INFO);
    opcodes.add(OP_SYNC_APPEARANCE_CHANGE_COLLECTION_INFO);
    opcodes.add(OP_SUMMON_NPC_COLLECT_COUNTS_CHANGED);
    // 关联保留协议（5 条）
    opcodes.add(OP_UPDATE_BEST_FRIEND_GIFT_COUNT);
    opcodes.add(OP_BEST_FRIEND_LIST);
    opcodes.add(OP_INIT_FRIEND);
    opcodes.add(OP_GUILD_MASTER_CHANGED);
    opcodes.add(OP_PARTIAL_DAILY_TODO_ACHIEVEMENT);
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

  // =========================================================================
  // Session 级零信任绑定与校验 API
  // =========================================================================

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
    bindings.put(sessionId, new SessionBinding(session, sessionId, accountId, characterId, epoch));
    return Optional.of(new AudienceSubject(accountId, characterId, epoch));
  }

  public void unbindSession(Session session) {
    if (session == null || session.id() == null) {
      return;
    }
    bindings.computeIfPresent(
        session.id(),
        (id, existing) ->
            (existing.session() == session || existing.session() == null) ? null : existing);
  }

  public long currentEpoch(Session session) {
    if (session == null || session.id() == null) {
      return 0L;
    }
    SessionBinding binding = bindings.get(session.id());
    if (binding == null || (binding.session() != null && binding.session() != session)) {
      return 0L;
    }
    return binding.epoch();
  }

  public AudienceSubject currentSubject(Session session) {
    if (!isSessionActive(session) || session.id() == null || session.id().isBlank()) {
      return null;
    }
    SessionBinding binding = bindings.get(session.id());
    if (binding == null || (binding.session() != null && binding.session() != session)) {
      return null;
    }
    if (binding.accountId() != session.accountId()
        || binding.characterId() != session.characterId()) {
      return null;
    }
    return new AudienceSubject(binding.accountId(), binding.characterId(), binding.epoch());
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

  // =========================================================================
  // 兼容 SocialBadgePushDispatcher 的 sessionId / OutgoingFrame API（共享同一 bindings 状态机）
  // =========================================================================

  public SessionAudience bind(String sessionId, long accountOid, int characterOid) {
    if (sessionId == null || sessionId.isBlank() || accountOid <= 0L || characterOid <= 0) {
      throw new IllegalArgumentException("Invalid session audience binding parameters");
    }
    SessionBinding updated =
        bindings.compute(
            sessionId,
            (key, existing) -> {
              long nextEpoch = epochSequence.incrementAndGet();
              return new SessionBinding(null, key, accountOid, characterOid, nextEpoch);
            });
    return new SessionAudience(
        updated.sessionId(), updated.accountId(), updated.characterId(), updated.epoch());
  }

  public void unbind(String sessionId) {
    if (sessionId == null || sessionId.isBlank()) {
      return;
    }
    bindings.remove(sessionId);
  }

  public SessionAudience currentAudience(String sessionId) {
    if (sessionId == null || sessionId.isBlank()) {
      return null;
    }
    SessionBinding binding = bindings.get(sessionId);
    if (binding == null) {
      return null;
    }
    return new SessionAudience(
        binding.sessionId(), binding.accountId(), binding.characterId(), binding.epoch());
  }

  public boolean authorize(OutgoingFrame frame) {
    if (!isValidFrame(frame)) {
      invalidSubjectBlocked.incrementAndGet();
      return false;
    }
    SessionBinding bound = bindings.get(frame.sessionId());
    if (bound == null) {
      staleOrInactiveBlocked.incrementAndGet();
      return false;
    }
    if (bound.session() != null && !isSessionActive(bound.session())) {
      staleOrInactiveBlocked.incrementAndGet();
      return false;
    }
    if (bound.accountId() != frame.accountOid()) {
      crossAccountBlocked.incrementAndGet();
      return false;
    }
    if (bound.characterId() != frame.characterOid()) {
      crossCharacterBlocked.incrementAndGet();
      return false;
    }
    if (bound.epoch() != frame.bindingEpoch()) {
      staleOrInactiveBlocked.incrementAndGet();
      return false;
    }
    allowedFrames.incrementAndGet();
    return true;
  }

  public long allowedCount() {
    return allowedFrames.get();
  }

  public long rejectedCount() {
    return metrics().totalBlocked();
  }

  // =========================================================================
  // 内部校验实现
  // =========================================================================

  private static boolean isValidFrame(OutgoingFrame frame) {
    if (frame == null || frame.packet() == null) {
      return false;
    }
    if (frame.sessionId() == null || frame.sessionId().isBlank()) {
      return false;
    }
    if (frame.accountOid() <= 0L || frame.characterOid() <= 0) {
      return false;
    }
    return isSensitive(frame.packet().opcode());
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
    if (binding == null) {
      return false;
    }
    if (binding.session() != null && binding.session() != target) {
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
