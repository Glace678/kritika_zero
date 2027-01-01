/* 【模块职责】隔离活动、教学、会话设置及限时挑战的上行处理。
 * 【上游入口与下游输出】P12WaveHandlers 委派本类，按路由分发至 EventRequests.tutorial 及 P12 各活动服务，返回原协议回执。
 * 【线程模型与不变量】活动校验完成后才提交 WAL；查询不创建奖励，缺少标识不猜默认活动。
 * 【安全修改指南（供人类与轻量 AI 阅读）】核对 C2S 字段后运行 ZenithSocialRegression；会话认证另行维护。
 */

package org.jfzr.feature;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.LongSupplier;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.data.dao.SessionValuesDao;
import org.jfzr.data.dao.SessionValuesDao.SecondPasswordOutcome;
import org.jfzr.game.GameContext;
import org.jfzr.protocol.NativeRequestEnvelope;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.session.Session;
import org.jfzr.progression.social.EventRequests;
import org.jfzr.social.community.SocialBody;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Wave 5 domain logic: EventSystem (41 routes), SessionSystem (20 routes), PreventLeavingSystem
 * (2 routes), TutorialSystem (1 route), and (Root) simple player sync (2 routes).
 */
public final class P12EventSessionService {
  public static final int OP_SET_ALLOW_DISPLAY_INFO = 0x4D1E;
  public static final int OP_SET_ANONYMITY_STATE = 0x7637;
  public static final int OP_UPDATE_CUSTOM_CUT_MENU = 0xC85B;
  public static final int OP_UPDATE_CUSTOM_HUD_OFFSET = 0xDEDD;
  public static final int OP_UPDATE_PLAYER_OPTION = 0x5C9F;
  public static final int OP_ALIVE = 0x0A45;
  public static final int OP_ON_NEWBIE_EXPIRED = 0x7411;
  public static final int OP_LOG_OTP_ON = 0xADFC;
  public static final int OP_ACCESSED_PLAYER_COUNT = 0xE98A;
  public static final int OP_REQUEST_USAGE_INFO = 0xF4EF;
  public static final int S2C_PLAYER_OPTION = 0xB554;
  public static final int S2C_SYNC_CUSTOM_CUT_MENU = 0xE9D9;
  public static final int MAX_ALIVE_PAYLOAD_BYTES = 64;
  public static final int MAX_SESSION_SIGNAL_PAYLOAD_BYTES = 1024;
  public static final int MAX_SESSION_TELEMETRY_PAYLOAD_BYTES = 4096;
  private static final int MAX_WIRE_STRING_LEN = 65_534;
  private static final String LEGACY_SAVED_PLACEHOLDER = "SAVED";
  public static final int MAX_SESSION_HEARTBEATS = 16_384;
  private static final long SESSION_HEARTBEAT_TTL_MS = 10L * 60L * 1000L;
  private record SessionHeartbeatState(long lastAliveAtMs, long aliveCount) {}
  private static final ConcurrentHashMap<Integer, SessionHeartbeatState> SESSION_HEARTBEATS =
      new ConcurrentHashMap<>();
  private static volatile LongSupplier heartbeatClockMs = System::currentTimeMillis;
  public static final int OP_CREATE_SECOND_PWD = 0x22E7;
  public static final int OP_DELETE_SECOND_PWD_RESET = 0x3B22;
  public static final int OP_RESET_SECOND_PWD = 0x6995;
  public static final int OP_CHANGE_SECOND_PWD = 0x85BE;
  public static final int OP_AUTH_SECOND_PWD = 0x9E2C;
  public static final int OP_DELETE_SECOND_PWD = 0xD30B;
  public static final int OP_CREATE_SECURITY_KB = 0x841D;
  public static final int OP_ISSUE_CAPTCHA = 0x8A67;
  public static final int OP_VALIDATE_CAPTCHA = 0xABA7;
  public static final int OP_LOGOFF = 0x7B9C;
  private static final int SECURITY_KB_MAX_LOSSLESS_SEED = 0x00FFFFFF;
  private static final long SECURITY_KB_SEED_TTL_MS = 5L * 60L * 1000L;
  private static final int MAX_SECURITY_KB_SEEDS = 16_384;
  private static final SecureRandom SECURE_RANDOM = new SecureRandom();
  private static final ConcurrentHashMap<String, SecurityKeyboardSeed> SECURITY_KB_SEEDS =
      new ConcurrentHashMap<>();
  private static volatile LongSupplier securityKbClockMs = System::currentTimeMillis;

  private record SecurityKeyboardSeed(int seed, long issuedAtMs, long expiresAtMs) {}

  public static final int OP_EVENT_RESET_BOARD = 0x06B3;
  public static final int OP_EVENT_ATTEND_ROULETTE = 0x06D8;
  public static final int OP_EVENT_FATIGUE = 0x0F7C;
  public static final int OP_EVENT_PAPER_AIRPLANE = 0x12BB;
  public static final int OP_EVENT_CONTINUOUS_ATTEND = 0x1725;
  public static final int OP_EVENT_ATTEND_COUNT = 0x175A;
  public static final int OP_EVENT_BINGO_USE = 0x1A4A;
  public static final int OP_EVENT_PARKING_VILLAGE = 0x1B0B;
  public static final int OP_EVENT_PRESENT_READY = 0x1E9B;
  public static final int OP_EVENT_BINGO_STACK_REWARD = 0x20C3;
  public static final int OP_EVENT_MINIGAME_REWARD = 0x3458;
  public static final int OP_EVENT_KEYPUSH_START = 0x4B53;
  public static final int OP_EVENT_ATTENDANCE = 0x4D29;
  public static final int OP_EVENT_GACHA_GET = 0xE93B;
  public static final int OP_EVENT_GACHA_RESET = 0x5F92;
  public static final int OP_EVENT_LUCKY_DRAW = 0x6008;
  public static final int OP_EVENT_RECOMMEND_FRIEND = 0x6326;
  public static final int OP_EVENT_LEVEL_RESERVE = 0x69A9;
  public static final int OP_EVENT_GACHA_PICK = 0x8001;
  public static final int OP_SCHOOL_ATTENDANCE_V2 = 0x8E56;
  public static final int OP_EVENT_KEYPUSH_REWARD = 0x9734;
  public static final int OP_EVENT_BUILDING = 0xA3D1;
  public static final int OP_EVENT_EVOLVE_KRIPET = 0xA5C1;
  public static final int OP_EVENT_PUZZLE_ATTENDANCE = 0xA5C7;
  public static final int OP_EVENT_BUILDING_REWARD = 0xBF01;
  public static final int OP_EVENT_MINIGAME_PLAY = 0xBFD4;
  public static final int OP_EVENT_POWER_RANKING = 0xD347;
  public static final int OP_SCHOOL_ATTENDANCE_V1 = 0xD634;
  public static final int OP_EVENT_PUZZLE_INFO = 0xF069;
  public static final int OP_EVENT_KRIPET_EXP = 0xF695;
  public static final int OP_BINGO_DATA = 0xF722;
  public static final int OP_EVENT_PUZZLE_USE = 0xFC22;

