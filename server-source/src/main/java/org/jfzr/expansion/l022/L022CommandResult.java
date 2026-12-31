// 【模块职责】封装 GM 天气预览控制器的结构化命令响应，统一承载放行、403 拒绝与参数校验结果。
// 【上游入口与下游输出】由 L022GmWeatherPreviewController 返回，供控制面适配器与测试断言消费。
// 【线程模型与不变量】不可变 record，天然线程安全；拒绝结果保证 allowed=false 且携带明确 HTTP 语义状态码。
// 【安全修改指南】不得吞掉 statusCode 或将拒绝结果伪装为 200 OK；修改后需运行 L022GmPreviewRbacTest。
package org.jfzr.expansion.l022;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

public record L022CommandResult(
    boolean allowed,
    int statusCode,
    String statusText,
    String message,
    L022GmWeatherPreviewController.ActivePreview activePreview,
    long auditSequence) {

  public static L022CommandResult ok(
      String message,
      L022GmWeatherPreviewController.ActivePreview activePreview,
      long auditSequence) {
    return new L022CommandResult(true, 200, "OK", message, activePreview, auditSequence);
  }

  public static L022CommandResult forbidden(String message, long auditSequence) {
    return new L022CommandResult(false, 403, "FORBIDDEN", message, null, auditSequence);
  }

  public static L022CommandResult badRequest(String message, long auditSequence) {
    return new L022CommandResult(false, 400, "BAD_REQUEST", message, null, auditSequence);
  }

  public static L022CommandResult tooManyRequests(String message, long auditSequence) {
    return new L022CommandResult(false, 429, "TOO_MANY_REQUESTS", message, null, auditSequence);
  }

  public Map<String, Object> toResponseMap() {
    Map<String, Object> map = new LinkedHashMap<>();
    map.put("ok", allowed);
    map.put("statusCode", statusCode);
    map.put("statusText", statusText);
    map.put("message", message);
    map.put("auditSequence", auditSequence);
    if (activePreview != null) {
      map.put("weather", activePreview.weather().name());
      map.put("celestialEvent", activePreview.celestialEvent().name());
      map.put("expiresAtEpochMs", activePreview.expiresAtEpochMs());
      map.put("actorId", activePreview.actorId());
      map.put("version", activePreview.version());
    }
    return Collections.unmodifiableMap(map);
  }
}
