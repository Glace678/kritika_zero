/* 【模块职责】挂载好友与师徒零信任推帧桥接，统一接线 P12SocialService 与 P12FriendMentorService 静态回调。
 * 【上游入口与下游输出】启动期调用 install 注入 PresenceLookup、PacketPusher 与 MentorPushHook，合法帧经会话投递。
 * 【线程模型与不变量】所有推帧前强制经零信任策略校验；0xFE6F/0x11B4/0x9E66 对黑名单、单向好友、隐身态零泄露。
 * 【安全修改指南（供人类与轻量 AI 阅读）】变更接线或推帧过滤规则后运行 L020FriendPrivacyAndStormTest。
 */

package org.jfzr.expansion.l020;

import io.netty.channel.Channel;
import java.time.Clock;
import java.time.Duration;
import java.util.Map;
import java.util.Optional;
import java.util.function.BiConsumer;
import org.jfzr.data.Database;
import org.jfzr.expansion.l020.L020BroadcastDebouncer.DebounceKey;
import org.jfzr.expansion.l020.L020FramePrivacyGuard_PR872.AudienceSubject;
import org.jfzr.expansion.l020.L020ZeroTrustSocialPolicy.AuditSnapshot;
import org.jfzr.expansion.l020.L020ZeroTrustSocialPolicy.Decision;
import org.jfzr.feature.P12FriendMentorService;
import org.jfzr.feature.P12SocialService;
import org.jfzr.feature.P12SocialService.OnlineCharacterPresence;
import org.jfzr.feature.P12SocialService.SocialPacketPusher;
import org.jfzr.feature.P12SocialService.SocialPresenceLookup;
import org.jfzr.game.GameContext;
import org.jfzr.protocol.OpcodeHash;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.session.Session;
import org.jfzr.session.SessionManager;
import org.jfzr.session.Stage;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class L020FriendMentorPushModule {
  private static final Logger log = LoggerFactory.getLogger(L020FriendMentorPushModule.class);
  private static final String DEFAULT_CHANNEL_ID = "CH-01";
  private static final String DEFAULT_CHANNEL_NAME = "Channel-01";
  private static final Duration FRIEND_APPLY_COOLDOWN = Duration.ofSeconds(3);

  private final SessionManager sessions;
  private final BiConsumer<Session, Packet> packetSender;
  private final L020ZeroTrustSocialPolicy policy;
  private final L020BroadcastDebouncer debouncer;
  private final L020FramePrivacyGuard_PR872 privacyGuard;

  private L020FriendMentorPushModule(
      Database db,
      SessionManager sessions,
      BiConsumer<Session, Packet> packetSender,
      Clock clock,
      Duration cooldown,
      L020FramePrivacyGuard_PR872 privacyGuard) {
    if (sessions == null || packetSender == null) {
      throw new IllegalArgumentException("SessionManager and packetSender must not be null");
    }
    this.sessions = sessions;
    this.packetSender = packetSender;
    this.policy = new L020ZeroTrustSocialPolicy(db);
    this.debouncer = new L020BroadcastDebouncer(clock, cooldown, policy::recordDebounceSuppressed);
    this.privacyGuard = privacyGuard == null ? new L020FramePrivacyGuard_PR872() : privacyGuard;
  }

  public static L020FriendMentorPushModule install(GameContext context) {
    if (context == null) {
      throw new IllegalArgumentException("GameContext must not be null");
    }
    return install(
        context.database(),
        context.sessions(),
        context::sendPacket,
        Clock.systemUTC(),
        L020BroadcastDebouncer.DEFAULT_COOLDOWN,
        new L020FramePrivacyGuard_PR872());
  }

  public static L020FriendMentorPushModule install(
      Database db,
      SessionManager sessions,
      BiConsumer<Session, Packet> packetSender,
      Clock clock,
      Duration cooldown) {
    return install(db, sessions, packetSender, clock, cooldown, new L020FramePrivacyGuard_PR872());
  }

  public static L020FriendMentorPushModule install(
      Database db,
      SessionManager sessions,
      BiConsumer<Session, Packet> packetSender,
      Clock clock,
      Duration cooldown,
      L020FramePrivacyGuard_PR872 privacyGuard) {
    L020FriendMentorPushModule module =
        new L020FriendMentorPushModule(db, sessions, packetSender, clock, cooldown, privacyGuard);
    module.mount();
    return module;
  }

  public void mount() {
    P12SocialService.setSocialPresenceLookup(createPresenceLookup());
    P12SocialService.setSocialPacketPusher(createPacketPusher());
    P12FriendMentorService.setPushHook(this::handleMentorPush);
  }

  public void uninstall() {
    P12SocialService.setSocialPresenceLookup(null);
    P12SocialService.setSocialPacketPusher(null);
    P12FriendMentorService.setPushHook(null);
    debouncer.clear();
  }

  public void setCharacterInvisible(int characterId, boolean invisible) {
    policy.setCharacterInvisible(characterId, invisible);
  }

  public void setAccountInvisible(long accountId, boolean invisible) {
    policy.setAccountInvisible(accountId, invisible);
  }

  public int flushDue() {
    return debouncer.flushDue();
  }

  public AuditSnapshot auditSnapshot() {
    return policy.auditSnapshot();
  }

  public L020FramePrivacyGuard_PR872 privacyGuard() {
    return privacyGuard;
  }

  public Optional<AudienceSubject> bindSession(Session session) {
    if (!isEligibleSession(session)) {
      return Optional.empty();
    }
    return privacyGuard.tryBindSession(session);
  }

  public void unbindSession(Session session) {
    privacyGuard.unbindSession(session);
  }

  public boolean pushMentoringInfoChange(
      long actorCharacterId, long targetCharacterId, int type, String value) {
    if (policy.authorizeNotBlockedByCharId(actorCharacterId, targetCharacterId) != Decision.ALLOW) {
      return false;
    }
    byte[] payload;
    try {
      payload = L020MentoringInfoChangeCodec.encodePayload(type, value);
    } catch (IllegalArgumentException failure) {
      log.warn("[l020] invalid 0xEBEA payload actor={} target={}: {}",
          actorCharacterId, targetCharacterId, failure.getMessage());
      return false;
    }
    return deliverToCharacter(
        (int) targetCharacterId, L020MentoringInfoChangeCodec.OP_S2C_MENTORING_INFO_CHANGE, payload);
  }

  @Deprecated
  public boolean pushMentoringInfoChange(long targetCharacterId, int type, String value) {
    log.warn("[l020] rejected 0xEBEA push without actor identity target={}", targetCharacterId);
    policy.recordInvalidIdentity();
    return false;
  }

  private SocialPresenceLookup createPresenceLookup() {
    return new SocialPresenceLookup() {
      @Override
      public Optional<OnlineCharacterPresence> findOnlineCharacter(int characterId) {
        if (characterId <= 0 || policy.isCharacterInvisible(characterId)) {
          return Optional.empty();
        }
        Session live = findActiveCharacterSession(characterId);
        if (live == null) {
          return Optional.empty();
        }
        String stageId = live.currentStage() == null ? "" : live.currentStage();
        int stageHash = stageId.isBlank() ? 0 : (int) OpcodeHash.hash(stageId);
        return Optional.of(new OnlineCharacterPresence(
            characterId, DEFAULT_CHANNEL_ID, DEFAULT_CHANNEL_NAME, stageId, stageHash, false, 0));
      }

      @Override
      public boolean isAccountOnline(long accountId) {
        if (accountId <= 0L || policy.isAccountInvisible(accountId)) {
          return false;
        }
        return findActiveAccountSession(accountId) != null;
      }
    };
  }

  private SocialPacketPusher createPacketPusher() {
    return new SocialPacketPusher() {
      @Override
      public void pushToCharacter(int characterId, int opcode, byte[] payload) {
        handleCharacterSocialPush(characterId, opcode, payload);
      }

      @Override
      public void pushToAccount(long accountId, int opcode, byte[] payload) {
        handleAccountSocialPush(accountId, opcode, payload);
      }
    };
  }

  private void handleCharacterSocialPush(int targetCharId, int opcode, byte[] payload) {
    if (targetCharId <= 0 || payload == null) {
      policy.recordInvalidIdentity();
      return;
    }
    if (opcode == L020MentoringInfoChangeCodec.OP_S2C_CHANGE_FRIEND_INFO) {
      dispatchChangeFriendInfo(targetCharId, payload);
      return;
    }
    if (opcode == L020MentoringInfoChangeCodec.OP_S2C_INIT_FRIEND) {
      dispatchInitFriend(targetCharId, payload);
      return;
    }
    if (opcode == L020MentoringInfoChangeCodec.OP_S2C_CHANGE_FRIEND_APPLY_INFO) {
      dispatchChangeFriendApplyInfo(targetCharId, payload);
      return;
    }
    if (opcode == L020MentoringInfoChangeCodec.OP_S2C_BEST_FRIEND_LIST) {
      dispatchBestFriendList(targetCharId, payload);
      return;
    }
    log.warn("[l020] blocked unregistered character social opcode=0x{} target={}",
        Integer.toHexString(opcode), targetCharId);
    policy.recordInvalidIdentity();
  }

  private void handleAccountSocialPush(long targetAccountId, int opcode, byte[] payload) {
    if (targetAccountId <= 0L || payload == null) {
      policy.recordInvalidIdentity();
      return;
    }
    if (opcode == L020MentoringInfoChangeCodec.OP_S2C_UPDATE_BEST_FRIEND_ONLINE) {
      dispatchBestFriendOnline(targetAccountId, payload);
      return;
    }
    if (opcode == L020MentoringInfoChangeCodec.OP_S2C_UPDATE_BEST_FRIEND_GIFT_COUNT) {
      dispatchBestFriendGiftCount(targetAccountId, payload);
      return;
    }
    log.warn("[l020] blocked unregistered account social opcode=0x{} targetAcct={}",
        Integer.toHexString(opcode), targetAccountId);
    policy.recordInvalidIdentity();
  }

  private void dispatchChangeFriendInfo(int targetCharId, byte[] payload) {
    Map<String, Object> fields = decodeOrNull(
        L020MentoringInfoChangeCodec.OP_S2C_CHANGE_FRIEND_INFO, payload);
    if (fields == null) {
      return;
    }
    String friendName = stringField(fields, "FriendName");
    String changeType = stringField(fields, "ChangeType");
    if ("Delete".equalsIgnoreCase(changeType)) {
      if (policy.authorizeFriendDeletePush(friendName, targetCharId) != Decision.ALLOW) {
        return;
      }
      deliverToCharacter(targetCharId, L020MentoringInfoChangeCodec.OP_S2C_CHANGE_FRIEND_INFO, payload);
      return;
    }
    if (policy.authorizeFriendCharacterPush(friendName, targetCharId, true) != Decision.ALLOW) {
      return;
    }
    if ("OnLine".equalsIgnoreCase(changeType) || "Memo".equalsIgnoreCase(changeType)) {
      String signature = changeType + "|" + stringField(fields, "Value1") + "|" + fields.get("Value2");
      DebounceKey key = new DebounceKey("char:" + friendName, "char", targetCharId, changeType);
      debouncer.submit(
          key,
          signature,
          () -> policy.authorizeFriendCharacterPush(friendName, targetCharId, true)
              == Decision.ALLOW,
          () -> deliverToCharacter(
              targetCharId, L020MentoringInfoChangeCodec.OP_S2C_CHANGE_FRIEND_INFO, payload));
      return;
    }
    deliverToCharacter(targetCharId, L020MentoringInfoChangeCodec.OP_S2C_CHANGE_FRIEND_INFO, payload);
  }

  private void dispatchInitFriend(int targetCharId, byte[] payload) {
    Map<String, Object> fields = decodeOrNull(
        L020MentoringInfoChangeCodec.OP_S2C_INIT_FRIEND, payload);
    if (fields == null) {
      return;
    }
    String friendName = stringField(fields, "CharacterName");
    if (policy.authorizeFriendCharacterPush(friendName, targetCharId, true) != Decision.ALLOW) {
      return;
    }
    deliverToCharacter(targetCharId, L020MentoringInfoChangeCodec.OP_S2C_INIT_FRIEND, payload);
  }

  private void dispatchChangeFriendApplyInfo(int targetCharId, byte[] payload) {
    Map<String, Object> fields = decodeOrNull(
        L020MentoringInfoChangeCodec.OP_S2C_CHANGE_FRIEND_APPLY_INFO, payload);
    if (fields == null) {
      return;
    }
    String senderName = stringField(fields, "Value1");
    if (policy.authorizeNotBlockedByName(senderName, targetCharId) != Decision.ALLOW) {
      return;
    }
    String signature = fields.get("OidFriend_Apply") + "|" + fields.get("ChangeType") + "|" + senderName;
    DebounceKey key = new DebounceKey("apply:" + senderName, "char", targetCharId, "FriendApply");
    debouncer.submitWithCooldown(
        key,
        FRIEND_APPLY_COOLDOWN,
        signature,
        () -> policy.authorizeNotBlockedByName(senderName, targetCharId) == Decision.ALLOW,
        () -> deliverToCharacter(
            targetCharId, L020MentoringInfoChangeCodec.OP_S2C_CHANGE_FRIEND_APPLY_INFO, payload));
  }

  private void dispatchBestFriendList(int targetCharId, byte[] payload) {
    Map<String, Object> fields = decodeOrNull(
        L020MentoringInfoChangeCodec.OP_S2C_BEST_FRIEND_LIST, payload);
    if (fields == null) {
      policy.recordInvalidIdentity();
      return;
    }
    long targetAccountId = policy.findAccountIdForCharacter(targetCharId);
    if (targetAccountId <= 0L) {
      policy.recordInvalidIdentity();
      return;
    }
    long oidAccount = longField(fields, "OidAccount");
    String bestFriendLogin = stringField(fields, "AccountId");
    if (oidAccount < 0L) {
      policy.recordInvalidIdentity();
      return;
    }
    if (oidAccount > 0L || !bestFriendLogin.isBlank()) {
      if (bestFriendLogin.isBlank()) {
        policy.recordInvalidIdentity();
        return;
      }
      if (oidAccount > 0L && policy.findAccountIdByLogin(bestFriendLogin) != oidAccount) {
        policy.recordInvalidIdentity();
        return;
      }
      if (policy.authorizeBestFriendAccountPush(bestFriendLogin, targetAccountId, false)
          != Decision.ALLOW) {
        return;
      }
    }
    deliverToCharacter(targetCharId, L020MentoringInfoChangeCodec.OP_S2C_BEST_FRIEND_LIST, payload);
  }

  private void dispatchBestFriendGiftCount(long targetAccountId, byte[] payload) {
    Map<String, Object> fields = decodeOrNull(
        L020MentoringInfoChangeCodec.OP_S2C_UPDATE_BEST_FRIEND_GIFT_COUNT, payload);
    if (fields == null) {
      policy.recordInvalidIdentity();
      return;
    }
    String requesterLogin = stringField(fields, "RequesterAccountId");
    String targetLogin = stringField(fields, "TargetAccountId");
    if (!targetLogin.isBlank() && policy.findAccountIdByLogin(targetLogin) != targetAccountId) {
      policy.recordInvalidIdentity();
      return;
    }
    if (policy.authorizeBestFriendAccountPush(requesterLogin, targetAccountId, false)
        != Decision.ALLOW) {
      return;
    }
    deliverToAccount(
        targetAccountId, L020MentoringInfoChangeCodec.OP_S2C_UPDATE_BEST_FRIEND_GIFT_COUNT, payload);
  }

  private void dispatchBestFriendOnline(long targetAccountId, byte[] payload) {
    Map<String, Object> fields = decodeOrNull(
        L020MentoringInfoChangeCodec.OP_S2C_UPDATE_BEST_FRIEND_ONLINE, payload);
    if (fields == null) {
      return;
    }
    String actorLogin = stringField(fields, "TargetAccountId");
    if (policy.authorizeBestFriendAccountPush(actorLogin, targetAccountId, true) != Decision.ALLOW) {
      return;
    }
    String signature = "BestOnLine|" + fields.get("IsOnLine");
    DebounceKey key = new DebounceKey("acct:" + actorLogin, "acct", targetAccountId, "BestOnLine");
    debouncer.submit(
        key,
        signature,
        () -> policy.authorizeBestFriendAccountPush(actorLogin, targetAccountId, true)
            == Decision.ALLOW,
        () -> deliverToAccount(
            targetAccountId, L020MentoringInfoChangeCodec.OP_S2C_UPDATE_BEST_FRIEND_ONLINE, payload));
  }

  public void handleMentorPush(
      long targetCharacterId, int s2cOpcode, Map<String, Object> fields) {
    long opponentId = extractOpponentId(fields);
    if (policy.authorizeNotBlockedByCharId(opponentId, targetCharacterId) != Decision.ALLOW) {
      return;
    }
    byte[] payload;
    try {
      payload = encodeMentorPayload(s2cOpcode, fields);
    } catch (RuntimeException failure) {
      log.warn("[l020] failed to encode mentor S2C opcode=0x{} target={}: {}",
          Integer.toHexString(s2cOpcode), targetCharacterId, failure.getMessage());
      return;
    }
    if (payload == null) {
      return;
    }
    deliverToCharacter((int) targetCharacterId, s2cOpcode, payload);
  }

  private static byte[] encodeMentorPayload(int s2cOpcode, Map<String, Object> fields) {
    if (s2cOpcode == L020MentoringInfoChangeCodec.OP_S2C_MENTORING_INFO_CHANGE) {
      return L020MentoringInfoChangeCodec.encodePayload(fields);
    }
    if (!P12BinaryWireCodec.supportsS2c(s2cOpcode)) {
      log.warn("[l020] unsupported mentor S2C opcode=0x{}", Integer.toHexString(s2cOpcode));
      return null;
    }
    return P12BinaryWireCodec.encodeS2c(s2cOpcode, fields == null ? Map.of() : fields).body();
  }

  private boolean deliverToCharacter(int targetCharId, int opcode, byte[] payload) {
    Session session = findActiveCharacterSession(targetCharId);
    if (session == null) {
      return false;
    }
    long expectedAccountId = policy.findAccountIdForCharacter(targetCharId);
    if (expectedAccountId <= 0L || session.accountId() != expectedAccountId) {
      log.warn("[l020] blocked character push on account mismatch char={} sessionAcct={} dbAcct={}",
          targetCharId, session.accountId(), expectedAccountId);
      return false;
    }
    AudienceSubject subject = resolveAudienceSubject(session, expectedAccountId, targetCharId);
    if (subject == null) {
      return false;
    }
    boolean sent = privacyGuard.guardedSend(
        session, subject, new Packet(opcode, payload.clone()), packetSender);
    if (sent) {
      policy.recordDelivered();
    }
    return sent;
  }

  private boolean deliverToAccount(long targetAccountId, int opcode, byte[] payload) {
    Session session = findActiveAccountSession(targetAccountId);
    if (session == null) {
      return false;
    }
    int charId = session.characterId();
    if (charId <= 0 || policy.findAccountIdForCharacter(charId) != targetAccountId) {
      log.warn("[l020] blocked account push on character mismatch acct={} sessionChar={}",
          targetAccountId, charId);
      return false;
    }
    AudienceSubject subject = resolveAudienceSubject(session, targetAccountId, charId);
    if (subject == null) {
      return false;
    }
    boolean sent = privacyGuard.guardedSend(
        session, subject, new Packet(opcode, payload.clone()), packetSender);
    if (sent) {
      policy.recordDelivered();
    }
    return sent;
  }

  private AudienceSubject resolveAudienceSubject(
      Session session, long expectedAccountId, int expectedCharacterId) {
    long boundEpoch = privacyGuard.currentEpoch(session);
    if (boundEpoch > 0L) {
      return new AudienceSubject(expectedAccountId, expectedCharacterId, boundEpoch);
    }
    return privacyGuard.tryBindSession(session).orElse(null);
  }

  private Session findActiveCharacterSession(int characterId) {
    for (Session session : sessions.all()) {
      if (isEligibleSession(session) && session.characterId() == characterId) {
        return session;
      }
    }
    return null;
  }

  private Session findActiveAccountSession(long accountId) {
    for (Session session : sessions.all()) {
      if (isEligibleSession(session) && session.accountId() == accountId) {
        return session;
      }
    }
    return null;
  }

  private static boolean isEligibleSession(Session session) {
    if (session == null || session.isRevoked() || session.stage() != Stage.GAME) {
      return false;
    }
    Channel channel = session.channel();
    return channel != null && channel.isActive();
  }

  private static Map<String, Object> decodeOrNull(int opcode, byte[] payload) {
    try {
      return P12BinaryWireCodec.decodeS2c(opcode, payload);
    } catch (RuntimeException failure) {
      log.warn("[l020] failed to decode S2C 0x{}: {}", Integer.toHexString(opcode), failure.getMessage());
      return null;
    }
  }

  private static String stringField(Map<String, Object> fields, String key) {
    Object value = fields.get(key);
    return value == null ? "" : value.toString();
  }

  private static long longField(Map<String, Object> fields, String key) {
    Object value = fields.get(key);
    if (value instanceof Number number) {
      return number.longValue();
    }
    if (value instanceof String text && !text.isBlank()) {
      try {
        return Long.parseLong(text.trim());
      } catch (NumberFormatException ignored) {
        return -1L;
      }
    }
    return 0L;
  }

  private static long extractOpponentId(Map<String, Object> fields) {
    if (fields == null) {
      return 0L;
    }
    Object raw = fields.get("OidPlayer");
    return raw instanceof Number number ? number.longValue() : 0L;
  }
}
