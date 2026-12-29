/* 【模块职责】根据配置与当前场景生成进图、首批角色、扇区切换等原生业务帧。
 * 【上游入口与下游输出】GameHandler 选定关卡；StageInfoDao 校对场景及索引，房间绑定波次后发送角色。
 * 【线程模型与不变量】在本房间的事件循环内完成生成；缺失序号、玩家身份或不匹配场景不得进入波次。
 * 【安全修改指南（供人类与轻量 AI 阅读）】变更实体字段时同步跑 UniversalStageRegression 与首批实帧测试。
 */

package org.jfzr.game;

import java.sql.Connection;
import java.sql.SQLException;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import org.jfzr.data.dao.StageInfoDao;
import org.jfzr.protocol.ItemHash;
import org.jfzr.protocol.NativeScalarCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.SdbSectorReader;
import org.jfzr.protocol.StageLifecycleNativeCodec;
import org.jfzr.protocol.StartStagePacket;
import org.jfzr.session.Session;

public final class StageBusinessFrames {
  private final GameContext context;
  private final StageBaseRoster baseRoster;
  private final StageFixedRoster fixedRoster;
  private final StageArrivalNotices notices;
  private final DungeonEntry.FrameInput accepted;

  public StageBusinessFrames(GameContext gameContext) {
    this(gameContext, null);
  }

  public StageBusinessFrames(GameContext gameContext, DungeonEntry.FrameInput accepted) {
    this.context = Objects.requireNonNull(gameContext);
    baseRoster = new StageBaseRoster(context);
    fixedRoster = new StageFixedRoster(context);
    notices = new StageArrivalNotices(context);
    this.accepted = accepted;
  }

  private void bindCombat(Session clientSession, int stageLevel) {
    if (clientSession.villageEntry() || clientSession.characterId() <= 0) {
      return;
    }

    var role = context.characters().findById((long) clientSession.characterId());
    if (role == null) {
      return;
    }

    configure(clientSession, stageLevel, role.level(),
        context.stageLicenses().difficulty(clientSession.dungeonDifficulty()));
  }

  private void configure(Session clientSession, int stageLevel, int roleLevel, String difficulty) {
    clientSession
        .stageRoom()
        .combat()
        .bindCombat(
            context.database(),
            java.nio.file.Path.of(context.config().effectiveResourceRoot()),
            clientSession,
            stageLevel,
            roleLevel,
            difficulty);
  }

  public Packet start(Session clientSession) {
    return this.start(clientSession, false);
  }

  public Packet start(Session clientSession, boolean enabled) {
    return this.start(clientSession, enabled, false, 0, 0, null);
  }

  public Packet start(Session clientSession, StartStagePacket.Result result) {
    if (result != null && result.handle() == ItemHash.of(stage(clientSession))) {
      boolean intrusion = accepted != null ? accepted.verifiedIntrusionItem() : result.intrusionItem();
      int mazeStep = accepted != null ? accepted.verifiedMazeStep() : result.parallelMazeStep();
      int affixLevel = accepted != null ? accepted.verifiedAffixLevel() : result.affixLevel();
      return this.start(
          clientSession,
          result.restart(),
          intrusion,
          mazeStep,
          affixLevel,
          result);
    } else {
      throw new IllegalArgumentException("Start request does not match the selected stage");
    }
  }

  private Packet start(
      Session clientSession,
      boolean enabled,
      boolean inputEnabled,
      int startIndex,
      int inputStartIndex,
      StartStagePacket.Result request) {
    String currentStage = stage(clientSession);
    String currentSector = this.sector(clientSession);

    checkRoute(currentStage);
    int effectiveStageLevel = bindEntry(clientSession, currentStage, request);
    if (enabled) {
      // GameHandler has opened a new run. Drop delayed gate and loot state from the old one.
      clientSession.stageRoom().transfers().resetRun(clientSession);
    }
    var fields =
        startFields(
            clientSession,
            currentStage,
            currentSector,
            enabled,
            inputEnabled,
            startIndex,
            inputStartIndex,
            effectiveStageLevel);
    return new Packet(36249, StageLifecycleNativeCodec.encode(36249, fields));
  }

