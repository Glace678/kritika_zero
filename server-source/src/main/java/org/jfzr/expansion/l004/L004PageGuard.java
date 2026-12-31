// 【模块职责】提供 L004 榜单防 DoS 统一分页请求解析与不可变边界钳制窗口。
// 【上游入口与下游输出】接收客户端分页体或显式页码/页大小，输出经 long 运算防溢出的 PageWindow 供 5 榜 SQL 下推使用。
// 【线程模型与不变量】纯无状态工具类与不可变记录，线程安全；保证 1<=pageSize<=50、1<=pageIndex<=min(totalPages,200)、rankStart 永不溢出。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改边界常量后运行 L004PaginationAndIsolationTest 核验全量溢出与极端值用例。
package org.jfzr.expansion.l004;

public final class L004PageGuard {
  public static final int DEFAULT_PAGE_SIZE = 10;
  public static final int MAX_PAGE_SIZE = 50;
  public static final int MAX_ALLOWED_PAGE = 200;

  private L004PageGuard() {}

  public record L004PageRequest(int requestedPageIndex, int requestedPageSize) {
    public static L004PageRequest of(int requestedPageIndex, int requestedPageSize) {
      return new L004PageRequest(requestedPageIndex, requestedPageSize);
    }

    public static L004PageRequest fromPacketBody(byte[] body) {
      return fromPacketBody(body, 0, 4);
    }

    public static L004PageRequest fromPacketBody(byte[] body, int pageOffset, int sizeOffset) {
      int page = readOptionalInt(body, pageOffset, 1);
      int size = readOptionalInt(body, sizeOffset, DEFAULT_PAGE_SIZE);
      return new L004PageRequest(page, size);
    }
  }

  public record PageWindow(int pageIndex, int pageSize, long offset, int rankStart) {
    public PageWindow {
      if (pageSize < 1 || pageSize > MAX_PAGE_SIZE) {
        throw new IllegalArgumentException("pageSize out of bounds: " + pageSize);
      }
      if (pageIndex < 1 || pageIndex > MAX_ALLOWED_PAGE) {
        throw new IllegalArgumentException("pageIndex out of bounds: " + pageIndex);
      }
      long expectedOffset = (long) (pageIndex - 1) * (long) pageSize;
      if (offset != expectedOffset) {
        throw new IllegalArgumentException("offset mismatch: " + offset);
      }
      int expectedRankStart = Math.toIntExact(expectedOffset + 1L);
      if (rankStart != expectedRankStart) {
        throw new IllegalArgumentException("rankStart mismatch: " + rankStart);
      }
    }
  }

  public static int clampPageSize(int requestedPageSize) {
    if (requestedPageSize <= 0) {
      return DEFAULT_PAGE_SIZE;
    }
    return Math.min(requestedPageSize, MAX_PAGE_SIZE);
  }

  public static long computeTotalPages(long totalCount, int pageSize) {
    if (totalCount <= 0L) {
      return 0L;
    }
    int safeSize = clampPageSize(pageSize);
    return ((totalCount - 1L) / safeSize) + 1L;
  }

  public static PageWindow clampWindow(
      int requestedPageIndex, int requestedPageSize, long totalCount) {
    int pageSize = clampPageSize(requestedPageSize);
    long totalPages = computeTotalPages(totalCount, pageSize);
    long maxPage = totalPages <= 0L ? 1L : Math.min(totalPages, MAX_ALLOWED_PAGE);
    long clampedPage = Math.clamp((long) requestedPageIndex, 1L, maxPage);
    long offset = (clampedPage - 1L) * (long) pageSize;
    int rankStart = Math.toIntExact(offset + 1L);
    return new PageWindow((int) clampedPage, pageSize, offset, rankStart);
  }

  public static PageWindow resolve(L004PageRequest request, long totalCount) {
    if (request == null) {
      return clampWindow(1, DEFAULT_PAGE_SIZE, totalCount);
    }
    return clampWindow(request.requestedPageIndex(), request.requestedPageSize(), totalCount);
  }

  public static int readOptionalInt(byte[] body, int offset, int fallback) {
    if (body == null || offset < 0 || body.length < offset + 4) {
      return fallback;
    }
    return (body[offset] & 0xFF)
        | ((body[offset + 1] & 0xFF) << 8)
        | ((body[offset + 2] & 0xFF) << 16)
        | ((body[offset + 3] & 0xFF) << 24);
  }
}
