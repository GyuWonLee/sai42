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
from notice_ai.chat.engine import generate, Evidence, Unsafe, MODEL
from notice_ai.chat.provider import GmsProvider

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

    def test_parse_input_key_is_an_opaque_identifier(self):
        # BE input key "PARSE:"+parse id; its hex can hold a 13-digit Luhn run (세종 2026-11-14 INPUT_OUTCOME_UNREQUESTED).
        from notice_ai.secure_boundary import tree
        from notice_ai.transmission_security.identifiers import OPAQUE
        key = "PARSE:prs-24765d2cfb6743099837782a13923d5f"
        self.assertTrue(OPAQUE.fullmatch(key))
        self.assertEqual(tree({"inputKey": key}), {"inputKey": key})
        self.assertFalse(OPAQUE.fullmatch("PARSE:prs-4111111111111111"))
        self.assertNotEqual(tree("PARSE: 4111111111111111"), "PARSE: 4111111111111111")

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


class ChatSecurity(unittest.TestCase):
    def setUp(self):
        self.provider = GmsProvider("https://gms.ssafy.io/gmsapi/api.openai.com/v1/responses", "synthetic-test-key", True)

    def test_all_user_surfaces_fake_wire_store_and_usage(self):
        tool = {"tool": "NOTICE_SEARCH", "status": "OK", "items": [{"id": "n1", "title": "계좌: "+ACCOUNT}]}
        evidence = Evidence("e1", "d1", "v1", MAIL+" "+FOREIGN, {})
        before = copy.deepcopy((tool, evidence))
        with patch("notice_ai.chat.provider.send_once", return_value=response(envelope())) as http:
            result = generate(self.provider, "질문 "+PHONE, [evidence], [{"role": "USER", "text": CARD}], tools=[tool])
        self.assertEqual(http.call_count, 1)
        data = http.call_args.args[0].data
        for value in (PHONE, MAIL, FOREIGN, CARD, ACCOUNT):
            self.assertNotIn(value.encode(), data)
        self.assertIs(json.loads(data)["store"], False)
        self.assertEqual(result["usage"], {"inputTokens": 20, "outputTokens": 5})
        self.assertEqual((tool, evidence), before)

    def test_engine_fake_also_protected_and_original_evidence_identity(self):
        fake = MagicMock(); fake.complete.return_value = {"text": "연락 "+MAIL, "evidenceIds": ["e1"]}; fake.last_usage = None
        source = Evidence("e1", "d1", "v1", "이메일 "+MAIL, {})
        result = generate(fake, PHONE, [source], [])
        self.assertNotIn(PHONE, fake.complete.call_args.kwargs["input"])
        self.assertNotIn(MAIL, result["text"])
        self.assertEqual(result["evidence"][0]["evidence_id"], "e1")

    def test_direct_provider_instructions_nested_numeric_input(self):
        with patch("notice_ai.chat.provider.send_once", return_value=response(envelope())) as http:
            self.provider.complete(model=MODEL, instructions=MAIL, input=json.dumps({"account": 12345678, "nested": [PHONE]}), max_output_tokens=1000)
        data = http.call_args.args[0].data
        for value in (MAIL, "12345678", PHONE):
            self.assertNotIn(value.encode(), data)

    def test_secret_and_masking_failure_zero_send(self):
        with patch("notice_ai.chat.provider.send_once") as http:
            with self.assertRaises(Unsafe):
                generate(self.provider, "api_key=synthetic", [], [])
            with patch("notice_ai.chat.engine.protect_json", side_effect=SecurityError("SECURITY_FAILURE")):
                with self.assertRaises(Unsafe):
                    generate(self.provider, "q", [], [])
        self.assertEqual(http.call_count, 0)

    def test_bad_output_tokens_and_input_size_zero_send(self):
        with patch("notice_ai.chat.provider.send_once") as http:
            for cap in (True, 0, -1, 2401):
                with self.assertRaises(ValueError):
                    self.provider.complete(model=MODEL, instructions="i", input="q", max_output_tokens=cap)
            with self.assertRaises(ValueError):
                self.provider.complete(model=MODEL, instructions="i", input="x"*33000, max_output_tokens=1000)
        self.assertEqual(http.call_count, 0)

    def test_network_exception_no_sensitive_context_or_logs(self):
        output = io.StringIO()
        with redirect_stdout(output), redirect_stderr(output), patch("notice_ai.chat.provider.send_once", side_effect=RuntimeError(MAIL)) as http:
            try:
                self.provider.complete(model=MODEL, instructions="i", input=PHONE, max_output_tokens=1000)
            except ValueError as exc:
                rendered = "".join(traceback.format_exception(exc))
                self.assertIsNone(exc.__context__)
            else:
                self.fail("error required")
        self.assertNotIn(MAIL, rendered+output.getvalue())
        self.assertNotIn(PHONE, rendered+output.getvalue())
        self.assertEqual(http.call_count, 1)

    def test_invalid_json_and_body_limit_safe_errors(self):
        for body in (MAIL.encode(), b"x"*128001, envelope(text=MAIL)):
            with patch("notice_ai.chat.provider.send_once", return_value=response(body)) as http:
                with self.assertRaises(ValueError) as caught:
                    self.provider.complete(model=MODEL, instructions="i", input="q", max_output_tokens=1000)
                self.assertNotIn(MAIL, str(caught.exception))
                self.assertIsNone(caught.exception.__context__)
                self.assertEqual(http.call_count, 1)

    def test_usage_survives_incomplete_and_output_parse_error(self):
        for body in (dict(envelope(), status="incomplete"), envelope(text="invalid")):
            with patch("notice_ai.chat.provider.send_once", return_value=response(body)):
                with self.assertRaises(ValueError):
                    self.provider.complete(model=MODEL, instructions="i", input="q", max_output_tokens=1000)
            self.assertEqual(self.provider.last_usage, {"inputTokens": 20, "outputTokens": 5})

    def test_usage_reset_between_calls(self):
        with patch("notice_ai.chat.provider.send_once", return_value=response(envelope())):
            self.provider.complete(model=MODEL, instructions="i", input="q", max_output_tokens=1000)
        with patch("notice_ai.chat.provider.send_once", side_effect=TimeoutError("synthetic")):
            with self.assertRaises(ValueError):
                self.provider.complete(model=MODEL, instructions="i", input="q", max_output_tokens=1000)
        self.assertIsNone(self.provider.last_usage)

    def test_protected_aggregate_input_limit(self):
        with patch("notice_ai.chat.provider.send_once") as http:
            with self.assertRaisesRegex(Unsafe, "INPUT_LIMIT"):
                generate(self.provider, "한"*4000, [Evidence("a", "b", "c", "한"*6000, {})], [])
        self.assertEqual(http.call_count, 0)


