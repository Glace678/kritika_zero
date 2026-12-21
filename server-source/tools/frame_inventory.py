"""Inventory of versioned emulator definitions; does not certify native behavior.

Reads only Java/TSV/XML definitions, never binaries, network endpoints, player records or payloads.
"""

import argparse
from collections import Counter, defaultdict
import csv
import json
from pathlib import Path
import re
import xml.etree.ElementTree as ET

SRC = Path(__file__).resolve().parents[1] / "src/main"
PROTOCOL = SRC / "java/org/jfzr/protocol"
RESOURCES = SRC / "resources"
AUDIT = Path(__file__).resolve().parents[2] / "docs/local-catalog-audit"
FRAME_HEADER = (
    "reference",
    "opcode",
    "declared_class",
    "catalog_route",
    "scalar_field_rows",
    "structured_top_fields",
    "writer_metadata",
    "reader_metadata",
    "scope",
)


def rows(path):
    for line in path.read_text(encoding="utf-8").splitlines():
        if line and not line.startswith("#"):
            yield line.split("\t")


def emit(path, header, items):
    with path.open("w", encoding="utf-8", newline="") as stream:
        writer = csv.writer(stream, delimiter="\t", lineterminator="\n")
        writer.writerow(header)
        writer.writerows(items)


def schemas():
    scalar = defaultdict(list)
    for entry in rows(RESOURCES / "native_scalar_schema.tsv"):
        scalar[int(entry[0])].append(entry)
    structured_tree = ET.parse(RESOURCES / "native_structured_schema.xml")
    structured = {
        int(protocol.get("opcode")): protocol
        for protocol in structured_tree.getroot().findall("protocol")
    }
    return scalar, structured


def catalog_routes(source):
    start = source.index("private Packet packet(")
    end = source.index("public Packet equipment(")
    business = source[start:end].split("else if (!NativeScalarCodec.supports")[0]
    declaration = re.search(r"\bpacket\(\s*Session\s+\w+\s*,\s*int\s+(\w+)", business)
    opcode = re.escape(declaration[1])
    comparison = rf"\b{opcode}\s*==\s*([0-9]+)"
    explicit = set(map(int, re.findall(comparison, business)))
    suppressed = set()
    guard = rf"if\s*\(({opcode}\s*==[^{{}}]+?)\)\s*\{{\s*return null;"
    for match in re.finditer(guard, business):
        suppressed.update(map(int, re.findall(comparison, match[1])))
    return explicit, suppressed


def selected_roles():
    source = (PROTOCOL / "RolePartialNativeCodec.java").read_text(encoding="utf-8")
    declarations = re.search(r"OPCODES\s*=\s*Set\.of\((.*?)\);", source, re.S)[1]
    role = set(map(int, re.findall(r"\d+", declarations)))
    helpers = (PROTOCOL / "RoleBusinessFrames.java").read_text(encoding="utf-8")
    supports = helpers.split("boolean supports(", 1)[1].split("}", 1)[0]
    role.update(map(int, re.findall(r"\d+", supports.split("Set.of(", 1)[1].split(")", 1)[0])))
    return role


def policy_evidence(source):
    with (AUDIT / "track4-policy.tsv").open(encoding="utf-8") as stream:
        policy = {int(entry["opcode"], 16): entry for entry in csv.DictReader(stream, delimiter="\t")}
    with (AUDIT / "native-receivers.json").open(encoding="utf-8") as stream:
        evidence = {
            int(entry["opcode"], 16): entry
            for entry in json.load(stream)["packets"]
            if entry["schedule_positions"]
        }
    assert set(policy) == set(evidence) and len(policy) == 61
    for entry in evidence.values():
        assert entry["callback_registrations"] and not entry["unresolved_registrations"]
        assert any(
            route["wire_identity"]["native_opcode"] == entry["opcode"]
            for route in entry["vtable_io"]
        )
    omitted_list = re.search(r"TRACK4_OMIT\s*=\s*java\.util\.Set\.of\((.*?)\);", source, re.S)[1]
    omitted = {int(literal, 16) for literal in re.sub(r"\s+", "", omitted_list).split(",")}
    assert omitted == {
        opcode for opcode, entry in policy.items() if entry["policy"] == "suppress-schedule"
    }
    return policy, evidence


def classify_ordinary(opcode, native, scalar, structured, explicit, suppressed, role):
    if opcode in suppressed:
        return "explicitly suppressed in catalog (dedicated gameplay sender may exist)"
    if opcode in explicit:
        return "explicit business or compatibility branch"
    if opcode in role:
        return "conditional selected-role snapshot; otherwise follow schema fallback"
    if scalar:
        return "scalar shape; values require business review"
    if structured is not None:
        return "structured absent-state shape; values require business review"
    if opcode == 7641 and native.endswith("::StageSystem::CreatePlayer"):
        sender = (SRC / "java/org/jfzr/handler/RoleIdentityFrames.java").read_text(encoding="utf-8")
        if re.search(r"\bnew\s+Packet\(\s*OpcodeCatalog\.F_CREATE_PLAYER_ACTOR\s*,", sender):
            return "dedicated actor-appearance sender outside the catalog"
    return "not classified; requires manual review"


