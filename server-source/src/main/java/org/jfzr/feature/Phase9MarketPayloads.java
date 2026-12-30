// 【模块职责】编码本地市场查询、订单统计等已知回复字段。
// 【上游入口与下游输出】Phase9Replies 提供请求模型、状态与 Phase9Auction.View。
// 【线程模型与不变量】只编码不撮合、不改报价和余额；状态与查询到的视图分离。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更字段时核对时间单位、分页和空结果。

package org.jfzr.feature;

import java.util.Map;
import org.jfzr.economy.EnchantService;
import org.jfzr.protocol.*;
import static org.jfzr.protocol.Phase9Wire.wide;
import static org.jfzr.feature.Phase9Payloads.*;

/** Only fungible unbound materials are accepted as new player listings. */
final class Phase9MarketPayloads {
  private Phase9MarketPayloads() {}

  static void write(
      PacketWriter packetWriter,
      Phase9Wire.Request request,
      int status,
      Phase9Auction.View view,
      long now) {
    Phase9Auction.View safeView = view == null ? Phase9Auction.View.none() : view;
    long safeNow = Math.max(0L, now);
    int op = request.shape().opcode();
    switch (op) {
      case 0x3356, 0x7373 -> {
        time(packetWriter, "BlockExpiration", 0);
        if (op == 0x7373) {
          packetWriter.u32(0);
        }
      }
      case 0xB1CA ->
          object(packetWriter.u64(request.oid(0)).u32(status), "Product", "BuyProductStatistics")
              .u64(Math.max(0L, safeView.price()))
              .u32(Math.max(0, safeView.quantity()))
              .f64(Double.isFinite(safeView.mean()) ? safeView.mean() : 0.0)
              .u32(Math.max(0, safeView.contracts()))
              .f64(0)
              .u64(0);
      case 0x5D37 ->
          object(packetWriter, "Product", "ProductStatistics")
              .f64(Double.isFinite(safeView.mean()) ? safeView.mean() : 0.0)
              .u32(Math.max(0, safeView.contracts()))
              .u64(Math.max(0L, safeView.minimum()))
              .f64(0)
              .u64(0);
      case 0x3894, 0x4498 -> {
        var rows = safeView.rows() == null ? java.util.List.<Phase9Auction.Product>of() : safeView.rows();
        if (op == 0x4498) {
          packetWriter.u32(Math.max(0, safeView.pages()));
        }

        time(packetWriter, "CurrentServerDate", micros(safeNow));
        group(packetWriter, "Products", false, rows.size());
        int index = 0;
        for (var row : rows) {
          product(packetWriter, index++, row);
        }
      }
      default -> throw new IllegalArgumentException("market reply");
    }
  }

  private static String safeText(String value) {
    return value == null ? "" : value;
  }

  private static float safeDurability(double raw) {
    float value = (float) raw;
    return Float.isFinite(value) && value > 0f ? value : 0f;
  }

  private static String[] optionSlots(String raw) {
    String[] slots = {"", "", ""};
    if (raw == null || raw.isBlank()) {
      return slots;
    }
    int idx = 0;
    for (String part : raw.split("[|,;]")) {
      String trimmed = part.trim();
      if (!trimmed.isEmpty() && idx < slots.length) {
        slots[idx++] = trimmed;
      }
    }
    return slots;
  }

  private static void product(
      PacketWriter packetWriter, int i, Phase9Auction.Product inputProduct) {
    // One binary serializer pass, not the joined 67-row writer + reader + request dump.
    String item = safeText(inputProduct.item());
    object(packetWriter, "item_" + i, "MarketProductInfo").u64(inputProduct.id());
    wide(packetWriter, safeText(inputProduct.seller()));
    wide(packetWriter, safeText(inputProduct.category()));
    wide(packetWriter, item);
    wide(packetWriter.u32(inputProduct.level()).u32(inputProduct.level()), item)
        .u32(Math.max(0, inputProduct.stock()))
        .f32(safeDurability(inputProduct.durability()))
        .u32(inputProduct.grade())
        .u32(Math.max(0, inputProduct.enhanceLevel()));
    String[] options = optionSlots(inputProduct.optionChoice());
    wide(packetWriter, options[0]);
    wide(packetWriter, options[1]);
    wide(packetWriter, options[2]);
    Map<Integer, String> enchants =
        inputProduct.enchants().isEmpty()
            ? EnchantService.loadMarketEnchantIds(inputProduct.id())
            : inputProduct.enchants();
    if (enchants == null || enchants.isEmpty()) {
      group(packetWriter, "EnchantIds", true, 0);
    } else {
      group(packetWriter, "EnchantIds", true, enchants.size());
      for (Map.Entry<Integer, String> entry : enchants.entrySet()) {
        packetWriter.u32(Integer.toUnsignedLong(entry.getKey()));
        wide(packetWriter, safeText(entry.getValue()));
      }
    }
    wide(packetWriter, "").u8(0).u8(0).u8(0).u8(1).u8(0);
    time(packetWriter, "ExpirationTime", 0).u64(Math.max(0L, inputProduct.price()));
    time(packetWriter, "ExpireDate", micros(Math.max(0L, inputProduct.expires())));
    wide(packetWriter, "");
    wide(packetWriter, "");
    wide(packetWriter, "");
    group(packetWriter, "DyePartColors", true, 0).u32(0);
    group(packetWriter, "TalismanStatus", true, 0);
    object(packetWriter, "StarEngraveInfo", "Item::StarEngraveData").u32(0);
    group(packetWriter, "Pieces", true, 0);
  }
}
