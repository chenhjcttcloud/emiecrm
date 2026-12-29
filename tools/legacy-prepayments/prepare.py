#!/usr/bin/env python3
"""Build the private December 2026 prepayment import from local evidence only.

Run with no arguments for the original Downloads layout. Check all three
XLSX files in prepayment-detail-source-20261216 against the original export,
write prepayment-detail-complete-20261216, and save an aggregate audit beside
the XLSX files. Use --verify-only to compare without writing anything.
"""

import argparse
from collections import Counter
from datetime import datetime, timedelta, timezone
from decimal import Decimal
from hashlib import sha256
from io import BytesIO
import json
from pathlib import Path
import xml.etree.ElementTree as ET
import zipfile


DEFAULT_ROOT = Path.home() / "Downloads" / "emiecrm-migration-20261209"
BEIJING = timezone(timedelta(hours=8))
# Pin the independent verification report (including the source, index, ZIP and
# member manifest hashes), the option dictionary and both migration snapshots.
REPORT_SHA = "7c85314c19d1c86684a0a028500869e5046b40c5d332e240d2ed55296d68b1c7"
META_SHA = "eb14cade61d947daa85c37afe1efe13a1da5021133cd287549866c4f090f58b6"
ARCHIVE_SHA = "44a03c1a380a676fc72601625d8fd689a17239413a96a7c5e06b318866d985db"
CURRENT_SHA = "695d6081a8ce936ce9265580ede7feccd9c3d3397f1a8202c6c384e37272623a"
SOURCE_DIR = "prepayment-detail-source-20261216"
SHEETS = {
    "orders": ("订单信息 2026-12-16_154239.xlsx", 3952,
               "2fdaf1bcd32fe634c55942b2c53851de508a891cc8686bbb81d619c8dbcaa369"),
    "items": ("订单信息明细表 2026-12-16_154211.xlsx", 16646,
              "c4bc6661975cef37ed592a99c9a2f1dd10d4090f7b5e79d8be558532022170cf"),
    "payments": ("收款明细表 2026-12-16_154419.xlsx", 4842,
                 "d654504c511ad6e75e09313ac248815c301591ed621f84eccab35b5a3104fc6f"),
}
ITEM_COLUMNS = ["展示名称", "ID", "创建人", "创建时间", "更新人", "更新时间", "订单编号", "产品名称",
                "签单人", "规格型号", "规格型号", "数量", "销售价", "产品成本", "小计", "多维表格记录ID"]


def require(ok, message):
    if not ok:
        raise ValueError(message)


def unique(pairs):
    result = {}
    for key, value in pairs:
        require(key not in result, "duplicate key or reference")
        result[key] = value
    return result


def decode(data, digest):
    require(sha256(data).hexdigest() == digest, "evidence SHA-256 mismatch")
    return json.loads(data, parse_float=Decimal, parse_constant=Decimal, object_pairs_hook=unique)


def encode(value):
    """Keep decimal numbers as JSON numbers, without an intermediate float."""
    if isinstance(value, Decimal):
        require(value.is_finite(), "non-finite decimal")
        return format(value, "f")
    if isinstance(value, dict):
        return "{" + ",".join(encode(k) + ":" + encode(v) for k, v in value.items()) + "}"
    if isinstance(value, list):
        return "[" + ",".join(map(encode, value)) + "]"
    require(not isinstance(value, float), "unexpected binary float")
    return json.dumps(value, ensure_ascii=False, allow_nan=False)


def original_record(value):
    """Remove file tokens and temporary avatar URLs, preserving raw source IDs."""
    if isinstance(value, list):
        return [original_record(item) for item in value]
    if isinstance(value, dict):
        return {k: original_record(v) for k, v in value.items()
                if k != "token" and not (k == "large" and str(v).startswith("https://"))}
    return value


def timestamp(ms, precision="milliseconds"):
    require(type(ms) is int, "missing millisecond timestamp")
    seconds, fraction = divmod(ms, 1000)
    return datetime.fromtimestamp(seconds, BEIJING).replace(
        microsecond=fraction * 1000).isoformat(timespec=precision)


def zh(labels):
    result, = [t["text"] for t in labels if t["language_code"] == 2052]
    return result


