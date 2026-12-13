package org.jfzr.protocol;

import java.util.List;

public final class ExpReportCodec {
  private static final List<String> FIELDS =
      List.of(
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
          "TotalExp");

  private ExpReportCodec() {}

  public static String encode(long encodeId) {
    if (encodeId >= 0L && encodeId <= 4294967295L) {
      StringBuilder textBuilder = new StringBuilder("{");

      for (String key : FIELDS) {
        if (textBuilder.length() > 1) {
          textBuilder.append(',');
        }

        textBuilder
            .append('"')
            .append(key)
            .append("\":")
            .append(!key.equals("BaseExp") && !key.equals("TotalExp") ? 0L : encodeId);
      }

      return textBuilder.append("}\n").toString();
    } else {
      throw new IllegalArgumentException("ExpReportData is outside native uint32 range");
    }
  }
}
