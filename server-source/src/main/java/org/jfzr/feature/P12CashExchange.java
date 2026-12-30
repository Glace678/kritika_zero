// 【模块职责】买卖挂牌、撤销与金币兑换。
// 【上游入口与下游输出】P12EconomyService 分派，保持原公开签名、货币类型、写入顺序和事务。
// 【线程模型与不变量】不创建额外线程或连接；沿用进场状态、消费校验与回滚策略。
// 【安全修改指南】使用隔离虚拟角色的既有商店和守恒回归，不改经济数值或正式数据。

package org.jfzr.feature;

import java.util.Map;
import org.jfzr.economy.zenith.EconomyEnvelope;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.session.Session;
import static org.jfzr.feature.P12EconomyService.OP_CASH_EXCHANGE_BUY_GOLD;
import static org.jfzr.feature.P12EconomyService.OP_CASH_EXCHANGE_BUY_INFO;
import static org.jfzr.feature.P12EconomyService.OP_CASH_EXCHANGE_GOLD_LIST;
import static org.jfzr.feature.P12EconomyService.OP_CASH_EXCHANGE_MY_LIST;
import static org.jfzr.feature.P12EconomyService.OP_CASH_EXCHANGE_REGISTER;
import static org.jfzr.feature.P12EconomyService.OP_CASH_EXCHANGE_UNREGISTER;

final class P12CashExchange {
  private P12CashExchange() {}

  static boolean handleCashExchange(
      P12WaveStateDao stateDao,
      int characterId,
      Session clientSession,
      Packet packet,
      Map<String, Object> overrides) {
    int opcode = packet.opcode();
    boolean mutation = opcode == OP_CASH_EXCHANGE_REGISTER || opcode == OP_CASH_EXCHANGE_BUY_GOLD
        || opcode == OP_CASH_EXCHANGE_UNREGISTER;
    if (mutation && clientSession.channel() != null && P12StockSaveBridge.isEnabled()
        && !P12StockSaveBridge.hasStockOwner(stateDao, characterId)) {
      overrides.put("Result", 1);
      return true;
    }
    if (opcode == OP_CASH_EXCHANGE_MY_LIST || opcode == OP_CASH_EXCHANGE_GOLD_LIST) {
      boolean all = opcode == OP_CASH_EXCHANGE_GOLD_LIST;
      double[] stats = stateDao.loadCashExchangeSummary(characterId, all);
      overrides.put("MinExchangeRate", (float) stats[2]);
      overrides.put("MaxExchangeRate", (float) stats[3]);
      overrides.put("AvgExchangeRate", (float) stats[4]);
      overrides.put("TotalGoldCount", (long) stats[1]);
      overrides.put("TotalPage", 1);
      return true;
    }
    if (opcode == OP_CASH_EXCHANGE_REGISTER) {
      return handleCashExchangeRegister(stateDao, characterId, clientSession, packet, overrides);
    }
    if (opcode == OP_CASH_EXCHANGE_UNREGISTER) {
      return handleCashExchangeUnregister(stateDao, characterId, clientSession, packet, overrides);
    }
    if (opcode == OP_CASH_EXCHANGE_BUY_INFO) {
      double[] stats = stateDao.loadCashExchangeSummary(characterId, true);
      float avgRate = (float) stats[4];
      overrides.put("SalePrice", 100L);
      overrides.put("Gold", Math.max(10000L, (long) stats[1]));
      overrides.put("Rate", avgRate);
      overrides.put("AverageRate", avgRate);
      return true;
    }
    if (opcode == OP_CASH_EXCHANGE_BUY_GOLD) {
      return handleCashExchangeBuyGold(stateDao, characterId, clientSession, packet, overrides);
    }
    return false;
  }