  public static final int OP_PREVENT_LEAVING_REWARD = 0x15A9;
  public static final int OP_PREVENT_LEAVING_EXPIRE = 0xE2DB;
  public static final int OP_REMOVE_TUTORIAL = 0x136A;

  public static final int MAX_CUSTOM_CUT_MENU_CHARS = 16_384;
  private static final Logger log = LoggerFactory.getLogger(P12EventSessionService.class);

  private P12EventSessionService() {}

  public static byte[] loadCustomHudOffset(P12WaveStateDao stateDao, int characterId) {
    return P12SessionPreferenceStore.loadRawPayload(
        stateDao, characterId, OP_UPDATE_CUSTOM_HUD_OFFSET);
  }

  public static byte[] loadPlayerOption(P12WaveStateDao stateDao, int characterId) {
    return P12SessionPreferenceStore.loadRawPayload(
        stateDao, characterId, OP_UPDATE_PLAYER_OPTION);
  }

  public static boolean loadAllowDisplayPlayerInfo(P12WaveStateDao stateDao, int characterId) {
    if (stateDao == null || characterId <= 0) {
      return true;
    }
    String stored = stateDao.getPreferenceReadOnly(characterId, "allow_display_info", "");
    return stored == null || stored.isEmpty() || !"false".equalsIgnoreCase(stored.trim());
  }

  public static String loadCustomCutMenu(P12WaveStateDao stateDao, int characterId) {
    if (stateDao == null || characterId <= 0) {
      return "";
    }
    String stored = stateDao.getPreferenceReadOnly(characterId, "custom_cut_menu", "");
    if (stored == null
        || stored.isEmpty()
        || LEGACY_SAVED_PLACEHOLDER.equals(stored)
        || stored.length() > MAX_CUSTOM_CUT_MENU_CHARS) {
      return "";
    }
    return stored;
  }

  public static boolean loadAnonymityState(P12WaveStateDao stateDao, int characterId) {
    if (stateDao == null || characterId <= 0) {
      return false;
    }
    String stored = stateDao.getPreferenceReadOnly(characterId, "anonymity_state", "");
    return stored != null && "true".equalsIgnoreCase(stored.trim());
  }

  public static boolean loadAnonymityState(
      SessionValuesDao sessionValuesDao,
      P12WaveStateDao stateDao,
      long accountId,
      int characterId) {
    if (sessionValuesDao != null && accountId > 0) {
      var accountState = sessionValuesDao.readAnonymityState(accountId);
      if (accountState.isPresent()) {
        return accountState.get();
      }
    }
    return loadAnonymityState(stateDao, characterId);
  }

  public static long lastAliveTimestampMs(int characterId) {
    if (characterId <= 0) {
      return 0L;
    }
    SessionHeartbeatState state = SESSION_HEARTBEATS.get(characterId);
    return state == null ? 0L : state.lastAliveAtMs();
  }

  public static long aliveHeartbeatCount(int characterId) {
    if (characterId <= 0) {
      return 0L;
    }
    SessionHeartbeatState state = SESSION_HEARTBEATS.get(characterId);
    return state == null ? 0L : state.aliveCount();
  }

  public static void clearHeartbeatState(int characterId) {
    if (characterId > 0) {
      SESSION_HEARTBEATS.remove(characterId);
    }
  }

  public static int trackedHeartbeatCount() {
    return SESSION_HEARTBEATS.size();
  }

  public static void setHeartbeatClockForTest(LongSupplier customClock) {
    heartbeatClockMs = customClock == null ? System::currentTimeMillis : customClock;
  }

  public static void clearHeartbeatStateForTest() {
    SESSION_HEARTBEATS.clear();
  }

  public static void onSessionDisconnect(Session clientSession, boolean clearCharacterState) {
    if (clientSession == null) {
      return;
    }
    clearSecurityKeyboardSeed(clientSession);
    if (clearCharacterState && clientSession.characterId() > 0) {
      int characterId = clientSession.characterId();
      clearCaptchaState(characterId);
      clearHeartbeatState(characterId);
    }
  }

  public static boolean loadNewbieExpired(P12WaveStateDao stateDao, int characterId) {
    if (stateDao == null || characterId <= 0) {
      return false;
    }
    String stored = stateDao.getPreferenceReadOnly(characterId, "newbie_expired", "");
    return stored != null && "true".equalsIgnoreCase(stored.trim());
  }

  public static boolean loadOtpLoggedOn(P12WaveStateDao stateDao, int characterId) {
    if (stateDao == null || characterId <= 0) {
      return false;
    }
    String stored = stateDao.getPreferenceReadOnly(characterId, "otp_logged_on", "");
    return stored != null && "true".equalsIgnoreCase(stored.trim());
  }

  public static long loadOtpLoggedOnAtMs(P12WaveStateDao stateDao, int characterId) {
    if (stateDao == null || characterId <= 0) {
      return 0L;
    }
    return parseNonNegativeLong(
        stateDao.getPreferenceReadOnly(characterId, "otp_logged_on_at_ms", ""));
  }

