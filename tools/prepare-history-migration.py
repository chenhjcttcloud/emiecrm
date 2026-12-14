#!/usr/bin/env python3
"""Prepare a private, deterministic history import; never connect to the CRM.

Requires openpyxl. Run with --help for explicit, private input/output paths.
Financial values are read as Decimal and emitted as JSON numbers, without a
binary-float round trip. The original Base cells and Excel number lexemes stay
in the archive even when a native order's total/paid are expressed in cents.
"""
from __future__ import annotations

import argparse
from collections import Counter, defaultdict
from datetime import date, datetime, timezone
from decimal import Decimal, InvalidOperation, ROUND_HALF_UP
import hashlib
import json
import os
from pathlib import Path
import posixpath
import re
import uuid
import xml.etree.ElementTree as ET
from zipfile import ZipFile
from zoneinfo import ZoneInfo

import openpyxl

SYSTEM = "legacy-feishu-crm"
SHANGHAI = ZoneInfo("Asia/Shanghai")
CENT = Decimal("0.01")
LIMIT = 128 * 1024 * 1024
EXPECTED_COUNTS = {
    "销售订单信息": 3791, "订单产品明细": 16421, "订单收款明细": 4844,
    "销售业绩目标": 192, "亿觅产品": 585, "账户资金": 9,
    "客户资源": 179, "客户线索池": 1802, "授权商信息": 86,
    "全公司销售汇总": 376, "年度目标表": 0, "费用摊销明细": 27,
}
XML = {"m": "http://schemas.openxmlformats.org/spreadsheetml/2006/main"}
REL = "http://schemas.openxmlformats.org/officeDocument/2006/relationships"


def require(condition, message):
    if not condition:
        raise ValueError(message)


def load(path):
    return json.loads(Path(path).read_text(), parse_float=Decimal)


def sha256(path):
    result = hashlib.sha256()
    with Path(path).open("rb") as stream:
        for chunk in iter(lambda: stream.read(1024 * 1024), b""):
            result.update(chunk)
    return result.hexdigest()


def text(value):
    if value is None:
        return ""
    if isinstance(value, datetime):
        return value.isoformat(sep=" ")
    if isinstance(value, date):
        return value.isoformat()
    return str(value).strip()


def amount(value):
    if value is None or value == "":
        return None
    if isinstance(value, bool):
        raise ValueError("Boolean financial cell")
    if isinstance(value, (int, Decimal)):
        result = Decimal(value)
    else:
        raw = text(value).replace(",", "").replace("，", "")
        raw = re.sub(r"(?:RMB|[¥￥元\s\u00a0])", "", raw)
        if raw in ("", "—", "--", "-"):
            return None
        if raw.startswith("(") and raw.endswith(")"):
            raw = "-" + raw[1:-1]
        require(bool(re.fullmatch(r"[+-]?(?:\d+(?:\.\d*)?|\.\d+)", raw)), "Invalid financial cell")
        result = Decimal(raw)
    require(result.is_finite(), "Non-finite financial cell")
    return result


def cents(value):
    return None if value is None else value.quantize(CENT, rounding=ROUND_HALF_UP)


def scale(value):
    return max(0, -value.normalize().as_tuple().exponent)


def literal(value):
    if isinstance(value, (datetime, date)):
        return value.isoformat()
    if isinstance(value, float):
        return Decimal(str(value))
    return value


def json_chunks(value):
    """A small streaming JSON encoder whose Decimal branch emits exact numbers."""
    if value is None:
        yield "null"
    elif value is True:
        yield "true"
    elif value is False:
        yield "false"
    elif isinstance(value, str):
        yield json.dumps(value, ensure_ascii=False)
    elif isinstance(value, (int, Decimal)):
        require(not isinstance(value, Decimal) or value.is_finite(), "Non-finite JSON number")
        yield str(value)
    elif isinstance(value, list):
        yield "["
        for index, item in enumerate(value):
            if index:
                yield ","
            yield from json_chunks(item)
        yield "]"
    elif isinstance(value, dict):
        yield "{"
        for index, key in enumerate(sorted(value)):
            require(isinstance(key, str), "JSON object key must be text")
            if index:
                yield ","
            yield json.dumps(key, ensure_ascii=False)
            yield ":"
            yield from json_chunks(value[key])
        yield "}"
    else:
        raise TypeError("Unsupported JSON type: " + type(value).__name__)


def canonical(value):
    return "".join(json_chunks(value))


