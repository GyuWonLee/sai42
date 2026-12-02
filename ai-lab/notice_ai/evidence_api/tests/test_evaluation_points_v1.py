"""evaluation-points-1 (profile v5.7): rules that close unparsed EVALUATION ranges, and what they must never do."""
import copy
import unittest

from notice_ai.evaluation import parse_item
from notice_ai.evaluation_policy import analyze, point_table_scan
from notice_ai.evaluation_ranges import resolve
from notice_ai.evaluation_resolution import finalize_points, header_signal, prose_range, rating_range
from . import fixtures as F
from .test_postprocess import run


def item(text, key="V-1"):
    return dict(itemKey=key, documentId="doc", text=text, evidence=dict(spans=[dict(spanKey=f"{key}-s", blockId=f"{key}-b", quote=text)]))


def cell_item(cells, key="V-1"):
    """cells: (table, row, column, text); one span per cell, document order."""
    spans = [dict(spanKey=f"{key}-{i}", blockId=f"{key}-{i}", documentId="doc", quote=text,
                  location=dict(section="s0", table=table, row=row, column=column))
             for i, (table, row, column, text) in enumerate(cells)]
    return dict(itemKey=key, documentId="doc", evidence=dict(spans=spans))


def lines_item(*quotes, key="V-1"):
    spans = [dict(spanKey=f"{key}-{i}", blockId=f"{key}-{i}", quote=q) for i, q in enumerate(quotes)]
    return dict(itemKey=key, documentId="doc", text="\n".join(quotes), evidence=dict(spans=spans))


class ExplainedStatementsTest(unittest.TestCase):
    def scan(self, *texts, explained=True):
        return point_table_scan([dict(blockId=f"b{i}", text=t) for i, t in enumerate(texts)], procurement=True,
                                explained=explained)["status"]

    def test_policy_statements_cut_by_a_block_border_are_not_allocations(self):
        # The PDF split '5점을 감' and '점합니다' into two blocks; only the joined text shows a deduction.
        texts = ("종합점수(기술점수와 가격점수를 합산한 총점 100점 만점 기준)에서 5점을 감", "점합니다.")
        self.assertEqual(self.scan(*texts), "NO_POINT_TABLE_SIGNAL")
        self.assertEqual(self.scan(*texts, explained=False), "POTENTIAL_POINT_TABLE_OR_STATEMENT")

    def test_cut_offs_rank_gaps_and_cap_shares_are_policies_only_with_explained_scan(self):
        for text in ("제안서 평가결과 85점(100점 만점) 이상인 업체", "총점 85점이상을 적격입찰자로 선정", "평점 68점 미만시 부적격",
                     "입찰자의 순위 간 점수차는 3점입니다.", "순위간점수차(3점)보다 큰 경우", "90점 만점으로 환산하며",
                     "기술능력평가 분야 배점한도(90점)의 85% 이상인 자", "평가 점수가 100점 배점에 85점 이상인 업체"):
            with self.subTest(text=text):
                self.assertEqual(self.scan(text), "NO_POINT_TABLE_SIGNAL")
                self.assertEqual(self.scan(text, explained=False), "POTENTIAL_POINT_TABLE_OR_STATEMENT")

    def test_allocations_and_table_headers_keep_blocking(self):
        for text in ("기술능력 90점", "사업이해도 20점, 수행계획 30점", "85점 이상인 자. 기술능력 20점", "평가항목\n배점\n90",
                     "기술평가 85점 이상 사업이해도 5점"):
            with self.subTest(text=text):
                self.assertEqual(self.scan(text), "POTENTIAL_POINT_TABLE_OR_STATEMENT")

    def test_stage_totals_are_explained_only_when_consistent(self):
        self.assertEqual(self.scan("기술성평가(90점) + 가격평가(10점)"), "NO_POINT_TABLE_SIGNAL")
        self.assertEqual(self.scan("기술능력평가(90점) + 가격평가(10점) = 총 100점"), "NO_POINT_TABLE_SIGNAL")
        for text in ("기술평가(90점) + 가격평가(20점)", "기술평가 80점 ... 기술평가 90점", "기술평가(120점)"):
            with self.subTest(text=text):
                self.assertEqual(self.scan(text), "POTENTIAL_POINT_TABLE_OR_STATEMENT")

    def test_stage_totals_become_recorded_rules_only_in_v1(self):
        text = "마. 평가항목 및 배점 : 기술성평가(90점) + 가격평가(10점)"
        old = analyze(item(text), procurement=True)
        new = analyze(item(text), procurement=True, points_v1=True)
        self.assertEqual(old["rules"], [])
        self.assertEqual([(r["stage"], r["value"]) for r in new["rules"]], [("TECHNICAL", 90), ("PRICE", 10)])
        self.assertTrue(all("officialPoints" not in r and r["spanKeys"] == ["V-1-s"] for r in new["rules"]))
        self.assertFalse(new["officialPointsInferred"])


