// 【职责】读取及更新公会职位权限矩阵，编码既有权限键值。
// 【上下游】GuildExpeditionService 保留原入口，本模块只管具体业务。
// 【不变量】原职位、位掩码与更新后刷新条件不变。
// 【修改指南】先核对正常 SQLite 落盘与原 P12 报文，再改行为。
package org.jfzr.pvp;

import static org.jfzr.pvp.GuildExpeditionService.AUTH_KEY_DISTRIBUTE_DIA;
import static org.jfzr.pvp.GuildExpeditionService.AUTH_KEY_KICK;
import static org.jfzr.pvp.GuildExpeditionService.AUTH_KEY_MEMO;
import static org.jfzr.pvp.GuildExpeditionService.AUTH_KEY_NOTICE;
import static org.jfzr.pvp.GuildExpeditionService.AUTH_KEY_PROMOTION;
import static org.jfzr.pvp.GuildExpeditionService.AUTH_KEY_RECRUIT;
import static org.jfzr.pvp.GuildExpeditionService.AUTH_KEY_SIEGE;
import static org.jfzr.pvp.GuildExpeditionService.AUTH_MASK_ALL;
import static org.jfzr.pvp.GuildExpeditionService.AUTH_MASK_MANAGER;
import static org.jfzr.pvp.GuildExpeditionService.AUTH_MASK_MASTER;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.AbstractMap;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import org.jfzr.data.Database;
import org.jfzr.data.dao.GuildDao;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.game.GuildSync;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.PacketReader;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.pvp.GuildDiamondDistribution.ActorGuild;

final class GuildManagementAuthority {
  private GuildManagementAuthority() {}

  private static final int[] ORDERED_AUTH_KEYS = {
    AUTH_KEY_KICK, AUTH_KEY_NOTICE, AUTH_KEY_PROMOTION, AUTH_KEY_RECRUIT,
    AUTH_KEY_SIEGE, AUTH_KEY_DISTRIBUTE_DIA, AUTH_KEY_MEMO
  };
  private static final Set<Integer> VALID_AUTH_KEYS = Set.of(
      AUTH_KEY_KICK, AUTH_KEY_NOTICE, AUTH_KEY_PROMOTION, AUTH_KEY_RECRUIT,
      AUTH_KEY_SIEGE, AUTH_KEY_DISTRIBUTE_DIA, AUTH_KEY_MEMO);
  private static final Set<Long> PENDING_AUTHORITY_REFRESH = ConcurrentHashMap.newKeySet();

  private static final int AUTH_MAP_FIELD_TAG = 53856;
  private static final int MAX_AUTH_ENTRIES = 64;

  static byte[] encodeUpdateAuthorityRequest(Map<Integer, Integer> authorities) {
    PacketWriter writer = new PacketWriter();
    writer.u16(AUTH_MAP_FIELD_TAG).u16(P12BinaryWireCodec.MAP_TYPE_TAG);
    if (authorities == null || authorities.isEmpty()) {
      writer.u32(0L);
      return writer.toByteArray();
    }
    TreeMap<Integer, Integer> ordered = new TreeMap<>(authorities);
    writer.u32(ordered.size());
    for (Map.Entry<Integer, Integer> entry : ordered.entrySet()) {
      writer.u32(Integer.toUnsignedLong(entry.getKey()));
      writer.u32(Integer.toUnsignedLong(entry.getValue()));
    }
    return writer.toByteArray();
  }

  static boolean isValidAuthorityKey(int keyId) {
    return VALID_AUTH_KEYS.contains(keyId);
  }

  static boolean isValidAuthorityMask(int mask) {
    return mask >= 0 && (mask & ~AUTH_MASK_ALL) == 0;
  }

  static int defaultAuthorityMask(int keyId) {
    if (keyId == AUTH_KEY_DISTRIBUTE_DIA) {
      return AUTH_MASK_MASTER;
    }
    return AUTH_MASK_MASTER | AUTH_MASK_MANAGER;
  }

  static Map<Integer, Integer> defaultAuthorityMatrix() {
    TreeMap<Integer, Integer> defaults = new TreeMap<>();
    for (int keyId : ORDERED_AUTH_KEYS) {
      defaults.put(keyId, defaultAuthorityMask(keyId));
    }
    return defaults;
  }

  static boolean hasAuthority(Connection conn, long guildId, String grade, int keyId)
      throws SQLException {
    boolean defaultManagerAllowed = (defaultAuthorityMask(keyId) & AUTH_MASK_MANAGER) != 0;
    return GuildDao.hasAuthority(
        conn, guildId, grade, authorityKeyName(keyId), defaultManagerAllowed);
  }

