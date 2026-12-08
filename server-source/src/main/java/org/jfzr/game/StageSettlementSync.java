package org.jfzr.game;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.TreeMap;
import java.util.UUID;
import org.jfzr.data.dao.CharacterDao;
import org.jfzr.data.dao.EquipmentDao;
import org.jfzr.data.dao.StageSettlementDao;
import org.jfzr.feature.BackpackSender;
import org.jfzr.feature.FeatureDb;
import org.jfzr.protocol.EquipmentCodec;
import org.jfzr.protocol.ItemHash;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.ProgressionSync;
import org.jfzr.protocol.RoleListBuilder;
import org.jfzr.protocol.StageSettlementCodec;
import org.jfzr.session.Session;
import org.slf4j.LoggerFactory;

public final class StageSettlementSync {
  private final GameContext context;
  private final StageSettlementDao rewards;
  private final FeatureDb inventory;
  private final org.jfzr.balance.RunMetrics.Weights scoreWeights;

  public StageSettlementSync(GameContext var1) {
    this.context = var1;
    this.scoreWeights=var1.database().solo().enabled()?org.jfzr.balance.RunMetrics.Weights.load(java.nio.file.Path.of(var1.config().effectiveResourceRoot())):null;
    this.rewards = new StageSettlementDao(var1.database());
    this.inventory = new FeatureDb(var1.database());
  }

  public void open(Session var1) {
    if (this.scene(var1) && var1.stageRoom().combat().isBossSector(var1) && var1.stageRoom().combat().settlementDone()) {
      if (var1.dungeonRunId() == null || var1.dungeonRunId().isBlank()) {
        var1.dungeonRunId(UUID.randomUUID().toString());
      }

      StageSettlementDao.Run var2 = this.rewards.find((long)var1.characterId(), var1.dungeonRunId());
      org.jfzr.balance.RunMetrics.Snapshot persisted = this.rewards.findPerformance((long)var1.characterId(), var1.dungeonRunId());
      var metrics = persisted != null ? persisted : (this.scoreWeights==null?null:var1.stageRoom().metrics().snapshot(this.scoreWeights,
        var1.dungeonRunStartedAtMillis()>0?Math.max(0L,System.currentTimeMillis()-var1.dungeonRunStartedAtMillis()):0L,
        org.jfzr.balance.SoloLootPolicy.difficulty(this.context.stageLicenses().difficulty(var1.dungeonDifficulty()))));
      String var3 = var2 == null ? (metrics==null?this.rewards.defaultRank():metrics.nativeRank()) : var2.rank();

      StageSettlementDao.Run var4;
      try {
        var4 = this.rewards
          .prepare(
            (long)var1.characterId(), var1.dungeonRunId(), var1.currentStage(), this.context.stageLicenses().difficulty(var1.dungeonDifficulty()), var3, 4, metrics
          );
      } catch (IllegalStateException var10) {
        LoggerFactory.getLogger(StageSettlementSync.class)
          .warn(
            "[settlement] configured rewards unavailable for stage={} difficulty={}: {}",
            new Object[]{var1.currentStage(), var1.dungeonDifficulty(), var10.getMessage()}
          );
        this.context
          .sendPacket(
            var1,
            new Packet(
              3695,
              RoleListBuilder.wstr(
                "\u5f53\u524d\u526f\u672c\u5956\u52b1\u914d\u7f6e\u4e0d\u5b8c\u6574\uff0c\u8bf7\u8054\u7cfb\u7ba1\u7406\u5458\u6838\u5bf9\u5956\u52b1\u8868"
              )
            )
          );
        return;
      }

      var committed = this.rewards.findPerformance((long)var1.characterId(), var1.dungeonRunId());
      if (committed != null) {
        metrics = committed;
      }

      CharacterDao.Character var5 = this.context.characters().findById((long)var1.characterId());
      long var6 = metrics==null?0:metrics.score();
      List var8 = Collections.nCopies(17, 0L);
      if (this.context.stageLicenses().recordClear((long)var1.characterId(), var1.dungeonRunId(), var1.currentStage(), var4.difficulty())) {
        StageLicenseSync.publish(this.context, var1);
      }
      org.jfzr.feature.DailyMissionSync.stageCleared(this.context, var1, var1.currentStage(), var1.dungeonRunId());

      float var9 = var1.dungeonRunStartedAtMillis() > 0L
        ? Math.max(0.0F, (float)(System.currentTimeMillis() - var1.dungeonRunStartedAtMillis()) / 1000.0F)
        : 0.0F;
      this.context
        .sendPacket(
          var1,
          new Packet(
            StageSettlementCodec.CLEAR,
            StageSettlementCodec.clear(
              new StageSettlementCodec.Clear(var9, var9, var6, 0L, (float)var6, 0.0F, metrics==null?0L:metrics.kills(), metrics==null?0L:metrics.hitsTaken(), metrics==null?0L:metrics.deaths(), metrics!=null&&metrics.kills()>0&&metrics.hitsTaken()==0, var3, "", var5.name(), var8, "", 0L, false)
            )
          )
        );
      LoggerFactory.getLogger(StageSettlementSync.class)
        .info(
          "[settlement] prepared character={} run={} stage={} difficulty={} rank={} rewards={}",
          new Object[]{var5.id(), var4.runId(), var4.stageId(), var4.difficulty(), var3, var4.rewardCount()}
        );
    }
  }

