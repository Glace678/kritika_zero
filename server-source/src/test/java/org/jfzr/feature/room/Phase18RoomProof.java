// 四个测试席来自同一机主：四条真实 TCP 回环、一个测试宿主线程；不公开端口、不模拟原版登录。
package org.jfzr.feature.room;

import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import org.jfzr.admin.AdminSupport;

public final class Phase18RoomProof {
  static final int N = 4;

  static void need(boolean pass, String reason) {
    if (!pass) {
      throw new AssertionError(reason);
    }
  }

  record Pipe(Socket socket, BufferedReader in, PrintWriter out) implements AutoCloseable {
    static Pipe open(Socket s) throws IOException {
      s.setTcpNoDelay(true);
      s.setSoTimeout(2200);
      return new Pipe(
          s,
          new BufferedReader(new InputStreamReader(s.getInputStream(), StandardCharsets.UTF_8)),
          new PrintWriter(
              new OutputStreamWriter(s.getOutputStream(), StandardCharsets.UTF_8), true));
    }

    public void close() throws IOException {
      socket.close();
    }
  }

  static final class Local implements AutoCloseable {
    final RoomInviteLobbyService service = new RoomInviteLobbyService();
    final ArrayBlockingQueue<Integer> order = new ArrayBlockingQueue<>(16);
    final ExecutorService executor = Executors.newSingleThreadExecutor();
    final List<Pipe> seats = new ArrayList<>();
    final ServerSocket listener = new ServerSocket();
    final Set<String> known;
    final List<Double> rtt = new ArrayList<>();
    final Future<?> worker;

    Local(Set<String> ids) throws Exception {
      known = ids;
      listener.bind(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0));
      worker =
          executor.submit(
              () -> {
                serve();
                return null;
              });
      for (int i = 0; i < N; i++) {
        seats.add(Pipe.open(new Socket(listener.getInetAddress(), listener.getLocalPort())));
      }
      for (var p : seats) {
        need("FIXTURE".equals(p.in.readLine()), "local seat failed");
      }
    }

    void serve() throws Exception {
      List<Pipe> connected = new ArrayList<>();
      try {
        for (int i = 0; i < N; i++) {
          var p = Pipe.open(listener.accept());
          connected.add(p);
          p.out.println("FIXTURE");
        }
        for (int i; (i = order.take()) >= 0; ) {
          var p = connected.get(i);
          int trustedFixtureRole = 801 + i;
          String cmd = p.in.readLine();
          if ("measure".equals(cmd)) {
            long t = System.nanoTime();
            p.out.println("TICK");
            need("TOCK".equals(p.in.readLine()), "echo");
            long ns = System.nanoTime() - t;
            need(service.observedRoundTrip(trustedFixtureRole, ns, System.nanoTime()), "room RTT");
            rtt.add(ns / 1e6);
            p.out.println("MEASURED");
            continue;
          }
          p.out.println(
              service.act(trustedFixtureRole, cmd, known::contains, System.nanoTime()).summary());
        }
      } finally {
        for (var p : connected) {
          p.close();
        }
      }
    }

    String send(int i, String cmd) throws Exception {
      order.put(i);
      var p = seats.get(i);
      p.out.println(cmd);
      String out = p.in.readLine();
      if ("TICK".equals(out)) {
        p.out.println("TOCK");
        out = p.in.readLine();
      }
      return out;
    }

    public void close() throws Exception {
      order.offer(-1);
      try {
        worker.get(2, TimeUnit.SECONDS);
      } finally {
        for (var p : seats) {
          p.close();
        }
        listener.close();
        executor.shutdownNow();
      }
    }
  }

  static Map<String, Object> run(Set<String> ids, String stage) throws Exception {
    var evidence = new LinkedHashMap<String, Object>();
    List<Double> joins = new ArrayList<>();
    String finalView;
    try (var local = new Local(ids)) {
      need(
          "UNKNOWN_STAGE".equals(local.send(0, "/room create Not_An_Original_Stage")),
          "unregistered stage");
      String created = local.send(0, "/room create " + stage);
      String code = created.split(" ")[1];
      need(
          code.length() == 6
              && code.chars().allMatch(c -> RoomInviteLobbyService.ALPHABET.indexOf(c) >= 0),
          "six readable characters");
      need("INVALID_CODE".equals(local.send(1, "/room join OI01LL")), "ambiguous code");
      for (int i = 1; i < N; i++) {
        long t = System.nanoTime();
        String r = local.send(i, "/room join " + code);
        joins.add((System.nanoTime() - t) / 1e6);
        need(r.startsWith("JOINED"), "join path");
      }
      need(local.send(3, "/room join " + code).startsWith("JOINED"), "idempotent join");
      need(
          local
              .service
              .act(9000, "/room join " + code, ids::contains, System.nanoTime())
              .status()
              .equals("NOT_AVAILABLE"),
          "capacity");
      need(local.send(0, "/room launch").startsWith("NOT_READY"), "premature launch");
      for (int i = 0; i < N; i++) {
        need(local.send(i, "measure").equals("MEASURED"), "transport RTT");
        need(local.send(i, "/room ready on").startsWith("READY_STATE"), "ready");
      }
      finalView = local.send(0, "/room status");
      for (int i = 1; i < N; i++) {
        need(finalView.equals(local.send(i, "/room status")), "four peer views differ");
      }
      need("LEADER_ONLY".equals(local.send(1, "/room launch")), "nonleader");
      need(
          local.send(0, "/room launch").startsWith("READY_FOR_NATIVE_ENTRY_NOT_STARTED"),
          "proposal only");
      need(local.send(0, "/room leave").equals("LEFT"), "leave");
      need(local.send(1, "/room status").contains("2:LEAD-READY"), "leader transfer");
      var expired =
          local.service.act(
              802,
              "/room status",
              ids::contains,
              System.nanoTime() + RoomInviteLobbyService.TTL + 1);
      need(expired.status().equals("NO_ROOM"), "TTL");
      evidence.put("measured_loopback_roundtrip_ms", List.copyOf(local.rtt));
    }
    evidence.put("join_command_roundtrip_ms", joins);
    evidence.put("four_ready_views_identical", true);
    evidence.put("peers", N);
    evidence.put("stage", stage);
    evidence.put("fixture_transport", "four TCP loopback sockets / one testing thread");
    evidence.put("original_client_session_or_cross_region_rtt", false);
    evidence.put("native_raid_entry_or_authentication_performed", false);
    return evidence;
  }

  public static void main(String[] args) throws Exception {
    var ids = Set.copyOf(Files.readAllLines(Path.of(args[0])));
    var facts = run(ids, args[1]);
    Files.writeString(Path.of(args[2]), AdminSupport.json(facts) + "\n");
  }
}
