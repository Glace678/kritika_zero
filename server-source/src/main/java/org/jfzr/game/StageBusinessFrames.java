/*
 * 【模块职责】根据配置与当前场景生成进图、首批角色、扇区切换等原生业务帧。
 * 【上游入口与下游输出】GameHandler 选定关卡；StageInfoDao 校对场景及索引，房间绑定波次后发送角色。
 * 【线程模型与不变量】在本房间的事件循环内完成生成；缺失序号、玩家身份或不匹配场景不得进入波次。
 * 【安全修改指南（供人类与轻量 AI 阅读）】变更实体字段时同步跑 UniversalStageRegression 与首批实帧测试。
 */
package org.jfzr.game;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ThreadLocalRandom;
import org.jfzr.data.dao.CharacterDao;
import org.jfzr.data.dao.CharacterPromotionDao;
import org.jfzr.data.dao.QuestDao;
import org.jfzr.data.dao.QuestSceneDao;
import org.jfzr.data.dao.StageInfoDao;
import org.jfzr.protocol.CombatHandler;
import org.jfzr.protocol.ItemHash;
import org.jfzr.protocol.NativeScalarCodec;
import org.jfzr.protocol.NpcSpawnCodec;
import org.jfzr.protocol.NpcVitalSync;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.QuestStateNativeCodec;
import org.jfzr.protocol.SdbSectorReader;
import org.jfzr.protocol.StageLifecycleNativeCodec;
import org.jfzr.protocol.StartStagePacket;
import org.jfzr.session.Session;

public final class StageBusinessFrames {
  private static final LocalDateTime EPOCH = LocalDateTime.of(1400, 1, 1, 0, 0);
  private final GameContext context;
  private final DungeonEntry.FrameInput accepted;

  public StageBusinessFrames(GameContext gameContext) {
    this(gameContext, null);
  }

