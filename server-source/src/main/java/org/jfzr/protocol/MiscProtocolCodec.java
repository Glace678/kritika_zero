/*
 * 【模块职责】处理不属于其他专用类的少量固定原生布局。
 * 【上游入口与下游输出】ServerFrameCatalog、ShopBusinessFrames 和 DyePointCodec 选择已登记 opcode 并调用 encode/decode。
 * 【线程模型与不变量】同一模式须成对读写，游标属于每包；未知 opcode 不应套用其他布局。
 * 【安全修改指南（供人类与轻量 AI 阅读）】改布局时跑 Phase4LocalChecks，再验 p4_feature_completion_e2e.py 的商城和登录目录。
 */
package org.jfzr.protocol;

import java.util.Map;
import java.util.Objects;
import java.util.Set;

public final class MiscProtocolCodec {
  private MiscProtocolCodec() {}

  public static Set<Integer> opcodes() {
    return Set.of(44858, 30236, 32185, 21060, 16849);
  }

  public static NativeWireCodec.Decoded decode(int decodeIndex, byte[] payload) {
    NativeWireCodec.Wire wire = new NativeWireCodec.Wire(Objects.requireNonNull(payload), null);
    visit(decodeIndex, wire);
    wire.finish();
    return new NativeWireCodec.Decoded(decodeIndex, wire.values, wire.fields);
  }

  public static byte[] encode(int encodeIndex, Map<String, Object> lookup) {
    NativeWireCodec.Wire wire = new NativeWireCodec.Wire(null, lookup);
    visit(encodeIndex, wire);
    wire.finish();
    return wire.out.toByteArray();
  }

  private static void visit(int visitIndex, NativeWireCodec.Wire wire) {
    switch (visitIndex) {
      case 16849:
        wire.object(
            "Info",
            "Info",
            NativeWireCodec.hash("Apple::Sdb::SpecialOfferCashShopInfo"),
            inputWire -> {
              inputWire.bool8("Enable");
              inputWire.string("StartTime");
              inputWire.string("EndTime");
            });
        break;
      case 21060:
        wire.u32("Result");
        wire.object(
            "MyGuild", "MyGuild", NativeWireCodec.hash("Apple::Guild"), MiscProtocolCodec::guild);
        break;
      case 30236:
        schedule(wire, "StartPopStageList");
        schedule(wire, "EndPopStageList");
        break;
      case 32185:
        wire.list(
            "PlayerList",
            14652,
            localWire ->
                localWire.object(
                    "Value",
                    "item_" + localWire.index,
                    32185,
                    wire2 -> {
                      wire2.string("PlayerId");
                      wire2.string("GuildName");
                      wire2.string("MemberNickName");
                    }));
        break;
      case 44858:
        wire.string("AccountId");
        wire.list(
            "ChangeInfos",
            52878,
            wire3 -> {
              wire3.string("Key");
              wire3.object(
                  "Value",
                  "item_second_" + wire3.index,
                  NativeWireCodec.hash("Apple::AccountInfo"),
                  wire4 -> {
                    wire4.string("NewValue");
                    wire4.string("OldValue");
                  });
            });
        break;
      default:
        throw new IllegalArgumentException(
            "No proven misc schema for " + Integer.toHexString(visitIndex));
    }
  }

  private static void schedule(NativeWireCodec.Wire wire, String scheduleKey) {
    wire.list(
        scheduleKey,
        52878,
        inputWire -> {
          inputWire.header("Key", "item_first_" + inputWire.index, 30425);
          inputWire.i64("Key");
          inputWire.list(
              "Value",
              "item_second_" + inputWire.index,
              14652,
              localWire ->
                  localWire.object(
                      "Value",
                      "item_" + localWire.index,
                      NativeWireCodec.hash("Apple::PopStage"),
                      wire2 -> {
                        wire2.string("StageId");
                        wire2.date("OpenTime");
                        wire2.date("CloseTime");
                        wire2.bool8("IsOpenByCheat");
                      }));
        });
  }

  static void guild(NativeWireCodec.Wire wire) {
    visitGuildOverview(wire);
    visitGuildProgressionAndSiege(wire);
    visitGuildPermissionsAndBuffs(wire);
  }

