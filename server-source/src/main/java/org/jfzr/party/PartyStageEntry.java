// 【职责】集中判断组队进本时的地图、等级、执照、疲劳与门票条件。
// 【输入输出】读本次队员与关卡配置，给启动流程返回符合条件的成员或原有拒绝原因。
// 【不变量】启动前仍须复核队伍；同一次锁内检查用真实资格，不拿面板战力代替。
// 【修改入口】调整条件时用组队迷宫与正常组队回归覆盖允许和拒绝两条路。
package org.jfzr.party;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.Function;
import org.jfzr.data.Database;
import org.jfzr.data.dao.CharacterDao;
import org.jfzr.data.dao.StageLicenseDao;
import org.jfzr.data.dao.VipEffectsDao;
import org.jfzr.economy.TradeModels;
import org.jfzr.feature.DailyGrants;
import org.jfzr.game.GameContext;
import org.jfzr.party.PartyRuntimeService.EntryPrereqResult;
import org.jfzr.party.PartyRuntimeService.MemberEntryValidator;
import org.jfzr.party.PartyRuntimeService.MemberMazeEligibility;
import org.jfzr.protocol.ItemHash;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;
import org.jfzr.world.stage.ParallelMazeRules;
import org.jfzr.world.stage.StageEntryResourceTxn;
import org.jfzr.world.stage.StageGraph;
import org.jfzr.world.stage.StageReferences;
import org.jfzr.world.stage.UniversalStageCatalog;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** Read-only group entry: stage identity, maze eligibility, licence, fatigue and ticket checks. */
final class PartyStageEntry {
  private static final Logger log = LoggerFactory.getLogger(PartyRuntimeService.class);

  private PartyStageEntry() {}

  static Map<Integer, String> stageIds(GameContext ctx) {
    StageReferences refs = extractReferences(ctx);
    if (refs == null || refs.binary().isEmpty()) {
      return Map.of();
    }
    Map<Integer, String> map = new LinkedHashMap<>();
    for (StageReferences.Identity identity : refs.binary().values()) {
      if (identity != null && identity.hash() != 0 && identity.id() != null && !identity.id().isBlank()) {
        map.putIfAbsent(identity.hash(), identity.id());
      }
    }
    return Map.copyOf(map);
  }

  static StageReferences.Maze maze(GameContext ctx) {
    StageReferences refs = extractReferences(ctx);
    return refs == null ? null : refs.maze();
  }

  private static StageReferences extractReferences(GameContext ctx) {
    if (ctx == null || ctx.stageInfos() == null || ctx.stageInfos().catalog() == null) {
      return null;
    }
    return ctx.stageInfos().catalog().references();
  }

  static Function<String, StageGraph> graphs(GameContext ctx) {
    if (ctx == null || ctx.stageInfos() == null || ctx.stageInfos().catalog() == null) {
      return null;
    }
    UniversalStageCatalog catalog = ctx.stageInfos().catalog();
    return catalog::stage;
  }

  static Function<Session, MemberMazeEligibility> eligibility(
      GameContext ctx, PartyMazeProgressStore progressStore) {
    if (ctx == null) {
      return null;
    }
    return PartyRuntimeService.buildMazeEligibility(
        maze(ctx), progressStore, session -> PartyMemberProfiles.combatPower(ctx, session));
  }

  static MemberEntryValidator memberEntry(GameContext ctx) {
    if (ctx == null) {
      return null;
    }
    return (session, stageId, stageHash, difficultyWire, parallelMazeStep) ->
        validateDefaultMemberEntry(ctx, session, stageId, stageHash, difficultyWire, parallelMazeStep);
  }

  private static EntryPrereqResult validateDefaultMemberEntry(
      GameContext ctx,
      Session session,
      String stageId,
      int stageHash,
      int difficultyWire,
      int parallelMazeStep) {
    if (!PartyState.isActiveGameSession(session)) {
      return EntryPrereqResult.deny("MEMBER_OFFLINE");
    }
    StageLicenseDao licenses = ctx.stageLicenses();
    if (licenses == null) {
      return EntryPrereqResult.OK;
    }
    StageLicenseDao.Stage stage = resolveStageSafely(licenses, stageHash, stageId);
    if (stage == null || !"STAGE".equalsIgnoreCase(stage.type())) {
      return EntryPrereqResult.OK;
    }
    CharacterDao.Character character = PartyMemberProfiles.findCharacter(ctx.characters(), session.characterId());
    if (character == null) {
      return EntryPrereqResult.deny("CHARACTER_NOT_FOUND");
    }
    if (!isLevelInRange(stage.enterLevels(), character.level())) {
      return EntryPrereqResult.deny("LEVEL_OUT_OF_RANGE:" + character.level() + ":" + stage.enterLevels());
    }
    EntryPrereqResult licenseCheck = checkStageLicenseReadOnly(licenses, character.id(), stage.id(), difficultyWire);
    if (!licenseCheck.allowed()) {
      return licenseCheck;
    }
    EntryPrereqResult fatigueCheck = checkFatigueReadOnly(ctx, character.id(), stage.id());
    if (!fatigueCheck.allowed()) {
      return fatigueCheck;
    }
    return checkDailyAndMazeTicketsReadOnly(ctx, character, stage.id(), parallelMazeStep);
  }

