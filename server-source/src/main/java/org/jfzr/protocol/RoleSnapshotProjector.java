// 【模块职责】将称号、已解锁槽位、关卡许可、日常积分与战力从真实数据库投影到角色快照与协议帧。
// 【上游入口与下游输出】RoleCreatedProjection、CatalogWorldViews 与 TitleSelectionSync 调用；只读数据库并清理过期佩戴称号。
// 【线程模型与不变量】不修改传入快照 Map；可选表缺失时保守回退空集合，不伪造未持久化业务数据。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更后运行 LoopG09TitleSnapshotCombatPowerRegression 核验建角与重登一致。

package org.jfzr.protocol;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.DayOfWeek;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.temporal.TemporalAdjusters;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import org.jfzr.data.Database;
import org.jfzr.data.dao.CharacterDao;
import org.jfzr.data.dao.QuestAuxiliaryDao;
import org.jfzr.data.dao.StageLicenseDao;
import org.jfzr.feature.TitleSelection;
import org.jfzr.game.GameContext;
import org.jfzr.game.StageCombatPowerCalculator;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class RoleSnapshotProjector {
  private static final Logger log = LoggerFactory.getLogger(RoleSnapshotProjector.class);
  public static final long PERMANENT_TITLE_EXPIRATION_MICROS = 271389657600000000L;
  public static final long MAX_SAFE_EPOCH_SEC = 253_402_300_799L;
  private static final ZoneId SERVER_ZONE = ZoneId.of("Asia/Shanghai");
  private static final String TITLE_SUBGROUP_SQL =
      "SELECT Id FROM TitleSubGroupInfo WHERE instr('|'||TitleList||'|','|'||?||'|')>0"
          + " ORDER BY CASE WHEN src_file='Title/TitleSubGroupInfo_CN.xml' THEN 0 ELSE 1 END,"
          + " row_id LIMIT 1";
  private static final String TITLE_GROUP_SQL =
      "SELECT Id FROM TitleGroupInfo WHERE instr('|'||TitleSubGroupList||'|','|'||?||'|')>0"
          + " ORDER BY CASE WHEN src_file='Title/TitleGroupInfo_CN.xml' THEN 0 ELSE 1 END,"
          + " row_id LIMIT 1";

  public record ActiveTitleView(
      long oid,
      String id,
      String group,
      String subgroup,
      long expiresAt,
      boolean permanent,
      Map<String, Double> baseStatus,
      Map<String, Double> periodStatus) {}

  private RoleSnapshotProjector() {}

  public static long appleMicrosFromEpochSec(long epochSec) {
    if (epochSec <= 0L || epochSec >= MAX_SAFE_EPOCH_SEC) {
      return PERMANENT_TITLE_EXPIRATION_MICROS;
    }
    LocalDateTime utc = LocalDateTime.ofEpochSecond(epochSec, 0, ZoneOffset.UTC);
    return RoleProtocolDefaults.micros(utc);
  }

  public static List<Map<String, Object>> selectedTitleValues(Database db, long characterId) {
    return selectedTitleValuesAt(db, characterId, Instant.now().getEpochSecond());
  }

  public static List<Map<String, Object>> selectedTitleValuesAt(
      Database db, long characterId, long nowEpochSec) {
    var data = new ArrayList<>(RoleProtocolDefaults.emptySelectedTitles());
    for (TitleSelection.SelectedDetail detail :
        TitleSelection.selectedDetailsAt(db, characterId, nowEpochSec)) {
      long expirationMicros =
          detail.permanent()
              ? PERMANENT_TITLE_EXPIRATION_MICROS
              : appleMicrosFromEpochSec(detail.expiresAt());
      long periodExpirationMicros = detail.permanent() ? 0L : expirationMicros;
      var baseStatus = statusEntries(detail.baseStatus());
      var periodStatus = statusEntries(detail.periodStatus());
      data.set(
          detail.slot(),
          RoleAppearanceValues.m(
              "Value",
              RoleAppearanceValues.m(
                  "TitleId",
                  detail.id(),
                  "OidTitle",
                  detail.oid(),
                  "Status",
                  baseStatus,
                  "EventOptions",
                  List.of(),
                  "PeriodOption",
                  RoleAppearanceValues.m(
                      "Status",
                      periodStatus,
                      "EventOptions",
                      List.of(),
                      "ExpirationTime",
                      periodExpirationMicros),
                  "ExpirationTime",
                  expirationMicros)));
    }
    return data;
  }

  private static List<Map<String, Object>> statusEntries(Map<String, Double> status) {
    if (status == null || status.isEmpty()) {
      return List.of();
    }
    return new TreeMap<>(status)
        .entrySet().stream()
            .map(entry -> RoleAppearanceValues.m("Key", entry.getKey(), "Value", entry.getValue()))
            .toList();
  }

  public static Packet selectedTitlesPacket(
      GameContext context, RoleBusinessFrames.Snapshot snapshot) {
    return new Packet(
        8002,
        RolePartialNativeCodec.encode(
            8002,
            RoleAppearanceValues.withIdentity(
                snapshot,
                RoleAppearanceValues.m(
                    "SelectedTitles",
                    selectedTitleValues(context.database(), snapshot.character().id())))));
  }

  public static List<ActiveTitleView> activeOwnedTitleViews(
      Database db, long characterId, long nowEpochSec) {
    if (characterId <= 0L) {
      return List.of();
    }
    try (Connection connection = db.open()) {
      if (!hasRelation(connection, "character_quest_title")
          || !hasRelation(connection, "quest_title_definition")
          || !hasRelation(connection, "TitleSubGroupInfo")
          || !hasRelation(connection, "TitleGroupInfo")) {
        return List.of();
      }
      boolean hasMeta = hasRelation(connection, "character_quest_title_meta");
      return queryActiveOwnedTitles(connection, characterId, nowEpochSec, hasMeta);
    } catch (SQLException failure) {
      throw new IllegalStateException("Read active owned titles failed", failure);
    }
  }

  public static List<QuestAuxiliaryDao.Title> activeOwnedTitles(
      Database db, long characterId, long nowEpochSec) {
    var result = new ArrayList<QuestAuxiliaryDao.Title>();
    for (ActiveTitleView view : activeOwnedTitleViews(db, characterId, nowEpochSec)) {
      result.add(
          new QuestAuxiliaryDao.Title(
              view.oid(),
              view.id(),
              view.group(),
              view.subgroup(),
              toFloatStatus(view.baseStatus())));
    }
    return List.copyOf(result);
  }

  public static byte[] activeTitlePayload(ActiveTitleView title) {
    long expirationMicros =
        title.permanent()
            ? PERMANENT_TITLE_EXPIRATION_MICROS
            : appleMicrosFromEpochSec(title.expiresAt());
    long periodExpirationMicros = title.permanent() ? 0L : expirationMicros;
    PacketWriter writer =
        new PacketWriter()
            .u32(0L)
            .bytes(RoleListBuilder.wstr(title.group()))
            .bytes(RoleListBuilder.wstr(title.subgroup()))
            .fieldTag("Title")
            .fieldTag("Apple::Title")
            .bytes(RoleListBuilder.wstr(title.id()))
            .u64(title.oid());
    writeTitleStatus(writer, title.baseStatus());
    writer.fieldTag("EventOptions").fieldTag("array").u32(0L);
    writer.fieldTag("PeriodOption").fieldTag("Apple::Title::PeriodOptionInfo");
    writeTitleStatus(writer, title.periodStatus());
    writer.fieldTag("EventOptions").fieldTag("array").u32(0L);
    writer.fieldTag("ExpirationTime").fieldTag("Apple::DateTime").u64(periodExpirationMicros);
    writer.fieldTag("ExpirationTime").fieldTag("Apple::DateTime").u64(expirationMicros);
    return writer.toByteArray();
  }

  private static List<ActiveTitleView> queryActiveOwnedTitles(
      Connection connection, long characterId, long nowEpochSec, boolean hasMeta)
      throws SQLException {
    String sql =
        hasMeta
            ? "SELECT t.oid, t.title_id, d.definition_xml, m.expires_at"
                + " FROM character_quest_title t"
                + " JOIN quest_title_definition d ON d.title_id = t.title_id"
                + " LEFT JOIN character_quest_title_meta m"
                + " ON m.character_id = t.character_id AND m.title_id = t.title_id"
                + " WHERE t.character_id = ? ORDER BY t.oid"
            : "SELECT t.oid, t.title_id, d.definition_xml, NULL"
                + " FROM character_quest_title t"
                + " JOIN quest_title_definition d ON d.title_id = t.title_id"
                + " WHERE t.character_id = ? ORDER BY t.oid";
    var active = new ArrayList<ActiveTitleView>();
    Map<String, String> groupBySubgroup = new HashMap<>();
    try (PreparedStatement query = connection.prepareStatement(sql)) {
      query.setLong(1, characterId);
      try (ResultSet rows = query.executeQuery()) {
        while (rows.next()) {
          collectActiveTitleRow(connection, rows, nowEpochSec, groupBySubgroup, active);
        }
      }
    }
    return List.copyOf(active);
  }

  private static void collectActiveTitleRow(
      Connection connection,
      ResultSet rows,
      long nowEpochSec,
      Map<String, String> groupBySubgroup,
      List<ActiveTitleView> active)
      throws SQLException {
    long oid = rows.getLong(1);
    String titleId = rows.getString(2);
    String xml = rows.getString(3);
    long rawExpiry = rows.getLong(4);
    Long metaExpiresAt = rows.wasNull() ? null : rawExpiry;
    TitleSelection.TitleEvaluation eval;
    try {
      eval = TitleSelection.evaluateTitle(xml, metaExpiresAt, nowEpochSec);
    } catch (IllegalArgumentException failure) {
      log.warn(
          "[role-snapshot] skipping title with invalid definition: titleId={} reason={}",
          titleId,
          failure.toString());
      return;
    }
    if (!eval.active()) {
      return;
    }
    String subgroup = matchingTitleGroup(connection, TITLE_SUBGROUP_SQL, titleId);
    if (subgroup.isBlank()) {
      log.warn("[role-snapshot] skipping title without subgroup: titleId={}", titleId);
      return;
    }
    String group = groupBySubgroup.get(subgroup);
    if (group == null) {
      group = matchingTitleGroup(connection, TITLE_GROUP_SQL, subgroup);
      groupBySubgroup.put(subgroup, group);
    }
    if (group.isBlank()) {
      log.warn(
          "[role-snapshot] skipping title without group: titleId={} subgroup={}",
          titleId,
          subgroup);
      return;
    }
    active.add(
        new ActiveTitleView(
            oid,
            titleId,
            group,
            subgroup,
            eval.expiresAt(),
            eval.expiresAt() <= 0L,
            eval.baseStatus(),
            eval.periodStatus()));
  }

  private static String matchingTitleGroup(Connection connection, String sql, String member)
      throws SQLException {
    try (PreparedStatement query = connection.prepareStatement(sql)) {
      query.setString(1, member);
      try (ResultSet rows = query.executeQuery()) {
        if (!rows.next()) {
          return "";
        }
        String value = rows.getString(1);
        return value == null ? "" : value;
      }
    }
  }

  private static Map<String, Float> toFloatStatus(Map<String, Double> status) {
    if (status == null || status.isEmpty()) {
      return Map.of();
    }
    var converted = new TreeMap<String, Float>();
    status.forEach((key, value) -> converted.put(key, value.floatValue()));
    return Map.copyOf(converted);
  }

  private static void writeTitleStatus(PacketWriter writer, Map<String, Double> status) {
    Map<String, Double> safe = status == null ? Map.of() : status;
    writer.fieldTag("Status").fieldTag("associative_array").u32((long) safe.size());
    new TreeMap<>(safe)
        .forEach(
            (key, value) -> writer.bytes(RoleListBuilder.wstr(key)).f32(value.floatValue()));
  }

  public static Map<String, Object> enrichDynamicInfo(
      GameContext context, RoleBusinessFrames.Snapshot snapshot) {
    Map<String, Object> dynamic = new LinkedHashMap<>(snapshot.dynamicInfo());
    long characterId = snapshot.character().id();
    List<Map<String, Object>> unlockedSlots = unlockedEquipSlotList(context.database(), characterId);
    if (!unlockedSlots.isEmpty()) {
      dynamic.put("UnlockedEquipSlotList", unlockedSlots);
    }
    long dps = combatPower(context, snapshot, snapshot.character());
    dynamic.put("VillageDps", dps);
    Object existingMax = dynamic.get("MaxVillageDps");
    long maxDps = existingMax instanceof Number num ? Math.max(0L, num.longValue()) : 0L;
    dynamic.put("MaxVillageDps", Math.max(maxDps, dps));
    return dynamic;
  }

  public static long combatPower(
      GameContext context, RoleBusinessFrames.Snapshot role, CharacterDao.Character character) {
    boolean pruned = !TitleSelection.pruneExpired(context.database(), character.id()).isEmpty();
    Number cached =
        !pruned && role != null ? (Number) role.dynamicInfo().get("VillageDps") : null;
    if (cached != null && Double.isFinite(cached.doubleValue()) && cached.longValue() >= 0L) {
      return cached.longValue();
    }
    var gear = context.equipment().snapshot(character.id());
    String cls = context.classCodeOf(character.classId());
    float computed =
        new StageCombatPowerCalculator(context.database())
            .calculate(
                cls,
                character.level(),
                context.playerStatuses().calculate(cls, character.level(), gear).values());
    if (!Float.isFinite(computed) || computed <= 0.0F) {
      return 0L;
    }
    return (long) computed;
  }

  public static List<Map<String, Object>> stageLicenses(GameContext context, long characterId) {
    if (characterId <= 0L || !hasRelation(context.database(), "character_stage_license")) {
      return List.of();
    }
    var entries = new ArrayList<Map<String, Object>>();
    for (StageLicenseDao.License license : context.stageLicenses().refresh(characterId)) {
      entries.add(RoleAppearanceValues.m("Key", license.stageId(), "Value", license.difficulty()));
    }
    return List.copyOf(entries);
  }

  public static Map<String, Object> dailyTodoAchievement(Database db, long characterId) {
    return dailyTodoAchievementAt(db, characterId, Instant.now());
  }

  public static Map<String, Object> dailyTodoAchievementAt(
      Database db, long characterId, Instant now) {
    long dayPoint = 0L;
    long weekPoint = 0L;
    long weekReward = 0L;
    long userResetCount = 0L;
    long weeklyRewardReceived = 0L;
    if (db.solo().enabled() && characterId > 0L && hasRelation(db, "p4_daily_mission")) {
      long[] metrics = queryDailyMissionAchievement(db, characterId, now);
      dayPoint = metrics[0];
      weekPoint = metrics[1];
      weekReward = metrics[2];
      userResetCount = metrics[3];
      weeklyRewardReceived = weekReward > 0L ? 1L : 0L;
    }
    return RoleAppearanceValues.m(
        "DayPoint",
        dayPoint,
        "WeekPoint",
        weekPoint,
        "WeekReward",
        weekReward,
        "UserResetCount",
        userResetCount,
        "IsWeeklyRewardReceived",
        weeklyRewardReceived);
  }

  private static long[] queryDailyMissionAchievement(Database db, long owner, Instant now) {
    Instant effectiveNow = now == null ? Instant.now() : now;
    LocalDate businessDay = effectiveNow.atZone(SERVER_ZONE).minusHours(6).toLocalDate();
    LocalDate businessWeek = businessDay.with(TemporalAdjusters.previousOrSame(DayOfWeek.THURSDAY));
    long dayStart = businessDay.atTime(6, 0).atZone(SERVER_ZONE).toEpochSecond();
    long weekStart = businessWeek.atTime(6, 0).atZone(SERVER_ZONE).toEpochSecond();
    long nextDayStart = businessDay.plusDays(1).atTime(6, 0).atZone(SERVER_ZONE).toEpochSecond();
    String dayPeriod = businessDay.toString();
    String weekPeriod = "W:" + businessWeek;
    String sql =
        "SELECT coalesce(sum(CASE WHEN claimed_at>=? AND claimed_at<? THEN points ELSE 0 END),0),"
            + " coalesce(sum(CASE WHEN claimed_at>=? AND claimed_at<? THEN points ELSE 0 END),0),"
            + " coalesce(sum(CASE WHEN period=? AND mission LIKE 'WEEKLY_BOX:%' THEN 1 ELSE 0 END),0),"
            + " coalesce(sum(CASE WHEN period=? AND mission LIKE 'USER_RESET:%' THEN 1 ELSE 0 END),0)"
            + " FROM p4_daily_mission WHERE owner=? AND claimed_at IS NOT NULL";
    try (Connection connection = db.open();
        PreparedStatement statement = connection.prepareStatement(sql)) {
      statement.setLong(1, dayStart);
      statement.setLong(2, nextDayStart);
      statement.setLong(3, weekStart);
      statement.setLong(4, nextDayStart);
      statement.setString(5, weekPeriod);
      statement.setString(6, dayPeriod);
      statement.setLong(7, owner);
      try (ResultSet rows = statement.executeQuery()) {
        rows.next();
        return new long[] {
          Math.min(5L, rows.getLong(1)),
          Math.min(7L, rows.getLong(2)),
          rows.getLong(3),
          rows.getLong(4)
        };
      }
    } catch (SQLException failure) {
      throw new IllegalStateException("Read daily mission achievement failed", failure);
    }
  }

  public static List<Map<String, Object>> unlockedEquipSlotList(Database db, long characterId) {
    if (characterId <= 0L || !hasRelation(db, "character_quest_equip_unlock")) {
      return List.of();
    }
    Map<String, Integer> unlocked = new QuestAuxiliaryDao(db).unlocked(characterId);
    if (unlocked.isEmpty()) {
      return List.of();
    }
    var slots = new ArrayList<Map<String, Object>>();
    for (int wireValue : unlocked.values()) {
      if (wireValue >= 0 && wireValue <= 65535) {
        slots.add(RoleAppearanceValues.m("Value", (long) wireValue));
      }
    }
    if (slots.isEmpty()) {
      return List.of();
    }
    return List.of(RoleAppearanceValues.m("Key", 0L, "Value", List.copyOf(slots)));
  }

  private static boolean hasRelation(Database db, String tableName) {
    try (Connection connection = db.open()) {
      return hasRelation(connection, tableName);
    } catch (SQLException failure) {
      throw new IllegalStateException("Check optional snapshot relation failed: " + tableName, failure);
    }
  }

  private static boolean hasRelation(Connection connection, String tableName) throws SQLException {
    String sql =
        "SELECT 1 FROM sqlite_schema WHERE name=? COLLATE NOCASE AND type IN ('table','view')";
    try (PreparedStatement query = connection.prepareStatement(sql)) {
      query.setString(1, tableName);
      try (ResultSet rows = query.executeQuery()) {
        return rows.next();
      }
    }
  }
}
