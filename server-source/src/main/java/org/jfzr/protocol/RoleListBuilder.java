/* 【模块职责】处理角色列表投影及相关原生宽字符串、外观补丁。
 * 【上游入口与下游输出】ServerFrameCatalog、角色编解码器及场景编码器复用；含 0x3B88 静态身份段补丁。
 * 【线程模型与不变量】UTF-16 长度按码元；重写只应用给当前角色，不能覆写原始资料。
 * 【安全修改指南（供人类与轻量 AI 阅读）】变更身份或字符串时跑 zenith_native_journey.py 与 p4_feature_completion_e2e.py。
 */

package org.jfzr.protocol;

import java.io.ByteArrayOutputStream;
import java.util.ArrayList;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class RoleListBuilder {
  private static final int APPLE_ITEM_TAG = 24720;
  private static final int STATUS_TAG = 64627;
  private static final int ASSOC_ARRAY_TAG = 52878;
  private static final Logger log = LoggerFactory.getLogger(RoleListBuilder.class);
  public static final long DELETE_GRACE_US = 259200000000L;
  public static final long CLIENT_NOW_TICKS = 19778166415000000L;
  public static final long DELETED_SENTINEL_TICKS = 18618595200000000L;

  private RoleListBuilder() {}

  // UTF-16 strings, endian integers and byte-array joins.
  public static byte[] wstr(String wstrKey) { return RoleTextFields.wstr(wstrKey); }
  public static Object[] readWstr(byte[] inputPayload, int offset) {
    return RoleTextFields.readWstr(inputPayload, offset);
  }
  public static int wstrLen(byte[] inputPayload, int wstrLenIndex) {
    return RoleTextFields.wstrLen(inputPayload, wstrLenIndex);
  }
  public static byte[] replaceEqualLengthWString(
      byte[] inputPayload,
      String replaceEqualLengthWStringKey,
      String inputReplaceEqualLengthWStringKey) {
    return RoleTextFields.replaceEqualLengthWString(inputPayload, replaceEqualLengthWStringKey,
        inputReplaceEqualLengthWStringKey);
  }
  public static byte[] replaceAllWStrings(
      byte[] inputPayload, String replaceAllWStringsKey, String inputReplaceAllWStringsKey) {
    return RoleTextFields.replaceAllWStrings(inputPayload, replaceAllWStringsKey,
        inputReplaceAllWStringsKey);
  }
  public static byte[] replaceWStringPrefix(
      byte[] inputPayload, String replaceWStringPrefixKey, String inputReplaceWStringPrefixKey) {
    return RoleTextFields.replaceWStringPrefix(inputPayload, replaceWStringPrefixKey,
        inputReplaceWStringPrefixKey);
  }
  private static int readU32(byte[] inputPayload,
      int offset) { return RoleTextFields.readU32(inputPayload, offset); }
  private static byte[] slice(byte[] inputPayload, int sliceIndex, int inputSliceIndex) {
    return RoleTextFields.slice(inputPayload, sliceIndex, inputSliceIndex);
  }
  private static byte[] join(List<byte[]> inputEntries) { return RoleTextFields.join(inputEntries); }

  // Declared equipment slots and index validation.
  public static byte[] retargetEquipPayload(
      byte[] inputPayload, int retargetEquipPayloadIndex, float amount) {
    return RoleEquipmentSlots.retargetEquipPayload(inputPayload, retargetEquipPayloadIndex, amount);
  }
  public static byte[] patchSetEquipment(
      byte[] inputPayload, String patchSetEquipmentKey, int patchSetEquipmentIndex) {
    return RoleEquipmentSlots.patchSetEquipment(inputPayload, patchSetEquipmentKey, patchSetEquipmentIndex);
  }
  public static byte[] patchSetEquipment(
      byte[] inputPayload,
      String patchSetEquipmentKey,
      int patchSetEquipmentIndex,
      boolean enabled) {
    return RoleEquipmentSlots.patchSetEquipment(inputPayload, patchSetEquipmentKey,
        patchSetEquipmentIndex, enabled);
  }
  public static byte[] patchSetEquipment(
      byte[] inputPayload,
      String patchSetEquipmentKey,
      int patchSetEquipmentIndex,
      boolean enabled,
      int[] numbers) {
    return RoleEquipmentSlots.patchSetEquipment(inputPayload, patchSetEquipmentKey,
        patchSetEquipmentIndex, enabled, numbers);
  }
  public static int setEquipmentPayloadOffset(byte[] inputPayload) {
    return RoleEquipmentSlots.setEquipmentPayloadOffset(inputPayload);
  }
  public static byte[] clearEquipSlotAsEmptyWString(byte[] inputPayload, int number) {
    return RoleEquipmentSlots.clearEquipSlotAsEmptyWString(inputPayload, number);
  }

  // First-party equipment list and class-presentation views.
  public static byte[] buildSetEquipment(
      String setEquipmentKey,
      int setEquipmentIndex,
      String inputSetEquipmentKey,
      byte[] inputPayload) {
    return RoleEquipmentFrames.buildSetEquipment(setEquipmentKey, setEquipmentIndex,
        inputSetEquipmentKey, inputPayload);
  }
  public static String weaponTemplateForClass(String weaponTemplateForClassKey) {
    return RoleEquipmentFrames.weaponTemplateForClass(weaponTemplateForClassKey);
  }
  public static byte[] extractEquipmentTail(byte[] inputPayload, int equipmentTailIndex) {
    return RoleEquipmentFrames.extractEquipmentTail(inputPayload, equipmentTailIndex);
  }
  public static byte[] buildClassEquipFrame(
      byte[] inputPayload,
      int classEquipFrameIndex,
      String classEquipFrameKey,
      String inputClassEquipFrameKey) {
    return RoleEquipmentFrames.buildClassEquipFrame(inputPayload, classEquipFrameIndex,
        classEquipFrameKey, inputClassEquipFrameKey);
  }
  public static byte[] buildClassEquipFrame(
      byte[] inputPayload,
      int classEquipFrameIndex,
      String classEquipFrameKey,
      String inputClassEquipFrameKey,
      String localClassEquipFrameKey) {
    return RoleEquipmentFrames.buildClassEquipFrame(inputPayload, classEquipFrameIndex,
        classEquipFrameKey, inputClassEquipFrameKey, localClassEquipFrameKey);
  }

  // Pose, class presentation and stat display fields.
  public static byte[] patchCreatePlayer(
      byte[] inputPayload,
      int patchCreatePlayerIndex,
      String patchCreatePlayerKey,
      String inputPatchCreatePlayerKey) {
    return RoleAppearanceFrames.patchCreatePlayer(inputPayload, patchCreatePlayerIndex,
        patchCreatePlayerKey, inputPatchCreatePlayerKey);
  }
  public static byte[] patchCreatePlayerForClass(
      byte[] inputPayload,
      int patchCreatePlayerForClassIndex,
      String patchCreatePlayerForClassKey,
      String inputPatchCreatePlayerForClassKey,
      int inputPatchCreatePlayerForClassIndex,
      byte[] localPayload) {
    return RoleAppearanceFrames.patchCreatePlayerForClass(inputPayload, patchCreatePlayerForClassIndex,
        patchCreatePlayerForClassKey, inputPatchCreatePlayerForClassKey,
        inputPatchCreatePlayerForClassIndex, localPayload);
  }
  public static byte[] patchCreatePlayerPosition(
      byte[] inputPayload, float amount, float inputAmount, float localAmount) {
    return RoleAppearanceFrames.patchCreatePlayerPosition(inputPayload, amount, inputAmount, localAmount);
  }
  public static int createPlayerPosOffset(byte[] inputPayload) {
    return RoleAppearanceFrames.createPlayerPosOffset(inputPayload);
  }
  public static byte[] patchAppleItemUid(byte[] inputPayload, int[] numbers) {
    return RoleAppearanceFrames.patchAppleItemUid(inputPayload, numbers);
  }
  public static byte[] patchStatusFloat(
      byte[] inputPayload, String patchStatusFloatKey, float amount) {
    return RoleAppearanceFrames.patchStatusFloat(inputPayload, patchStatusFloatKey, amount);
  }

  // Display-only equipped wardrobe projection.
  static byte[] withWardrobe(
      org.jfzr.game.GameContext ctx,
      java.util.Map<String, Wardrobe> known,
      int op,
      byte[] original) {
    return RoleWardrobeView.withWardrobe(ctx, known, op, original);
  }

  // Character list level, currency, deletion dates and village state.
  public static byte[] buildSyncProgress(String syncProgressKey, int syncProgressIndex) {
    return RoleRosterFields.buildSyncProgress(syncProgressKey, syncProgressIndex);
  }
  public static byte[] normalizeDeletedDateTime(
      byte[] inputPayload, long normalizeDeletedDateTimeId) {
    return RoleRosterFields.normalizeDeletedDateTime(inputPayload, normalizeDeletedDateTimeId);
  }
  public static byte[] markDeletedOracle(byte[] inputPayload, long markDeletedOracleId) {
    return RoleRosterFields.markDeletedOracle(inputPayload, markDeletedOracleId);
  }
  public static byte[] setLevelInDetail(
      byte[] inputPayload,
      String setLevelInDetailKey,
      String inputSetLevelInDetailKey,
      int setLevelInDetailIndex) {
    return RoleRosterFields.setLevelInDetail(inputPayload, setLevelInDetailKey, inputSetLevelInDetailKey,
        setLevelInDetailIndex);
  }
  public static byte[] setGoldInDetail(byte[] inputPayload, long setGoldInDetailId) {
    return RoleRosterFields.setGoldInDetail(inputPayload, setGoldInDetailId);
  }

  public static byte[] build3B88(byte[] inputPayload, RoleListBuilder.Ident ident) {
    ArrayList currentEntries = new ArrayList();
    int number = 0;
    int currentWstrLen = wstrLen(inputPayload, number);
    currentEntries.add(wstr(ident.account()));
    number += currentWstrLen;
    currentEntries.add(slice(inputPayload, number, number + 4));
    number += 4;
    int localWstrLen = wstrLen(inputPayload, number);
    currentEntries.add(wstr(ident.name()));
    number += localWstrLen;
    int currentFrameUid = ident.frameUid() != 0 ? ident.frameUid() : readU32(inputPayload, number);
    byte[] buffer = new byte[8];
    buffer[0] = (byte) (currentFrameUid & 0xFF);
    buffer[1] = (byte) (currentFrameUid >>> 8 & 0xFF);
    buffer[2] = (byte) (currentFrameUid >>> 16 & 0xFF);
    buffer[3] = (byte) (currentFrameUid >>> 24 & 0xFF);
    if (ident.deleteRemainingSec() > 0L) {
      long currentDeleteRemainingSec = ident.deleteRemainingSec();
      buffer[4] = (byte) ((int) (currentDeleteRemainingSec & 255L));
      buffer[5] = (byte) ((int) (currentDeleteRemainingSec >>> 8 & 255L));
      buffer[6] = (byte) ((int) (currentDeleteRemainingSec >>> 16 & 255L));
      buffer[7] = (byte) ((int) (currentDeleteRemainingSec >>> 24 & 255L));
    } else {
      System.arraycopy(inputPayload, number + 4, buffer, 4, 4);
    }

    currentEntries.add(buffer);
    number += 8;
    int wstrLen2 = wstrLen(inputPayload, number);
    Object[] arguments = readWstr(inputPayload, number);
    String text = ident.deleteRemainingSec() > 0L ? "DELETING" : (String) arguments[0];
    currentEntries.add(wstr(text));
    number += wstrLen2;
    int wstrLen3 = wstrLen(inputPayload, number);
    currentEntries.add(wstr(ident.classCode()));
    number += wstrLen3;
    currentEntries.add(slice(inputPayload, number, inputPayload.length));
    return join(currentEntries);
  }

  public static byte[] rebuildJoinVillage(
      byte[] inputPayload,
      String rebuildJoinVillageKey,
      String inputRebuildJoinVillageKey,
      int rebuildJoinVillageIndex) {
    if (inputPayload != null && inputPayload.length >= 4) {
      Object[] arguments = readWstr(inputPayload, 2);
      int number = 2 + (Integer) arguments[1];
      Object[] currentArguments = readWstr(inputPayload, number);
      int currentNumber = number + (Integer) currentArguments[1];
      ByteArrayOutputStream payloadStream = new ByteArrayOutputStream(inputPayload.length + 16);
      payloadStream.write(rebuildJoinVillageIndex & 0xFF);
      payloadStream.write(rebuildJoinVillageIndex >>> 8 & 0xFF);
      payloadStream.writeBytes(
          wstr(
              rebuildJoinVillageKey != null && !rebuildJoinVillageKey.isBlank()
                  ? rebuildJoinVillageKey
                  : (String) arguments[0]));
      payloadStream.writeBytes(
          wstr(
              inputRebuildJoinVillageKey != null && !inputRebuildJoinVillageKey.isBlank()
                  ? inputRebuildJoinVillageKey
                  : (String) currentArguments[0]));
      payloadStream.write(inputPayload, currentNumber, inputPayload.length - currentNumber);
      return payloadStream.toByteArray();
    } else {
      return inputPayload;
    }
  }

  public static byte[] rebuildJoinVillage(
      byte[] inputPayload, String rebuildJoinVillageKey, String inputRebuildJoinVillageKey) {
    return inputPayload != null && inputPayload.length >= 4
        ? rebuildJoinVillage(
            inputPayload,
            rebuildJoinVillageKey,
            inputRebuildJoinVillageKey,
            inputPayload[0] & 255 | (inputPayload[1] & 255) << 8)
        : inputPayload;
  }

  public static byte[] rebuildAccountName(
      byte[] inputPayload, String rebuildAccountNameKey, String inputRebuildAccountNameKey) {
    int currentWstrLen = wstrLen(inputPayload, 0);
    int localWstrLen = wstrLen(inputPayload, currentWstrLen);
    ArrayList currentEntries = new ArrayList();
    currentEntries.add(wstr(rebuildAccountNameKey));
    currentEntries.add(wstr(inputRebuildAccountNameKey));
    currentEntries.add(slice(inputPayload, currentWstrLen + localWstrLen, inputPayload.length));
    return join(currentEntries);
  }

  record Wardrobe(long character, List<org.jfzr.feature.Phase3Gear.Worn> items) {}

  public static record Ident(
      String account,
      String name,
      String classCode,
      int seq,
      int frameUid,
      long deleteRemainingSec) {
    public Ident(String text, String inputText, String localText, int number, int inputNumber) {
      this(text, inputText, localText, number, inputNumber, 0L);
    }
  }
}