class ProseRangeTest(unittest.TestCase):
    def test_policy_prose_closes_with_a_reason_and_declared_stage_totals(self):
        text = "다. 종합평가는 기술평가(90점), 가격평가(10점)를 합산하며 기술평가 85점 이상인 자를 협상적격자로 한다."
        found = prose_range(item(text))
        self.assertEqual(found["kind"], "POLICY_PROSE")
        self.assertEqual(found["declaredStageTotals"], [{"stage": "TECHNICAL", "value": 90.0}, {"stage": "PRICE", "value": 10.0}])
        self.assertIsNotNone(prose_range(item("입찰보증금 납부 방법과 계약 체결 절차를 안내한다.")))

    def test_header_words_scores_and_unexplained_points_keep_the_range_open(self):
        for text in ("평가항목\n배점\n90", "구분\n(배점)\n10", "사업이해도 20점", "기술평가(90점), 가격평가(20점)",
                     "기술평가 90점 이상 사업이해도 5점", "평가요소\n비고"):
            with self.subTest(text=text):
                self.assertIsNone(prose_range(lines_item(*text.split("\n"))))
        self.assertIsNone(prose_range(dict(itemKey="V-1", text="", evidence=dict(spans=[]))))

    def test_a_score_cell_without_any_header_word_is_still_a_table(self):
        self.assertIsNone(prose_range(cell_item([(1, 0, 0, "경영상태"), (1, 0, 1, "10")])))
        self.assertIsNotNone(prose_range(cell_item([(1, 0, 0, "문의처"), (1, 0, 1, "02-123-4567")])))

    def test_a_heading_that_mentions_배점_is_not_a_header(self):
        self.assertFalse(header_signal(item("심사기준 및 배점 기준")["evidence"]["spans"]))
        for text in ("배점", "(배점)", "배점(점)", "배점(10점)", "배점 기준"):
            self.assertTrue(header_signal(item(text)["evidence"]["spans"]), text)


class RatingRangeTest(unittest.TestCase):
    def leaves(self, check="MATCH"):
        points = [dict(itemKey="main", candidates=[
            dict(role="ITEM", key="I0", label="기업의 경영상태", officialPoints=5),
            dict(role="ITEM", key="I1", label="유사사업 수행실적", officialPoints=10),
            dict(role="TOTAL", key="I2", label="합계", officialPoints=15)], checks=[dict(result=check)])]
        from notice_ai.evaluation_resolution import _leaves
        return _leaves(points)

    def test_scale_whose_title_names_a_checked_allocation_and_cap_closes(self):
        text = "【붙임 1】 경영상태 평가기준(배점 5점)\n신용평가등급\n평점\nAAA\n5점\nBB\n4점\n※ 미제출 시 0점 처리"
        found = rating_range(lines_item(*text.split("\n")), self.leaves())
        self.assertEqual(found["kind"], "SCORE_LOOKUP_TABLE")
        self.assertEqual([(t["criterion"], t["cap"], t["basisItemKey"]) for t in found["ties"]], [("경영상태", 5.0, "main")])

    def test_column_header_cap_must_be_a_checked_cap_too(self):
        text = "유사사업 수행실적 평가기준(배점 10점)\n세부 평가 방법 배점(10점)\n5억원 이상 10점\n5천만원 미만 2점"
        self.assertIsNotNone(rating_range(lines_item(*text.split("\n")), self.leaves()))
        self.assertIsNone(rating_range(lines_item(*text.replace("배점(10점)", "배점(20점)").split("\n")), self.leaves()))

    def test_scale_is_refused_when_it_could_be_an_allocation_or_is_not_tied(self):
        base = "경영상태 평가기준(배점 5점)\nAAA\n5점\nBB\n4점"
        cases = {"cap differs from every checked allocation": base.replace("배점 5점", "배점 6점"),
                 "a score above the cap": base + "\n6점",
                 "a total row": base + "\n합계\n9점",
                 "an untied declaration": base + "\n신규사업 평가기준(배점 3점)",
                 "no declaration": "AAA\n5점\nBB\n4점"}
        for name, text in cases.items():
            with self.subTest(name):
                self.assertIsNone(rating_range(lines_item(*text.split("\n")), self.leaves()))

    def test_allocations_of_a_table_whose_checks_do_not_match_are_never_a_basis(self):
        text = "경영상태 평가기준(배점 5점)\nAAA\n5점"
        self.assertEqual(self.leaves("MISMATCH"), [])
        self.assertIsNone(rating_range(lines_item(*text.split("\n")), self.leaves("MISMATCH")))


