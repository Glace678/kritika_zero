/*
 * 【模块职责】构造网关登录、账户选项、频道列表及交接业务帧。
 * 【上游入口与下游输出】GatewayHandler 从 GameContext 的 loginFrames 获取按编号或 opcode 生成的 Packet。
 * 【线程模型与不变量】每个请求绑定当前会话；频道交接不能拿其他账户的角色投影。
 * 【安全修改指南（供人类与轻量 AI 阅读）】修改后跑 Phase4TransportRegression 连同 p4_feature_completion_e2e.py 的账户选项。
 */
package org.jfzr.protocol;

import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.function.IntSupplier;
import org.jfzr.config.ServerConfig;
import org.jfzr.data.Database;
import org.jfzr.data.InputCommandMigration;
import org.jfzr.data.LoginConfigurationDao;
import org.jfzr.data.dao.AccountDao;
import org.jfzr.data.dao.CharacterDao;
import org.jfzr.data.dao.SessionValuesDao;
import org.jfzr.feature.DailyGrants;
import org.jfzr.feature.FeatureDb;
import org.jfzr.feature.FeaturePackets;
import org.jfzr.feature.FeatureService;
import org.jfzr.feature.VipLoginPatch;
import org.jfzr.game.GameContext;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

public final class LoginBusinessFrames {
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
    this.returneeExpiryZone = returneeExpiryZone(db, config);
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
    this.returneeExpiryZone = returneeExpiryZone(db, config);
  }

  public Packet byIndex(Session clientSession, int byIndexIndex) {
    return switch (byIndexIndex) {
      case 1 ->
          new Packet(
              59259,
              LoginProtocolCodec.itemPackageFeverPoints(this.fever(this.accountId(clientSession))));
      case 2 ->
          new Packet(
              15433,
              LoginProtocolCodec.kirenosSpentFatigue(
                  this.profileInt(this.accountId(clientSession), "kirenos_spent_fatigue")));
      case 3 ->
          new Packet(
              20065,
              LoginProtocolCodec.premiumPlayerSlot(
                  this.profileInt(this.accountId(clientSession), "premium_slots")));
      case 4, 6, 8, 10, 11 -> this.configuration(byIndexIndex);
      case 5 -> new Packet(65402, LoginProtocolCodec.configurationEnd(now()));
      case 7 -> new Packet(23493, LoginProtocolCodec.configurationEnd(now()));
      case 9 -> new Packet(63164, LoginProtocolCodec.configurationEnd(now()));
      case 12 -> new Packet(29539, LoginProtocolCodec.npcRenderInfoEnd());
      case 13 -> new Packet(22454, LoginProtocolCodec.logOn(this.logOn(clientSession)));
      case 14 ->
          new Packet(
              35471,
              LoginProtocolCodec.eventNomineeList(this.nominees(this.accountId(clientSession))));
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

  private Packet configuration(int configurationIndex) {
    List entries = new LoginConfigurationDao(this.db).businessRows(configurationIndex);

    byte[] currentPayload =
        switch (configurationIndex) {
          case 4 -> EventConfigurationCodec.eventInfos(entries);
          default -> throw new IllegalArgumentException("Unknown configuration message index");
          case 6 -> EventConfigurationCodec.periodEventInfos(entries);
          case 8 -> EventConfigurationCodec.eventNoticeInfos(entries);
          case 10 -> EventConfigurationCodec.popStageInfos(entries);
          case 11 -> EventConfigurationCodec.npcRenderInfos(entries);
        };

    String currentText =
        switch (configurationIndex) {
          case 4 -> "CompressedSetEventInfos";
          default -> throw new IllegalArgumentException();
          case 6 -> "CompressedPeriodEventInfos";
          case 8 -> "CompressedEventNoticeInfos";
          case 10 -> "CompressedSetPopStageInfos";
          case 11 -> "CompressedNpcRenderInfos";
        };
    byte[] compressedConfiguration =
        EventConfigurationCodec.compressedConfiguration(
            currentText,
            currentPayload,
            RawLzmaCodec.compressor(new RawLzmaCodec.Properties(3, 0, 2, 16384)));
    if (configurationIndex == 6) {
      compressedConfiguration =
          new PacketWriter()
              .bytes(compressedConfiguration)
              .u32((long) Integer.parseInt(this.setting("period.event.elapsed.day")))
              .toByteArray();
    }
    char character =
        switch (configurationIndex) {
          case 4 -> '\u6c70';
          default -> throw new IllegalArgumentException();
          case 6 -> '\u8f12';
          case 8 -> '\ud085';
          case 10 -> '\u7eae';
          case 11 -> '\uaf4d';
        };
    return new Packet(character, compressedConfiguration);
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
    Map lookup = this.attendance(currentAccountId, "SCHOOL_V2");
    LoginProtocolCodec.Attendance currentAttendance =
        this.attendance(currentAccountId, "ATTEND")
            .getOrDefault(0, new LoginProtocolCodec.Attendance(0L, 0, 0));
    LoginProtocolCodec.Attendance localAttendance =
        this.attendance(currentAccountId, "SCHOOL")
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
        this.setting("world.id"),
        this.setting("payments.url"),
        currentAccountId,
        readReturnee(currentRows),
        currentEnabled,
        time(featureDb.displayMembership(vip)),
        time(currentRows.getString("created_at")),
        time(currentRows.getString("block_expiration")),
        currentRows.getInt("block_type"),
        currentRows.getString("block_reason"),
        currentRows.getInt("block_grade"),
        time(currentRows.getString("block_grade_expiration")),
        this.setting("portal.id"),
        this.setting("portal.id").isBlank() ? "" : currentRows.getString("login"),
        readVip(currentRows, vip, vipRuleFor),
        currentAttendance,
        localAttendance,
        lookup,
        time(currentRows.getString("second_password_reset")),
        currentRows.getInt("card_collection_point"),
        currentRows.getInt("card_collection_gold_point"),
        currentRows.getInt("card_collection_myth_point"),
        this.cards(currentAccountId),
        this.redrawCards(currentAccountId),
        currentRows.getInt("channel_type"),
        currentRows.getInt("is_anonymity") != 0);
  }

  private static ZoneId returneeExpiryZone(Database db, ServerConfig config) {
    if (!db.solo().enabled() || config.frameMode() != ServerConfig.FrameMode.FRAMED
        || !Boolean.getBoolean("jfzr.p14.hideExpiredReturneePanel")) {
      return null;
    }
    return ReturneePanel.explicitZone(System.getProperty("jfzr.p14.returneeExpiryZone"));
  }

  private LoginProtocolCodec.Returnee readReturnee(ResultSet currentRows) throws SQLException {
    boolean stored = currentRows.getInt("is_returnee") != 0;
    String expiration = currentRows.getString("return_expiration");
    if (returneeExpiryZone != null) {
      stored = ReturneePanel.visible(stored, expiration, returneeExpiryZone, Instant.now());
    }
    return new LoginProtocolCodec.Returnee(
        stored,
        time(expiration),
        currentRows.getInt("returnee_grade"),
        currentRows.getInt("yesterday_fatigue_used"),
        currentRows.getInt("return_attend_count"),
        currentRows.getInt("returnee_fatigue_seed_grade"),
        currentRows.getInt("leave_days"));
  }

  private static LoginProtocolCodec.Vip readVip(
      ResultSet currentRows, FeatureDb.Vip vip, String[] vipRuleFor) throws SQLException {
    return new LoginProtocolCodec.Vip(
        Math.toIntExact(vip.point()),
        currentRows.getInt("vip_old_point"),
        VipLoginPatch.boostExpire(),
        LocalDateTime.now().format(DateTimeFormatter.ISO_LOCAL_DATE_TIME),
        vipRuleFor[1],
        currentRows.getInt("vip_received") != 0);
  }

  private Packet accountOption(Session session) {
    return this.accountOption(authenticatedAccount(session));
  }

  private Packet accountOption(long account) {
    try (var connection = this.db.open()) {
      StoredAccountOption option;
      try (var txn = new org.jfzr.feature.WriteTxn(connection)) {
        InputCommandMigration.ensureAccount(connection, account);
        SessionValuesDao.ensureSecurityOption(connection, account);
        option = readStoredAccountOption(connection, account);
        txn.commit();
      }
      return new Packet(
          0x0867,
          LoginProtocolCodec.accountOption(
              account,
              option.json(),
              option.reset(),
              0,
              RawLzmaCodec.compressor(new RawLzmaCodec.Properties(3, 0, 2, 16384))));
    } catch (SQLException failure) {
      throw new IllegalStateException("Cannot read account options", failure);
    }
  }

  private record StoredAccountOption(String json, boolean reset) {}

  private static StoredAccountOption readStoredAccountOption(Connection connection, long account)
      throws SQLException {
    try (var statement =
        connection.prepareStatement(
            "SELECT json_value,input_command_reset FROM account_protocol_option WHERE account_id=?")) {
      statement.setLong(1, account);
      try (var row = statement.executeQuery()) {
        if (!row.next()) {
          throw new IllegalStateException("Missing account options");
        }

        return new StoredAccountOption(row.getString(1), row.getBoolean(2));
      }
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
    if (inputBytes != compressed.length
        || outputBytes < 2
        || outputBytes > 8388608
        || (outputBytes & 1) != 0) {
      throw new IllegalArgumentException("Invalid account option sizes");
    }
    byte[] json =
        RawLzmaCodec.decompressSized(
            compressed, new RawLzmaCodec.Properties(3, 0, 2, 16384), outputBytes);
    try (var connection = this.db.open()) {
      String decoded =
          StandardCharsets.UTF_16LE.newDecoder().decode(java.nio.ByteBuffer.wrap(json)).toString();
      org.jfzr.data.dao.AccountOptionDao.update(connection, account, decoded);
    } catch (java.nio.charset.CharacterCodingException failure) {
      throw new IllegalArgumentException("Malformed UTF-16 account options", failure);
    } catch (SQLException failure) {
      throw new IllegalStateException("Cannot persist account options", failure);
    }
  }

  public void clearInputCommandReset(Session session, Packet packet) {
    if (packet.opcode() != 38875 || (packet.bodyLength() != 0 && packet.bodyLength() != 3)) {
      throw new IllegalArgumentException("Invalid input reset acknowledgement");
    }
    long account = authenticatedAccount(session);
    try (var connection = this.db.open()) {
      org.jfzr.data.dao.AccountOptionDao.acknowledgeReset(connection, account);
    } catch (SQLException failure) {
      throw new IllegalStateException("Cannot persist input reset acknowledgement", failure);
    }
  }

  private long authenticatedAccount(Session session) {
    if (session.account() == null || session.account().isBlank()) {
      throw new IllegalArgumentException("Authenticated account required");
    }
    // The gateway's Session.accountId is a protocol hash, not the database key.
    // Resolve the key from the bound login, never from request bytes.
    try (var connection = this.db.open();
        var query =
            connection.prepareStatement("SELECT id FROM account WHERE login=? AND banned=0")) {
      query.setString(1, session.account());
      try (var rows = query.executeQuery()) {
        if (!rows.next()) {
          throw new IllegalArgumentException("Authenticated account no longer exists");
        }

        return rows.getLong(1);
      }
    } catch (SQLException failure) {
      throw new IllegalStateException("Cannot read authenticated account", failure);
    }
  }

  public Packet channelList() {
    ArrayList entries = new ArrayList();
    LinkedHashMap<String, LoginProtocolCodec.ChannelProperty> channelPropertyByKey =
        new LinkedHashMap<>();

    try (Connection currentConnection = this.db.open();
        Statement currentStatement = currentConnection.createStatement();
        ResultSet currentRows =
            currentStatement.executeQuery("SELECT * FROM login_channel ORDER BY number"); ) {
      int asInt = this.onlinePlayers.getAsInt();

      while (currentRows.next()) {
        String propertyId = currentRows.getString("property_id");
        channelPropertyByKey.computeIfAbsent(propertyId, this::channelProperty);
        entries.add(
            new LoginProtocolCodec.Channel(
                currentRows.getInt("number"),
                currentRows.getString("id"),
                currentRows.getString("title"),
                currentRows.getInt("enabled") != 0,
                currentRows.getInt("capacity"),
                asInt,
                currentRows.getInt("min_pvp_point"),
                currentRows.getInt("max_pvp_point"),
                propertyId,
                new LoginProtocolCodec.Int2(
                    currentRows.getInt("crowded_low"), currentRows.getInt("crowded_high"))));
      }

      if (entries.isEmpty()) {
        throw new IllegalStateException("No configured login channels");
      }
    } catch (SQLException sqlFailure) {
      throw new IllegalStateException("Cannot read channels", sqlFailure);
    }

    return new Packet(
        32267, LoginProtocolCodec.channelList(entries, List.copyOf(channelPropertyByKey.values())));
  }

  public Packet allowSwitchChannel(Session clientSession) {
    String currentSetting = this.setting("default.channel.id");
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
                this.setting("gateway.channel.id"))));
  }

  public Packet switchChannelResult(Session clientSession) {
    try {
      Packet currentPacket;
      try (Connection currentConnection = this.db.open();
          PreparedStatement findLoginChannel =
              currentConnection.prepareStatement(
                  "SELECT id,number,title FROM login_channel WHERE id=? AND enabled=1"); ) {
        findLoginChannel.setString(1, this.setting("default.channel.id"));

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
    if (!session.account().isEmpty() || body == null) {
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

      session.account(account);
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

  private LoginProtocolCodec.ChannelProperty channelProperty(String channelPropertyKey) {
    try {
      LoginProtocolCodec.ChannelProperty currentChannelProperty;
      try (Connection currentConnection = this.db.open();
          PreparedStatement findChannelProperty =
              currentConnection.prepareStatement(
                  "SELECT * FROM ChannelProperty WHERE Id=? ORDER BY row_id LIMIT 1"); ) {
        findChannelProperty.setString(1, channelPropertyKey);

        try (ResultSet currentRows = findChannelProperty.executeQuery()) {
          if (!currentRows.next()) {
            throw new IllegalStateException("Missing ChannelProperty " + channelPropertyKey);
          }

          List<LoginProtocolCodec.Int2> entries =
              parseLevelRanges(text(currentRows.getString("LevelRanges")));
          String regionIds = text(currentRows.getString("RegionIds"));
          currentChannelProperty =
              new LoginProtocolCodec.ChannelProperty(
                  channelPropertyKey,
                  entries,
                  regionIds.isBlank() ? List.of() : List.of(regionIds.split("\\|")),
                  Float.parseFloat(text(currentRows.getString("XpFactor"))),
                  text(currentRows.getString("SwitchingVillageId")),
                  number(currentRows.getString("EnterLevel")));
        }
      }

      return currentChannelProperty;
    } catch (SQLException sqlFailure) {
      throw new IllegalStateException("Cannot read channel property", sqlFailure);
    }
  }

  private static List<LoginProtocolCodec.Int2> parseLevelRanges(String levelRanges) {
    List<LoginProtocolCodec.Int2> entries = new ArrayList<>();

    for (String currentText : levelRanges.split("\\|")) {
      if (!currentText.isBlank()) {
        String[] currentParts = currentText.replace("(", "").replace(")", "").split(",");
        if (currentParts.length != 2) {
          throw new IllegalArgumentException("Invalid channel level range " + currentText);
        }

        entries.add(
            new LoginProtocolCodec.Int2(
                Integer.parseInt(currentParts[0].trim()),
                Integer.parseInt(currentParts[1].trim())));
      }
    }

    return entries;
  }

  private Map<Integer, LoginProtocolCodec.Attendance> attendance(
      long attendanceId, String attendanceKey) {
    TreeMap sortedLookup = new TreeMap();

    try {
      try (Connection currentConnection = this.db.open();
          PreparedStatement findAccountLoginAttendance =
              currentConnection.prepareStatement(
                  "SELECT category,attend_time,attend_count,continue_attend_count FROM account_login_attendance WHERE account_id=? AND kind=? ORDER BY category"); ) {
        findAccountLoginAttendance.setLong(1, attendanceId);
        findAccountLoginAttendance.setString(2, attendanceKey);

        try (ResultSet currentRows = findAccountLoginAttendance.executeQuery()) {
          while (currentRows.next()) {
            sortedLookup.put(
                currentRows.getInt(1),
                new LoginProtocolCodec.Attendance(
                    time(currentRows.getString(2)), currentRows.getInt(3), currentRows.getInt(4)));
          }
        }
      }

      return sortedLookup;
    } catch (SQLException sqlFailure) {
      throw new IllegalStateException("Cannot read login attendance", sqlFailure);
    }
  }

  private Map<String, LoginProtocolCodec.Card> cards(long cardsId) {
    TreeMap sortedLookup = new TreeMap();

    try {
      try (Connection currentConnection = this.db.open();
          PreparedStatement findAccountLoginCard =
              currentConnection.prepareStatement(
                  "SELECT card_id,count,level,win_count,draw_count,lose_count FROM account_login_card WHERE account_id=? ORDER BY card_id"); ) {
        findAccountLoginCard.setLong(1, cardsId);

        try (ResultSet currentRows = findAccountLoginCard.executeQuery()) {
          while (currentRows.next()) {
            sortedLookup.put(
                currentRows.getString(1),
                new LoginProtocolCodec.Card(
                    currentRows.getInt(2),
                    currentRows.getInt(3),
                    currentRows.getInt(4),
                    currentRows.getInt(5),
                    currentRows.getInt(6)));
          }
        }
      }

      return sortedLookup;
    } catch (SQLException sqlFailure) {
      throw new IllegalStateException("Cannot read login cards", sqlFailure);
    }
  }

  private List<LoginProtocolCodec.RedrawCard> redrawCards(long redrawCardsId) {
    ArrayList entries = new ArrayList();

    try {
      try (Connection currentConnection = this.db.open();
          PreparedStatement findAccountLoginRedrawCard =
              currentConnection.prepareStatement(
                  "SELECT oid_card,card_hash,expiration_time,redraw_count FROM account_login_redraw_card WHERE account_id=? ORDER BY oid_card"); ) {
        findAccountLoginRedrawCard.setLong(1, redrawCardsId);

        try (ResultSet currentRows = findAccountLoginRedrawCard.executeQuery()) {
          while (currentRows.next()) {
            entries.add(
                new LoginProtocolCodec.RedrawCard(
                    currentRows.getLong(1),
                    currentRows.getInt(2),
                    time(currentRows.getString(3)),
                    currentRows.getInt(4)));
          }
        }
      }

      return entries;
    } catch (SQLException sqlFailure) {
      throw new IllegalStateException("Cannot read redraw cards", sqlFailure);
    }
  }

  private Map<Integer, Integer> fever(long feverId) {
    TreeMap sortedLookup = new TreeMap();

    try {
      try (Connection currentConnection = this.db.open();
          PreparedStatement findAccountItemPackageFever =
              currentConnection.prepareStatement(
                  "SELECT package_id,point FROM account_item_package_fever WHERE account_id=? ORDER BY package_id"); ) {
        findAccountItemPackageFever.setLong(1, feverId);

        try (ResultSet currentRows = findAccountItemPackageFever.executeQuery()) {
          while (currentRows.next()) {
            sortedLookup.put(currentRows.getInt(1), currentRows.getInt(2));
          }
        }
      }

      return sortedLookup;
    } catch (SQLException sqlFailure) {
      throw new IllegalStateException("Cannot read package fever", sqlFailure);
    }
  }

  private List<String> nominees(long nomineesId) {
    ArrayList entries = new ArrayList();

    try {
      try (Connection currentConnection = this.db.open();
          PreparedStatement findAccountEventNominee =
              currentConnection.prepareStatement(
                  "SELECT event_id FROM account_event_nominee WHERE account_id=? ORDER BY event_id"); ) {
        findAccountEventNominee.setLong(1, nomineesId);

        try (ResultSet currentRows = findAccountEventNominee.executeQuery()) {
          while (currentRows.next()) {
            entries.add(currentRows.getString(1));
          }
        }
      }

      return entries;
    } catch (SQLException sqlFailure) {
      throw new IllegalStateException("Cannot read event nominees", sqlFailure);
    }
  }

  private int profileInt(long profileIntId, String profileIntKey) {
    if (!Set.of("premium_slots", "kirenos_spent_fatigue").contains(profileIntKey)) {
      throw new IllegalArgumentException("Unknown login profile field");
    }
    try (Connection currentConnection = this.db.open();
        PreparedStatement findAccountLoginProfile =
            currentConnection.prepareStatement(
                "SELECT " + profileIntKey + " FROM account_login_profile WHERE account_id=?"); ) {
      findAccountLoginProfile.setLong(1, profileIntId);

      try (ResultSet currentRows = findAccountLoginProfile.executeQuery()) {
        if (!currentRows.next()) {
          throw new IllegalStateException("Missing login profile");
        }

        return currentRows.getInt(1);
      }
    } catch (SQLException sqlFailure) {
      throw new IllegalStateException("Cannot read login profile", sqlFailure);
    }
  }

  private String setting(String settingKey) {
    try {
      String currentText;
      try (Connection currentConnection = this.db.open();
          PreparedStatement findLoginProtocolConfig =
              currentConnection.prepareStatement(
                  "SELECT value FROM login_protocol_config WHERE key=?"); ) {
        findLoginProtocolConfig.setString(1, settingKey);

        try (ResultSet currentRows = findLoginProtocolConfig.executeQuery()) {
          if (!currentRows.next()) {
            throw new IllegalStateException("Missing login config " + settingKey);
          }

          currentText = currentRows.getString(1);
        }
      }

      return currentText;
    } catch (SQLException sqlFailure) {
      throw new IllegalStateException("Cannot read login config", sqlFailure);
    }
  }

  private static String text(String textKey) {
    return textKey == null ? "" : textKey;
  }

  private static int number(String numberKey) {
    return numberKey != null && !numberKey.isBlank() ? Integer.parseInt(numberKey) : 0;
  }

  private static long now() {
    return LoginProtocolCodec.appleMicroseconds(LocalDateTime.now());
  }

  private static long time(String timeKey) {
    LocalDateTime localDateTime = FeaturePackets.parseExpire(timeKey);
    return localDateTime == null ? 0L : LoginProtocolCodec.appleMicroseconds(localDateTime);
  }
}