  private int bindEntry(Session player, String stage, StartStagePacket.Result request) {
    if (accepted != null) {
      accepted.check(context, player, request);
    }
    StageEntryIndex index = context.stageEntryIndex();
    if (accepted == null || index == null || player.villageEntry()) {
      int level = stageLevel(stage, player.characterId());
      bindCombat(player, level);
      return level;
    }
    var header = index.lookup(stage);
    if (header.playerLevel() && accepted.level() < 1) {
      throw new IllegalStateException("Stage level requires a selected character");
    }
    int level = header.playerLevel() ? accepted.level() : header.level();
    configure(player, level, accepted.level(), accepted.difficulty());
    return level;
  }

  private int stageLevel(String stage, int character) {
    StageEntryIndex index = context.stageEntryIndex();
    if (index != null) {
      var profile = index.lookup(stage);
      if (!profile.playerLevel()) {
        return profile.level();
      }
    }
    return context.stageInfos().effectiveStageLevel(stage, character);
  }

  public boolean supportsStageRoute(String stage) {
    if (stage == null || stage.isBlank()) {
      return false;
    }
    return !isRandomSectorStage(stage);
  }

  private void checkRoute(String stage) {
    if (isRandomSectorStage(stage)) {
      throw new IllegalStateException(
          "Random-sector stage requires an explicit persisted route plan: " + stage);
    }
  }

  private boolean isRandomSectorStage(String stage) {
    StageEntryIndex index = context.stageEntryIndex();
    if (index != null) {
      return index.lookup(stage).randomSectors();
    }
    return readRandomFlag(stage);
  }

  private boolean readRandomFlag(String stage) {
    String sql = "SELECT RandomSector_Enable FROM StageInfo WHERE Id=? ORDER BY row_id LIMIT 1";
    try (var connection = context.database().open(); var select = connection.prepareStatement(sql)) {
      select.setString(1, stage);
      try (var rows = select.executeQuery()) {
        if (!rows.next()) {
          throw new IllegalArgumentException("Unknown configured stage: " + stage);
        }
        return Boolean.parseBoolean(rows.getString(1));
      }
    } catch (SQLException failure) {
      throw new IllegalStateException("Read stage-start business fields failed", failure);
    }
  }

  private static Map<String, Object> startFields(
      Session clientSession,
      String currentStage,
      String currentSector,
      boolean enabled,
      boolean inputEnabled,
      int startIndex,
      int inputStartIndex,
      int effectiveStageLevel) {
    return GameFields.ordered(
        "StageHash",
        Integer.toUnsignedLong(ItemHash.of(currentStage)),
        "SectorId",
        currentSector,
        "Difficulty",
        (long) clientSession.dungeonDifficulty(),
        "TimeStamp",
        timestamp(),
        "IsRestart",
        enabled ? 1L : 0L,
        "SelectedRouteIndex",
        0L,
        "IntrusionType",
        0L,
        "UsingIntrusionItem",
        inputEnabled ? 1L : 0L,
        "SpecialType",
        0L,
        "ChangeStageLevel",
        (long) effectiveStageLevel,
        "AffixLevel",
        (long) inputStartIndex,
        "WeekDay",
        (long) (LocalDate.now(ZoneOffset.ofHours(8)).getDayOfWeek().getValue() % 7),
        "AddStatusByQuest",
        List.of(),
        "RandomSectorIds",
        List.of(),
        "RandomSelectedRoles",
        List.of(),
        "ParallelMazeStep",
        (long) startIndex);
  }

  public List<Packet> entryData(Session clientSession) {
    return List.of(this.start(clientSession), this.miscs(clientSession), this.clock());
  }

  public List<Packet> entryData(Session clientSession, StartStagePacket.Result result) {
    return List.of(this.start(clientSession, result), this.miscs(clientSession), this.clock());
  }

  public Packet changeSector(Session clientSession, StageInfoDao.Destination destination) {
    if (!stage(clientSession).equals(destination.stageId())) {
      throw new IllegalArgumentException("Sector transfer belongs to another stage");
    } else {
      float[] floatArray = this.context.stageInfos().spawn(destination);
      return NativeScalarCodec.encode(
          39432,
          Map.of(
              "SectorId",
              destination.sectorId(),
              "TimeStamp",
              timestamp(),
              "ActorSerial",
              Integer.toUnsignedLong(clientSession.playerSerial()),
              "Position",
              List.<Float>of(floatArray[0], floatArray[1], floatArray[2]),
              "StageHashByParallelMaze",
              0L));
    }
  }

