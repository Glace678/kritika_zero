/* 【模块职责】复用 L062 跨角色附魔隔离守卫，补齐仓库状态/强化系数透传并统一封装仓库与邮件预览编码。
 * 【上游入口与下游输出】供 BankSync.encodeItem 与 MailSync.writeEscrowedPreview 次日 1 行接线调用；输出 10 参数 NativeItemCodec 线协议字节。
 * 【线程模型与不变量】无状态纯函数与只读查询；拒绝 characterId <= 0，绕开 9 参数 NativeItemCodec.basic，保留仓库 status/EnhanceFactors 与邮件 EnhanceLevel/Durability 语义。
 * 【安全修改指南（供人类与轻量 AI 阅读）】修改后运行 server-source/build.py、L064_BankMailEnchantLeakTest 与 L062_CrossCharEnchantIsolationTest。
 */

package org.jfzr.redteam.guards;

import java.time.LocalDateTime;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import org.jfzr.data.Database;
import org.jfzr.economy.BankService;
import org.jfzr.economy.MailService;
import org.jfzr.protocol.InventoryItemBusiness;
import org.jfzr.protocol.ItemHash;
import org.jfzr.protocol.NativeItemCodec;

public final class L064_BankMailEnchantLeakGuard {
  private static final long NO_LOCK =
      ChronoUnit.MICROS.between(
          LocalDateTime.of(1400, 1, 1, 0, 0), LocalDateTime.of(1900, 1, 1, 0, 0));
  private static final long NEVER =
      ChronoUnit.MICROS.between(
          LocalDateTime.of(1400, 1, 1, 0, 0), LocalDateTime.of(9999, 12, 31, 0, 0));

  private L064_BankMailEnchantLeakGuard() {}

  public static byte[] encodeScopedBankItem(
      long ownerCharacterId,
      BankService.BankItem item,
      Map<String, Float> status,
      Map<String, Float> enhanceFactors) {
    L062_CrossCharEnchantIsolationGuard.requireScopedOwner(ownerCharacterId);
    return encodeBankItemWithEnchants(item, status, enhanceFactors, List.of());
  }

  public static byte[] encodeScopedBankItem(
      long ownerCharacterId,
      BankService.BankItem item,
      Map<String, Float> status,
      Map<String, Float> enhanceFactors,
      Database db) {
    L062_CrossCharEnchantIsolationGuard.requireScopedOwner(ownerCharacterId);
    if (item == null) {
      return NativeItemCodec.encode(InventoryItemBusiness.empty());
    }
    List<Map<String, Object>> ownEnchants =
        L062_CrossCharEnchantIsolationGuard.loadBankExtWireEnchants(db, item.id());
    return encodeBankItemWithEnchants(item, status, enhanceFactors, ownEnchants);
  }

  public static byte[] encodeScopedMailPreview(
      long ownerCharacterId, MailService.AttachmentItem att, String bindType) {
    return L062_CrossCharEnchantIsolationGuard.encodeScopedMailPreview(
        ownerCharacterId, att, 0.0f, 0.0f, bindType, List.of());
  }

  private static byte[] encodeBankItemWithEnchants(
      BankService.BankItem item,
      Map<String, Float> status,
      Map<String, Float> enhanceFactors,
      List<Map<String, Object>> ownEnchants) {
    if (item == null) {
      return NativeItemCodec.encode(InventoryItemBusiness.empty());
    }
    if (item.itemId() == null || item.itemId().isBlank()) {
      throw new IllegalArgumentException("Bank item must have a non-blank itemId");
    }
    float currentDurability = (float) item.durability();
    if (!Float.isFinite(currentDurability) || currentDurability < 0.0f) {
      throw new IllegalArgumentException(
          "Bank durability must be finite and non-negative: " + currentDurability);
    }
    String safeGrade = item.grade() == null ? "" : item.grade();
    Map<String, Float> safeStatus = status == null ? Map.of() : status;
    List<Map<String, Object>> safeEnchants =
        ownEnchants == null ? List.of() : List.copyOf(ownEnchants);
    Map<String, Object> map =
        NativeItemCodec.basic(
            ItemHash.of(item.itemId()),
            item.id(),
            item.stackCount(),
            safeGrade,
            currentDurability,
            currentDurability,
            safeStatus,
            NO_LOCK,
            NEVER,
            safeEnchants);
    map.put("EnhanceLevel", (long) item.enhanceLevel());
    if (enhanceFactors != null && !enhanceFactors.isEmpty()) {
      map.put("EnhanceFactors", floatEntries(enhanceFactors));
    }
    return NativeItemCodec.encode(map);
  }

  private static List<Map<String, Object>> floatEntries(Map<String, Float> lookup) {
    return new TreeMap<>(lookup)
        .entrySet().stream()
            .map(entry -> Map.<String, Object>of("Key", entry.getKey(), "Value", entry.getValue()))
            .toList();
  }
}