if __name__ == "__main__":
    unittest.main()


class MachineIdentifiers(unittest.TestCase):
    def test_parser_uuid_identifiers_survive_numeric_pii_false_positive(self):
        from .core import build_view, mask_text
        from .identifiers import OPAQUE
        from notice_ai import secure_boundary as boundary
        doc = "3d7ad963-3493-5d4c-9226-4263686360fc"
        bad_before_fix = doc + "-p2-ocr1"
        self.assertNotEqual(mask_text(bad_before_fix).text, bad_before_fix)
        for suffix in ("-p1-b1", "-p2-ocr1", "-section0-P0001", "-P0001"):
            bid = doc + suffix
            self.assertIsNotNone(OPAQUE.fullmatch(bid))
            with build_view([dict(blockId=bid, text="전화: 010-0000-0000")]) as view:
                self.assertEqual(view.blocks[0]['blockId'], bid)
                self.assertNotIn('010-0000-0000', view.blocks[0]['text'])
            value = {'blockId':bid, 'spanKey':bid+'@abcdef012345', bid:'reference'}
            self.assertEqual(boundary.tree(value), value)

    def test_raw_pii_and_identifier_lookalikes_still_rejected(self):
        from .core import build_view, SecurityError
        for bid in ('010-0000-0000-p1-b1', '전화: 010-0000-0000',
                    '3d7ad963-3493-5d4c-9226-4263686360fc-p2-ocr1 전화: 010-0000-0000'):
            with self.assertRaises(SecurityError):
                build_view([dict(blockId=bid,text='safe')])
