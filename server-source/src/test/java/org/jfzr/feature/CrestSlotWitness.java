// 【模块职责】验证实际注册后的背包空槽或余量回包，以及组合数据缺损时的拒绝路径。
// 【上游入口与下游输出】由 ZenithCrestRegression 调用真实槽位生成器、原生二进制解码和目录解析器。
// 【线程模型与不变量】只读已提交的临时数据库；数据反例独立建树，不修改原 XML 或游戏文件。
// 【安全修改指南（供人类与轻量 AI 阅读）】扩展纹章形态前核验库存分页、数量与目录的双向一致性。
package org.jfzr.feature;

import java.io.StringReader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.jfzr.balance.SoloBalance;
import java.util.Map;
import javax.xml.parsers.DocumentBuilderFactory;
import org.jfzr.data.Database;
import org.jfzr.protocol.ActorInventoryNativeCodec;
import org.w3c.dom.Document;
import org.xml.sax.InputSource;

public final class CrestSlotWitness {
  private static final String EXAMPLE = """
      <allm><CrestCollectionInfo>
        <Crests>
          <item><key value="north"/><value/></item>
          <item><key value="south"/><value/></item>
        </Crests>
        <CollectionGroups><item><Collections><item>
          <Id value="axis"/><Crests><item value="south"/><item value="north"/></Crests>
        </item></Collections></item></CollectionGroups>
        <CollectionEffects><item>
          <Id value="axis"/><Crests><item value="north"/><item value="south"/></Crests>
          <Status><item><key value="Speed"/><value value="0.25"/></item></Status>
        </item></CollectionEffects>
      </CrestCollectionInfo></allm>
      """;

  private CrestSlotWitness() {}

  private static void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError(message);
    }
  }

  public static void verify(Database db, long owner, int slot, int left) throws Exception {
    var packet = CrestRegistration.currentSlot(db, owner, slot);
    check(packet.opcode() == 60812, "SetItem");
    var fields = ActorInventoryNativeCodec.decode(packet.opcode(), packet.body()).values();
    check(((Number) fields.get("TabIndex")).intValue() == 1, "consume tab");
    check(((Number) fields.get("SlotIndex")).intValue() == slot, "selected slot");
    var item = (Map<?, ?>) fields.get("ItemInfo");
    long hash = ((Number) item.get("ItemHash")).longValue();
    if (left == 0) {
      check(hash == 0, "empty slot");
    } else {
      check(hash != 0 && ((Number) item.get("StackCount")).intValue() == left, "stack balance");
    }
  }

  private static Document parse(String xml) throws Exception {
    return DocumentBuilderFactory.newDefaultInstance().newDocumentBuilder()
        .parse(new InputSource(new StringReader(xml)));
  }

  private static void reject(String part, String replacement) throws Exception {
    String input = EXAMPLE.replace(part, replacement);
    check(!input.equals(EXAMPLE), "negative control construction");
    try {
      CrestCatalogue.parse(parse(input));
    } catch (IllegalArgumentException expected) {
      return;
    }
    throw new AssertionError("bad crest entry accepted");
  }

  public static void collectionPanel(Path directory) throws Exception {
    Path catalog = Files.createDirectories(directory.resolve("Common/Database"));
    String entry = """
        <allm><Collections><item><Id value="Twin:One"/>
        <RewardStatus><item><key value="Power"/><value value="%s"/></item></RewardStatus>
        </item></Collections></allm>""";
    Files.writeString(catalog.resolve("PetCollectionInfo_CN.xml"), entry.formatted("4.5"));
    Files.writeString(catalog.resolve("TransformCollectionInfo_CN.xml"), entry.formatted("1.5"));
    Files.writeString(catalog.resolve("CrestCollectionInfo_CN.xml"), EXAMPLE);
    var settings = new SoloBalance(true, 0, 0, 0, 1, 150, 0);
    String root = directory.toString();
    try (var db = new Database(directory.resolve("panel.db").toString(), settings);
        var connection = db.open();
        var sql = connection.createStatement()) {
      check(Phase9CollectionActivities.querySummary(db, 10, 101, root).collectedIds().isEmpty(),
          "older profile with no collection table");
      sql.execute("CREATE TABLE game_character(id INTEGER PRIMARY KEY,account_id INTEGER)");
      sql.execute("INSERT INTO game_character VALUES(101,10),(102,20)");
      sql.execute("CREATE TABLE p4_account_collection(account_id,category,collection_id,"
          + "PRIMARY KEY(account_id,category,collection_id))");
      sql.execute("INSERT INTO p4_account_collection VALUES (10,'PET','Twin:One'),"
          + "(10,'TRANSFORM','Twin:One'),(10,'CREST','axis'),(10,'CREST','north'),"
          + "(10,'PET','missing'),(20,'PET','Twin:One')");
      var first = Phase9CollectionActivities.querySummary(db, 10, 101, root);
      check(first.collectedIds().equals(List.of("axis", "north", "Twin:One", "missing", "Twin:One")),
          "display identifiers and order must not be changed to internal category keys");
      check(first.passiveStats().equals(Map.of("Power", 6.0)), "two same-name categories, incomplete crest");
      check(first.passiveStats().equals(CollectionPassiveService.bonuses(db, root, 101)), "actual owner stats");
      sql.execute("INSERT INTO p4_account_collection VALUES(10,'CREST','south')");
      var complete = Phase9CollectionActivities.querySummary(db, 10, 101, root);
      check(complete.passiveStats().equals(Map.of("Power", 6.0, "Speed", 0.25)), "complete group once");
      check(complete.passiveStats().equals(CollectionPassiveService.bonuses(db, root, 101)),
          "completed owner stats");
      var other = Phase9CollectionActivities.querySummary(db, 20, 102, root);
      check(other.passiveStats().equals(Map.of("Power", 4.5)), "no cross-account or category rewards");
    }
    System.out.println("PASS collection panel IDs, shared names, group completion and account isolation");
  }

  public static void invalidDefinitions() throws Exception {
    var group = CrestCatalogue.parse(parse(EXAMPLE)).get("CREST:axis");
    check(group.registrations().size() == 2 && group.targetItems().isEmpty(), "separate identities");
    check(group.rewardStatus().get("Speed") == 0.25, "status literal");
    reject("0.25", "NaN");
    reject("0.25", "1e999");
    reject("0.25", "not-a-number");
    reject("value=\"axis\"", "value=\"south\"");
    reject("<item value=\"north\"/>", "<item value=\"unknown\"/>");
    reject("<item value=\"north\"/>", "<item value=\"south\"/>");
    reject("<item value=\"south\"/></Crests>", "</Crests>");
    reject("<item value=\"south\"/>", "<other value=\"south\"/>");
    reject("<CollectionEffects>", "<CollectionEffects/><CollectionEffects>");
    reject("<key value=\"south\"/>", "<key value=\"north\"/>");
  }
}
