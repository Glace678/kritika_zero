#!/bin/sh
# 【职责】显式启动选中的普通 Java 21 主类、至多两工；不替换已有启动器/授权边界。
# 【输入输出】JDK21_HOME、P18_CLASSPATH 与调用者指定的普通主类；GC 相位仅在本地观测。
# 【不变量】不配置密码、绑定端口或启用管理写操作；最高堆固定 2 GiB。
# 【修改指南】JDK 主版本或宿主配额变化需重新测；不要把合成负载叫成百人团本。
set -eu
: "${JDK21_HOME:?choose an installed project JDK 21}"
: "${P18_CLASSPATH:?choose authorized compiled application and libraries}"
[ "$#" -ge 1 ] || { printf '%s\n' 'main class required' >&2; exit 2; }
JAVA_TOOL_OPTIONS=-Xmx2g
export JAVA_TOOL_OPTIONS
exec "$JDK21_HOME/bin/java" -XX:+UseZGC -XX:+ZGenerational -XX:ActiveProcessorCount=2 \
 -XX:ConcGCThreads=1 -XX:ParallelGCThreads=1 -Djdk.virtualThreadScheduler.parallelism=1 \
 -Djdk.virtualThreadScheduler.maxPoolSize=2 -Dp18.telemetry.gcPhases=true \
 -cp "$P18_CLASSPATH" "$@"
