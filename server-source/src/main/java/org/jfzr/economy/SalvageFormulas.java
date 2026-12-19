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
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Reads the four installed Lua data/formula files, not client prices or item IDs. Only their
 * side-effect-free language subset is supported: no load, IO, reflection, iteration or external
 * modules. ASTs and the initialized price tables are shared; every evaluation has private function
 * globals, locals, PRNG and operation budget.
 */
public final class SalvageFormulas {
  private static final class Chunk {
    final Map<String, Fn> localFns = new HashMap<>();
    final Map<String, Object> upvalues = new HashMap<>();

    void freeze() {
      for (var currentEntry : upvalues.entrySet()) {
        if (currentEntry.getValue() instanceof Map<?, ?> map) {
          currentEntry.setValue(Map.copyOf(map));
        }
      }
    }
  }

  private record Fn(List<String> args, List<Stmt> body, Chunk chunk) {}

  private interface Expr {
    Object run(Scope scope);
  }

  private interface Stmt {
    Ret run(Scope scope);
  }

  private record Ret(Object value) {}

  private static final Object NIL = new Object();
  private static final Pattern LEX =
      Pattern.compile(
          "--\\[\\[.*?\\]\\]|--[^\\r\\n]*|\\s+"
              + "|[A-Za-z_][A-Za-z_0-9]*|\\d+(?:\\.\\d+)?|\"(?:\\\\.|[^\"\\\\])*\"|'(?:\\\\.|[^'\\\\])*'"
              + "|~=|==|<=|>=|\\.\\.|[-+*/%=.,;()\\[\\]{}<>]",
          Pattern.DOTALL);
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
      Parser parser = new Parser(name, source, defs, chunk);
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
    double f = num(amount);
    if (!Double.isFinite(f)
        || f < 0
        || f > Integer.MAX_VALUE
        || !(key instanceof String text)
        || text.isBlank()
        || text.length() > 240) {
      throw new IllegalArgumentException("Unsupported local salvage rule");
    }

