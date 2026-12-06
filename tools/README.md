# 本地分析工具（可独立构建，无第三方依赖）

JDK 21+ 单文件运行，不需要编译产物。

## TraceAnalyzer —— 服务端日志 / 上行样本分析

    cd E:\疾风之刃\kritika_test\ser
    java tools\TraceAnalyzer.java logs\server.log docs\uplink_dump\uplink.jsonl

做的事：
- 按连接 ID 聚合收/发帧，输出时间范围、字节数、opcode 数；
- 校验 6 字节帧头契约（2B 总长 LE + 2B 流哈希 LE + 2B opcode LE）；
- 统计日志截断（body 只打印前 N 字节）；
- 校验 uplink.jsonl 的 len 与 hex 长度一致。

注意：日志里 `发帧 len` 是整帧长度，`收帧 len` 是包体长度（实现不一致，分析时必须区分）。

## DbInspect —— SQLite 结构与账号/角色抽查

    cd E:\疾风之刃\kritika_test\ser\data
    java -cp "..\app\lib\sqlite-jdbc-3.46.0.0.jar;..\app\lib\slf4j-api-2.0.13.jar" ..\tools\DbInspect.java jfzr.db

只读，不写库。