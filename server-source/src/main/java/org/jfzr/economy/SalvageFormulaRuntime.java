// 【职责】执行装备定价和分解的受限原版 Lua 值、作用域和内置函数。
// 【入口】SalvageFormulas 加载四份正式公式，解析器生成类型化表达式；每次求值使用私有环境。
// 【不变量】保留价格计算、随机调用次序、原有指令预算和深度限制；不加载外部模块。
// 【复核】清单中真实装备的报价位模式及双录 SQLite 分解事务必须与公开旧入口相符。
package org.jfzr.economy;

import java.util.*;
import java.util.random.RandomGenerator;

final class SalvageFormulaRuntime {
  private SalvageFormulaRuntime() {}

  static final class Chunk {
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

  record Fn(List<String> args, List<Stmt> body, Chunk chunk) {}

  interface Expr {
    Object run(Scope scope);
  }

  interface Stmt {
    Ret run(Scope scope);
  }

  record Ret(Object value) {}

  static final Object NIL = new Object();
  static final class Env {
    final Map<String, Fn> functions;
    final Map<String, Object> globals;
    final RandomGenerator rng;
    int budget = 25000, depth;

    Env(Map<String, Fn> entryValue, Map<String, Object> globals, RandomGenerator rng) {
      this.functions = entryValue;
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
          return inputEntries.stream().mapToDouble(SalvageFormulaRuntime::num).max().orElseThrow();
        case "math.min":
          return inputEntries.stream().mapToDouble(SalvageFormulaRuntime::num).min().orElseThrow();
        case "math.floor":
          return Math.floor(num(inputEntries.get(0)));
        case "string.lower":
          return str(inputEntries.get(0)).toLowerCase(Locale.ROOT);
        case "string.upper":
          return str(inputEntries.get(0)).toUpperCase(Locale.ROOT);
        case "tonumber":
          return toNumber(inputEntries);
        case "tostring":
          return toText(inputEntries);
        case "string.find":
          return find(inputEntries);
        default:
          return callScript(name, inputEntries, callerChunk);
      }
    }

    private static Object toNumber(List<Object> inputEntries) {
      if (inputEntries.size() != 1) {
        throw new IllegalArgumentException("Unsupported tonumber invocation");
      }

      Object currentValue = inputEntries.get(0);
      if (currentValue instanceof Number number) {
        return number.doubleValue();
      }

      if (currentValue instanceof String text) {
        try {
          double amount = Double.parseDouble(text.trim());
          return Double.isFinite(amount) ? amount : NIL;
        } catch (NumberFormatException ignored) {
          return NIL;
        }
      }
      return NIL;
    }

    private static String toText(List<Object> inputEntries) {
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

    private static Object find(List<Object> inputs) {
      if (inputs.size() != 2) {
        throw new IllegalArgumentException("Unsupported Lua search pattern");
      }
      String needle = str(inputs.get(1));
      if (!needle.matches("[A-Za-z_0-9]*")) {
        throw new IllegalArgumentException("Unsupported Lua search pattern");
      }
      int index = str(inputs.get(0)).indexOf(needle);
      return index == -1 ? NIL : (double) (index + 1);
    }

    private Object callScript(String name, List<Object> inputEntries, Chunk callerChunk) {
      Fn def =
          (callerChunk != null && callerChunk.localFns.containsKey(name))
              ? callerChunk.localFns.get(name)
              : functions.get(name);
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

  static final class Scope {
    final Env env;
    final Scope parent;
    final Chunk chunk;
    final Map<String, Object> locals;

    Scope(Env entryValue, Scope parent, Chunk chunk) {
      this(entryValue, parent, chunk, new HashMap<>());
    }

    Scope(Env entryValue, Scope parent, Chunk chunk, Map<String, Object> locals) {
      this.env = entryValue;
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

      return env.globals.getOrDefault(key, NIL);
    }

    void assign(String key, Object inputValue) {
      for (Scope scope = this; scope != null; scope = scope.parent) {
        if (scope.locals.containsKey(key)) {
          scope.locals.put(key, inputValue);
          return;
        }
      }
      env.globals.put(key, inputValue);
    }
  }

  static Ret block(List<Stmt> body, Scope scope) {
    for (Stmt statement : body) {
      scope.env.tick();
      Ret ret = statement.run(scope);
      if (ret != null) {
        return ret;
      }
    }
    return null;
  }

  static boolean truth(Object inputValue) {
    return inputValue != NIL && !Boolean.FALSE.equals(inputValue);
  }

  static double num(Object inputValue) {
    if (!(inputValue instanceof Number number)) {
      throw new IllegalArgumentException("Missing numeric salvage rule");
    }
    return number.doubleValue();
  }

  static String str(Object inputValue) {
    if (inputValue instanceof String text) {
      return text;
    }
    if (inputValue instanceof Number number) {
      double amount = number.doubleValue();
      return (amount == (long) amount) ? Long.toString((long) amount) : Double.toString(amount);
    }
    throw new IllegalArgumentException("Expected formula string");
  }

  static Object apply(String op, Object inputValue, Object localValue) {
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

}
