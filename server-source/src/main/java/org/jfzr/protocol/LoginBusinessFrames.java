/* 【模块职责】构造网关登录、账户选项、频道列表及交接业务帧。
 * 【上游入口与下游输出】GatewayHandler 从 GameContext 的 loginFrames 获取按编号或 opcode 生成的 Packet。
 * 【线程模型与不变量】每个请求绑定当前会话；频道交接不能拿其他账户的角色投影。
 * 【安全修改指南（供人类与轻量 AI 阅读）】修改后跑 Phase4TransportRegression 连同 p4_feature_completion_e2e.py 的账户选项。
 */

package org.jfzr.protocol;

import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;
import java.util.function.IntSupplier;
import org.jfzr.config.ServerConfig;
import org.jfzr.data.Database;
import org.jfzr.data.InputCommandMigration;
import org.jfzr.data.dao.AccountDao;
import org.jfzr.data.dao.AccountOptionDao;
import org.jfzr.data.dao.CharacterDao;
import org.jfzr.data.dao.SessionValuesDao;
import org.jfzr.fairplay.FairPlayBanStore;
import org.jfzr.feature.DailyGrants;
import org.jfzr.feature.FeatureDb;
import org.jfzr.feature.FeaturePackets;
import org.jfzr.feature.FeatureService;
import org.jfzr.forensics.L120CanonicalJson;
import org.jfzr.game.GameContext;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class LoginBusinessFrames {
  private static final Logger log = LoggerFactory.getLogger(LoginBusinessFrames.class);
  private static final RawLzmaCodec.Properties OPTION_LZMA =
      new RawLzmaCodec.Properties(3, 0, 2, 16384);
  private static final String EMPTY_CANONICAL_OPTION_JSON =
      "{\"IC\":{\"Commands\":[]},\"OP\":[],\"Ver\":1}";

  private record SanitizedOptions(String json, String strippedKeys) {}

  private final GameContext ctx;
  private final Database db;
  private final ServerConfig config;
  private final AccountDao accounts;
  private final IntSupplier onlinePlayers;
  private final ZoneId returneeExpiryZone;
  private final org.jfzr.session.AccountRegistry tickets = new org.jfzr.session.AccountRegistry();

  public LoginBusinessFrames(GameContext gameContext) {
    this.ctx = Objects.requireNonNull(gameContext);
    this.db = gameContext.database();
    this.config = gameContext.config();
    this.accounts = gameContext.accounts();
    this.returneeExpiryZone = LobbyAccountViews.returneeExpiryZone(db, config);
    this.onlinePlayers = () -> gameContext.sessions().byStage(Stage.GAME).size();
  }

  public LoginBusinessFrames(
      Database inputDatabase,
      ServerConfig serverConfig,
      AccountDao accountDao,
      IntSupplier intSupplier) {
    this.ctx = null;
    this.db = Objects.requireNonNull(inputDatabase);
    this.config = Objects.requireNonNull(serverConfig);
    this.accounts = Objects.requireNonNull(accountDao);
    this.onlinePlayers = Objects.requireNonNull(intSupplier);
    this.returneeExpiryZone = LobbyAccountViews.returneeExpiryZone(db, config);
  }

  public Packet byIndex(Session clientSession, int byIndexIndex) {
    return switch (byIndexIndex) {
      case 1 ->
          new Packet(
              59259,
              LoginProtocolCodec.itemPackageFeverPoints(LobbyAccountViews.fever(this.db, this.accountId(clientSession))));
      case 2 ->
          new Packet(
              15433,
              LoginProtocolCodec.kirenosSpentFatigue(
                  LobbyAccountViews.profileInt(this.db, this.accountId(clientSession), "kirenos_spent_fatigue")));
      case 3 ->
          new Packet(
              20065,
              LoginProtocolCodec.premiumPlayerSlot(
                  LobbyAccountViews.profileInt(this.db, this.accountId(clientSession), "premium_slots")));
      case 4, 6, 8, 10, 11 -> LobbyAccountViews.configuration(this.db, byIndexIndex);
      case 5 -> new Packet(65402, LoginProtocolCodec.configurationEnd(LobbyAccountViews.now()));
      case 7 -> new Packet(23493, LoginProtocolCodec.configurationEnd(LobbyAccountViews.now()));
      case 9 -> new Packet(63164, LoginProtocolCodec.configurationEnd(LobbyAccountViews.now()));
      case 12 -> new Packet(29539, LoginProtocolCodec.npcRenderInfoEnd());
      case 13 -> new Packet(22454, LoginProtocolCodec.logOn(this.logOn(clientSession)));
      case 14 ->
          new Packet(
              35471,
              LoginProtocolCodec.eventNomineeList(LobbyAccountViews.nominees(this.db, this.accountId(clientSession))));
      case 15 -> this.accountOption(clientSession);
      case 16 -> this.channelList();
      case 17 -> this.allowSwitchChannel(clientSession);
      default ->
          throw new IllegalArgumentException("Unknown login definition index " + byIndexIndex);
    };
  }

  public Packet byOpcode(Session clientSession, int byOpcodeIndex) {
    return switch (byOpcodeIndex) {
      case 2151 -> this.byIndex(clientSession, 15);
      case 22454 -> this.byIndex(clientSession, 13);
      case 28780 -> this.byIndex(clientSession, 17);
      case 32267 -> this.byIndex(clientSession, 16);
      default -> throw new IllegalArgumentException("Unsupported login business opcode");
    };
  }

  private long accountId(Session clientSession) {
    if (clientSession.account() != null && !clientSession.account().isBlank()) {
      long findOrCreate = this.accounts.findOrCreate(clientSession.account(), "").id();

      try {
        try (Connection currentConnection = this.db.open();
            PreparedStatement insertAccountLoginProfile =
                currentConnection.prepareStatement(
                    "INSERT OR IGNORE INTO account_login_profile(account_id) VALUES(?)"); ) {
          insertAccountLoginProfile.setLong(1, findOrCreate);
          insertAccountLoginProfile.executeUpdate();
        }

        return findOrCreate;
      } catch (SQLException sqlFailure) {
        throw new IllegalStateException("Cannot initialize login business profile", sqlFailure);
      }
    } else {
      throw new IllegalArgumentException("Login account missing");
    }
  }

  private LoginProtocolCodec.LogOn logOn(Session clientSession) {
    long currentAccountId = this.accountId(clientSession);
    FeatureDb featureDb = new FeatureDb(this.db);
    DailyGrants.accountLevel(new FeatureService(featureDb), featureDb, currentAccountId);
    FeatureDb.Vip vip = featureDb.vip(currentAccountId);
    LocalDateTime localDateTime = FeaturePackets.parseExpire(featureDb.displayMembership(vip));
    boolean currentEnabled = localDateTime != null && localDateTime.isAfter(LocalDateTime.now());
    String[] vipRuleFor = featureDb.vipRuleFor(vip.point());

    try (Connection currentConnection = this.db.open();
        PreparedStatement findGameCharacter =
            currentConnection.prepareStatement(
                "SELECT p.*,a.login,a.publisher,a.banned,a.created_at,a.last_login_at,EXISTS(SELECT 1 FROM game_character ch WHERE ch.account_id=a.id) AS has_player FROM account a JOIN account_login_profile p ON p.account_id=a.id WHERE a.id=?"); ) {
      findGameCharacter.setLong(1, currentAccountId);

      try (ResultSet currentRows = findGameCharacter.executeQuery()) {
        if (!currentRows.next()) {
          throw new IllegalStateException("Missing login business profile");
        }

        return readLogOnRow(
            currentRows, featureDb, vip, currentAccountId, currentEnabled, vipRuleFor);
      }
    } catch (SQLException sqlFailure) {
      throw new IllegalStateException("Cannot read login account state", sqlFailure);
    }
  }

  private LoginProtocolCodec.LogOn readLogOnRow(
      ResultSet currentRows,
      FeatureDb featureDb,
      FeatureDb.Vip vip,
      long currentAccountId,
      boolean currentEnabled,
      String[] vipRuleFor)
      throws SQLException {
    Map lookup = LobbyAccountViews.attendance(this.db, currentAccountId, "SCHOOL_V2");
    LoginProtocolCodec.Attendance currentAttendance =
        LobbyAccountViews.attendance(this.db, currentAccountId, "ATTEND")
            .getOrDefault(0, new LoginProtocolCodec.Attendance(0L, 0, 0));
    LoginProtocolCodec.Attendance localAttendance =
        LobbyAccountViews.attendance(this.db, currentAccountId, "SCHOOL")
            .getOrDefault(0, new LoginProtocolCodec.Attendance(0L, 0, 0));
    return new LoginProtocolCodec.LogOn(
        0,
        currentRows.getString("login"),
        currentRows.getInt("age"),
        0,
        0,
        currentRows.getInt("is_gm") != 0,
        currentRows.getInt("is_bm") != 0,
        currentRows.getInt("is_specific") != 0,
        currentRows.getInt("has_player") == 0,
        this.config.worldName(),
        LobbyAccountViews.setting(this.db, "world.id"),
        LobbyAccountViews.setting(this.db, "payments.url"),
        currentAccountId,
        LobbyAccountViews.readReturnee(this.returneeExpiryZone, currentRows),
        currentEnabled,
        LobbyAccountViews.time(featureDb.displayMembership(vip)),
        LobbyAccountViews.time(currentRows.getString("created_at")),
        LobbyAccountViews.time(currentRows.getString("block_expiration")),
        currentRows.getInt("block_type"),
        currentRows.getString("block_reason"),
        currentRows.getInt("block_grade"),
        LobbyAccountViews.time(currentRows.getString("block_grade_expiration")),
        LobbyAccountViews.setting(this.db, "portal.id"),
        LobbyAccountViews.setting(this.db, "portal.id").isBlank() ? "" : currentRows.getString("login"),
        LobbyAccountViews.readVip(currentRows, vip, vipRuleFor),
        currentAttendance,
        localAttendance,
        lookup,
        LobbyAccountViews.time(currentRows.getString("second_password_reset")),
        currentRows.getInt("card_collection_point"),
        currentRows.getInt("card_collection_gold_point"),
        currentRows.getInt("card_collection_myth_point"),
        LobbyAccountViews.cards(this.db, currentAccountId),
        LobbyAccountViews.redrawCards(this.db, currentAccountId),
        currentRows.getInt("channel_type"),
        currentRows.getInt("is_anonymity") != 0);
  }

  private Packet accountOption(Session session) {
    return this.accountOption(authenticatedAccount(session));
  }

  private Packet accountOption(long account) {
    try (var connection = this.db.open()) {
      LobbyPreferenceData.StoredAccountOption option;
      String optionJson;
      try (var txn = new org.jfzr.feature.WriteTxn(connection)) {
        InputCommandMigration.ensureAccount(connection, account);
        SessionValuesDao.ensureSecurityOption(connection, account);
        option = LobbyPreferenceData.readStoredAccountOption(connection, account);
        optionJson = resolveAuthoritativeOptionJson(connection, account, option.json());
        txn.commit();
      }
      return new Packet(
          0x0867,
          LoginProtocolCodec.accountOption(
              account,
              optionJson,
              option.reset(),
              0,
              RawLzmaCodec.compressor(OPTION_LZMA)));
    } catch (SQLException failure) {
      throw new IllegalStateException("Cannot read account options", failure);
    }
  }

  public Packet requestedAccountOption(Session session, Packet packet) {
    if (packet.opcode() != 0x80ea) {
      throw new IllegalArgumentException("Wrong account option query");
    }

    long account = authenticatedAccount(session);
    byte[] payload = NativeRequestEnvelope.payload(packet, 0, 8);
    if (payload.length != 0
        && (payload.length != 8 || new PacketReader(payload).u64() != account)) {
      throw new IllegalArgumentException("Account option query owner differs from session");
    }
    return this.accountOption(account);
  }

  public void updateAccountOption(Session session, Packet packet) {
    if (packet.opcode() != 0xf969) {
      throw new IllegalArgumentException("Wrong account option update");
    }

    long account = authenticatedAccount(session);
    var input = new PacketReader(NativeRequestEnvelope.payload(packet, 11, 65526));
    if (input.u64() != account) {
      throw new IllegalArgumentException("Account option owner differs from session");
    }

    String decoded = decodeAccountOptionJson(input);
    SanitizedOptions sanitized = sanitizeSecurityOptions(decoded);
    if (sanitized.strippedKeys() != null) {
      log.warn(
          "[Gateway] Stripped reserved AccountOption keys accountId={} keys={}",
          account,
          sanitized.strippedKeys());
    }
    try (var connection = this.db.open()) {
      AccountOptionDao.update(connection, account, sanitized.json());
    } catch (SQLException failure) {
      throw new IllegalStateException("Cannot persist account options", failure);
    }
  }

  private static String decodeAccountOptionJson(PacketReader input) {
    int length = input.u16();
    if (length < 2 || length != input.remaining()) {
      throw new IllegalArgumentException("Invalid account option length");
    }
    byte[] encoded = input.bytes(length);
    if (encoded[length - 1] != 0) {
      throw new IllegalArgumentException("Missing account option terminator");
    }
    String[] parts = new String(encoded, 0, length - 1, StandardCharsets.US_ASCII).split("\\|", -1);
    if (parts.length != 3) {
      throw new IllegalArgumentException("Invalid account option compression envelope");
    }
    byte[] compressed = Base64.getDecoder().decode(parts[0]);
    int inputBytes = Integer.parseInt(parts[1]);
    int outputBytes = Integer.parseInt(parts[2]);
    if (inputBytes <= 0 || inputBytes != compressed.length || outputBytes < 2 || (outputBytes & 1) != 0) {
      throw new IllegalArgumentException("Invalid account option sizes");
    }
    byte[] json =
        RawLzmaCodec.decompressSized(
            compressed,
            OPTION_LZMA,
            outputBytes,
            LobbyPreferenceData.MAX_ACCOUNT_OPTION_BYTES,
            LobbyPreferenceData.MAX_ACCOUNT_OPTION_EXPANSION_RATIO);
    try {
      return StandardCharsets.UTF_16LE.newDecoder().decode(ByteBuffer.wrap(json)).toString();
    } catch (CharacterCodingException failure) {
      throw new IllegalArgumentException("Malformed UTF-16 account options", failure);
    }
  }

  private static SanitizedOptions sanitizeSecurityOptions(String json) {
    Map<String, Object> root = L120CanonicalJson.parseObject(json);
    return stripReservedOptions(root);
  }

  private static SanitizedOptions stripReservedOptions(Map<String, Object> root) {
    Object opValue = root.get("OP");
    if (!(opValue instanceof List<?> opList)) {
      return new SanitizedOptions(L120CanonicalJson.toCanonicalJson(root), null);
    }
    List<Object> kept = new ArrayList<>(opList.size());
    List<String> stripped = new ArrayList<>();
    for (Object item : opList) {
      String reservedName = extractReservedOptionName(item);
      if (reservedName != null) {
        stripped.add(reservedName);
      } else {
        kept.add(item);
      }
    }
    root.put("OP", kept);
    String strippedKeys = stripped.isEmpty() ? null : String.join(",", stripped);
    return new SanitizedOptions(L120CanonicalJson.toCanonicalJson(root), strippedKeys);
  }

  private static String extractReservedOptionName(Object item) {
    if (!(item instanceof Map<?, ?> entry)) {
      return null;
    }
    if (entry.get("Name") instanceof String name) {
      String normalized = normalizeOptionName(name);
      if (isNormalizedReservedSecurityOptionName(normalized)) {
        return normalized;
      }
    }
    return null;
  }

  private static boolean isReservedSecurityOptionName(String name) {
    return isNormalizedReservedSecurityOptionName(normalizeOptionName(name));
  }

  private static boolean isNormalizedReservedSecurityOptionName(String normalized) {
    return normalized.equals("secondpassword_notuse")
        || normalized.startsWith("secondpassword_");
  }

  private static String normalizeOptionName(String name) {
    int start = 0;
    int end = name.length();
    while (start < end && isWhitespaceOrControl(name.charAt(start))) {
      start++;
    }
    while (end > start && isWhitespaceOrControl(name.charAt(end - 1))) {
      end--;
    }
    return name.substring(start, end).toLowerCase(Locale.ROOT);
  }

  private static boolean isWhitespaceOrControl(char ch) {
    return ch <= 0x20
        || Character.isWhitespace(ch)
        || Character.isSpaceChar(ch)
        || Character.isISOControl(ch);
  }

  private String resolveAuthoritativeOptionJson(Connection connection, long account, String json)
      throws SQLException {
    if (!isSecondPasswordConfigured(connection, account)) {
      return json;
    }
    SanitizedOptions sanitized = sanitizeOrRecoverDownlinkOptions(account, json);
    if (sanitized.strippedKeys() == null && sanitized.json().equals(json)) {
      return json;
    }
    updateStoredOptionJson(connection, account, sanitized.json());
    if (sanitized.strippedKeys() != null) {
      log.warn(
          "[Gateway] Cleaned stored reserved AccountOption keys on downlink accountId={} keys={}",
          account,
          sanitized.strippedKeys());
    }
    return sanitized.json();
  }

  private static boolean isSecondPasswordConfigured(Connection connection, long account)
      throws SQLException {
    try (var query =
        connection.prepareStatement(
            "SELECT is_configured FROM account_secondary_password_state WHERE account_id=?")) {
      query.setLong(1, account);
      try (var rows = query.executeQuery()) {
        return rows.next() && rows.getInt(1) == 1;
      }
    }
  }

  private static void updateStoredOptionJson(Connection connection, long account, String json)
      throws SQLException {
    try (var update =
        connection.prepareStatement(
            "UPDATE account_protocol_option SET json_value=?,updated_at=CURRENT_TIMESTAMP WHERE account_id=?")) {
      update.setString(1, json);
      update.setLong(2, account);
      update.executeUpdate();
    }
  }

  private static SanitizedOptions sanitizeOrRecoverDownlinkOptions(long account, String json) {
    try {
      return sanitizeSecurityOptions(json);
    } catch (L120CanonicalJson.JsonSyntaxException ex) {
      log.warn(
          "[Gateway] Recovering malformed or duplicate-key stored AccountOption on downlink accountId={} reason={}",
          account,
          ex.getMessage());
      return recoverHistoricalOptions(json);
    }
  }

  private static SanitizedOptions recoverHistoricalOptions(String json) {
    if (json == null || json.length() > L120CanonicalJson.MAX_INPUT_BYTES) {
      return new SanitizedOptions(EMPTY_CANONICAL_OPTION_JSON, null);
    }
    try {
      Map<String, Object> root =
          new LenientOptionJsonParser(json, L120CanonicalJson.MAX_NESTING_DEPTH).parseRootObject();
      return stripReservedOptions(root);
    } catch (IllegalArgumentException unrecoverable) {
      return new SanitizedOptions(EMPTY_CANONICAL_OPTION_JSON, null);
    }
  }

  /** Bounded-depth lenient JSON parser used solely to recover historical dirty DB rows on downlink. */
  private static final class LenientOptionJsonParser {
    private final String input;
    private final int length;
    private final int maxDepth;
    private int pos;

    LenientOptionJsonParser(String input, int maxDepth) {
      this.input = input;
      this.length = input.length();
      this.maxDepth = maxDepth;
    }

    Map<String, Object> parseRootObject() {
      skipWhitespace();
      if (pos >= length || input.charAt(pos) != '{') {
        throw new IllegalArgumentException("expected_object_root");
      }
      Map<String, Object> root = parseObject(0);
      skipWhitespace();
      if (pos != length) {
        throw new IllegalArgumentException("trailing_characters");
      }
      return root;
    }

    private Object parseValue(int depth) {
      skipWhitespace();
      if (pos >= length) {
        throw new IllegalArgumentException("unexpected_eof");
      }
      char ch = input.charAt(pos);
      return switch (ch) {
        case '{' -> parseObject(depth);
        case '[' -> parseArray(depth);
        case '"' -> parseString();
        case 't' -> parseLiteral("true", Boolean.TRUE);
        case 'f' -> parseLiteral("false", Boolean.FALSE);
        case 'n' -> parseLiteral("null", null);
        default -> parseNumber();
      };
    }

    private Map<String, Object> parseObject(int depth) {
      ensureDepth(depth);
      pos++;
      skipWhitespace();
      TreeMap<String, Object> map = new TreeMap<>();
      if (peek('}')) {
        pos++;
        return map;
      }
      while (true) {
        parseEntry(map, depth + 1);
        skipWhitespace();
        if (peek('}')) {
          pos++;
          return map;
        }
        expect(',');
        skipWhitespace();
      }
    }

    private void parseEntry(TreeMap<String, Object> map, int nextDepth) {
      String key = parseString();
      skipWhitespace();
      expect(':');
      Object value = parseValue(nextDepth);
      if ("Name".equals(key)
          && map.get(key) instanceof String prev
          && isReservedSecurityOptionName(prev)) {
        return;
      }
      map.put(key, value);
    }

    private List<Object> parseArray(int depth) {
      ensureDepth(depth);
      pos++;
      skipWhitespace();
      List<Object> list = new ArrayList<>();
      if (peek(']')) {
        pos++;
        return list;
      }
      while (true) {
        list.add(parseValue(depth + 1));
        skipWhitespace();
        if (peek(']')) {
          pos++;
          return list;
        }
        expect(',');
        skipWhitespace();
      }
    }

    private String parseString() {
      expect('"');
      StringBuilder out = new StringBuilder();
      while (pos < length) {
        char ch = input.charAt(pos++);
        if (ch == '"') {
          return out.toString();
        }
        out.append(ch == '\\' ? parseEscape() : ch);
      }
      throw new IllegalArgumentException("unterminated_string");
    }

    private char parseEscape() {
      if (pos >= length) {
        throw new IllegalArgumentException("unterminated_escape");
      }
      char esc = input.charAt(pos++);
      return switch (esc) {
        case '"' -> '"';
        case '\\' -> '\\';
        case '/' -> '/';
        case 'b' -> '\b';
        case 'f' -> '\f';
        case 'n' -> '\n';
        case 'r' -> '\r';
        case 't' -> '\t';
        case 'u' -> parseUnicodeEscape();
        default -> throw new IllegalArgumentException("invalid_escape");
      };
    }

    private char parseUnicodeEscape() {
      if (pos + 4 > length) {
        throw new IllegalArgumentException("short_unicode_escape");
      }
      int code = 0;
      for (int i = 0; i < 4; i++) {
        int digit = Character.digit(input.charAt(pos++), 16);
        if (digit < 0) {
          throw new IllegalArgumentException("invalid_hex_digit");
        }
        code = (code << 4) | digit;
      }
      return (char) code;
    }

    private Number parseNumber() {
      int start = pos;
      if (peek('-')) {
        pos++;
      }
      while (pos < length && isNumberChar(input.charAt(pos))) {
        pos++;
      }
      String token = input.substring(start, pos);
      if (token.isEmpty()) {
        throw new IllegalArgumentException("invalid_number");
      }
      try {
        if (token.indexOf('.') >= 0 || token.indexOf('e') >= 0 || token.indexOf('E') >= 0) {
          return new BigDecimal(token);
        }
        return parseIntegerToken(token);
      } catch (NumberFormatException ex) {
        throw new IllegalArgumentException("invalid_number", ex);
      }
    }

    private static Number parseIntegerToken(String token) {
      try {
        return Long.parseLong(token);
      } catch (NumberFormatException overflow) {
        return new BigInteger(token);
      }
    }

    private static boolean isNumberChar(char ch) {
      return (ch >= '0' && ch <= '9')
          || ch == '.'
          || ch == 'e'
          || ch == 'E'
          || ch == '+'
          || ch == '-';
    }

    private Object parseLiteral(String expected, Object value) {
      if (!input.startsWith(expected, pos)) {
        throw new IllegalArgumentException("invalid_literal");
      }
      pos += expected.length();
      return value;
    }

    private void ensureDepth(int depth) {
      if (depth >= maxDepth) {
        throw new IllegalArgumentException("max_nesting_depth_exceeded");
      }
    }

    private void skipWhitespace() {
      while (pos < length && isWhitespaceOrControl(input.charAt(pos))) {
        pos++;
      }
    }

    private boolean peek(char expected) {
      return pos < length && input.charAt(pos) == expected;
    }

    private void expect(char expected) {
      if (!peek(expected)) {
        throw new IllegalArgumentException("expected_" + expected);
      }
      pos++;
    }
  }

  public void clearInputCommandReset(Session session, Packet packet) {
    if (packet.opcode() != 38875 || (packet.bodyLength() != 0 && packet.bodyLength() != 3)) {
      throw new IllegalArgumentException("Invalid input reset acknowledgement");
    }
    long account = authenticatedAccount(session);
    LobbyPreferenceData.acknowledgeReset(db, account);
  }

  public int revokeSwitchTickets(String account) {
    return this.tickets.revokeAccount(account);
  }

  public static String extractRemoteIp(Session session) {
    if (session == null || session.channel() == null) {
      return "";
    }
    if (session.channel().remoteAddress() instanceof java.net.InetSocketAddress isa
        && isa.getAddress() != null) {
      return isa.getAddress().getHostAddress();
    }
    return "";
  }

  public AccountDao.Account resolveActiveAccount(Session session) {
    if (session == null || session.isRevoked()) {
      return null;
    }
    String account = session.account();
    if (account == null || account.isBlank()) {
      return null;
    }
    AccountDao.Account row = this.accounts.findByLogin(account);
    if (row == null || row.id() <= 0L || row.banned()) {
      return null;
    }
    String remoteIp = extractRemoteIp(session);
    if (org.jfzr.fairplay.FairPlayBanStore.activeBan(this.db, row.login(), 0L, remoteIp) != null) {
      return null;
    }
    return row;
  }

  private long authenticatedAccount(Session session) {
    if (session == null || session.account() == null || session.account().isBlank()) {
      throw new IllegalArgumentException("Authenticated account required");
    }
    AccountDao.Account row = resolveActiveAccount(session);
    if (row == null) {
      session.revoke();
      this.tickets.revokeAccount(session.account());
      throw new IllegalArgumentException("Authenticated account is banned or revoked");
    }
    return row.id();
  }

  public Packet channelList() {
    return LobbyChannelViews.channelList(db, onlinePlayers);
  }

  public Packet allowSwitchChannel(Session clientSession) {
    if (clientSession == null || clientSession.account() == null || clientSession.account().isBlank()) {
      throw new IllegalArgumentException("Authenticated account required");
    }
    if (resolveActiveAccount(clientSession) == null) {
      clientSession.revoke();
      this.tickets.revokeAccount(clientSession.account());
      throw new IllegalArgumentException("Account is banned or session revoked");
    }
    String currentSetting = LobbyAccountViews.setting(this.db, "default.channel.id");
    String issue = this.tickets.issue(currentSetting, clientSession.account());
    return new Packet(
        28780,
        LoginProtocolCodec.allowSwitchChannel(
            new LoginProtocolCodec.SwitchChannel(
                0,
                currentSetting,
                clientSession.account(),
                issue,
                List.of(
                    new LoginProtocolCodec.Address(
                        this.config.advertiseHost(), this.config.gamePort())),
                LobbyAccountViews.setting(this.db, "gateway.channel.id"))));
  }

  public Packet switchChannelResult(Session clientSession) {
    try {
      Packet currentPacket;
      try (Connection currentConnection = this.db.open();
          PreparedStatement findLoginChannel =
              currentConnection.prepareStatement(
                  "SELECT id,number,title FROM login_channel WHERE id=? AND enabled=1"); ) {
        findLoginChannel.setString(1, LobbyAccountViews.setting(this.db, "default.channel.id"));

        try (ResultSet currentRows = findLoginChannel.executeQuery()) {
          if (!currentRows.next()) {
            throw new IllegalStateException("Default game channel is unavailable");
          }

          CharacterDao.Character character =
              this.ctx != null && clientSession.characterId() > 0
                  ? this.ctx.characters().findById((long) clientSession.characterId())
                  : null;
          currentPacket =
              NativeScalarCodec.encode(
                  49034,
                  Map.of(
                      "Result",
                      0L,
                      "SelectedPlayerId",
                      character == null ? "" : character.name(),
                      "ChannelId",
                      currentRows.getString(1),
                      "ChannelNumber",
                      currentRows.getLong(2),
                      "IsPcCafe",
                      false,
                      "PcCafeCrm",
                      "",
                      "ChannelTitle",
                      currentRows.getString(3),
                      "PasswordRandomNumber",
                      0L));
        }
      }

      return currentPacket;
    } catch (SQLException sqlFailure) {
      throw new IllegalStateException("Cannot read switch-channel confirmation", sqlFailure);
    }
  }

  /** Native SwitchChannel echoes the channel, account and issued transfer key. */
  public boolean claimSwitch(Session session, byte[] body) {
    if (session == null || session.isRevoked() || !session.account().isEmpty() || body == null) {
      return false;
    }

    try {
      PacketReader input = new PacketReader(body);
      String channel = transferString(input, 128),
          account = transferString(input, 256),
          key = transferString(input, 64);
      int remaining = input.remaining();
      if (remaining != 0 && remaining != 3) {
        return false;
      }

      if (!tickets.claim(channel, account, key)) {
        return false;
      }

      AccountDao.Account row = this.accounts.findByLogin(account);
      if (row == null || row.id() <= 0L || row.banned()) {
        session.revoke();
        this.tickets.revokeAccount(row != null ? row.login() : account);
        return false;
      }
      String remoteIp = extractRemoteIp(session);
      if (org.jfzr.fairplay.FairPlayBanStore.activeBan(this.db, row.login(), 0L, remoteIp) != null) {
        session.revoke();
        this.tickets.revokeAccount(row.login());
        return false;
      }

      session.account(row.login());
      session.accountId(row.id());
      int secondPasswordState = new SessionValuesDao(this.db).secondPasswordState(row.id());
      session.secondPasswordRequired(
          secondPasswordState == SessionValuesDao.SECOND_PASSWORD_STATE_CONFIGURED);
      return true;
    } catch (IllegalArgumentException ex) {
      return false;
    }
  }

  private static String transferString(PacketReader in, int limit) {
    if (in.remaining() < 2) {
      throw new IllegalArgumentException("Missing transfer string");
    }

    int n = in.u16();
    if (n < 1 || n > limit || n * 2 > in.remaining()) {
      throw new IllegalArgumentException("Invalid transfer string");
    }

    byte[] bytes = in.bytes(n * 2);
    if (bytes[bytes.length - 1] != 0 || bytes[bytes.length - 2] != 0) {
      throw new IllegalArgumentException("Unterminated transfer string");
    }

    String text =
        new String(bytes, 0, bytes.length - 2, java.nio.charset.StandardCharsets.UTF_16LE);
    if (text.indexOf(0) != -1) {
      throw new IllegalArgumentException("Embedded null in transfer string");
    }

    return text;
  }

}