class MultiHeaderTableTest(unittest.TestCase):
    def fixture(self, nested=None, total="100점"):
        cells = [(1, 0, 0, "구분"), (1, 0, 2, "평가항목"), (1, 0, 4, "배점"),
                 (1, 1, 0, "기술\n평가\n(80점)"), (1, 1, 1, "정량\n평가\n(5점)"), (1, 1, 2, "경영 상태"), (1, 1, 4, "5"),
                 (2, 0, 0, "신용평가등급"), (2, 0, 3, "배점")]
        for row, score in enumerate(nested or ("5", "4.75", "4.5", "3.5"), start=1):
            cells += [(2, row, 0, f"등급{row}"), (2, row, 3, score)]
        cells += [(1, 2, 1, "정성\n평가\n(75점)"), (1, 2, 2, "사업 이해도"), (1, 2, 4, "15"),
                  (1, 3, 2, "수행 계획"), (1, 3, 4, "60"),
                  (1, 4, 0, "가격\n평가"), (1, 4, 1, "입찰가격평가"), (1, 4, 4, "20"),
                  (1, 5, 0, "계"), (1, 5, 4, total)]
        return cell_item(cells)

    def test_nested_rating_scale_is_ignored_and_never_adds_points(self):
        item = self.fixture()
        self.assertFalse(parse_item(item, True)["candidates"])  # v5.6: two header tables -> unsupported
        out = parse_item(item, True, points_v1=True)
        self.assertEqual(out["status"], "PARSED")
        self.assertEqual([c["officialPoints"] for c in out["candidates"] if c["role"] == "ITEM"], [5, 15, 60, 20])
        self.assertTrue(all(c["result"] == "MATCH" for c in out["checks"]))
        self.assertEqual(out["checks"][-1]["sum"], 100)
        nested = {s["spanKey"] for s in item["evidence"]["spans"] if s["location"]["table"] == 2}
        self.assertFalse(nested & {k for c in out["candidates"] for k in c["spanKeys"]})
        self.assertEqual(out["tableSelection"]["ignoredTables"], [dict(table=2, kind="SCORE_SCALE", scores=[5, 4.75, 4.5, 3.5])])

    def test_label_cell_ends_the_group_above_it(self):
        out = parse_item(self.fixture(), True, points_v1=True)
        price = next(c for c in out["candidates"] if c["officialPoints"] == 20)
        self.assertIsNone(price["parent"])  # the price row is not a child of 기술평가 or 정성평가
        tech = next(c for c in out["candidates"] if c["label"] == "기술 평가")
        self.assertEqual(tech["officialPoints"], 80)

    def test_other_header_table_that_is_not_a_descending_scale_keeps_the_range_unparsed(self):
        for nested in (("3.5", "4.5", "4.75", "5"), ("5", "5", "4"), ("9", "4"), ("5",)):
            with self.subTest(nested=nested):
                self.assertFalse(parse_item(self.fixture(nested), True, points_v1=True)["candidates"])

    def test_nested_scale_whose_best_score_is_no_allocation_is_not_ignored(self):
        self.assertFalse(parse_item(self.fixture(("7", "6", "5")), True, points_v1=True)["candidates"])

    def test_nested_table_with_a_total_row_is_not_a_scale(self):
        item = self.fixture()
        item["evidence"]["spans"].append(dict(spanKey="t", blockId="t", documentId="doc", quote="합계",
                                              location=dict(section="s0", table=2, row=9, column=0)))
        self.assertFalse(parse_item(item, True, points_v1=True)["candidates"])

    def test_two_checked_tables_are_ambiguous_and_mismatching_totals_stay_unparsed(self):
        second = [(3, 0, 0, "항목"), (3, 0, 1, "배점"), (3, 1, 0, "가"), (3, 1, 1, "30"), (3, 2, 0, "합계"), (3, 2, 1, "30")]
        item = self.fixture()
        item["evidence"]["spans"] += cell_item(second)["evidence"]["spans"]
        self.assertFalse(parse_item(item, True, points_v1=True)["candidates"])
        self.assertFalse(parse_item(self.fixture(total="101점"), True, points_v1=True)["candidates"])

    def test_total_row_first_is_checked_against_everything_below_it(self):
        cells = [(1, 0, 0, "평가부문"), (1, 0, 3, "배점"), (1, 1, 0, "합   계"), (1, 1, 3, "90"),
                 (1, 2, 0, "정량적\n(20)"), (1, 2, 1, "경영상태"), (1, 2, 3, "20"),
                 (1, 3, 0, "정성적\n(70)"), (1, 3, 1, "사업이해도"), (1, 3, 3, "70")]
        out = parse_item(cell_item(cells), True, points_v1=True)
        self.assertEqual(out["status"], "PARSED")
        self.assertEqual(out["candidates"][0]["role"], "TOTAL")
        self.assertEqual(out["checks"][-1], dict(total="I0", totalPoints=90, sumOf="GROUPS", sum=90, result="MATCH"))
        self.assertFalse(parse_item(cell_item(cells), True)["candidates"])  # v5.6 keeps its behaviour
        cells[-1] = (1, 3, 3, "60")
        self.assertFalse(parse_item(cell_item(cells), True, points_v1=True)["candidates"])