  static boolean consumePendingAuthorityRefresh(long guildId) {
    return guildId > 0L && PENDING_AUTHORITY_REFRESH.remove(guildId);
  }

  static List<Map<String, Object>> readGuildManagementAuthorityWire(
      Database db, long guildId) {
    if (db == null || guildId <= 0L) {
      return List.of();
    }
    try (Connection conn = db.open()) {
      Map<Integer, Integer> effective = readEffectiveAuthorityMap(conn, guildId);
      List<Map<String, Object>> wire = new ArrayList<>(effective.size());
      for (Map.Entry<Integer, Integer> entry : effective.entrySet()) {
        Map<String, Object> item = new LinkedHashMap<>();
        item.put("Key", (long) entry.getKey());
        item.put("Value", (long) entry.getValue());
        wire.add(item);
      }
      return wire;
    } catch (SQLException failure) {
      throw new IllegalStateException("Failed to read guild management authority", failure);
    }
  }

  private static Map<Integer, Integer> readEffectiveAuthorityMap(Connection conn, long guildId)
      throws SQLException {
    if (guildId <= 0L) {
      return Map.of();
    }
    if (!PvpMatchService.hasTable(conn, "guild_management_authority")) {
      return defaultAuthorityMatrix();
    }
    Map<Integer, Integer> persisted = loadAuthorityMap(conn, guildId);
    return persisted.isEmpty() ? defaultAuthorityMatrix() : persisted;
  }

  static void handleUpdateManagementAuthority(
      P12WaveStateDao dao, int actorCharacterId, byte[] rawBody, byte[] body,
      Map<String, Object> overrides) {
    if (rawBody == null || rawBody.length == 0) {
      rejectAuthorityUpdate(overrides, true);
      return;
    }
    Map<Integer, Integer> requested = parseUpdateAuthorityRequest(body);
    if (requested == null || requested.isEmpty() || actorCharacterId <= 0) {
      rejectAuthorityUpdate(dao, actorCharacterId, overrides);
      return;
    }
    try {
      long[] updatedGuildId = new long[1];
      long[] syncedGuildId = {0L};
      Map<Integer, Integer> persisted = dao.runAtomic(true, conn -> {
        GuildExpeditionSchema.ensureSchema(conn);
        ActorGuild actor = GuildDiamondDistribution.loadAuthorizedActor(conn, actorCharacterId, true);
        upsertAuthorityEntries(conn, actor.guildId(), requested, System.currentTimeMillis());
        updatedGuildId[0] = actor.guildId();
        syncedGuildId[0] = actor.guildId();
        return loadAuthorityMap(conn, actor.guildId());
      });
      if (updatedGuildId[0] > 0L) {
        PENDING_AUTHORITY_REFRESH.add(updatedGuildId[0]);
      }
      overrides.put("Result", 0);
      overrides.put("ManagementAuthorityList", toAuthorityContainerPayload(persisted));
      overrides.remove("zenith.suppressUnresolvedReply");
      if (syncedGuildId[0] > 0L) {
        GuildSync.refreshGuild(dao.database(), syncedGuildId[0]);
      }
    } catch (BusinessRejectionException rejected) {
      rejectAuthorityUpdate(overrides, true);
    }
  }

  private static void rejectAuthorityUpdate(Map<String, Object> overrides, boolean suppressReply) {
    overrides.put("Result", 1);
    if (suppressReply) {
      overrides.put("zenith.suppressUnresolvedReply", true);
    } else {
      overrides.put("ManagementAuthorityList", toAuthorityContainerPayload(Map.of()));
      overrides.remove("zenith.suppressUnresolvedReply");
    }
  }

  private static void rejectAuthorityUpdate(
      P12WaveStateDao dao, int actorCharacterId, Map<String, Object> overrides) {
    Map<Integer, Integer> current = readCurrentAuthorityMapReadOnly(dao, actorCharacterId);
    overrides.put("Result", 1);
    overrides.put("ManagementAuthorityList", toAuthorityContainerPayload(current));
    overrides.remove("zenith.suppressUnresolvedReply");
  }

  private static Map<Integer, Integer> readCurrentAuthorityMapReadOnly(
      P12WaveStateDao dao, int actorCharacterId) {
    if (dao == null || actorCharacterId <= 0) {
      return Map.of();
    }
    try (Connection conn = dao.database().open()) {
      long guildId = GuildSiegeEligibility.lookupReadOnlyGuildId(conn, actorCharacterId);
      if (guildId <= 0L) {
        return Map.of();
      }
      return readEffectiveAuthorityMap(conn, guildId);
    } catch (SQLException failure) {
      throw new IllegalStateException("Failed to read current guild management authority", failure);
    }
  }

