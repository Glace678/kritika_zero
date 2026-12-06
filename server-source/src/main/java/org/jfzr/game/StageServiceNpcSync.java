package org.jfzr.game;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.WeakHashMap;
import org.jfzr.data.dao.StageSettlementDao;
import org.jfzr.protocol.CombatHandler;
import org.jfzr.protocol.NpcClassifier;
import org.jfzr.protocol.NpcSpawnCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.SdbSectorReader;
import org.jfzr.session.Session;

public final class StageServiceNpcSync {
  private static final Map<Session, String> sent = Collections.synchronizedMap(new WeakHashMap<>());

  private StageServiceNpcSync() {
  }

  public static void publish(GameContext var0, Session var1) {
    if (var1.characterId() > 0 && !var1.villageEntry() && var1.dungeonRunId() != null) {
      StageSettlementDao.Run var2 = new StageSettlementDao(var0.database()).find((long)var1.characterId(), var1.dungeonRunId());
      if (var2 != null && var2.chosenIndex() != null) {
        String var3 = var1.characterId() + ":" + var1.dungeonRunId() + ":" + var1.combatSector();
        if (!var3.equals(sent.get(var1))) {
          try {
            try (
              Connection var4 = var0.database().open();
              PreparedStatement var5 = var4.prepareStatement(
                "SELECT COALESCE(NULLIF(s.OverrideQuickServiceNpcPosition,''),t.QuickServiceNpcPosition),s.SectorCenterPosition FROM Sector s JOIN StageInfo t ON s._parent_table='StageInfo' AND s._parent_row_id=CAST(t.row_id AS TEXT) WHERE t.Id=? AND s.Id=? ORDER BY t.row_id,s.row_id LIMIT 1"
              );
            ) {
              var5.setString(1, var1.currentStage());
              var5.setString(2, var1.combatSector());

              try (ResultSet var6 = var5.executeQuery()) {
                if (!var6.next()) {
                  throw new IllegalStateException("Missing settlement sector");
                }

                double[] var7 = SdbSectorReader.parseVec(var6.getString(1));
                if (var7 == null || var7.length != 2) {
                  double[] var8 = SdbSectorReader.parseVec(var6.getString(2));
                  if (var8 == null || var8.length != 3) {
                    throw new IllegalStateException("Missing service NPC geometry: " + var1.currentStage());
                  }

                  var7 = new double[]{var8[0], var8[2]};
                }

                String var18 = var0.stageInfos().setting("stage.quick_service_npc");
                NpcClassifier.markQuestNpcs(List.of(var18));
                int var9 = CombatHandler.nextWaveSerial();
                NpcSpawnCodec.CreateNpc var10 = NpcSpawnCodec.wave(
                  var18, "", var9, var1.playerSerial(), (float)var7[0], (float)var7[1], 0.0F, 0.0F, 1.0F, 1L, 1.0F, 1.0F, 1.0F
                );
                var1.questNpc(var9, var18);
                var0.sendPacket(var1, new Packet(27988, NpcSpawnCodec.encode(var10)));
                sent.put(var1, var3);
              }
            }
          } catch (SQLException var17) {
            throw new IllegalStateException("Read settlement service NPC failed", var17);
          }
        }
      }
    }
  }
}
