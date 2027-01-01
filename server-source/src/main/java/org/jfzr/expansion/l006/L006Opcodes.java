// 【模块职责】声明 L006 独立协议簇的 5 组 C2S/S2C opcode 与原生线协议标签常量。
// 【上游入口与下游输出】供 L006WireCodec、L006PacketDispatcher 及次日主路由接线清单只读引用。
// 【线程模型与不变量】全静态不可变常量表；所有数值严格对齐 opcodes.csv 与 p12_s2c_catalog.tsv。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更任何常量后必须运行 L006ProtocolRouterTest 核对逐字节契约。
package org.jfzr.expansion.l006;

import java.util.Map;
import java.util.Set;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.RoleDynamicNativeCodec;

/**
 * Opcode and wire-tag constants for the isolated L006 tournament and auto-battle channel cluster.
 */
public final class L006Opcodes {
  // 6 target C2S opcodes (verified against server-source/src/main/resources/opcodes.csv)
  public static final int C2S_GET_PVP_TOURNAMENT_FINAL_PLAYER_IDS = 0x2F1A; // 12058
  public static final int C2S_GET_PVP_TOURNAMENT_WINNER = 0x658E; // 25998
  public static final int C2S_UPDATE_PVP_TOURNAMENT_CANCEL = 0x65F4; // 26100
  public static final int C2S_CANCEL_APPLY_PVP_TOURNAMENT = 0x6F63; // 28515
  public static final int OP_CANCEL_APPLY_TOURN = C2S_CANCEL_APPLY_PVP_TOURNAMENT;
  public static final int C2S_REQUEST_SET_PVP_AWAITING = 0x6DB9; // 28089
  public static final int C2S_GET_AUTO_BATTLE_CHANNEL_LIST = 0xF9C3; // 63939

  // 6 corresponding S2C opcodes (verified against opcodes.csv & p12_s2c_catalog.tsv)
  public static final int S2C_GET_PVP_TOURNAMENT_FINAL_PLAYER_IDS = 0x8515; // 34069
  public static final int S2C_GET_PVP_TOURNAMENT_WINNER = 0x9758; // 38744
  public static final int S2C_UPDATE_PVP_TOURNAMENT_CANCEL = 0x2BB2; // 11186
  public static final int S2C_CANCEL_APPLY_PVP_TOURNAMENT = 0x371D; // 14109
  public static final int S2C_PARTIAL_LIST_PLAYERS_DYNAMIC_INFO =
      RoleDynamicNativeCodec.OPCODE; // 0x3D6C / 15724
  public static final int S2C_GET_AUTO_BATTLE_CHANNELS = 0xDB71; // 56177

  // Native AllM::Net::StreamWriter field/type tags from p12_s2c_catalog.tsv
  public static final int TAG_PREV_FINAL_PLAYER_IDS = 32084;
  public static final int TYPE_PAIR = 45978;
  public static final int TAG_CHANNELS = 14449;
  public static final int TYPE_ARRAY = P12BinaryWireCodec.ARRAY_TYPE_TAG; // 14652

  public static final Set<Integer> SUPPORTED_C2S =
      Set.of(
          C2S_GET_PVP_TOURNAMENT_FINAL_PLAYER_IDS,
          C2S_GET_PVP_TOURNAMENT_WINNER,
          C2S_UPDATE_PVP_TOURNAMENT_CANCEL,
          OP_CANCEL_APPLY_TOURN,
          C2S_REQUEST_SET_PVP_AWAITING,
          C2S_GET_AUTO_BATTLE_CHANNEL_LIST);

  private static final Map<Integer, Integer> C2S_TO_S2C =
      Map.of(
          C2S_GET_PVP_TOURNAMENT_FINAL_PLAYER_IDS, S2C_GET_PVP_TOURNAMENT_FINAL_PLAYER_IDS,
          C2S_GET_PVP_TOURNAMENT_WINNER, S2C_GET_PVP_TOURNAMENT_WINNER,
          C2S_UPDATE_PVP_TOURNAMENT_CANCEL, S2C_UPDATE_PVP_TOURNAMENT_CANCEL,
          OP_CANCEL_APPLY_TOURN, S2C_CANCEL_APPLY_PVP_TOURNAMENT,
          C2S_REQUEST_SET_PVP_AWAITING, S2C_PARTIAL_LIST_PLAYERS_DYNAMIC_INFO,
          C2S_GET_AUTO_BATTLE_CHANNEL_LIST, S2C_GET_AUTO_BATTLE_CHANNELS);

  private static final Map<Integer, String> PROTOCOL_NAMES =
      Map.ofEntries(
          Map.entry(
              C2S_GET_PVP_TOURNAMENT_FINAL_PLAYER_IDS,
              "Apple::Protocol::ToServer::PvpSystem::GetPvpTournamentFinalPlayerIds"),
          Map.entry(
              C2S_GET_PVP_TOURNAMENT_WINNER,
              "Apple::Protocol::ToServer::PvpSystem::GetPvpTournamentWinner"),
          Map.entry(
              C2S_UPDATE_PVP_TOURNAMENT_CANCEL,
              "Apple::Protocol::ToServer::PvpSystem::UpdatePvpTournamentCancel"),
          Map.entry(
              OP_CANCEL_APPLY_TOURN,
              "Apple::Protocol::ToServer::PvpSystem::CancelApplyPvpTournament"),
          Map.entry(
              C2S_REQUEST_SET_PVP_AWAITING,
              "Apple::Protocol::ToServer::PvpSystem::RequestSetPvpAwaiting"),
          Map.entry(
              C2S_GET_AUTO_BATTLE_CHANNEL_LIST,
              "Apple::Protocol::ToServer::AutoBattleSystem::GetAutoBattleChannelList"),
          Map.entry(
              S2C_GET_PVP_TOURNAMENT_FINAL_PLAYER_IDS,
              "Apple::Protocol::FromServer::PvpSystem::GetPvpTournamentFinalPlayerIds"),
          Map.entry(
              S2C_GET_PVP_TOURNAMENT_WINNER,
              "Apple::Protocol::FromServer::PvpSystem::GetPvpTournamentWinner"),
          Map.entry(
              S2C_UPDATE_PVP_TOURNAMENT_CANCEL,
              "Apple::Protocol::FromServer::PvpSystem::UpdatePvpTournamentCancel"),
          Map.entry(
              S2C_CANCEL_APPLY_PVP_TOURNAMENT,
              "Apple::Protocol::FromServer::PvpSystem::CancelApplyPvpTournament"),
          Map.entry(
              S2C_PARTIAL_LIST_PLAYERS_DYNAMIC_INFO,
              "Apple::Protocol::FromServer::PartialListPlayersDynamicInfo"),
          Map.entry(
              S2C_GET_AUTO_BATTLE_CHANNELS,
              "Apple::Protocol::FromServer::AutoBattleSystem::GetAutoBattleChannels"));

  private L006Opcodes() {}

  public static boolean supportsC2s(int opcode) {
    return SUPPORTED_C2S.contains(opcode);
  }

  public static int s2cForC2s(int c2sOpcode) {
    Integer s2c = C2S_TO_S2C.get(c2sOpcode);
    return s2c == null ? -1 : s2c;
  }

  public static String protocolName(int opcode) {
    return PROTOCOL_NAMES.getOrDefault(opcode, "");
  }
}
