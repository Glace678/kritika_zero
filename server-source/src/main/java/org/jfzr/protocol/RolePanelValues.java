// 【模块职责】组装技能槽、称号、状态与装备面板条目。
// 【上游入口与下游输出】角色列表构造器按原顺序读取面板字段。
// 【线程模型与不变量】只处理选中角色的快照，不持有账号级可变状态。
// 【安全修改指南（供人类与轻量 AI 阅读）】核对空数据、切换角色和正常多条目。
// Skill/slot, status, title and equipment projections.
package org.jfzr.protocol;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Map.Entry;
import org.jfzr.data.dao.ClassSkillDao;
import org.jfzr.data.dao.EquipmentSnapshot;
import org.jfzr.data.dao.QuickSlotDao;
import org.jfzr.data.dao.SkillInstanceDao;
import org.jfzr.feature.P12TownConvenienceService;
import org.jfzr.game.GameContext;
import org.jfzr.protocol.RoleBusinessFrames.Snapshot;

final class RolePanelValues {
  private final GameContext ctx;

  RolePanelValues(GameContext ctx) {
    this.ctx = ctx;
  }

  List<Map<String, Object>> skills(long skillsId, String skillsKey) {
    ClassSkillDao.SkillState skillState = this.ctx.classSkills().stateOf(skillsId, skillsKey);
    ArrayList entries = new ArrayList();

    try (Connection connection = this.ctx.database().open()) {
      for (int currentIndex = 0; currentIndex < skillState.ids().size(); currentIndex++) {
        String text = skillState.ids().get(currentIndex);
        entries.add(
            RoleAppearanceValues.m(
                "Value",
                SkillInstanceDao.value(
                    connection, skillsId, text, skillState.levels().get(currentIndex))));
      }
    } catch (Exception failure) {
      throw new IllegalStateException("Read stable skill instances failed", failure);
    }

    return RoleProtocolDefaults.skillSetKeys().stream()
        .map(
            number ->
                RoleAppearanceValues.m("Key", (long) number.intValue(), "Value", number == 0 ? entries : List.of()))
        .toList();
  }

  List<Map<String, Object>> quickSlots(RoleBusinessFrames.Snapshot inputSnapshot) {
    ArrayList entries = new ArrayList();
    new QuickSlotDao(this.ctx.database())
        .entries(inputSnapshot.character().id())
        .forEach(
            (number, entry) ->
                entries.add(
                    RoleAppearanceValues.m(
                        "Key",
                        (long) number.intValue(),
                        "Value",
                        RoleAppearanceValues.m("QuickSlotType", entry.type(), "Command", entry.command()))));
    return List.of(RoleAppearanceValues.m("Value", entries), RoleAppearanceValues.m("Value", List.of()));
  }

  long mastery(long masteryId) {
    try {
      long identifier;
      try (Connection connection = this.ctx.database().open();
          PreparedStatement findCharacterSkill =
              connection.prepareStatement(
                  "SELECT COALESCE(MAX(cs.level),0) FROM character_skill cs JOIN"
                      + " skill_level_growth_rule g ON g.skill_id=cs.skill_id WHERE"
                      + " cs.character_id=?"); ) {
        findCharacterSkill.setLong(1, masteryId);

        try (ResultSet rows = findCharacterSkill.executeQuery()) {
          identifier = rows.next() ? rows.getLong(1) : 0L;
        }
      }

      return identifier;
    } catch (SQLException sqlFailure) {
      return 0L;
    }
  }

