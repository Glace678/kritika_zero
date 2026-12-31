/* 【模块职责】纯内存托管跳接折叠器，将面对面交易、普通邮件、拍卖托管及公会金库流水归约为账号级边。
 * 【上游入口与下游输出】由 L116LedgerReadOnlyAdapter 传入只读查询行；输出完整 LedgerSnapshot，不访问数据库。
 * 【线程模型与不变量】无状态纯函数式归约，忽略系统手续费沉没边与退信/同账号自环，不产生重复拍卖边。
 * 【安全修改指南】调整渠道折叠或公会中转阈值后执行 L116LedgerReadOnlyAdapterTest 验证四类通道与 4 跳洗金路径。
 */

package org.jfzr.forensics;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.jfzr.forensics.L116LedgerReadOnlyAdapter.AccountTransferEdge;
import org.jfzr.forensics.L116LedgerReadOnlyAdapter.AuctionDealMeta;
import org.jfzr.forensics.L116LedgerReadOnlyAdapter.AuctionPriceEvent;
import org.jfzr.forensics.L116LedgerReadOnlyAdapter.Channel;
import org.jfzr.forensics.L116LedgerReadOnlyAdapter.CharMapper;
import org.jfzr.forensics.L116LedgerReadOnlyAdapter.GuildRelayAlert;
import org.jfzr.forensics.L116LedgerReadOnlyAdapter.LedgerSnapshot;
import org.jfzr.forensics.L116LedgerReadOnlyAdapter.RawLeg;

final class L116EscrowHopFolder {
  private static final int OP_TRADE_SETTLE = 0x5005;
  private static final int OP_AUCTION_BUY = 0x3356;
  private static final double RELAY_CONCENTRATION_MIN = 0.5;
  private static final String PREFIX_CHARACTER = "character:";
  private static final String PREFIX_TRADE = "trade:";
  private static final String PREFIX_MAIL = "escrow:mail:";
  private static final String PREFIX_AUCTION = "auction:";
  private static final String PREFIX_GUILD = "guild:";
  private static final String PREFIX_SYSTEM = "system:";
  private static final String STAGE_CLEAR_SOURCE = "system:stage_clear";

  private record MailOrigin(
      String originChar, Channel channel, long auctionRefId, long amount, long timestampMs, long txId) {}

  private L116EscrowHopFolder() {}

  static LedgerSnapshot foldAll(
      List<RawLeg> legs, List<AuctionPriceEvent> deals, CharMapper mapper) {
    var transfers = new ArrayList<AccountTransferEdge>();
    var stageClear = new ArrayList<AccountTransferEdge>();
    var legitGold = new LinkedHashMap<String, Long>();
    var tradeGroups = new LinkedHashMap<String, List<RawLeg>>();
    var mailLegs = new ArrayList<RawLeg>();
    var auctionDirectLegs = new ArrayList<RawLeg>();
    var txAuctionOrder = indexTxAuctionOrders(legs);

    for (RawLeg leg : legs) {
      if (STAGE_CLEAR_SOURCE.equals(leg.source()) && leg.sink().startsWith(PREFIX_CHARACTER)) {
        recordStageClear(leg, mapper, stageClear, legitGold);
        continue;
      }
      if (leg.source().startsWith(PREFIX_SYSTEM) || leg.sink().startsWith(PREFIX_SYSTEM)) {
        continue;
      }
      classifyNonSystemLeg(leg, mapper, tradeGroups, mailLegs, auctionDirectLegs, transfers);
    }

    foldTradeGroups(tradeGroups, mapper, transfers);
    var matchedDealIds = new HashSet<Long>();
    foldMailEscrows(mailLegs, txAuctionOrder, deals, matchedDealIds, mapper, transfers);
    foldAuctionLegsAndDeals(auctionDirectLegs, deals, txAuctionOrder, matchedDealIds, mapper, transfers);
    List<GuildRelayAlert> relays = detectGuildRelays(transfers);
    return new LedgerSnapshot(List.copyOf(transfers), List.copyOf(deals),
        List.copyOf(stageClear), List.copyOf(relays), Collections.unmodifiableMap(legitGold));
  }

