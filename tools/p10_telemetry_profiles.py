"""Construct class-conditioned, numeric-only synthetic validation profiles from the reference XML.

Rows describe observed class movement and skill rating windows, not a replacement combat table.
The critical probabilities form a declared stress schedule. No account/database access is required.
"""

from collections import defaultdict
from pathlib import Path
import argparse
import hashlib
import json
import xml.etree.ElementTree as ET


def field(row, path, default=None):
    node = row.find(path)
    if node is not None:
        return node.attrib["value"]
    if default is None:
        raise ValueError(f"Missing SDB field: {path}")
    return default


def positive_attack(row):
    details = row.find("SkillDetailInfo")
    if details is None:
        return None
    period = float(field(details, "Cooldown", "0"))
    base = float(field(details, "AttackPowerRate", "0"))
    growth = float(field(details, "AttackPowerRatePerLevel", "0"))
    levels = int(field(details, "MaxLevel", "1"))
    if period <= 0 or base <= 0 or levels <= 0:
        return None
    return f"{period},{base},{growth},{levels}"


def class_skills(root):
    output = defaultdict(list)
    for path in sorted((root / "Skill").rglob("*.xml")):
        content = ET.parse(path)
        for row in content.findall("Skills/item"):
            owner = field(row, "OwnerClassType", "")
            window = positive_attack(row)
            if owner and window:
                output[owner].append(window)
    return output


def build(resource, out):
    root = resource / "Common" / "Database"
    samples = class_skills(root)
    output = []
    sizes = {}
    for path in sorted((root / "Class").glob("*.xml")):
        for row in ET.parse(path).findall("Class/item"):
            role = field(row, "Id")
            class_number = int(field(row, "ClassType"))
            gravity = float(field(row, "JumpGravity"))
            height = float(field(row, "JumpHeight"))
            if not samples[role] or not 0 < gravity < 100 or not 0 < height < 10 or role in sizes:
                raise ValueError(f"Unexpected class or incomplete profile {role}: {gravity}, {height}")
            probability = round(0.07 + 0.011 * (class_number % 32), 5)
            sizes[role] = len(samples[role])
            bundle = ";".join(samples[role])
            output.append(f"{role}\t{gravity}\t{height}\t{probability}\t{bundle}")
    if len(sizes) != 32:
        raise ValueError(f"Expected 32 classes, found {len(sizes)}")
    out.mkdir(parents=True, exist_ok=True)
    source = ("\n".join(output) + "\n").encode()
    (out / "profiles.tsv").write_bytes(source)
    meta = {
        "eligible_attack_windows": sizes,
        "critical_probability": "synthetic 0.07 + 0.011*(classType mod 32)",
        "numeric_input_sha256": hashlib.sha256(source).hexdigest(),
    }
    (out / "profiles.json").write_text(
        json.dumps(meta, indent=2, sort_keys=True) + "\n", encoding="utf-8"
    )


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("resource", type=Path)
    parser.add_argument("output", type=Path)
    args = parser.parse_args()
    build(args.resource, args.output)
