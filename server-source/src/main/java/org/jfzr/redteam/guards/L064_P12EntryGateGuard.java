/* 【模块职责】提供 P12 养成入口统一安全门禁：未实现背包操作码 fail-closed、主城存活态守卫、材料过期校验与背包同步附加。
 * 【上游入口与下游输出】供 P12InventoryTransformService、StarEngraveService、ReforgeDiceService、JewelSocketService 与 P12PetTransformBridge 挂载调用。
 * 【线程模型与不变量】无共享可变状态，线程安全；离线无通道且非 Stage.GAME 单测放行，在线会话严格执行主城存活与白名单 fail-closed。
 * 【安全修改指南（供人类与轻量 AI 阅读）】变更白名单或时间解析后运行 python3 server-source/build.py 与 java -ea org.jfzr.redteam.fuzz.L064_EnhanceEnchantFuzzTest。
 */

package org.jfzr.redteam.guards;

import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeFormatterBuilder;
import java.time.format.DateTimeParseException;
import java.time.temporal.ChronoField;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.jfzr.feature.P12InventoryTransformService;
import org.jfzr.feature.P12StockSaveBridge;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

/**
 * Self-contained security gate capsule for Phase 12 progression and inventory transform entry
 * points (L064 zero-conflict delivery).
 */
public final class L064_P12EntryGateGuard {
  private static final DateTimeFormatter SQLITE_UTC_FORMATTER =
      new DateTimeFormatterBuilder()
          .appendPattern("yyyy-MM-dd HH:mm:ss")
          .optionalStart()
          .appendFraction(ChronoField.NANO_OF_SECOND, 1, 9, true)
          .optionalEnd()
          .toFormatter();

  private static final Set<Integer> IMPLEMENTED_INVENTORY_OPCODES =
      Set.of(
          P12InventoryTransformService.OP_AVATAR_QUICKSLOT_LIST,
          P12InventoryTransformService.OP_SUMMON_NPC_PREPARE,
          P12InventoryTransformService.OP_REGIST_AVATAR_QUICKSLOT,
          P12InventoryTransformService.OP_INCREASE_BASE_STATUS,
          P12InventoryTransformService.OP_OVERRIDE_BASE_STATUS,
          P12InventoryTransformService.OP_SUMMON_NPC_BY_ITEM,
          P12InventoryTransformService.OP_UNLOCK_EQUIP_SLOT,
          P12InventoryTransformService.OP_PLAY_MINI_SLOT_GAME,
          P12InventoryTransformService.OP_ANSWER_QUIZ,
          P12InventoryTransformService.OP_REQUEST_RENAME,
          P12InventoryTransformService.OP_EQUIP_AVATAR_QUICKSLOT,
          P12InventoryTransformService.OP_OPEN_QUIZ_BOX,
          P12InventoryTransformService.OP_CHANGE_PET_STAT_PCT,
          P12InventoryTransformService.OP_SET_AUTO_PET_FOOD,
          P12InventoryTransformService.OP_OTHER_PLAYER_DETAIL,
          P12InventoryTransformService.OP_SEND_PARCEL_BOX,
          P12InventoryTransformService.OP_EXP_SUPPORT_ITEM,
          P12InventoryTransformService.OP_CHANGE_BASE_STATUS,
          P12InventoryTransformService.OP_CHANGE_EQUIP_NAME);

  private L064_P12EntryGateGuard() {}

  /** Returns whether the session represents an online game session (channel or {@code Stage.GAME}). */
  public static boolean isOnlineSession(Session session) {
    if (session == null) {
      return false;
    }
    return session.stage() == Stage.GAME || session.channel() != null;
  }

  /** Returns whether the {@code InventorySystem} opcode is on the implemented handler whitelist. */
  public static boolean isImplementedInventoryOp(int opcode) {
    return IMPLEMENTED_INVENTORY_OPCODES.contains(opcode);
  }