def cell_value(cell):
    require(cell.find("{*}f") is None, "unexpected formula in source data")
    if cell.get("t") == "inlineStr":
        return "".join(t.text or "" for t in cell.findall(".//{*}t"))
    require(cell.get("t", "n") == "n", "unexpected cell type")
    text = cell.findtext("{*}v")
    return None if text is None else Decimal(text)


def spreadsheet(data, expected_sha, expected_rows):
    """Read the dense, single-sheet exports, ignoring incorrect dimension A1
    and trailing dataValidation. Keep numeric cells exact and duplicate labels.
    """
    require(sha256(data).hexdigest() == expected_sha, "spreadsheet SHA-256 mismatch")
    rows = []
    with zipfile.ZipFile(BytesIO(data)) as workbook:
        props = ET.fromstring(workbook.read("xl/workbook.xml")).find("{*}workbookPr")
        require(props is None or props.get("date1904", "0") in ("0", "false"), "unexpected Excel epoch")
        with workbook.open("xl/worksheets/sheet1.xml") as sheet:
            for _, element in ET.iterparse(sheet):
                if element.tag.endswith("}sheetData"):
                    break
                if not element.tag.endswith("}row"):
                    continue
                number = len(rows) + 1
                require(element.get("r") == str(number) and 0 < len(element) <= 26
                        and (not rows or len(element) == len(rows[0]))
                        and all(c.get("r") == f"{chr(65 + i)}{number}" for i, c in enumerate(element)),
                        "missing, duplicated or reordered spreadsheet cells")
                rows.append([cell_value(c) for c in element])
                element.clear()
    require(len(rows) == expected_rows + 1, "spreadsheet row count mismatch")
    header = rows.pop(0)
    id_col = header.index("ID")
    ids = {r[id_col] for r in rows}
    require(len(ids) == len(rows) and all(isinstance(i, str) and i for i in ids), "invalid source IDs")
    return header, rows


def excel_seconds(value):
    # These exports use local Beijing time and truncate timestamps to seconds.
    # Round only the tiny fraction introduced by the serialized day number.
    require(isinstance(value, Decimal), "expected numeric Excel time")
    seconds = (value - 25569) * 86400 - 8 * 3600
    rounded = round(seconds)
    require(abs(seconds - rounded) < Decimal("0.001"), "unexpected Excel time precision")
    return rounded


def check_master(values, row, keys):
    raw = row["originalRecord"]
    workflow = raw[keys["流程执行ID"]]
    expected = {
        "展示名称": zh(raw[keys["展示名称"]]), "ID": row["recordId"],
        "创建人": raw[keys["创建人"]]["name"], "创建时间": raw[keys["创建时间"]] // 1000,
        "更新人": raw[keys["更新人"]]["name"], "更新时间": raw[keys["更新时间"]] // 1000,
        "订单编号": row["orderNumber"], "签单人": row["owner"], "客户名称": row["customer"],
        "审批状态": row["status"], "回款状态": row["collectionStatus"], "备注": row["note"],
        "订单总额": raw[keys["订单总额"]], "收款方式": row["method"], "预收款金额": row["total"],
        "订单类型": "预收款订单", "订单收款总额": raw[keys["订单收款总额"]],
        "多维表格记录ID": raw[keys["多维表格记录ID"]], "签单人ID": raw[keys["签单人ID"]],
        "流程执行ID": None if workflow is None else str(workflow),
    }
    require(values.keys() == expected.keys(), "unexpected order sheet columns")
    for key, value in values.items():
        if key in ("创建时间", "更新时间"):
            value = excel_seconds(value)
        if key == "流程执行ID" and value is not None:
            value = str(value)
        require(value == expected[key], "order sheet mismatch: " + key)


def source_item(columns, values, row):
    require(columns == ITEM_COLUMNS and len(values) == len(columns), "unexpected item columns")
    require(values[6] == row["orderNumber"] and values[8] == row["owner"], "item identity mismatch")
    require(all(values[i] is None for i in (7, 9, 10, 11, 12, 13)) and values[14] == 0,
            "unexpected product or monetary data on a prepayment")
    return {"recordId": values[1], "name": values[7], "model": values[9], "model2": values[10],
            "qty": values[11], "price": values[12], "total": values[14],
            "sourceColumns": columns, "sourceValues": values}


