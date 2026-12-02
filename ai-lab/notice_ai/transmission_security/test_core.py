"""Synthetic-only offline tests. No network, run roots, real PII or model imports."""
import copy
import hashlib
import io
import json
import traceback
import unittest
from contextlib import redirect_stdout, redirect_stderr
from unittest.mock import MagicMock, patch

from notice_ai.transmission_security import (POLICY_VERSION, SecurityError, mask_text,
    protect_json, wire_bytes, build_view, restore_quote, safe_quote)

# These deliberately synthetic examples must never reach the fake HTTP body.
PHONE = "010-0000-0000"
MAIL = "synthetic.person@example.invalid"
IDENTITY = "900101-1234567"
FOREIGN = "900101-5234567"
CARD = "4111 1111 1111 1111"
ACCOUNT = "123-456-789012"


class Detection(unittest.TestCase):
    def test_identity_and_foreign(self):
        for value in (IDENTITY, FOREIGN, "9001011234567", "주민번호: 991399-1234567"):
            with self.subTest(value=value):
                result = mask_text(value)
                self.assertTrue(result.spans)
                self.assertNotIn(value, result.text)

    def test_phone_formats(self):
        for value in (PHONE, "01023456789", "010-0000-0000", "02-234-5678", "031.234.5678", "+82 10 2345 6789", "070-1234-5678", "０１０－２３４５－６７８９", "010\u200b-2345-6789", "010–2345–6789"):
            with self.subTest(value=value):
                self.assertTrue(mask_text(value).spans)

    def test_email_and_spaced_domain(self):
        for value in (MAIL, "first.last+test @ example . invalid", "person＠example.invalid"):
            self.assertTrue(mask_text(value).spans)

    def test_financial_context(self):
        for label, value in (("계좌", ACCOUNT), ("account", "12345678"), ("카드번호", CARD)):
            result = mask_text(label+": "+value)
            self.assertTrue(result.spans)
            self.assertNotIn(value, result.text)

    def test_uncertain_number_is_masked(self):
        result = mask_text("987654321098765")
        self.assertTrue(result.spans)
        self.assertEqual(result.spans[0].confidence, "UNCERTAIN")

    def test_business_dates_amounts_and_certificates_preserved(self):
        for value in ("사업자번호: 123-45-67890", "인증번호: 2026-123456", "인증서번호: GS-2026-001", "실적금액: 1,234,567,890원", "계약금액: 123456789012345원", "기간: 2026-01-01 ~ 2026-12-31"):
            with self.subTest(value=value):
                self.assertEqual(mask_text(value).text, value)

    def test_business_label_does_not_disable_strong_detector(self):
        for value in ("사업자번호: "+PHONE, "인증번호: "+IDENTITY, "인증번호: "+MAIL, "인증번호: "+CARD, "사업자번호: 987654321098765"):
            self.assertTrue(mask_text(value).spans)

    def test_determinism_and_idempotence(self):
        text = "전화 "+PHONE+" 이메일 "+MAIL
        self.assertEqual(mask_text(text), mask_text(text))
        self.assertEqual(mask_text(mask_text(text).text).text, mask_text(text).text)
        value = {"question": text, "items": [{"email": MAIL}]}
        self.assertEqual(wire_bytes(protect_json(value)), wire_bytes(protect_json(value)))
        self.assertNotEqual(hashlib.sha256(wire_bytes(value)).hexdigest(), hashlib.sha256(wire_bytes(protect_json(value))).hexdigest())

    def test_nested_keys_numbers_and_label_context(self):
        original = {"phone": 1023456789, "account": 12345678, "other": [{MAIL: PHONE}]}
        result = protect_json(original)
        self.assertNotIn(ACCOUNT, json.dumps(result))
        self.assertNotEqual(result["account"], original["account"])
        self.assertNotIn(MAIL, json.dumps(result))
        self.assertNotIn(PHONE, json.dumps(result))
        self.assertEqual(original["account"], 12345678)

    def test_reject_collision_secret_types_limits(self):
        for value in ({MAIL: 1, "second.person@example.invalid": 2}, {"x": object()}, {"x": float("nan")}, {"token": "token=private"}, {1: "a"}, {"x": "x"*200001}):
            with self.assertRaises(SecurityError):
                protect_json(value)

    def test_known_nondetection_is_explicit(self):
        # Name, address, spelled-out digits and short unlabelled account are
        # outside this policy; retain this fixture to avoid overclaiming.
        value = "홍길동 서울시 테스트로 전화 공일공 12345678"
        self.assertEqual(mask_text(value).text, value)