class LineTableVariantsTest(unittest.TestCase):
    def table(self, total="30"):
        return lines_item("구분\n백분율", "(배점)", "사업수행조직\n10\n정성", "일정계획\n- 일정의 타당성\n20", f"합 계\n{total}")

    def test_percent_header_needs_a_checked_total(self):
        out = parse_item(self.table(), True, points_v1=True)
        self.assertEqual(out["status"], "PARSED")
        self.assertEqual([(c["role"], c["officialPoints"]) for c in out["candidates"]], [("ITEM", 10), ("ITEM", 20), ("TOTAL", 30)])
        self.assertTrue(all(c["result"] == "MATCH" for c in out["checks"]))

    def test_percent_header_with_wrong_or_missing_total_is_not_parsed_and_old_profile_ignores_it(self):
        for item in (self.table("31"), lines_item("(배점)", "사업수행조직\n10", "일정계획\n20")):
            with self.subTest():
                out = parse_item(item, True, points_v1=True)
                self.assertEqual((out["status"], out["candidates"]), ("POINTS_TABLE_STRUCTURE_UNSUPPORTED", []))
        self.assertEqual(parse_item(self.table(), True)["status"], "POINTS_TABLE_NOT_FOUND")

    def test_subtotal_row_is_a_check_and_not_a_criterion(self):
        item = lines_item("배점", "일반현황\n5", "수행경험\n10", "소 계\n15", "가격평가\n10", "합 계\n25")
        out = parse_item(item, True, points_v1=True)
        self.assertEqual([c["label"] for c in out["candidates"]], ["일반현황", "수행경험", "가격평가", "합 계"])
        self.assertEqual(out["checks"][0], dict(subtotal="S0", subtotalPoints=15, sumOfItems=15, itemCount=2, result="MATCH"))
        self.assertTrue(all(c["result"] == "MATCH" for c in out["checks"]))
        old = parse_item(item, True)  # v5.6: the subtotal stays an item, the sum cannot match
        self.assertIn("소 계", [c["label"] for c in old["candidates"]])
        self.assertEqual(old["checks"][-1]["result"], "MISMATCH")
        wrong = parse_item(lines_item("배점", "일반현황\n5", "수행경험\n10", "소 계\n16", "가격평가\n10", "합 계\n25"), True, points_v1=True)
        self.assertEqual(wrong["checks"][0]["result"], "MISMATCH")