def write_private(path, value, max_bytes=LIMIT):
    path = Path(path)
    require(path.parent.is_dir(), "Output parent directory is missing")
    descriptor = os.open(path, os.O_WRONLY | os.O_CREAT | os.O_EXCL, 0o600)
    digest = hashlib.sha256()
    size = 0
    try:
        with os.fdopen(descriptor, "wb", buffering=1024 * 1024) as stream:
            for chunk in json_chunks(value):
                encoded = chunk.encode()
                size += len(encoded)
                require(size <= max_bytes, "Prepared package exceeds its byte limit")
                digest.update(encoded)
                stream.write(encoded)
            stream.write(b"\n")
            size += 1
            require(size <= max_bytes, "Prepared package exceeds its byte limit")
            digest.update(b"\n")
    except BaseException:
        path.unlink(missing_ok=True)
        raise
    return {"path": str(path), "bytes": size, "sha256": digest.hexdigest(), "permissions": "0600"}


def read_excel(path):
    """Use typed read-only cells, with exact XML numeric lexemes as an overlay."""
    workbook = openpyxl.load_workbook(path, read_only=True, data_only=False)
    results = {}
    try:
        with ZipFile(path) as archive:
            book = ET.fromstring(archive.read("xl/workbook.xml"))
            relations = ET.fromstring(archive.read("xl/_rels/workbook.xml.rels"))
            targets = {node.get("Id"): node.get("Target") for node in relations}
            sheet_paths = {}
            for node in book.findall("m:sheets/m:sheet", XML):
                target = targets[node.get("{" + REL + "}id")]
                sheet_paths[node.get("name")] = (target.lstrip("/") if target.startswith("/")
                                                 else posixpath.normpath("xl/" + target))
            for sheet in workbook.worksheets:
                numbers = {}
                with archive.open(sheet_paths[sheet.title]) as xml_stream:
                    for _, node in ET.iterparse(xml_stream, events=("end",)):
                        if node.tag == "{" + XML["m"] + "}c":
                            value = node.find("m:v", XML)
                            if node.get("t", "n") == "n" and value is not None and value.text is not None:
                                numbers[node.get("r")] = value.text
                            node.clear()
                sheet.reset_dimensions()
                iterator = sheet.iter_rows()
                header_cells = next(iterator, ())
                headers = [text(cell.value) for cell in header_cells]
                require(len(headers) == len(set(headers)) and all(headers), "Duplicate/empty Excel header")
                rows = []
                for row_number, cells in enumerate(iterator, 2):
                    if not any(cell.value is not None for cell in cells):
                        continue
                    require(len(cells) <= len(headers), "Unexpected extra Excel column")
                    values = {}
                    lexemes = {}
                    for index, header in enumerate(headers):
                        cell = cells[index] if index < len(cells) else None
                        value = cell.value if cell is not None else None
                        require(cell is None or cell.data_type != "f", "Unevaluated Excel formula")
                        raw = numbers.get(cell.coordinate) if cell is not None and hasattr(cell, "coordinate") else None
                        if raw is not None:
                            lexemes[header] = raw
                            if isinstance(value, (int, float, Decimal)) and not isinstance(value, bool):
                                value = Decimal(raw)
                        values[header] = literal(value)
                    rows.append({"rowNumber": row_number, "values": values, "numericLexemes": lexemes})
                results[sheet.title] = {"columns": headers, "rows": rows}
    finally:
        workbook.close()
    require(set(results) == set(EXPECTED_COUNTS), "Source worksheet set changed")
    for name, expected in EXPECTED_COUNTS.items():
        require(len(results[name]["rows"]) == expected, "Source worksheet count changed: " + name)
    return results


def read_base(path):
    segments = load(path)
    require(isinstance(segments, list), "Decoded Base must contain segments")
    tables = {}
    base_ids = set()
    base_numeric_ids = set()
    duplicates = 0
    for segment in segments:
        schema = segment["schema"]
        base_ids.add(str(schema["base"]["token"]))
        base_numeric_ids.add(str(schema["base"]["id"]))
        data = schema["data"]
        raw = data["table"]
        table_id = raw["meta"].get("id") or raw["meta"].get("tableId")
        name = schema["tableMap"].get(table_id, {}).get("name") or raw["meta"].get("name")
        table = tables.setdefault(name, {"id": table_id, "name": name, "records": {}, "recordMeta": {}, "metadata": raw})
        require(table["id"] == table_id, "Same source name has multiple table IDs")
        for record_id, record in (data.get("recordMap") or {}).items():
            if record_id in table["records"]:
                require(table["records"][record_id] == record, "Conflicting duplicate source segment")
                duplicates += 1
            else:
                table["records"][record_id] = record
        for record_id, metadata in (data.get("recordMeta") or {}).items():
            require(record_id not in table["recordMeta"] or table["recordMeta"][record_id] == metadata,
                    "Conflicting record metadata")
            table["recordMeta"][record_id] = metadata
    require(len(base_ids) == len(base_numeric_ids) == 1, "Mixed source bases")
    require(set(tables) == set(EXPECTED_COUNTS), "Source table set changed")
    for name, count in EXPECTED_COUNTS.items():
        require(len(tables[name]["records"]) == count, "Base table count changed: " + name)
    return next(iter(base_ids)), next(iter(base_numeric_ids)), tables, duplicates


