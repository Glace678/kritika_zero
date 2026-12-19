"""【模块职责】复查真实工坊夜景的 HDR 发光源、f/1.4 圆形散景和形状负对照。
【上游入口与下游输出】从冻结源码和三个进程的屏幕读回重算 GV-136。
【线程模型与不变量】只读固定证物；不运行附件代码，不认可截图或自报通过。
【安全修改指南】不得替换为正方形滤核或更小光圈。结果仅覆盖 Linux 工坊 WebGL2。
"""
from hashlib import sha256
from math import sqrt

from zenith_cold_audit import claim
from zenith_cold_inputs import digest, require

CODE = "GV-136"
ROOT = "optics/hdr-bokeh/"
RAW = ("1.json", "2.json", "3.json")
EVIDENCE = tuple(ROOT + name for name in RAW)
BROWSER = "0439941c32889526ea77360a5c9bce63ab008bf13244aed5fb0c775d373b7ef4"
VERSION = "156.0.8078.149"
SIDE = 29
RADIUS = SIDE // 2
SOURCE_PATHS = {
    "zenith_optics.js": "model_viewer_upgrade/zenith_optics.js",
    "zenith_night.js": "model_viewer_upgrade/zenith_night.js",
    "zenith_night.html": "model_viewer_upgrade/zenith_night.html",
    "zenith_geometry.py": "model_viewer_upgrade/zenith_geometry.py",
    "p9_workshop.py": "model_viewer_upgrade/p9_workshop.py",
    "capture": "tools/zenith_night_bokeh_capture.py",
}
PINNED_SHA = {
    "capture": "fa9051b763bfe82ce880479a6fdc3ec67f11b3785722a21bf404cd72b645ba42",
    "p9_workshop.py": "c0180e1f2feddb958e4aa0335a22be58e47a017a68c072dff3aa221fad315433",
    "zenith_geometry.py": "b2cd705c348e62dba9fdf2d6ad530b017d8a88ddb2cb363f8596728362b1e39d",
    "zenith_night.html": "a1919b685bdf34ae5ff1810273584eac41090ffd350be5a9ced226fe23608f82",
    "zenith_night.js": "176cc0a4de631f9c63d36820ef85935ffd50266c1171cf25f4ce6358b7ec026c",
    "zenith_optics.js": "91f791e6a2b724b8d39d5093f56cd351ae31484c2db71e96e44de4429b9decc5"
}


MODEL_PATHS = {
    "zenith_daylight.js": "model_viewer_upgrade/zenith_daylight.js",
    "zenith_planck.js": "model_viewer_upgrade/zenith_planck.js",
    "zenith_planck_curve.js": "model_viewer_upgrade/zenith_planck_curve.js",
}
MODEL_PINS = {
    **PINNED_SHA,
    "zenith_night.js": "eb7da4c8d3f341dd3f585713443d5a30ba51812578fb1e81c90b6a171f88d801",
    "zenith_night.html": "115702d655655777c749ec2f93f251ed7647bf78531252ff60ec9382e8678a15",
    "zenith_geometry.py": "1cafca48a95e49518942fa6a2bb81afc8a373e5b21dbefadc03b73dcfdc85999",
    "zenith_daylight.js": "f4102a6f52263a0560142e908c3af0134eaa34d74904de2ed6a8a9b928566200",
    "zenith_planck.js": "89e966905c2eb7b753fd160d6f4179b2f2ba99fb394297056e85965d9c485752",
    "zenith_planck_curve.js": "143473d71fc86cee158a4b7a745df465cf0c760d8ac29947043e19d7ba1f06c6",
    "capture": "e35abe35abe9f2b31b22cde44ab75b83de39bd486af7f7aae1caa87f49aee86b",
}


