/*
 * 【模块职责】按角色与版本封装可读装备快照。
 * 【上游入口与下游输出】EquipmentDao 构造；EquipmentBuilder 和 PlayerStatusCalculator 用槽、实例与属性。
 * 【线程模型与不变量】列表和映射复制后不可变，未知配置槽抛错，空装备可返回 null。
 * 【安全修改指南（供人类与轻量 AI 阅读）】比较未定义槽和定义但未穿戴的槽，不能混同装备实例与库存行。
 */
package org.jfzr.data.dao;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

public record EquipmentSnapshot(
    long characterId,
    List<EquipmentSnapshot.Item> items,
    String revision,
    Map<String, Integer> slotIndices) {
  public EquipmentSnapshot(
      long characterId,
      List<EquipmentSnapshot.Item> items,
      String revision,
      Map<String, Integer> slotIndices) {
    items = List.copyOf(items);
    slotIndices = Map.copyOf(slotIndices);
    this.characterId = characterId;
    this.items = items;
    this.revision = revision;
    this.slotIndices = slotIndices;
  }

  public EquipmentSnapshot(long identifier, List<EquipmentSnapshot.Item> itemList, String text) {
    this(identifier, itemList, text, Map.of("MAIN_WEAPON", 0));
  }

  public int slotIndex(String slotIndexKey) {
    Integer number = this.slotIndices.get(slotIndexKey);
    if (number == null) {
      throw new IllegalArgumentException("Unknown configured equipment slot: " + slotIndexKey);
    } else {
      return number;
    }
  }

  public EquipmentSnapshot.Item mainWeapon() {
    return this.item("MAIN_WEAPON");
  }

  public EquipmentSnapshot.Item item(String itemKey) {
    for (EquipmentSnapshot.Item currentItem : this.items) {
      if (currentItem.slot().equals(itemKey)) {
        return currentItem;
      }
    }

    return null;
  }

  public static record Item(
      String slot,
      long equipId,
      long inventoryId,
      String definitionId,
      Double panelAttackPower,
      int itemHash,
      long serial,
      int level,
      String grade,
      float durability,
      int stackCount,
      Map<String, Float> status,
      Map<String, Float> baseStatus,
      float maxDurability,
      int enhanceLevel,
      Map<String, Float> enhanceFactors) {
    public Item(
        String slot,
        long equipId,
        long inventoryId,
        String definitionId,
        Double panelAttackPower,
        int itemHash,
        long serial,
        int level,
        String grade,
        float durability,
        int stackCount,
        Map<String, Float> status,
        Map<String, Float> baseStatus,
        float maxDurability,
        int enhanceLevel,
        Map<String, Float> enhanceFactors) {
      status = Collections.unmodifiableMap(new LinkedHashMap(status));
      baseStatus = Collections.unmodifiableMap(new LinkedHashMap(baseStatus));
      enhanceFactors = Collections.unmodifiableMap(new LinkedHashMap(enhanceFactors));
      this.slot = slot;
      this.equipId = equipId;
      this.inventoryId = inventoryId;
      this.definitionId = definitionId;
      this.panelAttackPower = panelAttackPower;
      this.itemHash = itemHash;
      this.serial = serial;
      this.level = level;
      this.grade = grade;
      this.durability = durability;
      this.stackCount = stackCount;
      this.status = status;
      this.baseStatus = baseStatus;
      this.maxDurability = maxDurability;
      this.enhanceLevel = enhanceLevel;
      this.enhanceFactors = enhanceFactors;
    }
  }
}
