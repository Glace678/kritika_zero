# Linux 本地服务：启动、验证和退出

此工具是源码构建的独立回环演练入口。不是公网服务，不负责注册、导入玩家、启动 GM 或修改本机游戏。
命令不能接收额外 Java 参数；所有监听固定在 `127.0.0.1`。全新工作目录不指向游戏树或 JDK。

## 为什么不是空白数据库

真实启动先执行 GameplayMigration 再处理 `--schema-only`，其中任务分类依赖 Quest 等原始数据表。
空 SQLite 无法提供它们。服务入口只接受同版本、只读、脱机的 `static-only.db`，不允许传入存档。
它是先在新文件建立架构、再仅拷贝静态配置表的测试目录库，不含玩家记录。锁定的 SHA-256 见
`local_service.py` 的 `CATALOG_SHA256`。缺少同版目录库时拒绝启动，不能把存档简单改名；
测试数据库及商业素材不随源代码分发。每次执行在新的私有根下独立写入、比对目录库副本并应用迁移。

## 操作

需要 Linux、Python 3.11+、OpenJDK 21、已核对的发行依赖和最小资源，以及本次源码构建的 JAR。
最小资源仅用于发行包一致性校验；缺少 ChaosTowerStageInfo 等真实表时，空角色库迁移仍会失败。
另需同版、独立的只读 Resource 目录（1,371 份 XML、19 份 Lua、2 份文本），按路径和 SHA-256 联合校验。
用独立验收清单提供 JAR 的 SHA-256，禁止使用历史 app/server.jar。所有路径为不含空格或链接的绝对路径。
工作根必须尚不存在，直属父目录归当前用户且权限为 0700。至少保留一份目录库副本和 512 MiB 周转空间。

```sh
sh cross_platform_runtimes/linux/kritika-server-linux.sh check \
  --bundle "$BUNDLE" --java-home "$JAVA_HOME" --work-root "$NEW_RUN" \
  --jar "$BUILD/server.jar" --jar-sha256 "$SOURCE_BUILD_SHA256" --seed "$STATIC_CATALOG" \
  --resources "$READ_ONLY_RESOURCE" \
  --worldstatus-port 42138 --gateway-port 42136 --game-port 42135
```

- `check` 不建目录、不启 JVM；`schema` 运行迁移后退出；`serve` 才前台启动。
  每次执行使用不同的新根；`SIGTERM` 触发原 Java 关闭路径。端口占用由原 Bootstrap 拒绝。
- `unit` 仅打印可供审核的 systemd 用户服务配置。无安装段、不自动重启，不会写单元或调用 systemctl。
- `python3 -B -m unittest discover -s cross_platform_runtimes/linux -v` 运行配置与拒绝路径测试。
- `system_smoke.py` 使用相同的包、JDK、JAR、摘要、静态种子和资源参数，另给两个空白路径
  `--schema-root "$SCHEMA" --serve-root "$SERVE" --ports 42138 42136 42135`。
  它仅观察自己启动的 Java 进程，不连接端口；验证监听、退出钩子、数据库完整性及玩家表为空。
  需额外空间容纳第二份副本。该测试不证明系统托管、跨端登录或实际游戏性能。
