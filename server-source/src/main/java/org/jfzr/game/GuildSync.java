// 【模块职责】构造公会成员快照与公会同步帧。
// 【上游入口与下游输出】读取公会和活跃会话的快照；将成员资料交给公会编码器。
// 【线程模型与不变量】不同连接在同一时刻可能仍处选角阶段，尚无地图时发送空串，绝不改写会话。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改线字段后复跑 ZenithGuildStageRegression 和并行选角进图回归。
package org.jfzr.game;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.WeakHashMap;
import java.util.concurrent.ConcurrentHashMap;
import org.jfzr.data.Database;
import org.jfzr.data.dao.CharacterDao;
import org.jfzr.data.dao.GuildDao;
import org.jfzr.protocol.GuildCodec;
import org.jfzr.protocol.LoginProtocolCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.protocol.ProgressionSync;
import org.jfzr.protocol.QuestCodec;
import org.jfzr.protocol.RoleBusinessFrames;
import org.jfzr.pvp.GuildRankStore;
import org.jfzr.session.Session;

public final class GuildSync {
  private record GoldSyncKey(String dbKey, long guildId) {}

  private record PendingGoldSync(long characterId, long oldGold, long newGold) {}

  private static final Map<Database, GameContext> CONTEXTS =
      Collections.synchronizedMap(new WeakHashMap<>());
  private static final ConcurrentHashMap<GoldSyncKey, PendingGoldSync> PENDING_GOLD_SYNCS =
      new ConcurrentHashMap<>();

  private GuildSync() {}

  public static void registerContext(GameContext gameContext) {
    if (gameContext != null && gameContext.database() != null) {
      CONTEXTS.put(gameContext.database(), gameContext);
    }
  }

  public static void unregisterContext(GameContext gameContext) {
    if (gameContext != null && gameContext.database() != null) {
      CONTEXTS.remove(gameContext.database(), gameContext);
    }
  }

  public static Map<String, Object> dynamic(GameContext gameContext, long dynamicId) {
    org.jfzr.protocol.GameBatch.registerWardrobe(gameContext, dynamicId);
    return new GuildDao(gameContext.database()).dynamic(dynamicId);
  }

  public static Map<String, Object> publicData(GameContext gameContext, GuildDao.Guild inputGuild) {
    if (inputGuild == null) {
      return m(
          "OidGuild",
          0L,
          "GuildId",
          "",
          "Promotion",
          "",
          "GuildMasterId",
          "",
          "NumberOfGuildMember",
          0L,
          "MaxNumberOfGuildMember",
          0L,
          "Level",
          0L);
    } else {
      GuildDao guildDao = new GuildDao(gameContext.database());
      CharacterDao.Character character =
          inputGuild.master() > 0L ? gameContext.characters().findById(inputGuild.master()) : null;
      String masterName;
      if (character != null) {
        masterName = character.name();
      } else if (inputGuild.novice()) {
        masterName = guildDao.rule("novice_master");
      } else {
        masterName = "";
      }
      return m(
          "OidGuild",
          inputGuild.oid(),
          "GuildId",
          inputGuild.id(),
          "Promotion",
          inputGuild.promotion(),
          "GuildMasterId",
          masterName,
          "NumberOfGuildMember",
          (long) guildDao.memberCount(inputGuild.oid()),
          "MaxNumberOfGuildMember",
          (long) inputGuild.capacity(),
          "Level",
          (long) inputGuild.level());
    }
  }

  public static Map<String, Object> guild(GameContext ctx, GuildDao.Guild inputGuild) {
    var rows =
        inputGuild == null
            ? List.<Map<String, Object>>of()
            : new GuildDao(ctx.database())
                .members(inputGuild.oid()).stream()
                    .map(inputMember -> m("Value", member(ctx, inputMember)))
                    .toList();
    return guild(ctx, inputGuild, rows);
  }

