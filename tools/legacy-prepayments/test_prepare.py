"""Synthetic, offline tests. No migration data required."""

from decimal import Decimal
from hashlib import sha256
from io import BytesIO
import json
from pathlib import Path
from tempfile import TemporaryDirectory
import unittest
import zipfile

import prepare


def digest(data):
    return sha256(data).hexdigest()


class PrepareTest(unittest.TestCase):
    def test_sheet_uses_cell_coordinates_ignores_dimension_and_preserves_duplicate_columns(self):
        xml = """<worksheet xmlns="urn:sheet"><dimension ref="A1"/><sheetData>
        <row r="1"><c r="A1" t="inlineStr"><is><t>ID</t></is></c>
        <c r="B1" t="inlineStr"><is><t>规格型号</t></is></c>
        <c r="C1" t="inlineStr"><is><t>规格型号</t></is></c>
        <c r="D1" t="inlineStr"><is><t>数值</t></is></c></row>
        <row r="2"><c r="A2" t="inlineStr"><is><t>9007199254740993</t></is></c>
        <c r="B2"/><c r="C2" t="inlineStr"><is><t xml:space="preserve"> 甲\n </t></is></c>
        <c r="D2"><v>0.1234567890123456789</v></c></row></sheetData>
        <dataValidations><dataValidation sqref="invalid"/></dataValidations></worksheet>"""

        def sheet(body):
            buffer = BytesIO()
            with zipfile.ZipFile(buffer, "w") as archive:
                archive.writestr("xl/workbook.xml", '<workbook xmlns="urn:sheet"/>')
                archive.writestr("xl/worksheets/sheet1.xml", body)
            return buffer.getvalue()

        data = sheet(xml)
        columns, rows = prepare.spreadsheet(data, digest(data), 1)
        self.assertEqual(columns, ["ID", "规格型号", "规格型号", "数值"])
        self.assertEqual(rows, [["9007199254740993", None, " 甲\n ", Decimal("0.1234567890123456789")]])
        with self.assertRaises(ValueError):
            prepare.spreadsheet(data, "0" * 64, 1)
        shifted = sheet(xml.replace('r="B2"', 'r="A2"'))
        with self.assertRaises(ValueError):
            prepare.spreadsheet(shifted, digest(shifted), 1)

    def test_excel_beijing_second_precision(self):
        self.assertEqual(prepare.excel_seconds(Decimal("25569.33333333333")), 0)
        self.assertEqual(prepare.excel_seconds(Decimal("25570.33333333334")), 86400)
        with self.assertRaises(ValueError):
            prepare.excel_seconds(Decimal("25569.33334"))

    def test_item_preserves_source_and_rejects_wrong_owner_or_unexpected_product(self):
        columns = prepare.ITEM_COLUMNS
        values = ["id", "id", "a", Decimal("40000.01"), "b", Decimal("40001.01"), "number",
                  None, "owner", None, None, None, None, None, Decimal("0"), None]
        order = {"orderNumber": "number", "owner": "owner"}
        item = prepare.source_item(columns, values, order)
        self.assertEqual(item["recordId"], "id")
        self.assertEqual(item["sourceValues"], values)
        self.assertEqual(item["sourceColumns"].count("规格型号"), 2)
        self.assertEqual(item["total"], 0)
        self.assertTrue(all(item[k] is None for k in ("name", "model", "model2", "qty", "price")))
        for i in (6, 7, 8, 9, 10, 11, 12, 13, 14):
            altered = values.copy()
            altered[i] = "different"
            with self.assertRaises(ValueError):
                prepare.source_item(columns, altered, order)

    def test_exact_json_and_times(self):
        raw = {"note": " \t原文 \r\n\n　", "total": Decimal("9007199254740993.0500"),
               "recordId": "9999999999999999999", "method": None, "status": " 已批准 "}
        encoded = prepare.serialize(raw)
        self.assertIn(b'"total":9007199254740993.0500', encoded)
        self.assertEqual(json.loads(encoded, parse_float=Decimal), raw)
        self.assertEqual(prepare.timestamp(1680000000007), "2023-03-28T18:40:00.007+08:00")
        with self.assertRaises(ValueError):
            prepare.serialize({"total": 0.1})
        with self.assertRaises(ValueError):
            prepare.decode(encoded, "0" * 64)
        dup = b'{"orderNumber":"a","orderNumber":"b"}'
        with self.assertRaises(ValueError):
            prepare.decode(dup, digest(dup))

    def test_sanitizes_original_without_changing_input(self):
        raw = {"_id": 9007199254740993, "avatar": {"image": {"large": "https://example.test/a"}},
               "pics": [{"name": "test.png", "token": "temporary", "id": "1"}]}
        sanitized = prepare.original_record(raw)
        self.assertEqual(sanitized, {"_id": raw["_id"], "avatar": {"image": {}},
                                     "pics": [{"name": "test.png", "id": "1"}]})
        self.assertIn("token", raw["pics"][0])
        prepare.serialize(sanitized)
        for unsafe in (raw, {"other": "https://example.test/a"}, {"token": "temporary"}):
            with self.assertRaises(ValueError):
                prepare.serialize(unsafe)

    def test_zip_order_identity_content_and_type(self):
        with TemporaryDirectory() as tmp:
            root = Path(tmp)
            data = b"\xff\xd8\xffsynthetic"
            original = [{"id": k, "name": k + ".png", "size": len(data), "mime_type": "png"}
                        for k in ("b", "a")]
            ref = {"orderNumber": "N", "orderId": "1"}
            index = [dict(ref, attachmentIndex=i, file=o) for i, o in enumerate(original)]
            idx = prepare.serialize(index)
            (root / "attachment-source-index.json").write_bytes(idx)
            meta = {"sha256": digest(data), "size": len(data), "detectedType": "jpeg", "typeConfirmed": True}
            entries = [dict(ref, originalName=o["name"], expectedSize=len(data), fileId=o["id"],
                            relativePath=o["id"], status="success", file=meta) for o in reversed(original)]
            manifest = prepare.serialize({"entries": entries})
            path = root / "images.zip"
            with zipfile.ZipFile(path, "w") as archive:
                archive.writestr("manifest.json", manifest)
                for o in original:
                    archive.writestr(o["id"], data)
            report = {"zip": {"sha256": digest(path.read_bytes()), "memberCount": 3},
                      "sourceIndexSha256": digest(idx), "manifestSha256": digest(manifest)}
            row = {"recordId": "1", "orderNumber": "N", "attachments": []}
            result = prepare.read_pictures([(row, original)], root, report, path)
            self.assertEqual(result, {digest(data): data})
            self.assertEqual([a["name"] for a in row["attachments"]], ["b.png", "a.png"])
            self.assertTrue(all(a["type"] == "image/jpeg" for a in row["attachments"]))
            with self.assertRaises(ValueError):
                prepare.read_pictures([(row, original[::-1])], root, report, path)
            with self.assertRaises(ValueError):
                prepare.verify_picture(entries[0], original[1], data[:-1] + b"x")
            with self.assertRaises(ValueError):
                prepare.verify_picture(entries[0], original[0], data)

    def test_private_package_is_exclusive_and_verify_only_detects_corruption(self):
        with TemporaryDirectory() as tmp:
            target = Path(tmp) / "package"
            files = {digest(b"x"): b"x"}
            prepare.store(target, b"{}", files)
            prepare.store(target, b"{}", files, verify_only=True)
            with self.assertRaises(FileExistsError):
                prepare.store(target, b"other", files)
            manifest = target / "manifest.json"
            self.assertEqual(manifest.read_bytes(), b"{}")
            self.assertEqual(manifest.stat().st_mode & 0o777, 0o600)
            manifest.write_bytes(b"other")
            with self.assertRaises(ValueError):
                prepare.store(target, b"{}", files, verify_only=True)
            self.assertEqual(manifest.read_bytes(), b"other")


if __name__ == "__main__":
    unittest.main()