  static List<AccountTransferEdge> projectGuildToAccountEdges(List<AccountTransferEdge> transfers) {
    var result = new ArrayList<AccountTransferEdge>(transfers.size());
    var guildIn = new LinkedHashMap<String, List<AccountTransferEdge>>();
    var guildOut = new LinkedHashMap<String, List<AccountTransferEdge>>();
    for (AccountTransferEdge edge : transfers) {
      if (edge.channel() != Channel.GUILD) {
        result.add(edge);
      } else if (edge.toNode().startsWith(PREFIX_GUILD)) {
        guildIn.computeIfAbsent(edge.toNode() + "|" + edge.assetType(), k -> new ArrayList<>()).add(edge);
      } else if (edge.fromNode().startsWith(PREFIX_GUILD)) {
        guildOut.computeIfAbsent(edge.fromNode() + "|" + edge.assetType(), k -> new ArrayList<>()).add(edge);
      }
    }
    projectGuildRelays(guildIn, guildOut, result);
    return List.copyOf(result);
  }

  private static void recordStageClear(
      RawLeg leg, CharMapper mapper, List<AccountTransferEdge> stageClear, Map<String, Long> legitGold) {
    String acc = mapper.resolve(leg.sink());
    stageClear.add(new AccountTransferEdge(STAGE_CLEAR_SOURCE, acc, Channel.STAGE_CLEAR,
        leg.assetType(), leg.itemUid(), leg.amount(), leg.timestampMs(), leg.txId(), true, null));
    if ("GOLD".equals(leg.assetType())) {
      legitGold.merge(acc, leg.amount(), Long::sum);
    }
  }

  private static void classifyNonSystemLeg(
      RawLeg leg,
      CharMapper mapper,
      Map<String, List<RawLeg>> tradeGroups,
      List<RawLeg> mailLegs,
      List<RawLeg> auctionDirectLegs,
      List<AccountTransferEdge> transfers) {
    if (leg.source().startsWith(PREFIX_TRADE) || leg.sink().startsWith(PREFIX_TRADE)) {
      String escrow = leg.source().startsWith(PREFIX_TRADE) ? leg.source() : leg.sink();
      tradeGroups.computeIfAbsent(escrow + "|" + leg.assetType(), k -> new ArrayList<>()).add(leg);
    } else if (leg.source().startsWith(PREFIX_MAIL) || leg.sink().startsWith(PREFIX_MAIL)) {
      mailLegs.add(leg);
    } else if (leg.source().startsWith(PREFIX_GUILD) || leg.sink().startsWith(PREFIX_GUILD)) {
      transfers.add(new AccountTransferEdge(mapper.resolve(leg.source()), mapper.resolve(leg.sink()),
          Channel.GUILD, leg.assetType(), leg.itemUid(), leg.amount(), leg.timestampMs(), leg.txId(),
          false, null));
    } else if (isAuctionSettlement(leg) && leg.source().startsWith(PREFIX_CHARACTER)
        && leg.sink().startsWith(PREFIX_CHARACTER)) {
      auctionDirectLegs.add(leg);
    } else if (leg.reasonOpcode() == OP_TRADE_SETTLE && leg.source().startsWith(PREFIX_CHARACTER)
        && leg.sink().startsWith(PREFIX_CHARACTER)) {
      addIfDistinctAccounts(mapper.resolve(leg.source()), mapper.resolve(leg.sink()), Channel.TRADE,
          leg.assetType(), leg.itemUid(), leg.amount(), leg.timestampMs(), leg.txId(), null, transfers);
    }
  }

  private static void foldTradeGroups(
      Map<String, List<RawLeg>> tradeGroups, CharMapper mapper, List<AccountTransferEdge> out) {
    for (List<RawLeg> group : tradeGroups.values()) {
      var inflows = new ArrayList<RawLeg>();
      var outflows = new ArrayList<RawLeg>();
      for (RawLeg leg : group) {
        if (leg.sink().startsWith(PREFIX_TRADE)) {
          inflows.add(leg);
        } else if (leg.source().startsWith(PREFIX_TRADE)) {
          outflows.add(leg);
        }
      }
      for (RawLeg outflow : outflows) {
        String senderChar = findTradeCounterparty(inflows, outflow.sink());
        if (senderChar != null) {
          addIfDistinctAccounts(mapper.resolve(senderChar), mapper.resolve(outflow.sink()), Channel.TRADE,
              outflow.assetType(), outflow.itemUid(), outflow.amount(), outflow.timestampMs(),
              outflow.txId(), null, out);
        }
      }
    }
  }

  private static String findTradeCounterparty(List<RawLeg> inflows, String recipientChar) {
    for (RawLeg inflow : inflows) {
      if (!inflow.source().equals(recipientChar)) {
        return inflow.source();
      }
    }
    return null;
  }