def reconcile(root, source, keys, orders):
    selected = {row["orderNumber"]: row for row, _ in orders}
    audit = {}
    for kind, (filename, count, digest) in SHEETS.items():
        columns, rows = spreadsheet((root / SOURCE_DIR / filename).read_bytes(), digest, count)
        number = columns.index("订单编号")
        numbers = Counter(r[number] for r in rows)
        linked = [r for r in rows if r[number] in selected]
        audit[kind] = {
            "file": filename, "sha256": digest, "rows": len(rows), "columns": columns,
            "distinctOrderNumbers": len(numbers.keys() - {None, ""}),
            "withoutOrderNumber": sum(n for key, n in numbers.items() if not key),
            "outsideMasterRows": sum(n for key, n in numbers.items() if key and key not in source),
            "prepaymentRows": len(linked), "prepaymentOrders": len(numbers.keys() & selected.keys()),
        }
        if kind == "orders":
            master = unique((r[number], unique(zip(columns, r))) for r in rows)
            require(master.keys() == source.keys() and all(
                m["ID"] == str(source[n][keys["ID"]]) for n, m in master.items()), "order ID mapping mismatch")
            approved = {n for n, m in master.items()
                        if m["订单类型"] == "预收款订单" and m["审批状态"] == "已批准"}
            require(approved == selected.keys(), "approved order set differs from spreadsheet")
            for n, row in selected.items():
                check_master(master[n], row, keys)
            audit[kind].update(idsMatched=len(master), verifiedPerColumn={k: len(selected) for k in columns},
                               timeComparison="Asia/Shanghai, second precision")
        elif kind == "items":
            items = unique((r[number], r) for r in linked)
            require(items.keys() == selected.keys(), "missing prepayment item")
            for n, row in selected.items():
                row["items"] = [source_item(columns, items[n], row)]
            audit[kind].update(ownerMatched=len(items), emptyProductZeroSubtotal=len(items))
        else:
            require(not linked, "unexpected linked payment details, manual reconciliation required")
            audit[kind].update(matchKey="订单编号", unnumberedRowsExcluded=True)
    return audit


def read_archive(root, source_sha):
    archive = decode((root / "order-gap-repair-20261214/package.json").read_bytes(), ARCHIVE_SHA)
    records = [r for r in archive["records"] if r["tableName"] == "旧CRM预收款核对"]
    require(len(records) == len({r["id"] for r in records}) == 142, "archive count mismatch")
    for record in records:
        payload = record["payload"]
        require(record["tableId"] == "legacy_advance_20261214"
                and record["id"] and not record["id"].startswith("legacy-prepayment-")
                and payload["archiveOnly"] is True and payload["postingEffect"] == "NONE"
                and not payload["targetId"] and payload["originalAppSnapshotSha256"] == source_sha,
                "wrong archive provenance or posting effect")
    return unique((r["payload"]["values"]["订单编号"], r) for r in records)


def verify_existing(root, row, table_id):
    current = decode((root / "order-state-alignment-20261214/current.json").read_bytes(), CURRENT_SHA)
    matches = [o["legacySource"] for o in current["orders"]
               if row["orderNumber"] in o.get("previousOrderNumbers", [])]
    require(len(matches) == 1 and str(matches[0]["appRecordId"]) == row["recordId"]
            and table_id and matches[0]["recordId"] == table_id, "existing order mapping mismatch")


