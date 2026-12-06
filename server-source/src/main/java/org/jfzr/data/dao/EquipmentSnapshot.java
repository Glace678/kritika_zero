package org.jfzr.data.dao;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

public record EquipmentSnapshot(long characterId, List<EquipmentSnapshot.Item> items, String revision, Map<String, Integer> slotIndices) {
  public EquipmentSnapshot(long characterId, List<EquipmentSnapshot.Item> items, String revision, Map<String, Integer> slotIndices) {
    items = List.copyOf(items);
    slotIndices = Map.copyOf(slotIndices);
    this.characterId = characterId;
    this.items = items;
    this.revision = revision;
    this.slotIndices = slotIndices;
  }

  public EquipmentSnapshot(long var1, List<EquipmentSnapshot.Item> var3, String var4) {
    this(var1, var3, var4, Map.of("MAIN_WEAPON", 0));
  }

  public int slotIndex(String var1) {
    Integer var2 = this.slotIndices.get(var1);
    if (var2 == null) {
      throw new IllegalArgumentException("Unknown configured equipment slot: " + var1);
    } else {
      return var2;
    }
  }

  public EquipmentSnapshot.Item mainWeapon() {
    return this.item("MAIN_WEAPON");
  }

  public EquipmentSnapshot.Item item(String var1) {
    for (EquipmentSnapshot.Item var3 : this.items) {
      if (var3.slot().equals(var1)) {
        return var3;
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
    Map<String, Float> enhanceFactors
  ) {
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
      Map<String, Float> enhanceFactors
    ) {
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
