// 【模块职责】从六个锁定的原版简中配方源生成本地版本化 JSON，不查玩家或修改业务数据。
// 【上游入口与下游输出】显式离线 main 读取 Resource 和可选已审核静态 SQLite，结果写 stdout。
// 【线程模型与不变量】每次读单一原版清单；按内存中同一组已核对字节进行解析，禁止目录逸出。
// 【安全修改指南】变更版本必须另核对真实源及哈希；未证掉率、交易许可、保底、全物品覆盖均不可推定。
package org.jfzr.economy;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import org.jfzr.admin.AdminSupport;
import org.w3c.dom.Element;

/** No game context, payment, or writable database is opened by this command. */
public final class RecipeCodexExport {
  private static final String SHOP = "NpcList/22_FixedNpc/";
  private static final String CATALOG_SHA = "8190daa3c526925b9b60be9544ca0968419a3b236e8b2c8e43464814108ef56e";
  private static final int MAX_BYTES = 16 * 1024 * 1024;
  private static final Map<String, String> PINNED = Map.of(
      "ShopInfoList.xml", "554055d57123141215d3306b4a895976f517c88a665a38829c675d02e6deedd6",
      SHOP + "ShopInfo_Cont_CN.xml", "ce9f24cf5c2ec28198f74af5e24cccd3c57b8b4a1e0b823dbf64edaa51d98970",
      SHOP + "ShopInfo_CN.xml", "aad82f74056cc9c3c064078dd1c87fc77d7f62a55e82db26b68a2b0f3378e4bb",
      SHOP + "ShopInfo_Jewel.xml", "ae376e48ba8e71b14f0d20da9b31ec6d78456b0958318be72f7ae3b7eb631794",
      SHOP + "ShopInfo_EventBanner_CN.xml", "443f84392a519e8bb7b606715f45532e7a5eaa59331369a8c5119a65655438d6",
      SHOP + "ShopInfo_CN_Intrusion.xml", "b2c8ba26a012918b998709af3b8b244a5029bfe13e3502d85190b19e42c352b1");

  private record Mapping(boolean catalog, boolean tabs, Map<String, RecipeCodex.ItemMapping> items) {}

  static final class Sources implements CraftingService.RecipeInput {
    private final Path root;
    private final Map<String, String> seen = new TreeMap<>();
    private final Map<CraftingService.Key, RecipeCodex.Source> recipeSources = new HashMap<>();

    Sources(Path database) throws IOException {
      root = database.toRealPath();
    }

    @Override
    public Element read(String relative) throws Exception {
      String expected = PINNED.get(relative);
      if (expected == null || seen.containsKey(relative)) {
        throw new IllegalArgumentException("Unapproved or duplicate recipe source");
      }
      Path path = root.resolve(relative);
      if (!path.equals(path.toRealPath()) || !Files.isRegularFile(path)) {
        throw new IllegalArgumentException("Recipe source is not a regular original path");
      }
      byte[] data;
      try (var in = Files.newInputStream(path)) {
        data = in.readNBytes(MAX_BYTES + 1);
      }
      if (data.length > MAX_BYTES || !expected.equals(digest().digestHex(data))) {
        throw new IllegalArgumentException("Recipe source fingerprint differs: " + relative);
      }
      seen.put(relative, expected);
      return SdbEconomyXml.read(new ByteArrayInputStream(data));
    }

    @Override
    public void bind(CraftingService.Key key, String path) {
      String fingerprint = seen.get(path);
      var source = new RecipeCodex.Source(path, fingerprint);
      if (fingerprint == null || recipeSources.putIfAbsent(key, source) != null) {
        throw new IllegalArgumentException("Recipe lacks a unique approved source");
      }
    }

    Map<CraftingService.Key, RecipeCodex.Source> recipeSources() {
      return Map.copyOf(recipeSources);
    }

    Map<String, String> complete() {
      if (!seen.equals(PINNED)) {
        throw new IllegalArgumentException("Recipe source set is incomplete");
      }
      return new TreeMap<>(seen);
    }
  }

  private record Fingerprint(MessageDigest sha) {
    private String digestHex(byte[] value) {
      return HexFormat.of().formatHex(sha.digest(value));
    }
  }