    return new Quote(text, Math.max(1, (int) Math.floor(f)));
  }

  private static final class Env {
    final Map<String, Fn> f;
    final Map<String, Object> globals;
    final RandomGenerator rng;
    int budget = 25000, depth;

    Env(Map<String, Fn> entryValue, Map<String, Object> globals, RandomGenerator rng) {
      this.f = entryValue;
      this.globals = globals;
      this.rng = rng;
    }

    void tick() {
      if (--budget < 0) {
        throw new IllegalArgumentException("Salvage formula operation limit");
      }
    }

    Object call(String name, List<Object> inputEntries) {
      return call(name, inputEntries, null);
    }

    Object call(String name, List<Object> inputEntries, Chunk callerChunk) {
      tick();
      switch (name) {
        case "Random":
          {
            if (rng == null || !inputEntries.isEmpty()) {
              throw new IllegalArgumentException("Invalid Random invocation");
            }
            return rng.nextDouble();
          }
        case "math.max":
          return inputEntries.stream().mapToDouble(SalvageFormulas::num).max().orElseThrow();
        case "math.min":
          return inputEntries.stream().mapToDouble(SalvageFormulas::num).min().orElseThrow();
        case "math.floor":
          return Math.floor(num(inputEntries.get(0)));
        case "string.lower":
          return str(inputEntries.get(0)).toLowerCase(Locale.ROOT);
        case "string.upper":
          return str(inputEntries.get(0)).toUpperCase(Locale.ROOT);
        case "tonumber":
          {
            if (inputEntries.size() != 1) {
              throw new IllegalArgumentException("Unsupported tonumber invocation");
            }

            Object currentValue = inputEntries.get(0);
            if (currentValue instanceof Number number) {
              return number.doubleValue();
            }

            if (currentValue instanceof String text) {
              try {
                double d = Double.parseDouble(text.trim());
                return Double.isFinite(d) ? d : NIL;
              } catch (NumberFormatException ignored) {
                return NIL;
              }
            }
            return NIL;
          }
        case "tostring":
          {
            if (inputEntries.size() != 1) {
              throw new IllegalArgumentException("Unsupported tostring invocation");
            }

            Object localValue = inputEntries.get(0);
            if (localValue == NIL) {
              return "nil";
            }
            if (localValue instanceof Boolean booleanValue) {
              return booleanValue.toString();
            }
            return str(localValue);
          }
        case "string.find":
          {
            String needle = str(inputEntries.get(1));
            if (!needle.matches("[A-Za-z_0-9]*") || inputEntries.size() != 2) {
              throw new IllegalArgumentException("Unsupported Lua search pattern");
            }

            int i = str(inputEntries.get(0)).indexOf(needle);
            return i == -1 ? NIL : (double) (i + 1);
          }
      }
      Fn def =
          (callerChunk != null && callerChunk.localFns.containsKey(name))
              ? callerChunk.localFns.get(name)
              : f.get(name);
      if (def == null || depth >= 32) {
        throw new IllegalArgumentException("Unknown/recursive salvage formula: " + name);
      }

      Scope sub = new Scope(this, null, def.chunk);
      for (int i = 0; i < def.args.size(); i++) {
        sub.locals.put(def.args.get(i), i < inputEntries.size() ? inputEntries.get(i) : NIL);
      }

      depth++;
      try {
        Ret ret = block(def.body, sub);
        return ret == null ? NIL : ret.value;
      } finally {
        depth--;
      }
    }
  }

  private static final class Scope {
    final Env e;
    final Scope parent;
    final Chunk chunk;
    final Map<String, Object> locals;

    Scope(Env entryValue, Scope parent, Chunk chunk) {
      this(entryValue, parent, chunk, new HashMap<>());
    }

    Scope(Env entryValue, Scope parent, Chunk chunk, Map<String, Object> locals) {
      this.e = entryValue;
      this.parent = parent;
      this.chunk = chunk;
      this.locals = locals;
    }

    Object get(String key) {
      for (Scope scope = this; scope != null; scope = scope.parent) {
        if (scope.locals.containsKey(key)) {
          return scope.locals.get(key);
        }
      }

      if (chunk != null && chunk.upvalues.containsKey(key)) {
        return chunk.upvalues.get(key);
      }

      return e.globals.getOrDefault(key, NIL);
    }

    void assign(String key, Object inputValue) {
      for (Scope scope = this; scope != null; scope = scope.parent) {
        if (scope.locals.containsKey(key)) {
          scope.locals.put(key, inputValue);
          return;
        }
      }
      e.globals.put(key, inputValue);
    }
  }

  private static Ret block(List<Stmt> body, Scope scope) {
    for (Stmt st : body) {
      scope.e.tick();
      Ret ret = st.run(scope);
      if (ret != null) {
        return ret;
      }
    }
    return null;
  }

  private static boolean truth(Object inputValue) {
    return inputValue != NIL && !Boolean.FALSE.equals(inputValue);
  }

  private static double num(Object inputValue) {
    if (!(inputValue instanceof Number number)) {
      throw new IllegalArgumentException("Missing numeric salvage rule");
    }
    return number.doubleValue();
  }

  private static String str(Object inputValue) {
    if (inputValue instanceof String text) {
      return text;
    }
    if (inputValue instanceof Number number) {
      double d = number.doubleValue();
      return (d == (long) d) ? Long.toString((long) d) : Double.toString(d);
    }
    throw new IllegalArgumentException("Expected formula string");
  }

  private static Object apply(String op, Object inputValue, Object localValue) {
    return switch (op) {
      case "+" -> num(inputValue) + num(localValue);
      case "-" -> num(inputValue) - num(localValue);
      case "*" -> num(inputValue) * num(localValue);
      case "/" -> num(inputValue) / num(localValue);
      case "%" -> num(inputValue) - Math.floor(num(inputValue) / num(localValue)) * num(localValue);
      case ".." -> str(inputValue) + str(localValue);
      case "==" -> Objects.equals(inputValue, localValue);
      case "~=" -> !Objects.equals(inputValue, localValue);
      case "<" -> num(inputValue) < num(localValue);
      case ">" -> num(inputValue) > num(localValue);
      case "<=" -> num(inputValue) <= num(localValue);
      case ">=" -> num(inputValue) >= num(localValue);
      default -> throw new IllegalArgumentException(op);
    };
  }

  private static final class Parser {
    final List<String> words = new ArrayList<>();
    final String name;
    final Map<String, Fn> defs;
    final Chunk chunk;
    int at;

    Parser(String name, String src, Map<String, Fn> defs, Chunk chunk) {
      this.name = name;
      this.defs = defs;
      this.chunk = chunk;
      Matcher matcher = LEX.matcher(src);
      int end = 0;
      while (end < src.length()) {
        matcher.region(end, src.length());
        if (!matcher.lookingAt()) {
          throw new IllegalArgumentException(name + ": unsupported token at " + end);
        }

        String group = matcher.group();
        if (!group.isBlank() && !group.startsWith("--")) {
          words.add(group);
        }
        end = matcher.end();
      }
      words.add("<eof>");
    }

    String t() {
      return words.get(at);
    }

    String take() {
      String currentKey = t();
      if (currentKey.equals("<eof>")) {
        throw error("unexpected end");
      }
      at++;
      return currentKey;
    }

    boolean accept(String acceptKey) {
      if (t().equals(acceptKey)) {
        take();
        return true;
      }
      return false;
    }

    void expect(String expectKey) {
      if (!accept(expectKey)) {
        throw error("expected " + expectKey);
      }
    }

    String id() {
      if (!t().matches("[A-Za-z_][A-Za-z_0-9]*")) {
        throw error("expected name");
      }
      return take();
    }

    RuntimeException error(String why) {
      return new IllegalArgumentException(name + " at token " + at + " (" + t() + "): " + why);
    }

    List<Stmt> block(Set<String> end, boolean top) {
      List<Stmt> result = new ArrayList<>();
      while (!end.contains(t())) {
        if (accept(";")) {
          continue;
        }

        boolean localFn =
            t().equals("local") && at + 1 < words.size() && words.get(at + 1).equals("function");
        if (localFn) {
          take();
        }

        if (accept("function")) {
          parseFunction(top, localFn);
          continue;
        }
        if (accept("if")) {
          result.add(parseConditional());
          continue;
        }
        if (accept("return")) {
          Expr currentExpr = expr(0);
          result.add(inputScope -> new Ret(currentExpr.run(inputScope)));
          continue;
        }
        result.add(parseAssignment(top));
      }
      return List.copyOf(result);
    }

    void parseFunction(boolean top, boolean localFn) {
      if (!top) {
        throw error("no nested definitions");
      }
      String key = id();
      expect("(");
      List<String> args = new ArrayList<>();
      if (!t().equals(")")) {
        do {
          args.add(id());
        } while (accept(","));
      }
      expect(")");
      List<Stmt> stmtList = block(Set.of("end"), false);
      expect("end");
      Map<String, Fn> target = localFn ? chunk.localFns : defs;
      if (target.putIfAbsent(key, new Fn(List.copyOf(args), stmtList, chunk)) != null) {
        throw error("duplicate function");
      }
    }

    Stmt parseConditional() {
      List<Expr> conds = new ArrayList<>();
      List<List<Stmt>> arms = new ArrayList<>();
      do {
        conds.add(expr(0));
        expect("then");
        arms.add(block(Set.of("elseif", "else", "end"), false));
      } while (accept("elseif"));
      List<Stmt> tail = accept("else") ? block(Set.of("end"), false) : List.of();
      expect("end");
      return scope -> {
        for (int i = 0; i < conds.size(); i++) {
          if (truth(conds.get(i).run(scope))) {
            return SalvageFormulas.block(arms.get(i), new Scope(scope.e, scope, scope.chunk));
          }
        }
        return SalvageFormulas.block(tail, new Scope(scope.e, scope, scope.chunk));
      };
    }

    Stmt parseAssignment(boolean top) {
      boolean local = accept("local");
      String key = id();
      Expr ix = null;
      if (accept("[")) {
        if (!top) {
          throw error("mutable global tables in a function are disallowed");
        }
        ix = expr(0);
        expect("]");
      }
      expect("=");
      Expr val = expr(0), index = ix;
      return localScope -> {
        Object currentRun = val.run(localScope);
        if (index != null) {
          @SuppressWarnings("unchecked")
          var tab = (Map<Object, Object>) localScope.get(key);
          tab.put(index.run(localScope), currentRun);
        } else if (local) {
          localScope.locals.put(key, currentRun);
        } else {
          localScope.assign(key, currentRun);
        }
        return null;
      };
    }

    static int prec(String op) {
      return switch (op) {
        case "or" -> 1;
        case "and" -> 2;
        case "==", "~=", "<", ">", "<=", ">=" -> 3;
        case ".." -> 4;
        case "+", "-" -> 5;
        case "*", "/", "%" -> 6;
        default -> -1;
      };
    }

    Expr primary() {
      Expr currentExpr;
      String start = t();
      if (accept("-")) {
        Expr localExpr = expr(7);
        currentExpr = scope -> -num(localExpr.run(scope));
      } else if (accept("not")) {
        Expr expr2 = expr(7);
        currentExpr = inputScope -> !truth(expr2.run(inputScope));
      } else if (accept("(")) {
        currentExpr = expr(0);
        expect(")");
      } else if (accept("{")) {
        currentExpr = tableLiteral();
      } else if (start.startsWith("\"") || start.startsWith("'")) {
        String val = take().substring(1, start.length() - 1);
        if (val.contains("\\")) {
          throw error("escaped formula literal unsupported");
        }
        currentExpr = scope2 -> val;
      } else if (Character.isDigit(start.charAt(0))) {
        double v = Double.parseDouble(take());
        currentExpr = scope3 -> v;
      } else if (accept("nil")) {
        currentExpr = scope4 -> NIL;
      } else if (accept("true")) {
        currentExpr = scope5 -> true;
      } else if (accept("false")) {
        currentExpr = scope6 -> false;
      } else {
        currentExpr = identifierExpression();
      }
      return currentExpr;
    }

    Expr tableLiteral() {
      List<Map.Entry<String, Expr>> entries = new ArrayList<>();
      if (!t().equals("}")) {
        do {
          String key = id();
          expect("=");
          entries.add(Map.entry(key, expr(0)));
        } while (accept(",") && !t().equals("}"));
      }
      expect("}");
      return localScope -> {
        Map<Object, Object> map = new HashMap<>();
        for (var entry : entries) {
          map.put(entry.getKey(), entry.getValue().run(localScope));
        }
        return map;
      };
    }

    Expr identifierExpression() {
      String base = id();
      if (accept(".")) {
        base += "." + id();
      }
      String key = base;
      if (accept("(")) {
        List<Expr> args = new ArrayList<>();
        if (!t().equals(")")) {
          do {
            args.add(expr(0));
          } while (accept(","));
        }
        expect(")");
        return scope7 -> {
          List<Object> currentEntries = new ArrayList<>();
          for (Expr expr3 : args) {
            currentEntries.add(expr3.run(scope7));
          }
          return scope7.e.call(key, currentEntries, scope7.chunk);
        };
      }
      return scope8 -> scope8.get(key);
    }

    Expr indexed(Expr currentExpr) {
      while (accept("[")) {
        Expr old = currentExpr, expr4 = expr(0);
        expect("]");
        currentExpr =
            scope9 -> {
              Object table = old.run(scope9);
              if (!(table instanceof Map<?, ?> lookup)) {
                throw new IllegalArgumentException("Missing Lua table");
              }
              Object val = lookup.get(expr4.run(scope9));
              return val == null ? NIL : val;
            };
      }
      return currentExpr;
    }

    Expr expr(int min) {
      Expr currentExpr = indexed(primary());
      while (prec(t()) >= min) {
        String op = take();
        Expr expr5 = currentExpr, expr6 = expr(prec(op) + (op.equals("..") ? 0 : 1));
        currentExpr =
            scope10 -> {
              scope10.e.tick();
              Object currentRun = expr5.run(scope10);
              if (op.equals("or")) {
                return truth(currentRun) ? currentRun : expr6.run(scope10);
              }
              if (op.equals("and")) {
                return truth(currentRun) ? expr6.run(scope10) : currentRun;
              }
              return apply(op, currentRun, expr6.run(scope10));
            };
      }
      return currentExpr;
    }
  }
}
