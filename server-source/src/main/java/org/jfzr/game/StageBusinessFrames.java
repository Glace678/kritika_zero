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

  public StageBusinessFrames(GameContext var1) {
    this.context = Objects.requireNonNull(var1);
  }

  private void bindCombat(Session s,int stageLevel) {
    if(s.villageEntry() || s.characterId()<=0)return;
    var role=context.characters().findById((long)s.characterId());
    if(role==null)return;
    s.stageRoom().combat().bindCombat(context.database(),java.nio.file.Path.of(context.config().effectiveResourceRoot()),
        s,stageLevel,role.level(),context.stageLicenses().difficulty(s.dungeonDifficulty()));
  }
  public Packet start(Session var1) {
    return this.start(var1, false);
  }

  public Packet start(Session var1, boolean var2) {
    return this.start(var1, var2, false, 0, 0);
  }

  public Packet start(Session var1, StartStagePacket.Result var2) {
    if (var2 != null && var2.handle() == ItemHash.of(this.stage(var1))) {
      return this.start(var1, var2.restart(), var2.intrusionItem(), var2.parallelMazeStep(), var2.affixLevel());
    } else {
      throw new IllegalArgumentException("Start request does not match the selected stage");
    }
  }

  private Packet start(Session var1, boolean var2, boolean var3, int var4, int var5) {
    String var6 = this.stage(var1);
    String var7 = this.sector(var1);

    try {
      Packet var13;
      try (
        Connection var8 = this.context.database().open();
        PreparedStatement var9 = var8.prepareStatement("SELECT RandomSector_Enable,IsStageLevelByPlayer FROM StageInfo WHERE Id=? ORDER BY row_id LIMIT 1");
      ) {
        var9.setString(1, var6);

        try (ResultSet var10 = var9.executeQuery()) {
          if (!var10.next()) {
            throw new IllegalArgumentException("Unknown configured stage: " + var6);
          }

          if (Boolean.parseBoolean(var10.getString(1))) {
            throw new IllegalStateException("Random-sector stage requires an explicit persisted route plan: " + var6);
          }

          int var11 = this.context.stageInfos().stageLevel(var6);
          if (Boolean.parseBoolean(var10.getString(2))) {
            CharacterDao.Character var12 = this.context.characters().findById((long)var1.characterId());
            if (var12 == null) {
              throw new IllegalStateException("Stage level requires a selected character");
            }

            var11 = var12.level();
          }

          bindCombat(var1,var11);
          if (var2) {
            // GameHandler already opened a new run, cleared room HP/deaths and selected the
            // starting sector. Clear repeats and delayed gate/loot state that used to survive.
            var1.clearedSectors().clear(); var1.clearWaveAckCounts(); var1.monsterDeathOpenedDoor(false); var1.pendingSectorName(null);
            var1.pendingLoadEndBody(null); var1.changeSectorLoadEndSent(false);
          }
          Map var21 = map(
            "StageHash",
            Integer.toUnsignedLong(ItemHash.of(var6)),
            "SectorId",
            var7,
            "Difficulty",
            (long)var1.dungeonDifficulty(),
            "TimeStamp",
            timestamp(),
            "IsRestart",
            var2 ? 1L : 0L,
            "SelectedRouteIndex",
            0L,
            "IntrusionType",
            0L,
            "UsingIntrusionItem",
            var3 ? 1L : 0L,
            "SpecialType",
            0L,
            "ChangeStageLevel",
            (long)var11,
            "AffixLevel",
            (long)var5,
            "WeekDay",
            (long)(LocalDate.now(ZoneOffset.ofHours(8)).getDayOfWeek().getValue() % 7),
            "AddStatusByQuest",
            List.of(),
            "RandomSectorIds",
            List.of(),
            "RandomSelectedRoles",
            List.of(),
            "ParallelMazeStep",
            (long)var4
          );
          var13 = new Packet(36249, StageLifecycleNativeCodec.encode(36249, var21));
        }
      }

      return var13;
    } catch (SQLException var20) {
      throw new IllegalStateException("Read stage-start business fields failed", var20);
    }
  }

  public List<Packet> entryData(Session var1) {
    return List.of(this.start(var1), this.miscs(var1), this.clock());
  }

  public List<Packet> entryData(Session var1, StartStagePacket.Result var2) {
    return List.of(this.start(var1, var2), this.miscs(var1), this.clock());
  }

  public Packet changeSector(Session var1, StageInfoDao.Destination var2) {
    if (!this.stage(var1).equals(var2.stageId())) {
      throw new IllegalArgumentException("Sector transfer belongs to another stage");
    } else {
      float[] var3 = this.context.stageInfos().spawn(var2);
      return NativeScalarCodec.encode(
        39432,
        Map.of(
          "SectorId",
          var2.sectorId(),
          "TimeStamp",
          timestamp(),
          "ActorSerial",
          Integer.toUnsignedLong(var1.playerSerial()),
          "Position",
          List.<Float>of(var3[0], var3[1], var3[2]),
          "StageHashByParallelMaze",
          0L
        )
      );
    }
  }

  public Packet joinVillage(Session var1, String var2, String var3, boolean var4, boolean var5, boolean var6) {
    this.requireSector(var2, var3);

    try (
      Connection var7 = this.context.database().open();
      PreparedStatement var8 = var7.prepareStatement("SELECT StageType FROM StageInfo WHERE Id=? ORDER BY row_id LIMIT 1");
    ) {
      var8.setString(1, var2);

      try (ResultSet var9 = var8.executeQuery()) {
        if (!var9.next() || !"VILLAGE".equals(var9.getString(1)) && (!var4 || !"STAGE".equals(var9.getString(1)))) {
          throw new IllegalArgumentException("JoinVillage target is not a configured town or verified first-play tutorial route");
        }
      }
    } catch (SQLException var18) {
      throw new IllegalStateException("Read village type failed", var18);
    }

    return NativeScalarCodec.encode(
      42021, Map.of("IsFirstPlay", var4, "SwitchChannelInVillage", var5, "VillageId", var2, "SectorId", var3, "TimeStamp", timestamp(), "IsReload", var6)
    );
  }

  public Packet clock() {
    long var1 = ChronoUnit.MICROS.between(EPOCH, LocalDateTime.now(ZoneOffset.UTC));
    return NativeScalarCodec.encode(60229, Map.of("ServerTime", var1));
  }

  public Packet miscs(Session var1) {
    return new Packet(7263, QuestStateNativeCodec.encode(7263, Map.of("Miscs", List.of())));
  }

  public Packet loadEnd(Session var1) {
    int var2 = 0;

    try (
      Connection var3 = this.context.database().open();
      PreparedStatement var4 = var3.prepareStatement("SELECT MaxDailyPlayCount FROM StageInfo WHERE Id=? ORDER BY row_id LIMIT 1");
    ) {
      var4.setString(1, this.stage(var1));

      try (ResultSet var5 = var4.executeQuery()) {
        if (!var5.next()) {
          throw new IllegalArgumentException("Unknown load-end stage");
        }

        String var6 = var5.getString(1);
        if (var6 != null && !var6.isBlank()) {
          var2 = Integer.parseInt(var6);
        }
      }
    } catch (SQLException var14) {
      throw new IllegalStateException("Read load-end counters failed", var14);
    }

    return new Packet(
      40805,
      StageLifecycleNativeCodec.encode(
        40805,
        Map.of("LoadEndInfos", map("UsedFatigutTicket", 0L, "UsedStagePlayCountTicket", 0L, "StagePlayCount", (long)var2, "UsedStagePlayCountTicketId", ""))
      )
    );
  }

  public List<Packet> questTail(Session var1) {
    if (var1.characterId() <= 0) {
      return List.of();
    } else {
      QuestDao.Snapshot var2 = this.context.quests().snapshot((long)var1.characterId());
      String var3 = var2.completed().stream().anyMatch(var1x -> var1x.questId().equals(var2.mainQuestId())) ? var2.mainQuestId() : "";
      ArrayList var4 = new ArrayList();

      for (QuestDao.Completed var6 : var2.completed()) {
        long var7 = ChronoUnit.MICROS.between(EPOCH, LocalDateTime.ofInstant(var6.completedAt(), ZoneOffset.UTC));
        var4.add(map("Key", var6.questId(), "Value", map("Count", 1L, "CompletedTime", var7, "OidQuestComplete", 0L)));
      }

      return List.of(
        NativeScalarCodec.encode(38903, Map.of("LastMainQuestId", var3)),
        NativeScalarCodec.encode(56143, Map.of("IsAcceptable", this.suddenAvailable(var1))),
        new Packet(5389, QuestStateNativeCodec.encode(5389, Map.of("CompletedQuests", var4)))
      );
    }
  }

  private boolean suddenAvailable(Session var1) {
    try {
      boolean var5;
      try (
        Connection var2 = this.context.database().open();
        PreparedStatement var3 = var2.prepareStatement(
          "SELECT 1 FROM character_quest q JOIN Quest d ON d.Id=q.quest_id WHERE q.character_id=? AND q.state='AVAILABLE' AND d.Category='SUDDEN' AND (COALESCE(d.StageIds,'')='' OR instr('|'||d.StageIds||'|','|'||?||'|')>0) LIMIT 1"
        );
      ) {
        var3.setInt(1, var1.characterId());
        var3.setString(2, this.stage(var1));

        try (ResultSet var4 = var3.executeQuery()) {
          var5 = var4.next();
        }
      }

      return var5;
    } catch (SQLException var13) {
      throw new IllegalStateException("Read persisted sudden-quest offers failed", var13);
    }
  }

  public List<Packet> baseNpcs(Session var1) {
    String var2 = this.stage(var1);
    String var3 = this.sector(var1);
    ArrayList var4 = new ArrayList();
    // First-play auto-entry may synthesize the first sector without a start request.
    bindCombat(var1,this.context.stageInfos().stageLevel(var2));
    try {
      List var19;
      try (Connection var5 = this.context.database().open()) {
        List<SdbSectorReader.Pop> var6 = SdbSectorReader.popInfos(var5, requireSector(var5, var2, var3));
        var1.baseNpcIds(var6.stream().map(SdbSectorReader.Pop::npcId).toList());
        var1.combatBossSector(this.context.stageInfos().bossSector(var2, var3));
        int var7 = var1.playerSerial();
        if (var7 == 0) {
          throw new IllegalStateException("Base NPCs require the current player serial");
        }

        QuestSceneDao var8 = new QuestSceneDao(this.context.database());
        CharacterPromotionDao var9 = new CharacterPromotionDao(this.context.database());

        for (int var10 = 0; var10 < var6.size(); var10++) {
          SdbSectorReader.Pop var11 = (SdbSectorReader.Pop)var6.get(var10);
          if (var11.ordinal() != var10) {
            throw new IllegalStateException("Non-contiguous native PopInfo indices: " + var2 + "/" + var3);
          }

          int var12 = var1.stageRoom().combat().baseSerial(var10);
          QuestSceneDao.Scenery var14 = var8.scenery((long)var1.characterId(), var2, var3, var10, var1.dungeonDifficulty());
          Packet var13;
          if (var14 != null) {
            NpcSpawnCodec.CreateNpc var15 = NpcSpawnCodec.wave(
              var14.npc(), var14.action(), var12, var7, var14.x(), var14.z(), var14.dx(), var14.dy(), var14.dz(), 270L, var14.sx(), var14.sy(), var14.sz()
            );
            var15 = new NpcSpawnCodec.CreateNpc(
              var15.npcId(),
              var14.team(),
              var15.defaultActionId(),
              var14.location(),
              var15.serial(),
              var15.masterSerial(),
              var15.requestSerial(),
              var15.ownerSerial(),
              var15.hp(),
              var15.mp(),
              var15.maxHp(),
              var15.maxMp(),
              ThreadLocalRandom.current().nextInt(),
              var15.level(),
              var15.miscIndex(),
              var15.position(),
              var15.direction(),
              var15.scale(),
              var15.flags(),
              var15.statusBundle(),
              var15.buffs()
            );
            var13 = new Packet(27988, NpcSpawnCodec.encode(var15));
            var1.questNpc(var12, var14.npc());
          } else {
            NpcSpawnCodec.CreatePopInfoNpc var21 = NpcSpawnCodec.decodeCreatePopInfoNpc(CombatHandler.buildCreatePopInfoNpc(var10, var12, var7, 270L, 270L))
              .value();
            var13 = new Packet(
              63236,
              NpcSpawnCodec.encode(
                new NpcSpawnCodec.CreatePopInfoNpc(
                  var21.index(),
                  var21.serial(),
                  var21.stageMasterSerial(),
                  ThreadLocalRandom.current().nextInt(),
                  var21.miscIndex(),
                  var21.maxHp(),
                  var21.hp(),
                  var21.scale(),
                  var21.buffs(),
                  var21.statusBundle()
                )
              )
            );
          }

          if (var9.mentor(var2, var11.npcId())) {
            var1.trialMentor(var12);
          }

          var4.add(NpcVitalSync.rewrite(this.context, var1, var13));
        }

        var19 = List.copyOf(var4);
      }

      return var19;
    } catch (SQLException var18) {
      throw new IllegalStateException("Read stage base NPCs failed", var18);
    }
  }

  public List<Packet> fixedNpcs(Session var1) {
    String var2 = this.stage(var1);
    String var3 = this.sector(var1);
    LinkedHashMap var4 = new LinkedHashMap();

    try (Connection var5 = this.context.database().open()) {
      long var6 = requireSector(var5, var2, var3);

      try (PreparedStatement var8 = var5.prepareStatement(
          "SELECT f.Id,f.Position,f.Direction,f.Scale FROM FixedNpc f WHERE f._parent_table='Sector' AND CAST(f._parent_row_id AS INTEGER)=? ORDER BY CAST(f._ordinal AS INTEGER),f.row_id"
        )) {
        var8.setLong(1, var6);

        try (ResultSet var9 = var8.executeQuery()) {
          while (var9.next()) {
            StageBusinessFrames.Fixed var10 = fixed(var9);
            var4.put(var10.id, var10);
          }
        }
      }

      try (PreparedStatement var25 = var5.prepareStatement(
          "SELECT f.Id,f.Position,f.Direction,f.Scale,q.Visible,q.QuestId,q.QuestType,q.MinimumDifficulty FROM FixedNpcByQuest q JOIN FixedNpc f ON f._parent_table='FixedNpcByQuest' AND CAST(f._parent_row_id AS INTEGER)=q.row_id WHERE q._parent_table='Sector' AND CAST(f._parent_row_id AS INTEGER)=q.row_id AND CAST(q._parent_row_id AS INTEGER)=? ORDER BY CAST(q._ordinal AS INTEGER),f.row_id"
        )) {
        var25.setLong(1, var6);
        Map<String, String> cachedQuestStates = null;
        java.util.Set<String> cachedHistory = null;
        Map<String, Integer> cachedDiffWires = null;

        try (ResultSet var27 = var25.executeQuery()) {
          while (var27.next()) {
            if (cachedQuestStates == null) {
              cachedQuestStates = new java.util.HashMap<>();
              cachedHistory = new java.util.HashSet<>();
              cachedDiffWires = new java.util.HashMap<>();
              try (PreparedStatement qs = var5.prepareStatement("SELECT quest_id, state FROM character_quest WHERE character_id=?")) {
                qs.setLong(1, (long)var1.characterId());
                try (ResultSet qrs = qs.executeQuery()) {
                  while (qrs.next()) cachedQuestStates.put(qrs.getString(1), qrs.getString(2));
                }
              }
              try (PreparedStatement hs = var5.prepareStatement("SELECT quest_id FROM character_quest_history WHERE character_id=?")) {
                hs.setLong(1, (long)var1.characterId());
                try (ResultSet hrs = hs.executeQuery()) {
                  while (hrs.next()) cachedHistory.add(hrs.getString(1));
                }
              }
              try (PreparedStatement ds = var5.prepareStatement("SELECT name, wire_value FROM stage_difficulty_enum");
                   ResultSet drs = ds.executeQuery()) {
                while (drs.next()) cachedDiffWires.put(drs.getString(1), drs.getInt(2));
              }
            }
            if (this.fixedQuestAppliesCached(cachedDiffWires, cachedQuestStates, cachedHistory, var1, var27.getString("QuestId"), var27.getString("QuestType"), var27.getString("MinimumDifficulty"))) {
              StageBusinessFrames.Fixed var30 = fixed(var27);
              String var11 = var27.getString("Visible");
              if (var11 != null && !var11.isBlank() && !Boolean.parseBoolean(var11)) {
                var4.remove(var30.id);
              } else {
                var4.put(var30.id, var30);
              }
            }
          }
        }
      }
    } catch (SQLException var22) {
      throw new IllegalStateException("Read fixed map NPC definitions failed", var22);
    }

    ArrayList var23 = new ArrayList();

    for (StageBusinessFrames.Fixed var7 : (java.lang.Iterable<StageBusinessFrames.Fixed>)(java.lang.Iterable<?>)(var4.values())) {
      int var26 = var1.stageRoom().combat().nextWaveSerial();
      var1.questNpc(var26, var7.id);
      NpcSpawnCodec.CreateNpc var28 = NpcSpawnCodec.wave(
        var7.id,
        "",
        var26,
        var1.playerSerial(),
        var7.position[0],
        var7.position[1],
        var7.direction[0],
        var7.direction[1],
        var7.direction[2],
        0L,
        var7.scale[0],
        var7.scale[1],
        var7.scale[2]
      );
      var28 = new NpcSpawnCodec.CreateNpc(
        var28.npcId(),
        var28.teamId(),
        var28.defaultActionId(),
        var28.locationId(),
        var28.serial(),
        var28.masterSerial(),
        var28.requestSerial(),
        var28.ownerSerial(),
        var28.hp(),
        var28.mp(),
        var28.maxHp(),
        var28.maxMp(),
        ThreadLocalRandom.current().nextInt(),
        var28.level(),
        var28.miscIndex(),
        var28.position(),
        var28.direction(),
        var28.scale(),
        var28.flags(),
        var28.statusBundle(),
        var28.buffs()
      );
      var23.add(NpcVitalSync.rewrite(this.context, var1, new Packet(27988, NpcSpawnCodec.encode(var28))));
    }

    return List.copyOf(var23);
  }

  private boolean fixedQuestAppliesCached(Map<String, Integer> diffWires, Map<String, String> states, java.util.Set<String> history, Session var2, String var3, String var4, String var5) {
    if (var5 != null && !var5.isBlank() && !var5.equals("NONE")) {
      Integer wire = diffWires.get(var5);
      if (wire == null) throw new IllegalStateException("Unknown fixed-NPC difficulty");
      if (var2.dungeonDifficulty() < wire) return false;
    }
    String var14 = states.getOrDefault(var3, "");
    return switch (var4) {
      case "QUEST_ACCEPT" -> "ACCEPTED".equals(var14) || "COMPLETABLE".equals(var14);
      case "QUEST_COMPLETE" -> history.contains(var3);
      default -> throw new IllegalStateException("Unproven fixed-NPC quest visibility rule: " + var4);
    };
  }

  private boolean fixedQuestApplies(Connection var1, Session var2, String var3, String var4, String var5) throws SQLException {
    if (var5 != null && !var5.isBlank() && !var5.equals("NONE")) {
      try (PreparedStatement var6 = var1.prepareStatement("SELECT wire_value FROM stage_difficulty_enum WHERE name=?")) {
        var6.setString(1, var5);

        try (ResultSet var7 = var6.executeQuery()) {
          if (!var7.next()) {
            throw new IllegalStateException("Unknown fixed-NPC difficulty");
          }

          if (var2.dungeonDifficulty() < var7.getInt(1)) {
            return false;
          }
        }
      }
    }

    String var14 = this.context.quests().stateOf((long)var2.characterId(), var3);

    return switch (var4) {
      case "QUEST_ACCEPT" -> "ACCEPTED".equals(var14) || "COMPLETABLE".equals(var14);
      case "QUEST_COMPLETE" -> this.context.quests().completedHistory((long)var2.characterId()).contains(var3);
      default -> throw new IllegalStateException("Unproven fixed-NPC quest visibility rule: " + var4);
    };
  }

  private static StageBusinessFrames.Fixed fixed(ResultSet var0) throws SQLException {
    return new StageBusinessFrames.Fixed(
      var0.getString("Id"), vector(var0.getString("Position"), 2), vector(var0.getString("Direction"), 3), vector(var0.getString("Scale"), 3)
    );
  }

  private static float[] vector(String var0, int var1) {
    double[] var2 = SdbSectorReader.parseVec(var0);
    if (var2 != null && var2.length == var1) {
      float[] var3 = new float[var1];

      for (int var4 = 0; var4 < var1; var4++) {
        var3[var4] = (float)var2[var4];
        if (!Float.isFinite(var3[var4])) {
          throw new IllegalArgumentException("Nonfinite map NPC vector");
        }
      }

      return var3;
    } else {
      throw new IllegalArgumentException("Invalid map NPC vector");
    }
  }

  private String stage(Session var1) {
    if (var1 != null && var1.currentStage() != null && !var1.currentStage().isBlank()) {
      return var1.currentStage();
    } else {
      throw new IllegalArgumentException("Stage session is not selected");
    }
  }

  private String sector(Session var1) {
    String var2 = var1.combatSector();
    if (var2 == null || var2.isBlank()) {
      var2 = this.context.stageInfos().startingSector(this.stage(var1));
    }

    this.requireSector(this.stage(var1), var2);
    return var2;
  }

  private void requireSector(String var1, String var2) {
    try {
      try (Connection var3 = this.context.database().open()) {
        requireSector(var3, var1, var2);
      }
    } catch (SQLException var8) {
      throw new IllegalStateException("Read stage sector failed", var8);
    }
  }

  private static long requireSector(Connection var0, String var1, String var2) {
    long var3 = SdbSectorReader.sectorRowId(var0, var1, var2);
    if (var3 < 0L) {
      throw new IllegalArgumentException("Unknown stage sector: " + var1 + "/" + var2);
    } else {
      return var3;
    }
  }

  private static long timestamp() {
    return System.currentTimeMillis() & 4294967295L;
  }

  private static Map<String, Object> map(Object... var0) {
    LinkedHashMap var1 = new LinkedHashMap();

    for (byte var2 = 0; var2 < var0.length; var2 += 2) {
      var1.put((String)var0[var2], var0[var2 + 1]);
    }

    return var1;
  }

  private static record Fixed(String id, float[] position, float[] direction, float[] scale) {
  }
}
