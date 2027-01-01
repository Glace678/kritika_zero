/* 【模块职责】解析装备显示、染色输入并构造装备显示布局。
 * 【上游入口与下游输出】FeatureHandler 与 DyePointService 使用；带 Packet 的显示解析交已有校验入口。
 * 【线程模型与不变量】编解码不扣库存或染色点；槽位及选择器按原格式解释。
 * 【安全修改指南（供人类与轻量 AI 阅读）】改布局后跑 Phase8PlayabilityRegression 与 p4_feature_completion_e2e.py 的显示开关。
 */

package org.jfzr.protocol;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;

public final class PlayerEquipInfoBuilder {
  public static java.util.Map<Integer, java.util.Map<Integer, Boolean>> visibility(Packet packet) {
    if (packet.opcode() != 0x3f91) {
      throw new IllegalArgumentException("Wrong wardrobe request");
    }

    return decodeVisibility(NativeRequestEnvelope.payload(packet, 13, 182));
  }

  public static java.util.Map<Integer, java.util.Map<Integer, Boolean>> visibility(byte[] body) {
    return decodeVisibility(payload(body));
  }

  private static java.util.Map<Integer, java.util.Map<Integer, Boolean>> decodeVisibility(
      byte[] body) {
    var result = new java.util.LinkedHashMap<Integer, java.util.Map<Integer, Boolean>>();
    var wire = new NativeWireCodec.Wire(body, null);
    wire.list(
        "VisibleInfos",
        52878,
        inputWire -> {
          int tab = (int) inputWire.i32("Key");
          var slots = new java.util.LinkedHashMap<Integer, Boolean>();
          if (result.size() >= 2 || result.put(tab, slots) != null) {
            throw new IllegalArgumentException("Duplicate wear tab");
          }

          inputWire.list(
              "Value",
              "item_second_" + inputWire.index,
              52878,
              localWire -> {
                int key = (int) localWire.i32("Key");
                long v = localWire.bool8("Value");
                if (v > 1 || slots.size() >= 15 || slots.put(key, v != 0) != null) {
                  throw new IllegalArgumentException("Invalid visibility entry");
                }
              });
          if (slots.isEmpty()) {
            throw new IllegalArgumentException("Empty visibility request");
          }
        });
    wire.finish();
    if (result.isEmpty()) {
      throw new IllegalArgumentException("Empty visibility");
    }
    return result;
  }

  private static byte[] payload(byte[] body) {
    if (body == null || body.length > 2048) {
      throw new IllegalArgumentException("Oversized appearance request");
    }

    // A real account frame has an optional three-byte sequence trailer, excluded from the native
    // object.
    return body.length >= 3 && body[body.length - 2] == (byte) 0xaa && body[body.length - 1] == 0x55
        ? java.util.Arrays.copyOf(body, body.length - 3)
        : body;
  }

  public static java.util.List<org.jfzr.feature.AvatarDyes.Change> dyes(Packet packet) {
    if (packet == null || packet.opcode() != 0xB566) {
      throw new IllegalArgumentException("Wrong dye avatar opcode");
    }

    return decodeDyes(NativeRequestEnvelope.payload(packet, 16, 2048));
  }

  public static java.util.List<org.jfzr.feature.AvatarDyes.Change> dyes(byte[] body) {
    return decodeDyes(payload(body));
  }

  private static java.util.List<org.jfzr.feature.AvatarDyes.Change> decodeDyes(byte[] body) {
    var out = new java.util.ArrayList<org.jfzr.feature.AvatarDyes.Change>();
    var wire = new NativeWireCodec.Wire(body, null);
    // Both inner and outer native writers use the same MD5 type-name pointer initialized at
    // 0x023daaf0.
    wire.objects(
        "DyeAvatarInfos",
        "7ce804c3ad055c82c36ff80e34bab0c5",
        inputWire -> {
          int tab = (int) inputWire.u32("EquipTabType"), slot = (int) inputWire.i32("SlotIndex");
          var channels = new java.util.LinkedHashMap<Integer, Integer>();
          inputWire.list(
              "DyeChannelInfos",
              52878,
              localWire -> {
                int k = (int) localWire.i32("Key"), v = (int) localWire.i32("Value");
                if (channels.size() >= 4 || channels.put(k, v) != null) {
                  throw new IllegalArgumentException("Duplicate dye channel");
                }
              });
          if (out.size() >= 30) {
            throw new IllegalArgumentException("Excess dye targets");
          }
          out.add(
              new org.jfzr.feature.AvatarDyes.Change(tab, slot, java.util.Map.copyOf(channels)));
        });
    wire.finish();
    return java.util.List.copyOf(out);
  }

  private PlayerEquipInfoBuilder() {}

  public static byte[] build(
      byte[] inputPayload, String buildKey, String inputBuildKey, String localBuildKey) {
    if (inputPayload == null || inputPayload.length < 256) {
      return null;
    } else if (inputBuildKey != null
        && !inputBuildKey.isEmpty()
        && localBuildKey != null
        && !localBuildKey.isEmpty()) {
      byte[] currentPayload = "SIDECHARACTER1".getBytes(StandardCharsets.UTF_16LE);
      byte[] localPayload = "Default_Equip_GUN".getBytes(StandardCharsets.UTF_16LE);
      int currentIndexOf = indexOf(inputPayload, currentPayload, 0);
      int localIndexOf = indexOf(inputPayload, localPayload, 0);
      if (currentIndexOf < 0 || localIndexOf < 0) {
        return null;
      } else if (currentIndexOf > localIndexOf) {
        return null;
      } else {
        int number = currentIndexOf - 2;
        int currentNumber = localIndexOf - 2;
        ByteArrayOutputStream payloadStream = new ByteArrayOutputStream(inputPayload.length + 32);

        try {
          payloadStream.write(inputPayload, 0, number);
          writeWStrBody(payloadStream, inputBuildKey);
          int localNumber = currentIndexOf + currentPayload.length;
          payloadStream.write(inputPayload, localNumber, currentNumber - localNumber);
          writeWStrBody(payloadStream, localBuildKey);
          int number2 = localIndexOf + localPayload.length;
          payloadStream.write(inputPayload, number2, inputPayload.length - number2);
        } catch (IOException ioException) {
          return null;
        }

        return payloadStream.toByteArray();
      }
    } else {
      return null;
    }
  }

  private static void writeWStrBody(ByteArrayOutputStream payloadStream, String writeWStrBodyKey)
      throws IOException {
    String text = writeWStrBodyKey + "\u0000";
    byte[] currentPayload = text.getBytes(StandardCharsets.UTF_16LE);
    payloadStream.write(text.length() & 0xFF);
    payloadStream.write(text.length() >>> 8 & 0xFF);
    payloadStream.write(currentPayload);
  }

  private static int indexOf(byte[] index, byte[] inputIndex, int localIndex) {
    label24:
    for (int currentIndex = localIndex;
        currentIndex + inputIndex.length <= index.length;
        currentIndex++) {
      for (int index2 = 0; index2 < inputIndex.length; index2++) {
        if (index[currentIndex + index2] != inputIndex[index2]) {
          continue label24;
        }
      }

      return currentIndex;
    }

    return -1;
  }
}
