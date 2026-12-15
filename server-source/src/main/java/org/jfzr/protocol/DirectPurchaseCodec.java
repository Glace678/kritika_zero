/*
 * 【模块职责】编码和回读原生直购商品目录。
 * 【上游入口与下游输出】DirectPurchaseDao.catalog 经此编码，ShopBusinessFrames 以 0xB775 发出。
 * 【线程模型与不变量】目录只读；价格和商品来自调用方整表，不产生订单或扣款。
 * 【安全修改指南（供人类与轻量 AI 阅读）】改字段后跑 p4_feature_completion_e2e.py 的登录和直购目录回读。
 */
package org.jfzr.protocol;

import java.util.List;
import java.util.Map;
import java.util.Objects;

public final class DirectPurchaseCodec {
  public static final int OPCODE = 46965;

  private DirectPurchaseCodec() {}

  public static byte[] encode(Map<String, Object> lookup) {
    NativeWireCodec.Wire wire = new NativeWireCodec.Wire(null, lookup);
    schema(wire);
    wire.finish();
    return wire.out.toByteArray();
  }

  public static NativeWireCodec.Decoded decode(byte[] payload) {
    NativeWireCodec.Wire wire = new NativeWireCodec.Wire(Objects.requireNonNull(payload), null);
    schema(wire);
    wire.finish();
    return new NativeWireCodec.Decoded(46965, wire.values, wire.fields);
  }

  private static void schema(NativeWireCodec.Wire wire) {
    wire.objects("ProductList", "Apple::CashProduct", DirectPurchaseCodec::product);
  }

  private static void product(NativeWireCodec.Wire wire) {
    wire.i32("OidProduct");
    wire.string("ProductId");
    wire.string("ProductName");

    for (String text : List.of("Count", "UsableClass", "Price", "DiscountPrice")) {
      wire.i32(text);
    }

    wire.u32("Category");
    wire.objects(
        "PackageList",
        "Apple::CashPackageProduct",
        inputWire -> {
          inputWire.i32("OidProduct");
          inputWire.string("ProductId");
          inputWire.string("ProductName");
          inputWire.string("Grade");
          inputWire.i32("ExpireProduct");
          inputWire.i32("Count");
        });
    wire.objects(
        "RelationList",
        "Apple::CashRelationProductSimple",
        localWire -> {
          localWire.i32("OidProduct");
          localWire.string("ProductId");
          localWire.string("ProductName");

          for (String currentText :
              List.of("ExpireProduct", "Count", "Price", "DiscountPrice", "DiscountRate")) {
            localWire.i32(currentText);
          }
        });

    for (String localText :
        List.of("ExpireProduct", "KpointLimit", "AccountMaxQuantity", "PurchaseInterval")) {
      wire.i32(localText);
    }

    wire.date("SalePeriod");

    for (String text2 :
        List.of(
            "IsRefundable",
            "IsPresentable",
            "IsCashUsable",
            "IsKPointUsable",
            "IsMileageUsable",
            "IsGoldUsable",
            "IsRelationProductSortDesc")) {
      wire.bool8(text2);
    }

    wire.u32("ProductType");
    wire.u32("ProductTag");
    wire.i32("LimitProductCount");
    wire.i32("SoldCount");
    wire.u32("OrderCategory");
    wire.string("LimitWeek");
    wire.string("LimitTime");
    wire.bool8("IsBuyableVip");
  }
}
