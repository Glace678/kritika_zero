// 【职责】实测三个合法监听所有权组合，不需要账号、原版客户端或任何业务数据。
// 【上下游】对本机临时端口使用正式 TcpService，再验证外部提供的事件线程仍能接收任务。
// 【不变量】关闭单个监听只能释放自己创建的资源；零端口必须报告实际获分配的值。
// 【修改指南】配合正常 start-server.cmd 三监听验收，组件测试不替代业务联调。
package org.jfzr.net;

import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.util.concurrent.TimeUnit;
import org.jfzr.session.Stage;

public final class TcpEventLoopOwnershipRegression {
  private TcpEventLoopOwnershipRegression() {}

  public static void main(String[] args) throws Exception {
    if (args.length != 1) {
      throw new IllegalArgumentException("Use boss, worker or bound-port");
    }
    if (args[0].equals("bound-port")) {
      checkEphemeralPort();
      return;
    }
    boolean boss = args[0].equals("boss");
    if (!boss && !args[0].equals("worker")) {
      throw new IllegalArgumentException("Unknown ownership case");
    }
    io.netty.channel.EventLoopGroup bossGroup = null;
    io.netty.channel.EventLoopGroup workerGroup = null;
    if (boss) {
      bossGroup = TcpService.createSharedBoss();
    } else {
      workerGroup = TcpService.createSharedWorker();
    }
    var supplied = boss ? bossGroup : workerGroup;
    try {
      try (var subject = new TcpService("127.0.0.1", 0, Stage.WORLD_STATUS, null, null, bossGroup, workerGroup)) {
        subject.start();
      }
      if (supplied.isShuttingDown()) {
        throw new AssertionError("listener stopped borrowed " + args[0]);
      }
      int result = supplied.next().submit(() -> 41 + 1).get(3, TimeUnit.SECONDS);
      if (result != 42) {
        throw new AssertionError("existing event loop stopped executing ordinary work");
      }
    } finally {
      TcpService.shutdownGroup(supplied);
    }
    System.out.println("BORROWED " + args[0] + " retained and released by its owner");
  }

  private static void checkEphemeralPort() throws Exception {
    int assigned;
    try (var subject = new TcpService("127.0.0.1", 0, Stage.WORLD_STATUS, null, null)) {
      subject.start();
      assigned = subject.port();
      if (assigned <= 0) {
        throw new AssertionError("listener did not publish the kernel-assigned port");
      }
    }
    try (var next = new ServerSocket()) {
      next.bind(new InetSocketAddress("127.0.0.1", assigned));
      if (next.getLocalPort() != assigned) {
        throw new AssertionError("released port did not belong to the listener");
      }
    }
    System.out.println("EPHEMERAL actual port released=" + assigned);
  }
}
