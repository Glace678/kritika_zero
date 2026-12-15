# 服务端字节码可达性诊断

这是开发/门禁诊断 CLI，不是服务端主循环入口。它读取自己的正式构建产物，检查实际挂接是否存在；不启动服务、不打开数据库、不联网。固定 JDK 21，javap 按 64 类串行流式消费，单 JVM 128–512 MiB。只输出结构化边、回溯链和计数，不保存 javap 原文。单份图 JSON 限 100 MiB。gate14 试验约 19 MiB。要求 Python 3.11+。

```sh
python3 -B zenith_server_reachability.py --jar path/to/server.jar --javap "$(command -v javap)" --output graph.json
# 返回 1 是预期的：审计证据生成成功，但铁锁04未通过。返回 2 表示输入或分析失败。
python3 -B zenith_server_reachability_verify.py --jar path/to/server.jar --graph graph.json --output review.json
```

输出路径必须是新的。唯一真根为服务端 JAR manifest 的 ServerEntry.main。全 JAR 计数包含部署产物里的离线工具、结构体和协议相关类，只作辅助诊断，不能作为 23 柱生产核心分母。符号调用、动态句柄、CHA 和经应用字节码证实的 Netty 注册分别保留；分支条件和外部框架实际消费的目标未由静态路径证明。读到常量池、类型签名、初始化方法或 CLI main 不能替代业务方法到达。

若用于正式门禁还须另有经审查的 23 柱能力到核心方法的生产映射、配置/外部回调/反射的实证、客户端扩展导出审查及真实 CLI 命令树。候选不会把这些空缺改成通过。不维护允许跳过或强算可达的类名列表；验收摘要中的方法名只用来优先展示回溯，不改变图或分母。
