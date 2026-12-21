"""【模块职责】登记旧版 10:19 检查点的基线工程文件和独立复核过的两棵特性树。
【上游下游】新格式由备份时按 Git 元数据记录路径，旧格式使用这些已审工程文件恢复。
【不变量】只读取基线普通源码或清单，不解包游戏资产，不依赖还未恢复的特性头。
【修改指南】不能将未经核对的资源类型扩展进此表；缺少合法基线必须报错。
"""

TYPES = {".java", ".cs", ".js", ".py", ".ps1", ".cmd", ".sh", ".md", ".html", ".cpp", ".sha256"}
BASELINE_28 = {
    "client": [
        "gm_app/KritikaGM.cs",
        "gm_app/build-gm-app.ps1",
        "kritika_test/tools/KritikaLauncher.cs",
        "kritika_test/tools/build-native-launcher.ps1",
        "model_viewer_upgrade/p9.html",
        "model_viewer_upgrade/p9_workshop.py",
        "model_viewer_upgrade/zenith.html",
        "model_viewer_upgrade/zenith_dojo.html",
        "model_viewer_upgrade/zenith_geometry.py",
        "model_viewer_upgrade/zenith_stream_map.js",
        "model_viewer_upgrade/zenith_stream_map.py",
        "model_viewer_upgrade/zenith_view.js",
        "overlay.sha256",
        "tools/p6_master_verify.ps1",
        "tools/readability_lint.py",
        "tools/test_readability_lint.py",
        "tools/zenith_mpc_hardware_tuner.py",
        "tools/zenith_vulkan_temporal/draw.cpp",
    ],
    "server": [
        "server-source/src/main/java/org/jfzr/data/dao/EquipmentDao.java",
        "server-source/src/main/java/org/jfzr/data/dao/GuildDao.java",
        "server-source/src/main/java/org/jfzr/data/dao/MonsterLootDao.java",
        "server-source/src/main/java/org/jfzr/data/dao/QuestDao.java",
        "server-source/src/main/java/org/jfzr/data/dao/QuestRuntimeDao.java",
        "server-source/src/main/java/org/jfzr/data/dao/StageSettlementDao.java",
        "server-source/src/main/java/org/jfzr/feature/FeatureDb.java",
        "server-source/src/main/java/org/jfzr/feature/zenith/DojoAndQolService.java",
        "server-source/src/main/java/org/jfzr/feature/zenith/ReturneeWishlistService.java",
        "server-source/src/main/java/org/jfzr/handler/GameHandler.java",
        "server-source/src/main/java/org/jfzr/protocol/StageCombatState.java",
        "server-source/src/main/java/org/jfzr/world/quest/QuestCatalogInspector.java",
        "server-source/tools/frame_inventory.py",
        "tools/p10_fluid_plots.py",
        "tools/p10_geometry_bench_report.py",
        "tools/readability_lint.py",
        "tools/test_readability_lint.py",
        "tools/zenith_cold_inputs.py",
        "tools/zenith_cold_plan.py",
        "tools/zenith_cold_run.py",
    ],
}
TREES_28 = {
    "2de3638f7dec3bcc08a6fc7d16df8eb6129ed714": "1bb1b532737c5f163e302612a19be614c0bb7759",
    "2de623bf68f75524381482bde73ee77b313eea59": "dd3c6839296f0caf32b3df7703c121240707f54b",
}
