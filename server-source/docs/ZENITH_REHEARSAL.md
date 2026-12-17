# 旁路工具安装和原版保护复核

## 先区分两个结论

- 客户端 `tools/zenith_install_tests/test_zenith_rehearsal.py` 演练的是自有两文件工具包。
  首次独立三轮 Linux PowerShell 7.7.1，回滚进程启动至完整复查分别为
  768,875,558 / 728,984,989 / 854,763,893 纳秒。每轮恢复 37 项，五类负对照均拒绝。
  这不是原版清单、Windows 实机结果或整包安装。
- 锁 10 不接受上述报告代替本机证据。客户端入口仅操作隔离演练目录。
  没有独立原件观测时必须继续报失败；原件缺失不得用空文件、其他版本或合成数据凑数。
  禁止向仓库提交资产、存档、用户路径、运行日志或可识别用户的清单。

## 五分钟复查步骤

1. 服务端根运行 `python3 -B tools/test_zenith_stock_rollback.py`。
   该命令只测证据约束，不会安装应用。实际总闸由 `tools/zenith_anti_shortcut_gatekeeper.py` 调用。
2. 在 `tools/zenith_stock_rollback.py` 检查 `actual_stock`：22 项 bin32 原版清单将名称、
   大小与 SHA-256 共同规范化，整体摘要固定为
   `d4c6705478e3b1f4a6aca19bec0762130c10d7aac6ceded699da9550b9b75266`。
   这只表示从所给版本清单导出基准，不表示已在真实磁盘重新读取。
3. 证据根下 `rollback/` 的 `owner-before.tsv`、`owner-after.tsv` 必须独立采集且完全相同，
   覆盖原版、资源与存档。只在隔离的离线副本演练；不要把真实存档给测试服务。
   `approved.tsv` 另列核准的自有工具，文件必须与审查过的客户端源码一致。
4. 每轮使用全新副本，编号 1、2、3。每轮都要有 `编号-before.tsv`、`编号-installed.tsv`、
   `编号-after.tsv` 和 `编号-clock.json`。TSV 每行是小写 SHA-256、十进制长度、相对路径，
   三列以制表符分隔，UTF-8、LF。大小写冲突、保留名称、路径歧义、同名文件均不接受。
   安装后只允许增加核准目录内的成员，回滚后完整恢复，任何额外成员都应失败。
5. 时钟字段是 `install_pid`、`rollback_pid`、`start_ns`、`verified_ns`。采用单调时钟，
   独立进程不得复用测量；从回滚前至完成字节复查，每轮必须严格低于一秒。
   只记移动耗时、不含校验不可作为替代。证据和三个脚本的 SHA-256 同步校验。

清单比对不能证明采集器运行来源，最终仍需审查 Windows 11、Windows PowerShell 5.1 原始执行记录和采集过程。
缺任一检查均不解锁。保留每个超时和未通过的证据。
