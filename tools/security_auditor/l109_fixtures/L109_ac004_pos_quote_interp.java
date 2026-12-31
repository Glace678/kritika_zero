package org.jfzr.l109.fixtures;

import java.sql.SQLException;
import java.sql.Statement;

public final class L109_ac004_pos_quote_interp {
  public static void seedCategory(Statement statement, String[] parts) throws SQLException {
    statement.executeUpdate(
        "INSERT OR IGNORE INTO cash_shop_category(id,name) VALUES("
            + parts[0]
            + ",'"
            + parts[1]
            + "')");
  }

  public static void seedTab(Statement statement, int tab) throws SQLException {
    statement.executeUpdate("""
        INSERT OR IGNORE INTO inventory_tab_map(tab_value,scope,code)
        SELECT %d,'ROLE','CONSUME_TAB'
        WHERE NOT EXISTS(SELECT 1 FROM inventory_tab_map WHERE code='CONSUME_TAB')
        """.formatted(tab));
  }
}