  private static StageLicenseDao.Stage resolveStageSafely(
      StageLicenseDao licenses, int stageHash, String stageId) {
    try {
      if (stageHash != 0) {
        StageLicenseDao.Stage byHash = licenses.stageByHash(stageHash);
        if (byHash != null) {
          return byHash;
        }
      }
      if (stageId != null && !stageId.isBlank()) {
        return licenses.stageByHash(ItemHash.of(stageId));
      }
      return null;
    } catch (RuntimeException ex) {
      log.debug("[party-entry] stage lookup skipped hash={} stageId={}: {}", stageHash, stageId, ex.getMessage());
      return null;
    }
  }

  private static EntryPrereqResult checkStageLicenseReadOnly(
      StageLicenseDao licenses, long characterId, String stageId, int difficultyWire) {
    try {
      String difficultyName = licenses.difficulty(difficultyWire);
      if (difficultyName == null || difficultyName.isBlank()) {
        return EntryPrereqResult.deny("INVALID_DIFFICULTY:" + difficultyWire);
      }
      if (!licenses.allowed(characterId, stageId, difficultyName)) {
        return EntryPrereqResult.deny("STAGE_LICENSE_DENIED:" + stageId + ":" + difficultyName);
      }
      return EntryPrereqResult.OK;
    } catch (RuntimeException ex) {
      log.warn("[party-entry] license check failed char={} stage={}: {}", characterId, stageId, ex.getMessage());
      return EntryPrereqResult.deny("STAGE_LICENSE_CHECK_ERROR");
    }
  }

  private static EntryPrereqResult checkFatigueReadOnly(
      GameContext ctx, long characterId, String stageId) {
    Database db = ctx.database();
    if (db == null || ctx.stageInfos() == null) {
      return EntryPrereqResult.OK;
    }
    boolean enforceFatigue = !db.solo().enabled() || StageEntryResourceTxn.enforceFatigueInSolo(ctx.stageInfos());
    if (!enforceFatigue) {
      return EntryPrereqResult.OK;
    }
    int fatigueCost = StageEntryResourceTxn.fatigueCostForStage(ctx.stageInfos(), stageId);
    if (fatigueCost <= 0) {
      return EntryPrereqResult.OK;
    }
    try (Connection conn = db.open()) {
      if (!TradeModels.tableExists(conn, "character_fatigue")
          || !TradeModels.tableExists(conn, "fatigue_rule")) {
        return EntryPrereqResult.deny("INSUFFICIENT_FATIGUE:0<" + fatigueCost);
      }
      long available = readAvailableFatigue(conn, db, characterId, DailyGrants.businessDay());
      if (available < fatigueCost) {
        return EntryPrereqResult.deny("INSUFFICIENT_FATIGUE:" + available + "<" + fatigueCost);
      }
      return EntryPrereqResult.OK;
    } catch (SQLException | RuntimeException ex) {
      log.warn("[party-entry] fatigue check failed char={} stage={}: {}", characterId, stageId, ex.getMessage());
      return EntryPrereqResult.deny("FATIGUE_CHECK_ERROR");
    }
  }

