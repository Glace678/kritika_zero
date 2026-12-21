"""【模块职责】生成从源码冷编的有向步骤；由执行器与独立验收器共同展开，不能从证据读取命令。
【上游入口与下游输出】纯函数，输出工具名、确定的相对参数及本步骤唯一新产物。无外网依赖。
【线程模型与不变量】同一工作目录顺序执行。区分生成 MSL 源码与真实平台编译，不能互相冒充。
【安全修改指南（供人类与轻量 AI 阅读）】新入口要同步投影清单、离线工具需求及缺失产物负对照。
"""
from typing import NamedTuple


class Step(NamedTuple):
    label: str
    command: tuple
    output: str = ""
    requires: tuple = ()


SHADERS = {
    "zenith/optics/rig_pixels": ("OpticsMain",),
    "zenith/optics/cel_pixels": ("CelMain", "FilmMain"),
    "zenith/optics/temporal_pixels": ("TemporalMain",),
    "zenith/optics/spatial_pixels": ("TensorMain", "SpatialMain"),
    "zenith/optics/shadow_pixels": ("ShadowMain",),
    "native_runtime_bridge/camera_director/self_fade": ("SelfFade", "SelfFadeMask"),
    "native_runtime_bridge/camera_director/caption_msdf": ("Caption",),
}
ENGINE = "../input/client/engine_physics_next/"
CLIENT = "../input/client/"
COMPONENTS = ("bridge", "arena", "slice", "motion", "sweep", "camera", "fabric", "pose")
MANAGED = {
    "launcher": ("kritika_test/tools/KritikaLauncher", ("Management", "Xml")),
    "gm": ("gm_app/KritikaGM", ("Web.Extensions",)),
}


def cpu():
    flags = ("-std=c++20", "-O3", "-Wall", "-Wextra", "-Werror", "-ffp-contract=off")
    strict = ("-fno-fast-math", "-fno-associative-math")
    units = [ENGINE + "zenith_" + name + ".cpp" for name in COMPONENTS]
    linux = ("g++", *flags, "-fPIC", *strict, "-shared", ENGINE + "ultra.cpp", ENGINE + "convex.cpp")
    library = "libkritika_physics_next.so"
    yield Step("native", (*linux, *units, "-o", library), library)
    yield Step("native.exports", ("nm", "-D", "--defined-only", library), "", ("native",))
    x86 = ("i686-w64-mingw32-g++", *flags, *strict, "-mno-rtd", "-msse2", "-mfpmath=sse", "-static")
    abi = (
        "-shared", "-Wl,--major-os-version,5,--minor-os-version,1,--no-insert-timestamp",
        "-Wl,--major-subsystem-version,5,--minor-subsystem-version,1,--dynamicbase,--nxcompat",
    )
    dll = "zenith_physics.dll"
    yield Step("bridge", (*x86, *abi, *units, ENGINE + "zenith_bridge.def", "-o", dll), dll)


def managed():
    for name, (source, other) in MANAGED.items():
        output = source.rsplit("/", 1)[1] + ".exe"
        flags = ("mcs40-x86", "-target:winexe", "-optimize+", "-warnaserror", "-r:System.dll")
        extra = ("Windows.Forms", "Drawing", *other)
        libraries = ["-r:System." + item + ".dll" for item in extra]
        yield Step(name, (*flags, *libraries, "-out:" + output, CLIENT + source + ".sources"), output)
    checks = (
        "python", "-B", "@pe-review", "--launcher", "KritikaLauncher.exe",
        "--gm", "KritikaGM.exe", "--bridge", "zenith_physics.dll",
    )
    yield Step("pe.review", checks, "", ("launcher", "gm", "bridge"))


def shader_steps(base, entry):
    target = "ps_6_0"
    stage = "frag"
    level = "300"
    if entry == "OpticsMain":
        target = "cs_6_0"
        stage = "comp"
        level = "310"
    src = CLIENT + base + ".hlsl"
    dxil = entry + ".dxil"
    spv = entry + ".spv"
    metal = entry + ".metal"
    es = entry + "." + stage
    dxc = ("dxc", "-T", target, "-E", entry, "-Ges", "-Gis")
    yield Step("dxil." + entry, (*dxc, src, "-Fo", dxil), dxil)
    yield Step("dxv." + entry, ("dxv", dxil), "", ("dxil." + entry,))
    vk = (*dxc, "-spirv", "-fspv-target-env=vulkan1.0", src, "-Fo", spv)
    yield Step("spirv." + entry, vk, spv)
    validation = ("spirv-val", "--target-env", "vulkan1.0", spv)
    yield Step("validate." + entry, validation, "", ("spirv." + entry,))
    cross = ("spirv-cross", spv)
    source = (*cross, "--msl", "--msl-version", "20000", "--output", metal)
    yield Step("msl." + entry, source, metal, ("validate." + entry,))
    code = (*cross, "--es", "--version", level, "--output", es)
    yield Step("essl." + entry, code, es, ("validate." + entry,))
    yield Step("glslang." + entry, ("glslangValidator", "-S", stage, es), "", ("essl." + entry,))


def es_pair():
    generator = CLIENT + "zenith/optics/gles_pixels.py"
    for stage in ("vert", "frag"):
        name = "OpticsMobile." + stage
        command = ("python", "-IB", generator, stage, name)
        yield Step("mobile." + stage, command, name)
    flags = ("glslangValidator", "-l", "OpticsMobile.vert", "OpticsMobile.frag")
    yield Step("mobile.link", flags, "", ("mobile.vert", "mobile.frag"))


def plan():
    java = ("python", "-B", "../input/server/server-source/build.py", "--build-dir", "classes")
    yield Step("server", java, "classes/server.jar")
    yield from cpu()
    yield from managed()
    yield from es_pair()
    for base, entries in SHADERS.items():
        for entry in entries:
            yield from shader_steps(base, entry)