  private static Map<String, Object> guild(
      GameContext gameContext, GuildDao.Guild inputGuild, List<Map<String, Object>> rows) {
    var snapshot =
        org.jfzr.feature.SoloGuildProgress.skillSnapshot(
            gameContext.database(),
            inputGuild == null ? 0L : inputGuild.oid(),
            System.currentTimeMillis());
    GuildSiegeView siege =
        loadGuildSiege(gameContext.database(), inputGuild == null ? 0L : inputGuild.oid());
    return m(
        "PublicData",
        publicData(gameContext, inputGuild),
        "TitleOfNotice",
        inputGuild == null ? "" : inputGuild.noticeTitle(),
        "ContentOfNotice",
        inputGuild == null ? "" : inputGuild.noticeContent(),
        "ModifiedDateTimeOfNotice",
        inputGuild == null ? 0L : time(inputGuild.noticeTime()),
        "NoticeWriterId",
        inputGuild == null ? "" : inputGuild.noticeWriter(),
        "MemberList",
        rows,
        "StageClearRecords",
        GuildRankStore.readStageClearRecords(
            gameContext.database(), inputGuild == null ? 0L : inputGuild.oid()),
        "Skills",
        snapshot.skills(),
        "UsedSp",
        snapshot.usedSp(),
        "Xp",
        snapshot.xp(),
        "Dia",
        inputGuild == null
            ? 0L
            : clampU31(
                org.jfzr.pvp.GuildExpeditionService.readGuildTreasuryDia(
                    gameContext.database(), inputGuild.oid())),
        "SkillExpirationTime",
        org.jfzr.feature.SoloGuildProgress.toAppleMicros(snapshot.skillExpirationTimeMs()),
        "IsNoviceGuild",
        inputGuild != null && inputGuild.novice() ? 1L : 0L,
        "GuildCompetition",
        clampedCompetitionPoints(
            gameContext.database(), inputGuild == null ? 0L : inputGuild.oid()),
        "Siege",
        siege.stats(),
        "GuildManagementAuthorityList",
        inputGuild == null || inputGuild.novice()
            ? List.of()
            : org.jfzr.pvp.GuildExpeditionService.readGuildManagementAuthorityWire(
                gameContext.database(), inputGuild.oid()),
        "Buffs",
        snapshot.buffs(),
        "HasSiegeZones",
        siege.hasSiegeZones());
  }

  static String memberStage(Session clientSession) {
    if (clientSession == null) {
      return "";
    }
    // Another event loop can be between selecting a character and entering a scene.
    return java.util.Objects.toString(clientSession.currentStage(), "");
  }

  public static Map<String, Object> member(GameContext context, GuildDao.Member member) {
    Map<String, Object> fields = new LinkedHashMap<>(GuildMemberProjection.fields(context, member));
    if (context != null && member != null) {
      long receivedDia = clampU31(org.jfzr.pvp.GuildExpeditionService.readMemberReceivedDia(
          context.database(), member.guild(), member.character()));
      fields.put("ReceivedDia", receivedDia);
      overlayMemberSiege(context.database(), member.guild(), member.character(), fields);
      fields.put(
          "WeeklyContributionWarPoint",
          clampU31(
              GuildRankStore.readMemberWeeklyWarPoint(
                  context.database(), member.guild(), member.character())));
      long bossPoint = clampU31(
          new GuildDao(context.database()).bossPoint(member.guild(), member.character()));
      fields.put("BossPoint", bossPoint);
    }
    return fields;
  }

  public static void refreshAfterBossPointChange(GameContext gameContext, long guildId) {
    if (gameContext != null && guildId > 0L) {
      registerContext(gameContext);
      refreshGuild(gameContext, guildId);
    }
  }

  public static void refreshAfterBossPointChange(Database database, long guildId) {
    GameContext ctx = database == null ? null : CONTEXTS.get(database);
    if (ctx != null && guildId > 0L) {
      refreshAfterBossPointChange(ctx, guildId);
    }
  }

