// 【模块职责】严格按 p12_s2c_catalog.tsv 逐字节编解码 0x8515 决赛名单对与 0x9758 冠军殿堂回包。
// 【上游入口与下游输出】L006TournamentArchiveService 调用本类编解码 Packet，下游对接原版 P12 线协议。
// 【线程模型与不变量】无状态纯函数与不可变记录；校验 struct_hdr 标签、UTF-16LE 结尾空码元及零残留字节。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改字段布局后必须运行 L006TournamentArchiveTest 并与 P12BinaryWireCodec 对拍。
package org.jfzr.expansion.l006;

import org.jfzr.expansion.l006.L006WireCodec.FinalPlayerIdsReply;
import org.jfzr.protocol.Packet;

/** Byte-exact wire codec and immutable archive records for L006 tournament snapshots and Hall of Fame. */
public final class L006TournamentWireCodec {
  public static final int OP_C2S_FINAL_PLAYER_IDS = L006Opcodes.C2S_GET_PVP_TOURNAMENT_FINAL_PLAYER_IDS;
  public static final int OP_S2C_FINAL_PLAYER_IDS = L006Opcodes.S2C_GET_PVP_TOURNAMENT_FINAL_PLAYER_IDS;
  public static final int OP_C2S_TOURNAMENT_WINNER = L006Opcodes.C2S_GET_PVP_TOURNAMENT_WINNER;
  public static final int OP_S2C_TOURNAMENT_WINNER = L006Opcodes.S2C_GET_PVP_TOURNAMENT_WINNER;

  /** p12_s2c_catalog.tsv:652 -> PrevFinalPlayerIds|struct_hdr|32084|45978;key|wstring;value|wstring */
  public static final int TAG_PREV_FINAL_PLAYER_IDS = L006Opcodes.TAG_PREV_FINAL_PLAYER_IDS;
  public static final int TYPE_PAIR = L006Opcodes.TYPE_PAIR;

  private L006TournamentWireCodec() {}

  public record FinalPlayerPair(String redName, String blueName) {}

  public record FinalistSnapshot(
      int seasonId,
      int roundNumber,
      int slotIndex,
      long redOid,
      String redNameFrozen,
      long blueOid,
      String blueNameFrozen,
      int redWins,
      int blueWins,
      long frozenAt) {}

  public record HallOfFameEntry(
      int seasonId,
      long winnerOid,
      String winnerNameFrozen,
      int finalsWins,
      int finalsLosses,
      long crownedAt,
      long displayUntil) {}

  public static Packet encodeFinalPlayerIds(String redName, String blueName) {
    return L006WireCodec.encodeFinalPlayerIds(redName, blueName);
  }

  public static FinalPlayerPair decodeFinalPlayerIds(byte[] body) {
    FinalPlayerIdsReply reply = L006WireCodec.decodeFinalPlayerIds(body);
    return new FinalPlayerPair(reply.key(), reply.value());
  }

  public static Packet encodeTournamentWinner(String winnerName) {
    return L006WireCodec.encodeTournamentWinner(winnerName);
  }

  public static String decodeTournamentWinner(byte[] body) {
    return L006WireCodec.decodeTournamentWinner(body).winnerPlayerId();
  }
}
