package org.jfzr.game;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.List;
import org.jfzr.data.dao.StageInfoDao;
import org.jfzr.protocol.SdbSectorReader;
import org.jfzr.protocol.ServerFrameCatalog;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class StageSegmentSynthesizer {
  private static final Logger log = LoggerFactory.getLogger(StageSegmentSynthesizer.class);
  public static final int FRAME_START_STAGE = 343;
  public static final int FRAME_SET_MISCS = 344;
  public static final int FRAME_SERVER_TIME = 345;
  public static final int FRAME_TAIL_1 = 346;
  public static final int FRAME_TAIL_2 = 347;
  public static final int FRAME_TAIL_3 = 348;
  public static final int FRAME_SET_EQUIPMENT = 349;

  private StageSegmentSynthesizer() {
  }

  public static boolean canSynthesize(Connection var0, StageInfoDao var1, String var2, String var3) {
    return configuredPopCount(var0,var2,var3)>0;
  }

  private static int configuredPopCount(Connection c,String stage,String sector) {
    if (stage==null || stage.isBlank() || sector==null || sector.isBlank()) return 0;
    long id=SdbSectorReader.sectorRowId(c,stage,sector);
    if(id<0)return 0;
    try (PreparedStatement p=c.prepareStatement("SELECT SectorPath FROM Sector WHERE row_id=?")) {
      p.setLong(1,id);
      try (ResultSet r=p.executeQuery()){if(!r.next()||r.getString(1)==null||r.getString(1).isBlank())return 0;}
    }catch(java.sql.SQLException e){throw new IllegalStateException("Read configured sector scene failed",e);}
    var pops=SdbSectorReader.popInfos(c,id);
    for(var pop:pops)if(pop.npcId()==null||pop.npcId().isBlank())return 0;
    return pops.size();
  }

  public static int popCount(Connection var0, String var1, String var2) {
    long var3 = SdbSectorReader.sectorRowId(var0, var1, var2);
    return var3 < 0L ? 0 : SdbSectorReader.popInfos(var0, var3).size();
  }

  public static boolean requiresCapturedScene(String var0) {
    return false;
  }

  public static int[] dataFrames() {
    return new int[]{343, 344, 345};
  }

  public static int[] actorFrames() {
    return new int[]{346, 347, 348, 349};
  }

  public static StageSegmentSynthesizer.TransferPlan sectorTransfer(Connection var0, StageInfoDao var1, String var2, String var3) {
    int count=configuredPopCount(var0,var2,var3);
    if(count==0) return null;
    {
      int var17 = -1;
      int var18 = -1;
      int var19 = 1;
      int var7 = 0;

      for (ServerFrameCatalog.Definition var9 : ServerFrameCatalog.metadata()) {
        if (var17 < 0 && var9.opcode() == 39432) {
          var17 = var9.referenceId();
        }

        if (var18 < 0 && var9.opcode() == 60229) {
          var18 = var9.referenceId();
        }
      }

      if (var17 < 0) {
        return null;
      } else {
        boolean var20 = var1.bossSector(var2, var3);
        if (!var20) {
          for (ServerFrameCatalog.Definition var10 : ServerFrameCatalog.metadata()) {
            int var11 = var10.referenceId();
            if (var10.opcode() == 38903 && ServerFrameCatalog.opcodeAt(var11 + 1) == 56143 && ServerFrameCatalog.opcodeAt(var11 + 2) == 5389) {
              var19 = var11;
              var7 = var11 + 2;
              break;
            }
          }

          if (var19 > var7) {
            return null;
          }
        }

        return new StageSegmentSynthesizer.TransferPlan(var17, var18, var19, var7, count, var20);
      }
    }
  }

  public static record TransferPlan(int changeFrame, int clockFrame, int tailLo, int tailHi, int popCount, boolean boss) {
    public int[] pendingTail(boolean var1) {
      return new int[]{1, 0, this.tailLo, this.tailHi, var1 ? 0 : 1, -1};
    }
  }
}
