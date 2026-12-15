// 【模块职责】集中声明物品、商店和显示帧使用的本机启动参数。
// 【上游入口与下游输出】FeatureHandler、BackpackSender 等读取静态系统属性。
// 【线程模型与不变量】类加载时确定静态取值；参数不代表玩家授权或业务真值。
// 【安全修改指南（供人类与轻量 AI 阅读）】改默认值先核对原生结构与关闭开关的回归。

package org.jfzr.feature;

import java.time.LocalDate;
import java.time.LocalDateTime;

public final class FeatureConfig {
  public static final int DELTA_UPDATE = Integer.getInteger("jfzr.delta.update", 1);
  public static final int MOVE_REASON = Integer.getInteger("jfzr.move.reason", 101);
  public static final int RESTORE_REASON = Integer.getInteger("jfzr.restore.reason", 18);
  public static final boolean INV_REPLAY_ALL =
      Boolean.parseBoolean(System.getProperty("jfzr.inv.replayAll", "false"));
  public static final boolean INV_DEF =
      Boolean.parseBoolean(System.getProperty("jfzr.inv.def", "true"));
  public static final boolean INV_TABLE_LOGIN =
      Boolean.parseBoolean(System.getProperty("jfzr.inv.tableLogin", "false"));
  public static final boolean GOLD_EARLY =
      Boolean.parseBoolean(System.getProperty("jfzr.gold.early", "false"));
  public static final boolean GOLD_PRE_BUNDLE =
      Boolean.parseBoolean(System.getProperty("jfzr.gold.preBundle", "false"));
  public static final boolean MOVE_DELETE_TEMPLATE =
      !"false".equalsIgnoreCase(System.getProperty("jfzr.move.deleteTemplate", "true"));
  public static final int SHOP_LIST_LIMIT = Integer.getInteger("jfzr.shop.listLimit", 200);
  public static final boolean SHOP_PUSH_ALL_TABS =
      "true".equalsIgnoreCase(System.getProperty("jfzr.shop.pushAllTabs", "false"));
  public static final boolean SHOP_LIST_AS_NEW =
      "true".equalsIgnoreCase(System.getProperty("jfzr.shop.listAsNewReply", "true"));
  public static final int SMART_REPLY_OP =
      Integer.decode(System.getProperty("jfzr.shop.smartReplyOp", "0xABE1"));
  public static final boolean SHOP_SMART =
      "true".equalsIgnoreCase(System.getProperty("jfzr.shop.smartShop", "true"));
  public static final boolean SHOP_PRODUCT_LIST =
      "true".equalsIgnoreCase(System.getProperty("jfzr.shop.productList", "true"));
  public static final boolean GOLD_SEND =
      "true".equalsIgnoreCase(System.getProperty("jfzr.gold.send", "false"));
  public static final boolean MOVE_SRC_FRAME =
      !"false".equalsIgnoreCase(System.getProperty("jfzr.move.srcFrame", "true"));
  public static final boolean MOVE_PUSH_TABLE =
      !"false".equalsIgnoreCase(System.getProperty("jfzr.move.pushTable", "true"));
  public static final boolean GOLD_OLD_SAME =
      Boolean.parseBoolean(System.getProperty("jfzr.gold.oldSame", "false"));
  public static final int MOVE_FLAGS = Integer.getInteger("jfzr.move.flags", -1);
  public static final int GOLD_MODE = Integer.getInteger("jfzr.gold.mode", 3);
  public static final int GOLD_TYPE = Integer.getInteger("jfzr.gold.type", 3);
  public static final boolean MOVE_SEND_RESULT =
      !"false".equalsIgnoreCase(System.getProperty("jfzr.move.sendResult", "false"));
  public static final int MOVE_RESULT = Integer.getInteger("jfzr.move.result", 0);
  public static final int INV_FLAGS = Integer.getInteger("jfzr.inv.flags", 0);
  public static final int MOVE_PROBE = Integer.getInteger("jfzr.move.probe", 0);
  public static final boolean REARRANGE_SEND =
      "true".equalsIgnoreCase(System.getProperty("jfzr.rearrange.send", "false"));
  public static final boolean REARRANGE_FLAT =
      !"false".equalsIgnoreCase(System.getProperty("jfzr.rearrange.flat", "true"));
  public static final int VIP_POINT_CAP = Integer.getInteger("jfzr.vip.point.cap", 10000);
  public static final boolean REVIVE_DB =
      !"false".equalsIgnoreCase(System.getProperty("jfzr.revive.db", "true"));
  public static final int REV_PROBE = Integer.getInteger("jfzr.rev.probe", 0);
  public static final boolean PIC_SCAN =
      "on".equalsIgnoreCase(System.getProperty("jfzr.pic.scan", "off"));
  public static final int PIC_TYPE = Integer.getInteger("jfzr.pic.type", -1);
  public static final long PIC_VALUE = Long.getLong("jfzr.pic.value", 7777L);
  public static final int PIC_TRUNC = Integer.getInteger("jfzr.pic.trunc", 0);
  public static final boolean REVIVE_SCAN =
      "on".equalsIgnoreCase(System.getProperty("jfzr.revive.scan", "off"));
  public static final boolean GOLD_DB =
      !"false".equalsIgnoreCase(System.getProperty("jfzr.gold.db", "true"));
  public static final int GOLD_PROBE = Integer.getInteger("jfzr.gold.probe", -1);
  public static final boolean INV_SEND =
      "on".equalsIgnoreCase(System.getProperty("jfzr.inv.send", "on"));
  public static final boolean INV_TAB_SCAN2 =
      "on".equalsIgnoreCase(System.getProperty("jfzr.inv.tabscan2", "off"));
  public static final boolean INV_TAB_SCAN =
      "on".equalsIgnoreCase(System.getProperty("jfzr.inv.tabscan", "off"));
  public static final int INV_SLOT_BYTE = Integer.getInteger("jfzr.inv.slotbyte", -1);
  public static final int INV_SLOT_PROBE = Integer.getInteger("jfzr.inv.slotprobe", -1);
  public static final boolean INV_ITEM_PROBE =
      "on".equalsIgnoreCase(System.getProperty("jfzr.inv.itemprobe", "off"));
  public static final boolean INV_REWARD_FLOW =
      "on".equalsIgnoreCase(System.getProperty("jfzr.inv.rewardflow", "off"));
  public static final boolean INV_F5D7_INGAME =
      "on".equalsIgnoreCase(System.getProperty("jfzr.inv.f5d7ingame", "off"));
  public static final boolean INV_F5D7_SEND =
      "on".equalsIgnoreCase(System.getProperty("jfzr.inv.f5d7send", "off"));
  public static final int INV_F5D7_PROBE = Integer.getInteger("jfzr.inv.f5d7probe", 0);
  public static final int INV_DEF_PROBE = Integer.getInteger("jfzr.inv.defprobe", 0);
  public static final boolean ADMIN_CONSOLE =
      "on".equalsIgnoreCase(System.getProperty("jfzr.admin.console", "off"));
  public static final boolean INV_TEMPLATE =
      "on".equalsIgnoreCase(System.getProperty("jfzr.inv.template", "off"));
  public static final boolean STORAGE_LIST_REPLY =
      !"false".equalsIgnoreCase(System.getProperty("jfzr.storage.listReply", "true"));
  public static final String STORAGE_PROBE = System.getProperty("jfzr.storage.probe", "off");
  public static final boolean GATEWAY_CASH_REPLY =
      !"false".equalsIgnoreCase(System.getProperty("jfzr.gateway.cashReply", "true"));
  public static final LocalDateTime MEMBERSHIP_EPOCH = LocalDate.of(1400, 1, 1).atStartOfDay();
  public static final int MEMBERSHIP_YEAR_OFFSET = 0;
  public static final int INVENTORY_CAP = Integer.getInteger("jfzr.inventory.cap", 32);
  public static final int STORAGE_CAP = Integer.getInteger("jfzr.storage.cap", 35);
  public static final int DAILY_VIP_POINT = Integer.getInteger("jfzr.vip.dailyPoint", 10);
  public static final int[] VIP_STEP_THRESHOLDS = new int[] {0, 100, 300, 600, 1000, 1500, 2200};
  public static final boolean INVENTORY_DYNAMIC =
      Boolean.parseBoolean(System.getProperty("jfzr.inventory.dynamic", "true"));
  public static final boolean SHOP_ENABLED =
      Boolean.parseBoolean(System.getProperty("jfzr.shop.enabled", "true"));
  public static final boolean VIP_DAILY =
      Boolean.parseBoolean(System.getProperty("jfzr.vip.daily", "true"));
  public static final int CASH_FIELD3 = Integer.getInteger("jfzr.shop.field3", 100);
  public static final boolean VIP_TAIL_PROBE =
      Boolean.parseBoolean(System.getProperty("jfzr.vip.tailProbe", "false"));
  public static final boolean VIP_MEMBERSHIP_FRAME =
      Boolean.parseBoolean(System.getProperty("jfzr.vip.membershipFrame", "true"));
  public static final long VIP_MEMBERSHIP_DELAY_MS =
      Long.getLong("jfzr.vip.membershipDelayMs", 5000L);

  private FeatureConfig() {}

  public static int stepFor(long stepForId) {
    int number = 1;

    for (int index = 0; index < VIP_STEP_THRESHOLDS.length; index++) {
      if (stepForId >= (long) VIP_STEP_THRESHOLDS[index]) {
        number = index + 1;
      }
    }

    return number;
  }

  public static int thresholdOf(int thresholdOfIndex) {
    int number = Math.max(1, Math.min(VIP_STEP_THRESHOLDS.length, thresholdOfIndex)) - 1;
    return VIP_STEP_THRESHOLDS[number];
  }
}
