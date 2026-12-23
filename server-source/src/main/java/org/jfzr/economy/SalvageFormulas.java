// 【模块职责】解释原始价格、分解费用与产物选择使用的受限 Lua 数据公式。
// 【上游入口与下游输出】DisassembleService 传等级、品质及随机源；读取 PriceTable 与三份对应公式文件。
// 【线程模型与不变量】解析结构共享，逐次计算隔离局部值与随机状态并限预算；不执行外部模块。
// 【安全修改指南（供人类与轻量 AI 阅读）】加语法前先证明公式需要；用既有原表逐项核对定价与产物。

package org.jfzr.economy;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.random.RandomGenerator;
import static org.jfzr.economy.SalvageFormulaRuntime.*;

/**
 * Reads the four installed Lua data/formula files, not client prices or item IDs. Only their
 * side-effect-free language subset is supported: no load, IO, reflection, iteration or external
 * modules. ASTs and the initialized price tables are shared; every evaluation has private function
 * globals, locals, PRNG and operation budget.
 */
public final class SalvageFormulas {
  private static final List<String> SCRIPTS =
      List.of(
          "PriceTable.lua", "GetPrice.lua", "GetDisassembleFee.lua", "GetDisassembleOutputId.lua");
  private final Map<String, Fn> fn;
  private final Map<String, Object> initial;
  private final Path resourceRoot;
  private String disassemblySource;

  public SalvageFormulas(Path resource) throws IOException {
    resourceRoot = resource;
    Map<String, Fn> defs = new HashMap<>();
    List<Map.Entry<Chunk, List<Stmt>>> chunks = new ArrayList<>();
    for (String name : SCRIPTS) {
      Path file = resource.resolve("Common/Script/Formula").resolve(name);
      if (Files.size(file) > 1024 * 1024) {
        throw new IOException("Salvage formula exceeds local size limit: " + name);
      }

      String source = Files.readString(file, StandardCharsets.ISO_8859_1);
      if (source.startsWith("\u00ef\u00bb\u00bf")) {
        source = source.substring(3);
      }

      Chunk chunk = new Chunk();
      SalvageFormulaParser parser = new SalvageFormulaParser(name, source, defs, chunk);
      chunks.add(Map.entry(chunk, parser.block(Set.of("<eof>"), true)));
    }
    fn = Map.copyOf(defs);
    var env = new Env(fn, new HashMap<>(), null);
    for (var entry : chunks) {
      Chunk chunk = entry.getKey();
      block(entry.getValue(), new Scope(env, null, chunk, chunk.upvalues));
      chunk.freeze();
    }
    Map<String, Object> freeze = new HashMap<>();
    env.globals.forEach(
        (text, inputValue) ->
            freeze.put(text, inputValue instanceof Map<?, ?> map ? Map.copyOf(map) : inputValue));
    initial = Map.copyOf(freeze);
    for (String key : List.of("GetSellPrice", "GetDisassembleFee", "GetDisassembleOutputId")) {
      if (!fn.containsKey(key)) {
        throw new IllegalArgumentException("Installed salvage formula is missing " + key);
      }
    }
  }

  /** Resolve a duplicate catalogue key only through the installed first-party table manifest. */
  synchronized String disassemblySource() {
    if (disassemblySource == null) {
      try {
        var root = resourceRoot.resolve("Common/Database").toRealPath();
        var doc = org.jfzr.data.dao.QuestRulesDao.document(root.resolve("DBList.xml"));
        var database = org.jfzr.data.dao.QuestRulesDao.read(doc.getDocumentElement())
            .child("DatabaseList");
        String declared = database.value("ItemDisassemblyInfoPath");
        String prefix = "/Database/";
        if (!declared.startsWith(prefix)) {
          throw new IllegalArgumentException("Invalid disassembly definition path");
        }
        String file = declared.substring(prefix.length());
        if (!file.matches("ItemDisassemblyInfo(?:_[A-Za-z0-9_-]+)?[.]xml")) {
          throw new IllegalArgumentException("Unknown disassembly definition path");
        }
        var table = root.resolve(file);
        if (!Files.isRegularFile(table) || !table.toRealPath().startsWith(root)) {
          throw new IllegalArgumentException("Missing local disassembly definition");
        }
        disassemblySource = file;
      } catch (Exception failure) {
        throw new IllegalArgumentException("Ambiguous catalogue without local disassembly authority", failure);
      }
    }
    return disassemblySource;
  }

  /** Execute the installed pure price function, preserving its level/grade branches. */
  public double equipmentPrice(int level, String grade) {
    var env = new Env(fn, new HashMap<>(initial), null);
    double price = num(env.call("GetSellPrice", List.of((double) level, grade, "EQUIPMENT")));
    if (!Double.isFinite(price) || price < 0) {
      throw new IllegalArgumentException("Invalid equipment price");
    }

    return price;
  }

  public record Quote(String outputKey, int fee) {}

  public Quote quote(
      String item, int level, String grade, String tab, String part, RandomGenerator rng) {
    Objects.requireNonNull(rng);
    Env env = new Env(fn, new HashMap<>(initial), rng);
    Object amount = env.call("GetDisassembleFee", List.of(item, (double) level, grade));
    Object key =
        env.call("GetDisassembleOutputId", List.of(item, (double) level, grade, tab, part));
    double fee = num(amount);
    if (!Double.isFinite(fee)
        || fee < 0
        || fee > Integer.MAX_VALUE
        || !(key instanceof String text)
        || text.isBlank()
        || text.length() > 240) {
      throw new IllegalArgumentException("Unsupported local salvage rule");
    }

    return new Quote(text, Math.max(1, (int) Math.floor(fee)));
  }

}