def read_orders(root, export, source_sha):
    fields = decode((export / "order-object-meta.json").read_bytes(), META_SHA)["data"]["fields"]
    keys = unique((zh(f["label"]), f["api_name"]) for f in fields)
    enums = {f["api_name"]: unique((o["id"], zh(o["name"])) for o in options)
             for f in fields if (options := f["type"]["settings"].get("options"))}
    source = decode((export / "all-order-source.json").read_bytes(), source_sha)
    by_number = unique((raw[keys["订单编号"]], raw) for raw in source)
    require(len({o[keys["ID"]] for o in source}) == len(source), "duplicate order ID")
    archives = read_archive(root, source_sha)
    rows = []
    for number, raw in sorted(by_number.items()):
        def option(label):
            key = keys[label]
            return None if raw[key] is None else enums[key][raw[key]]

        if option("订单类型") != "预收款订单" or option("审批状态") != "已批准":
            continue
        require(raw["_isDeleted"] is False and set(raw) == set(keys.values()) | {"_isDeleted", "_objectId"},
                "unexpected source record fields")
        record = archives.pop(number, None)
        row = {
            "recordId": str(raw[keys["ID"]]), "orderNumber": number,
            "archiveId": record["id"] if record else "",
            "owner": raw[keys["签单人"]]["name"], "customer": raw[keys["客户名称"]]["name"],
            "note": raw[keys["备注"]], "method": option("收款方式"), "total": raw[keys["预收款金额"]],
            "created": timestamp(raw[keys["创建时间"]]), "updated": timestamp(raw[keys["更新时间"]]),
            "status": option("审批状态"), "collectionStatus": option("回款状态"),
            "attachments": [], "originalRecord": original_record(raw), "items": [], "paymentDetails": [],
        }
        table_id = raw[keys["多维表格记录ID"]]
        if record:
            payload = record["payload"]
            expected = {"订单编号": number, "签单人": row["owner"], "客户名称": row["customer"],
                        "审批状态": row["status"], "回款状态": row["collectionStatus"],
                        "预收款金额": row["total"], "创建时间": timestamp(raw[keys["创建时间"]], "seconds")}
            require(not table_id and record["recordId"] == row["recordId"]
                    and all(payload["values"][k] == v for k, v in expected.items())
                    and payload["originalRecord"] == {k: v for k, v in raw.items() if k != keys["图片附件"]},
                    "archive does not match original order")
        else:
            verify_existing(root, row, table_id)
        rows.append((row, raw[keys["图片附件"]]))
    require(not archives and len(rows) == 143, "approved order set mismatch")
    return rows, reconcile(root, by_number, keys, rows)


def verify_picture(entry, original, data):
    if data.startswith(b"\xff\xd8\xff"):
        kind = "jpeg"
    elif data.startswith(b"\x89PNG\r\n\x1a\n"):
        kind = "png"
    else:
        raise ValueError("unknown image signature")
    digest = sha256(data).hexdigest()
    file = entry["file"]
    require(entry["status"] == "success" and file["typeConfirmed"] is True
            and kind == file["detectedType"] and digest == file["sha256"]
            and entry["originalName"] == original["name"] and entry["fileId"] == original["id"]
            and len(data) == file["size"] == entry["expectedSize"] == original["size"],
            "image metadata or SHA-256 mismatch")
    return {"name": original["name"], "size": len(data), "sha256": digest,
            "type": "image/" + kind, "fileId": original["id"]}


def read_pictures(orders, export, report, zip_path):
    numbers = {row["orderNumber"] for row, _ in orders}
    refs = decode((export / "attachment-source-index.json").read_bytes(), report["sourceIndexSha256"])
    index = unique(((r["orderNumber"], r["orderId"], r["attachmentIndex"]), r["file"])
                   for r in refs if r["orderNumber"] in numbers)
    files = {}
    with zip_path.open("rb") as stream:
        digest = sha256()
        for block in iter(lambda: stream.read(1024 * 1024), b""):
            digest.update(block)
        require(digest.hexdigest() == report["zip"]["sha256"], "source ZIP SHA-256 mismatch")
        with zipfile.ZipFile(stream) as archive:
            require(len(set(archive.namelist())) == len(archive.infolist()) == report["zip"]["memberCount"],
                    "ZIP member set mismatch")
            manifest = decode(archive.read("manifest.json"), report["manifestSha256"])
            entries = unique(((e["orderNumber"], e["orderId"], e["fileId"]), e)
                             for e in manifest["entries"] if e["orderNumber"] in numbers)
            for row, originals in orders:
                key = (row["orderNumber"], row["recordId"])
                for pos, original in enumerate(originals):
                    require(index.pop((*key, pos)) == original, "attachment order or source mismatch")
                    entry = entries.pop((*key, original["id"]))
                    data = archive.read(entry["relativePath"])
                    meta = verify_picture(entry, original, data)
                    require(files.setdefault(meta["sha256"], data) == data, "image hash collision")
                    row["attachments"].append(meta)
    require(not index and not entries, "attachment set mismatch")
    return files


def serialize(manifest):
    data = (encode(manifest) + "\n").encode("utf-8")
    lower = data.lower()
    require(not any(x in lower for x in (b'http://', b'https://', b'"token"', b'access_token=')),
            "unexpected URL or credential in output")
    require(decode(data, sha256(data).hexdigest()) == manifest, "JSON round trip mismatch")
    return data


