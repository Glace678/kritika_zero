// 【模块职责】严格按 p12_s2c_catalog.tsv 逐字节编解码 0x8515 决赛名单对与 0x9758 冠军殿堂回包。
// 【上游入口与下游输出】L006TournamentArchiveService 调用本类编解码 Packet，下游对接原版 P12 线协议。
// 【线程模型与不变量】无状态纯函数与不可变记录；校验 struct_hdr 标签、UTF-16LE 结尾空码元及零残留字节。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改字段布局后必须运行 L006TournamentArchiveTest 并与 P12BinaryWireCodec 对拍。
package org.jfzr.expansion.l006;

import java.nio.charset.StandardCharsets;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.RoleListBuilder;

/** Byte-exact wire codec and immutable archive records for L006 tournament snapshots and Hall of Fame. */
public final class L006TournamentWireCodec {
  public static final int OP_C2S_FINAL_PLAYER_IDS = 0x2F1A;
  public static final int OP_S2C_FINAL_PLAYER_IDS = 0x8515;
  public static final int OP_C2S_TOURNAMENT_WINNER = 0x658E;
  public static final int OP_S2C_TOURNAMENT_WINNER = 0x9758;

  /** p12_s2c_catalog.tsv:652 -> PrevFinalPlayerIds|struct_hdr|32084|45978;key|wstring;value|wstring */
  public static final int TAG_PREV_FINAL_PLAYER_IDS = 32084;
  public static final int TYPE_PAIR = 45978;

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
    String safeRed = redName == null ? "" : redName;
    String safeBlue = blueName == null ? "" : blueName;
    byte[] body = new PacketWriter()
        .u16(TAG_PREV_FINAL_PLAYER_IDS)
        .u16(TYPE_PAIR)
        .bytes(RoleListBuilder.wstr(safeRed))
        .bytes(RoleListBuilder.wstr(safeBlue))
        .toByteArray();
    return new Packet(OP_S2C_FINAL_PLAYER_IDS, body);
  }

  public static FinalPlayerPair decodeFinalPlayerIds(byte[] body) {
    if (body == null) {
      throw new IllegalArgumentException("0x8515 body must not be null");
    }
    PacketReader reader = new PacketReader(body);
    int actualTag = reader.u16();
    int actualType = reader.u16();
    if (actualTag != TAG_PREV_FINAL_PLAYER_IDS || actualType != TYPE_PAIR) {
      throw new IllegalArgumentException(
          "0x8515 struct_hdr mismatch: tag=" + actualTag + ", type=" + actualType);
    }
    String redName = readWideString(reader);
    String blueName = readWideString(reader);
    if (reader.remaining() != 0) {
      throw new IllegalArgumentException(
          "0x8515 trailing unread bytes: " + reader.remaining());
    }
    return new FinalPlayerPair(redName, blueName);
  }

  public static Packet encodeTournamentWinner(String winnerName) {
    String safeWinner = winnerName == null ? "" : winnerName;
    byte[] body = new PacketWriter()
        .bytes(RoleListBuilder.wstr(safeWinner))
        .toByteArray();
    return new Packet(OP_S2C_TOURNAMENT_WINNER, body);
  }

  public static String decodeTournamentWinner(byte[] body) {
    if (body == null) {
      throw new IllegalArgumentException("0x9758 body must not be null");
    }
    PacketReader reader = new PacketReader(body);
    String winnerName = readWideString(reader);
    if (reader.remaining() != 0) {
      throw new IllegalArgumentException(
          "0x9758 trailing unread bytes: " + reader.remaining());
    }
    return winnerName;
  }

  private static String readWideString(PacketReader reader) {
    int codeUnits = reader.u16();
    if (codeUnits < 1 || codeUnits * 2 > reader.remaining()) {
      throw new IllegalArgumentException("Invalid wstring code unit count: " + codeUnits);
    }
    byte[] raw = reader.bytes(codeUnits * 2);
    if (raw[raw.length - 1] != 0 || raw[raw.length - 2] != 0) {
      throw new IllegalArgumentException("Unterminated UTF-16LE wstring");
    }
    return new String(raw, 0, raw.length - 2, StandardCharsets.UTF_16LE);
  }
}