  public static Packet info(GameContext gameContext, Session clientSession) {
    registerContext(gameContext);
    GuildDao guildDao = new GuildDao(gameContext.database());
    guildDao.reconcile((long) clientSession.characterId());
    GuildDao.Guild currentGuild = guildDao.current((long) clientSession.characterId());
    return packet(
        21060,
        m("Result", currentGuild == null ? 1L : 0L, "MyGuild", guild(gameContext, currentGuild)));
  }

  public static void publish(GameContext gameContext, Session clientSession) {
    registerContext(gameContext);
    if (clientSession.characterId() > 0) {
      GuildDao guildDao = new GuildDao(gameContext.database());
      GuildDao.Transition transition = guildDao.reconcile((long) clientSession.characterId());
      if (transition.changed() && transition.before() != null && transition.before().novice()) {
        CharacterDao.Character character =
            gameContext.characters().findById((long) clientSession.characterId());
        gameContext.sendRaw(
            clientSession,
            packet(
                10664,
                m(
                    "GuildId",
                    transition.before().id(),
                    "Result",
                    0L,
                    "BlockExpiration",
                    0L,
                    "IsNoviceGuild",
                    1L)));
        removed(
            gameContext,
            transition.before(),
            character.name(),
            (long) clientSession.characterId(),
            false);
      }

      org.jfzr.feature.SoloGuildProgress.attend(
          gameContext.database(), clientSession.characterId());
      snapshot(gameContext, clientSession, true);
    }
  }

  public static void snapshot(GameContext gameContext, Session clientSession, boolean enabled) {
    registerContext(gameContext);
    if (clientSession.characterId() > 0) {
      GuildDao guildDao = new GuildDao(gameContext.database());
      GuildDao.Guild currentGuild = guildDao.current((long) clientSession.characterId());
      var roster =
          currentGuild == null
              ? List.<Map<String, Object>>of()
              : guildDao.members(currentGuild.oid()).stream()
                  .map(inputMember -> m("Value", member(gameContext, inputMember)))
                  .toList();
      gameContext.sendRaw(
          clientSession,
          packet(
              21060,
              m(
                  "Result",
                  currentGuild == null ? 1L : 0L,
                  "MyGuild",
                  guild(gameContext, currentGuild, roster))));
      gameContext.sendRaw(clientSession, packet(34327, m("Step", 0L, "MemberList", List.of())));
      if (currentGuild != null) {
        gameContext.sendRaw(clientSession, packet(34327, m("Step", 1L, "MemberList", roster)));
      }

      gameContext.sendRaw(clientSession, packet(34327, m("Step", 2L, "MemberList", List.of())));
      CharacterDao.Character character =
          gameContext.characters().findById((long) clientSession.characterId());
      if (enabled && character != null && !clientSession.account().isBlank()) {
        gameContext.sendRaw(
            clientSession,
            new RoleBusinessFrames(gameContext)
                .byOpcode(
                    new RoleBusinessFrames(gameContext)
                        .snapshot(clientSession.account(), character, clientSession.villageEntry()),
                    15724));
      }

      floating(gameContext, clientSession, List.of(character == null ? "" : character.name()));
    }
  }

  public static void afterPacket(GameContext context, Session session, Packet packet) {
    registerContext(context);
    if (session.characterId() <= 0) {
      return;
    }
    switch (packet.opcode()) {
      case 0xA425 -> {
        // Selection alone does not create a scene actor; attendance starts after role entry.
        org.jfzr.feature.SoloGuildProgress.attend(context.database(), session.characterId());
      }
      case 7641 -> publish(context, session);
      case 9317 -> {
        var reader = new PacketReader(packet.body());
        QuestCodec.readString(reader);
        if (reader.u32() == 0L) {
          publish(context, session);
        }
      }
      case 0x976E -> {
        GuildDao.Guild guild = new GuildDao(context.database()).current(session.characterId());
        if (guild != null
            && !guild.novice()
            && org.jfzr.pvp.GuildExpeditionService.consumePendingAuthorityRefresh(guild.oid())) {
          refreshGuild(context, guild.oid());
        }
      }
    }
  }

