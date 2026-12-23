// 【职责】把已安装价格与分解脚本的已支持语句解析为表达式，不执行文件以外的功能。
// 【入口】每个原版脚本进入一个独立词流；词法错误保留脚本名和位置。
// 【不变量】保留已有文法、短路顺序、结合律和作用域；不注册或放宽语法能力。
// 【复核】两套实现须在同一原版四文件、同一角色装备和随机流上得到同一输出。
package org.jfzr.economy;

import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import static org.jfzr.economy.SalvageFormulaRuntime.*;

final class SalvageFormulaParser {
  private static final Pattern LEX =
      Pattern.compile(
          "--\\[\\[.*?\\]\\]|--[^\\r\\n]*|\\s+"
              + "|[A-Za-z_][A-Za-z_0-9]*|\\d+(?:\\.\\d+)?|\"(?:\\\\.|[^\"\\\\])*\"|'(?:\\\\.|[^'\\\\])*'"
              + "|~=|==|<=|>=|\\.\\.|[-+*/%=.,;()\\[\\]{}<>]",
          Pattern.DOTALL);

  final List<String> words = new ArrayList<>();
  final String name;
  final Map<String, Fn> defs;
  final Chunk chunk;
  int at;

  SalvageFormulaParser(String name, String src, Map<String, Fn> defs, Chunk chunk) {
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
          return SalvageFormulaRuntime.block(arms.get(i), new Scope(scope.env, scope, scope.chunk));
        }
      }
      return SalvageFormulaRuntime.block(tail, new Scope(scope.env, scope, scope.chunk));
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
    String start = t();
    if (accept("-")) {
      Expr operand = expr(7);
      return scope -> -num(operand.run(scope));
    }
    if (accept("not")) {
      Expr operand = expr(7);
      return scope -> !truth(operand.run(scope));
    }
    if (accept("(")) {
      Expr grouped = expr(0);
      expect(")");
      return grouped;
    }
    if (accept("{")) {
      return tableLiteral();
    }
    if (start.startsWith("\"") || start.startsWith("'")) {
      String literal = take().substring(1, start.length() - 1);
      if (literal.contains("\\")) {
        throw error("escaped formula literal unsupported");
      }
      return scope -> literal;
    }
    if (Character.isDigit(start.charAt(0))) {
      double number = Double.parseDouble(take());
      return scope -> number;
    }
    if (accept("nil")) {
      return scope -> NIL;
    }
    if (accept("true")) {
      return scope -> true;
    }
    if (accept("false")) {
      return scope -> false;
    }
    return identifierExpression();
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
      return scope -> {
        List<Object> currentEntries = new ArrayList<>();
        for (Expr argument : args) {
          currentEntries.add(argument.run(scope));
        }
        return scope.env.call(key, currentEntries, scope.chunk);
      };
    }
    return scope -> scope.get(key);
  }

  Expr indexed(Expr currentExpr) {
    while (accept("[")) {
      Expr tableExpression = currentExpr;
      Expr indexExpression = expr(0);
      expect("]");
      currentExpr =
          scope -> {
            Object table = tableExpression.run(scope);
            if (!(table instanceof Map<?, ?> lookup)) {
              throw new IllegalArgumentException("Missing Lua table");
            }
            Object val = lookup.get(indexExpression.run(scope));
            return val == null ? NIL : val;
          };
    }
    return currentExpr;
  }

  Expr expr(int min) {
    Expr currentExpr = indexed(primary());
    while (prec(t()) >= min) {
      String op = take();
      Expr left = currentExpr;
      Expr right = expr(prec(op) + (op.equals("..") ? 0 : 1));
      currentExpr =
          scope -> {
            scope.env.tick();
            Object currentRun = left.run(scope);
            if (op.equals("or")) {
              return truth(currentRun) ? currentRun : right.run(scope);
            }
            if (op.equals("and")) {
              return truth(currentRun) ? right.run(scope) : currentRun;
            }
            return apply(op, currentRun, right.run(scope));
          };
    }
    return currentExpr;
  }
}