  public static long loadAccessedPlayerCount(P12WaveStateDao stateDao, int characterId) {
    if (stateDao == null || characterId <= 0) {
      return 0L;
    }
    return parseNonNegativeLong(
        stateDao.getPreferenceReadOnly(characterId, "accessed_player_count_last", ""));
  }

  public static int loadAccessedPlayerCountReports(P12WaveStateDao stateDao, int characterId) {
    if (stateDao == null || characterId <= 0) {
      return 0;
    }
    return parseNonNegativeInt(
        stateDao.getPreferenceReadOnly(characterId, "accessed_player_count_reports", ""));
  }

  public static int loadUsageInfoRequestCount(P12WaveStateDao stateDao, int characterId) {
    if (stateDao == null || characterId <= 0) {
      return 0;
    }
    return parseNonNegativeInt(
        stateDao.getPreferenceReadOnly(characterId, "usage_info_requests", ""));
  }

  public static int loadUsageInfoLastBytes(P12WaveStateDao stateDao, int characterId) {
    if (stateDao == null || characterId <= 0) {
      return 0;
    }
    return parseNonNegativeInt(
        stateDao.getPreferenceReadOnly(characterId, "usage_info_last_bytes", ""));
  }

  public static long loadUsageInfoLastAtMs(P12WaveStateDao stateDao, int characterId) {
    if (stateDao == null || characterId <= 0) {
      return 0L;
    }
    return parseNonNegativeLong(
        stateDao.getPreferenceReadOnly(characterId, "usage_info_at_ms", ""));
  }

  public static List<Packet> buildEntryPreferencePackets(
      P12WaveStateDao stateDao, int characterId, String playerName) {
    if (stateDao == null || characterId <= 0) {
      return List.of();
    }
    List<Packet> packets = new ArrayList<>(2);
    byte[] playerOption =
        P12SessionPreferenceStore.unwrapNarrowStringPayload(
            loadPlayerOption(stateDao, characterId));
    if (playerOption.length > 0 && playerOption.length <= MAX_WIRE_STRING_LEN) {
      String compressedOption = new String(playerOption, StandardCharsets.ISO_8859_1);
      packets.add(
          P12BinaryWireCodec.encodeS2c(
              S2C_PLAYER_OPTION,
              Map.of(
                  "OidPlayer",
                  (long) characterId,
                  "PlayerId",
                  playerName == null ? "" : playerName,
                  "CompressedOption",
                  compressedOption,
                  "Result",
                  0)));
    }
    String customCutMenu = loadCustomCutMenu(stateDao, characterId);
    if (!customCutMenu.isEmpty()) {
      packets.add(
          P12BinaryWireCodec.encodeS2c(
              S2C_SYNC_CUSTOM_CUT_MENU, Map.of("CustomCutMenu", customCutMenu)));
    }
    return List.copyOf(packets);
  }

  public static Packet issueCaptchaChallenge(P12WaveStateDao stateDao, int characterId) {
    return P12SessionCaptchaStore.issueChallenge(stateDao, characterId, null);
  }

  public static Packet issueCaptchaChallenge(
      P12WaveStateDao stateDao, int characterId, String explicitKey) {
    return P12SessionCaptchaStore.issueChallenge(stateDao, characterId, explicitKey);
  }

  public static boolean issueCaptchaChallenge(GameContext context, Session clientSession) {
    if (context == null || clientSession == null || clientSession.characterId() <= 0) {
      return false;
    }
    int characterId = clientSession.characterId();
    if (P12SessionCaptchaStore.hasPending(characterId)) {
      return false;
    }
    P12WaveStateDao stateDao =
        context.database() == null
            ? null
            : new P12WaveStateDao(
                context.database(), P12WaveRouter.batchEngineFor(context.database()));
    Packet issuePacket = issueCaptchaChallenge(stateDao, characterId);
    if (clientSession.channel() != null && clientSession.channel().isActive()) {
      context.sendPacket(clientSession, issuePacket);
    }
    return true;
  }

  public static boolean hasPendingCaptcha(int characterId) {
    return P12SessionCaptchaStore.hasPending(characterId);
  }

  public static void clearCaptchaState(int characterId) {
    P12SessionCaptchaStore.clearCharacter(characterId);
  }

  public static void setCaptchaClockForTest(LongSupplier customClock) {
    P12SessionCaptchaStore.setClockForTest(customClock);
  }

  public static void clearCaptchaStateForTest() {
    P12SessionCaptchaStore.clearAllForTest();
  }

  public static int activeSecurityKeyboardSeed(Session clientSession) {
    if (clientSession == null || clientSession.isRevoked()) {
      return 0;
    }
    String key = securityKeyboardKey(clientSession);
    if (key.isEmpty()) {
      return 0;
    }
    SecurityKeyboardSeed entry = SECURITY_KB_SEEDS.get(key);
    if (entry == null) {
      return 0;
    }
    if (securityKbClockMs.getAsLong() > entry.expiresAtMs()) {
      SECURITY_KB_SEEDS.remove(key, entry);
      return 0;
    }
    return entry.seed();
  }

  public static void clearSecurityKeyboardSeed(Session clientSession) {
    String key = securityKeyboardKey(clientSession);
    if (!key.isEmpty()) {
      SECURITY_KB_SEEDS.remove(key);
    }
  }

  public static int trackedSecurityKeyboardSeedCount() {
    return SECURITY_KB_SEEDS.size();
  }

  public static void setSecurityKeyboardClockForTest(LongSupplier customClock) {
    securityKbClockMs = customClock == null ? System::currentTimeMillis : customClock;
  }

  public static void clearSecurityKeyboardStateForTest() {
    SECURITY_KB_SEEDS.clear();
  }

