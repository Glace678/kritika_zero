/* 【模块职责】编解码扭蛋翻牌板（0xE93B/0x8001/0x5F92）的请求载荷、S2C 数组容器与盘面 JSON 布局。
 * 【上游入口与下游输出】供 P12GachaBoardService 调用；输入字节流或盘面状态，输出校验后的请求与协议容器。
 * 【线程模型与不变量】纯无状态工具类；格位索引严格限定在 [0, boardSize)，未开启格不泄露隐藏道具明细。
 * 【安全修改指南（供人类与轻量 AI 阅读）】核对 p12_wire_schemas.tsv 后运行 P12GachaBoardRegression 与 P12AllWavesRegression。
 */

package org.jfzr.feature;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.ThreadLocalRandom;
import org.jfzr.feature.P12GachaBoardService.BoardState;
import org.jfzr.feature.P12GachaBoardService.CellEntry;
import org.jfzr.feature.P12GachaBoardService.RewardTier;
import org.jfzr.protocol.P12BinaryWireCodec.ContainerPayload;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.RoleListBuilder;

final class P12GachaBoardCodec {
  static final List<RewardTier> DEFAULT_TIERS = List.of(
      new RewardTier(1, "GachaBoard_GrandPrize_Box", 1, 1),
      new RewardTier(2, "GachaBoard_Rare_Stone", 2, 3),
      new RewardTier(3, "GachaBoard_Enhance_Scroll", 3, 5),
      new RewardTier(4, "GachaBoard_Gold_Pouch", 5, 7));

  record PickRequest(String eventId, int requestedIndex, boolean valid) {}

  record EventRequest(String eventId, boolean emptyBody, boolean valid) {}

  private P12GachaBoardCodec() {}

  static EventRequest parseEventRequest(byte[] body) {
    if (body == null || body.length == 0) {
      return new EventRequest(P12GachaBoardService.DEFAULT_EVENT_ID, true, true);
    }
    int next = P12WireDecoders.nextWideStringOffset(body, 0);
    if (next != body.length) {
      return new EventRequest("", false, false);
    }
    String parsed = P12WireDecoders.tryReadWideStringAt(body, 0).trim();
    if (parsed.isEmpty()) {
      return new EventRequest("", false, false);
    }
    return new EventRequest(parsed, false, true);
  }

  static PickRequest parsePickRequest(byte[] body) {
    if (body == null || body.length == 0) {
      return new PickRequest(P12GachaBoardService.DEFAULT_EVENT_ID, -1, true);
    }
    if (body.length == 4) {
      int index = P12WireDecoders.readIntAt(body, 0);
      boolean ok = index >= 0 && index < P12GachaBoardService.DEFAULT_BOARD_SIZE;
      return new PickRequest(P12GachaBoardService.DEFAULT_EVENT_ID, index, ok);
    }
    int next = P12WireDecoders.nextWideStringOffset(body, 0);
    if (next < 0) {
      return new PickRequest("", -1, false);
    }
    String eventId = P12WireDecoders.tryReadWideStringAt(body, 0).trim();
    if (eventId.isEmpty()) {
      return new PickRequest("", -1, false);
    }
    if (next == body.length) {
      return new PickRequest(eventId, -1, true);
    }
    if (next + 4 == body.length) {
      int index = P12WireDecoders.readIntAt(body, next);
      boolean ok = index == -1 || (index >= 0 && index < P12GachaBoardService.DEFAULT_BOARD_SIZE);
      return new PickRequest(eventId, index, ok);
    }
    return new PickRequest("", -1, false);
  }

  static BoardState buildDefaultPreviewBoard(int characterId, String eventId) {
    List<CellEntry> cells = new ArrayList<>(P12GachaBoardService.DEFAULT_BOARD_SIZE);
    int idx = 0;
    int grandMask = 0;
    for (RewardTier tier : DEFAULT_TIERS) {
      for (int n = 0; n < tier.cellCount(); n++) {
        cells.add(new CellEntry(idx, tier.rewardLevel(), tier.itemId(), tier.stackCount()));
        if (tier.rewardLevel() == 1) {
          grandMask |= (1 << idx);
        }
        idx++;
      }
    }
    return new BoardState(
        characterId,
        eventId,
        P12GachaBoardService.DEFAULT_BOARD_SIZE,
        0,
        grandMask,
        0,
        P12GachaBoardService.DEFAULT_MAX_RESET_COUNT,
        List.copyOf(cells));
  }

