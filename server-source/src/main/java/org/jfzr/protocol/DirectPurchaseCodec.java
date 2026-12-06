package org.jfzr.protocol;

import java.util.List;
import java.util.Map;
import java.util.Objects;

public final class DirectPurchaseCodec {
  public static final int OPCODE = 46965;

  private DirectPurchaseCodec() {
  }

  public static byte[] encode(Map<String, Object> var0) {
    NativeWireCodec.Wire var1 = new NativeWireCodec.Wire(null, var0);
    schema(var1);
    var1.finish();
    return var1.out.toByteArray();
  }

  public static NativeWireCodec.Decoded decode(byte[] var0) {
    NativeWireCodec.Wire var1 = new NativeWireCodec.Wire(Objects.requireNonNull(var0), null);
    schema(var1);
    var1.finish();
    return new NativeWireCodec.Decoded(46965, var1.values, var1.fields);
  }

  private static void schema(NativeWireCodec.Wire var0) {
    var0.objects("ProductList", "Apple::CashProduct", DirectPurchaseCodec::product);
  }

  private static void product(NativeWireCodec.Wire var0) {
    var0.i32("OidProduct");
    var0.string("ProductId");
    var0.string("ProductName");

    for (String var2 : List.of("Count", "UsableClass", "Price", "DiscountPrice")) {
      var0.i32(var2);
    }

    var0.u32("Category");
    var0.objects("PackageList", "Apple::CashPackageProduct", var0x -> {
      var0x.i32("OidProduct");
      var0x.string("ProductId");
      var0x.string("ProductName");
      var0x.string("Grade");
      var0x.i32("ExpireProduct");
      var0x.i32("Count");
    });
    var0.objects("RelationList", "Apple::CashRelationProductSimple", var0x -> {
      var0x.i32("OidProduct");
      var0x.string("ProductId");
      var0x.string("ProductName");

      for (String var2x : List.of("ExpireProduct", "Count", "Price", "DiscountPrice", "DiscountRate")) {
        var0x.i32(var2x);
      }
    });

    for (String var5 : List.of("ExpireProduct", "KpointLimit", "AccountMaxQuantity", "PurchaseInterval")) {
      var0.i32(var5);
    }

    var0.date("SalePeriod");

    for (String var6 : List.of(
      "IsRefundable", "IsPresentable", "IsCashUsable", "IsKPointUsable", "IsMileageUsable", "IsGoldUsable", "IsRelationProductSortDesc"
    )) {
      var0.bool8(var6);
    }

    var0.u32("ProductType");
    var0.u32("ProductTag");
    var0.i32("LimitProductCount");
    var0.i32("SoldCount");
    var0.u32("OrderCategory");
    var0.string("LimitWeek");
    var0.string("LimitTime");
    var0.bool8("IsBuyableVip");
  }
}
