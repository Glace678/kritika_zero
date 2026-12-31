// 【模块职责】既有城镇工单及交易业务的数据库动作。
// 【上下游】由 Phase9Expansion 正常入口传递已确定的角色与事务；不修改协议或表。
// 【不变量】沿用现有写通道、价格、时钟和奖励条件；不向客户端委托判定。
// 【修改指南】同一业务在本文件内完成；新增情形先核合法来源及原有行为。
package org.jfzr.feature;

import static org.jfzr.feature.Phase9Endgame.*;

import java.sql.*;
import java.util.*;
import org.jfzr.protocol.*;
import org.jfzr.util.TextSanitizer;

final class Phase9WireTown {
  private static final int MAX_PETITION_TITLE_LEN = 120;
  private static final int MAX_PETITION_TITLE_UTF8_BYTES = 360;
  private static final int MAX_PETITION_CONTENT_LEN = 2000;
  private static final int MAX_PETITION_CONTENT_UTF8_BYTES = 6000;
  private static final int MAX_PETITION_CATEGORY = 100;

  private Phase9WireTown() {}

  static int petition(Phase9Expansion ctx, Connection connection, Phase9Wire.Request request)
      throws Exception {
    require(ctx != null && request != null && request.shape() != null && ctx.now >= 0);
    switch (request.shape().opcode()) {
      case 0xC50F -> {
        require(request.fields().size() == 3);
        String title = request.text(0);
        String content = request.text(1);
        int category = request.i(2);
        require(
            title != null
                && content != null
                && !title.isBlank()
                && !content.isBlank()
                && category >= 0
                && category <= MAX_PETITION_CATEGORY);
        TextSanitizer.validateText(title, MAX_PETITION_TITLE_LEN, MAX_PETITION_TITLE_UTF8_BYTES);
        TextSanitizer.validateText(
            content, MAX_PETITION_CONTENT_LEN, MAX_PETITION_CONTENT_UTF8_BYTES, true);
        require(
            one(
                    connection,
                    "SELECT count(*) FROM p9_tickets WHERE owner=? AND created>?",
                    ctx.owner,
                    ctx.now - 60)
                == 0);
        return exec(
            connection,
            "INSERT INTO p9_tickets(owner,created,title,content,category) VALUES(?,?,?,?,?)",
            ctx.owner,
            ctx.now,
            title,
            content,
            category);
      }
      case 0x54C1 -> {
        require(request.fields().size() == 2 && request.i(0) >= 0 && request.map(1) != null);
        return Phase9WirePetGarden.claimExplorationMap(ctx, connection, request);
      }
      case 0xDF8A -> {
        require(
            request.fields().size() == 2
                && request.oid(0) > 0
                && (request.i(1) == 0 || request.i(1) == 1));
        return Phase9WirePetGarden.claimPetStorage(ctx, connection, request);
      }
      default -> throw new IllegalArgumentException();
    }
  }

  static int trade(Phase9Expansion ctx, Connection connection, Phase9Wire.Request request)
      throws Exception {
    require(ctx != null && request != null && request.shape() != null && ctx.now >= 0);
    int opcode = request.shape().opcode();
    if (opcode == 0x7373) {
      require(request.fields().size() == 6);
    } else if (opcode == 0x3356) {
      require(request.fields().size() == 2);
    } else if (opcode == 0x9E6C) {
      require(request.fields().size() == 1);
    } else {
      throw new IllegalArgumentException();
    }
    Phase9Auction.requireEnabled();
    var market = new AuctionMarket(ctx.game);
    Integer fullListing = market.settleDisplayedListing(connection, request);
    if (fullListing != null) {
      return fullListing;
    }
    if (AuctionMarket.usesStock(connection)) {
      return market.stockTrade(connection, request);
    }
    if (opcode == 0x7373) {
      return market.register(connection, request);
    }
    return market.settleLegacyTrade(connection, request);
  }
}