def audited_route(reference, native, policy, audited):
    assert int(reference) in audited["schedule_positions"] and audited["native_class"] == native
    reader = audited["vtable_io"][0]["reader"]
    handler = audited["callback_registrations"][0]["handler"]
    return (
        "Track 4 " + policy["policy"],
        policy["reason"]
        + f"; reader {reader}; receiver {handler} (see all registrations in native-receivers.json)",
    )


def metadata(scalar, structured, scalar_column, field):
    if any(len(entry) > scalar_column and entry[scalar_column] for entry in scalar):
        return "present"
    if structured is not None and structured.get(field):
        return "present"
    return "unrecorded"


def scheduled_rows(schedule, scalar, structured, source, policy, evidence):
    explicit, suppressed = catalog_routes(source)
    roles = selected_roles()
    for reference, opcode_text, native in schedule:
        opcode = int(opcode_text)
        scalar_schema = scalar.get(opcode, [])
        struct_schema = structured.get(opcode)
        if scalar_schema:
            assert all(entry[1] == native for entry in scalar_schema)
        structured_fields = 0
        if struct_schema is not None:
            assert struct_schema.get("nativeClass") == native
            structured_fields = len(struct_schema.findall("field"))
        if opcode in policy:
            kind, note = audited_route(reference, native, policy[opcode], evidence[opcode])
        else:
            kind = classify_ordinary(
                opcode, native, scalar_schema, struct_schema, explicit, suppressed, roles
            )
            note = "per-field native behavior not certified by this inventory"
        yield (
            reference,
            f"0x{opcode:04X}",
            native,
            kind,
            len(scalar_schema),
            structured_fields,
            metadata(scalar_schema, struct_schema, 5, "writer"),
            metadata(scalar_schema, struct_schema, 6, "reader"),
            note,
        )


def uplink_rows():
    script = (PROTOCOL / "ClientUplinkTable.java").read_text(encoding="utf-8")
    registries = re.findall(r'\bput\(\s*(\d+)\s*,\s*([01])\s*,\s*"([^"]+)"', script)
    assert registries and len(registries) == len({entry[0] for entry in registries})
    return [
        (
            f"0x{int(opcode):04X}",
            "record" if disposition == "0" else "reply",
            name,
            "other dedicated dispatch may exist; not a full in-game trace",
        )
        for opcode, disposition, name in registries
    ]


def summarize(schedule, scheduled, uplinks, evidence):
    return {
        "scheduled_rows": len(schedule),
        "unique_scheduled_opcodes": len({entry[1] for entry in schedule}),
        "route_counts": dict(Counter(entry[3] for entry in scheduled)),
        "registered_uplink_rows": len(uplinks),
        "independent_native_field_certification": False,
        "track4_effect_policy_positions": sum(
            len(entry["schedule_positions"]) for entry in evidence.values()
        ),
        "track4_unique_verified_receivers": len(evidence),
        "track4_verified_native_opcode_initializers": len(evidence),
        "track4_callback_registration_sites": sum(
            len(entry["callback_registrations"]) for entry in evidence.values()
        ),
        "unresolved_secondary_registrations": sum(
            entry["unresolved_registrations"] for entry in evidence.values()
        ),
    }


def generate(destination):
    destination = Path(destination)
    destination.mkdir(parents=True, exist_ok=True)
    schedule = list(rows(RESOURCES / "server_frame_schedule.tsv"))
    assert len({entry[0] for entry in schedule}) == len(schedule)
    scalar, structured = schemas()
    source = (PROTOCOL / "ServerFrameCatalog.java").read_text(encoding="utf-8")
    policy, evidence = policy_evidence(source)
    scheduled = list(scheduled_rows(schedule, scalar, structured, source, policy, evidence))
    emit(destination / "scheduled-frames.tsv", FRAME_HEADER, scheduled)
    uplinks = uplink_rows()
    header = ("opcode", "table_disposition", "declared_name", "scope")
    emit(destination / "registered-uplinks.tsv", header, uplinks)
    result = summarize(schedule, scheduled, uplinks, evidence)
    (destination / "summary.json").write_text(json.dumps(result, indent=2) + "\n", encoding="utf-8")
    print(json.dumps(result))


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--output-dir", required=True)
    generate(parser.parse_args().output_dir)
