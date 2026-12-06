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
    if (var2 == null || var2.isBlank()) {
      return false;
    } else if (var3 != null && !var3.isBlank()) {
      long var4 = SdbSectorReader.sectorRowId(var0, var2, var3);
      if (var4 < 0L) {
        return false;
      } else {
        try {
          label116: {
            boolean var8;
            try (PreparedStatement var6 = var0.prepareStatement("SELECT SectorPath FROM Sector WHERE row_id=?")) {
              var6.setLong(1, var4);

              try (ResultSet var7 = var6.executeQuery()) {
                if (var7.next() && var7.getString(1) != null && !var7.getString(1).isBlank()) {
                  break label116;
                }

                var8 = false;
              }
            }

            return var8;
          }
        } catch (Exception var14) {
          throw new IllegalStateException("Read configured sector scene failed", var14);
        }

        List var15 = SdbSectorReader.popInfos(var0, var4);
        if (var15.isEmpty()) {
          return false;
        } else {
          for (SdbSectorReader.Pop var17 : (java.lang.Iterable<SdbSectorReader.Pop>)(java.lang.Iterable<?>)(var15)) {
            if (var17.npcId() == null || var17.npcId().isBlank()) {
              return false;
            }
          }

          return true;
        }
      }
    } else {
      return false;
    }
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
    if (!canSynthesize(var0, var1, var2, var3)) {
      return null;
    } else {
      try {
        label131: {
          Object var6;
          try (PreparedStatement var4 = var0.prepareStatement(
              "SELECT s.SectorPath FROM Sector s JOIN StageInfo t ON CAST(s._parent_row_id AS INTEGER)=t.row_id WHERE t.Id=? AND s.Id=? ORDER BY t.row_id,s.row_id LIMIT 1"
            )) {
            var4.setString(1, var2);
            var4.setString(2, var3);

            try (ResultSet var5 = var4.executeQuery()) {
              if (var5.next() && var5.getString(1) != null && !var5.getString(1).isBlank()) {
                break label131;
              }

              var6 = null;
            }
          }

          return (StageSegmentSynthesizer.TransferPlan)var6;
        }
      } catch (Exception var16) {
        throw new IllegalStateException("Read target sector scene reference failed", var16);
      }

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

        return new StageSegmentSynthesizer.TransferPlan(var17, var18, var19, var7, popCount(var0, var2, var3), var20);
      }
    }
  }

  public static record TransferPlan(int changeFrame, int clockFrame, int tailLo, int tailHi, int popCount, boolean boss) {
    public int[] pendingTail(boolean var1) {
      return new int[]{1, 0, this.tailLo, this.tailHi, var1 ? 0 : 1, -1};
    }
  }
}