  public static void syncExpeditionState(GameContext gameContext, long guildOid) {
    if (gameContext == null || guildOid <= 0L) {
      return;
    }
    refreshGuild(gameContext, guildOid);
  }

  public static void recordPendingGoldSync(
      Connection conn, long guildId, long characterId, long oldGold, long newGold) {
    if (conn == null || guildId <= 0L || characterId <= 0L) {
      return;
    }
    try {
      String url = conn.getMetaData().getURL();
      if (url != null && !url.isBlank()) {
        PENDING_GOLD_SYNCS.put(
            new GoldSyncKey(url, guildId), new PendingGoldSync(characterId, oldGold, newGold));
      }
    } catch (SQLException ignored) {
      // Best-effort post-commit sync key capture.
    }
  }

  public static void refreshGuild(Database database, long refreshGuildId) {
    GameContext ctx = database == null ? null : CONTEXTS.get(database);
    if (ctx != null && refreshGuildId > 0L) {
      refreshGuild(ctx, refreshGuildId);
    } else if (database != null && refreshGuildId > 0L) {
      PENDING_GOLD_SYNCS.remove(goldSyncKey(database, refreshGuildId));
    }
  }

  public static void refreshGuild(GameContext gameContext, long refreshGuildId) {
    registerContext(gameContext);
    flushPendingGoldSync(gameContext, refreshGuildId);
    var dao = new GuildDao(gameContext.database());
    for (Session member : gameContext.sessions().all()) {
      if (member.characterId() <= 0) {
        continue;
      }

      try {
        GuildDao.Guild guild = dao.current(member.characterId());
        if (guild != null && guild.oid() == refreshGuildId) {
          snapshot(gameContext, member, true);
        }

      } catch (RuntimeException ex) {
        org.slf4j.LoggerFactory.getLogger(GuildSync.class)
            .warn("Guild refresh deferred for one session", ex);
      }
    }
  }

  public static void floating(GameContext context, Session session, List<String> names) {
    var guilds = new GuildDao(context.database());
    var entries = new ArrayList<Map<String, Object>>();
    for (var label : guilds.floatingLabels(names)) {
      entries.add(m("Value", m("PlayerId", label.player(), "GuildName", label.guild(),
          "MemberNickName", label.nickname())));
    }
    context.sendRaw(session, packet(32185, m("PlayerList", entries)));
  }

  public static void removed(
      GameContext gameContext,
      GuildDao.Guild inputGuild,
      String removedKey,
      long removedId,
      boolean enabled) {
    GuildDao guildDao = new GuildDao(gameContext.database());
    Map<String, Object> membershipFields;
    if (enabled) {
      membershipFields =
          m(
              "GuildId",
              inputGuild.id(),
              "ExpelleeId",
              removedKey,
              "MemberCountOfGuild",
              (long) guildDao.memberCount(inputGuild.oid()),
              "IsNoviceGuild",
              inputGuild.novice() ? 1L : 0L);
    } else {
      membershipFields =
          m(
              "GuildId",
              inputGuild.id(),
              "PlayerId",
              removedKey,
              "MemberCountOfGuild",
              (long) guildDao.memberCount(inputGuild.oid()));
    }
    Packet currentPacket = packet(enabled ? 21371 : 17472, membershipFields);

    for (Session clientSession : gameContext.sessions().all()) {
      GuildDao.Guild currentGuild =
          clientSession.characterId() > 0
              ? guildDao.current((long) clientSession.characterId())
              : null;
      if ((long) clientSession.characterId() == removedId
          || currentGuild != null && currentGuild.oid() == inputGuild.oid()) {
        gameContext.sendRaw(clientSession, currentPacket);
      }
    }
  }

  public static Packet packet(int packetIndex, Map<String, Object> lookup) {
    return new Packet(packetIndex, GuildCodec.encode(packetIndex, lookup));
  }

  public static Map<String, Object> m(Object... arguments) {
    return GameFields.ordered(arguments);
  }