  public void claim(Session var1, byte[] var2) {
    if (this.scene(var1) && var1.dungeonRunId() != null && !var1.dungeonRunId().isBlank()) {
      int var3;
      try {
        var3 = StageSettlementCodec.readIndex(var2);
      } catch (IllegalArgumentException var28) {
        return;
      }

      StageSettlementDao.Run var4 = this.rewards.find((long)var1.characterId(), var1.dungeonRunId());
      if (var4 != null
        && var4.stageId().equals(var1.currentStage())
        && var4.difficulty().equals(this.context.stageLicenses().difficulty(var1.dungeonDifficulty()))) {
        StageSettlementDao.Claim var5 = this.rewards.claim((long)var1.characterId(), var1.dungeonRunId(), var3);
        if (!var5.ok()) {
          if (var5.code().equals("INVENTORY_FULL")) {
            this.context
              .sendPacket(
                var1,
                new Packet(
                  3695,
                  RoleListBuilder.wstr("\u80cc\u5305\u7a7a\u95f4\u4e0d\u8db3\uff0c\u8bf7\u6e05\u7406\u80cc\u5305\u540e\u91cd\u65b0\u9009\u62e9\u5956\u52b1")
                )
              );
          }
        } else {
          byte[] var6 = this.rewards.receipt((long)var1.characterId(), var1.dungeonRunId(), var3);
          if (var5.replay() && var6 != null) {
            this.context.sendPacket(var1, new Packet(StageSettlementCodec.REWARD, var6));
            StageServiceNpcSync.publish(this.context, var1);
          } else {
            for (FeatureDb.InventoryChange var8 : var5.changes()) {
              this.context.sendPacket(var1, new Packet(60812, BackpackSender.buildAcquired(var8)));
            }

            CharacterDao.Character var33 = this.context.characters().findById((long)var1.characterId());
            if(var5.progression()!=null && var5.progression().amount()>0) ProgressionSync.publish(this.context,var1,var5.progression());
            if (var5.goldAfter() != var5.goldBefore()) {
              this.context.sendRaw(var1, new Packet(9317, ProgressionSync.playerInfo(var33.name(), 3, var5.goldAfter(), var5.goldBefore(), 1)));
            }

            ArrayList var34 = new ArrayList();

            for (StageSettlementDao.Reward var10 : var5.run().cards().get(var3).rewards()) {
              if (var10.kind().equals("NONE")) {
                var34.add(new StageSettlementCodec.RewardItem(var10.rewardType(), EquipmentCodec.encodeItem(null)));
              } else {
                boolean var11 = var10.kind().equals("GOLD");
                String var12 = var11 ? "Gold" : var10.itemId();
                long var13 = var10.inventoryId() == null ? 0L : var10.inventoryId();
                TreeMap var15 = new TreeMap();
                var10.statuses().forEach((var1x, var2x) -> var15.put(var1x, var2x.floatValue()));
                float var16 = 0.0F;
                String var17 = var11 ? "LOW" : var10.grade();
                if (!var11) {
                  FeatureDb.InvRow var18 = this.inventory
                    .inventory((long)var1.characterId())
                    .stream()
                    .filter(var2x -> var2x.id() == var13)
                    .findFirst()
                    .orElse(null);
                  EquipmentDao.InventoryMetadata var19 = var18 == null
                    ? null
                    : this.context.equipment().inventoryMetadata((long)var1.characterId(), var13, var18.tab(), ItemHash.of(var12));
                  if (var19 != null) {
                    if (var19.status() != null) {
                      var15.putAll(var19.status());
                    }

                    if (var19.durability() != null) {
                      var16 = var19.durability();
                    }

                    var17 = var19.grade();
                  } else {
                    try (
                      Connection var20 = this.context.database().open();
                      PreparedStatement var21 = var20.prepareStatement("SELECT EquipInfo_MaxDurability FROM ItemInfo WHERE row_id=?");
                    ) {
                      var21.setLong(1, var10.itemRowId());

                      try (ResultSet var22 = var21.executeQuery()) {
                        if (var22.next()) {
                          var16 = var22.getFloat(1);
                        }
                      }
                    } catch (SQLException var32) {
                      throw new IllegalStateException("Read committed reward definition failed", var32);
                    }
                  }
                }

                EquipmentCodec.Weapon var37 = new EquipmentCodec.Weapon(ItemHash.of(var12), var13, var11 ? 1 : var10.count(), var17, var16, var15);
                var34.add(new StageSettlementCodec.RewardItem(var10.rewardType(), StageSettlementCodec.item(var37, var11 ? var10.gold() : 0L)));
              }
            }

            byte[] var35 = StageSettlementCodec.reward(new StageSettlementCodec.Reward(var33.name(), var34, var33.name(), var3));
            var35 = this.rewards.saveReceipt((long)var1.characterId(), var1.dungeonRunId(), var3, var35);
            this.context.sendPacket(var1, new Packet(StageSettlementCodec.REWARD, var35));
            StageServiceNpcSync.publish(this.context, var1);
          }
        }
      }
    }
  }

  private boolean scene(Session var1) {
    return var1.characterId() > 0
      && !var1.villageEntry()
      && var1.currentStage() != null
      && !var1.currentStage().isBlank()
      && this.context.characters().findById((long)var1.characterId()) != null;
  }
}