  public static void handleWave5(
      P12WaveStateDao stateDao,
      int characterId,
      Session clientSession,
      String systemName,
      Packet packet,
      Map<String, Object> overrides) {
    int opcode = packet.opcode();
    try {
      SocialBody.require(clientSession != null, "missing session");
      if ("SessionSystem".equals(systemName) && isPreCharacterSessionOpcode(opcode)) {
        boolean validActor =
            (characterId > 0 && characterId == clientSession.characterId())
                || (characterId == 0
                    && clientSession.characterId() <= 0
                    && (clientSession.accountId() > 0L || !clientSession.account().isBlank()));
        SocialBody.require(validActor, "missing actor");
        packet = unwrapPreCharacterBusinessPacket(clientSession, packet);
        if (opcode == OP_CREATE_SECURITY_KB) {
          handleCreateSecurityKeyboard(clientSession, overrides);
        } else {
          handleSecondPassword(stateDao, characterId, clientSession, opcode, packet, overrides);
        }
        return;
      }
      SocialBody.require(
          characterId > 0 && characterId == clientSession.characterId(),
          "missing actor");
      packet = SocialBody.businessPacket(clientSession, packet);
      if ("SessionSystem".equals(systemName)) {
        handleSession(stateDao, characterId, clientSession, opcode, packet, overrides);
        return;
      }
      if ("TutorialSystem".equals(systemName)) {
        EventRequests.tutorial(stateDao, characterId, clientSession, packet, overrides);
        return;
      }
      if ("PreventLeavingSystem".equals(systemName)) {
        P12PreventLeavingTimeAttackService.handle(
            stateDao, characterId, clientSession, packet, overrides);
        return;
      }
      if ("EventSystem".equals(systemName)) {
        if (opcode == OP_SCHOOL_ATTENDANCE_V1 || opcode == OP_SCHOOL_ATTENDANCE_V2) {
          P12ConfiguredEventService.defaultInstance()
              .handleSchoolAttendance(stateDao, characterId, clientSession, packet, overrides);
          return;
        }
        handleEvent(stateDao, characterId, opcode, packet, overrides);
        return;
      }
      // 两种 SimplePlayerInfo 均为单个 PlayerId 上报，非角色选择、授权或授奖命令。
      SocialBody body = new SocialBody(packet);
      body.id();
      body.done();
    } catch (BusinessRejectionException rejected) {
      SocialBody.reject(packet, overrides);
    }
  }

  private static void handleSession(
      P12WaveStateDao stateDao,
      int characterId,
      Session clientSession,
      int opcode,
      Packet packet,
      Map<String, Object> overrides) {
    if (handleSecondPassword(stateDao, characterId, clientSession, opcode, packet, overrides)) {
      return;
    }
    if (characterId <= 0) {
      return;
    }
    if (opcode == OP_VALIDATE_CAPTCHA) {
      P12SessionCaptchaStore.validate(stateDao, characterId, clientSession, packet, overrides);
      return;
    }
    handleSessionPreferences(stateDao, characterId, clientSession, opcode, packet);
  }

  private static boolean isPreCharacterSessionOpcode(int opcode) {
    return isSecondPasswordOpcode(opcode) || opcode == OP_CREATE_SECURITY_KB;
  }

  private static Packet unwrapPreCharacterBusinessPacket(Session clientSession, Packet packet) {
    SocialBody.require(packet.body() != null, "missing application payload");
    if (clientSession.channel() == null) {
      return packet;
    }
    SocialBody.require(
        clientSession.accountId() > 0L || !clientSession.account().isBlank(), "unbound session");
    try {
      byte[] payload = NativeRequestEnvelope.payload(packet, 0, 65526);
      return new Packet(packet.opcode(), payload);
    } catch (IllegalArgumentException invalid) {
      throw new BusinessRejectionException("invalid native request envelope");
    }
  }

  private static void handleCreateSecurityKeyboard(
      Session clientSession, Map<String, Object> overrides) {
    String key = securityKeyboardKey(clientSession);
    if (clientSession == null || clientSession.isRevoked() || key.isEmpty()) {
      clearSecurityKeyboardSeed(clientSession);
      overrides.put("Result", 1);
      overrides.put("Seed", 0.0f);
      return;
    }
    long nowMs = securityKbClockMs.getAsLong();
    evictSecurityKeyboardSeedsIfOversized(nowMs);
    int seed = 1 + SECURE_RANDOM.nextInt(SECURITY_KB_MAX_LOSSLESS_SEED);
    SECURITY_KB_SEEDS.put(
        key, new SecurityKeyboardSeed(seed, nowMs, nowMs + SECURITY_KB_SEED_TTL_MS));
    overrides.put("Result", 0);
    overrides.put("Seed", (float) seed);
  }

  private static String securityKeyboardKey(Session clientSession) {
    if (clientSession == null) {
      return "";
    }
    String sessionId = clientSession.id() == null ? "" : clientSession.id();
    if (clientSession.accountId() > 0L) {
      return sessionId + "#acc:" + clientSession.accountId();
    }
    if (!clientSession.account().isBlank()) {
      return sessionId + "#login:" + clientSession.account();
    }
    if (clientSession.characterId() > 0) {
      return sessionId + "#char:" + clientSession.characterId();
    }
    return "";
  }

  private static void evictSecurityKeyboardSeedsIfOversized(long nowMs) {
    if (SECURITY_KB_SEEDS.size() < MAX_SECURITY_KB_SEEDS) {
      return;
    }
    SECURITY_KB_SEEDS.entrySet().removeIf(entry -> nowMs > entry.getValue().expiresAtMs());
    if (SECURITY_KB_SEEDS.size() < MAX_SECURITY_KB_SEEDS) {
      return;
    }
    int toRemove = SECURITY_KB_SEEDS.size() - MAX_SECURITY_KB_SEEDS + 1;
    var iterator = SECURITY_KB_SEEDS.keySet().iterator();
    while (toRemove > 0 && iterator.hasNext()) {
      iterator.next();
      iterator.remove();
      toRemove--;
    }
  }