def digest_sources(client):
    actual = {}
    extras = sum((client / MODEL_PATHS[key]).is_file() for key in ("zenith_planck.js", "zenith_planck_curve.js"))
    require(extras in (0, 2), "incomplete Planckian night-scene deployment")
    expected = PINNED_SHA
    paths = SOURCE_PATHS
    if extras:
        expected = MODEL_PINS
        paths = {**paths, **MODEL_PATHS}
    for key, name in paths.items():
        path = client / name
        require(path.resolve(strict=True) == path and path.is_file(), "indirect night scene source")
        actual[key] = digest(path)
    require(actual == expected, "night-scene sources require independent recertification")
    return actual


def validated_pixels(item, stop, lamp):
    require(item["shape"] == [768, 360] and item["bytes"] == 768 * 360 * 4, "wrong window dimensions")
    require(item["code"] == 0 and item["status"] == f"RGBA16F · f/{stop} · 对焦 950 mm", "wrong physical exposure")
    renderer = item["renderer"]
    require(isinstance(renderer, str) and "SwiftShader" in renderer, "wrong rendering backend")
    series = item["patches"]
    require(type(series) is list and len(series) == 7, "invalid lamp inventory")
    channels = series[lamp]
    require(type(channels) is list and len(channels) == SIDE ** 2 * 4, "not raw RGBA8")
    require(all(type(sample) is int and 0 <= sample <= 255 for sample in channels), "invalid pixel channel")
    require(set(channels[3::4]) == {255}, "wrong alpha channel")
    return channels[::4]


def lamp_contour(red):
    require(len(red) == SIDE ** 2, "wrong color plane")
    def pixel(x, y):
        return red[(y + RADIUS) * SIDE + x + RADIUS]
    peak = pixel(0, 0)
    background = pixel(RADIUS, RADIUS)
    require(peak > background + 20, "missing independently seen HDR spot")
    threshold = (3 * background + peak) / 4
    eligible = {(x, y) for y in range(-RADIUS, RADIUS + 1) for x in range(-RADIUS, RADIUS + 1)
                if pixel(x, y) >= threshold}
    lengths = [max(sign * x for x, y in eligible if y == 0) for sign in (-1, 1)]
    lengths.extend(max(sign * y for x, y in eligible if x == 0) for sign in (-1, 1))
    diagonals = []
    for direction in (-1, 1):
        ray = [x for x, y in eligible if x == direction * y]
        diagonals.extend((-min(ray), max(ray)))
    require(min(lengths) > 0, "truncated light")
    corners = []
    for x in (-lengths[0] + 1, lengths[1] - 1):
        for y in (-lengths[2] + 1, lengths[3] - 1):
            corners.append(pixel(x, y))
    return dict(area=len(eligible), ratio=sqrt(2) * sum(diagonals) / sum(lengths), axes=lengths,
                background=background, corners=corners, radial=[pixel(i, 0) for i in range(RADIUS + 1)])


def glare_shape(wide, narrow):
    if min(wide["axes"]) < 4 or wide["area"] <= 2 * narrow["area"]:
        return False
    if abs(wide["ratio"] - 1) >= .2 or max(wide["corners"]) > wide["background"] + 2:
        return False
    return all(a >= b for a, b in zip(wide["radial"], wide["radial"][1:]))


def cases(row, sources):
    require(row["chromium"] == VERSION and row["browser_sha256"] == BROWSER, "different browser binary")
    require(row["sandbox"] is True and row["pins"] == sources, "different night-scene inputs")
    positive, negative = row["runs"]
    require(positive["changed"] == [] and positive["outside"] == negative["outside"] == [], "nonlocal input")
    lens = sources["zenith_optics.js"]
    square = sources["controlled_square"]
    require(negative["changed"] == [[lens, square], [lens, square]], "alternate shader not bound")
    for run in (positive, negative):
        served = run["served"]
        expected = {"night": sources["zenith_night.js"], "optics": lens}
        if "zenith_planck.js" in sources:
            expected.update(daylight=sources["zenith_daylight.js"],
                            planck=sources["zenith_planck.js"], curve=sources["zenith_planck_curve.js"])
        require(served == expected, "wrong live Workshop bytes")
    inputs, error = positive["sources"]
    lamps = []
    for index in range(7):
        lamps.append([40 - 3 * index, 19, 2 + 2 * index, 1])
    require(error == 0 and inputs[0] == inputs[1] == lamps, "no visible linear HDR input")
    require(len(inputs[2]) == 7 and all(0 <= color[0] < 1 and color[3] == 1 for color in inputs[2]),
            "daytime sources stayed on")
    return positive, negative


