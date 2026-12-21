// 【职责】仅为端到端浏览器回归创建隔离、只读的操作员实例；使用正常表单/浏览器 Cookie。
// 【输入输出】从本测试父进程 stdin 取一次性随机口令、stdout 只报自有监听端口。
// 【不变量】不打日志或输出凭据；新建临时数据库，不触及真实账户/角色，不改变认证。
// 【修改指南】本类只在 test 源集。没有从浏览器拿到正常权限就报告未通过。
package org.jfzr.runtime.p18;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.Map;
import org.jfzr.admin.AdminControlPlane;
import org.jfzr.data.Database;
import org.jfzr.session.SessionManager;

public final class SelfPerfHttpWitness {
  public static void main(String[] args) throws Exception {
    var fresh = Path.of(args[0]);
    if (Files.exists(fresh)) {
      throw new IllegalArgumentException("isolated new fixture only");
    }
    try (var in = new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8))) {
      String once = in.readLine();
      if (once == null || once.length() < 32 || once.length() > 64) {
        throw new IllegalArgumentException("isolated ephemeral test login required");
      }
      try (var db = new Database(fresh.toString());
          var api =
              new AdminControlPlane(
                  db, new SessionManager(), 0, Map.of("operator", once.toCharArray()))) {
        System.out.println("P26_LOCAL_BROWSER " + api.port());
        System.out.flush();
        in.readLine();
      }
    }
  }
}