  Map<String, Object> businessStatuses(RoleBusinessFrames.Snapshot inputSnapshot) {
    Map<String, EncryptedStatusNativeCodec.StatusValue> orderedLookup = new LinkedHashMap<>();

    try (Connection connection = this.ctx.database().open();
        PreparedStatement findRoleProtocolStatusType =
            connection.prepareStatement(
                "SELECT status_type FROM role_protocol_status_type WHERE status_key=?"); ) {
      readActorStatusDefaults(connection, orderedLookup);
      readClassStatusDefaults(connection, inputSnapshot, orderedLookup);
      readCalculatedStatuses(findRoleProtocolStatusType, inputSnapshot, orderedLookup);
    } catch (SQLException sqlFailure) {
      throw new IllegalStateException("Read status metadata failed", sqlFailure);
    }

    return (Map<String, Object>)
        EncryptedStatusNativeCodec.business(orderedLookup.values()).get("Status");
  }

  private static void readActorStatusDefaults(
      Connection connection, Map<String, EncryptedStatusNativeCodec.StatusValue> orderedLookup)
      throws SQLException {
    try (Statement statement = connection.createStatement();
        ResultSet rows =
            statement.executeQuery(
                "SELECT status_key,status_type,value FROM role_protocol_actor_status_default"
                    + " ORDER BY status_key"); ) {
      while (rows.next()) {
        String text = rows.getString(1);
        String currentText = rows.getString(2);
        String localText = rows.getString(3);
        EncryptedStatusNativeCodec.Kind currentKind = kind(currentText);
        Object currentValue;
        if (currentKind == EncryptedStatusNativeCodec.Kind.STRING) {
          currentValue = localText;
        } else if (currentKind == EncryptedStatusNativeCodec.Kind.BOOL) {
          currentValue = !localText.equals("0");
        } else if (currentKind == EncryptedStatusNativeCodec.Kind.FLOAT) {
          currentValue = Float.parseFloat(localText);
        } else {
          currentValue = (long) Double.parseDouble(localText);
        }

        orderedLookup.put(
            text, EncryptedStatusNativeCodec.StatusValue.named(text, currentKind, currentValue));
      }
    }
  }

  private static void readClassStatusDefaults(
      Connection connection,
      Snapshot inputSnapshot,
      Map<String, EncryptedStatusNativeCodec.StatusValue> orderedLookup)
      throws SQLException {
    try (PreparedStatement findClassActorStatusDefault =
        connection.prepareStatement(
            "SELECT status_key,status_type,value FROM class_actor_status_default WHERE class_id=?"
                + " ORDER BY status_key")) {
      findClassActorStatusDefault.setString(1, inputSnapshot.classCode());

      try (ResultSet currentRows = findClassActorStatusDefault.executeQuery()) {
        while (currentRows.next()) {
          String text2 = currentRows.getString(1);
          String text3 = currentRows.getString(2);
          String text4 = currentRows.getString(3);
          EncryptedStatusNativeCodec.Kind localKind = kind(text3);
          Object localValue = parseClassStatusValue(text2, text4, localKind);
          orderedLookup.put(
              text2, EncryptedStatusNativeCodec.StatusValue.named(text2, localKind, localValue));
        }
      }
    }
  }

  private static Object parseClassStatusValue(
      String text2, String text4, EncryptedStatusNativeCodec.Kind localKind) {
    Object localValue;
    if (localKind == EncryptedStatusNativeCodec.Kind.VECTOR) {
      double[] amounts = SdbSectorReader.parseVec(text4);
      if (amounts == null || amounts.length != 3) {
        throw new IllegalStateException("Invalid class vector status " + text2);
      }

      localValue =
          new EncryptedStatusNativeCodec.Vec3(
              (float) amounts[0], (float) amounts[1], (float) amounts[2]);
    } else if (localKind == EncryptedStatusNativeCodec.Kind.STRING) {
      localValue = text4;
    } else if (localKind == EncryptedStatusNativeCodec.Kind.BOOL) {
      localValue = text4.equalsIgnoreCase("true") || text4.equals("1");
    } else if (localKind == EncryptedStatusNativeCodec.Kind.FLOAT) {
      localValue = Float.parseFloat(text4);
    } else {
      localValue = (long) Double.parseDouble(text4);
    }

    return localValue;
  }