  private static void foldMailEscrows(
      List<RawLeg> mailLegs,
      Map<Long, Long> txAuctionOrder,
      List<AuctionPriceEvent> deals,
      Set<Long> matchedDealIds,
      CharMapper mapper,
      List<AccountTransferEdge> out) {
    var origins = new LinkedHashMap<String, MailOrigin>();
    var claimedKeys = new HashSet<String>();
    var returnEdges = new HashMap<String, List<RawLeg>>();
    var claims = new ArrayList<RawLeg>();

    for (RawLeg leg : mailLegs) {
      String key = escrowAssetKey(leg.sink(), leg.assetType(), leg.itemUid());
      if (leg.source().startsWith(PREFIX_CHARACTER) && leg.sink().startsWith(PREFIX_MAIL)) {
        Channel ch = isAuctionSettlement(leg) ? Channel.AUCTION : Channel.MAIL;
        long refId = ch == Channel.AUCTION ? extractAuctionOrderId(leg, txAuctionOrder) : 0L;
        origins.putIfAbsent(key, new MailOrigin(leg.source(), ch, refId, leg.amount(), leg.timestampMs(), leg.txId()));
      } else if (leg.source().startsWith(PREFIX_MAIL) && leg.sink().startsWith(PREFIX_MAIL)) {
        String srcKey = escrowAssetKey(leg.source(), leg.assetType(), leg.itemUid());
        returnEdges.computeIfAbsent(srcKey, k -> new ArrayList<>()).add(leg);
      } else if (leg.source().startsWith(PREFIX_MAIL) && leg.sink().startsWith(PREFIX_CHARACTER)) {
        claims.add(leg);
      }
    }
    propagateMailReturns(origins, returnEdges);
    emitMailClaims(claims, origins, claimedKeys, deals, matchedDealIds, mapper, out);
    emitUnclaimedAuctionMailProceeds(origins, claimedKeys, deals, matchedDealIds, mapper, out);
  }

  private static void propagateMailReturns(
      Map<String, MailOrigin> origins, Map<String, List<RawLeg>> returnEdges) {
    var queue = new ArrayDeque<String>(origins.keySet());
    var visited = new HashSet<String>(origins.keySet());
    while (!queue.isEmpty()) {
      String current = queue.poll();
      MailOrigin origin = origins.get(current);
      for (RawLeg hop : returnEdges.getOrDefault(current, List.of())) {
        String next = escrowAssetKey(hop.sink(), hop.assetType(), hop.itemUid());
        if (visited.add(next)) {
          origins.put(next, origin);
          queue.add(next);
        }
      }
    }
  }

  private static void emitMailClaims(
      List<RawLeg> claims,
      Map<String, MailOrigin> origins,
      Set<String> claimedKeys,
      List<AuctionPriceEvent> deals,
      Set<Long> matchedDealIds,
      CharMapper mapper,
      List<AccountTransferEdge> out) {
    for (RawLeg claim : claims) {
      String key = escrowAssetKey(claim.source(), claim.assetType(), claim.itemUid());
      MailOrigin origin = origins.get(key);
      if (origin == null) {
        continue;
      }
      claimedKeys.add(key);
      String fromAcc = mapper.resolve(origin.originChar());
      String toAcc = mapper.resolve(claim.sink());
      AuctionDealMeta meta = origin.channel() == Channel.AUCTION
          ? matchDealMeta(deals, matchedDealIds, origin.auctionRefId(), fromAcc, toAcc)
          : null;
      addIfDistinctAccounts(fromAcc, toAcc, origin.channel(), claim.assetType(), claim.itemUid(),
          claim.amount(), claim.timestampMs(), claim.txId(), meta, out);
    }
  }

  private static void emitUnclaimedAuctionMailProceeds(
      Map<String, MailOrigin> origins,
      Set<String> claimedKeys,
      List<AuctionPriceEvent> deals,
      Set<Long> matchedDealIds,
      CharMapper mapper,
      List<AccountTransferEdge> out) {
    for (var entry : origins.entrySet()) {
      MailOrigin origin = entry.getValue();
      if (origin.channel() != Channel.AUCTION || claimedKeys.contains(entry.getKey())) {
        continue;
      }
      String[] parts = entry.getKey().split("\\|");
      String sellerChar = parseMailRecipientChar(parts[0]);
      if (sellerChar == null) {
        continue;
      }
      String fromAcc = mapper.resolve(origin.originChar());
      String toAcc = mapper.resolve(sellerChar);
      AuctionDealMeta meta = matchDealMeta(deals, matchedDealIds, origin.auctionRefId(), fromAcc, toAcc);
      addIfDistinctAccounts(fromAcc, toAcc, Channel.AUCTION, parts[1], Long.parseLong(parts[2]),
          origin.amount(), origin.timestampMs(), origin.txId(), meta, out);
    }
  }