def prepare(root, zip_path):
    export = root / "attachment-export-20261211"
    report = decode((export / "final-verification-report.json").read_bytes(), REPORT_SHA)
    require(report["status"] == "passed", "missing verified evidence")
    orders, audit = read_orders(root, export, report["sourceOrderSha256"])
    files = read_pictures(orders, export, report, zip_path)
    rows = [row for row, _ in orders]
    require(len(files) == 150 and sum(len(r["attachments"]) for r in rows) == 151,
            "unexpected image counts")
    manifest = {"version": 1, "sourceSha256": report["sourceOrderSha256"], "rows": rows}
    return serialize(manifest), files, rows, audit


def store(target, data, files, verify_only=False):
    # Exclusive creation. Write the manifest last, after all verified blobs.
    require(all(sha256(blob).hexdigest() == digest for digest, blob in files.items()),
            "invalid image digest")
    if not verify_only:
        target.mkdir(mode=0o700)
        (target / "files").mkdir(mode=0o700)
    for directory in (target, target / "files"):
        require(directory.is_dir() and not directory.is_symlink()
                and directory.stat().st_mode & 0o777 == 0o700, "non-private directory")
    paths = {target / "files" / digest: blob for digest, blob in files.items()}
    paths[target / "manifest.json"] = data
    for path, blob in paths.items():
        if not verify_only:
            with path.open("xb") as output:
                path.chmod(0o600)
                output.write(blob)
        require(path.is_file() and not path.is_symlink() and path.stat().st_mode & 0o777 == 0o600
                and path.read_bytes() == blob, "private package verification failed")
    require(set((target / "files").iterdir()) == set(paths) - {target / "manifest.json"}
            and set(target.iterdir()) == {target / "files", target / "manifest.json"}, "unexpected files")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--migration-root", type=Path, default=DEFAULT_ROOT)
    parser.add_argument("--zip", type=Path)
    parser.add_argument("--output", type=Path)
    parser.add_argument("--verify-only", action="store_true")
    args = parser.parse_args()
    root = args.migration_root
    output = args.output or root / "prepayment-detail-complete-20261216"
    audit_path = root / SOURCE_DIR / "prepayment-detail-audit.json"
    repo = Path(__file__).resolve().parents[2]
    require(not output.resolve().is_relative_to(repo) and not audit_path.resolve().is_relative_to(repo),
            "private package and audit must be outside this repository")
    if not args.verify_only and (output.exists() or output.is_symlink()):
        parser.error("output already exists, use --verify-only to compare it")
    data, files, rows, audit = prepare(root, args.zip or root.parent / "旧订单图片附件_20261211.zip")
    summary = {
        "rows": len(rows), "archives": sum(bool(r["archiveId"]) for r in rows),
        "notes": sum(r["note"] is not None for r in rows),
        "methods": sum(r["method"] is not None for r in rows),
        "amounts": sum(r["total"] is not None for r in rows),
        "items": sum(len(r["items"]) for r in rows),
        "paymentDetails": sum(len(r["paymentDetails"]) for r in rows),
        "paymentsWithoutOrderNumber": audit["payments"]["withoutOrderNumber"],
        "ordersWithImages": sum(bool(r["attachments"]) for r in rows),
        "images": Counter(a["type"] for r in rows for a in r["attachments"]),
        "files": len(files), "fileBytes": sum(map(len, files.values())),
        "manifestBytes": len(data), "manifestSha256": sha256(data).hexdigest(),
    }
    audit_data = serialize({"summary": summary, "sheets": audit,
                            "sourceSha256": json.loads(data, parse_float=Decimal)["sourceSha256"]})
    if args.verify_only or audit_path.exists() or audit_path.is_symlink():
        require(not audit_path.is_symlink() and audit_path.read_bytes() == audit_data,
                "audit mismatch, existing files will not be overwritten")
    store(output, data, files, args.verify_only)
    if not args.verify_only and not audit_path.exists():
        with audit_path.open("xb") as audit_file:
            audit_path.chmod(0o600)
            audit_file.write(audit_data)
    print(json.dumps(summary))


if __name__ == "__main__":
    main()