  private static void readCalculatedStatuses(
      PreparedStatement findRoleProtocolStatusType,
      Snapshot inputSnapshot,
      Map<String, EncryptedStatusNativeCodec.StatusValue> orderedLookup)
      throws SQLException {
    for (Entry entry : inputSnapshot.statuses().entrySet()) {
      findRoleProtocolStatusType.setString(1, (String) entry.getKey());

      try (ResultSet localRows = findRoleProtocolStatusType.executeQuery()) {
        if (!localRows.next()) {
          throw new IllegalStateException(
              "Missing numeric status metadata " + (String) entry.getKey());
        }

        String text5 = localRows.getString(1);

        EncryptedStatusNativeCodec.Kind kind2 =
            switch (text5) {
              case "Float" -> EncryptedStatusNativeCodec.Kind.FLOAT;
              case "Int64" -> EncryptedStatusNativeCodec.Kind.INT64;
              case "Int" -> EncryptedStatusNativeCodec.Kind.INT;
              default ->
                  throw new IllegalArgumentException("Non-numeric calculated status " + text5);
            };
        Object value2;
        if (kind2 == EncryptedStatusNativeCodec.Kind.FLOAT) {
          value2 = ((Double) entry.getValue()).floatValue();
        } else {
          value2 = ((Double) entry.getValue()).longValue();
        }

        orderedLookup.put(
            (String) entry.getKey(),
            EncryptedStatusNativeCodec.StatusValue.named((String) entry.getKey(), kind2, value2));
      }
    }
  }

  private static EncryptedStatusNativeCodec.Kind kind(String kindKey) {
    return switch (kindKey) {
      case "String" -> EncryptedStatusNativeCodec.Kind.STRING;
      case "Bool" -> EncryptedStatusNativeCodec.Kind.BOOL;
      case "Float" -> EncryptedStatusNativeCodec.Kind.FLOAT;
      case "Int" -> EncryptedStatusNativeCodec.Kind.INT;
      case "Int64" -> EncryptedStatusNativeCodec.Kind.INT64;
      case "Vector" -> EncryptedStatusNativeCodec.Kind.VECTOR;
      default ->
          throw new IllegalArgumentException("Unsupported status initializer type " + kindKey);
    };
  }

  List<Map<String, Object>> render(RoleBusinessFrames.Snapshot inputSnapshot) {
    ArrayList entries = new ArrayList();
    List<EquipmentSnapshot.Item> items = inputSnapshot.equipment().items();
    Map<Long, String> givenNames =
        items.isEmpty() ? Map.of() : loadEquipGivenNames(inputSnapshot.character().id());

    for (EquipmentSnapshot.Item item : items) {
      entries.add(
          RoleAppearanceValues.m(
              "Key",
              RoleAppearanceValues.m("Tab", 0L, "Slot", (long) inputSnapshot.equipment().slotIndex(item.slot())),
              "Value",
              RoleAppearanceValues.m(
                  "ItemId",
                  item.definitionId(),
                  "OptionId",
                  "",
                  "EnhanceLevel",
                  (long) item.enhanceLevel(),
                  "Durability",
                  item.durability(),
                  "IsVisible",
                  1L,
                  "IsBroken",
                  item.durability() <= 0.0F ? 1L : 0L,
                  "GradeId",
                  item.grade(),
                  "GivenName",
                  givenNames.getOrDefault(item.serial(), ""),
                  "ChannelColors",
                  List.of(),
                  "PetInfoId",
                  "",
                  "PetExp",
                  0L)));
    }

    return entries;
  }

  private Map<Long, String> loadEquipGivenNames(long characterId) {
    if (this.ctx == null || this.ctx.database() == null || characterId <= 0L) {
      return Map.of();
    }
    try (Connection connection = this.ctx.database().open()) {
      return P12TownConvenienceService.loadEquipGivenNames(connection, characterId);
    } catch (SQLException sqlFailure) {
      throw new IllegalStateException("Read equipment given names failed", sqlFailure);
    }
  }