  public Packet joinVillage(
      Session clientSession,
      String joinVillageKey,
      String inputJoinVillageKey,
      boolean enabled,
      boolean inputEnabled,
      boolean localEnabled) {
    this.requireSector(joinVillageKey, inputJoinVillageKey);

    String type = stageType(joinVillageKey);
    if (!"VILLAGE".equals(type) && (!enabled || !"STAGE".equals(type))) {
      throw new IllegalArgumentException(
          "JoinVillage target is not a configured town or verified first-play tutorial route");
    }

    return NativeScalarCodec.encode(
        42021,
        Map.of(
            "IsFirstPlay",
            enabled,
            "SwitchChannelInVillage",
            inputEnabled,
            "VillageId",
            joinVillageKey,
            "SectorId",
            inputJoinVillageKey,
            "TimeStamp",
            timestamp(),
            "IsReload",
            localEnabled));
  }

  private String stageType(String stage) {
    StageEntryIndex index = context.stageEntryIndex();
    if (index != null) {
      return index.lookup(stage).type();
    }
    String sql = "SELECT StageType FROM StageInfo WHERE Id=? ORDER BY row_id LIMIT 1";
    try (var connection = context.database().open(); var select = connection.prepareStatement(sql)) {
      select.setString(1, stage);
      try (var rows = select.executeQuery()) {
        if (!rows.next()) {
          return null;
        }
        return rows.getString(1);
      }
    } catch (SQLException failure) {
      throw new IllegalStateException("Read village type failed", failure);
    }
  }

  public Packet clock() { return notices.clock(); }

  public Packet miscs(Session session) { return notices.miscs(session); }

  public Packet loadEnd(Session session) { return notices.loadEnd(session, accepted); }

  public List<Packet> questTail(Session session) { return notices.questTail(session); }

  public List<Packet> baseNpcs(Session session) {
    String selectedStage = stage(session);
    String selectedSector = sector(session);
    if (session.combatSector() == null || session.combatSector().isBlank()) {
      session.combatSector(selectedSector);
    }
    bindCombat(session, stageLevel(selectedStage, session.characterId()));
    return baseRoster.packets(session, selectedStage, selectedSector);
  }

  public static Packet buildPopPacket(int index, int baseSerial, int playerSerial) {
    return StageBaseRoster.buildPopPacket(index, baseSerial, playerSerial);
  }

  public List<Packet> fixedNpcs(Session session) {
    return fixedRoster.packets(session, stage(session), sector(session));
  }

  static String stage(Session clientSession) {
    if (clientSession != null
        && clientSession.currentStage() != null
        && !clientSession.currentStage().isBlank()) {
      return clientSession.currentStage();
    } else {
      throw new IllegalArgumentException("Stage session is not selected");
    }
  }

  private String sector(Session clientSession) {
    String combatSector = clientSession.combatSector();
    if (combatSector == null || combatSector.isBlank()) {
      combatSector = this.context.stageInfos().startingSector(stage(clientSession));
    }

    this.requireSector(stage(clientSession), combatSector);
    return combatSector;
  }

  private void requireSector(String requireSectorKey, String inputRequireSectorKey) {
    StageEntryIndex index = context.stageEntryIndex();
    if (index != null) {
      if (index.sectorId(requireSectorKey, inputRequireSectorKey) < 0L) {
        throw new IllegalArgumentException(
            "Unknown stage sector: " + requireSectorKey + "/" + inputRequireSectorKey);
      }
      return;
    }
    try {
      try (Connection connection = this.context.database().open()) {
        requireSector(connection, requireSectorKey, inputRequireSectorKey);
      }
    } catch (SQLException sqlFailure) {
      throw new IllegalStateException("Read stage sector failed", sqlFailure);
    }
  }

  static long requireSector(
      Connection connection, String requireSectorKey, String inputRequireSectorKey) {
    long sectorRowId =
        SdbSectorReader.sectorRowId(connection, requireSectorKey, inputRequireSectorKey);
    if (sectorRowId < 0L) {
      throw new IllegalArgumentException(
          "Unknown stage sector: " + requireSectorKey + "/" + inputRequireSectorKey);
    } else {
      return sectorRowId;
    }
  }

  private static long timestamp() {
    return System.currentTimeMillis() & 4294967295L;
  }

}