class ScoreScaleTableTest(unittest.TestCase):
    def fixture(self, columns):
        spans, cells = [], []
        for col, values in enumerate(columns):
            for row, value in enumerate(values):
                spans.append(dict(spanKey=f"t{len(spans)}", blockId=f"b{len(spans)}", documentId="doc", quote=value,
                                  location=dict(section="s", paragraph=len(spans), table=5, row=row, column=col)))
        main_span = dict(spanKey="m0", blockId="bm", documentId="doc", quote="배점표",
                         location=dict(section="s", paragraph=0, table=1, row=0, column=0))
        main = dict(itemKey="main", evidence=dict(spans=[main_span]))
        scale = dict(itemKey="scale", evidence=dict(spans=spans))
        candidates = [dict(role="ITEM", label="정성 항목", officialPoints=30, parent=None, spanKeys=["m0"]),
                      dict(role="ITEM", label="관리 항목", officialPoints=25, parent=None, spanKeys=["m0"]),
                      dict(role="TOTAL", label="합계", officialPoints=55, parent=None, spanKeys=["m0"])]
        points = [dict(itemKey="main", candidates=candidates, checks=[dict(result="MATCH")]),
                  dict(itemKey="scale", candidates=[], checks=[], sourcePolicy=dict(kind="UNRESOLVED", rules=[]))]
        return [main, scale], points

    def test_descending_columns_starting_at_checked_allocations_are_lookup_scales(self):
        items, points = self.fixture([["30", "27", "23", "19"], ["25", "23", "21", "18"]])
        self.assertEqual(resolve(copy.deepcopy(items), copy.deepcopy(points), relaxed=True), {"scale"})
        self.assertEqual(resolve(items, points), set())  # v5.6 never accepts a scale table without its header
        rule = points[1]["sourcePolicy"]["rules"]
        self.assertFalse(points[1]["candidates"])
        self.assertEqual(rule, [])

    def test_scale_resolution_records_the_rule_and_infers_no_points(self):
        items, points = self.fixture([["30", "27", "23"]])
        self.assertEqual(resolve(items, points, relaxed=True), {"scale"})
        rule = points[1]["sourcePolicy"]["rules"][0]
        self.assertEqual(rule["kind"], "SCORE_SCALE_TABLE")
        self.assertFalse(rule["officialPointsInferred"])
        self.assertFalse(points[1]["candidates"])
        self.assertEqual(points[0]["candidates"][0]["officialPoints"], 30)

    def test_anything_that_could_be_an_allocation_stays_unresolved(self):
        cases = {"ascending": [["23", "27", "30"]], "best score is no allocation": [["29", "27", "23"]],
                 "too few scores": [["30", "27"]], "a total row": [["30", "27", "23"], ["합계", "x", "y"]],
                 "not strictly descending": [["30", "30", "23"]], "a bare unrelated number": [["30", "27", "23"], ["5"]]}
        for name, columns in cases.items():
            with self.subTest(name):
                items, points = self.fixture(columns)
                self.assertEqual(resolve(items, points, relaxed=True), set())


class FinalizePointsTest(unittest.TestCase):
    def setUp(self):
        self.prose = item("협상적격자는 기술능력평가 점수가 85점 이상인 자로 하며 비방 시 5점을 감점한다.", "V-2")
        self.points = [dict(itemKey="V-2", candidates=[], checks=[], sourcePolicy=dict(kind="SCORING_POLICY", rules=[]))]
        self.blocks = [dict(blockId="b", text="협상적격자는 85점 이상인 자")]

    def node(self, status="POINTS_NOT_PARSED", parsed=()):
        return dict(status=status, parsedRanges=list(parsed), unparsedRanges=["V-2"], reviewRequired=True)

    def test_prose_range_is_closed_with_a_reason_and_without_points(self):
        node = self.node("PARSED", ["V-1"])
        finalize_points(node, self.points, {"V-2": self.prose}, None, {}, procurement=True)
        self.assertEqual((node["status"], node["unparsedRanges"]), ("PARSED", []))
        self.assertEqual(node["resolvedRanges"][0]["itemKey"], "V-2")
        self.assertEqual(node["resolvedRanges"][0]["kind"], "POLICY_PROSE")
        resolution = self.points[0]["resolution"]
        self.assertFalse(resolution["officialPointsInferred"])
        self.assertTrue(resolution["reviewRequired"])
        self.assertEqual(self.points[0]["candidates"], [])

    def test_no_parsed_range_needs_a_clean_full_source_for_absence(self):
        node = self.node()
        finalize_points(node, copy.deepcopy(self.points), {"V-2": self.prose}, self.blocks, {}, procurement=True)
        self.assertEqual((node["status"], node["reason"]), ("NOT_FOUND_IN_DOCUMENT", "NO_OFFICIAL_POINT_TABLE_IN_FULL_SOURCE"))
        self.assertEqual(node["sourceScan"]["signals"], [])
        for blocks in (None, self.blocks + [dict(blockId="c", text="기술능력 90점")], self.blocks + [dict(blockId="d", text="배점")]):
            node = self.node()
            finalize_points(node, copy.deepcopy(self.points), {"V-2": self.prose}, blocks, {}, procurement=True)
            self.assertEqual((node["status"], node["unparsedRanges"]), ("POINTS_NOT_PARSED", []))

    def test_a_range_that_is_no_policy_prose_stays_unparsed(self):
        node = self.node("PARSED", ["V-1"])
        table = lines_item("평가항목", "배점", "사업이해도", "20", key="V-2")
        finalize_points(node, self.points, {"V-2": table}, None, {}, procurement=True)
        self.assertEqual(node["unparsedRanges"], ["V-2"])
        self.assertNotIn("resolution", self.points[0])


