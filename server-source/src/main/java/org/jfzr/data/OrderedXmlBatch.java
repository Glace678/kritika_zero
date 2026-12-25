// 【模块职责】有界并行读取独立静态文档，按原文件顺序返回结果，不允许后完成者覆盖先登记者。
// 【上游入口与下游输出】关卡和 NPC 目录给出排序后的文件；每个工作线程独占解析器，调用方顺序合并。
// 【线程模型与不变量】低核串行，批次关闭线程池；任一文件失败则不发布半成品。
// 【安全修改指南（供人类与轻量 AI 阅读）】改变并行度前比对全部条目、重复 ID 顺序、真实启动时间与内存。
package org.jfzr.data;

import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.Executors;
import java.util.function.Function;
import java.util.function.Supplier;

public final class OrderedXmlBatch {
  private OrderedXmlBatch() {}

  public static <T> List<T> read(List<Path> sorted, Supplier<Function<Path, T>> newReader) {
    int cpus = Runtime.getRuntime().availableProcessors();
    int workers = Math.min(3, Math.max(1, (cpus - 2) / 2));
    if (workers == 1 || sorted.size() < 4) {
      return sorted.stream().map(newReader.get()).toList();
    }
    var readers = ThreadLocal.withInitial(newReader);
    var names = Thread.ofPlatform().daemon().name("catalog-xml-", 0).factory();
    try (var pool = Executors.newFixedThreadPool(workers, names)) {
      // Bound queued futures while keeping arbitrary-sized files available to all workers.
      int size = sorted.size();
      int batch = Math.max(1, Math.min(8, (size + workers * 8 - 1) / (workers * 8)));
      var tasks = new java.util.ArrayList<CompletableFuture<List<T>>>();
      for (int first = 0; first < size; first += batch) {
        var group = sorted.subList(first, Math.min(size, first + batch));
        tasks.add(CompletableFuture.supplyAsync(() -> {
          var parser = readers.get();
          var values = new java.util.ArrayList<T>(group.size());
          for (Path path : group) {
            values.add(parser.apply(path));
          }
          return values;
        }, pool));
      }
      var ordered = new java.util.ArrayList<T>(size);
      for (var task : tasks) {
        ordered.addAll(task.join());
      }
      return java.util.Collections.unmodifiableList(ordered);
    } catch (CompletionException failure) {
      if (failure.getCause() instanceof RuntimeException original) {
        throw original;
      }
      throw failure;
    }
  }
}