  private static boolean consumeSecurityKeyboardSeedIfPresent(Session clientSession, long nowMs) {
    String key = securityKeyboardKey(clientSession);
    if (key.isEmpty()) {
      return true;
    }
    SecurityKeyboardSeed issued = SECURITY_KB_SEEDS.remove(key);
    if (issued == null) {
      return true;
    }
    return !clientSession.isRevoked() && nowMs <= issued.expiresAtMs();
  }

  private static void handleSessionPreferences(
      P12WaveStateDao stateDao,
      int characterId,
      Session clientSession,
      int opcode,
      Packet packet) {
    if (opcode == OP_SET_ALLOW_DISPLAY_INFO) {
      if (packet.bodyLength() < 9) {
        log.debug(
            "Ignoring short 0x4D1E SetAllowDisplayPlayerInfo packet for character={} bytes={}",
            characterId,
            packet.bodyLength());
        return;
      }
      boolean allowed = (packet.body()[8] & 0xFF) != 0;
      stateDao.putPreference(characterId, "allow_display_info", Boolean.toString(allowed));
      return;
    }
    if (opcode == OP_SET_ANONYMITY_STATE) {
      if (packet.bodyLength() < 1) {
        log.debug("Ignoring empty 0x7637 SetAnonymityState packet for character={}", characterId);
        return;
      }
      boolean anonymous = (packet.body()[0] & 0xFF) != 0;
      if (clientSession != null && clientSession.accountId() > 0 && stateDao.database() != null) {
        SessionValuesDao.updateAnonymity(stateDao.database(), clientSession.accountId(), anonymous);
      }
      stateDao.putPreference(characterId, "anonymity_state", Boolean.toString(anonymous));
      return;
    }
    if (opcode == OP_UPDATE_CUSTOM_CUT_MENU) {
      saveCustomCutMenu(stateDao, characterId, packet);
      return;
    }
    if (opcode == OP_UPDATE_CUSTOM_HUD_OFFSET) {
      P12SessionPreferenceStore.saveRawPayload(stateDao, characterId, opcode, packet.body());
      return;
    }
    if (opcode == OP_UPDATE_PLAYER_OPTION) {
      savePlayerOption(stateDao, characterId, packet);
      return;
    }
    if (opcode == OP_ALIVE) {
      handleAlive(characterId, packet);
      return;
    }
    if (opcode == OP_ON_NEWBIE_EXPIRED) {
      handleOnNewbieExpired(stateDao, characterId, packet);
      return;
    }
    if (opcode == OP_LOG_OTP_ON) {
      handleLogOtpOn(stateDao, characterId, packet);
      return;
    }
    if (opcode == OP_ACCESSED_PLAYER_COUNT) {
      handleAccessedPlayerCount(stateDao, characterId, packet);
      return;
    }
    if (opcode == OP_REQUEST_USAGE_INFO) {
      handleRequestUsageInfo(stateDao, characterId, packet);
    }
  }

  private static void savePlayerOption(P12WaveStateDao stateDao, int characterId, Packet packet) {
    byte[] body = packet.body();
    if (body.length > P12SessionPreferenceStore.MAX_RAW_PAYLOAD_BYTES) {
      log.warn(
          "Rejecting oversized 0x5C9F UpdatePlayerOption payload for character={} bytes={}",
          characterId,
          body.length);
      return;
    }
    byte[] normalized = P12SessionPreferenceStore.unwrapNarrowStringPayload(body);
    P12SessionPreferenceStore.saveRawPayload(
        stateDao, characterId, OP_UPDATE_PLAYER_OPTION, normalized);
  }

  private static void handleAlive(int characterId, Packet packet) {
    if (packet.bodyLength() > MAX_ALIVE_PAYLOAD_BYTES) {
      log.warn(
          "Rejecting oversized 0x0A45 Alive payload for character={} bytes={}",
          characterId,
          packet.bodyLength());
      return;
    }
    long nowMs = heartbeatClockMs.getAsLong();
    if (!SESSION_HEARTBEATS.containsKey(characterId)) {
      evictSessionHeartbeatsIfOversized(nowMs);
    }
    SESSION_HEARTBEATS.compute(
        characterId,
        (id, previous) ->
            new SessionHeartbeatState(nowMs, previous == null ? 1L : previous.aliveCount() + 1L));
  }

  private static void evictSessionHeartbeatsIfOversized(long nowMs) {
    if (SESSION_HEARTBEATS.size() < MAX_SESSION_HEARTBEATS) {
      return;
    }
    long staleCutoffMs = nowMs - SESSION_HEARTBEAT_TTL_MS;
    SESSION_HEARTBEATS.entrySet().removeIf(entry -> entry.getValue().lastAliveAtMs() < staleCutoffMs);
    if (SESSION_HEARTBEATS.size() < MAX_SESSION_HEARTBEATS) {
      return;
    }
    Integer oldestKey = null;
    long oldestAtMs = Long.MAX_VALUE;
    for (var entry : SESSION_HEARTBEATS.entrySet()) {
      long ts = entry.getValue().lastAliveAtMs();
      if (ts < oldestAtMs) {
        oldestAtMs = ts;
        oldestKey = entry.getKey();
      }
    }
    if (oldestKey != null) {
      SESSION_HEARTBEATS.remove(oldestKey);
    }
    int toRemove = SESSION_HEARTBEATS.size() - MAX_SESSION_HEARTBEATS + 1;
    var iterator = SESSION_HEARTBEATS.keySet().iterator();
    while (toRemove > 0 && iterator.hasNext()) {
      iterator.next();
      iterator.remove();
      toRemove--;
    }
  }

  private static void handleOnNewbieExpired(
      P12WaveStateDao stateDao, int characterId, Packet packet) {
    if (packet.bodyLength() > MAX_SESSION_SIGNAL_PAYLOAD_BYTES) {
      log.warn(
          "Rejecting oversized 0x7411 OnNewbieExpired payload for character={} bytes={}",
          characterId,
          packet.bodyLength());
      return;
    }
    if (!loadNewbieExpired(stateDao, characterId)) {
      stateDao.putPreference(characterId, "newbie_expired", "true");
    }
  }

