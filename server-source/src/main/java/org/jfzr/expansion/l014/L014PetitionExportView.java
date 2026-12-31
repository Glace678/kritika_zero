// 【模块职责】为 L014 工单与举报分页结果生成防公式注入的 CSV 与 XSS 安全 JSON 导出视图。
// 【上游入口与下游输出】由 L014GmPetitionService 调用；依赖 L014InputSanitizer 输出规范化的导出字符串。
// 【线程模型与不变量】无状态纯函数工具类，线程安全；所有单元格经 escapeCsvCell 或 AdminSupport.json 转义。
// 【修改后的验证入口】运行 org.jfzr.expansion.L014GmPetitionWorkbenchTest 验证 CSV/JSON 导出转义。

package org.jfzr.expansion.l014;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.jfzr.expansion.l014.L014GmPetitionService.PetitionDto;
import org.jfzr.expansion.l014.L014GmPetitionService.ReportDto;

/** CSV and JSON export view formatters for L014 GM petition/report listings. */
final class L014PetitionExportView {
  private L014PetitionExportView() {}

  static String petitionsCsv(List<PetitionDto> items) {
    StringBuilder sb =
        new StringBuilder(
            "ticket_id,owner_character_id,account_id,owner_name,created_at,title,content,category,status,resolution,updated_at\n");
    for (PetitionDto item : items) {
      sb.append(item.ticketId()).append(',')
          .append(item.ownerCharacterId()).append(',')
          .append(item.accountId()).append(',')
          .append(L014InputSanitizer.escapeCsvCell(item.ownerName())).append(',')
          .append(item.createdAt()).append(',')
          .append(L014InputSanitizer.escapeCsvCell(item.title())).append(',')
          .append(L014InputSanitizer.escapeCsvCell(item.content())).append(',')
          .append(item.category()).append(',')
          .append(L014InputSanitizer.escapeCsvCell(item.status())).append(',')
          .append(L014InputSanitizer.escapeCsvCell(item.resolution())).append(',')
          .append(item.updatedAt()).append('\n');
    }
    return sb.toString();
  }

  static String petitionsJson(List<PetitionDto> items, int total, int limit, int offset) {
    List<Map<String, Object>> rows = new ArrayList<>(items.size());
    for (PetitionDto item : items) {
      Map<String, Object> row = new LinkedHashMap<>();
      row.put("ticketId", item.ticketId());
      row.put("ownerCharacterId", item.ownerCharacterId());
      row.put("accountId", item.accountId());
      row.put("ownerName", item.ownerName());
      row.put("createdAt", item.createdAt());
      row.put("title", item.title());
      row.put("content", item.content());
      row.put("category", item.category());
      row.put("status", item.status());
      row.put("resolution", item.resolution());
      row.put("updatedAt", item.updatedAt());
      rows.add(row);
    }
    return buildPagedJson(rows, total, limit, offset);
  }

  static String reportsCsv(List<ReportDto> items) {
    StringBuilder sb =
        new StringBuilder("report_id,reporter_id,target_name,category,reason,status,created_at\n");
    for (ReportDto item : items) {
      sb.append(item.reportId()).append(',')
          .append(item.reporterId()).append(',')
          .append(L014InputSanitizer.escapeCsvCell(item.targetName())).append(',')
          .append(item.category()).append(',')
          .append(L014InputSanitizer.escapeCsvCell(item.reason())).append(',')
          .append(L014InputSanitizer.escapeCsvCell(item.status())).append(',')
          .append(item.createdAt()).append('\n');
    }
    return sb.toString();
  }

  static String reportsJson(List<ReportDto> items, int total, int limit, int offset) {
    List<Map<String, Object>> rows = new ArrayList<>(items.size());
    for (ReportDto item : items) {
      Map<String, Object> row = new LinkedHashMap<>();
      row.put("reportId", item.reportId());
      row.put("reporterId", item.reporterId());
      row.put("targetName", item.targetName());
      row.put("category", item.category());
      row.put("reason", item.reason());
      row.put("status", item.status());
      row.put("createdAt", item.createdAt());
      rows.add(row);
    }
    return buildPagedJson(rows, total, limit, offset);
  }

  private static String buildPagedJson(
      List<Map<String, Object>> rows, int total, int limit, int offset) {
    Map<String, Object> payload = new LinkedHashMap<>();
    payload.put("totalCount", total);
    payload.put("limit", limit);
    payload.put("offset", offset);
    payload.put("items", rows);
    return L014InputSanitizer.toJson(payload);
  }
}