class ProfileGateTest(unittest.TestCase):
    TEXT = "제안서 평가결과 기술능력평가 점수가 85점 이상인 자를 협상적격자로 선정하며 비방 시 5점을 감점한다."

    def final(self, profile, text=None, extra=""):
        from .test_contract_v3 import payload
        docs = F.parsed_documents()
        for block in docs[0]["blocks"]:
            if block["location"]["page"] == 3:
                block["text"] = text or self.TEXT
        docs[1]["blocks"][-1]["text"] += extra
        for doc in docs:
            F._finish(doc)
        raw = F.as_secure(F.request(profile=profile, docs=docs))
        raw["postprocessSchemaMajor"] = 3
        raw["extraction"]["schemaVersion"] = "notice-structure-0.2"
        first = run(raw)
        raw["stages"]["stage1"] = F.responded(F.STAGE1, first["nextModelRequest"]["requestSha256"])
        second = run(raw)
        data = payload(); data["nodes"][0].update(comparison=None, requiredValue=None, reviewRequired=True)
        raw["stages"]["stage2"] = F.responded(data, second["nextModelRequest"]["requestSha256"])
        return run(raw)

    def test_old_profile_keeps_the_hold_and_new_profile_records_why_it_is_released(self):
        old = self.final("v5.6")
        new = self.final("v5.7")
        self.assertEqual(old["derivedStatuses"]["EVALUATION_POINTS"]["status"], "POINTS_NOT_PARSED")
        self.assertNotIn("resolvedRanges", old["derivedStatuses"]["EVALUATION_POINTS"])
        self.assertNotIn("evaluationPointsVersion", old["versions"])
        node = new["derivedStatuses"]["EVALUATION_POINTS"]
        self.assertEqual((node["status"], node["unparsedRanges"]), ("NOT_FOUND_IN_DOCUMENT", []))
        self.assertEqual(new["versions"]["evaluationPointsVersion"], "evaluation-points-2")
        self.assertEqual([(r["kind"], r["ruleKinds"]) for r in node["resolvedRanges"]],
                         [("SOURCE_RULES", ["EVALUATION_SOURCE_POLICY"])])
        self.assertTrue(all(r["reason"] for r in node["resolvedRanges"]))
        self.assertTrue(all(not p["candidates"] for p in new["evaluationPoints"]))

    def test_an_unselected_allocation_anywhere_in_the_source_still_blocks_the_new_profile(self):
        for extra in ("기술능력 20점", "\n배점\n20"):
            with self.subTest(extra=extra):
                node = self.final("v5.7", extra=extra)["derivedStatuses"]["EVALUATION_POINTS"]
                self.assertEqual(node["status"], "POINTS_NOT_PARSED")

    def test_model_requests_are_identical_to_the_previous_profile(self):
        from .test_contract_v3 import request
        from notice_ai.evidence_api.prepare import prompt_spec
        requests = []
        for name in ("v5.6", "v5.7"):
            raw = request(); spec = prompt_spec(name)
            raw["extraction"].update({k: spec[k] for k in ("profile", "schemaVersion", "segmentationVersion")})
            for stage in ("stage1", "stage2"):
                raw["extraction"][stage + "PromptVersion"] = spec[stage]["promptVersion"]
            first = run(raw)
            raw["stages"]["stage1"] = F.responded(F.STAGE1, first["nextModelRequest"]["requestSha256"])
            second = run(raw)
            requests.append((first["nextModelRequest"]["request"], second["nextModelRequest"]["request"]))
        # The points rules are local only: stage1 is shared. Stage2 differs only by the eligibility-section
        # expansion that v5.7 also carries (test_v57_profile), never by evaluation-points changes.
        self.assertEqual(requests[0][0], requests[1][0])
        self.assertNotEqual(requests[0][1], requests[1][1])


if __name__ == "__main__":
    unittest.main()
