# 原版运行目录清单：已核对的范围和未证实事项

## 判定

2026-12-21 在机主指定的独立明文运行资源备份 `jfzr_runtime_resource.tar.zst` 中找到了 `Resource/Common/Database/DBList.xml`。归档 SHA-256 为 `514cbc0d1e2f2347dc1dffcf790d01a58aba9f1e6673eec71faba9d8a2b0747b`；原清单 25,861 字节，SHA-256 为 `f945c5e7502c987f01f3d60ecde2911667728c14ba41bee1e7014e4b03aaeb3e`。本结果没有修改原文件，仅核对指定版本的机主备份；没有发行商签名或客户端实机验证。

服务端清单的 299 项（297 个不同的注册键值对）逐项与该备份的**标签、值和顺序**吻合，不等于两个 XML 字节一致。客户端 Turbo 覆盖清单有两个差异：从 1 起算的第 2 项和第 4 项在备份均指向 `/Database/ActionList.xml`，覆盖层分别指向 `ActionCommandList_Turbo.xml` 和 `OverrideCommandList_Turbo.xml`。这是确证的覆盖差异，尚不能断言运行时动作、判定或帧窗等价；本轮没有改动这三张表。

## 逐路径核验

299 项注册中，291 项有精确匹配，6 项仅大小写不同，2 项在这一份快照中找不到。仅大小写的项目为人数状态倍率、GM 事件、FreeType 字体纹理、染色颜色、染色调色板及覆盖装备基础属性。不因 Windows 常用大小写不敏感文件系统而把它们写作 Linux 精确匹配。找不到的两条为 `/Database/Item/EquipmentJewelSocketInfo.xml` 和 `/Database/Item/CategoryDropInfo_CN.xml`；不能推断原版客户端不包含或不使用它们。

|注册表|当前明文快照实际结果|
|---|---|
|ArmorGaugeInfo|结构可解析，4 个 item|
|ToughnessGaugeInfo|结构可解析，5 个 item|
|StageCorrectSettingInfo|结构可解析，854 个 item|
|RoleCombatInfo|结构可解析，16 个 item|
|EnhanceFailRewardInfo|结构可解析，1,741 个 item|
|InheritEnhanceInfo|结构可解析，43 个 item|
|AvatarDyePaletteInfo|路径大小写不同；对应文件可解析，31 个 item|
|PracticeStageInfo|结构可解析，312 个 item，不代表已跑过 312 个场景|
|ReturneeInfo|确实存在，28,536 字节；XML 解析器报告第 148 行错误。未丢弃原件、未默默跳过、未当作回归玩法验收通过|

## 复核方法

从项目根目录调用 `tools/p18_stock_catalog.py`，位置参数传授权的明文运行归档，以 `--expected-sha256` 指定上面的归档摘要，`--server-catalog`、`--client-catalog` 分别传两个候选清单，`--output` 传尚不存在的 JSON 路径。依赖 Python 3 与 zstandard。输出包括每个目标表的摘要和大小、八项路径例外、两份清单的逐项差异。只流式读取归档目录和指定明文表，不抽取整包、不解析受保护容器，源码仓库不收录游戏资源。

**尚未验证：**两项缺失注册的原版资源、回归活动表修复后数据等价性、任务与生活系统客户端全链路、硬件端实测。