  static BoardState buildShuffledBoard(
      int characterId, String eventId, int boardSize, int resetCount, int maxResetCount) {
    List<RewardTier> pool = new ArrayList<>(boardSize);
    for (RewardTier tier : DEFAULT_TIERS) {
      for (int n = 0; n < tier.cellCount() && pool.size() < boardSize; n++) {
        pool.add(tier);
      }
    }
    Collections.shuffle(pool, ThreadLocalRandom.current());
    List<CellEntry> cells = new ArrayList<>(boardSize);
    int grandMask = 0;
    for (int i = 0; i < pool.size(); i++) {
      RewardTier tier = pool.get(i);
      cells.add(new CellEntry(i, tier.rewardLevel(), tier.itemId(), tier.stackCount()));
      if (tier.rewardLevel() == 1) {
        grandMask |= (1 << i);
      }
    }
    return new BoardState(
        characterId, eventId, boardSize, 0, grandMask, resetCount, maxResetCount, List.copyOf(cells));
  }

  static ContainerPayload encodeCellsPayload(BoardState state) {
    List<byte[]> items = new ArrayList<>(state.cells().size());
    for (CellEntry cell : state.cells()) {
      boolean opened = (state.openedMask() & (1 << cell.index())) != 0;
      int rewardLevel = opened ? cell.rewardLevel() : 0;
      String itemId = opened ? cell.itemId() : "";
      int stackCount = opened ? cell.stackCount() : 0;
      byte[] encoded = new PacketWriter()
          .u32(cell.index())
          .u32(rewardLevel)
          .u8(opened ? 1 : 0)
          .bytes(RoleListBuilder.wstr(itemId))
          .u32(stackCount)
          .toByteArray();
      items.add(encoded);
    }
    return ContainerPayload.arrayOf(items, P12GachaBoardService.CELL_STRUCT_TYPE16);
  }

  static ContainerPayload encodeRewardInfosPayload(BoardState state) {
    List<byte[]> items = new ArrayList<>(DEFAULT_TIERS.size());
    for (RewardTier tier : DEFAULT_TIERS) {
      int total = 0;
      int remaining = 0;
      for (CellEntry cell : state.cells()) {
        if (cell.rewardLevel() != tier.rewardLevel()) {
          continue;
        }
        total++;
        if ((state.openedMask() & (1 << cell.index())) == 0) {
          remaining++;
        }
      }
      byte[] encoded = new PacketWriter()
          .u32(tier.rewardLevel())
          .bytes(RoleListBuilder.wstr(tier.itemId()))
          .u32(tier.stackCount())
          .u32(total)
          .u32(remaining)
          .toByteArray();
      items.add(encoded);
    }
    return ContainerPayload.arrayOf(items, P12GachaBoardService.REWARD_INFO_TYPE16);
  }

  static String encodeCellsJson(List<CellEntry> cells) {
    StringBuilder sb = new StringBuilder(cells.size() * 48);
    sb.append('[');
    for (int i = 0; i < cells.size(); i++) {
      if (i > 0) {
        sb.append(',');
      }
      CellEntry c = cells.get(i);
      sb.append("{\"i\":").append(c.index())
          .append(",\"lvl\":").append(c.rewardLevel())
          .append(",\"id\":\"").append(c.itemId())
          .append("\",\"cnt\":").append(c.stackCount()).append('}');
    }
    sb.append(']');
    return sb.toString();
  }

  static List<CellEntry> parseCellsJson(String json, int expectedSize) {
    List<CellEntry> list = new ArrayList<>(expectedSize);
    int pos = 0;
    while (pos < json.length()) {
      int start = json.indexOf('{', pos);
      int end = json.indexOf('}', start + 1);
      if (start < 0 || end < 0) {
        break;
      }
      list.add(parseCellObject(json.substring(start + 1, end)));
      pos = end + 1;
    }
    return List.copyOf(list);
  }

  static String gradeForLevel(int rewardLevel) {
    return switch (rewardLevel) {
      case 1 -> "LEGEND";
      case 2 -> "RARE";
      case 3 -> "UNCOMMON";
      default -> "NORMAL";
    };
  }

  static int fullMaskFor(int boardSize) {
    return boardSize >= 31 ? 0x7FFFFFFF : (1 << boardSize) - 1;
  }

  private static CellEntry parseCellObject(String body) {
    int index = 0;
    int level = 4;
    String itemId = "";
    int count = 1;
    for (String pair : body.split(",")) {
      int colon = pair.indexOf(':');
      if (colon < 0) {
        continue;
      }
      String key = pair.substring(0, colon).replace("\"", "").trim();
      String val = pair.substring(colon + 1).replace("\"", "").trim();
      switch (key) {
        case "i" -> index = Integer.parseInt(val);
        case "lvl" -> level = Integer.parseInt(val);
        case "id" -> itemId = val;
        case "cnt" -> count = Integer.parseInt(val);
        default -> {}
      }
    }
    return new CellEntry(index, level, itemId, count);
  }
}