  private static Fingerprint digest() throws Exception {
    return new Fingerprint(MessageDigest.getInstance("SHA-256"));
  }

  private static String fileSha(Path path) throws Exception {
    var result = digest().sha();
    byte[] block = new byte[64 * 1024];
    try (var in = Files.newInputStream(path)) {
      for (int length = in.read(block); length >= 0; length = in.read(block)) {
        result.update(block, 0, length);
      }
    }
    return HexFormat.of().formatHex(result.digest());
  }

  private static Mapping mapping(String arg) throws Exception {
    if ("-".equals(arg)) {
      return new Mapping(false, false, Map.of());
    }
    Path catalog = Path.of(arg).toRealPath();
    if (Files.size(catalog) != 151207936L || !CATALOG_SHA.equals(fileSha(catalog))) {
      throw new IllegalArgumentException("Expected exact approved empty static catalog");
    }
    Mapping result;
    String uri = catalog.toUri().toASCIIString() + "?mode=ro&immutable=1";
    try (var connection = DriverManager.getConnection("jdbc:sqlite:" + uri)) {
      result = readMapping(connection);
    }
    if (!CATALOG_SHA.equals(fileSha(catalog))) {
      throw new IllegalArgumentException("Static catalog changed during the read");
    }
    return result;
  }

  private static Mapping readMapping(Connection connection) throws SQLException {
    boolean tabs = table(connection, "inventory_tab_map");
    String mapped = "0";
    if (tabs) {
      mapped = "sum(CASE WHEN EXISTS(SELECT 1 FROM inventory_tab_map m "
          + "WHERE m.code=i.InventoryTab AND m.code<>'PENDING') THEN 1 ELSE 0 END)";
    }
    String sql = "SELECT i.Id,count(*)," + mapped + " FROM ItemInfo i"
        + " WHERE i.Id IS NOT NULL AND i.Id<>'' GROUP BY i.Id";
    var items = new TreeMap<String, RecipeCodex.ItemMapping>();
    try (var statement = connection.createStatement(); var rows = statement.executeQuery(sql)) {
      while (rows.next()) {
        items.put(rows.getString(1), new RecipeCodex.ItemMapping(rows.getInt(2), rows.getInt(3)));
      }
    }
    return new Mapping(true, tabs, items);
  }

  private static boolean table(Connection connection, String name) throws SQLException {
    try (var lookup = connection.prepareStatement(
        "SELECT 1 FROM sqlite_schema WHERE type='table' AND name=?")) {
      lookup.setString(1, name);
      try (var row = lookup.executeQuery()) {
        return row.next();
      }
    }
  }

  public static String export(Path resource, String database, String product) throws Exception {
    var sources = new Sources(resource.resolve("Common/Database"));
    var recipes = CraftingService.readRecipeBook(sources);
    var verified = sources.complete();
    if (recipes.isEmpty()) {
      throw new IllegalArgumentException("No approved recipes were parsed");
    }
    var mapping = mapping(database);
    var codex = new RecipeCodex(
        recipes, mapping.items(), mapping.catalog(), mapping.tabs(), sources.recipeSources());
    var payload = new LinkedHashMap<String, Object>();
    payload.put("schema", "zenith.recipe-codex.v1");
    payload.put("scope", "approved-cn-crafting-only");
    payload.put("sources", verified);
    payload.put("staticCatalogSha256", mapping.catalog() ? CATALOG_SHA : null);
    payload.put("inventoryTabMapAvailable", mapping.tabs());
    payload.put("dropSourcesVerified", false);
    payload.put("recipeCount", recipes.size());
    payload.put("recipes", codex.products().values().stream().flatMap(List::stream).toList());
    if (!product.isEmpty()) {
      payload.put("graph", codex.graph(product));
    }
    return AdminSupport.json(payload);
  }

  public static void main(String[] args) throws Exception {
    if (args.length < 1 || args.length > 3) {
      throw new IllegalArgumentException("Expected <Resource> [reviewed-static.db|-] [product-id]");
    }
    String database = args.length > 1 ? args[1] : "-";
    String product = args.length > 2 ? args[2] : "";
    System.out.println(export(Path.of(args[0]), database, product));
  }

  private RecipeCodexExport() {}
}