def plain_base_value(cell, field, record_meta=None):
    kind = field.get("type")
    metadata_key = {1001: "createdTime", 1002: "modifiedTime"}.get(kind)
    if metadata_key and record_meta and metadata_key in record_meta:
        value = record_meta[metadata_key]
    elif not cell or "value" not in cell:
        return None
    else:
        value = cell["value"]
    if kind in (1, 1005):
        if isinstance(value, list):
            return "".join(str(item.get("text", item.get("number", ""))) if isinstance(item, dict)
                           else str(item) for item in value)
        return text(value)
    if kind == 2:
        return amount(value)
    if kind in (3, 4):
        options = {item["id"]: item["name"] for item in field.get("property", {}).get("options", [])}
        if isinstance(value, list):
            return ",".join(options.get(item, str(item)) for item in value)
        return options.get(value, value)
    if kind in (5, 1001, 1002):
        if value is None:
            return None
        return datetime.fromtimestamp(float(Decimal(value) / 1000), timezone.utc).astimezone(SHANGHAI).replace(tzinfo=None).isoformat()
    if kind == 7:
        return bool(value)
    if kind == 13:
        return value.get("fullPhoneNum") if isinstance(value, dict) else value
    return None


def match_key(value):
    if value is None or value == "":
        return ""
    if isinstance(value, (int, Decimal)) and not isinstance(value, bool):
        number = Decimal(value)
        return "0" if number == 0 else format(number.normalize(), "f")
    return text(value)


def attach_excel(tables, excel):
    audit = []
    for name in sorted(tables):
        table = tables[name]
        rows = excel[name]["rows"]
        by_id = {}
        if "多维表格记录ID" in excel[name]["columns"]:
            for row in rows:
                record_id = text(row["values"].get("多维表格记录ID"))
                require(record_id and record_id not in by_id, "Missing/duplicate materialized source ID")
                by_id[record_id] = row
            require(set(by_id) == set(table["records"]), "Base/Excel source ID set mismatch")
            evidence = "EXACT_RECORD_ID"
            duplicate_groups = 0
        else:
            fieldmap = table["metadata"]["fieldMap"]
            usable = [(fid, field) for fid, field in fieldmap.items()
                      if field.get("type") in (1, 2, 3, 5, 7, 13, 1001, 1002, 1005)
                      and field["name"] in excel[name]["columns"]
                      and (field.get("type") != 3 or field.get("property", {}).get("options"))]
            require(usable or not rows, "No comparable direct fields for auxiliary source table")
            # These two exports have explicit, unique business anchors but no
            # materialized record-ID column. Other original/materialized fields
            # remain in the package; do not infer identity from row ordering.
            anchor = {"账户资金": "账户编码", "授权商信息": "编号"}.get(name)
            identity_fields = [(fid, field) for fid, field in usable if field["name"] == anchor] if anchor else usable
            base_groups = defaultdict(list)
            excel_groups = defaultdict(list)
            for record_id, record in table["records"].items():
                meta = table["recordMeta"].get(record_id, {}).get("recMeta", {})
                key = tuple(match_key(plain_base_value(record.get(fid), field, meta)) for fid, field in identity_fields)
                base_groups[key].append(record_id)
            for row in rows:
                key = tuple(match_key(row["values"].get(field["name"])) for _, field in identity_fields)
                excel_groups[key].append(row)
            require(set(base_groups) == set(excel_groups), "Auxiliary Base/Excel direct field mismatch: " + name)
            duplicate_groups = 0
            for key, ids in base_groups.items():
                candidates = excel_groups[key]
                require(len(ids) == len(candidates), "Auxiliary duplicate group count mismatch")
                if len(ids) > 1:
                    require(len({canonical(candidate["values"]) for candidate in candidates}) == 1,
                            "Auxiliary identity ambiguous across different materialized values")
                    duplicate_groups += 1
                for record_id, row in zip(sorted(ids), sorted(candidates, key=lambda item: item["rowNumber"])):
                    by_id[record_id] = row
            evidence = "EXACT_UNIQUE_BUSINESS_ANCHOR" if anchor else "EXACT_DIRECT_FIELDS_AND_IDENTICAL_VALUE_DUPLICATE_GROUPS"
        table["excel"] = by_id
        field_differences = Counter()
        for record_id, materialized in by_id.items():
            for fid, field in table["metadata"]["fieldMap"].items():
                if field.get("type") not in (1, 2, 3, 5, 7, 13, 1001, 1002, 1005):
                    continue
                if field.get("type") == 3 and not field.get("property", {}).get("options"):
                    continue  # Option IDs without labels cannot be compared to displayed Excel labels.
                if field["name"] not in materialized["values"]:
                    continue
                meta = table["recordMeta"].get(record_id, {}).get("recMeta", {})
                original = plain_base_value(table["records"][record_id].get(fid), field, meta)
                displayed = materialized["values"].get(field["name"])
                if match_key(original) != match_key(displayed):
                    field_differences[field["name"]] += 1
        audit.append({"tableId": table["id"], "tableName": name, "records": len(by_id),
                      "matchEvidence": evidence, "identicalDuplicateValueGroups": duplicate_groups,
                      "originalVersusMaterializedDirectFieldDifferenceCounts": dict(field_differences),
                      "differencePolicy": "Both original and materialized values are retained; no source field is overwritten."})
    return audit


