/*
 * 【模块职责】拼装原生背包物品列表及位置快照。
 * 【上游入口与下游输出】GameHandler 与 FeatureHandler 调用 build；编码已读出的物品及页签位置。
 * 【线程模型与不变量】每次处理一个库存快照；不发物品、不分配新序号，保持条目与位置配对。
 * 【安全修改指南（供人类与轻量 AI 阅读）】改列表结构后跑 p4_feature_completion_e2e.py 与重登库存检查。
 */
package org.jfzr.protocol;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import org.jfzr.data.dao.InventoryDao;
import org.jfzr.util.SlotKey;

public final class InventoryBuilder {
  private static final int TAG_INVENTORIES = 38396;
  private static final int TAG_ARRAY = 14652;
  private static final int TAG_APPLE_ITEM = 24720;

  private InventoryBuilder() {}

  public static byte[] build(
      String buildKey, String inputBuildKey, List<InventoryDao.Item> itemList) {
    return build(buildKey, inputBuildKey, 0, itemList);
  }

  public static byte[] build(
      String buildKey, String inputBuildKey, int buildIndex, List<InventoryDao.Item> itemList) {
    return build(buildKey, inputBuildKey, buildIndex, itemList, 32);
  }

  public static byte[] build(
      String buildKey,
      String inputBuildKey,
      int buildIndex,
      List<InventoryDao.Item> itemList,
      int inputBuildIndex) {
    if (buildKey == null || inputBuildKey == null) {
      return null;
    }
    if (inputBuildIndex < 1 || inputBuildIndex > 65535) {
      throw new IllegalArgumentException("Invalid inventory table size");
    }
    ByteArrayOutputStream payloadStream = new ByteArrayOutputStream(420);

    try {
      payloadStream.write(buildIndex & 0xFF);
      payloadStream.write(buildIndex >>> 8 & 0xFF);
      payloadStream.write(buildIndex >>> 16 & 0xFF);
      payloadStream.write(buildIndex >>> 24 & 0xFF);
      writeWStr(payloadStream, buildKey);
      writeWStr(payloadStream, inputBuildKey);
      writeU16(payloadStream, 38396);
      writeU16(payloadStream, 14652);
      writeU16(payloadStream, inputBuildIndex);

      for (int index = 0; index < inputBuildIndex; index++) {
        InventoryDao.Item item = itemInSlot(itemList, index);
        writeU16(payloadStream, 0);
        writeU16(payloadStream, SlotKey.of(index));
        writeU16(payloadStream, 24720);
        writeU32(payloadStream, item == null ? 0L : (long) ((int) (item.serial() & 4294967295L)));
      }

      writeU16(payloadStream, 0);
    } catch (IOException ioException) {
      return null;
    }

    return payloadStream.toByteArray();
  }

  private static InventoryDao.Item itemInSlot(List<InventoryDao.Item> itemList, int index) {
    InventoryDao.Item item = null;
    if (itemList != null) {
      for (InventoryDao.Item currentItem : itemList) {
        if (currentItem.slotIndex() == index) {
          item = currentItem;
          break;
        }
      }
    }

    return item;
  }

  private static void writeWStr(ByteArrayOutputStream payloadStream, String writeWStrKey)
      throws IOException {
    String text = writeWStrKey + "\u0000";
    byte[] payload = text.getBytes(StandardCharsets.UTF_16LE);
    writeU16(payloadStream, text.length());
    payloadStream.write(payload);
  }

  private static void writeU16(ByteArrayOutputStream payloadStream, int offset) throws IOException {
    payloadStream.write(offset & 0xFF);
    payloadStream.write(offset >>> 8 & 0xFF);
  }

  private static void writeU32(ByteArrayOutputStream payloadStream, long writeU32Id)
      throws IOException {
    payloadStream.write((int) (writeU32Id & 255L));
    payloadStream.write((int) (writeU32Id >>> 8 & 255L));
    payloadStream.write((int) (writeU32Id >>> 16 & 255L));
    payloadStream.write((int) (writeU32Id >>> 24 & 255L));
  }
}
