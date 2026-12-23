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

  static byte[] normalizeDeletedDateTime(
      byte[] inputPayload, long normalizeDeletedDateTimeId) {
    if (inputPayload == null) {
      return inputPayload;
    } else {
      byte[] buffer = new byte[] {24, -92};
      byte[] currentBuffer = new byte[] {-25, -29};
      int number = -1;
      long identifier = 0L;

      for (int index = 0; index + 12 <= inputPayload.length; index++) {
        if (inputPayload[index] == currentBuffer[0]
            && inputPayload[index + 1] == currentBuffer[1]) {
          int currentNumber = index + 4;

          for (int currentIndex = 0; currentIndex < 8; currentIndex++) {
            identifier |=
                (long) (inputPayload[currentNumber + currentIndex] & 255) << currentIndex * 8;
          }
        }

        if (inputPayload[index] == buffer[0] && inputPayload[index + 1] == buffer[1]) {
          number = index;
        }
      }

      if (number >= 0 && identifier > 0L) {
        long currentIdentifier =
            normalizeDeletedDateTimeId > 0L ? identifier + 259200000000L : 18618595200000000L;
        int localNumber = number + 4;

        for (int localIndex = 0; localIndex < 8; localIndex++) {
          inputPayload[localNumber + localIndex] =
              (byte) ((int) (currentIdentifier >>> localIndex * 8 & 255L));
        }

        return inputPayload;
      } else {
        return inputPayload;
      }
    }
  }

  static byte[] markDeletedOracle(byte[] inputPayload, long markDeletedOracleId) {
    if (inputPayload == null) {
      return inputPayload;
    } else {
      byte[] buffer = new byte[] {24, -92};
      int number = -1;

      for (int index = 0; index + 12 <= inputPayload.length; index++) {
        if (inputPayload[index] == buffer[0] && inputPayload[index + 1] == buffer[1]) {
          number = index;
        }
      }

      if (number >= 0) {
        long identifier = 19778166415000000L + markDeletedOracleId * 1000000L;
        int currentNumber = number + 4;

        for (int currentIndex = 0; currentIndex < 8; currentIndex++) {
          inputPayload[currentNumber + currentIndex] =
              (byte) ((int) (identifier >>> currentIndex * 8 & 255L));
        }
      }

      if (inputPayload.length > 0) {
        inputPayload[inputPayload.length - 1] = 1;
      }

      return inputPayload;
    }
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

  private static byte[] normalizeVillage(byte[] index, int normalizeVillageIndex) {
    String text = normalizeVillageIndex >= 15 ? "Ep02Village01" : "Ep01Village01";
    byte[] currentWstr = RoleTextFields.wstr(text);
    byte[] localWstr = RoleTextFields.wstr("Ep02Village01");
    byte[] wstr2 = RoleTextFields.wstr("Ep01Village01");

    for (int currentIndex = 0; currentIndex + currentWstr.length <= index.length; currentIndex++) {
      boolean enabled = true;
      boolean currentEnabled = true;

      for (int localIndex = 0; localIndex < localWstr.length; localIndex++) {
        if (index[currentIndex + localIndex] != localWstr[localIndex]) {
          enabled = false;
          break;
        }
      }

      if (enabled) {
        System.arraycopy(currentWstr, 0, index, currentIndex, currentWstr.length);
      } else {
        for (int index2 = 0; index2 < wstr2.length; index2++) {
          if (index[currentIndex + index2] != wstr2[index2]) {
            currentEnabled = false;
            break;
          }
        }

        if (currentEnabled) {
          System.arraycopy(currentWstr, 0, index, currentIndex, currentWstr.length);
        }
      }
    }

    return index;
  }
}
