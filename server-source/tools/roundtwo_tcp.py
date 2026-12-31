"""Offline, synthetic actors only. Encrypted P9 reads over a disposable local server."""

import argparse
import json
import os
from pathlib import Path
from struct import pack, unpack_from

from concurrency_e2e import Runner
from gameplay_e2e import op_hash16, read_wstr
from local_qa import LocalServer
from p4_feature_completion_e2e import request


def listing(peer):
    # Page size one, empty category and name, no attribute filters.
    page = pack("<IIH5IHIHHIB", 1, 1, 0, 0, 0, 0, 0, 0, 0, 0, op_hash16("OptionList"), 52878, 0, 0)
    body = request(peer, 0x4498, 0x004F, page)
    code, pages, datefield, datetype, now, items, group, size = unpack_from("<IIHHQHHI", body)
    assert code == 0 and pages > 0 and size == 1
    assert (datefield, datetype, items, group) == (
        op_hash16("CurrentServerDate"),
        op_hash16("Apple::DateTime"),
        op_hash16("Products"),
        14652,
    )
    field, kind, oid = unpack_from("<HHQ", body, 28)
    assert (field, kind) == (op_hash16("item_0"), op_hash16("Apple::MarketProductInfo"))
    seller, off = read_wstr(body, 40)
    _, off = read_wstr(body, off)
    template, off = read_wstr(body, off)
    assert seller == "P9" and oid > 0 and now > 0 and template
    quote = request(peer, 0xB1CA, 0x2FAA, pack("<I", oid))
    quote_id, status, field, kind, price, remaining = unpack_from("<QIHHQI", quote)
    assert quote_id == oid and status == 0 and price > 0 and remaining > 0
    assert (field, kind) == (op_hash16("Product"), op_hash16("Apple::BuyProductStatistics"))
    return dict(page_bytes=len(body), pages=pages, price=price, stock=remaining, quote_bytes=len(quote))


def my_products(peer):
    mine = request(peer, 0x3894, 0x930F)
    result, field, kind, clock, group, array, count = unpack_from("<IHHQHHI", mine)
    assert result == 0 and clock > 0 and count == 0 and len(mine) == 24
    assert (field, kind, group, array) == (
        op_hash16("CurrentServerDate"),
        op_hash16("Apple::DateTime"),
        op_hash16("Products"),
        14652,
    )


def run(args):
    os.environ["JAVA_TOOL_OPTIONS"] = os.environ.get("JAVA_TOOL_OPTIONS", "") + " -Djfzr.p9.endgame=true"
    with LocalServer(args.jar, args.db, args.resource_root, args.work_dir, register_fixtures=True) as server:
        assert server.query("SELECT count(*) FROM account")[0][0] == 0, (
            "use a static catalog with empty accounts"
        )
        r = Runner(server, 491)
        try:
            assert r.login() == (True, "Ep01Stage01")
            r.dungeon("Ep01Stage01", True)
            assert r.login() == (False, "Ep01Village01")
            r.go_town()
            assert r.g.enc is not None and r.g.dec is not None
            my_products(r.g)
            result = listing(r.g)
            assert r.login() == (False, "Ep01Village01")
            r.go_town()
            my_products(r.g)
            rows = server.query(
                "SELECT op,accepted,denied FROM p9_wire_statistics WHERE owner=? ORDER BY op", (r.cid,)
            )
            assert rows == [(0x3894, 2, 0), (0x4498, 1, 0), (0xB1CA, 1, 0)], rows
            result.update(accepted=4, denied=0, encrypted=True, normal_hits=r.attacks, relogin=True)
        finally:
            r.close()
    server.verify_log()
    result["zero_server_errors"] = True
    print(json.dumps(result))


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    for switch in ("jar", "db", "resource-root", "work-dir"):
        parser.add_argument("--" + switch, required=True, type=Path)
    run(parser.parse_args())