  static void send(GameContext context, Session recipient, int opcode, Map<String, Object> fields) {
    context.sendRaw(recipient, packet(opcode, fields));
  }

  static String text(Map<String, Object> fields, String name) {
    return (String) fields.get(name);
  }

  static long number(Map<String, Object> fields, String name) {
    return ((Number) fields.get(name)).longValue();
  }

  static long time(long timeId) {
    return timeId <= 0L
        ? 0L
        : LoginProtocolCodec.appleMicroseconds(
            LocalDateTime.ofEpochSecond(timeId, 0, ZoneOffset.UTC));
  }

  private record GuildSiegeView(
      Map<String, Object> stats, List<Map<String, Object>> hasSiegeZones) {}

  private static GuildSiegeView loadGuildSiege(Database database, long guildId) {
    long point = 0L;
    long attackWins = 0L;
    long defenceWins = 0L;
    long weeklyDonateWarPoint = 0L;
    long weeklyDonateWarPointTime = 0L;
    List<Map<String, Object>> zones = List.of();
    if (database != null && guildId > 0L) {
      try (Connection conn = database.open()) {
        if (hasTable(conn, "guild_siege_stats")) {
          String sql =
              "SELECT point, attack_win_count, defence_win_count, "
                  + "weekly_donate_war_point, weekly_donate_war_point_time "
                  + "FROM guild_siege_stats WHERE guild_id=?";
          try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setLong(1, guildId);
            try (ResultSet rs = ps.executeQuery()) {
              if (rs.next()) {
                point = clampI32(rs.getLong(1));
                attackWins = clampI32(rs.getLong(2));
                defenceWins = clampI32(rs.getLong(3));
                weeklyDonateWarPoint = clampI32(rs.getLong(4));
                weeklyDonateWarPointTime = normalizeEpochSeconds(rs.getLong(5));
              }
            }
          }
        }
        if (hasTable(conn, "guild_siege_zone")) {
          List<Map<String, Object>> occupied = new ArrayList<>();
          String sql =
              "SELECT zone_id FROM guild_siege_zone "
                  + "WHERE owner_guild_id=? AND state='OCCUPIED' ORDER BY zone_id ASC";
          try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setLong(1, guildId);
            try (ResultSet rs = ps.executeQuery()) {
              while (rs.next()) {
                occupied.add(m("Value", String.valueOf(rs.getInt(1))));
              }
            }
          }
          zones = occupied;
        }
      } catch (SQLException failure) {
        throw new IllegalStateException("Failed to read guild siege snapshot", failure);
      }
    }
    return new GuildSiegeView(
        m(
            "Point",
            point,
            "AttackWinCount",
            attackWins,
            "DefenceWinCount",
            defenceWins,
            "WeeklyDonateWarPoint",
            weeklyDonateWarPoint,
            "WeeklyDonateWarPointTime",
            time(weeklyDonateWarPointTime)),
        zones);
  }

  private static void overlayMemberSiege(
      Database database, long guildId, long characterId, Map<String, Object> fields) {
    if (database == null || guildId <= 0L || characterId <= 0L || fields == null) {
      return;
    }
    try (Connection conn = database.open()) {
      if (hasTable(conn, "guild_siege_member_progress")) {
        String sql =
            "SELECT siege_coin, total_siege_point, weekly_siege_point, "
                + "weekly_donate_coin, attended_zones "
                + "FROM guild_siege_member_progress WHERE guild_id=? AND character_id=?";
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
          ps.setLong(1, guildId);
          ps.setLong(2, characterId);
          try (ResultSet rs = ps.executeQuery()) {
            if (rs.next()) {
              fields.put("SiegeCoin", clampI32(rs.getLong(1)));
              fields.put("TotalSiegePoint", clampI32(rs.getLong(2)));
              fields.put("WeeklySiegePoint", clampI32(rs.getLong(3)));
              fields.put("WeeklyDonateCoinForSiege", clampI32(rs.getLong(4)));
              fields.put("AttendedSiege", parseAttendedSiege(rs.getString(5)));
            }
          }
        }
      }
      if (hasTable(conn, "guild_siege_reward_claim")) {
        List<Map<String, Object>> claims = new ArrayList<>();
        String sql =
            "SELECT zone_id, MAX(claimed_at) FROM guild_siege_reward_claim "
                + "WHERE character_id=? AND guild_id=? GROUP BY zone_id ORDER BY zone_id ASC";
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
          ps.setLong(1, characterId);
          ps.setLong(2, guildId);
          try (ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
              claims.add(
                  m(
                      "Key",
                      (long) rs.getInt(1),
                      "Value",
                      time(normalizeEpochSeconds(rs.getLong(2)))));
            }
          }
        }
        if (!claims.isEmpty()) {
          fields.put("ReceivedSiegeReward", claims);
        }
      }
    } catch (SQLException failure) {
      throw new IllegalStateException("Failed to read guild member siege snapshot", failure);
    }
  }

  private static List<Map<String, Object>> parseAttendedSiege(String attendedZones) {
    if (attendedZones == null || attendedZones.isBlank()) {
      return List.of();
    }
    List<Map<String, Object>> rows = new ArrayList<>();
    for (String token : attendedZones.split(",")) {
      String trimmed = token.trim();
      if (trimmed.isEmpty()) {
        continue;
      }
      String[] parts = trimmed.split(":", 2);
      try {
        int zoneId = Integer.parseInt(parts[0].trim());
        long ts = parts.length > 1 ? normalizeEpochSeconds(Long.parseLong(parts[1].trim())) : 0L;
        if (zoneId > 0) {
          rows.add(m("Key", (long) zoneId, "Value", time(ts)));
        }
      } catch (NumberFormatException ignored) {
        // ignore malformed token
      }
    }
    return rows;
  }

  private static boolean hasTable(Connection conn, String tableName) throws SQLException {
    try (PreparedStatement ps =
        conn.prepareStatement(
            "SELECT 1 FROM sqlite_master WHERE type='table' AND name=? LIMIT 1")) {
      ps.setString(1, tableName);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next();
      }
    }
  }

  private static GoldSyncKey goldSyncKey(Database database, long guildId) {
    return new GoldSyncKey("jdbc:sqlite:" + database.file(), guildId);
  }

  private static void flushPendingGoldSync(GameContext gameContext, long guildId) {
    if (gameContext == null || gameContext.database() == null || guildId <= 0L) {
      return;
    }
    PendingGoldSync pending = PENDING_GOLD_SYNCS.remove(goldSyncKey(gameContext.database(), guildId));
    if (pending == null) {
      return;
    }
    CharacterDao.Character character = gameContext.characters().findById(pending.characterId());
    if (character == null) {
      return;
    }
    Packet goldPacket = new Packet(
        9317,
        ProgressionSync.playerInfo(
            character.name(), 3, character.gold(), pending.oldGold(), 0));
    for (Session session : gameContext.sessions().all()) {
      if ((long) session.characterId() == pending.characterId()) {
        gameContext.sendRaw(session, goldPacket);
      }
    }
  }

  private static Map<String, Object> clampedCompetitionPoints(Database database, long guildId) {
    Map<String, Object> raw = GuildRankStore.readGuildCompetitionPoints(database, guildId);
    long ratingPoint = clampU31(raw.get("RatingPoint") instanceof Number n ? n.longValue() : 0L);
    long warPoint = clampU31(raw.get("WarPoint") instanceof Number n ? n.longValue() : 0L);
    return m("RatingPoint", ratingPoint, "WarPoint", warPoint);
  }

  public static long clampU31(long value) {
    if (value <= 0L) {
      return 0L;
    }
    return Math.min(value, Integer.MAX_VALUE);
  }

  private static long clampI32(long value) {
    return clampU31(value);
  }

  private static long normalizeEpochSeconds(long raw) {
    if (raw <= 0L) {
      return 0L;
    }
    return raw > 10_000_000_000L ? raw / 1000L : raw;
  }
}