  private static void handleLogOtpOn(P12WaveStateDao stateDao, int characterId, Packet packet) {
    if (packet.bodyLength() > MAX_SESSION_SIGNAL_PAYLOAD_BYTES) {
      log.warn(
          "Rejecting oversized 0xADFC LogOTPOn payload for character={} bytes={}",
          characterId,
          packet.bodyLength());
      return;
    }
    long nowMs = System.currentTimeMillis();
    stateDao.putPreference(characterId, "otp_logged_on", "true");
    stateDao.putPreference(characterId, "otp_logged_on_at_ms", Long.toString(nowMs));
  }

  private static void handleAccessedPlayerCount(
      P12WaveStateDao stateDao, int characterId, Packet packet) {
    int length = packet.bodyLength();
    if (length > MAX_SESSION_TELEMETRY_PAYLOAD_BYTES || (length > 0 && length < 4)) {
      log.warn(
          "Rejecting malformed 0xE98A AccessedPlayerCount payload for character={} bytes={}",
          characterId,
          length);
      return;
    }
    long reportedCount =
        length >= 4 ? Integer.toUnsignedLong(P12WireDecoders.readIntAt(packet.body(), 0)) : 0L;
    int nextReports = loadAccessedPlayerCountReports(stateDao, characterId) + 1;
    stateDao.putPreference(characterId, "accessed_player_count_last", Long.toString(reportedCount));
    stateDao.putPreference(
        characterId, "accessed_player_count_reports", Integer.toString(nextReports));
    stateDao.putPreference(
        characterId, "accessed_player_count_at_ms", Long.toString(System.currentTimeMillis()));
  }

  private static void handleRequestUsageInfo(
      P12WaveStateDao stateDao, int characterId, Packet packet) {
    int length = packet.bodyLength();
    if (length > MAX_SESSION_TELEMETRY_PAYLOAD_BYTES) {
      log.warn(
          "Rejecting oversized 0xF4EF RequestUsageInfo payload for character={} bytes={}",
          characterId,
          length);
      return;
    }
    int nextRequests = loadUsageInfoRequestCount(stateDao, characterId) + 1;
    stateDao.putPreference(characterId, "usage_info_requests", Integer.toString(nextRequests));
    stateDao.putPreference(characterId, "usage_info_last_bytes", Integer.toString(length));
    stateDao.putPreference(
        characterId, "usage_info_at_ms", Long.toString(System.currentTimeMillis()));
  }

  private static void saveCustomCutMenu(P12WaveStateDao stateDao, int characterId, Packet packet) {
    if (packet.bodyLength() < 4) {
      log.warn(
          "Rejecting short 0xC85B UpdateCustomCutMenu packet for character={} bytes={}",
          characterId,
          packet.bodyLength());
      return;
    }
    String menu = decodeStrictWideString(packet.body());
    if (menu == null || menu.length() > MAX_CUSTOM_CUT_MENU_CHARS) {
      log.warn(
          "Rejecting invalid 0xC85B UpdateCustomCutMenu payload for character={} chars={}",
          characterId,
          menu == null ? -1 : menu.length());
      return;
    }
    stateDao.putPreference(characterId, "custom_cut_menu", menu);
  }

  private static String decodeStrictWideString(byte[] body) {
    if (body == null || body.length < 4) {
      return null;
    }
    int codeUnits = (body[0] & 0xFF) | ((body[1] & 0xFF) << 8);
    int byteEnd = 2 + codeUnits * 2;
    if (codeUnits < 1 || byteEnd > body.length) {
      return null;
    }
    if (body[byteEnd - 2] != 0 || body[byteEnd - 1] != 0) {
      return null;
    }
    if (codeUnits == 1) {
      return body.length == 4 ? "" : null;
    }
    return new String(body, 2, (codeUnits - 1) * 2, StandardCharsets.UTF_16LE);
  }

  private static boolean isSecondPasswordOpcode(int opcode) {
    return opcode == OP_CREATE_SECOND_PWD
        || opcode == OP_AUTH_SECOND_PWD
        || opcode == OP_DELETE_SECOND_PWD
        || opcode == OP_CHANGE_SECOND_PWD
        || opcode == OP_RESET_SECOND_PWD
        || opcode == OP_DELETE_SECOND_PWD_RESET;
  }

