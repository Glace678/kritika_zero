/* 【模块职责】构造网关登录、账户选项、频道列表及交接业务帧。
 * 【上游入口与下游输出】GatewayHandler 从 GameContext 的 loginFrames 获取按编号或 opcode 生成的 Packet。
 * 【线程模型与不变量】每个请求绑定当前会话；频道交接不能拿其他账户的角色投影。
 * 【安全修改指南（供人类与轻量 AI 阅读）】修改后跑 Phase4TransportRegression 连同 p4_feature_completion_e2e.py 的账户选项。
 */

package org.jfzr.protocol;

import java.lang.ref.WeakReference;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.Consumer;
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
import org.jfzr.game.GameContext;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class LoginBusinessFrames {
  private static final Logger log = LoggerFactory.getLogger(LoginBusinessFrames.class);
  private static final RawLzmaCodec.Properties OPTION_LZMA =
      new RawLzmaCodec.Properties(3, 0, 2, 16384);
  private static final String SANITIZE_OP_SQL =
      """
      SELECT
        CASE WHEN json_valid(?) = 1 AND json_type(?, '$.OP') = 'array' THEN
          (SELECT group_concat(COALESCE(json_extract(value, '$.Name'), ''), ',')
           FROM json_each(?, '$.OP')
           WHERE type = 'object'
             AND (LOWER(TRIM(COALESCE(json_extract(value, '$.Name'), ''))) = 'secondpassword_notuse'
                  OR LOWER(TRIM(COALESCE(json_extract(value, '$.Name'), ''))) LIKE 'secondpassword\\_%' ESCAPE '\\'))
        END,
        CASE WHEN json_valid(?) = 1 AND json_type(?, '$.OP') = 'array' THEN
          json_set(
            ?,
            '$.OP',
            json(COALESCE((
              SELECT json_group_array(
                CASE WHEN type IN ('object', 'array') THEN json(value) ELSE value END
              )
              FROM json_each(?, '$.OP')
              WHERE NOT (type = 'object'
                AND (LOWER(TRIM(COALESCE(json_extract(value, '$.Name'), ''))) = 'secondpassword_notuse'
                     OR LOWER(TRIM(COALESCE(json_extract(value, '$.Name'), ''))) LIKE 'secondpassword\\_%' ESCAPE '\\'))
            ), '[]'))
          )
        ELSE ? END
      """;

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
    FairPlayBanStore.addAccountBanListener(createAccountBanListener(this));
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
    FairPlayBanStore.addAccountBanListener(createAccountBanListener(this));
  }

  private static Consumer<String> createAccountBanListener(LoginBusinessFrames frames) {
    WeakReference<LoginBusinessFrames> ref = new WeakReference<>(frames);
    return new Consumer<>() {
      @Override
      public void accept(String target) {
        LoginBusinessFrames owner = ref.get();
        if (owner == null) {
          FairPlayBanStore.removeAccountBanListener(this);
          return;
        }
        owner.onAccountBanned(target);
      }
    };
  }

  private void onAccountBanned(String target) {
    if (target == null || target.isBlank()) {
      return;
    }
    this.tickets.revokeAccount(target);
    try {
      AccountDao.Account byLogin = this.accounts.findByLogin(target);
      if (byLogin != null && byLogin.login() != null && !byLogin.login().isBlank()) {
        this.tickets.revokeAccount(byLogin.login());
      }
      long numericAccountId = parsePositiveLong(target);
      if (numericAccountId > 0L) {
        String loginById = resolveLoginById(numericAccountId);
        if (loginById != null && !loginById.isBlank()) {
          this.tickets.revokeAccount(loginById);
        }
      }
    } catch (RuntimeException | SQLException failure) {
      log.debug("[Gateway] Account ban listener lookup skipped target={}: {}", target, failure.getMessage());
    }
  }

  private String resolveLoginById(long accountId) throws SQLException {
    try (Connection connection = this.db.open();
        PreparedStatement select =
            connection.prepareStatement("SELECT login FROM account WHERE id = ?")) {
      select.setLong(1, accountId);
      try (ResultSet rows = select.executeQuery()) {
        return rows.next() ? rows.getString(1) : null;
      }
    }
  }

  private static long parsePositiveLong(String text) {
    String trimmed = text.trim();
    if (trimmed.isEmpty() || trimmed.length() > 19) {
      return -1L;
    }
    for (int i = 0; i < trimmed.length(); i++) {
      char c = trimmed.charAt(i);
      if (c < '0' || c > '9') {
        return -1L;
      }
    }
    try {
      long parsed = Long.parseLong(trimmed);
      return parsed > 0L ? parsed : -1L;
    } catch (NumberFormatException ignored) {
      return -1L;
    }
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
    try (var connection = this.db.open()) {
      SanitizedOptions sanitized = sanitizeSecurityOptions(connection, decoded);
      if (sanitized.strippedKeys() != null) {
        log.warn(
            "[Gateway] Stripped reserved AccountOption keys accountId={} keys={}",
            account,
            sanitized.strippedKeys());
      }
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

  private static SanitizedOptions sanitizeSecurityOptions(Connection connection, String json)
      throws SQLException {
    try (var query = connection.prepareStatement(SANITIZE_OP_SQL)) {
      for (int i = 1; i <= 8; i++) {
        query.setString(i, json);
      }
      try (var rows = query.executeQuery()) {
        if (!rows.next()) {
          return new SanitizedOptions(json, null);
        }
        String stripped = rows.getString(1);
        return stripped == null
            ? new SanitizedOptions(json, null)
            : new SanitizedOptions(rows.getString(2), stripped);
      }
    }
  }

  private String resolveAuthoritativeOptionJson(Connection connection, long account, String json)
      throws SQLException {
    boolean configured;
    try (var query =
        connection.prepareStatement(
            "SELECT is_configured FROM account_secondary_password_state WHERE account_id=?")) {
      query.setLong(1, account);
      try (var rows = query.executeQuery()) {
        configured = rows.next() && rows.getInt(1) == 1;
      }
    }
    if (!configured) {
      return json;
    }
    SanitizedOptions sanitized = sanitizeSecurityOptions(connection, json);
    if (sanitized.strippedKeys() == null) {
      return json;
    }
    try (var update =
        connection.prepareStatement(
            "UPDATE account_protocol_option SET json_value=?,updated_at=CURRENT_TIMESTAMP WHERE account_id=?")) {
      update.setString(1, sanitized.json());
      update.setLong(2, account);
      update.executeUpdate();
    }
    log.warn(
        "[Gateway] Cleaned stored reserved AccountOption keys on downlink accountId={} keys={}",
        account,
        sanitized.strippedKeys());
    return sanitized.json();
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

  private boolean hasActiveFairPlayBan(AccountDao.Account row, String remoteIp) {
    if (FairPlayBanStore.activeBan(this.db, row.login(), 0L, remoteIp) != null) {
      return true;
    }
    return row.id() > 0L
        && FairPlayBanStore.activeBan(this.db, Long.toString(row.id()), 0L, "") != null;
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
    if (hasActiveFairPlayBan(row, remoteIp)) {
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
      if (hasActiveFairPlayBan(row, remoteIp)) {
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