class Mapping(unittest.TestCase):
    def setUp(self):
        self.original = [{"blockId": "b2", "text": "앞🙂 "+PHONE+" 뒤 실적", "location": {"page": 1}},
                         {"blockId": "b1", "text": "금액 1,000원"}]
        self.before = copy.deepcopy(self.original)
        self.view = build_view(self.original)

    def tearDown(self):
        self.view.close()

    def restore(self, start, end, quote, **kw):
        return restore_quote(self.view, "b2", start, end, quote,
            expected_binding=self.view.binding_sha256, authorized=True, **kw)

    def test_original_order_immutable_and_copy(self):
        self.assertEqual(self.original, self.before)
        self.assertEqual([b["blockId"] for b in self.view.blocks], ["b2", "b1"])
        blocks = self.view.blocks; blocks[0]["text"] = "changed"
        self.assertNotEqual(self.view.blocks, blocks)
        self.original[0]["text"] = "caller mutation"
        self.assertEqual(self.view._original["b2"], self.before[0]["text"])

    def test_unchanged_range_after_marker(self):
        text = self.view.blocks[0]["text"]; start = text.index("실적")
        result = self.restore(start, start+2, "실적")
        expected = self.before[0]["text"].index("실적")
        self.assertEqual((result["start"], result["end"]), (expected, expected+2))

    def test_sensitive_value_denied_internal_quote_protected(self):
        text = self.view.blocks[0]["text"]
        with self.assertRaisesRegex(SecurityError, "SENSITIVE_VALUE"):
            self.restore(0, len(text), text)
        raw = self.restore(0, len(text), text, purpose="internal_evidence")
        self.assertEqual(raw["quote"], self.before[0]["text"])
        self.assertNotIn(PHONE, safe_quote(raw))

    def test_partial_marker_and_bad_quote_denied(self):
        text = self.view.blocks[0]["text"]; start = text.index("[PII:")
        with self.assertRaisesRegex(SecurityError, "AMBIGUOUS_RANGE"):
            self.restore(start+1, start+3, text[start+1:start+3], purpose="internal_evidence")
        with self.assertRaisesRegex(SecurityError, "QUOTE_MISMATCH"):
            self.restore(0, 2, "bogus")

    def test_auth_binding_bool_offsets_unknown_block(self):
        for args in (("b2", 0, 1, "앞", False, self.view.binding_sha256), ("b2", 0, 1, "앞", True, "old"), ("unknown", 0, 1, "앞", True, self.view.binding_sha256), ("b2", False, 1, "앞", True, self.view.binding_sha256)):
            bid, start, end, quote, auth, binding = args
            with self.assertRaises(SecurityError):
                restore_quote(self.view, bid, start, end, quote, authorized=auth, expected_binding=binding)

    def test_forged_marker_and_duplicate_block(self):
        with build_view([{"blockId": "x", "text": "[PII:PHONE]"}]) as view:
            with self.assertRaisesRegex(SecurityError, "AMBIGUOUS_MARKER"):
                restore_quote(view, "x", 0, 11, "[PII:PHONE]", authorized=True, expected_binding=view.binding_sha256)
        with self.assertRaises(SecurityError):
            build_view([self.original[0], self.original[0]])

    def test_close_policy_repr_no_map(self):
        self.assertNotIn(PHONE, repr(self.view))
        self.assertNotIn(PHONE, repr(mask_text(PHONE)))
        self.view.policy_version = "old"
        with self.assertRaises(SecurityError):
            self.view.blocks
        self.view.close()
        self.assertFalse(self.view._original)
        with self.assertRaises(SecurityError):
            self.view.blocks

    def test_multiple_spans_full_range_and_binding_determinism(self):
        blocks = [{"blockId": "x", "text": MAIL+" / "+PHONE+" / "+FOREIGN+" 끝"}]
        with build_view(blocks) as a, build_view(blocks) as b:
            self.assertEqual(a.binding_sha256, b.binding_sha256)
            text = a.blocks[0]["text"]
            r = restore_quote(a, "x", 0, len(text), text, purpose="internal_evidence", authorized=True, expected_binding=a.binding_sha256)
            self.assertEqual(r["quote"], blocks[0]["text"])


def envelope(text='{"text":"ok"}', **extra):
    return dict(status="completed", model=MODEL, usage={"input_tokens": 20, "output_tokens": 5},
                output=[{"type": "message", "content": [{"type": "output_text", "text": text}]}], **extra)


def response(body):
    result = MagicMock()
    result.__enter__.return_value.read.return_value = body if isinstance(body, bytes) else json.dumps(body).encode()
    return result

