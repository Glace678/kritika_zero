package org.jfzr.game;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import org.jfzr.data.dao.CharacterDao;
import org.jfzr.data.dao.MonsterLootDao;
import org.jfzr.feature.BackpackSender;
import org.jfzr.feature.FeatureDb;
import org.jfzr.protocol.EquipmentCodec;
import org.jfzr.protocol.GroundLootCodec;
import org.jfzr.protocol.ItemHash;
import org.jfzr.protocol.LootPositionCodec;
import org.jfzr.protocol.NpcClassifier;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.protocol.ProgressionSync;
import org.jfzr.protocol.QuestCodec;
import org.jfzr.protocol.RoleListBuilder;
import org.jfzr.protocol.SdbSectorReader;
import org.jfzr.protocol.StageSettlementCodec;
import org.jfzr.session.Session;
import org.slf4j.LoggerFactory;

public final class MonsterLootSync {
  private MonsterLootSync() {
  }

  public static void notePosition(Session var0, Packet var1) {
    if (var0 != null && !var0.villageEntry() && LootPositionCodec.supports(var1.opcode())) {
      try {
        for (LootPositionCodec.Position var3 : LootPositionCodec.read(var1.opcode(), var1.body())) {
          if (var0.questNpcId(var3.serial()) != null) {
            var0.lootPosition(var3.serial(), var3.vector());
          }
        }
      } catch (IllegalArgumentException var4) {
        LoggerFactory.getLogger(MonsterLootSync.class)
          .warn(
            "[loot-position] Ignored invalid native report op={} length={}: {}",
            new Object[]{Integer.toHexString(var1.opcode()), var1.bodyLength(), var4.getMessage()}
          );
      }
    }
  }

  public static void noteSpawn(GameContext var0, Session var1, Packet var2) {
    if (var1 != null && !var1.villageEntry() && (var2.opcode() == 63236 || var2.opcode() == 27988)) {
      try {
        if (var2.opcode() == 27988) {
          PacketReader var14 = new PacketReader(var2.body());

          for (int var15 = 0; var15 < 4; var15++) {
            QuestCodec.readString(var14);
          }

          int var16 = var14.position();
          ByteBuffer var17 = ByteBuffer.wrap(var2.body()).order(ByteOrder.LITTLE_ENDIAN);
          var1.lootPosition(var17.getInt(var16), new float[]{var17.getFloat(var16 + 52), height(var0, var1), var17.getFloat(var16 + 56)});
        } else {
          PacketReader var3 = new PacketReader(var2.body());
          int var4 = (int)var3.u32();
          int var5 = (int)var3.u32();

          try (Connection var6 = var0.database().open()) {
            List<SdbSectorReader.Pop> var7 = SdbSectorReader.popInfos(var6, SdbSectorReader.sectorRowId(var6, var1.currentStage(), var1.combatSector()));
            SdbSectorReader.Pop var8 = var7.stream().filter(var1x -> var1x.ordinal() == var4).findFirst().orElse(null);
            String var9 = var8 == null ? null : var8.position();
            if (var9 == null) {
              SdbSectorReader.WaveEntry var10 = SdbSectorReader.waveGroups(var6, var1.currentStage(), var1.combatSector())
                .stream()
                .flatMap(var0x -> var0x.entries().stream())
                .filter(var1x -> var1x.registryIndex() == var4)
                .findFirst()
                .orElse(null);
              if (var10 == null) {
                return;
              }

              var9 = var10.position();
              var1.questNpc(var5, var10.npcId());
            }

            double[] var18 = SdbSectorReader.parseVec(var9);
            if (var18 != null && var18.length == 2) {
              var1.lootPosition(var5, new float[]{(float)var18[0], height(var0, var1), (float)var18[1]});
            }

            return;
          }
        }
      } catch (Exception var13) {
        LoggerFactory.getLogger(MonsterLootSync.class).warn("[loot] Missing actor geometry serial/scene: {}", var13.toString());
      }
    }
  }

  public static void drain(GameContext var0, Session var1) {
    List var2 = var1.takeLootDeaths();
    if (!var1.villageEntry() && var1.characterId() > 0 && var1.dungeonRunId() != null) {
      MonsterLootDao var3 = new MonsterLootDao(var0.database());

      for (int var5 : (java.lang.Iterable<Integer>)(java.lang.Iterable<?>)(var2)) {
        String var6 = var1.questNpcId(var5);
        if (NpcClassifier.kindOf(var6) == NpcClassifier.Kind.HOSTILE && !var1.isTrialMentor(var5)) {
          float[] var7 = var1.lootPosition(var5);
          if (var7 == null) {
            LoggerFactory.getLogger(MonsterLootSync.class).warn("[loot] No verified position for dead actor {} {}", var5, var6);
          } else {
            try {
              List var8 = var3.death(
                (long)var1.characterId(),
                var1.dungeonRunId(),
                var1.currentStage(),
                var0.stageLicenses().difficulty(var1.dungeonDifficulty()),
                var1.combatSector(),
                var5,
                var6,
                var7[0],
                var7[1],
                var7[2]
              );
              emit(var0, var1, var8);
              LoggerFactory.getLogger(MonsterLootSync.class)
                .info(
                  "[loot] CN death run={} sector={} npc={} serial={} drops={}", new Object[]{var1.dungeonRunId(), var1.combatSector(), var6, var5, var8.size()}
                );
            } catch (Exception var9) {
              LoggerFactory.getLogger(MonsterLootSync.class)
                .error("[loot] CN drop configuration failed stage={} npc={}", new Object[]{var1.currentStage(), var6, var9});
              var0.sendPacket(
                var1,
                new Packet(
                  3695,
                  RoleListBuilder.wstr(
                    "\u5f53\u524d\u602a\u7269\u6389\u843d\u914d\u7f6e\u4e0d\u5b8c\u6574\uff0c\u8bf7\u8054\u7cfb\u7ba1\u7406\u5458\u6838\u5bf9\u4e2d\u56fd\u7248\u6389\u843d\u8868"
                  )
                )
              );
            }
          }
        }
      }
    }
  }