  private static long readAvailableFatigue(
      Connection conn, Database db, long characterId, LocalDate today) throws SQLException {
    String sql =
        "SELECT r.base_max, f.base_spent, f.membership_spent, f.business_day "
            + "FROM fatigue_rule r LEFT JOIN character_fatigue f ON f.character_id=? WHERE r.id=1";
    int baseMax;
    int baseSpent = 0;
    int memberSpent = 0;
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          return 0L;
        }
        baseMax = rs.getInt(1);
        String day = rs.getString(4);
        if (day != null && day.compareTo(today.toString()) >= 0) {
          baseSpent = rs.getInt(2);
          memberSpent = rs.getInt(3);
        }
      }
    }
    int memberMax = readVipBonusFatigueReadOnly(conn, db, characterId);
    long baseAvail = Math.max(0, baseMax - baseSpent);
    long memberAvail = memberMax < 0 ? 0L : Math.max(0, memberMax - memberSpent);
    return baseAvail + memberAvail;
  }

  private static int readVipBonusFatigueReadOnly(
      Connection conn, Database db, long characterId) throws SQLException {
    VipEffectsDao.Active vip = new VipEffectsDao(db).activeForCharacter(characterId);
    if (vip == null || !vip.membership()) {
      return -1;
    }
    if (!TradeModels.tableExists(conn, "vip_fatigue_rule")
        || !TradeModels.tableExists(conn, "vip_level_rule")) {
      return -1;
    }
    String sql =
        "SELECT f.bonus FROM vip_fatigue_rule f JOIN vip_level_rule r "
            + "ON r.tier=f.vip_step AND r.sub=f.step_level WHERE r.level=?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, vip.level());
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : -1;
      }
    }
  }

  private static EntryPrereqResult checkDailyAndMazeTicketsReadOnly(
      GameContext ctx, CharacterDao.Character character, String stageId, int parallelMazeStep) {
    Database db = ctx.database();
    if (db == null) {
      return EntryPrereqResult.OK;
    }
    int maxDaily = readMaxDailyPlayCountSafely(db, stageId);
    if (maxDaily > 0) {
      int used = readDailyEntriesSafely(db, character.id(), stageId, DailyGrants.businessDay());
      if (used >= maxDaily) {
        return EntryPrereqResult.deny("DAILY_PLAY_LIMIT_REACHED:" + used + "/" + maxDaily);
      }
    }
    StageReferences.Maze maze = maze(ctx);
    if (parallelMazeStep <= 0 || maze == null || !maze.id().equals(stageId)) {
      return EntryPrereqResult.OK;
    }
    ParallelMazeRules.Step step = maze.rules().levels().get(parallelMazeStep);
    if (step == null) {
      return EntryPrereqResult.OK;
    }
    if (step.entranceFee() > 0 && character.gold() < step.entranceFee()) {
      return EntryPrereqResult.deny("INSUFFICIENT_ENTRANCE_FEE");
    }
    return checkRequiredItemsReadOnly(db, character.id(), step.items());
  }

  private static int readMaxDailyPlayCountSafely(Database db, String stageId) {
    try {
      return StageEntryResourceTxn.parsePositiveInt(
          StageEntryResourceTxn.readStageColumn(db, "MaxDailyPlayCount", stageId));
    } catch (RuntimeException ex) {
      return 0;
    }
  }

  private static int readDailyEntriesSafely(
      Database db, long characterId, String stageId, LocalDate day) {
    String sql =
        "SELECT COUNT(*) FROM character_dungeon_entry "
            + "WHERE character_id=? AND stage_id=? AND substr(entered_at,1,10)=?";
    try (Connection conn = db.open()) {
      if (!TradeModels.tableExists(conn, "character_dungeon_entry")) {
        return 0;
      }
      try (PreparedStatement ps = conn.prepareStatement(sql)) {
        ps.setLong(1, characterId);
        ps.setString(2, stageId);
        ps.setString(3, day.toString());
        try (ResultSet rs = ps.executeQuery()) {
          return rs.next() ? rs.getInt(1) : 0;
        }
      }
    } catch (SQLException | RuntimeException ex) {
      log.warn("[party-entry] daily entry lookup failed char={} stage={}: {}", characterId, stageId, ex.getMessage());
      return Integer.MAX_VALUE;
    }
  }

  private static EntryPrereqResult checkRequiredItemsReadOnly(
      Database db, long characterId, Map<String, Integer> requiredItems) {
    if (requiredItems == null || requiredItems.isEmpty()) {
      return EntryPrereqResult.OK;
    }
    String sql =
        "SELECT COALESCE(SUM(stack_count), 0) FROM character_inventory "
            + "WHERE character_id=? AND item_id=? AND equipped=0 AND stack_count>0";
    try (Connection conn = db.open()) {
      if (!TradeModels.tableExists(conn, "character_inventory")) {
        return EntryPrereqResult.deny("MISSING_ENTRY_TICKET");
      }
      for (Map.Entry<String, Integer> entry : requiredItems.entrySet()) {
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
          ps.setLong(1, characterId);
          ps.setString(2, entry.getKey());
          try (ResultSet rs = ps.executeQuery()) {
            long have = rs.next() ? rs.getLong(1) : 0L;
            if (have < entry.getValue()) {
              return EntryPrereqResult.deny("MISSING_ENTRY_TICKET:" + entry.getKey());
            }
          }
        }
      }
      return EntryPrereqResult.OK;
    } catch (SQLException | RuntimeException ex) {
      log.warn("[party-entry] ticket check failed char={}: {}", characterId, ex.getMessage());
      return EntryPrereqResult.deny("TICKET_CHECK_ERROR");
    }
  }

  private static boolean isLevelInRange(String range, int level) {
    if (range == null || range.isBlank()) {
      return true;
    }
    String text = range.trim();
    if (!text.startsWith("(") || !text.endsWith(")")) {
      return false;
    }
    String[] bounds = text.substring(1, text.length() - 1).split(",");
    if (bounds.length != 2) {
      return false;
    }
    try {
      int min = Integer.parseInt(bounds[0].trim());
      int max = Integer.parseInt(bounds[1].trim());
      return level >= min && level <= max;
    } catch (NumberFormatException invalidRange) {
      return false;
    }
  }
}