def sample_lamps(positive, negative):
    metrics = []
    for lamp in range(7):
        wide = lamp_contour(validated_pixels(positive["wide"], "1.4", lamp))
        narrow = lamp_contour(validated_pixels(positive["narrow"], "2.8", lamp))
        boxed = lamp_contour(validated_pixels(negative["wide"], "1.4", lamp))
        require(glare_shape(wide, narrow), "f/1.4 cut has a bright square corner")
        require(not glare_shape(narrow, narrow), "f/2.8 substituted for f/1.4")
        require(not glare_shape(boxed, narrow) and boxed["ratio"] > 1.25, "square-kernel control accepted")
        require(min(boxed["corners"]) > max(wide["corners"]) + 20, "uninformative square control")
        metrics.append(dict(lamp=lamp, aperture_ratio=wide["ratio"], box_ratio=boxed["ratio"],
                            wide_area=wide["area"], narrow_area=narrow["area"],
                            max_circle_corner=max(wide["corners"]), min_square_corner=min(boxed["corners"])))
    return metrics


def source_images(client):
    paths = digest_sources(client)
    source = (client / SOURCE_PATHS["zenith_optics.js"]).read_bytes()
    old = b"radius + 0.5, length(travel)"
    new = b"radius + 0.5, max(abs(travel.x), abs(travel.y))"
    require(source.count(old) == 1, "alternate evidence may not change production optics")
    return {**paths, "controlled_square": sha256(source.replace(old, new, 1)).hexdigest()}


def verify(client, files):
    require(set(files) == set(RAW), "incomplete independent HDR triplet")
    inputs = source_images(client)
    pinned = {key: value for key, value in inputs.items() if key != "controlled_square"}
    rows = []
    for key in RAW:
        path = files[key]
        require(path.resolve(strict=True) == path and 0 < path.stat().st_size <= 1024 ** 2, "bad raw window")
        row = claim(path)
        require(row["pins"] == pinned, "evidence does not match reviewed client")
        row["pins"] = {**row["pins"], "controlled_square": inputs["controlled_square"]}
        rows.append(row)
    windows(rows)
    reports = [sample_lamps(*cases(row, inputs)) for row in rows]
    require(reports[0] == reports[1] == reports[2], "frozen inputs changed shape between sessions")
    return dict(scope="offline production Workshop on Linux, not Windows graphics or retail",
                renderer="sandbox Chromium WebGL2 SwiftShader", sessions=3, hdr_emitters=7,
                circle_checks=21, square_rejections=21, narrow_rejections=21, contours=reports[0])


def windows(rows):
    for name in ("pid", "workshop_pid", "chromium_pid"):
        values = [row[name] for row in rows]
        require(all(type(value) is int and value > 0 for value in values) and len(set(values)) == 3,
                "not three cold instances: " + name)
    previous = 0
    for row in rows:
        require(type(row["start"]) is int and type(row["end"]) is int and previous < row["start"] < row["end"],
                "non-ascending observations")
        previous = row["end"]


def capture_window(context, outer):
    rows = [context.read(ROOT + leaf) for leaf in RAW]
    windows(rows)
    require(outer["pid"] == rows[0]["pid"] and outer["start_ns"] <= rows[0]["start"], "wrong capture owner")
    require(rows[-1]["end"] <= outer["end_ns"], "night capture escaped outer build interval")


def recheck(context):
    return verify(context.roots["client"], {name: context.bound(ROOT + name) for name in RAW})
