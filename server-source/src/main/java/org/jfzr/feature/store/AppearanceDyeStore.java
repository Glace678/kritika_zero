package org.jfzr.feature.store;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import org.jfzr.data.Database;
import org.jfzr.feature.AvatarDyes;
import org.jfzr.feature.WearPreferences;

/**
 * 外观、时装属性选择与染色领域持久化存储（Store）。
 * <p>聚合背包时装实例 {@code option_choice} 首次锁定写入、装备槽位隐藏偏好、
 * 时装部位显隐状态以及多通道染色调色盘持久化。
 */
public final class AppearanceDyeStore {
  private final Database database;

  /** 构造外观与染色领域 Store。 */
  public AppearanceDyeStore(Database database) {
    this.database = Objects.requireNonNull(database, "database");
  }

  /** 为未绑定属性的背包时装实例写入首次选定的属性词条编码。 */
  public void setOptionChoice(long inventoryId, String optionChoice) {
    try (Connection connection = this.database.open();
        PreparedStatement statement = connection.prepareStatement(
            "UPDATE character_inventory SET option_choice=? WHERE id=? AND (option_choice IS NULL OR option_choice='')")) {
      statement.setString(1, optionChoice);
      statement.setLong(2, inventoryId);
      statement.executeUpdate();
    } catch (Exception failure) {
      throw new IllegalStateException("写入时装属性选择失败", failure);
    }
  }

  /** 批量更新角色装备部位隐藏偏好。 */
  public void saveHiddenEquipment(long characterId, Map<Integer, Boolean> entries) {
    WearPreferences.setHidden(this.database, characterId, entries);
  }

  /** 读取角色已配置的隐藏装备部位列表。 */
  public List<Map<String, Object>> hiddenEquipment(long characterId) {
    return WearPreferences.hidden(this.database, characterId);
  }

  /** 读取角色时装栏位可见性偏好快照。 */
  public List<Map<String, Object>> avatarVisibility(long characterId) {
    return WearPreferences.avatar(this.database, characterId);
  }

  /** 查询指定已穿戴时装实例的各通道染色色号。 */
  public Map<Integer, Integer> dyePalette(long instanceId) {
    return AvatarDyes.palette(this.database, instanceId);
  }

  /** 在单事务内校验染色点数并提交多部位染色变更。 */
  public AvatarDyes.Wallet applyDye(long characterId, List<AvatarDyes.Change> changes) {
    return AvatarDyes.dye(this.database, characterId, changes);
  }
}
