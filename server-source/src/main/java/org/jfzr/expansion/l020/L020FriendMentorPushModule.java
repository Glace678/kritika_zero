/* 【模块职责】挂载好友与师徒零信任推帧桥接，统一接线 P12SocialService 与 P12FriendMentorService 静态回调。
 * 【上游入口与下游输出】启动期调用 install 注入 PresenceLookup、PacketPusher 与 MentorPushHook，合法帧经会话投递。
 * 【线程模型与不变量】所有推帧前强制经零信任策略校验；0xFE6F/0x11B4/0x9E66 对黑名单、单向好友、隐身态零泄露。
 * 【安全修改指南（供人类与轻量 AI 阅读）】变更接线或推帧过滤规则后运行 L020FriendPrivacyAndStormTest。
 */

package org.jfzr.expansion.l020;

import java.time.Clock;
import java.time.Duration;
import java.util.Map;
import java.util.Optional;
import java.util.function.BiConsumer;
import org.jfzr.data.Database;
import org.jfzr.expansion.l020.L020BroadcastDebouncer.DebounceKey;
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

  private final SessionManager sessions;
  private final BiConsumer<Session, Packet> packetSender;
  private final L020ZeroTrustSocialPolicy policy;
  private final L020BroadcastDebouncer debouncer;

  private L020FriendMentorPushModule(
      Database db,
      SessionManager sessions,
      BiConsumer<Session, Packet> packetSender,
      Clock clock,
      Duration cooldown) {
    if (sessions == null || packetSender == null) {
      throw new IllegalArgumentException("SessionManager and packetSender must not be null");
    }
    this.sessions = sessions;
    this.packetSender = packetSender;
    this.policy = new L020ZeroTrustSocialPolicy(db);
    this.debouncer = new L020BroadcastDebouncer(clock, cooldown, policy::recordDebounceSuppressed);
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
        L020BroadcastDebouncer.DEFAULT_COOLDOWN);
  }

  public static L020FriendMentorPushModule install(
      Database db,
      SessionManager sessions,
      BiConsumer<Session, Packet> packetSender,
      Clock clock,
      Duration cooldown) {
    L020FriendMentorPushModule module =
        new L020FriendMentorPushModule(db, sessions, packetSender, clock, cooldown);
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

  public boolean pushMentoringInfoChange(long targetCharacterId, int type, String value) {
    if (targetCharacterId <= 0L || targetCharacterId > Integer.MAX_VALUE) {
      return false;
    }
    byte[] payload = L020MentoringInfoChangeCodec.encodePayload(type, value);
    return deliverToCharacter(
        (int) targetCharacterId, L020MentoringInfoChangeCodec.OP_S2C_MENTORING_INFO_CHANGE, payload);
  }

  public boolean pushTotalMentoringInfoChange(long targetCharacterId, Map<String, Object> fields) {
    if (targetCharacterId <= 0L || targetCharacterId > Integer.MAX_VALUE) {
      return false;
    }
    return dispatchTotalMentoringInfoChange((int) targetCharacterId, fields);
  }

  public boolean pushOpponentMentoringBreakDenied(
      long targetCharacterId, Map<String, Object> fields) {
    if (targetCharacterId <= 0L || targetCharacterId > Integer.MAX_VALUE) {
      return false;
    }
    return dispatchOpponentMentoringBreakDenied((int) targetCharacterId, fields);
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
    if (opcode == L020MentoringInfoChangeCodec.OP_S2C_TOTAL_MENTORING_INFO_CHANGE) {
      Map<String, Object> fields = decodeOrNull(opcode, payload);
      if (fields != null) {
        dispatchTotalMentoringInfoChange(targetCharId, fields);
      }
      return;
    }
    if (opcode == L020MentoringInfoChangeCodec.OP_S2C_OPPONENT_MENTORING_BREAK_DENIED) {
      dispatchOpponentMentoringBreakDenied(targetCharId, Map.of());
      return;
    }
    deliverToCharacter(targetCharId, opcode, payload);
  }

  private void handleAccountSocialPush(long targetAccountId, int opcode, byte[] payload) {
    if (targetAccountId <= 0L || payload == null) {
      return;
    }
    if (opcode == L020MentoringInfoChangeCodec.OP_S2C_UPDATE_BEST_FRIEND_ONLINE) {
      dispatchBestFriendOnline(targetAccountId, payload);
      return;
    }
    deliverToAccount(targetAccountId, opcode, payload);
  }

  private void dispatchChangeFriendInfo(int targetCharId, byte[] payload) {
    Map<String, Object> fields = decodeOrNull(
        L020MentoringInfoChangeCodec.OP_S2C_CHANGE_FRIEND_INFO, payload);
    if (fields == null) {
      return;
    }
    String friendName = stringField(fields, "FriendName");
    String changeType = stringField(fields, "ChangeType");
    boolean checkStealth = !"Delete".equalsIgnoreCase(changeType);
    if (policy.authorizeFriendCharacterPush(friendName, targetCharId, checkStealth) != Decision.ALLOW) {
      return;
    }
    if ("OnLine".equalsIgnoreCase(changeType) || "Memo".equalsIgnoreCase(changeType)) {
      String signature = changeType + "|" + stringField(fields, "Value1") + "|" + fields.get("Value2");
      DebounceKey key = new DebounceKey("char:" + friendName, "char", targetCharId, changeType);
      debouncer.submit(
          key,
          signature,
          () -> policy.authorizeFriendCharacterPush(friendName, targetCharId, checkStealth)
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
    if (!senderName.isBlank()
        && policy.authorizeNotBlockedByName(senderName, targetCharId) != Decision.ALLOW) {
      return;
    }
    deliverToCharacter(
        targetCharId, L020MentoringInfoChangeCodec.OP_S2C_CHANGE_FRIEND_APPLY_INFO, payload);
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

  private void handleMentorPush(
      long targetCharacterId, int s2cOpcode, Map<String, Object> fields) {
    if (targetCharacterId <= 0L || targetCharacterId > Integer.MAX_VALUE) {
      return;
    }
    if (s2cOpcode == L020MentoringInfoChangeCodec.OP_S2C_TOTAL_MENTORING_INFO_CHANGE) {
      dispatchTotalMentoringInfoChange((int) targetCharacterId, fields);
      return;
    }
    if (s2cOpcode == L020MentoringInfoChangeCodec.OP_S2C_OPPONENT_MENTORING_BREAK_DENIED) {
      dispatchOpponentMentoringBreakDenied((int) targetCharacterId, fields);
      return;
    }
    long opponentId = extractOpponentId(fields);
    if (opponentId > 0L
        && policy.authorizeNotBlockedByCharId(opponentId, targetCharacterId) != Decision.ALLOW) {
      return;
    }
    byte[] payload = encodeMentorPayload(s2cOpcode, fields);
    if (payload == null) {
      return;
    }
    deliverToCharacter((int) targetCharacterId, s2cOpcode, payload);
  }

  private boolean dispatchTotalMentoringInfoChange(int targetCharId, Map<String, Object> fields) {
    long opponentId = extractOpponentId(fields);
    if (policy.authorizeMentorPush(opponentId, targetCharId, true) != Decision.ALLOW) {
      return false;
    }
    byte[] payload = encodeMentorPayload(
        L020MentoringInfoChangeCodec.OP_S2C_TOTAL_MENTORING_INFO_CHANGE, fields);
    if (payload == null) {
      return false;
    }
    DebounceKey key = new DebounceKey("mentor:" + opponentId, "char", targetCharId, "MentorInfo");
    String signature = "0xBCA0|" + opponentId + "|" + payload.length;
    return debouncer.submit(
        key,
        signature,
        () -> policy.authorizeMentorPush(opponentId, targetCharId, true) == Decision.ALLOW,
        () -> deliverToCharacter(
            targetCharId, L020MentoringInfoChangeCodec.OP_S2C_TOTAL_MENTORING_INFO_CHANGE, payload));
  }

  private boolean dispatchOpponentMentoringBreakDenied(
      int targetCharId, Map<String, Object> fields) {
    long opponentId = extractOpponentId(fields);
    if (policy.authorizeMentorPush(opponentId, targetCharId, false) != Decision.ALLOW) {
      return false;
    }
    byte[] payload = encodeMentorPayload(
        L020MentoringInfoChangeCodec.OP_S2C_OPPONENT_MENTORING_BREAK_DENIED, Map.of());
    if (payload == null) {
      return false;
    }
    DebounceKey key = new DebounceKey("mentor:" + opponentId, "char", targetCharId, "BreakDenied");
    String signature = "0xDEE7|" + opponentId;
    return debouncer.submit(
        key,
        signature,
        () -> policy.authorizeMentorPush(opponentId, targetCharId, false) == Decision.ALLOW,
        () -> deliverToCharacter(
            targetCharId,
            L020MentoringInfoChangeCodec.OP_S2C_OPPONENT_MENTORING_BREAK_DENIED,
            payload));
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
    packetSender.accept(session, new Packet(opcode, payload.clone()));
    policy.recordDelivered();
    return true;
  }

  private boolean deliverToAccount(long targetAccountId, int opcode, byte[] payload) {
    Session session = findActiveAccountSession(targetAccountId);
    if (session == null) {
      return false;
    }
    packetSender.accept(session, new Packet(opcode, payload.clone()));
    policy.recordDelivered();
    return true;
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
    if (session == null || session.isRevoked()) {
      return false;
    }
    return session.stage() == null || session.stage() == Stage.GAME;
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

  private static long extractOpponentId(Map<String, Object> fields) {
    if (fields == null) {
      return 0L;
    }
    Object raw = fields.get("OidPlayer");
    if (raw instanceof Number number) {
      return number.longValue();
    }
    Object opponentInfo = fields.get("OpponentInfo");
    if (opponentInfo instanceof Map<?, ?> nested) {
      Object nestedOid = nested.get("OidPlayer");
      if (nestedOid instanceof Number number) {
        return number.longValue();
      }
    }
    return 0L;
  }
}