  private static Map<Integer, Integer> parseUpdateAuthorityRequest(byte[] body) {
    if (body == null || body.length < 8) {
      return null;
    }
    PacketReader reader = new PacketReader(body);
    int firstWord = reader.u16();
    int secondWord = reader.u16();
    long count;
    if (secondWord == P12BinaryWireCodec.MAP_TYPE_TAG && body.length >= 8) {
      count = reader.u32();
    } else {
      reader = new PacketReader(body);
      count = reader.u32();
    }
    if (count <= 0L || count > MAX_AUTH_ENTRIES || reader.remaining() != count * 8L) {
      return null;
    }
    TreeMap<Integer, Integer> result = new TreeMap<>();
    for (int i = 0; i < count; i++) {
      int keyId = (int) reader.u32();
      int mask = (int) reader.u32();
      if (!isValidAuthorityKey(keyId) || !isValidAuthorityMask(mask)) {
        return null;
      }
      result.put(keyId, mask);
    }
    return result;
  }

  private static void upsertAuthorityEntries(
      Connection conn, int guildId, Map<Integer, Integer> entries, long now) throws SQLException {
    String sql = "INSERT INTO guild_management_authority("
        + "guild_id,authority_key,granted_mask,updated_at) VALUES(?,?,?,?) "
        + "ON CONFLICT(guild_id,authority_key) DO UPDATE SET "
        + "granted_mask=excluded.granted_mask, updated_at=excluded.updated_at";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      for (Map.Entry<Integer, Integer> entry : entries.entrySet()) {
        ps.setInt(1, guildId);
        ps.setString(2, authorityKeyName(entry.getKey()));
        ps.setInt(3, entry.getValue());
        ps.setLong(4, now);
        ps.executeUpdate();
      }
    }
  }

  private static Map<Integer, Integer> loadAuthorityMap(Connection conn, long guildId)
      throws SQLException {
    TreeMap<Integer, Integer> map = new TreeMap<>();
    String sql = "SELECT authority_key, granted_mask FROM guild_management_authority "
        + "WHERE guild_id=?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, guildId);
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          int keyId = authorityKeyId(rs.getString(1));
          if (keyId > 0) {
            map.put(keyId, rs.getInt(2));
          }
        }
      }
    }
    return map;
  }

  private static P12BinaryWireCodec.ContainerPayload toAuthorityContainerPayload(
      Map<Integer, Integer> persisted) {
    List<Map.Entry<byte[], byte[]>> entries = new ArrayList<>(persisted.size());
    for (Map.Entry<Integer, Integer> entry : persisted.entrySet()) {
      entries.add(new AbstractMap.SimpleImmutableEntry<>(
          int32Le(entry.getKey()), int32Le(entry.getValue())));
    }
    return P12BinaryWireCodec.ContainerPayload.mapOf(entries);
  }

  static byte[] int32Le(int value) {
    return new byte[] {
      (byte) (value & 0xFF),
      (byte) ((value >>> 8) & 0xFF),
      (byte) ((value >>> 16) & 0xFF),
      (byte) ((value >>> 24) & 0xFF)
    };
  }

  static String authorityKeyName(int keyId) {
    return switch (keyId) {
      case AUTH_KEY_KICK -> "KICK";
      case AUTH_KEY_NOTICE -> "NOTICE";
      case AUTH_KEY_PROMOTION -> "PROMOTION";
      case AUTH_KEY_RECRUIT -> "RECRUIT";
      case AUTH_KEY_SIEGE -> "SIEGE";
      case AUTH_KEY_DISTRIBUTE_DIA -> "DISTRIBUTE_DIA";
      case AUTH_KEY_MEMO -> "MEMO";
      default -> "AUTH_" + keyId;
    };
  }

  static int authorityKeyId(String keyName) {
    if (keyName == null || keyName.isBlank()) {
      return 0;
    }
    return switch (keyName) {
      case "KICK" -> AUTH_KEY_KICK;
      case "NOTICE" -> AUTH_KEY_NOTICE;
      case "PROMOTION" -> AUTH_KEY_PROMOTION;
      case "RECRUIT" -> AUTH_KEY_RECRUIT;
      case "SIEGE" -> AUTH_KEY_SIEGE;
      case "DISTRIBUTE_DIA" -> AUTH_KEY_DISTRIBUTE_DIA;
      case "MEMO" -> AUTH_KEY_MEMO;
      default -> parseGenericAuthorityId(keyName);
    };
  }

  private static int parseGenericAuthorityId(String keyName) {
    if (!keyName.startsWith("AUTH_")) {
      return 0;
    }
    try {
      int parsed = Integer.parseInt(keyName.substring(5));
      return Math.max(0, parsed);
    } catch (NumberFormatException ignored) {
      return 0;
    }
  }
}
