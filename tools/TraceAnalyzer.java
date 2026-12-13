import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.regex.*;

/**
 * Offline analyser for the JFZR server log and uplink dump.
 *
 * <p>Checks every logged frame against the 6-byte header contract (2B total length LE, 2B stream
 * hash LE, 2B opcode LE) and prints a per-connection timeline plus an opcode histogram. No server
 * needed. Usage: java TraceAnalyzer.java <server.log> [uplink.jsonl]
 */
public final class TraceAnalyzer {
  private static final Pattern LINE =
      Pattern.compile(
          "^(\\d{4}-\\d\\d-\\d\\d \\d\\d:\\d\\d:\\d\\d\\.\\d+) +(\\w+) +\\[([^\\]]+)\\] +([\\w.$]+) - (.*)$");
  private static final Pattern FRAME =
      Pattern.compile("(收帧|发帧) op=0x([0-9A-Fa-f]+) len=(\\d+) body=([0-9A-Fa-f]*)");
  private static final Pattern CONN = Pattern.compile("(worldstatus|gateway|game)#(\\d+)@(\\S+)");

  static final class Conn {
    String id;
    String first;
    String last;
    int rx, tx, badLen, crypted, truncated;
    long rxBytes, txBytes;
    final LinkedHashMap<String, Integer> ops = new LinkedHashMap<>();
    final List<String> timeline = new ArrayList<>();
  }

  public static void main(String[] args) throws Exception {
    Path log = Path.of(args[0]);
    Map<String, Conn> connections = new LinkedHashMap<>();
    int lines = 0, frames = 0, bad = 0;
    List<String> samples = new ArrayList<>();
    try (BufferedReader reader = Files.newBufferedReader(log, StandardCharsets.UTF_8)) {
      for (String line; (line = reader.readLine()) != null; ) {
        lines++;
        Matcher lineMatch = LINE.matcher(line);
        if (!lineMatch.matches()) {
          continue;
        }

        String time = lineMatch.group(1);
        String message = lineMatch.group(5);
        Matcher frameMatch = FRAME.matcher(message);
        if (!frameMatch.find()) {
          continue;
        }

        frames++;
        boolean out = frameMatch.group(1).equals("发帧");
        String op = "0x" + frameMatch.group(2).toUpperCase(Locale.ROOT);
        int len;
        try {
          len = Integer.parseInt(frameMatch.group(3));
        } catch (NumberFormatException e) {
          bad++;
          continue;
        }
        String body = frameMatch.group(4);
        Matcher connectionMatch = CONN.matcher(message);
        String id =
            connectionMatch.find()
                ? connectionMatch.group(1) + "#" + connectionMatch.group(2)
                : "?";
        Conn connection =
            connections.computeIfAbsent(
                id,
                k -> {
                  Conn n = new Conn();
                  n.id = k;
                  return n;
                });
        if (connection.first == null) {
          connection.first = time;
        }

        connection.last = time;
        int bodyBytes = body.length() / 2;
        int declaredTotal = out ? len : len + 6; // 发帧 logs total, 收帧 logs body length
        boolean truncated = bodyBytes + 6 < declaredTotal;
        if ((body.length() & 1) != 0 || bodyBytes + 6 > declaredTotal) {
          connection.badLen++;
          bad++;
          if (samples.size() < 5) {
            samples.add(id + " " + op + " declared=" + declaredTotal + " body=" + bodyBytes);
          }
        }
        accumulate(connection, message, time, op, out, len, declaredTotal, truncated);
      }
    }
    report(connections, lines, frames, bad, samples);
    if (args.length > 1) {
      reportUplinks(Path.of(args[1]));
    }
  }

  private static void reportUplinks(Path up) throws Exception {
    int n = 0, invalidUplinks = 0;
    TreeMap<String, Integer> hist = new TreeMap<>();
    try (BufferedReader reader = Files.newBufferedReader(up, StandardCharsets.UTF_8)) {
      for (String line; (line = reader.readLine()) != null; ) {
        if (!line.contains("\"op\"")) {
          continue;
        }

        n++;
        Matcher m =
            Pattern.compile("\"op\":\"(0x[0-9A-Fa-f]+)\",\"len\":(\\d+),\"hex\":\"([0-9A-Fa-f]*)\"")
                .matcher(line);
        if (!m.find()) {
          invalidUplinks++;
          continue;
        }
        int declared;
        try {
          declared = Integer.parseInt(m.group(2));
        } catch (NumberFormatException e) {
          invalidUplinks++;
          continue;
        }
        int actual = m.group(3).length() / 2;
        if ((m.group(3).length() & 1) != 0 || declared != actual) {
          invalidUplinks++;
        }

        hist.merge(m.group(1).toUpperCase(Locale.ROOT), 1, Integer::sum);
      }
    }
    System.out.println("== uplink.jsonl ==");
    System.out.println(
        "records=" + n + " lengthMismatch=" + invalidUplinks + " distinctOps=" + hist.size());
    System.out.println("top: " + top(hist, 12));
  }

  private static void accumulate(
      Conn connection,
      String message,
      String time,
      String op,
      boolean out,
      int len,
      int declaredTotal,
      boolean truncated) {
    if (truncated) {
      connection.truncated++;
    }

    if (message.contains("已加密")) {
      connection.crypted++;
    }

    if (out) {
      connection.tx++;
      connection.txBytes += declaredTotal;
    } else {
      connection.rx++;
      connection.rxBytes += declaredTotal;
    }
    connection.ops.merge(op, 1, Integer::sum);
    if (connection.timeline.size() < 12) {
      connection.timeline.add(
          (out ? "-> " : "<- ") + op + " len=" + len + " @" + time.substring(11));
    }
  }

  private static void report(
      Map<String, Conn> connections, int lines, int frames, int bad, List<String> samples) {
    System.out.println("== server.log ==");
    System.out.println(
        "lines="
            + lines
            + " frames="
            + frames
            + " connections="
            + connections.size()
            + " badLen="
            + bad);
    if (!samples.isEmpty()) {
      System.out.println("badLen samples:");
      for (String sample : samples) {
        System.out.println("  " + sample);
      }
    }
    for (Conn connection : connections.values()) {
      System.out.printf(
          "%-14s %s..%s rx=%d/%dB tx=%d/%dB crypted=%d truncated=%d ops=%d%n",
          connection.id,
          connection.first.substring(11),
          connection.last.substring(11),
          connection.rx,
          connection.rxBytes,
          connection.tx,
          connection.txBytes,
          connection.crypted,
          connection.truncated,
          connection.ops.size());
      System.out.println("   top: " + top(connection.ops, 8));
      if (connection.timeline.size() > 0) {
        System.out.println(
            "   first: "
                + String.join(
                    " | ",
                    connection.timeline.subList(0, Math.min(12, connection.timeline.size()))));
      }
    }
    Conn biggest =
        connections.values().stream().max(Comparator.comparingInt(x -> x.rx + x.tx)).orElse(null);
    if (biggest != null) {
      System.out.println("== timeline: " + biggest.id + " ==");
      for (String sample : biggest.timeline) {
        System.out.println("  " + sample);
      }
    }
  }

  static String top(Map<String, Integer> map, int n) {
    StringBuilder sb = new StringBuilder();
    map.entrySet().stream()
        .sorted((a, b) -> b.getValue() - a.getValue())
        .limit(n)
        .forEach(e -> sb.append(e.getKey()).append('x').append(e.getValue()).append(' '));
    return sb.toString();
  }
}