  private static boolean handleCashExchangeUnregister(
      P12WaveStateDao stateDao,
      int characterId,
      Session clientSession,
      Packet packet,
      Map<String, Object> overrides) {
    byte[] body = EconomyEnvelope.body(clientSession, packet, 8, 8);
    long orderId = body == null ? 0L : new PacketReader(body).u64();
    if (orderId <= 0L) {
      overrides.put("Result", 1);
      return true;
    }
    P12StockSaveBridge.StockActionResult stock =
        P12StockSaveBridge.unregisterCashExchangeGoldAtomic(stateDao, characterId, orderId);
    if (stock.rejected()) {
      overrides.put("Result", 1);
    } else if (stock.applied()) {
      overrides.put(P12StockSaveBridge.STOCK_GOLD_SYNC_KEY, Boolean.TRUE);
    } else {
      stateDao.updateCashExchangeStatus(orderId, characterId, "CANCELLED");
    }
    overrides.put("OidCashExchange", orderId);
    return true;
  }

  private static boolean handleCashExchangeRegister(
      P12WaveStateDao stateDao,
      int characterId,
      Session clientSession,
      Packet packet,
      Map<String, Object> overrides) {
    int length = clientSession.channel() == null && packet.bodyLength() == 8 ? 8 : 12;
    byte[] body = EconomyEnvelope.body(clientSession, packet, length, length);
    if (body == null) {
      overrides.put("Result", 1);
      return true;
    }
    var reader = new PacketReader(body);
    long goldAmount = (int) reader.u32();
    long salePrice = (int) reader.u32();
    if (goldAmount <= 0 || salePrice <= 0 || reader.remaining() == 4 && (int) reader.u32() < 0) {
      overrides.put("Result", 1);
      return true;
    }
    float rate = (float) ((double) goldAmount / salePrice);
    P12StockSaveBridge.StockActionResult stock =
        P12StockSaveBridge.registerQuotedGoldAtomic(stateDao, characterId, goldAmount, salePrice);
    if (stock.rejected()) {
      overrides.put("Result", 1);
      return true;
    }
    if (stock.applied()) {
      overrides.put(P12StockSaveBridge.STOCK_GOLD_SYNC_KEY, Boolean.TRUE);
    }
    long orderId =
        stock.applied()
            ? stock.primaryId()
            : stateDao.insertCashExchangeOrder(characterId, goldAmount, rate, "LISTED");
    String seller = clientSession.account() == null ? "" : clientSession.account();
    overrides.put("CashExchangeSerial", orderId);
    overrides.put("SellerId", seller);
    overrides.put("Gold", goldAmount);
    overrides.put("Cash", salePrice);
    overrides.put("ExchangeRate", rate);
    return true;
  }

  private static boolean handleCashExchangeBuyGold(
      P12WaveStateDao stateDao,
      int characterId,
      Session clientSession,
      Packet packet,
      Map<String, Object> overrides) {
    byte[] body = EconomyEnvelope.body(clientSession, packet, 16, 16);
    if (body == null) {
      overrides.put("Result", 1);
      return true;
    }
    var reader = new PacketReader(body);
    long orderSerial = reader.u64();
    int goldAmount = (int) reader.u32();
    int cashAmount = (int) reader.u32();
    if (orderSerial <= 0 || goldAmount <= 0 || cashAmount <= 0) {
      overrides.put("Result", 1);
      return true;
    }
    if (!P12MarketAudit.enforceRuntimeArbitrageGuard(stateDao)) {
      overrides.put("Result", 2);
      return true;
    }
    String idemKey = "buy_gold:" + orderSerial;
    var stock = P12StockSaveBridge.buyQuotedGoldAtomic(
        stateDao, characterId, orderSerial, idemKey, goldAmount, cashAmount);
    if (stock.applied()) {
      overrides.put(P12StockSaveBridge.STOCK_GOLD_SYNC_KEY, Boolean.TRUE);
      overrides.put("Result", 0);
      return true;
    }
    if (stock.rejected()) {
      overrides.put("Result", 1);
      return true;
    }
    if (orderSerial > 0L && stateDao.tryMatchExistingCashExchangeOrder(orderSerial) < 0) {
      overrides.put("Result", 1);
      return true;
    }
    boolean claimed = stateDao.claimIdempotencyKey(characterId, idemKey, "CashExchange.BuyGold");
    overrides.put("Result", claimed ? 0 : 1);
    return true;
  }
}