  private static void visitGuildOverview(NativeWireCodec.Wire wire) {
    wire.object(
        "PublicData",
        "PublicData",
        NativeWireCodec.hash("Apple::Guild::Public"),
        inputWire -> {
          inputWire.u64("OidGuild");
          inputWire.string("GuildId");
          inputWire.string("Promotion");
          inputWire.string("GuildMasterId");
          inputWire.i32("NumberOfGuildMember");
          inputWire.i32("MaxNumberOfGuildMember");
          inputWire.i32("Level");
        });
    wire.string("TitleOfNotice");
    wire.string("ContentOfNotice");
    wire.date("ModifiedDateTimeOfNotice");
    wire.string("NoticeWriterId");
    wire.objects("MemberList", "Apple::Guild::Member", MiscProtocolCodec::guildMember);
    wire.list(
        "StageClearRecords",
        52878,
        localWire -> {
          localWire.string("Key");
          localWire.object(
              "Value",
              "item_second_" + localWire.index,
              NativeWireCodec.hash("Apple::Guild::StageClearRecord"),
              wire2 -> {
                wire2.i64("ClearTime");
                wire2.string("Players");
              });
        });
  }

  private static void visitGuildProgressionAndSiege(NativeWireCodec.Wire wire) {
    wire.objects(
        "Skills",
        "Apple::Guild::GuildSkill",
        wire3 -> {
          wire3.string("Id");
          wire3.i32("Level");
        });
    wire.i32("UsedSp");
    wire.i32("Xp");
    wire.i32("Dia");
    wire.date("SkillExpirationTime");
    wire.bool8("IsNoviceGuild");
    wire.object(
        "GuildCompetition",
        "GuildCompetition",
        NativeWireCodec.hash("Apple::Guild::GuildCompetitionInfo"),
        wire4 -> {
          wire4.i32("RatingPoint");
          wire4.i32("WarPoint");
        });
    wire.object(
        "Siege",
        "Siege",
        NativeWireCodec.hash("Apple::Guild::SiegeInfo"),
        wire5 -> {
          wire5.i32("Point");
          wire5.i32("AttackWinCount");
          wire5.i32("DefenceWinCount");
          wire5.i32("WeeklyDonateWarPoint");
          wire5.date("WeeklyDonateWarPointTime");
        });
  }

  private static void visitGuildPermissionsAndBuffs(NativeWireCodec.Wire wire) {
    wire.list(
        "GuildManagementAuthorityList",
        52878,
        wire6 -> {
          wire6.i32("Key");
          wire6.i32("Value");
        });
    wire.list(
        "Buffs",
        52878,
        wire7 -> {
          wire7.u32("Key");
          wire7.object(
              "Value",
              "item_second_" + wire7.index,
              NativeWireCodec.hash("Apple::Guild::Buff"),
              wire8 -> {
                wire8.u32("Level");
                wire8.date("ExpirationDate");
              });
        });
    wire.strings("HasSiegeZones");
  }

  static void guildMember(NativeWireCodec.Wire wire) {
    wire.u64("OidPlayer");
    wire.string("PlayerId");
    wire.string("ClassType");
    wire.i32("Level");
    wire.string("Grade");
    wire.string("Title");
    wire.date("LatestLogOutTime");
    wire.date("Joined");
    wire.string("Memo");
    wire.string("ChannelName");
    wire.string("ChannelId");
    wire.string("CurrentStageId");
    dateMap(wire, "ReceivedSiegeReward");
    dateMap(wire, "AttendedSiege");
    wire.bool8("IsOnline");
    wire.bool8("IsParty");
    wire.bool8("IsVillage");
    wire.bool8("IsReturnee");
    wire.i32("PvpGradeNumber");
    wire.i32("Coin");
    wire.i32("ContributionPoint");
    wire.i64("AttackPower");
    wire.bool8("IsOvercome");
    wire.i32("BossPoint");
    wire.i32("WeeklyContributionWarPoint");
    wire.i32("SiegeCoin");
    wire.i32("TotalSiegePoint");
    wire.i32("WeeklySiegePoint");
    wire.i32("WeeklyDonateCoinForSiege");
    wire.i32("ReceivedDia");
  }

  private static void dateMap(NativeWireCodec.Wire wire, String dateMapKey) {
    wire.list(
        dateMapKey,
        52878,
        inputWire -> {
          inputWire.i32("Key");
          inputWire.header("Value", "item_second_" + inputWire.index, 30425);
          inputWire.i64("Value");
        });
  }
}
