# L103 C2S Wire-Protocol Diff Audit Report

- **Repository**: `{{repo}}`
- **Generated At (UTC)**: `{{generated_at}}`
- **Elapsed Time**: `{{elapsed_seconds}}s`
- **Fail-On Gate**: `{{fail_on}}`
- **Gate Verdict**: **{{gate_verdict}}**

## 1. Executive Summary

| Severity | Meaning | Count |
| --- | --- | ---: |
| **P0** | Truncation crash / Formula or P12 route drift / OOM preallocation | {{p0_count}} |
| **P1** | Field misalignment / Endianness / Sign loss / Wide-string / Collision / Ghost C2S | {{p1_count}} |
| **P2** | Unread tail bytes | {{p2_count}} |
| **Total** | All detected findings | {{total_findings}} |

## 2. Scan Coverage Metrics

| Metric | Value |
| --- | ---: |
| `opcodes.csv` total entries | {{opcodes_total}} |
| `opcodes.csv` C2S entries | {{opcodes_c2s_total}} |
| `opcodes.csv` distinct C2S opcodes | {{opcodes_c2s_distinct}} |
| `opcodes.csv` collision groups (total / C2S-vs-C2S) | {{collision_groups_total}} / {{collision_groups_c2s}} |
| `p12_wire_schemas.tsv` routes scanned | {{p12_routes_total}} |
| `native_scalar_schema.tsv` opcodes scanned | {{native_scalar_opcodes}} |
| `native_structured_schema.xml` protocols scanned | {{native_structured_protocols}} |
| Java source files scanned | {{java_files_scanned}} |

## 3. Findings by Defect Class

{{defect_class_table}}

## 4. P0 Findings (Truncation Crash / Route Drift / OOM)

{{p0_section}}

## 5. P1 Findings (Wire Contract / Collision / Ghost C2S)

{{p1_section}}

## 6. P2 Findings (Unread Tail Bytes)

{{p2_section}}
