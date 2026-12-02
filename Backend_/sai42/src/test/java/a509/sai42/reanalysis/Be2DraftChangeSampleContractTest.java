package a509.sai42.reanalysis;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import java.io.IOException;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

import org.junit.jupiter.api.Test;

import a509.sai42.notice.query.NoticeDraftChangeAdapter;
import a509.sai42.notice.query.NoticeDraftChangeService;
import a509.sai42.reanalysis.api.NoticeDraftChangeSource.Comparison;
import a509.sai42.reanalysis.service.NoticeDraftImpactPolicy;
import a509.sai42.reanalysis.service.NoticeDraftImpactPolicy.Impact;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * BE2 11-07 정정 비교 표본(실제 BE2 코드 실행값, 최종화 직전·직후)을 BE2 어댑터와 BE3 판정 규칙에 재생한다.
 * 서비스 응답을 실제 {@link NoticeDraftChangeAdapter}에 넣어 포트 응답 표본과 같은지 보고, 그 포트 응답을 BE3가 판정한다.
 */
class Be2DraftChangeSampleContractTest {
	private final JsonMapper json = new JsonMapper();
	private final NoticeDraftImpactPolicy policy = new NoticeDraftImpactPolicy();

	private JsonNode sample(String filename) throws IOException {
		try (var stream = Objects.requireNonNull(getClass().getResourceAsStream("/contracts/be2-draft-change/" + filename))) {
			return json.readTree(stream);
		}
	}

	private static UUID id(JsonNode ids, String key) {
		return UUID.fromString(ids.get(key).asString());
	}

	// BE2 서비스 응답 표본 → 실제 어댑터 → 포트 응답. 포트 표본과 같아야 한다
	private Comparison replay(JsonNode sample, String scope) {
		var changes = json.treeToValue(sample.get(scope + ".service"), NoticeDraftChangeService.DraftChanges.class);
		var service = mock(NoticeDraftChangeService.class);
		when(service.draftChanges(changes.noticeId())).thenReturn(changes);
		var actual = new NoticeDraftChangeAdapter(service, json).compare(changes.noticeId());
		assertEquals(json.treeToValue(sample.get(scope + ".port"), Comparison.class), actual, scope + " port sample");
		return actual;
	}

	@Test void beforeFinalizeNoticeAndUnitKeepThePublicationAndSignalTheSameInputChanges() throws IOException {
		var sample = sample("1_before_finalize.json");
		var ids = sample.get("ids");
		var noticeV1 = id(ids, "noticeV1");
		var unitV1 = id(ids, "unitV1(parent=noticeV1)");
		var draft = id(ids, "noticeV2(DRAFT→FINALIZED)");

		var notice = replay(sample, "notice");
		var unit = replay(sample, "unit");
		assertEquals(noticeV1, notice.publishedVersionId());
		assertEquals(unitV1, unit.publishedVersionId());
		assertEquals(draft, notice.draftVersionId());
		assertEquals(draft, unit.draftVersionId());
		// 신청 단위의 실제 비교 기준은 부모 공고 003이다(BE2 서비스 표본에만 있는 값). BE3는 단위 003으로 대조한다
		assertEquals(noticeV1, id(sample.get("unit.service"), "comparedBaseVersionId"));

		// 공고명은 관심 범위 분류 입력이라 분석 입력 변경이다. 기관은 {code,name} 객체:
		// 수요 기관 코드 변경(B001→B002)은 입력 변경, 공고 기관 이름만 변경(조달청→조달청(본청))은 표시 전용이라 빠진다
		var noticeAgency = notice.fields().stream().filter(f -> f.itemId().equals("organization/NOTICE_AGENCY")).findFirst().orElseThrow();
		assertEquals(noticeAgency.before().get("code"), noticeAgency.after().get("code"));
		var expectedInputs = List.of("title", "amount/ESTIMATED_PRICE", "organization/DEMAND_AGENCY", "document:ntceSpecDocUrl1", "document:ntceSpecDocUrl2",
			"document:ntceSpecDocUrl3");
		for (var check : List.of(new Object[] {notice, noticeV1}, new Object[] {unit, unitV1})) {
			var assessment = policy.assess((Comparison)check[0], (UUID)check[1]);
			assertEquals(Impact.ANALYSIS_INPUT_CHANGED, assessment.impact());
			assertFalse(assessment.retractPublication());
			assertTrue(assessment.recordSignal());
			assertEquals(expectedInputs, assessment.inputChanges());
		}
	}

	@Test void afterFinalizeTheNewBaseHasNoDraftAndOldUnitPublicationsAreNotJudgedAgainstIt() throws IOException {
		var sample = sample("2_after_finalize.json");
		var ids = sample.get("ids");
		var noticeV2 = id(ids, "noticeV2(DRAFT→FINALIZED)");
		var unitV1 = id(ids, "unitV1(parent=noticeV1)");
		var unitV2 = id(ids, "unitV2(parent=noticeV2)");

		var notice = replay(sample, "notice");
		var unit = replay(sample, "unit");
		assertEquals(noticeV2, notice.publishedVersionId());
		assertEquals(unitV2, unit.publishedVersionId());
		assertEquals(noticeV2, id(sample.get("unit.service"), "comparedBaseVersionId"));

		assertEquals(Impact.NO_DRAFT, policy.assess(notice, noticeV2).impact());
		assertEquals(Impact.NO_DRAFT, policy.assess(unit, unitV2).impact());
		// 단위의 옛 버전(unitV1) 게시 분석은 새 기준(unitV2) 결과로 판정하지 않고 보류·관측한다
		var stale = policy.assess(unit, unitV1);
		assertEquals(Impact.UNDETERMINED, stale.impact());
		assertEquals("BASE_VERSION_MISMATCH", stale.reason());
		assertFalse(stale.retractPublication());
	}
}