  public StageBusinessFrames(GameContext gameContext, DungeonEntry.FrameInput accepted) {
    this.context = Objects.requireNonNull(gameContext);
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
    if (result != null && result.handle() == ItemHash.of(this.stage(clientSession))) {
      return this.start(
          clientSession,
          result.restart(),
          result.intrusionItem(),
          result.parallelMazeStep(),
          result.affixLevel(),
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
    String currentStage = this.stage(clientSession);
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

  private void checkRoute(String stage) {
    StageEntryIndex index = context.stageEntryIndex();
    boolean random;
    if (index != null) {
      random = index.lookup(stage).randomSectors();
    } else {
      random = readRandomFlag(stage);
    }
    if (random) {
      throw new IllegalStateException(
          "Random-sector stage requires an explicit persisted route plan: " + stage);
    }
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
    return map(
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
    if (!this.stage(clientSession).equals(destination.stageId())) {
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

  public Packet clock() {
    long between = ChronoUnit.MICROS.between(EPOCH, LocalDateTime.now(ZoneOffset.UTC));
    return NativeScalarCodec.encode(60229, Map.of("ServerTime", between));
  }

  public Packet miscs(Session clientSession) {
    return new Packet(7263, QuestStateNativeCodec.encode(7263, Map.of("Miscs", List.of())));
  }

  private String dailyLimit(String stage) {
    StageEntryIndex index = context.stageEntryIndex();
    if (index != null) {
      return index.lookup(stage).dailyLimit();
    }
    String sql = "SELECT MaxDailyPlayCount FROM StageInfo WHERE Id=? ORDER BY row_id LIMIT 1";
    try (var connection = context.database().open(); var select = connection.prepareStatement(sql)) {
      select.setString(1, stage);
      try (var rows = select.executeQuery()) {
        if (!rows.next()) {
          throw new IllegalArgumentException("Unknown load-end stage");
        }
        return rows.getString(1);
      }
    } catch (SQLException failure) {
      throw new IllegalStateException("Read load-end counters failed", failure);
    }
  }

  public Packet loadEnd(Session clientSession) {
    int number = 0;
    String text = dailyLimit(stage(clientSession));
    if (text != null && !text.isBlank()) {
      number = Integer.parseInt(text);
    }

    var packet = new Packet(
        40805,
        StageLifecycleNativeCodec.encode(
            40805,
            Map.of(
                "LoadEndInfos",
                map(
                    "UsedFatigutTicket",
                    0L,
                    "UsedStagePlayCountTicket",
                    0L,
                    "StagePlayCount",
                    (long) number,
                    "UsedStagePlayCountTicketId",
                    ""))));
    if (clientSession != null) {
      clientSession.stageRoom().prepareInitialRoster(packet.body());
    }
    return packet;
  }

  public List<Packet> questTail(Session clientSession) {
    if (clientSession.characterId() <= 0) {
      return List.of();
    } else {
      QuestDao.Snapshot snapshot =
          this.context.quests().snapshot((long) clientSession.characterId());
      String text =
          snapshot.completed().stream()
                  .anyMatch(completed -> completed.questId().equals(snapshot.mainQuestId()))
              ? snapshot.mainQuestId()
              : "";
      ArrayList entries = new ArrayList();

      for (QuestDao.Completed currentCompleted : snapshot.completed()) {
        long between =
            ChronoUnit.MICROS.between(
                EPOCH, LocalDateTime.ofInstant(currentCompleted.completedAt(), ZoneOffset.UTC));
        entries.add(
            map(
                "Key",
                currentCompleted.questId(),
                "Value",
                map("Count", 1L, "CompletedTime", between, "OidQuestComplete", 0L)));
      }

      return List.of(
          NativeScalarCodec.encode(38903, Map.of("LastMainQuestId", text)),
          NativeScalarCodec.encode(
              56143, Map.of("IsAcceptable", this.suddenAvailable(clientSession))),
          new Packet(5389, QuestStateNativeCodec.encode(5389, Map.of("CompletedQuests", entries))));
    }
  }

  private boolean suddenAvailable(Session clientSession) {
    try {
      boolean enabled;
      try (Connection connection = this.context.database().open();
          PreparedStatement findCharacterQuest =
              connection.prepareStatement(
                  "SELECT 1 FROM character_quest q JOIN Quest d ON d.Id=q.quest_id WHERE"
                      + " q.character_id=? AND q.state='AVAILABLE' AND d.Category='SUDDEN' AND"
                      + " (COALESCE(d.StageIds,'')='' OR instr('|'||d.StageIds||'|','|'||?||'|')>0)"
                      + " LIMIT 1"); ) {
        findCharacterQuest.setInt(1, clientSession.characterId());
        findCharacterQuest.setString(2, this.stage(clientSession));

        try (ResultSet rows = findCharacterQuest.executeQuery()) {
          enabled = rows.next();
        }
      }

      return enabled;
    } catch (SQLException sqlFailure) {
      throw new IllegalStateException("Read persisted sudden-quest offers failed", sqlFailure);
    }
  }

  public List<Packet> baseNpcs(Session clientSession) {
    String currentStage = this.stage(clientSession);
    String currentSector = this.sector(clientSession);
    var entries = new ArrayList<Packet>();
    if (clientSession.combatSector() == null || clientSession.combatSector().isBlank()) {
      clientSession.combatSector(currentSector);
    }
    // First-play auto-entry may synthesize the first sector without a start request.
    bindCombat(clientSession, stageLevel(currentStage, clientSession.characterId()));
    try {
      List<Packet> currentEntries;
      org.jfzr.world.stage.StageActionCatalog actions;
      try (Connection connection = this.context.database().open()) {
        actions = this.context.stageInfos().scriptedActions(connection, currentStage, currentSector);
        List<SdbSectorReader.Pop> popList =
            context.stageInfos().preparedInitial(connection, currentStage, currentSector);
        clientSession.baseNpcIds(popList.stream().map(SdbSectorReader.Pop::npcId).toList());
        clientSession.combatBossSector(
            this.context.stageInfos().bossSector(currentStage, currentSector));
        int playerSerial = clientSession.playerSerial();
        if (playerSerial == 0) {
          throw new IllegalStateException("Base NPCs require the current player serial");
        }

        QuestSceneDao questSceneDao = new QuestSceneDao(this.context.database());
        CharacterPromotionDao characterPromotionDao =
            new CharacterPromotionDao(this.context.database());

        for (int index = 0; index < popList.size(); index++) {
          SdbSectorReader.Pop pop = (SdbSectorReader.Pop) popList.get(index);
          if (pop.ordinal() != index) {
            throw new IllegalStateException(
                "Non-contiguous native PopInfo indices: " + currentStage + "/" + currentSector);
          }

          int baseSerial = clientSession.stageRoom().combat().baseSerial(index);
          QuestSceneDao.Scenery scenery =
              questSceneDao.scenery(
                  (long) clientSession.characterId(),
                  currentStage,
                  currentSector,
                  index,
                  clientSession.dungeonDifficulty());
          Packet packet = baseSpawnPacket(clientSession, index, baseSerial, playerSerial, scenery);
          if (characterPromotionDao.mentor(currentStage, pop.npcId())) {
            clientSession.trialMentor(baseSerial);
          }

          entries.add(NpcVitalSync.rewrite(this.context, clientSession, packet));
        }

        currentEntries = List.copyOf(entries);
      }
      clientSession.stageRoom().waves().bind(clientSession, context.stageInfos().catalog(), System.nanoTime());
      clientSession.stageRoom().waves().registerScripts(clientSession, actions, currentEntries);
      return currentEntries;
    } catch (SQLException sqlFailure) {
      throw new IllegalStateException("Read stage base NPCs failed", sqlFailure);
    }
  }

  private static Packet baseSpawnPacket(
      Session clientSession,
      int index,
      int baseSerial,
      int playerSerial,
      QuestSceneDao.Scenery scenery) {
    if (scenery == null) {
      return buildPopPacket(index, baseSerial, playerSerial);
    }
    Packet packet = buildSceneryPacket(baseSerial, playerSerial, scenery);
    clientSession.questNpc(baseSerial, scenery.npc());
    return packet;
  }

  private static Packet buildSceneryPacket(
      int baseSerial, int playerSerial, QuestSceneDao.Scenery scenery) {
    NpcSpawnCodec.CreateNpc createNpc =
        NpcSpawnCodec.wave(
            scenery.npc(),
            scenery.action(),
            baseSerial,
            playerSerial,
            scenery.x(),
            scenery.z(),
            scenery.dx(),
            scenery.dy(),
            scenery.dz(),
            0L,
            scenery.sx(),
            scenery.sy(),
            scenery.sz());
    createNpc =
        new NpcSpawnCodec.CreateNpc(
            createNpc.npcId(),
            scenery.team(),
            createNpc.defaultActionId(),
            scenery.location(),
            createNpc.serial(),
            createNpc.masterSerial(),
            createNpc.requestSerial(),
            createNpc.ownerSerial(),
            createNpc.hp(),
            createNpc.mp(),
            createNpc.maxHp(),
            createNpc.maxMp(),
            ThreadLocalRandom.current().nextInt(),
            createNpc.level(),
            createNpc.miscIndex(),
            createNpc.position(),
            createNpc.direction(),
            createNpc.scale(),
            createNpc.flags(),
            createNpc.statusBundle(),
            createNpc.buffs());
    return new Packet(27988, NpcSpawnCodec.encode(createNpc));
  }

  public static Packet buildPopPacket(int index, int baseSerial, int playerSerial) {
    NpcSpawnCodec.CreatePopInfoNpc createPopInfoNpc =
        NpcSpawnCodec.decodeCreatePopInfoNpc(
                CombatHandler.buildCreatePopInfoNpc(index, baseSerial, playerSerial, 0L, 0L))
            .value();
    return new Packet(
        63236,
        NpcSpawnCodec.encode(
            new NpcSpawnCodec.CreatePopInfoNpc(
                createPopInfoNpc.index(),
                createPopInfoNpc.serial(),
                createPopInfoNpc.stageMasterSerial(),
                ThreadLocalRandom.current().nextInt(),
                createPopInfoNpc.miscIndex(),
                createPopInfoNpc.maxHp(),
                createPopInfoNpc.hp(),
                createPopInfoNpc.scale(),
                createPopInfoNpc.buffs(),
                createPopInfoNpc.statusBundle())));
  }

  public List<Packet> fixedNpcs(Session clientSession) {
    String currentStage = this.stage(clientSession);
    String currentSector = this.sector(clientSession);
    LinkedHashMap orderedLookup = new LinkedHashMap();

    try (Connection connection = this.context.database().open()) {
      long currentRequireSector = requireSector(connection, currentStage, currentSector);

      readSectorFixedNpcs(connection, currentRequireSector, orderedLookup);
      readQuestFixedNpcs(connection, currentRequireSector, clientSession, orderedLookup);
    } catch (SQLException sqlFailure) {
      throw new IllegalStateException("Read fixed map NPC definitions failed", sqlFailure);
    }

    ArrayList entries = new ArrayList();

    for (StageBusinessFrames.Fixed fixed2 :
        (java.lang.Iterable<StageBusinessFrames.Fixed>)
            (java.lang.Iterable<?>) (orderedLookup.values())) {
      int nextWaveSerial = clientSession.stageRoom().combat().nextWaveSerial();
      clientSession.questNpc(nextWaveSerial, fixed2.id);
      entries.add(buildFixedPacket(clientSession, fixed2, nextWaveSerial));
    }
    return List.copyOf(entries);
  }

  private static void readSectorFixedNpcs(
      Connection connection, long currentRequireSector, Map<String, Fixed> orderedLookup)
      throws SQLException {
    try (PreparedStatement findFixedNpc =
        connection.prepareStatement(
            "SELECT f.Id,f.Position,f.Direction,f.Scale FROM FixedNpc f WHERE"
                + " f._parent_table='Sector' AND CAST(f._parent_row_id AS INTEGER)=? ORDER BY"
                + " CAST(f._ordinal AS INTEGER),f.row_id")) {
      findFixedNpc.setLong(1, currentRequireSector);

      try (ResultSet rows = findFixedNpc.executeQuery()) {
        while (rows.next()) {
          StageBusinessFrames.Fixed currentFixed = fixed(rows);
          orderedLookup.put(currentFixed.id, currentFixed);
        }
      }
    }
  }

  private void readQuestFixedNpcs(
      Connection connection,
      long currentRequireSector,
      Session clientSession,
      Map<String, Fixed> orderedLookup)
      throws SQLException {
    try (PreparedStatement findFixedNpcByQuest =
        connection.prepareStatement(
            "SELECT"
                + " f.Id,f.Position,f.Direction,f.Scale,q.Visible,q.QuestId,q.QuestType,q.MinimumDifficulty"
                + " FROM FixedNpcByQuest q JOIN FixedNpc f ON f._parent_table='FixedNpcByQuest'"
                + " AND CAST(f._parent_row_id AS INTEGER)=q.row_id WHERE q._parent_table='Sector'"
                + " AND CAST(f._parent_row_id AS INTEGER)=q.row_id AND CAST(q._parent_row_id AS"
                + " INTEGER)=? ORDER BY CAST(q._ordinal AS INTEGER),f.row_id")) {
      findFixedNpcByQuest.setLong(1, currentRequireSector);
      FixedQuestSnapshot snapshot = null;
      try (ResultSet currentRows = findFixedNpcByQuest.executeQuery()) {
        while (currentRows.next()) {
          if (snapshot == null) {
            snapshot = fixedQuestSnapshot(connection, clientSession);
          }
          applyFixedQuestRow(snapshot, clientSession, currentRows, orderedLookup);
        }
      }
    }
  }

  private record FixedQuestSnapshot(
      Map<String, String> states, java.util.Set<String> history, Map<String, Integer> difficulty) {}

  private static FixedQuestSnapshot fixedQuestSnapshot(Connection connection, Session clientSession)
      throws SQLException {
    Map<String, String> cachedQuestStates = new java.util.HashMap<>();
    java.util.Set<String> cachedHistory = new java.util.HashSet<>();
    Map<String, Integer> cachedDiffWires = new java.util.HashMap<>();
    try (PreparedStatement qs =
        connection.prepareStatement(
            "SELECT quest_id, state FROM character_quest WHERE character_id=?")) {
      qs.setLong(1, (long) clientSession.characterId());
      try (ResultSet qrs = qs.executeQuery()) {
        while (qrs.next()) {
          cachedQuestStates.put(qrs.getString(1), qrs.getString(2));
        }
      }
    }
    try (PreparedStatement hs =
        connection.prepareStatement(
            "SELECT quest_id FROM character_quest_history WHERE character_id=?")) {
      hs.setLong(1, (long) clientSession.characterId());
      try (ResultSet hrs = hs.executeQuery()) {
        while (hrs.next()) {
          cachedHistory.add(hrs.getString(1));
        }
      }
    }
    try (PreparedStatement ds =
            connection.prepareStatement("SELECT name, wire_value FROM stage_difficulty_enum");
        ResultSet drs = ds.executeQuery()) {
      while (drs.next()) {
        cachedDiffWires.put(drs.getString(1), drs.getInt(2));
      }
    }
    return new FixedQuestSnapshot(cachedQuestStates, cachedHistory, cachedDiffWires);
  }

  private void applyFixedQuestRow(
      FixedQuestSnapshot snapshot,
      Session clientSession,
      ResultSet currentRows,
      Map<String, Fixed> orderedLookup)
      throws SQLException {
    if (this.fixedQuestAppliesCached(
        snapshot.difficulty(),
        snapshot.states(),
        snapshot.history(),
        clientSession,
        currentRows.getString("QuestId"),
        currentRows.getString("QuestType"),
        currentRows.getString("MinimumDifficulty"))) {
      StageBusinessFrames.Fixed localFixed = fixed(currentRows);
      String visible = currentRows.getString("Visible");
      if (visible != null && !visible.isBlank() && !Boolean.parseBoolean(visible)) {
        orderedLookup.remove(localFixed.id);
      } else {
        orderedLookup.put(localFixed.id, localFixed);
      }
    }
  }

  private Packet buildFixedPacket(Session clientSession, Fixed fixed2, int nextWaveSerial) {
    NpcSpawnCodec.CreateNpc createNpc =
        NpcSpawnCodec.wave(
            fixed2.id,
            "",
            nextWaveSerial,
            clientSession.playerSerial(),
            fixed2.position[0],
            fixed2.position[1],
            fixed2.direction[0],
            fixed2.direction[1],
            fixed2.direction[2],
            0L,
            fixed2.scale[0],
            fixed2.scale[1],
            fixed2.scale[2]);
    createNpc =
        new NpcSpawnCodec.CreateNpc(
            createNpc.npcId(),
            createNpc.teamId(),
            createNpc.defaultActionId(),
            createNpc.locationId(),
            createNpc.serial(),
            createNpc.masterSerial(),
            createNpc.requestSerial(),
            createNpc.ownerSerial(),
            createNpc.hp(),
            createNpc.mp(),
            createNpc.maxHp(),
            createNpc.maxMp(),
            ThreadLocalRandom.current().nextInt(),
            createNpc.level(),
            createNpc.miscIndex(),
            createNpc.position(),
            createNpc.direction(),
            createNpc.scale(),
            createNpc.flags(),
            createNpc.statusBundle(),
            createNpc.buffs());
    return NpcVitalSync.rewrite(
        this.context, clientSession, new Packet(27988, NpcSpawnCodec.encode(createNpc)));
  }

  private boolean fixedQuestAppliesCached(
      Map<String, Integer> diffWires,
      Map<String, String> states,
      java.util.Set<String> history,
      Session clientSession,
      String fixedQuestAppliesCachedKey,
      String inputFixedQuestAppliesCachedKey,
      String key) {
    if (key != null && !key.isBlank() && !key.equals("NONE")) {
      Integer wire = diffWires.get(key);
      if (wire == null) {
        throw new IllegalStateException("Unknown fixed-NPC difficulty");
      }

      if (clientSession.dungeonDifficulty() < wire) {
        return false;
      }
    }
    String text = states.getOrDefault(fixedQuestAppliesCachedKey, "");
    return switch (inputFixedQuestAppliesCachedKey) {
      case "QUEST_ACCEPT" -> "ACCEPTED".equals(text) || "COMPLETABLE".equals(text);
      case "QUEST_COMPLETE" -> history.contains(fixedQuestAppliesCachedKey);
      default ->
          throw new IllegalStateException(
              "Unproven fixed-NPC quest visibility rule: " + inputFixedQuestAppliesCachedKey);
    };
  }

  private boolean fixedQuestApplies(
      Connection connection,
      Session clientSession,
      String fixedQuestAppliesKey,
      String inputFixedQuestAppliesKey,
      String key)
      throws SQLException {
    if (key != null && !key.isBlank() && !key.equals("NONE")) {
      try (PreparedStatement findStageDifficultyEnum =
          connection.prepareStatement(
              "SELECT wire_value FROM stage_difficulty_enum WHERE name=?")) {
        findStageDifficultyEnum.setString(1, key);

        try (ResultSet rows = findStageDifficultyEnum.executeQuery()) {
          if (!rows.next()) {
            throw new IllegalStateException("Unknown fixed-NPC difficulty");
          }

          if (clientSession.dungeonDifficulty() < rows.getInt(1)) {
            return false;
          }
        }
      }
    }

    String stateOf =
        this.context.quests().stateOf((long) clientSession.characterId(), fixedQuestAppliesKey);

    return switch (inputFixedQuestAppliesKey) {
      case "QUEST_ACCEPT" -> "ACCEPTED".equals(stateOf) || "COMPLETABLE".equals(stateOf);
      case "QUEST_COMPLETE" ->
          this.context
              .quests()
              .completedHistory((long) clientSession.characterId())
              .contains(fixedQuestAppliesKey);
      default ->
          throw new IllegalStateException(
              "Unproven fixed-NPC quest visibility rule: " + inputFixedQuestAppliesKey);
    };
  }

  private static StageBusinessFrames.Fixed fixed(ResultSet rows) throws SQLException {
    return new StageBusinessFrames.Fixed(
        rows.getString("Id"),
        vector(rows.getString("Position"), 2),
        vector(rows.getString("Direction"), 3),
        vector(rows.getString("Scale"), 3));
  }

  private static float[] vector(String vectorKey, int vectorIndex) {
    double[] amounts = SdbSectorReader.parseVec(vectorKey);
    if (amounts != null && amounts.length == vectorIndex) {
      float[] floatArray = new float[vectorIndex];

      for (int index = 0; index < vectorIndex; index++) {
        floatArray[index] = (float) amounts[index];
        if (!Float.isFinite(floatArray[index])) {
          throw new IllegalArgumentException("Nonfinite map NPC vector");
        }
      }

      return floatArray;
    } else {
      throw new IllegalArgumentException("Invalid map NPC vector");
    }
  }

  private String stage(Session clientSession) {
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
      combatSector = this.context.stageInfos().startingSector(this.stage(clientSession));
    }

    this.requireSector(this.stage(clientSession), combatSector);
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

  private static long requireSector(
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

  private static Map<String, Object> map(Object... arguments) {
    LinkedHashMap orderedLookup = new LinkedHashMap();

    for (byte flag = 0; flag < arguments.length; flag += 2) {
      orderedLookup.put((String) arguments[flag], arguments[flag + 1]);
    }

    return orderedLookup;
  }

  private static record Fixed(String id, float[] position, float[] direction, float[] scale) {}
}