def person_labels(tables):
    names = defaultdict(set)
    for table in tables.values():
        usermap = table["metadata"].get("userMap", {})
        for record in table["records"].values():
            for cell in record.values():
                value = cell.get("value") if isinstance(cell, dict) else None
                for person in value.get("users", []) if isinstance(value, dict) else []:
                    identifier = str(person.get("userId", ""))
                    if identifier:
                        name = text(person.get("name") or usermap.get(identifier, {}).get("name") or person.get("enName"))
                        if name:
                            names[identifier].add(name)
    preferred = {identifier: sorted(values)[0] for identifier, values in names.items()}
    reverse = defaultdict(set)
    for identifier, name in preferred.items():
        reverse[name].add(identifier)
    labels = {}
    for identifier, name in preferred.items():
        labels[identifier] = (name + "（历史 " + hashlib.sha256(identifier.encode()).hexdigest()[:8] + "）"
                              if len(reverse[name]) > 1 else name)
    require(len(set(labels.values())) == len(labels), "Historical owner labels collided")
    return labels, sum(len(ids) > 1 for ids in reverse.values())


def people(table, record_id, field_name):
    field_id = next((fid for fid, definition in table["metadata"]["fieldMap"].items()
                     if definition["name"] == field_name), None)
    cell = table["records"][record_id].get(field_id)
    value = cell.get("value") if isinstance(cell, dict) else None
    return value.get("users", []) if isinstance(value, dict) else []


def owner_label(table, record_id, field_name, labels, fallback):
    persons = people(table, record_id, field_name)
    ids = [str(person.get("userId", "")) for person in persons if person.get("userId")]
    rendered = [labels.get(identifier) or "历史人员-" + hashlib.sha256(identifier.encode()).hexdigest()[:8]
                for identifier in ids]
    return " / ".join(rendered) if rendered else text(fallback), ids


def business_date(value):
    if value is None or value == "":
        return ""
    if isinstance(value, (datetime, date)):
        return value.strftime("%Y-%m-%d")
    result = text(value)
    match = re.match(r"^(\d{4})[-/.年](\d{1,2})[-/.月](\d{1,2})", result)
    if match:
        try:
            return date(*map(int, match.groups())).isoformat()
        except ValueError:
            return ""
    return ""