  public static void restore(GameContext var0, Session var1) {
    if (var1.characterId() > 0 && !var1.villageEntry() && var1.dungeonRunId() != null) {
      emit(var0, var1, new MonsterLootDao(var0.database()).ground((long)var1.characterId(), var1.dungeonRunId(), var1.combatSector()));
    }
  }

  private static void emit(GameContext var0, Session var1, List<MonsterLootDao.Ground> var2) {
    List<MonsterLootDao.Ground> var3 = var2.stream().filter(var1x -> !var1.lootActorSent(var1x.serial())).toList();
    if (!var3.isEmpty()) {
      var0.sendPacket(var1, new Packet(30112, GroundLootCodec.drops(var3.stream().map(var2x -> wire(var0, var1, var2x)).toList())));
      var3.forEach(var1x -> var1.markLootActorSent(var1x.serial()));
    }
  }

  public static void pickup(GameContext var0, Session var1, byte[] var2) {
    int var3;
    try {
      var3 = GroundLootCodec.request(var2);
    } catch (IllegalArgumentException var7) {
      return;
    }

    if (var1.characterId() > 0 && !var1.villageEntry() && var1.dungeonRunId() != null) {
      if (var1.combatPlayerHp() == 0.0) {
        var0.sendPacket(var1, new Packet(51373, GroundLootCodec.result(var3, 1)));
      } else {
        MonsterLootDao.Claim var4 = new MonsterLootDao(var0.database()).claim((long)var1.characterId(), var1.dungeonRunId(), var1.combatSector(), var3);

        for (FeatureDb.InventoryChange var6 : var4.changes()) {
          var0.sendPacket(var1, new Packet(60812, BackpackSender.buildAcquired(var6)));
        }

        if (var4.afterGold() != var4.beforeGold()) {
          CharacterDao.Character var8 = var0.characters().findById((long)var1.characterId());
          var0.sendRaw(var1, new Packet(9317, ProgressionSync.playerInfo(var8.name(), 3, var4.afterGold(), var4.beforeGold(), 1)));
        }

        var0.sendPacket(var1, new Packet(51373, GroundLootCodec.result(var3, var4.result())));
        if (var4.result() == 0) {
          var0.sendPacket(var1, new Packet(63424, GroundLootCodec.remove(var3)));
        }

        LoggerFactory.getLogger(MonsterLootSync.class)
          .info("[loot] pickup character={} serial={} result={} replay={}", new Object[]{var1.characterId(), var3, var4.result(), var4.replay()});
      }
    } else {
      var0.sendPacket(var1, new Packet(51373, GroundLootCodec.result(var3, 2)));
    }
  }

  private static GroundLootCodec.Drop wire(GameContext var0, Session var1, MonsterLootDao.Ground var2) {
    MonsterLootDao.Item var3 = var2.item();
    TreeMap var4 = new TreeMap();
    var3.status().forEach((var1x, var2x) -> var4.put(var1x, var2x.floatValue()));
    float var5 = 0.0F;

    try (
      Connection var6 = var0.database().open();
      PreparedStatement var7 = var6.prepareStatement("SELECT EquipInfo_MaxDurability FROM ItemInfo WHERE Id=? ORDER BY row_id LIMIT 1");
    ) {
      var7.setString(1, var3.id());

      try (ResultSet var8 = var7.executeQuery()) {
        if (var8.next()) {
          var5 = var8.getFloat(1);
        }
      }
    } catch (Exception var17) {
      throw new IllegalStateException("Read ground item durability failed", var17);
    }

    EquipmentCodec.Weapon var18 = new EquipmentCodec.Weapon(
      ItemHash.of(var3.id()), (long)var2.serial(), var3.count(), var3.grade(), var5, var5, var3.enhanceLevel(), var4, Map.of()
    );
    return new GroundLootCodec.Drop(
      var2.serial(), var2.x(), var2.y(), var2.z(), 0.0F, 0.0F, 1.0F, var1.playerSerial(), var2.rank(), StageSettlementCodec.item(var18, var3.gold())
    );
  }

  private static float height(GameContext var0, Session var1) throws Exception {
    float var6;
    try (
      Connection var2 = var0.database().open();
      PreparedStatement var3 = var2.prepareStatement("SELECT SectorCenterPosition FROM Sector WHERE row_id=?");
    ) {
      var3.setLong(1, SdbSectorReader.sectorRowId(var2, var1.currentStage(), var1.combatSector()));

      try (ResultSet var4 = var3.executeQuery()) {
        if (!var4.next()) {
          throw new IllegalArgumentException("Missing sector geometry");
        }

        double[] var5 = SdbSectorReader.parseVec(var4.getString(1));
        if (var5 == null || var5.length != 3) {
          throw new IllegalArgumentException("Missing sector height");
        }

        var6 = (float)var5[1];
      }
    }

    return var6;
  }
}
