package a509.sai42.reanalysis;

import static org.junit.jupiter.api.Assertions.*;

import java.util.List;
import java.util.UUID;

import org.junit.jupiter.api.Test;

import a509.sai42.reanalysis.api.NoticeDraftChangeSource.Change;
import a509.sai42.reanalysis.api.NoticeDraftChangeSource.Comparison;
import a509.sai42.reanalysis.api.NoticeDraftChangeSource.DocumentChange;
import a509.sai42.reanalysis.api.NoticeDraftChangeSource.FieldChange;
import a509.sai42.reanalysis.service.NoticeDraftImpactPolicy;
import a509.sai42.reanalysis.service.NoticeDraftImpactPolicy.Impact;
import tools.jackson.databind.node.JsonNodeFactory;

/**
 * BE2 11-07 정정 비교 표본(최종화 직전·직후, 공고·신청 단위)을 BE3 판정 규칙에 재생한다. 값은 BE2 전달 문서의 사례 표와 같다.
 */
class NoticeDraftImpactPolicyTest {
	final NoticeDraftImpactPolicy policy = new NoticeDraftImpactPolicy();
	final UUID noticeV1 = UUID.randomUUID(), noticeV2 = UUID.randomUUID(), unitV1 = UUID.randomUUID(),
		unitV2 = UUID.randomUUID();

	static FieldChange field(String itemId, String label, String before, String after) {
		var json = JsonNodeFactory.instance;
		return new FieldChange(itemId, label, before == null ? null : json.textNode(before),
			after == null ? null : json.textNode(after));
	}

	// 최종화 직전: v1 기준 → DRAFT v2(제목·추정 가격, 규격서1 REPLACED·규격서2 REMOVED·규격서3 ADDED, 표준 공고서는 같음)
	Comparison beforeFinalize(UUID published) {
		return new Comparison(published, noticeV2,
			List.of(field("title", "공고명", "용역", "용역(정정)"), field("amount/ESTIMATED_PRICE", "추정 가격", "1000", "1200")),
			List.of(new DocumentChange(Change.REPLACED, "ntceSpecDocUrl1", "SPECIFICATION", "h-spec1", "h-spec1-new"),
				new DocumentChange(Change.REMOVED, "ntceSpecDocUrl2", "SPECIFICATION", "h-spec2", null),
				new DocumentChange(Change.ADDED, "ntceSpecDocUrl3", "SPECIFICATION", null, "h-spec3")),
			true);
	}

	@Test void beforeFinalizeKeepsTheNoticeAndUnitPublicationAndSignalsTheInputChange() {
		for (var published : List.of(noticeV1, unitV1)) {
			var assessment = policy.assess(beforeFinalize(published), published);
			assertEquals(Impact.ANALYSIS_INPUT_CHANGED, assessment.impact());
			assertFalse(assessment.retractPublication());
			assertTrue(assessment.recordSignal());
			// 공고명(관심 범위 분류 입력)·추정 가격과 첨부 세 건이 모두 입력 변경이다
			assertEquals(List.of("title", "amount/ESTIMATED_PRICE", "document:ntceSpecDocUrl1",
				"document:ntceSpecDocUrl2", "document:ntceSpecDocUrl3"), assessment.inputChanges());
		}
	}

	@Test void afterFinalizeTheNewBaseHasNoDraftForNoticeAndUnit() {
		for (var published : List.of(noticeV2, unitV2)) {
			var assessment = policy.assess(new Comparison(published, null, List.of(), List.of(), true), published);
			assertEquals(Impact.NO_DRAFT, assessment.impact());
			assertFalse(assessment.recordSignal());
		}
	}

	@Test void aPublicationOnTheOldUnitVersionIsNotJudgedAgainstTheNewBase() {
		// 최종화 직후 단위 조회는 unitV2 기준이다. unitV1 게시 분석을 이 결과로 판정하지 않고 보류·관측한다
		var assessment = policy.assess(new Comparison(unitV2, null, List.of(), List.of(), true), unitV1);
		assertEquals(Impact.UNDETERMINED, assessment.impact());
		assertEquals("BASE_VERSION_MISMATCH", assessment.reason());
		assertFalse(assessment.retractPublication());
	}

	static FieldChange agency(String itemId, String nameBefore, String codeBefore, String nameAfter, String codeAfter) {
		var json = JsonNodeFactory.instance;
		return new FieldChange(itemId, itemId, json.objectNode().put("code", codeBefore).put("name", nameBefore),
			json.objectNode().put("code", codeAfter).put("name", nameAfter));
	}

	@Test void linkOrAgencyNameOnlyIsDisplayButTitleAndAgencyCodeChangesAreInput() {
		// 기관 값은 BE2 11-07 합의 형식 {"code","name"}. 이름에 괄호가 있어도 코드로만 비교한다
		var display = policy.assess(new Comparison(noticeV1, noticeV2,
			List.of(field("link/NOTICE_DETAIL", "공고 원문 링크", "https://a", "https://b"),
				agency("organization/NOTICE_AGENCY", "조달청", "1230000", "조달청(서울지방청)", "1230000")),
			List.of(), true), noticeV1);
		assertEquals(Impact.DISPLAY_ONLY, display.impact());
		assertFalse(display.recordSignal());

		var input = policy.assess(new Comparison(noticeV1, noticeV2,
			List.of(field("title", "공고명", "용역", "용역(정정)"),
				agency("organization/DEMAND_AGENCY", "가기관", "111", "나기관", "222")), List.of(), true),
			noticeV1);
		assertEquals(Impact.ANALYSIS_INPUT_CHANGED, input.impact());
		assertEquals(List.of("title", "organization/DEMAND_AGENCY"), input.inputChanges());
	}

	@Test void agencyValuesStillInTheOldDisplayStringFormAreTreatedAsInputChanges() {
		// 객체 형식 전환 전의 "이름 (코드)" 문자열은 잘라서 해석하지 않고 보수적으로 입력 변경으로 본다
		var assessment = policy.assess(new Comparison(noticeV1, noticeV2,
			List.of(field("organization/NOTICE_AGENCY", "공고 기관", "조달청 (1230000)", "조달청 서울지방청 (1230000)")),
			List.of(), true), noticeV1);
		assertEquals(Impact.ANALYSIS_INPUT_CHANGED, assessment.impact());
	}

	@Test void unknownItemsAndSchedulesAreTreatedAsInputChanges() {
		var assessment = policy.assess(new Comparison(noticeV1, noticeV2,
			List.of(field("schedule/BID_CLOSE", "입찰 마감", "2026-11-20 10:00", "2026-11-27 10:00"),
				field("new/UNLISTED", "new/UNLISTED", "a", "b")), List.of(), true), noticeV1);
		assertEquals(Impact.ANALYSIS_INPUT_CHANGED, assessment.impact());
		assertEquals(List.of("schedule/BID_CLOSE", "new/UNLISTED"), assessment.inputChanges());
	}

	@Test void incomparableDocumentsHoldInsteadOfReportingNoChange() {
		var assessment = policy.assess(new Comparison(noticeV1, noticeV2, List.of(), List.of(), false), noticeV1);
		assertEquals(Impact.UNDETERMINED, assessment.impact());
		assertEquals("DOCUMENTS_NOT_COMPARABLE", assessment.reason());
		assertTrue(assessment.recordSignal());
	}

	@Test void aDraftDifferenceCanNeverBeEncodedAsARetraction() {
		assertThrows(IllegalArgumentException.class,
			() -> new NoticeDraftImpactPolicy.Assessment(Impact.ANALYSIS_INPUT_CHANGED, true, true, List.of(), "x"));
	}
}
