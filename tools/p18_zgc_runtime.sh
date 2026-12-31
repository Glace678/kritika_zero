#!/bin/sh
# 【职责】显式启动选中的普通 Java 21 主类、至多两工；不替换已有启动器/授权边界。
# 【输入输出】JDK21_HOME、P18_CLASSPATH 与调用者指定的普通主类；GC 相位仅在本地观测。
# 【不变量】不配置密码、绑定端口或启用管理写操作；最高堆固定 2 GiB。
# 【修改指南】JDK 主版本或宿主配额变化需重新测；不要把合成负载叫成百人团本。
set -eu
umask 077
: "${JDK21_HOME:?choose an installed project JDK 21}"
: "${P18_CLASSPATH:?choose authorized compiled application and libraries}"
case "$P18_CLASSPATH" in
  ''|@*|-*|:*|*:|*::*|*:@*|*:-*|*[[:cntrl:][:space:]]*)
    printf '%s\n' 'invalid P18_CLASSPATH: must be colon-separated paths without @/- prefixes, empty segments, whitespace, or control characters' >&2
    exit 2
    ;;
esac
[ -x "$JDK21_HOME/bin/java" ] || { printf '%s\n' "invalid JDK21_HOME: $JDK21_HOME/bin/java is not executable" >&2; exit 2; }
[ "$#" -ge 1 ] || { printf '%s\n' 'main class required' >&2; exit 2; }
main_class=$1
shift
case "$main_class" in
  ''|-*|*[!A-Za-z0-9_$.]*|.*|*.|*..*)
    printf '%s\n' "invalid main class: $main_class" >&2
    exit 2
    ;;
  [A-Za-z_]*)
    ;;
  *)
    printf '%s\n' "invalid main class: $main_class" >&2
    exit 2
    ;;
esac
unset _JAVA_OPTIONS JDK_JAVA_OPTIONS
JAVA_TOOL_OPTIONS=-Xmx2g
export JAVA_TOOL_OPTIONS
exec "$JDK21_HOME/bin/java" -XX:+UseZGC -XX:+ZGenerational -XX:ActiveProcessorCount=2 \
 -XX:ConcGCThreads=1 -XX:ParallelGCThreads=1 -Djdk.virtualThreadScheduler.parallelism=1 \
 -Djdk.virtualThreadScheduler.maxPoolSize=2 -Dp18.telemetry.gcPhases=true \
 -cp "$P18_CLASSPATH" "$main_class" "$@"
