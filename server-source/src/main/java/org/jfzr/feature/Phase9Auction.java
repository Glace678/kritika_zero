/*
 * 【模块职责】对照真实材料目录完成挂牌和查询，委托单账本处理玩家拍卖托管。
 * 【上游入口与下游输出】由 Phase9Expansion.trade 接收 0x7373、0x9E6C、0x3356；返回玩家订单结果。
 * 【线程模型与不变量】使用原 P9 写连接；完整库存模式不再把已售材料记入影子货物表。
 * 【安全修改指南（供人类与轻量 AI 阅读）】新增材料资格时复测 ZenithLedgerRegression 以及 Phase9RoundTwoRegression。
 */
package org.jfzr.feature;

import static org.jfzr.feature.Phase9Endgame.*;
import java.sql.*;
import java.util.*;
import org.jfzr.protocol.Phase9Wire.Request;
import org.jfzr.economy.zenith.AuctionEscrow;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.util.InventoryTabIndex;

/** Prices and quantities come only from the local exchange. No payment or external service. */
final class Phase9Auction {
  record Product(
      long id,
      String seller,
      String category,
      String item,
      int level,
      int grade,
      long price,
      int stock,
      long expires) {}

  record View(
      List<Product> rows,
      int pages,
      long id,
      int contracts,
      long price,
      int quantity,
      double mean,
      long minimum) {
    static View none() {
      return new View(List.of(), 0, 0, 0, 0, 0, 0, 0);
    }
  }

  private final Phase9Endgame game;
  private final long owner, now;

  Phase9Auction(Phase9Endgame game) {
    this.game = game;
    owner = game.who;
    now = game.now();
  }

  private record Entry(String item, int qty, long row) {}

  private Entry entry(Connection connection, int tab, int slot) throws SQLException {
    require(tab == InventoryTabIndex.of("MATERIAL_TAB") && slot >= 0 && slot < 4096);
    String sql =
        "SELECT v.item_id,v.stack_count,v.id FROM character_inventory v"
            + " WHERE v.character_id=? AND v.slot_index=? AND v.tab=3 AND v.equipped=0"
            + " AND v.stack_count>0 AND coalesce(v.enhance_level,0)=0 AND v.expire_time IS NULL"
            + " AND v.option_choice IS NULL AND EXISTS (SELECT 1 FROM ItemInfo i WHERE i.Id=v.item_id"
            + " AND i.Id GLOB 'Material_*' AND i.BindType='NONE' AND length(i.MarketCategory)>0"
            + " AND i.MarketCategory!='NONE' AND i.InventoryTab='MATERIAL_TAB')";
    try (var statement = connection.prepareStatement(sql)) {
      statement.setLong(1, owner);
      statement.setInt(2, slot);
      try (var currentRows = statement.executeQuery()) {
        require(currentRows.next());
        var result =
            new Entry(currentRows.getString(1), currentRows.getInt(2), currentRows.getLong(3));
        require(!currentRows.next());
        return result;
      }
    }
  }

  static boolean usesStock(Connection connection) throws SQLException {
    return AuctionEscrow.useStock(connection);
  }

  int stockTrade(Connection connection, Request request) throws Exception {
    try {
      int opcode = request.shape().opcode();
      if (opcode == 0x7373) {
        return register(connection, request);
      }
      long oid = request.oid(0);
      require(oid < 0 && oid != Long.MIN_VALUE && (opcode == 0x9E6C || opcode == 0x3356));
      boolean cancel = opcode == 0x9E6C;
      return AuctionEscrow.settle(connection, owner, -oid, cancel ? 0 : request.i(1), now, cancel);
    } catch (BusinessRejectionException rejected) {
      throw new IllegalArgumentException("Auction settlement refused", rejected);
    }
  }

  int register(Connection connection, Request request) throws Exception {
    int n = request.i(5), period = request.i(4);
    long price = request.oid(3);
    require(n > 0 && n <= 12 && price >= 1 && price <= 1_000_000 && period >= 0 && period < 3);
    var currentEntry = entry(connection, request.i(1), request.i(2));
    require(
        currentEntry.qty() >= n
            && one(connection, "SELECT count(*) FROM p9_trades WHERE owner=? AND qty>0", owner)
                < 32);
    long duration = new long[] {86400, 172800, 259200}[period];
    if (usesStock(connection)) {
      return AuctionEscrow.register(connection, owner, currentEntry.row(), n, price, Math.addExact(now, duration));
    }
    // Name is display metadata, never inventory authority. Restrict listings to fungible unbound
    // materials.
    if (n == currentEntry.qty()) {
      require(
          exec(
                  connection,
                  "DELETE FROM character_inventory WHERE id=? AND character_id=? AND stack_count=?",
                  currentEntry.row(),
                  owner,
                  currentEntry.qty())
              == 1);
    } else {
      require(
          exec(
                  connection,
                  "UPDATE character_inventory SET stack_count=stack_count-? WHERE id=?"
                      + " AND character_id=? AND stack_count=?",
                  n,
                  currentEntry.row(),
                  owner,
                  currentEntry.qty())
              == 1);
    }
    return exec(
        connection,
        "INSERT INTO p9_trades(owner,item,qty,price,expires) VALUES(?,?,?,?,?)",
        owner,
        currentEntry.item(),
        n,
        price,
        now + duration);
  }

