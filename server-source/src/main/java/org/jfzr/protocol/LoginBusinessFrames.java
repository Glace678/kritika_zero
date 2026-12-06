package org.jfzr.protocol;

import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.LocalDateTime;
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
  private final org.jfzr.session.AccountRegistry tickets = new org.jfzr.session.AccountRegistry();

  public LoginBusinessFrames(GameContext var1) {
    this.ctx = Objects.requireNonNull(var1);
    this.db = var1.database();
    this.config = var1.config();
    this.accounts = var1.accounts();
    this.onlinePlayers = () -> var1.sessions().byStage(Stage.GAME).size();
  }

  public LoginBusinessFrames(Database var1, ServerConfig var2, AccountDao var3, IntSupplier var4) {
    this.ctx = null;
    this.db = Objects.requireNonNull(var1);
    this.config = Objects.requireNonNull(var2);
    this.accounts = Objects.requireNonNull(var3);
    this.onlinePlayers = Objects.requireNonNull(var4);
  }

  public Packet byIndex(Session var1, int var2) {
    return switch (var2) {
      case 1 -> new Packet(59259, LoginProtocolCodec.itemPackageFeverPoints(this.fever(this.accountId(var1))));
      case 2 -> new Packet(15433, LoginProtocolCodec.kirenosSpentFatigue(this.profileInt(this.accountId(var1), "kirenos_spent_fatigue")));
      case 3 -> new Packet(20065, LoginProtocolCodec.premiumPlayerSlot(this.profileInt(this.accountId(var1), "premium_slots")));
      case 4, 6, 8, 10, 11 -> this.configuration(var2);
      case 5 -> new Packet(65402, LoginProtocolCodec.configurationEnd(now()));
      case 7 -> new Packet(23493, LoginProtocolCodec.configurationEnd(now()));
      case 9 -> new Packet(63164, LoginProtocolCodec.configurationEnd(now()));
      case 12 -> new Packet(29539, LoginProtocolCodec.npcRenderInfoEnd());
      case 13 -> new Packet(22454, LoginProtocolCodec.logOn(this.logOn(var1)));
      case 14 -> new Packet(35471, LoginProtocolCodec.eventNomineeList(this.nominees(this.accountId(var1))));
      case 15 -> this.accountOption(var1);
      case 16 -> this.channelList();
      case 17 -> this.allowSwitchChannel(var1);
      default -> throw new IllegalArgumentException("Unknown login definition index " + var2);
    };
  }

  public Packet byOpcode(Session var1, int var2) {
    return switch (var2) {
      case 2151 -> this.byIndex(var1, 15);
      case 22454 -> this.byIndex(var1, 13);
      case 28780 -> this.byIndex(var1, 17);
      case 32267 -> this.byIndex(var1, 16);
      default -> throw new IllegalArgumentException("Unsupported login business opcode");
    };
  }

  private Packet configuration(int var1) {
    List var2 = new LoginConfigurationDao(this.db).businessRows(var1);

    byte[] var3 = switch (var1) {
      case 4 -> EventConfigurationCodec.eventInfos(var2);
      default -> throw new IllegalArgumentException("Unknown configuration message index");
      case 6 -> EventConfigurationCodec.periodEventInfos(var2);
      case 8 -> EventConfigurationCodec.eventNoticeInfos(var2);
      case 10 -> EventConfigurationCodec.popStageInfos(var2);
      case 11 -> EventConfigurationCodec.npcRenderInfos(var2);
    };

    String var4 = switch (var1) {
      case 4 -> "CompressedSetEventInfos";
      default -> throw new IllegalArgumentException();
      case 6 -> "CompressedPeriodEventInfos";
      case 8 -> "CompressedEventNoticeInfos";
      case 10 -> "CompressedSetPopStageInfos";
      case 11 -> "CompressedNpcRenderInfos";
    };
    byte[] var5 = EventConfigurationCodec.compressedConfiguration(var4, var3, RawLzmaCodec.compressor(new RawLzmaCodec.Properties(3, 0, 2, 16384)));
    if (var1 == 6) {
      var5 = new PacketWriter().bytes(var5).u32((long)Integer.parseInt(this.setting("period.event.elapsed.day"))).toByteArray();
    }
    char var6 = switch (var1) {
      case 4 -> '\u6c70';
      default -> throw new IllegalArgumentException();
      case 6 -> '\u8f12';
      case 8 -> '\ud085';
      case 10 -> '\u7eae';
      case 11 -> '\uaf4d';
    };
    return new Packet(var6, var5);
  }

  private long accountId(Session var1) {
    if (var1.account() != null && !var1.account().isBlank()) {
      long var2 = this.accounts.findOrCreate(var1.account(), "").id();

      try {
        try (
          Connection var4 = this.db.open();
          PreparedStatement var5 = var4.prepareStatement("INSERT OR IGNORE INTO account_login_profile(account_id) VALUES(?)");
        ) {
          var5.setLong(1, var2);
          var5.executeUpdate();
        }

        return var2;
      } catch (SQLException var12) {
        throw new IllegalStateException("Cannot initialize login business profile", var12);
      }
    } else {
      throw new IllegalArgumentException("Login account missing");
    }
  }

  private LoginProtocolCodec.LogOn logOn(Session var1) {
    long var2 = this.accountId(var1);
    FeatureDb var4 = new FeatureDb(this.db);
    DailyGrants.accountLevel(new FeatureService(var4), var4, var2);
    FeatureDb.Vip var5 = var4.vip(var2);
    LocalDateTime var6 = FeaturePackets.parseExpire(var4.displayMembership(var5));
    boolean var7 = var6 != null && var6.isAfter(LocalDateTime.now());
    String[] var8 = var4.vipRuleFor(var5.point());

    try {
      LoginProtocolCodec.LogOn var15;
      try (
        Connection var9 = this.db.open();
        PreparedStatement var10 = var9.prepareStatement(
          "SELECT p.*,a.login,a.publisher,a.banned,a.created_at,a.last_login_at,EXISTS(SELECT 1 FROM game_character ch WHERE ch.account_id=a.id) AS has_player FROM account a JOIN account_login_profile p ON p.account_id=a.id WHERE a.id=?"
        );
      ) {
        var10.setLong(1, var2);

        try (ResultSet var11 = var10.executeQuery()) {
          if (!var11.next()) {
            throw new IllegalStateException("Missing login business profile");
          }

          Map var12 = this.attendance(var2, "SCHOOL_V2");
          LoginProtocolCodec.Attendance var13 = this.attendance(var2, "ATTEND").getOrDefault(0, new LoginProtocolCodec.Attendance(0L, 0, 0));
          LoginProtocolCodec.Attendance var14 = this.attendance(var2, "SCHOOL").getOrDefault(0, new LoginProtocolCodec.Attendance(0L, 0, 0));
          var15 = new LoginProtocolCodec.LogOn(
            0,
            var11.getString("login"),
            var11.getInt("age"),
            0,
            0,
            var11.getInt("is_gm") != 0,
            var11.getInt("is_bm") != 0,
            var11.getInt("is_specific") != 0,
            var11.getInt("has_player") == 0,
            this.config.worldName(),
            this.setting("world.id"),
            this.setting("payments.url"),
            var2,
            new LoginProtocolCodec.Returnee(
              var11.getInt("is_returnee") != 0,
              time(var11.getString("return_expiration")),
              var11.getInt("returnee_grade"),
              var11.getInt("yesterday_fatigue_used"),
              var11.getInt("return_attend_count"),
              var11.getInt("returnee_fatigue_seed_grade"),
              var11.getInt("leave_days")
            ),
            var7,
            time(var4.displayMembership(var5)),
            time(var11.getString("created_at")),
            time(var11.getString("block_expiration")),
            var11.getInt("block_type"),
            var11.getString("block_reason"),
            var11.getInt("block_grade"),
            time(var11.getString("block_grade_expiration")),
            this.setting("portal.id"),
            this.setting("portal.id").isBlank() ? "" : var11.getString("login"),
            new LoginProtocolCodec.Vip(
              Math.toIntExact(var5.point()),
              var11.getInt("vip_old_point"),
              VipLoginPatch.boostExpire(),
              LocalDateTime.now().format(DateTimeFormatter.ISO_LOCAL_DATE_TIME),
              var8[1],
              var11.getInt("vip_received") != 0
            ),
            var13,
            var14,
            var12,
            time(var11.getString("second_password_reset")),
            var11.getInt("card_collection_point"),
            var11.getInt("card_collection_gold_point"),
            var11.getInt("card_collection_myth_point"),
            this.cards(var2),
            this.redrawCards(var2),
            var11.getInt("channel_type"),
            var11.getInt("is_anonymity") != 0
          );
        }
      }

      return var15;
    } catch (SQLException var22) {
      throw new IllegalStateException("Cannot read login account state", var22);
    }
  }

  private Packet accountOption(Session var1) {
    long var2 = this.accountId(var1);

    try {
      Packet var7;
      try (Connection var4 = this.db.open()) {
        InputCommandMigration.ensureAccount(var4, var2);
        SessionValuesDao.ensureSecurityOption(var4, var2);

        try (PreparedStatement var5 = var4.prepareStatement("SELECT json_value,input_command_reset FROM account_protocol_option WHERE account_id=?")) {
          var5.setLong(1, var2);

          try (ResultSet var6 = var5.executeQuery()) {
            if (!var6.next()) {
              throw new IllegalStateException("Missing account options");
            }

            var7 = new Packet(
              2151,
              LoginProtocolCodec.accountOption(
                var2, var6.getString(1), var6.getInt(2) != 0, 0, RawLzmaCodec.compressor(new RawLzmaCodec.Properties(3, 0, 2, 16384))
              )
            );
          }
        }
      }

      return var7;
    } catch (SQLException var15) {
      throw new IllegalStateException("Cannot read account options", var15);
    }
  }

  public void updateAccountOption(Session var1, Packet var2) {
    if (var2.opcode() != 63849) {
      throw new IllegalArgumentException("Wrong account option update opcode");
    } else {
      long var3 = this.accountId(var1);
      PacketReader var5 = new PacketReader(var2.body());
      long var6 = var5.u64();
      if (var6 != var3) {
        throw new IllegalArgumentException("Account option owner differs from session");
      } else {
        int var8 = var5.u16();
        if (var8 >= 1 && var8 <= var5.remaining()) {
          byte[] var9 = var5.bytes(var8);
          if (var9[var9.length - 1] != 0) {
            throw new IllegalArgumentException("Missing account option terminator");
          } else if (var5.remaining() != 0 && var5.remaining() != 3) {
            throw new IllegalArgumentException("Unexpected account option suffix");
          } else {
            String var10 = new String(var9, 0, var9.length - 1, StandardCharsets.US_ASCII);
            String[] var11 = var10.split("\\|", -1);
            if (var11.length != 3) {
              throw new IllegalArgumentException("Invalid account option compression envelope");
            } else {
              byte[] var12 = Base64.getDecoder().decode(var11[0]);
              int var13 = Integer.parseInt(var11[1]);
              int var14 = Integer.parseInt(var11[2]);
              if (var13 == var12.length && var14 >= 0 && var14 <= 8388608 && (var14 & 1) == 0) {
                byte[] var15 = RawLzmaCodec.decompressSized(var12, new RawLzmaCodec.Properties(3, 0, 2, 16384), var14);
                String var16 = new String(var15, StandardCharsets.UTF_16LE);

                try {
                  try (Connection var17 = this.db.open()) {
                    validateOptions(var17, var16);

                    try (PreparedStatement var18 = var17.prepareStatement(
                        "INSERT INTO account_protocol_option(account_id,json_value,input_command_reset,source,updated_at) VALUES(?,?,0,'client UpdateAccountOption',CURRENT_TIMESTAMP) ON CONFLICT(account_id) DO UPDATE SET json_value=excluded.json_value,source=excluded.source,updated_at=CURRENT_TIMESTAMP"
                      )) {
                      var18.setLong(1, var3);
                      var18.setString(2, var16);
                      var18.executeUpdate();
                    }
                  }
                } catch (SQLException var25) {
                  throw new IllegalStateException("Cannot persist account options", var25);
                }
              } else {
                throw new IllegalArgumentException("Invalid account option sizes");
              }
            }
          }
        } else {
          throw new IllegalArgumentException("Invalid account option string length");
        }
      }
    }
  }

  public void clearInputCommandReset(Session var1, Packet var2) {
    if (var2.opcode() == 38875 && (var2.body().length == 0 || var2.body().length == 3)) {
      long var3 = this.accountId(var1);

      try {
        try (
          Connection var5 = this.db.open();
          PreparedStatement var6 = var5.prepareStatement(
            "UPDATE account_protocol_option SET input_command_reset=0,updated_at=CURRENT_TIMESTAMP WHERE account_id=?"
          );
        ) {
          var6.setLong(1, var3);
          var6.executeUpdate();
        }
      } catch (SQLException var13) {
        throw new IllegalStateException("Cannot persist input reset acknowledgement", var13);
      }
    } else {
      throw new IllegalArgumentException("Invalid input reset acknowledgement");
    }
  }

  private static void validateOptions(Connection var0, String var1) throws SQLException {
    try (PreparedStatement var2 = var0.prepareStatement(
        "SELECT json_valid(?),CASE WHEN json_valid(?) THEN json_type(?,'$.IC.Commands')='array' AND json_type(?,'$.OP')='array' AND json_extract(?,'$.Ver')=1 ELSE 0 END"
      )) {
      for (int var3 = 1; var3 <= 5; var3++) {
        var2.setString(var3, var1);
      }

      try (ResultSet var10 = var2.executeQuery()) {
        if (!var10.next() || var10.getInt(1) != 1 || var10.getInt(2) != 1) {
          throw new IllegalArgumentException("Account options differ from native JSON schema");
        }
      }
    }
  }

  public Packet channelList() {
    ArrayList var1 = new ArrayList();
    LinkedHashMap<String, LoginProtocolCodec.ChannelProperty> var2 = new LinkedHashMap<>();

    try (
      Connection var3 = this.db.open();
      Statement var4 = var3.createStatement();
      ResultSet var5 = var4.executeQuery("SELECT * FROM login_channel ORDER BY number");
    ) {
      int var6 = this.onlinePlayers.getAsInt();

      while (var5.next()) {
        String var7 = var5.getString("property_id");
        var2.computeIfAbsent(var7, this::channelProperty);
        var1.add(
          new LoginProtocolCodec.Channel(
            var5.getInt("number"),
            var5.getString("id"),
            var5.getString("title"),
            var5.getInt("enabled") != 0,
            var5.getInt("capacity"),
            var6,
            var5.getInt("min_pvp_point"),
            var5.getInt("max_pvp_point"),
            var7,
            new LoginProtocolCodec.Int2(var5.getInt("crowded_low"), var5.getInt("crowded_high"))
          )
        );
      }

      if (var1.isEmpty()) {
        throw new IllegalStateException("No configured login channels");
      }
    } catch (SQLException var14) {
      throw new IllegalStateException("Cannot read channels", var14);
    }

    return new Packet(32267, LoginProtocolCodec.channelList(var1, List.copyOf(var2.values())));
  }

  public Packet allowSwitchChannel(Session var1) {
    String var2 = this.setting("default.channel.id");
    String var3 = this.tickets.issue(var2, var1.account());
    return new Packet(
      28780,
      LoginProtocolCodec.allowSwitchChannel(
        new LoginProtocolCodec.SwitchChannel(
          0,
          var2,
          var1.account(),
          var3,
          List.of(new LoginProtocolCodec.Address(this.config.advertiseHost(), this.config.gamePort())),
          this.setting("gateway.channel.id")
        )
      )
    );
  }

  public Packet switchChannelResult(Session var1) {
    try {
      Packet var6;
      try (
        Connection var2 = this.db.open();
        PreparedStatement var3 = var2.prepareStatement("SELECT id,number,title FROM login_channel WHERE id=? AND enabled=1");
      ) {
        var3.setString(1, this.setting("default.channel.id"));

        try (ResultSet var4 = var3.executeQuery()) {
          if (!var4.next()) {
            throw new IllegalStateException("Default game channel is unavailable");
          }

          CharacterDao.Character var5 = this.ctx != null && var1.characterId() > 0 ? this.ctx.characters().findById((long)var1.characterId()) : null;
          var6 = NativeScalarCodec.encode(
            49034,
            Map.of(
              "Result",
              0L,
              "SelectedPlayerId",
              var5 == null ? "" : var5.name(),
              "ChannelId",
              var4.getString(1),
              "ChannelNumber",
              var4.getLong(2),
              "IsPcCafe",
              false,
              "PcCafeCrm",
              "",
              "ChannelTitle",
              var4.getString(3),
              "PasswordRandomNumber",
              0L
            )
          );
        }
      }

      return var6;
    } catch (SQLException var13) {
      throw new IllegalStateException("Cannot read switch-channel confirmation", var13);
    }
  }

  /** Native SwitchChannel echoes the channel, account and issued transfer key. */
  public boolean claimSwitch(Session session, byte[] body) {
    if (!session.account().isEmpty() || body == null) return false;
    try {
      PacketReader input = new PacketReader(body);
      String channel = transferString(input, 128), account = transferString(input, 256), key = transferString(input, 64);
      int remaining = input.remaining();
      if (remaining != 0 && remaining != 3) return false;
      if (!tickets.claim(channel, account, key)) return false;
      session.account(account);
      return true;
    } catch (IllegalArgumentException ex) { return false; }
  }
  private static String transferString(PacketReader in, int limit) {
    if (in.remaining() < 2) throw new IllegalArgumentException("Missing transfer string");
    int n = in.u16();
    if (n < 1 || n > limit || n * 2 > in.remaining()) throw new IllegalArgumentException("Invalid transfer string");
    byte[] bytes = in.bytes(n * 2);
    if (bytes[bytes.length-1] != 0 || bytes[bytes.length-2] != 0) throw new IllegalArgumentException("Unterminated transfer string");
    String text = new String(bytes, 0, bytes.length-2, java.nio.charset.StandardCharsets.UTF_16LE);
    if (text.indexOf(0) != -1) throw new IllegalArgumentException("Embedded null in transfer string");
    return text;
  }

  private LoginProtocolCodec.ChannelProperty channelProperty(String var1) {
    try {
      LoginProtocolCodec.ChannelProperty var20;
      try (
        Connection var2 = this.db.open();
        PreparedStatement var3 = var2.prepareStatement("SELECT * FROM ChannelProperty WHERE Id=? ORDER BY row_id LIMIT 1");
      ) {
        var3.setString(1, var1);

        try (ResultSet var4 = var3.executeQuery()) {
          if (!var4.next()) {
            throw new IllegalStateException("Missing ChannelProperty " + var1);
          }

          ArrayList var5 = new ArrayList();
          String var6 = text(var4.getString("LevelRanges"));

          for (String var10 : var6.split("\\|")) {
            if (!var10.isBlank()) {
              String[] var11 = var10.replace("(", "").replace(")", "").split(",");
              if (var11.length != 2) {
                throw new IllegalArgumentException("Invalid channel level range " + var10);
              }

              var5.add(new LoginProtocolCodec.Int2(Integer.parseInt(var11[0].trim()), Integer.parseInt(var11[1].trim())));
            }
          }

          String var19 = text(var4.getString("RegionIds"));
          var20 = new LoginProtocolCodec.ChannelProperty(
            var1,
            var5,
            var19.isBlank() ? List.of() : List.of(var19.split("\\|")),
            Float.parseFloat(text(var4.getString("XpFactor"))),
            text(var4.getString("SwitchingVillageId")),
            number(var4.getString("EnterLevel"))
          );
        }
      }

      return var20;
    } catch (SQLException var18) {
      throw new IllegalStateException("Cannot read channel property", var18);
    }
  }

  private Map<Integer, LoginProtocolCodec.Attendance> attendance(long var1, String var3) {
    TreeMap var4 = new TreeMap();

    try {
      try (
        Connection var5 = this.db.open();
        PreparedStatement var6 = var5.prepareStatement(
          "SELECT category,attend_time,attend_count,continue_attend_count FROM account_login_attendance WHERE account_id=? AND kind=? ORDER BY category"
        );
      ) {
        var6.setLong(1, var1);
        var6.setString(2, var3);

        try (ResultSet var7 = var6.executeQuery()) {
          while (var7.next()) {
            var4.put(var7.getInt(1), new LoginProtocolCodec.Attendance(time(var7.getString(2)), var7.getInt(3), var7.getInt(4)));
          }
        }
      }

      return var4;
    } catch (SQLException var16) {
      throw new IllegalStateException("Cannot read login attendance", var16);
    }
  }

  private Map<String, LoginProtocolCodec.Card> cards(long var1) {
    TreeMap var3 = new TreeMap();

    try {
      try (
        Connection var4 = this.db.open();
        PreparedStatement var5 = var4.prepareStatement(
          "SELECT card_id,count,level,win_count,draw_count,lose_count FROM account_login_card WHERE account_id=? ORDER BY card_id"
        );
      ) {
        var5.setLong(1, var1);

        try (ResultSet var6 = var5.executeQuery()) {
          while (var6.next()) {
            var3.put(var6.getString(1), new LoginProtocolCodec.Card(var6.getInt(2), var6.getInt(3), var6.getInt(4), var6.getInt(5), var6.getInt(6)));
          }
        }
      }

      return var3;
    } catch (SQLException var15) {
      throw new IllegalStateException("Cannot read login cards", var15);
    }
  }

  private List<LoginProtocolCodec.RedrawCard> redrawCards(long var1) {
    ArrayList var3 = new ArrayList();

    try {
      try (
        Connection var4 = this.db.open();
        PreparedStatement var5 = var4.prepareStatement(
          "SELECT oid_card,card_hash,expiration_time,redraw_count FROM account_login_redraw_card WHERE account_id=? ORDER BY oid_card"
        );
      ) {
        var5.setLong(1, var1);

        try (ResultSet var6 = var5.executeQuery()) {
          while (var6.next()) {
            var3.add(new LoginProtocolCodec.RedrawCard(var6.getLong(1), var6.getInt(2), time(var6.getString(3)), var6.getInt(4)));
          }
        }
      }

      return var3;
    } catch (SQLException var15) {
      throw new IllegalStateException("Cannot read redraw cards", var15);
    }
  }

  private Map<Integer, Integer> fever(long var1) {
    TreeMap var3 = new TreeMap();

    try {
      try (
        Connection var4 = this.db.open();
        PreparedStatement var5 = var4.prepareStatement("SELECT package_id,point FROM account_item_package_fever WHERE account_id=? ORDER BY package_id");
      ) {
        var5.setLong(1, var1);

        try (ResultSet var6 = var5.executeQuery()) {
          while (var6.next()) {
            var3.put(var6.getInt(1), var6.getInt(2));
          }
        }
      }

      return var3;
    } catch (SQLException var15) {
      throw new IllegalStateException("Cannot read package fever", var15);
    }
  }

  private List<String> nominees(long var1) {
    ArrayList var3 = new ArrayList();

    try {
      try (
        Connection var4 = this.db.open();
        PreparedStatement var5 = var4.prepareStatement("SELECT event_id FROM account_event_nominee WHERE account_id=? ORDER BY event_id");
      ) {
        var5.setLong(1, var1);

        try (ResultSet var6 = var5.executeQuery()) {
          while (var6.next()) {
            var3.add(var6.getString(1));
          }
        }
      }

      return var3;
    } catch (SQLException var15) {
      throw new IllegalStateException("Cannot read event nominees", var15);
    }
  }

  private int profileInt(long var1, String var3) {
    if (!Set.of("premium_slots", "kirenos_spent_fatigue").contains(var3)) {
      throw new IllegalArgumentException("Unknown login profile field");
    } else {
      try {
        int var7;
        try (
          Connection var4 = this.db.open();
          PreparedStatement var5 = var4.prepareStatement("SELECT " + var3 + " FROM account_login_profile WHERE account_id=?");
        ) {
          var5.setLong(1, var1);

          try (ResultSet var6 = var5.executeQuery()) {
            if (!var6.next()) {
              throw new IllegalStateException("Missing login profile");
            }

            var7 = var6.getInt(1);
          }
        }

        return var7;
      } catch (SQLException var15) {
        throw new IllegalStateException("Cannot read login profile", var15);
      }
    }
  }

  private String setting(String var1) {
    try {
      String var5;
      try (
        Connection var2 = this.db.open();
        PreparedStatement var3 = var2.prepareStatement("SELECT value FROM login_protocol_config WHERE key=?");
      ) {
        var3.setString(1, var1);

        try (ResultSet var4 = var3.executeQuery()) {
          if (!var4.next()) {
            throw new IllegalStateException("Missing login config " + var1);
          }

          var5 = var4.getString(1);
        }
      }

      return var5;
    } catch (SQLException var13) {
      throw new IllegalStateException("Cannot read login config", var13);
    }
  }

  private static String text(String var0) {
    return var0 == null ? "" : var0;
  }

  private static int number(String var0) {
    return var0 != null && !var0.isBlank() ? Integer.parseInt(var0) : 0;
  }

  private static long now() {
    return LoginProtocolCodec.appleMicroseconds(LocalDateTime.now());
  }

  private static long time(String var0) {
    LocalDateTime var1 = FeaturePackets.parseExpire(var0);
    return var1 == null ? 0L : LoginProtocolCodec.appleMicroseconds(var1);
  }
}
