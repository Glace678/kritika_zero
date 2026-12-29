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

public final class RoleSnapshotProjector {
  public static final long PERMANENT_TITLE_EXPIRATION_MICROS = 271389657600000000L;
  private static final ZoneId SERVER_ZONE = ZoneId.of("Asia/Shanghai");

  private RoleSnapshotProjector() {}

  public static long appleMicrosFromEpochSec(long epochSec) {
    if (epochSec <= 0L) {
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
      var status =
          new TreeMap<>(detail.status())
              .entrySet().stream()
                  .map(entry -> RoleAppearanceValues.m("Key", entry.getKey(), "Value", entry.getValue()))
                  .toList();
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
                  status,
                  "EventOptions",
                  List.of(),
                  "PeriodOption",
                  RoleAppearanceValues.m(
                      "Status",
                      List.of(),
                      "EventOptions",
                      List.of(),
                      "ExpirationTime",
                      periodExpirationMicros),
                  "ExpirationTime",
                  expirationMicros)));
    }
    return data;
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

  public static List<QuestAuxiliaryDao.Title> activeOwnedTitles(
      Database db, long characterId, long nowEpochSec) {
    if (characterId <= 0L || !hasRelation(db, "character_quest_title")) {
      return List.of();
    }
    var active = new ArrayList<QuestAuxiliaryDao.Title>();
    for (QuestAuxiliaryDao.Title title : new QuestAuxiliaryDao(db).titles(characterId, "")) {
      if (TitleSelection.isOwnedActiveAt(db, characterId, title.id(), nowEpochSec)) {
        active.add(title);
      }
    }
    return List.copyOf(active);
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
    String sql =
        "SELECT 1 FROM sqlite_schema WHERE name=? COLLATE NOCASE AND type IN ('table','view')";
    try (Connection connection = db.open();
        PreparedStatement query = connection.prepareStatement(sql)) {
      query.setString(1, tableName);
      try (ResultSet rows = query.executeQuery()) {
        return rows.next();
      }
    } catch (SQLException failure) {
      throw new IllegalStateException("Check optional snapshot relation failed: " + tableName, failure);
    }
  }
}