  private static boolean handleSecondPassword(
      P12WaveStateDao stateDao,
      int characterId,
      Session clientSession,
      int opcode,
      Packet packet,
      Map<String, Object> overrides) {
    if (!isSecondPasswordOpcode(opcode)) {
      return false;
    }
    if (opcode == OP_RESET_SECOND_PWD || opcode == OP_DELETE_SECOND_PWD_RESET) {
      clearSecurityKeyboardSeed(clientSession);
    } else if (!consumeSecurityKeyboardSeedIfPresent(clientSession, securityKbClockMs.getAsLong())) {
      throw new BusinessRejectionException("expired security keyboard seed");
    }
    long nowMs = System.currentTimeMillis();
    SessionValuesDao.ensureSecondPasswordSchema(stateDao.database());
    SecondPasswordOutcome outcome;
    try {
      outcome = executeSecondPasswordAtomic(stateDao, clientSession, characterId, opcode, packet, nowMs);
    } catch (RuntimeException failure) {
      if (stateDao.database() == null || !SessionValuesDao.isMissingSchemaThrowable(failure)) {
        throw failure;
      }
      SessionValuesDao.invalidateSecondPasswordSchemaCache(stateDao.database());
      SessionValuesDao.ensureSecondPasswordSchema(stateDao.database());
      outcome = executeSecondPasswordAtomic(stateDao, clientSession, characterId, opcode, packet, nowMs);
    }

    switch (opcode) {
      case OP_CREATE_SECOND_PWD -> {
        if (outcome.success() && clientSession != null) {
          clientSession.secondPasswordRequired(true);
          clientSession.secondPasswordAuthenticated(false);
        }
        overrides.put("Result", outcome.result());
      }
      case OP_AUTH_SECOND_PWD -> {
        if (outcome.success() && clientSession != null) {
          clientSession.secondPasswordRequired(true);
          clientSession.secondPasswordAuthenticated(true);
        }
        overrides.put("RetryCount", outcome.retryCount());
        overrides.put("AuthState", outcome.authState());
        overrides.put("Result", outcome.result());
      }
      case OP_DELETE_SECOND_PWD -> {
        if (outcome.success() && clientSession != null) {
          clientSession.secondPasswordRequired(false);
          clientSession.secondPasswordAuthenticated(false);
        }
        overrides.put("RetryCount", outcome.retryCount());
        overrides.put("Result", outcome.result());
      }
      case OP_CHANGE_SECOND_PWD -> {
        if (outcome.success() && clientSession != null) {
          clientSession.secondPasswordRequired(true);
          clientSession.secondPasswordAuthenticated(true);
        }
        overrides.put("RetryCount", outcome.retryCount());
        overrides.put("Result", outcome.result());
      }
      case OP_RESET_SECOND_PWD -> {
        if (outcome.success() && clientSession != null) {
          clientSession.secondPasswordRequired(true);
        }
        overrides.put("ResetDateTime", outcome.resetDateTimeMicros());
        overrides.put("IsSuccess", outcome.success());
      }
      case OP_DELETE_SECOND_PWD_RESET -> {
        if (outcome.success() && clientSession != null) {
          clientSession.secondPasswordRequired(false);
          clientSession.secondPasswordAuthenticated(false);
        }
        overrides.put("IsSuccess", outcome.success());
        overrides.put("OldSecondPasswordState", outcome.oldState());
        overrides.put("OldSecondPasswordResetDateTime", outcome.resetDateTimeMicros());
      }
      default -> {}
    }
    return true;
  }

  private static SecondPasswordOutcome executeSecondPasswordAtomic(
      P12WaveStateDao stateDao,
      Session clientSession,
      int characterId,
      int opcode,
      Packet packet,
      long nowMs) {
    return stateDao.runAtomic(
        true,
        connection -> {
          long accountId = resolveSecondPasswordAccountId(connection, clientSession, characterId);
          return switch (opcode) {
            case OP_CREATE_SECOND_PWD ->
                SessionValuesDao.createSecondPassword(
                    connection,
                    accountId,
                    P12WireDecoders.tryReadWideString(packet.body()),
                    nowMs);
            case OP_AUTH_SECOND_PWD ->
                SessionValuesDao.authenticateSecondPassword(
                    connection,
                    accountId,
                    P12WireDecoders.tryReadWideString(packet.body()),
                    nowMs);
            case OP_DELETE_SECOND_PWD ->
                SessionValuesDao.deleteSecondPassword(
                    connection,
                    accountId,
                    P12WireDecoders.tryReadWideString(packet.body()),
                    nowMs);
            case OP_CHANGE_SECOND_PWD -> {
              String rawOld = P12WireDecoders.tryReadWideString(packet.body());
              int nextOff = P12WireDecoders.nextWideStringOffset(packet.body(), 0);
              String rawNew = P12WireDecoders.tryReadWideStringAt(packet.body(), nextOff);
              yield SessionValuesDao.changeSecondPassword(
                  connection, accountId, rawOld, rawNew, nowMs);
            }
            case OP_RESET_SECOND_PWD ->
                SessionValuesDao.requestResetSecondPassword(connection, accountId, nowMs);
            case OP_DELETE_SECOND_PWD_RESET ->
                SessionValuesDao.deleteSecondPasswordByReset(connection, accountId, nowMs);
            default ->
                new SecondPasswordOutcome(
                    false, 1, 0, 0, SessionValuesDao.SECOND_PASSWORD_STATE_NOT_CONFIGURED, 0L);
          };
        });
  }

  private static long resolveSecondPasswordAccountId(
      Connection connection, Session clientSession, int characterId) throws SQLException {
    if (clientSession != null && clientSession.accountId() > 0L) {
      return clientSession.accountId();
    }
    boolean hasGameCharacter = tableExists(connection, "game_character");
    if (hasGameCharacter && characterId > 0) {
      try (PreparedStatement query =
          connection.prepareStatement("SELECT account_id FROM game_character WHERE id=?")) {
        query.setInt(1, characterId);
        try (ResultSet rows = query.executeQuery()) {
          if (rows.next()) {
            long accountId = rows.getLong(1);
            if (accountId > 0L) {
              return accountId;
            }
          }
        }
      }
    }
    boolean hasAccountTable = tableExists(connection, "account");
    if (hasAccountTable && clientSession != null && !clientSession.account().isBlank()) {
      try (PreparedStatement query =
          connection.prepareStatement("SELECT id FROM account WHERE login=?")) {
        query.setString(1, clientSession.account());
        try (ResultSet rows = query.executeQuery()) {
          if (rows.next()) {
            long accountId = rows.getLong(1);
            if (accountId > 0L) {
              return accountId;
            }
          }
        }
      }
    }
    if (clientSession != null
        && clientSession.channel() == null
        && characterId > 0
        && !hasAccountTable
        && !hasGameCharacter) {
      return characterId;
    }
    return -1L;
  }

  private static boolean tableExists(Connection connection, String tableName) throws SQLException {
    try (PreparedStatement query =
        connection.prepareStatement(
            "SELECT 1 FROM sqlite_master WHERE type='table' AND name=? LIMIT 1")) {
      query.setString(1, tableName);
      try (ResultSet rows = query.executeQuery()) {
        return rows.next();
      }
    }
  }

  private static void handleEvent(
      P12WaveStateDao stateDao,
      int characterId,
      int opcode,
      Packet packet,
      Map<String, Object> overrides) {
    if (handleEventAttendanceAndBingo(stateDao, characterId, opcode, packet, overrides)) {
      return;
    }
    if (handleEventGachaAndMinigames(stateDao, characterId, opcode, packet, overrides)) {
      return;
    }
    if (P12OnTimeAndPeriodEventService.handleDefault(
        stateDao, characterId, opcode, packet, overrides)) {
      return;
    }
    throw new BusinessRejectionException(
        "unregistered event opcode: 0x" + Integer.toHexString(opcode));
  }