  private List<Product> products(Connection connection, boolean mine) throws SQLException {
    String sql =
        "WITH offers AS (SELECT -t.oid AS id,g.name AS seller,t.item,t.price,t.qty AS stock,t.expires"
            + " FROM p9_trades t JOIN game_character g ON t.owner=g.id"
            + " WHERE (?=1 AND t.owner=?) OR (?=0 AND t.expires>?)"
            + " UNION ALL SELECT oid,'P9',item,price,stock,(epoch+1)*1800 FROM p9_market WHERE epoch=? AND ?=0)"
            + " SELECT o.id,o.seller,o.item,o.price,o.stock,o.expires,coalesce(i.MarketCategory,''),coalesce(i.ItemLevel,0),i.Grade"
            + " FROM offers o JOIN ItemInfo i ON i.rowid=(SELECT min(rowid) FROM ItemInfo WHERE Id=o.item)"
            + " WHERE o.stock>0 ORDER BY o.id LIMIT 256";
    var out = new ArrayList<Product>();
    try (var statement = connection.prepareStatement(sql)) {
      int own = mine ? 1 : 0;
      statement.setInt(1, own);
      statement.setLong(2, owner);
      statement.setInt(3, own);
      statement.setLong(4, now);
      statement.setLong(5, now / 1800);
      statement.setInt(6, own);
      try (var currentRows = statement.executeQuery()) {
        while (currentRows.next()) {
          int grade =
              List.of("LOW", "MIDDLE", "HIGH", "RARE", "LEGENDARY", "MYTH")
                  .indexOf(Objects.toString(currentRows.getString(9), "LOW"));
          out.add(
              new Product(
                  currentRows.getLong(1),
                  currentRows.getString(2),
                  currentRows.getString(7),
                  currentRows.getString(3),
                  currentRows.getInt(8),
                  Math.max(0, grade),
                  currentRows.getLong(4),
                  currentRows.getInt(5),
                  currentRows.getLong(6)));
        }
      }
    }
    return out;
  }

  private static View stats(List<Product> all, String item, long id, long asking, int qty) {
    var prices =
        all.stream()
            .filter(inputProduct -> item.equals(inputProduct.item()))
            .mapToLong(Product::price)
            .summaryStatistics();
    return new View(
        List.of(),
        0,
        id,
        (int) prices.getCount(),
        asking,
        qty,
        prices.getAverage(),
        prices.getCount() > 0 ? prices.getMin() : 0);
  }

  private static boolean visible(Product inputProduct, Request request) {
    String term = request.text(8).trim().toLowerCase(Locale.ROOT);
    String key = inputProduct.item().toLowerCase(Locale.ROOT);
    return (request.text(2).isEmpty() || inputProduct.category().startsWith(request.text(2)))
        && (request.i(3) <= 0 || inputProduct.grade() == request.i(3))
        && (request.i(4) <= 0 || inputProduct.level() >= request.i(4))
        && (request.i(5) <= 0 || inputProduct.level() <= request.i(5))
        && (request.i(6) <= 0 && request.map(10).isEmpty())
        && (term.isEmpty() || (request.i(11) != 0 ? key.contains(term) : term.equals(key)));
  }

  private static View page(List<Product> list, int page, int size) {
    int pages = (list.size() + size - 1) / size;
    int start = Math.min(list.size(), size * (page - 1)), end = Math.min(list.size(), start + size);
    return new View(List.copyOf(list.subList(start, end)), pages, 0, 0, 0, 0, 0, 0);
  }

  View lookup(Request request) throws Exception {
    int op = request.shape().opcode();
    if (op != 0x3894) {
      game.market();
    }

    return game.read(
        connection -> {
          if (op == 0x3894
              && one(connection, "SELECT count(*) FROM p9_trades WHERE owner=? AND qty>0", owner)
                  == 0) {
            return View.none();
          }

          var all = products(connection, op == 0x3894);
          if (op == 0x3894) {
            return page(all, 1, 32);
          }

          if (op == 0xB1CA) {
            for (var currentProduct : all) {
              if (currentProduct.id() == request.i(0)) {
                return stats(
                    all,
                    currentProduct.item(),
                    currentProduct.id(),
                    currentProduct.price(),
                    currentProduct.stock());
              }
            }

            throw new IllegalArgumentException("expired product");
          }
          if (op == 0x5D37) {
            var currentEntry = entry(connection, request.i(0), request.i(1));
            return stats(all, currentEntry.item(), 0, 0, currentEntry.qty());
          }
          int size = request.i(0), number = request.i(1);
          require(
              size >= 1
                  && size <= 24
                  && number >= 1
                  && number <= 4096
                  && request.i(9) >= 0
                  && request.i(9) <= 3);
          all.removeIf(inputProduct -> !visible(inputProduct, request));
          Comparator<Product> sort =
              request.i(9) < 2
                  ? Comparator.comparingLong(Product::price)
                  : Comparator.comparingInt(Product::level);
          all.sort((request.i(9) % 2 == 1 ? sort.reversed() : sort).thenComparingLong(Product::id));
          return page(all, number, size);
        });
  }
}