def prepare(args):
    base_id, base_numeric_id, tables, duplicate_segments = read_base(args.snapshot)
    excel = read_excel(args.xlsx)
    crosscheck = attach_excel(tables, excel)
    snapshot = load(args.target)
    state = snapshot.get("state", snapshot)
    require(state.get("revision") == args.expected_revision, "Target state revision changed")
    require(snapshot.get("database", "emiecrm_prod") == "emiecrm_prod", "Unexpected target database")
    customer_review = load(args.customer_reconciliation)
    product_review = load(args.product_reconciliation)
    require(customer_review["targetRevision"] == state["revision"], "Stale customer reconciliation")
    require(product_review["targetBusinessRevision"] == state["revision"], "Stale product reconciliation")
    cutoff = date.fromisoformat(args.cutoff_date).isoformat()
    require(args.all_history_included_in_opening, "Opening-balance coverage confirmation is required")
    base_sha = sha256(args.base)
    source = {"baseId": base_id, "baseToken": base_id, "baseNumericId": base_numeric_id,
              "sha256": base_sha, "xlsxSha256": sha256(args.xlsx), "cutoffDate": cutoff,
              "allHistoryIncludedInOpening": True, "historicalFundsIncludedInOpening": True}
    labels, homonym_groups = person_labels(tables)
    raw_target_ids = {}

    def legacy(table, record_id, **extra):
        return {"system": SYSTEM, "baseId": base_id, "baseToken": base_id,
                "tableId": table["id"], "recordId": record_id, "id": record_id,
                "sourceSHA": base_sha, "sha256": base_sha, "cutoffDate": cutoff, **extra}

    customers_by_id = {row["id"]: row for row in state["customers"]}
    customer_ids_by_name = defaultdict(set)
    unresolved_customers = 0
    for candidate in customer_review["sourceCustomerCandidates"]:
        table = tables[candidate["sourceTable"]]
        record_id = candidate["sourceRecordId"]
        target_id = candidate.get("targetCustomerId")
        if target_id and target_id in customers_by_id:
            name = text(table["excel"][record_id]["values"].get("客户名称"))
            if name:
                customer_ids_by_name[name].add(target_id)
            raw_target_ids[(table["id"], record_id)] = target_id
        else:
            unresolved_customers += 1

    target_skus = defaultdict(list)
    for product in state["products"]:
        if product.get("source") == "jushuitan" and product.get("jstEnvironment") == "production" and product.get("jstSku"):
            target_skus[text(product["jstSku"])].append(product)
    source_products = tables["亿觅产品"]
    code_products = defaultdict(list)
    source_product_info = {}
    products = []
    product_match_counts = Counter()
    for record_id in sorted(source_products["records"]):
        values = source_products["excel"][record_id]["values"]
        code, name, model, sku = [text(values.get(key)) for key in ("产品长代码", "产品名称", "规格型号", "商品编码")]
        matches = target_skus.get(sku, []) if sku else []
        target = matches[0] if len(matches) == 1 else None
        product_id = target["id"] if target else "history-product-" + record_id
        source_product_info[record_id] = {"id": product_id, "code": code, "name": name, "model": model,
                                          "sku": sku, "target": target}
        if code:
            code_products[code].append(record_id)
        raw_target_ids[(source_products["id"], record_id)] = product_id
        product_match_counts["reusedJstSku" if target else "newHistoryCatalog"] += 1
        if not target:
            products.append({"id": product_id, "source": SYSTEM, "historicalOnly": True, "enabled": False,
                             "code": code, "name": name, "model": model, "unit": text(values.get("单位")),
                             "category": text(values.get("产品类型")), "legacySource": legacy(source_products, record_id)})

    lines_by_number = defaultdict(list)
    fallback_products = {}
    line_table = tables["订单产品明细"]
    line_issue_counts = Counter()
    for record_id in sorted(line_table["records"]):
        row = line_table["excel"][record_id]["values"]
        number = text(row.get("订单编号"))
        code, name, model, sku = [text(row.get(key)) for key in ("产品长代码", "产品名称", "规格型号", "商品编码")]
        candidates = code_products.get(code, []) if code else []
        if len(candidates) > 1:
            candidates = [key for key in candidates if source_product_info[key]["name"] == name
                          and source_product_info[key]["model"] == model]
        selected = source_product_info[candidates[0]] if len(candidates) == 1 else None
        verified = bool(selected and selected["target"] and sku and selected["sku"] == sku
                        and text(selected["target"].get("jstSku")) == sku and selected["target"].get("enabled"))
        if selected and (not selected["target"] or verified):
            product_id = selected["id"]
        else:
            key = (code, name, model)
            product_id = "history-product-fallback-" + hashlib.sha256(canonical(list(key)).encode()).hexdigest()[:24]
            if key not in fallback_products:
                fallback_products[key] = {"id": product_id, "source": SYSTEM, "historicalOnly": True, "enabled": False,
                                          "code": code, "name": name, "model": model,
                                          "legacySource": {"system": SYSTEM, "baseId": base_id, "baseToken": base_id,
                                                           "sourceSHA": base_sha, "cutoffDate": cutoff,
                                                           "fallbackIdentity": list(key)}}
        qty, price, subtotal = [amount(row.get(key)) for key in ("数量", "销售价", "小计")]
        issue_codes = set()
        if not verified:
            issue_codes.add("productUnverified")
        if not name or qty is None or price is None or qty <= 0 or qty > Decimal("1000000000") or price < 0:
            issue_codes.add("invalidLines")
        if (qty is not None and scale(qty) > 6) or (price is not None and scale(price) > 2):
            issue_codes.update(("invalidLines", "precision"))
        if subtotal is not None and scale(subtotal) > 2:
            issue_codes.add("precision")
        if qty is not None and price is not None and subtotal is not None and cents(qty * price) != cents(subtotal):
            issue_codes.add("invalidLines")
        # Base/hash/cutoff provenance is inherited from the containing order.
        # The complete original line remains in records; avoid repeating long
        # provenance strings in every native item and every policy baseline.
        line = {"product": product_id, "name": name, "model": model, "sku": sku, "code": code,
                "qty": qty, "price": price, "total": subtotal,
                "legacySource": {"tableId": line_table["id"], "recordId": record_id,
                                 "sourceCatalogRecordId": candidates[0] if len(candidates) == 1 else None,
                                 "productIdentityVerified": verified, "costSnapshotKnown": False}}
        lines_by_number[number].append((record_id, line, issue_codes))
        line_issue_counts.update(issue_codes)
    products.extend(fallback_products[key] for key in sorted(fallback_products))

    possible_duplicates = {row["sourceRecordId"] for row in product_review["possibleCustomerAmountCandidates"]}
    order_table = tables["销售订单信息"]
    orders = []
    policies = []
    by_number = {}
    order_issue_counts = Counter()
    for record_id in sorted(order_table["records"]):
        row = order_table["excel"][record_id]["values"]
        number = text(row.get("订单编号"))
        if not number:
            continue
        require(number not in by_number, "Duplicate business order number")
        original_total, original_paid = amount(row.get("订单金额")), amount(row.get("收款金额"))
        total, paid = cents(original_total), cents(original_paid)
        customer_name = text(row.get("客户名称"))
        customer_ids = customer_ids_by_name.get(customer_name, set())
        customer_id = next(iter(customer_ids)) if len(customer_ids) == 1 else ""
        owner, owner_ids = owner_label(order_table, record_id, "签单人 (人员 )", labels, row.get("签单人 (人员 )"))
        original_type = text(row.get("订单类型"))
        created = business_date(row.get("日期"))
        selected_lines = lines_by_number.get(number, [])
        issues = set()
        if record_id in possible_duplicates:
            issues.add("possibleDuplicate")
        if not customer_id:
            issues.add("customerUnverified")
        if not owner or len(owner_ids) > 1:
            issues.add("ownerUnverified")
        if not created:
            issues.add("businessDateMissing")
        if original_type not in ("销售订单", "预收款订单", "海外提货单"):
            issues.add("orderTypeUnverified")
        if total is None or paid is None or total < 0 or paid < 0:
            issues.add("invalidAmounts")
        if total is not None and paid is not None and paid > total:
            issues.add("overpayment")
        if any(value is not None and scale(value) > 2 for value in (original_total, original_paid)):
            issues.add("precision")
        if not selected_lines and original_type != "预收款订单":
            issues.add("invalidLines")
        for _, _, codes in selected_lines:
            issues.update(codes)
        if total is not None and original_type != "预收款订单" and all(line["total"] is not None for _, line, _ in selected_lines):
            if cents(sum((line["total"] for _, line, _ in selected_lines), Decimal(0))) != total:
                issues.add("invalidLines")
        issue_list = sorted(issues)
        order_id = "history-order-" + record_id
        order = {"id": order_id, "orderNumber": number, "type": original_type, "status": "草稿",
                 "owner": owner, "customer": customer_name, "customerId": customer_id,
                 "created": created, "updated": text(row.get("更新时间")), "note": text(row.get("备注")),
                 "total": total, "paid": paid, "method": text(row.get("结算类型")),
                 "items": [line for _, line, _ in selected_lines], "attachments": [],
                 "legacySource": legacy(order_table, record_id, originalCreatedAt=text(row.get("创建时间")),
                                        originalBusinessDate=row.get("日期"), originalTotal=original_total,
                                        paidBaseline=paid, originalPaid=original_paid, sourcePersonIds=owner_ids,
                                        accountBindingVerified=False, issues=issue_list,
                                        reportingExcluded="possibleDuplicate" in issues,
                                        historicalFundsIncludedInOpening=True, approvalEvidenceMissing=True,
                                        shipmentVerified=False)}
        policy = {"baseline": order, "baselinePaid": paid, "issues": issue_list,
                  "approvalReady": not issues, "shipmentVerified": False,
                  "independentOrderConfirmed": False, "historicalFundsIncludedInOpening": True,
                  "approvalEvidenceMissing": True, "cutoffDate": cutoff}
        policies.append({"orderId": order_id, "payload": policy})
        orders.append(order)
        by_number[number] = order
        raw_target_ids[(order_table["id"], record_id)] = order_id
        for line_record_id, _, _ in selected_lines:
            raw_target_ids[(line_table["id"], line_record_id)] = order_id
        order_issue_counts.update(issues)
    require(len(orders) == 3789, "Unexpected projected business order count")

    receipts = []
    receipt_issue_counts = Counter()
    receipt_table = tables["订单收款明细"]
    for record_id in sorted(receipt_table["records"]):
        row = receipt_table["excel"][record_id]["values"]
        number = text(row.get("订单编号"))
        order = by_number.get(number)
        issues = []
        receipt_amount = amount(row.get("收款金额"))
        if not order:
            issues.append("orderUnmatched")
        if receipt_amount is None:
            issues.append("amountMissing")
        if order and text(row.get("客户名称")) != order["customer"]:
            issues.append("receiptCustomerMismatch")
        received_on = business_date(row.get("收款日期"))
        if row.get("收款日期") and not received_on:
            issues.append("receivedOnUnparsed")
        owner, owner_ids = owner_label(receipt_table, record_id, "签单人", labels, row.get("签单人"))
        receipt_id = "history-receipt-" + record_id
        receipt = {"id": receipt_id, "orderId": order["id"] if order else None, "orderNumber": number,
                   "customer": text(row.get("客户名称")), "customerId": order["customerId"] if order else "",
                   "owner": owner, "type": "历史收款", "method": text(row.get("收款方式")),
                   "amount": receipt_amount, "receivedOn": received_on, "time": text(row.get("创建时间")),
                   "legacySource": legacy(receipt_table, record_id, sourcePersonIds=owner_ids,
                                          originalReceivedOn=row.get("收款日期"), issues=issues,
                                          postingEffect="NONE_ALREADY_INCLUDED_IN_OPENING",
                                          historicalFundsIncludedInOpening=True)}
        receipts.append(receipt)
        raw_target_ids[(receipt_table["id"], record_id)] = receipt_id
        receipt_issue_counts.update(issues)

    targets = []
    target_table = tables["销售业绩目标"]
    target_keys = set()
    for record_id in sorted(target_table["records"]):
        row = target_table["excel"][record_id]["values"]
        day = business_date(row.get("日期"))
        owner, owner_ids = owner_label(target_table, record_id, "销售人员", labels, row.get("销售人员"))
        target_amount = amount(row.get("本月目标"))
        if not day or not owner or target_amount is None or target_amount < 0 or scale(target_amount) > 2:
            continue
        key = (day[:7], owner)
        require(key not in target_keys, "Duplicate month/historical owner target")
        target_keys.add(key)
        targets.append({"month": day[:7], "owner": owner, "amount": target_amount,
                        "sourceRecordId": record_id,
                        "legacySource": legacy(target_table, record_id, sourcePersonIds=owner_ids,
                                               accountBindingVerified=False, departmentBindingVerified=False)})
        raw_target_ids[(target_table["id"], record_id)] = "history-target-" + record_id
    require(len(targets) == 159, "Unexpected valid historical target count")

    records = []
    table_metadata = []
    for table in sorted(tables.values(), key=lambda item: item["id"]):
        table_metadata.append({"baseId": base_id, "tableId": table["id"], "tableName": table["name"],
                               "metadata": table["metadata"], "excelColumns": excel[table["name"]]["columns"]})
        for record_id in sorted(table["records"]):
            materialized = table["excel"][record_id]
            records.append({"id": str(uuid.uuid5(uuid.NAMESPACE_URL, "feishu://" + base_id + "/" + table["id"] + "/" + record_id)),
                            "baseId": base_id, "tableId": table["id"], "recordId": record_id,
                            "kind": table["name"], "tableName": table["name"],
                            "targetId": raw_target_ids.get((table["id"], record_id)),
                            "payload": {"columns": excel[table["name"]]["columns"],
                                        "values": materialized["values"],
                                        "originalRecord": table["records"][record_id],
                                        "recordMeta": table["recordMeta"].get(record_id),
                                        "materializedExcel": {"rowNumber": materialized["rowNumber"],
                                                              "numericLexemes": materialized["numericLexemes"]}}})
    require(len(records) == 28312 and len({row["id"] for row in records}) == 28312, "Archive coverage/ID failure")
    package = {"version": 1, "source": source, "expectedRevision": state["revision"],
               "target": {"database": "emiecrm_prod", "expectedRevision": state["revision"]},
               "tableMetadata": table_metadata, "records": records,
               "projections": {"customers": [], "products": products, "orders": orders,
                               "receipts": receipts, "targets": targets, "orderPolicies": policies}}
    report = {"phase": "PREPARED_LOCAL_ONLY_NOT_IMPORTED", "version": 1, "source": source,
              "target": package["target"], "sourceArchiveCounts": EXPECTED_COUNTS,
              "archiveRecordCount": len(records), "deduplicatedRepeatedSegmentRecords": duplicate_segments,
              "baseExcelCrosschecks": crosscheck,
              "projectionCounts": {key: len(value) for key, value in package["projections"].items()},
              "catalogProductDecisions": dict(product_match_counts), "fallbackProductCount": len(fallback_products),
              "customersUnchanged": len(state["customers"]), "customerRowsNotResolvedToExistingAccount": unresolved_customers,
              "orderIssueCounts": dict(order_issue_counts), "lineIssueCounts": dict(line_issue_counts),
              "receiptIssueCounts": dict(receipt_issue_counts),
              "approvalReadyOrderCount": sum(policy["payload"]["approvalReady"] for policy in policies),
              "shipmentVerifiedOrderCount": 0, "possibleDuplicateCandidatePairs": len(product_review["possibleCustomerAmountCandidates"]),
              "possibleDuplicateDistinctSourceOrders": len(possible_duplicates),
              "historicalPersonLabelCount": len(labels), "homonymSourceIdGroupsDisambiguated": homonym_groups,
              "pendingHistoricalTargetRows": len(target_table["records"]) - len(targets),
              "receiptPostingEffects": "NONE_ALREADY_INCLUDED_IN_OPENING",
              "existingNativeReceiptCountUnchanged": len(snapshot.get("receipts", [])),
              "targetsAccountOrDepartmentBindingsCreated": 0,
              "precisionPolicy": "Exact source numbers in raw/receipts/line qty/price; native order total/paid rounded once HALF_UP to cents, with original fields retained and precision issues marked.",
              "lookupCostPolicy": "No current lookup cost is written as a historical line costSnapshot.",
              "inputSha256": {"snapshot": sha256(args.snapshot), "target": sha256(args.target),
                              "customerReconciliation": sha256(args.customer_reconciliation),
                              "productReconciliation": sha256(args.product_reconciliation)}}
    merged_state = {**state, "products": state["products"] + products,
                    "orders": state["orders"] + orders, "revision": state["revision"] + 1}
    report["byteEstimates"] = {
        "records": sum(len(chunk.encode()) for chunk in json_chunks(records)),
        "tableMetadata": sum(len(chunk.encode()) for chunk in json_chunks(table_metadata)),
        "projections": {key: sum(len(chunk.encode()) for chunk in json_chunks(value))
                        for key, value in package["projections"].items()},
        "mergedNativeState": sum(len(chunk.encode()) for chunk in json_chunks(merged_state)),
    }
    return package, report


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--base", required=True, help="Original .base export (hash only)")
    parser.add_argument("--snapshot", required=True, help="Decoded Base snapshot JSON")
    parser.add_argument("--xlsx", required=True, help="Typed materialized Excel export")
    parser.add_argument("--target", required=True, help="Private read-only target DB JSON snapshot")
    parser.add_argument("--customer-reconciliation", required=True)
    parser.add_argument("--product-reconciliation", required=True)
    parser.add_argument("--cutoff-date", required=True)
    parser.add_argument("--expected-revision", required=True, type=int)
    parser.add_argument("--all-history-included-in-opening", action="store_true")
    parser.add_argument("--out", required=True, help="New private output; refuses overwriting")
    parser.add_argument("--report", required=True, help="New private report; refuses overwriting")
    args = parser.parse_args()
    package, report = prepare(args)
    report["preparedPackage"] = write_private(args.out, package)
    report_file = write_private(args.report, report)
    print(json.dumps({"phase": report["phase"], "preparedPackage": report["preparedPackage"],
                      "report": report_file, "archiveRecordCount": report["archiveRecordCount"],
                      "projectionCounts": report["projectionCounts"], "orderIssueCounts": report["orderIssueCounts"],
                      "approvalReadyOrderCount": report["approvalReadyOrderCount"]}, ensure_ascii=False))


if __name__ == "__main__":
    main()
