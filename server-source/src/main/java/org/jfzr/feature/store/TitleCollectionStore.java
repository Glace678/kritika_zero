package org.jfzr.feature.store;

import java.util.List;
import java.util.Map;
import java.util.Objects;
import org.jfzr.data.Database;
import org.jfzr.feature.CollectionPassiveService;
import org.jfzr.feature.TitleSelection;

/**
 * 角色称号槽位与账号图鉴收藏被动属性领域存储（Store）。
 * <p>提供已获称号佩戴切换、激活称号属性汇总，以及宠物/纹章/召唤/变身四大类收藏图鉴的幂等解锁与属性加成计算。
 */
public final class TitleCollectionStore {
  private final Database database;

  /** 构造称号与收藏被动领域 Store。 */
  public TitleCollectionStore(Database database) {
    this.database = Objects.requireNonNull(database, "database");
  }

  /** 设置或清空指定角色称号槽位佩戴的称号。 */
  public void selectTitle(long characterId, int slotIndex, String titleId) {
    TitleSelection.set(this.database, characterId, slotIndex, titleId);
  }

  /** 查询角色当前所有已佩戴称号槽位明细及属性映射。 */
  public List<TitleSelection.Entry> selectedTitles(long characterId) {
    return TitleSelection.selected(this.database, characterId);
  }

  /** 汇总角色当前佩戴称号提供的全部被动属性增量。 */
  public Map<String, Double> titleBonuses(long characterId) {
    return TitleSelection.bonuses(this.database, characterId);
  }

  /** 幂等解锁账号下的指定图鉴收藏条目。 */
  public boolean unlockCollection(
      String resourceRoot,
      long accountId,
      CollectionPassiveService.Category category,
      String collectionId) {
    return CollectionPassiveService.unlock(this.database, resourceRoot, accountId, category, collectionId);
  }

  /** 查询角色所属账号已解锁的全部图鉴键（{@code CATEGORY:id}）。 */
  public List<String> unlockedCollections(long characterId) {
    return CollectionPassiveService.unlockedForCharacter(this.database, characterId);
  }

  /** 汇总角色所属账号已解锁图鉴提供的全部被动属性加成。 */
  public Map<String, Double> collectionBonuses(String resourceRoot, long characterId) {
    return CollectionPassiveService.bonuses(this.database, resourceRoot, characterId);
  }
}