  private static boolean handleEventAttendanceAndBingo(
      P12WaveStateDao stateDao,
      int characterId,
      int opcode,
      Packet packet,
      Map<String, Object> overrides) {
    if (P12AttendanceRouletteService.handleDefault(
        stateDao, characterId, opcode, packet, overrides)) {
      return true;
    }
    if (opcode == OP_BINGO_DATA
        || opcode == OP_EVENT_BINGO_USE
        || opcode == OP_EVENT_RESET_BOARD
        || opcode == OP_EVENT_BINGO_STACK_REWARD) {
      return P12BingoEventService.handle(stateDao, characterId, opcode, packet.body(), overrides);
    }
    if (opcode == OP_EVENT_FATIGUE) {
      P12ConfiguredEventService.defaultInstance()
          .handleFatigueEvent(stateDao, characterId, packet, overrides);
      return true;
    }
    return P12SocialActivityEventService.handle(stateDao, characterId, opcode, packet, overrides);
  }

  private static boolean handleEventGachaAndMinigames(
      P12WaveStateDao stateDao,
      int characterId,
      int opcode,
      Packet packet,
      Map<String, Object> overrides) {
    if (opcode == OP_EVENT_GACHA_GET) {
      P12GachaBoardService.handleGetBoard(stateDao, characterId, packet, overrides);
      return true;
    }
    if (opcode == OP_EVENT_GACHA_PICK) {
      P12GachaBoardService.handlePickCell(stateDao, characterId, packet, overrides);
      return true;
    }
    if (opcode == OP_EVENT_GACHA_RESET) {
      P12GachaBoardService.handleResetBoard(stateDao, characterId, packet, overrides);
      return true;
    }
    if (opcode == OP_EVENT_PUZZLE_INFO) {
      P12PuzzleEventService.handlePuzzleInfo(stateDao, characterId, packet, overrides);
      return true;
    }
    if (opcode == OP_EVENT_PUZZLE_USE) {
      P12PuzzleEventService.handleUsePuzzleItem(stateDao, characterId, packet, overrides);
      return true;
    }
    if (opcode == OP_EVENT_PUZZLE_ATTENDANCE) {
      P12PuzzleEventService.handleActivePuzzleAttendance(stateDao, characterId, packet, overrides);
      return true;
    }
    if (opcode == OP_EVENT_PAPER_AIRPLANE) {
      P12MinigameEventService.handlePaperAirplane(stateDao, characterId, packet, overrides);
      return true;
    }
    if (opcode == OP_EVENT_KEYPUSH_START) {
      P12MinigameEventService.handleKeypushStart(stateDao, characterId, packet, overrides);
      return true;
    }
    if (opcode == OP_EVENT_KEYPUSH_REWARD) {
      P12MinigameEventService.handleKeypushReward(stateDao, characterId, packet, overrides);
      return true;
    }
    if (opcode == OP_EVENT_BUILDING) {
      P12MinigameEventService.handleBuilding(stateDao, characterId, packet, overrides);
      return true;
    }
    if (opcode == OP_EVENT_BUILDING_REWARD) {
      P12MinigameEventService.handleBuildingEventReward(stateDao, characterId, packet, overrides);
      return true;
    }
    if (opcode == OP_EVENT_MINIGAME_PLAY) {
      P12MinigameEventService.handleMiniGamePlay(stateDao, characterId, packet, overrides);
      return true;
    }
    if (opcode == OP_EVENT_MINIGAME_REWARD) {
      P12MinigameEventService.handleMiniGameReward(stateDao, characterId, packet, overrides);
      return true;
    }
    if (opcode == OP_EVENT_KRIPET_EXP) {
      P12KriPetEventService.useExpCard(stateDao, characterId, packet, overrides);
      return true;
    }
    if (opcode == OP_EVENT_EVOLVE_KRIPET) {
      P12KriPetEventService.evolvePet(stateDao, characterId, packet, overrides);
      return true;
    }
    if (opcode == OP_EVENT_LUCKY_DRAW) {
      P12ConfiguredEventService.defaultInstance()
          .handleLuckyDraw(stateDao, characterId, packet, overrides);
      return true;
    }
    if (opcode == OP_EVENT_PRESENT_READY) {
      P12ConfiguredEventService.defaultInstance()
          .handlePresentReady(stateDao, characterId, packet, overrides);
      return true;
    }
    return false;
  }

  private static boolean constantTimeEquals(String expected, String actual) {
    return MessageDigest.isEqual(
        expected.getBytes(StandardCharsets.UTF_8), actual.getBytes(StandardCharsets.UTF_8));
  }

  private static int parseNonNegativeInt(String raw) {
    if (raw == null || raw.isEmpty() || raw.length() > 9) {
      return 0;
    }
    for (int i = 0; i < raw.length(); i++) {
      if (!Character.isDigit(raw.charAt(i))) {
        return 0;
      }
    }
    return Integer.parseInt(raw);
  }

  private static long parseNonNegativeLong(String raw) {
    if (raw == null || raw.isEmpty() || raw.length() > 18) {
      return 0L;
    }
    for (int i = 0; i < raw.length(); i++) {
      if (!Character.isDigit(raw.charAt(i))) {
        return 0L;
      }
    }
    return Long.parseLong(raw);
  }

  private static String sha256Hex(String input) {
    try {
      MessageDigest digest = MessageDigest.getInstance("SHA-256");
      byte[] raw = digest.digest(input.getBytes(StandardCharsets.UTF_8));
      StringBuilder builder = new StringBuilder(raw.length * 2);
      for (byte value : raw) {
        builder.append(String.format("%02x", value));
      }
      return builder.toString();
    } catch (NoSuchAlgorithmException failure) {
      throw new IllegalStateException("SHA-256 unavailable", failure);
    }
  }
}