  List<Map<String, Object>> groups(
      Connection connection, EquipmentSnapshot equipmentSnapshot) throws SQLException {
    ArrayList entries = new ArrayList();

    try (Statement statement = connection.createStatement();
        ResultSet rows =
            statement.executeQuery(
                "SELECT tab_index,slot_count FROM role_protocol_equipment_group ORDER BY"
                    + " tab_index"); ) {
      while (rows.next()) {
        int number = rows.getInt(1);
        int currentNumber = rows.getInt(2);
        if (number != entries.size()) {
          throw new IllegalStateException("Non-contiguous equipment groups");
        }

        if (number >= RoleProtocolDefaults.equipmentGroupSlots().size()
            || currentNumber < RoleProtocolDefaults.equipmentGroupSlots().get(number)) {
          throw new IllegalStateException(
              "Equipment group lacks native client slots: " + number + " count=" + currentNumber);
        }

        List<Map<String, Object>> currentEntries =
            equipmentGroupSlots(equipmentSnapshot, number, currentNumber);
        entries.add(RoleAppearanceValues.m("Value", currentEntries));
      }
    }

    if (entries.size() != RoleProtocolDefaults.equipmentGroupSlots().size()) {
      throw new IllegalStateException("Missing role equipment groups");
    } else {
      return entries;
    }
  }

  private static List<Map<String, Object>> equipmentGroupSlots(
      EquipmentSnapshot equipmentSnapshot, int number, int currentNumber) {
    List<Map<String, Object>> currentEntries = new ArrayList<>();

    for (int currentIndex = 0; currentIndex < currentNumber; currentIndex++) {
      currentEntries.add(RoleAppearanceValues.m("Item", InventoryItemBusiness.empty()));
    }

    if (number == 0) {
      InventoryItemBusiness.P12Batch batch =
          InventoryItemBusiness.loadBatch(equipmentSnapshot.characterId());
      for (EquipmentSnapshot.Item item : equipmentSnapshot.items()) {
        int slotIndex = equipmentSnapshot.slotIndex(item.slot());
        if (slotIndex >= currentNumber) {
          throw new IllegalStateException("Equipment group lacks slot " + slotIndex);
        }

        currentEntries.set(slotIndex, RoleAppearanceValues.m("Item", InventoryItemBusiness.equipped(item, batch)));
      }
    }

    return currentEntries;
  }

  List<Map<String, Object>> selectedTitleIds(Snapshot role) {
    var data = new ArrayList<>(RoleProtocolDefaults.emptySelectedTitleIds());
    for (var title :
        org.jfzr.feature.TitleSelection.selected(this.ctx.database(), role.character().id())) {
      data.set(title.slot(), RoleAppearanceValues.m("Value", title.id()));
    }
    return data;
  }

  List<Map<String, Object>> selectedTitleValues(Snapshot role) {
    var data = new ArrayList<>(RoleProtocolDefaults.emptySelectedTitles());
    for (var title :
        org.jfzr.feature.TitleSelection.selected(this.ctx.database(), role.character().id())) {
      var status =
          new java.util.TreeMap<>(title.status())
              .entrySet().stream()
                  .map(entry -> RoleAppearanceValues.m("Key", entry.getKey(), "Value", entry.getValue()))
                  .toList();
      data.set(
          title.slot(),
          RoleAppearanceValues.m(
              "Value",
              RoleAppearanceValues.m(
                  "TitleId",
                  title.id(),
                  "OidTitle",
                  title.oid(),
                  "Status",
                  status,
                  "EventOptions",
                  List.of(),
                  "PeriodOption",
                  RoleAppearanceValues.m("Status", List.of(), "EventOptions", List.of(), "ExpirationTime", 0L),
                  "ExpirationTime",
                  271389657600000000L)));
    }
    return data;
  }
}
