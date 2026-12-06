package org.jfzr.protocol;

import java.util.List;

public final class ExpReportCodec {
  private static final List<String> FIELDS = List.of(
    "AbilityExp",
    "AddByItemExp",
    "AllSectorClearExp",
    "BaseExp",
    "ChannelExp",
    "EventExp",
    "MembershipExp",
    "PartyExp",
    "PartyExpForStageClear",
    "PcCafeExp",
    "RankExp",
    "SecondaryExp",
    "SectorClearRewardExp",
    "StageDiffExp",
    "StageMinDiffExp",
    "TgpPrivilegeExp",
    "TotalExp"
  );

  private ExpReportCodec() {
  }

  public static String encode(long var0) {
    if (var0 >= 0L && var0 <= 4294967295L) {
      StringBuilder var2 = new StringBuilder("{");

      for (String var4 : FIELDS) {
        if (var2.length() > 1) {
          var2.append(',');
        }

        var2.append('"').append(var4).append("\":").append(!var4.equals("BaseExp") && !var4.equals("TotalExp") ? 0L : var0);
      }

      return var2.append("}\n").toString();
    } else {
      throw new IllegalArgumentException("ExpReportData is outside native uint32 range");
    }
  }
}
