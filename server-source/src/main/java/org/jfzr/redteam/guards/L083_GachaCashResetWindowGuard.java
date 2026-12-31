/* 【模块职责】为商城付费重置扭蛋板提供事务内活动窗口与单调时钟防线胶囊，阻断非活动期扣费与改写盘面。
 * 【上游入口与下游输出】供 P12EntitlementTransactions.resetGachaBoardInTx 在扣点券前调用；复用 P12EventConfigStore 与 P12GachaBoardService 窗口契约。
 * 【线程模型与不变量】无状态静态守护；仅执行只读窗口检查并推进进程级单调高水位，未激活时抛出 BusinessRejectionException 触发外层事务回滚。
 * 【安全修改指南（供人类与轻量 AI 阅读）】变更校验口径后运行 L083_GachaCashResetWindowTest 与 P12GachaBoardRegression。
 */

package org.jfzr.redteam.guards;

import java.sql.Connection;
import java.sql.SQLException;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.feature.P12EventConfigStore;
import org.jfzr.feature.P12GachaBoardService;

/** 商城付费重置扭蛋板活动窗口防线胶囊（L083）。 */
public final class L083_GachaCashResetWindowGuard {

  private L083_GachaCashResetWindowGuard() {}

  /** 规范化扭蛋活动 ID；空值或空白回落至默认活动 ID。 */
  public static String normalizeEventId(String eventId) {
    if (eventId == null || eventId.isBlank()) {
      return P12GachaBoardService.DEFAULT_EVENT_ID;
    }
    return eventId.trim();
  }

  /**
   * 在数据库写事务内校验扭蛋活动窗口是否有效，并强制使用单调时钟防止系统时钟回拨绕过。
   *
   * @param conn 当前写事务数据库连接
   * @param eventId 扭蛋活动 ID（空值或空白自动回落至默认活动 ID）
   * @param wallNowMs 当前系统墙钟毫秒时间戳
   * @return 推进后的单调时钟毫秒时间戳
   * @throws SQLException 数据库读取异常
   * @throws BusinessRejectionException 当活动未配置、已关闭或已过期时抛出，触发事务回滚
   */
  public static long requireActiveGachaEventInTx(
      Connection conn, String eventId, long wallNowMs) throws SQLException {
    String safeEventId = normalizeEventId(eventId);
    long monotonicNow = P12EventConfigStore.monotonicNowMillis(wallNowMs);
    String configKey = P12GachaBoardService.eventConfigKey(safeEventId);
    if (!P12EventConfigStore.isEventActiveInTx(conn, configKey, monotonicNow)) {
      throw new BusinessRejectionException(
          "Inactive gacha event for cash reset: " + safeEventId);
    }
    return monotonicNow;
  }
}
