/*
 * 【模块职责】将已提供的经验总值格式化成原生经验报表文本字段。
 * 【上游入口与下游输出】独立格式化辅助，当前未见直接生产引用；实际经验业务从 ProgressionSync 查。
 * 【线程模型与不变量】仅接受无符号 32 位范围，不计算经验数值或写角色。
 * 【安全修改指南（供人类与轻量 AI 阅读）】若接入先核对真实经验来源，并跑 zenith_native_journey.py 的经验对账。
 */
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
