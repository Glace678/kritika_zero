# Phase 14 II: server-side scoped navigation admission

This is a default-off review and read-only routing surface, not a live movement change.
The client compiler and the Java server consume the same ASCII/LF layout and pinned
digest; the independently pinned authored-source digest is not a retail map seal.
Only bidirectional, same-floor, orthogonal edges actually present in the shared file
can be used. An omitted reverse edge is invalid. A deliberately disconnected component
remains disconnected instead of being repaired across a protected gate.

Startup runs the review in the ordinary stage preload before accepting player sockets
only if `jfzr.p14.exploration.layout` is set. Required keys under that prefix are
`layoutSha256`, `sourceSha256` (compiler input), `map` (exact XML and SQL map path),
`stageSha256` (original server Stage XML) and `millimetresPerUnit` (explicit reviewed
alignment; never infer from map size). SQL supplies the unique authored starting
sector and point, and exact floor equality is required. A boss, scripted barrier
or unknown native gate footprint prevents review. The whole named profile is refused
if any accepted cell intersects the native portal radius plus 2.5 m and a 0.45 m
capsule reserve. The gate path remains `GameHandler.onChangeSector` →
`StageWaveRuntime.mayTransfer` → `StageInfoDao.destination`; the navigation proof cannot
create a portal, clear a wave, give an item, bypass a quest or move an avatar.

Run `ExplorationSharedLayoutSmoke` with the author's reviewed `author.tsv`,
`base.tsv`, and an unused fixture root containing the output-side
`Common/Database/Stage` directory. The test creates only its own authored XML and an
in-memory SQL stage catalogue, uses real DAO preloading, and confirms both directions
of the newly walkable route, an unchanged protected split, wrong-sector rejection,
and native-gate overlap refusal. That Java check is not a native game, physics,
TCP, original terrain/coordinate, hidden reward, or GV-07–12 result. No original
assets are needed or included. Live enablement still requires authorized supported
terrain geometry and coordinate registration plus a shared reviewed game consumer.

## 独立的首方地图网格预览

客户端工坊可选择已有 SHA 绑定的首方地图并读取 CHD 静态网格。不依赖服务器路由放行，
也不使用预览摆件设定碰撞、出生点、传送门、掉落权限或原版地图资源。
它不是这个服务端的地图资源认证。预览机制和复跑范围见客户端 `tools/P14_PRACTICE_SEASON.md`。

## 第一方地面布局的交互步行

客户端的 `explore-layout walk` 可直接消费同一份固定摘要的 ASCII TSV。
每行输入 N/E/S/W（Q 结束），输出获准相邻格的两端格心及公共边中点，坐标为毫米；
只有双向同层邻接才允许移动。含作者内部开口的布局须再显式指定
`--enable-author-exploration`。一份作者图的实际运行里，默认 80→81 关闭，
显式授权后可往返；86→87 的守门仍关闭，89 向外的尝试不改位置。
这是本地栅格消费者，不是原版运动、服务器授权、地形拓扑全验收或改变在线门。
