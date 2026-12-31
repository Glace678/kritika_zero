// 【模块职责】定义 GM 天气预览控制器的零信任调用者身份上下文与角色白名单判定。
// 【上游入口与下游输出】由控制面或接线层构造并传入 L022GmWeatherPreviewController；输出规范化身份与放行判定。
// 【线程模型与不变量】不可变 record，天然线程安全；来自玩家通道（fromPlayerChannel=true）的调用一律拒绝。
// 【安全修改指南】严禁放宽角色白名单或忽略 fromPlayerChannel；修改后需运行 L022GmPreviewRbacTest。
package org.jfzr.expansion.l022;

public record L022CallerPrincipal(String actorId, String roleName, boolean fromPlayerChannel) {
  public static final String ROLE_SUPER_ADMIN = "SUPER_ADMIN";
  public static final String ROLE_GM_OPERATOR = "GM_OPERATOR";
  public static final String ROLE_VIEWER = "VIEWER";

  public boolean isPrivilegedControlPlaneCaller() {
    if (fromPlayerChannel) {
      return false;
    }
    return ROLE_SUPER_ADMIN.equals(roleName) || ROLE_GM_OPERATOR.equals(roleName);
  }

  public String normalizedActorId() {
    if (actorId == null || actorId.isBlank()) {
      return "anonymous";
    }
    String trimmed = actorId.strip();
    if (trimmed.length() > 64) {
      return trimmed.substring(0, 64);
    }
    return trimmed;
  }

  public String normalizedRoleName() {
    if (roleName == null || roleName.isBlank()) {
      return "NONE";
    }
    String trimmed = roleName.strip();
    if (trimmed.length() > 32) {
      return trimmed.substring(0, 32);
    }
    return trimmed;
  }
}
