// 【模块职责】组织角色列表的等级、币值、删除日期与村庄字段。
// 【上游入口与下游输出】RoleListBuilder 传入单角色持久化快照。
// 【线程模型与不变量】列表展示不修改余额、日期或所在场景。
// 【安全修改指南（供人类与轻量 AI 阅读）】测试新建角色、已有角色及本地化文本。
// Character list level, currency, deletion dates and village state.
package org.jfzr.protocol;



final class RoleRosterFields {
  private RoleRosterFields() {}

  static byte[] buildSyncProgress(String syncProgressKey, int syncProgressIndex) {
    byte[] currentWstr = RoleTextFields.wstr(syncProgressKey == null ? "" : syncProgressKey);
    byte[] buffer = new byte[currentWstr.length + 4];
    System.arraycopy(currentWstr, 0, buffer, 0, currentWstr.length);
    int length = currentWstr.length;
    buffer[length] = (byte) (syncProgressIndex & 0xFF);
    buffer[length + 1] = (byte) (syncProgressIndex >>> 8 & 0xFF);
    buffer[length + 2] = (byte) (syncProgressIndex >>> 16 & 0xFF);
    buffer[length + 3] = (byte) (syncProgressIndex >>> 24 & 0xFF);
    return buffer;
  }

  static byte[] normalizeDeletedDateTime(byte[] payload, long deletedId) {
    if (payload == null) {
      return null;
    }
    int deletionTag = -1;
    long identity = 0L;
    for (int offset = 0; offset + 12 <= payload.length; offset++) {
      if (payload[offset] == -25 && payload[offset + 1] == -29) {
        identity |= readTime(payload, offset + 4);
      }
      if (payload[offset] == 24 && payload[offset + 1] == -92) {
        deletionTag = offset;
      }
    }
    if (deletionTag >= 0 && identity > 0L) {
      long date = deletedId > 0L ? identity + 259200000000L : 18618595200000000L;
      writeTime(payload, deletionTag + 4, date);
    }
    return payload;
  }

  private static long readTime(byte[] payload, int offset) {
    long value = 0L;
    for (int index = 0; index < 8; index++) {
      value |= (long) (payload[offset + index] & 255) << index * 8;
    }
    return value;
  }

  private static void writeTime(byte[] payload, int offset, long value) {
    for (int index = 0; index < 8; index++) {
      payload[offset + index] = (byte) (value >>> index * 8);
    }
  }

  static byte[] markDeletedOracle(byte[] payload, long deletedId) {
    if (payload == null) {
      return null;
    }
    int deletionTag = -1;
    for (int offset = 0; offset + 12 <= payload.length; offset++) {
      if (payload[offset] == 24 && payload[offset + 1] == -92) {
        deletionTag = offset;
      }
    }
    if (deletionTag >= 0) {
      writeTime(payload, deletionTag + 4, 19778166415000000L + deletedId * 1000000L);
    }
    if (payload.length > 0) {
      payload[payload.length - 1] = 1;
    }
    return payload;
  }

  static byte[] setLevelInDetail(
      byte[] inputPayload,
      String setLevelInDetailKey,
      String inputSetLevelInDetailKey,
      int setLevelInDetailIndex) {
    byte[] currentRebuildAccountName =
        RoleListBuilder.rebuildAccountName(inputPayload, setLevelInDetailKey, inputSetLevelInDetailKey);
    Object[] arguments = RoleTextFields.readWstr(currentRebuildAccountName, 0);
    int number = (Integer) arguments[1];
    Object[] currentArguments = RoleTextFields.readWstr(currentRebuildAccountName, number);
    int currentNumber = number + (Integer) currentArguments[1];
    int localNumber = currentNumber + 4 + 4;
    if (localNumber > currentRebuildAccountName.length) {
      return currentRebuildAccountName;
    } else {
      currentRebuildAccountName[localNumber - 4] = (byte) (setLevelInDetailIndex & 0xFF);
      currentRebuildAccountName[localNumber - 3] = (byte) (setLevelInDetailIndex >>> 8 & 0xFF);
      currentRebuildAccountName[localNumber - 2] = (byte) (setLevelInDetailIndex >>> 16 & 0xFF);
      currentRebuildAccountName[localNumber - 1] = (byte) (setLevelInDetailIndex >>> 24 & 0xFF);
      return normalizeVillage(currentRebuildAccountName, setLevelInDetailIndex);
    }
  }

  static byte[] setGoldInDetail(byte[] inputPayload, long setGoldInDetailId) {
    Object[] arguments = RoleTextFields.readWstr(inputPayload, 0);
    int number = (Integer) arguments[1];
    Object[] currentArguments = RoleTextFields.readWstr(inputPayload, number);
    int currentNumber = number + (Integer) currentArguments[1];
    int localNumber = currentNumber + 12;
    if (localNumber + 4 > inputPayload.length) {
      return inputPayload;
    } else {
      inputPayload[localNumber] = (byte) ((int) (setGoldInDetailId & 255L));
      inputPayload[localNumber + 1] = (byte) ((int) (setGoldInDetailId >>> 8 & 255L));
      inputPayload[localNumber + 2] = (byte) ((int) (setGoldInDetailId >>> 16 & 255L));
      inputPayload[localNumber + 3] = (byte) ((int) (setGoldInDetailId >>> 24 & 255L));
      return inputPayload;
    }
  }

  private static byte[] normalizeVillage(byte[] payload, int level) {
    String village = level >= 15 ? "Ep02Village01" : "Ep01Village01";
    byte[] selected = RoleTextFields.wstr(village);
    byte[] second = RoleTextFields.wstr("Ep02Village01");
    byte[] first = RoleTextFields.wstr("Ep01Village01");
    for (int offset = 0; offset + selected.length <= payload.length; offset++) {
      if (matchesAt(payload, offset, second) || matchesAt(payload, offset, first)) {
        System.arraycopy(selected, 0, payload, offset, selected.length);
      }
    }
    return payload;
  }

  private static boolean matchesAt(byte[] payload, int offset, byte[] value) {
    for (int index = 0; index < value.length; index++) {
      if (payload[offset + index] != value[index]) {
        return false;
      }
    }
    return true;
  }
}
