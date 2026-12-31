// 【模块职责】声明换职原子卸装在背包目标页签空槽不足时抛出的业务异常。
// 【上游入口与下游输出】L003EquipmentCompatibilityService 抛出，转职编排层捕获并触发 WriteTxn 回滚与错误码映射。
// 【线程模型与不变量】不可变值对象；仅在检测到任意页签 freeSlots < pendingItems 时抛出，保证零部分写入。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更字段或错误码后同步运行 org.jfzr.expansion.L003EquipmentRollbackTest。

package org.jfzr.expansion.l003;

/** Business exception signaling insufficient bag slots to atomically unequip incompatible gear. */
public final class InsufficientInventorySpaceException extends RuntimeException {
  public static final String ERROR_CODE = "INVENTORY_FULL";

  private final String bagTabCode;
  private final int bagTabValue;
  private final int requiredSlots;
  private final int availableSlots;
  private final int capacity;

  public InsufficientInventorySpaceException(
      String bagTabCode, int bagTabValue, int requiredSlots, int availableSlots, int capacity) {
    super(
        "Insufficient inventory space in "
            + bagTabCode
            + " (tab="
            + bagTabValue
            + "): required="
            + requiredSlots
            + ", available="
            + availableSlots
            + ", capacity="
            + capacity);
    this.bagTabCode = bagTabCode;
    this.bagTabValue = bagTabValue;
    this.requiredSlots = requiredSlots;
    this.availableSlots = availableSlots;
    this.capacity = capacity;
  }

  public String errorCode() {
    return ERROR_CODE;
  }

  public String bagTabCode() {
    return bagTabCode;
  }

  public int bagTabValue() {
    return bagTabValue;
  }

  public int requiredSlots() {
    return requiredSlots;
  }

  public int availableSlots() {
    return availableSlots;
  }

  public int capacity() {
    return capacity;
  }
}