  private static void foldAuctionLegsAndDeals(
      List<RawLeg> directLegs,
      List<AuctionPriceEvent> deals,
      Map<Long, Long> txAuctionOrder,
      Set<Long> matchedDealIds,
      CharMapper mapper,
      List<AccountTransferEdge> out) {
    for (RawLeg leg : directLegs) {
      String fromAcc = mapper.resolve(leg.source());
      String toAcc = mapper.resolve(leg.sink());
      long refId = extractAuctionOrderId(leg, txAuctionOrder);
      AuctionDealMeta meta = matchDealMeta(deals, matchedDealIds, refId, fromAcc, toAcc);
      addIfDistinctAccounts(fromAcc, toAcc, Channel.AUCTION, leg.assetType(), leg.itemUid(),
          leg.amount(), leg.timestampMs(), leg.txId(), meta, out);
    }
    for (AuctionPriceEvent deal : deals) {
      if (matchedDealIds.contains(deal.dealId())) {
        continue;
      }
      var meta = new AuctionDealMeta(deal.refId(), deal.marketChannel(), deal.itemId(),
          deal.unitPrice(), deal.quantity(), deal.grossAmount());
      addIfDistinctAccounts(deal.buyerAccount(), deal.sellerAccount(), Channel.AUCTION,
          "GOLD", 0L, deal.grossAmount(), deal.settledAtMs(), 0L, meta, out);
    }
  }

  private static AuctionDealMeta matchDealMeta(
      List<AuctionPriceEvent> deals, Set<Long> matchedDealIds, long refId, String buyerAcc, String sellerAcc) {
    if (refId <= 0L) {
      return null;
    }
    for (AuctionPriceEvent d : deals) {
      if (matchedDealIds.contains(d.dealId()) || d.refId() != refId) {
        continue;
      }
      if (d.buyerAccount().equals(buyerAcc) && d.sellerAccount().equals(sellerAcc)) {
        matchedDealIds.add(d.dealId());
        return new AuctionDealMeta(d.refId(), d.marketChannel(), d.itemId(),
            d.unitPrice(), d.quantity(), d.grossAmount());
      }
    }
    return null;
  }

  private static List<GuildRelayAlert> detectGuildRelays(List<AccountTransferEdge> transfers) {
    var inflowByGuildAsset = new LinkedHashMap<String, Map<String, Long>>();
    var outflowByGuildAsset = new LinkedHashMap<String, Map<String, Long>>();
    for (AccountTransferEdge edge : transfers) {
      if (edge.channel() != Channel.GUILD) {
        continue;
      }
      if (edge.toNode().startsWith(PREFIX_GUILD)) {
        inflowByGuildAsset.computeIfAbsent(edge.toNode() + "|" + edge.assetType(), k -> new LinkedHashMap<>())
            .merge(edge.fromNode(), edge.amount(), Long::sum);
      } else if (edge.fromNode().startsWith(PREFIX_GUILD)) {
        outflowByGuildAsset.computeIfAbsent(edge.fromNode() + "|" + edge.assetType(), k -> new LinkedHashMap<>())
            .merge(edge.toNode(), edge.amount(), Long::sum);
      }
    }
    var alerts = new ArrayList<GuildRelayAlert>();
    for (var entry : outflowByGuildAsset.entrySet()) {
      Map<String, Long> inflows = inflowByGuildAsset.getOrDefault(entry.getKey(), Map.of());
      if (inflows.size() >= 2) {
        appendGuildRelayAlerts(entry.getKey(), inflows, entry.getValue(), alerts);
      }
    }
    return alerts;
  }

  private static void appendGuildRelayAlerts(
      String guildAssetKey, Map<String, Long> inflows, Map<String, Long> outflows, List<GuildRelayAlert> alerts) {
    long totalIn = inflows.values().stream().mapToLong(Long::longValue).sum();
    long totalOut = outflows.values().stream().mapToLong(Long::longValue).sum();
    if (totalIn <= 0L || totalOut <= 0L) {
      return;
    }
    String[] parts = guildAssetKey.split("\\|", 2);
    for (var outEntry : outflows.entrySet()) {
      double ratio = (double) outEntry.getValue() / (double) totalOut;
      if (ratio < RELAY_CONCENTRATION_MIN) {
        continue;
      }
      var contributors = new LinkedHashSet<String>(inflows.keySet());
      contributors.remove(outEntry.getKey());
      if (contributors.size() >= 2) {
        alerts.add(new GuildRelayAlert(parts[0], outEntry.getKey(), parts[1],
            Collections.unmodifiableSet(contributors), totalIn, outEntry.getValue(), ratio));
      }
    }
  }

