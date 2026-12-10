import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.regex.*;

/**
 * Offline analyser for the JFZR server log and uplink dump.
 *
 * <p>Checks every logged frame against the 6-byte header contract
 * (2B total length LE, 2B stream hash LE, 2B opcode LE) and prints a
 * per-connection timeline plus an opcode histogram. No server needed.</p>
 *
 * Usage: java TraceAnalyzer.java <server.log> [uplink.jsonl]
 */
public final class TraceAnalyzer {
    private static final Pattern LINE = Pattern.compile("^(\\d{4}-\\d\\d-\\d\\d \\d\\d:\\d\\d:\\d\\d\\.\\d+) +(\\w+) +\\[([^\\]]+)\\] +([\\w.$]+) - (.*)$");
    private static final Pattern FRAME = Pattern.compile("(收帧|发帧) op=0x([0-9A-Fa-f]+) len=(\\d+) body=([0-9A-Fa-f]*)");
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
        Map<String, Conn> conns = new LinkedHashMap<>();
        int lines = 0, frames = 0, bad = 0, unknown = 0;
        List<String> samples = new ArrayList<>();
        try (BufferedReader reader = Files.newBufferedReader(log, StandardCharsets.UTF_8)) {
            for (String line; (line = reader.readLine()) != null;) {
                lines++;
                Matcher lm = LINE.matcher(line);
                if (!lm.matches()) continue;
                String time = lm.group(1);
                String msg = lm.group(5);
                Matcher fm = FRAME.matcher(msg);
                if (!fm.find()) continue;
                frames++;
                boolean out = fm.group(1).equals("发帧");
                String op = "0x" + fm.group(2).toUpperCase(Locale.ROOT);
                int len;
                try { len = Integer.parseInt(fm.group(3)); }
                catch (NumberFormatException e) { bad++; continue; }
                String body = fm.group(4);
                Matcher cm = CONN.matcher(msg);
                String id = cm.find() ? cm.group(1) + "#" + cm.group(2) : "?";
                Conn c = conns.computeIfAbsent(id, k -> { Conn n = new Conn(); n.id = k; return n; });
                if (c.first == null) c.first = time;
                c.last = time;
                int bodyBytes = body.length() / 2;
                int declaredTotal = out ? len : len + 6;   // 发帧 logs total, 收帧 logs body length
                boolean truncated = bodyBytes + 6 < declaredTotal;
                if ((body.length() & 1) != 0 || bodyBytes + 6 > declaredTotal) {
                    c.badLen++;
                    bad++;
                    if (samples.size() < 5) samples.add(id + " " + op + " declared=" + declaredTotal + " body=" + bodyBytes);
                }
                if (truncated) c.truncated++;
                if (msg.contains("已加密")) c.crypted++;
                if (out) { c.tx++; c.txBytes += declaredTotal; } else { c.rx++; c.rxBytes += declaredTotal; }
                c.ops.merge(op, 1, Integer::sum);
                if (c.timeline.size() < 12) {
                    c.timeline.add((out ? "-> " : "<- ") + op + " len=" + len + " @" + time.substring(11));
                }
            }
        }
        System.out.println("== server.log ==");
        System.out.println("lines=" + lines + " frames=" + frames + " connections=" + conns.size()
                + " badLen=" + bad);
        if (!samples.isEmpty()) {
            System.out.println("badLen samples:");
            for (String s : samples) System.out.println("  " + s);
        }
        for (Conn c : conns.values()) {
            System.out.printf("%-14s %s..%s rx=%d/%dB tx=%d/%dB crypted=%d truncated=%d ops=%d%n",
                    c.id, c.first.substring(11), c.last.substring(11),
                    c.rx, c.rxBytes, c.tx, c.txBytes, c.crypted, c.truncated, c.ops.size());
            System.out.println("   top: " + top(c.ops, 8));
            if (c.timeline.size() > 0) {
                System.out.println("   first: " + String.join(" | ", c.timeline.subList(0, Math.min(12, c.timeline.size()))));
            }
        }
        Conn biggest = conns.values().stream().max(Comparator.comparingInt(x -> x.rx + x.tx)).orElse(null);
        if (biggest != null) {
            System.out.println("== timeline: " + biggest.id + " ==");
            for (String s : biggest.timeline) System.out.println("  " + s);
        }
        if (args.length > 1) {
            Path up = Path.of(args[1]);
            int n = 0, ubad = 0;
            TreeMap<String, Integer> hist = new TreeMap<>();
            try (BufferedReader reader = Files.newBufferedReader(up, StandardCharsets.UTF_8)) {
                for (String line; (line = reader.readLine()) != null;) {
                    if (!line.contains("\"op\"")) continue;
                    n++;
                    Matcher m = Pattern.compile("\"op\":\"(0x[0-9A-Fa-f]+)\",\"len\":(\\d+),\"hex\":\"([0-9A-Fa-f]*)\"").matcher(line);
                    if (!m.find()) { ubad++; continue; }
                    int declared;
                    try { declared = Integer.parseInt(m.group(2)); }
                    catch (NumberFormatException e) { ubad++; continue; }
                    int actual = m.group(3).length() / 2;
                    if ((m.group(3).length() & 1) != 0 || declared != actual) ubad++;
                    hist.merge(m.group(1).toUpperCase(Locale.ROOT), 1, Integer::sum);
                }
            }
            System.out.println("== uplink.jsonl ==");
            System.out.println("records=" + n + " lengthMismatch=" + ubad + " distinctOps=" + hist.size());
            System.out.println("top: " + top(hist, 12));
        }
    }

    static String top(Map<String, Integer> map, int n) {
        StringBuilder sb = new StringBuilder();
        map.entrySet().stream().sorted((a, b) -> b.getValue() - a.getValue()).limit(n)
                .forEach(e -> sb.append(e.getKey()).append('x').append(e.getValue()).append(' '));
        return sb.toString();
    }
}