  /**
   * Fail-closed guard for unimplemented {@code InventorySystem} opcodes on online or missing
   * sessions. Sets {@code Result=1} in {@code overrides} and returns {@code true} when rejected so
   * the caller aborts before writing {@code p12_progression_state}.
   */
  public static boolean rejectUnimplementedOnlineInventoryOp(
      Session session, int opcode, Map<String, Object> overrides) {
    if (isImplementedInventoryOp(opcode)) {
      return false;
    }
    if (session != null && !isOnlineSession(session)) {
      return false;
    }
    if (overrides != null) {
      overrides.put("Result", 1);
    }
    return true;
  }

  /**
   * Enforces that online sessions ({@code stage == Stage.GAME} or active channel) are inside a town
   * ({@link Session#villageEntry()}) and alive ({@link Session#combatPlayerHp()} > 0.0). Offline
   * unit/regression sessions without channel and not in {@code Stage.GAME} are allowed through.
   */
  public static boolean requireTownAndAlive(Session session) {
    if (session == null) {
      return false;
    }
    if (!isOnlineSession(session)) {
      return true;
    }
    double hp = session.combatPlayerHp();
    return session.villageEntry() && Double.isFinite(hp) && hp > 0.0;
  }

  /**
   * Evaluates whether a {@code character_inventory.expire_time} value has expired at {@code now}.
   * Null or blank values never expire ({@code false}). Malformed non-blank timestamps fail closed
   * as expired ({@code true}).
   */
  public static boolean isMaterialExpired(String expireTimeIso, Instant now) {
    if (expireTimeIso == null || expireTimeIso.isBlank()) {
      return false;
    }
    Instant effectiveNow = now != null ? now : Instant.now();
    Instant expiresAt = parseExpireInstant(expireTimeIso.trim());
    if (expiresAt == null) {
      return true;
    }
    return !expiresAt.isAfter(effectiveNow);
  }

  /**
   * Attaches or merges consumed inventory slot updates under
   * {@link P12StockSaveBridge#STOCK_INVENTORY_SYNC_KEY} so {@code P12StockSyncSender} pushes 60812
   * backpack updates after commit.
   */
  public static void attachInventorySyncIfPresent(
      Map<String, Object> overrides, List<P12StockSaveBridge.InventorySlotSync> syncedSlots) {
    if (overrides == null || syncedSlots == null || syncedSlots.isEmpty()) {
      return;
    }
    List<P12StockSaveBridge.InventorySlotSync> merged = new ArrayList<>();
    Object existing = overrides.get(P12StockSaveBridge.STOCK_INVENTORY_SYNC_KEY);
    if (existing instanceof List<?> current) {
      for (Object item : current) {
        if (item instanceof P12StockSaveBridge.InventorySlotSync slotSync) {
          merged.add(slotSync);
        }
      }
    }
    merged.addAll(syncedSlots);
    overrides.put(P12StockSaveBridge.STOCK_INVENTORY_SYNC_KEY, List.copyOf(merged));
  }

  private static Instant parseExpireInstant(String text) {
    Instant parsed = tryParseInstant(text);
    if (parsed != null) {
      return parsed;
    }
    parsed = tryParseOffsetDateTime(text);
    if (parsed != null) {
      return parsed;
    }
    parsed = tryParseSqliteUtc(text);
    if (parsed != null) {
      return parsed;
    }
    return tryParseLocalDateOrDateTime(text);
  }

  private static Instant tryParseInstant(String text) {
    try {
      return Instant.parse(text);
    } catch (DateTimeParseException invalid) {
      return null;
    }
  }

  private static Instant tryParseOffsetDateTime(String text) {
    try {
      return OffsetDateTime.parse(text).toInstant();
    } catch (DateTimeParseException invalid) {
      return null;
    }
  }

  private static Instant tryParseSqliteUtc(String text) {
    try {
      return LocalDateTime.parse(text, SQLITE_UTC_FORMATTER).toInstant(ZoneOffset.UTC);
    } catch (DateTimeParseException invalid) {
      return null;
    }
  }

  private static Instant tryParseLocalDateOrDateTime(String text) {
    try {
      if (text.indexOf('T') >= 0) {
        return LocalDateTime.parse(text).toInstant(ZoneOffset.UTC);
      }
      return LocalDate.parse(text).atStartOfDay(ZoneOffset.UTC).toInstant();
    } catch (DateTimeParseException invalid) {
      return null;
    }
  }
}