  private static void projectGuildRelays(
      Map<String, List<AccountTransferEdge>> guildIn,
      Map<String, List<AccountTransferEdge>> guildOut,
      List<AccountTransferEdge> out) {
    for (var entry : guildOut.entrySet()) {
      List<AccountTransferEdge> inflows = guildIn.getOrDefault(entry.getKey(), List.of());
      if (inflows.isEmpty()) {
        out.addAll(entry.getValue());
        continue;
      }
      long totalIn = inflows.stream().mapToLong(AccountTransferEdge::amount).sum();
      for (AccountTransferEdge outflow : entry.getValue()) {
        appendProjectedGuildOutflow(inflows, outflow, totalIn, out);
      }
    }
  }

  private static void appendProjectedGuildOutflow(
      List<AccountTransferEdge> inflows, AccountTransferEdge outflow, long totalIn, List<AccountTransferEdge> out) {
    for (AccountTransferEdge inflow : inflows) {
      if (inflow.fromNode().equals(outflow.toNode())) {
        continue;
      }
      long share = Math.max(1L, Math.round((double) outflow.amount() * inflow.amount() / totalIn));
      long ts = Math.max(inflow.timestampMs(), outflow.timestampMs());
      out.add(new AccountTransferEdge(inflow.fromNode(), outflow.toNode(), Channel.GUILD,
          outflow.assetType(), outflow.itemUid(), share, ts, outflow.txId(), false, null));
    }
  }

  private static Map<Long, Long> indexTxAuctionOrders(List<RawLeg> legs) {
    var map = new HashMap<Long, Long>();
    for (RawLeg leg : legs) {
      long oid = parseAuctionPrefixId(leg.source());
      if (oid <= 0L) {
        oid = parseAuctionPrefixId(leg.sink());
      }
      if (oid > 0L) {
        map.putIfAbsent(leg.txId(), oid);
      }
    }
    return map;
  }

  private static boolean isAuctionSettlement(RawLeg leg) {
    return leg.reasonOpcode() == OP_AUCTION_BUY
        || (leg.requestKey() != null && leg.requestKey().startsWith("auction:release:"));
  }

  private static long extractAuctionOrderId(RawLeg leg, Map<Long, Long> txAuctionOrder) {
    if (leg.requestKey() != null && leg.requestKey().startsWith("auction:release:")) {
      String[] parts = leg.requestKey().split(":");
      if (parts.length >= 3) {
        return parsePositiveLong(parts[2]);
      }
    }
    return txAuctionOrder.getOrDefault(leg.txId(), 0L);
  }

  private static long parseAuctionPrefixId(String account) {
    if (account == null || !account.startsWith(PREFIX_AUCTION)) {
      return 0L;
    }
    return parsePositiveLong(account.substring(PREFIX_AUCTION.length()));
  }

  private static String parseMailRecipientChar(String escrowAccount) {
    if (escrowAccount == null || !escrowAccount.startsWith(PREFIX_MAIL)) {
      return null;
    }
    String rest = escrowAccount.substring(PREFIX_MAIL.length());
    int sep = rest.indexOf(':');
    return sep > 0 ? PREFIX_CHARACTER + rest.substring(0, sep) : null;
  }

  private static long parsePositiveLong(String raw) {
    if (raw == null || raw.isEmpty()) {
      return 0L;
    }
    try {
      long parsed = Long.parseLong(raw);
      return parsed > 0L ? parsed : 0L;
    } catch (NumberFormatException ignored) {
      return 0L;
    }
  }

  private static String escrowAssetKey(String escrow, String assetType, long itemUid) {
    return escrow + "|" + assetType + "|" + itemUid;
  }

  private static void addIfDistinctAccounts(
      String fromNode, String toNode, Channel channel, String assetType, long itemUid,
      long amount, long timestampMs, long txId, AuctionDealMeta meta, List<AccountTransferEdge> out) {
    if (fromNode != null && toNode != null && !fromNode.equals(toNode) && amount > 0L) {
      out.add(new AccountTransferEdge(fromNode, toNode, channel, assetType, itemUid,
          amount, timestampMs, txId, false, meta));
    }
  }
}
