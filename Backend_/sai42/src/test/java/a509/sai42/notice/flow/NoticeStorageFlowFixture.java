package a509.sai42.notice.flow;

import java.io.InputStream;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.springframework.jdbc.core.JdbcTemplate;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

import a509.sai42.common.entity.IdGenerator;
import a509.sai42.integration.procurement.notice.dto.ServiceNoticeItem;
import a509.sai42.notice.basic.NoticeBasicDataWriter;
import a509.sai42.notice.basic.NoticeBasicDataWriter.SourceRecord;
import a509.sai42.notice.quality.QualityState;
import a509.sai42.notice.version.CancellationJudgment;
import a509.sai42.notice.version.NoticeCancellationJudge;
import a509.sai42.notice.version.NoticeCanonicalJson;
import a509.sai42.notice.version.NoticeInputComponents;
import a509.sai42.notice.version.NoticeRevisionWriter;
import a509.sai42.notice.version.NoticeRevisionWriter.DraftOutcome;
import a509.sai42.notice.version.NoticeRevisionWriter.DraftRevision;
import a509.sai42.notice.version.ObservedServiceNotice;
import a509.sai42.notice.version.OpportunityRegistry;
import a509.sai42.notice.version.OpportunityRegistry.RegistrationOutcome;

/**
 * 공고 1건 저장 흐름(정상 판정 → 002 등록 → 003 DRAFT·015 초기 기록 → 024·025 기관·금액) 테스트용 조립.
 *
 * <p><b>수집기 연결이 아니다.</b> 실제 수집 루프({@code NoticeCollectionService})는 아직 003 생성·기관/금액 저장을 부르지 않는다.
 * 이 클래스는 기존 컴포넌트를 한 트랜잭션 안에서 차례로 부르는 테스트 조립일 뿐이다.</p>
 *
 * <p><b>003 입력 값은 테스트 전용</b>이다. {@code schema_version}·{@code structure_version}·{@code input_hash}·
 * {@code canonical_hash}·{@code canonical_payload}는 운영 계산 규칙(미확정, input_components_json ERD 반영 대기)이 아니라
 * "같은 원천이면 같은 값"이 되도록 공고번호·차수로 만든 표지 문자열이다.</p>
 */
final class NoticeStorageFlowFixture {

	static final String TEST_ONLY_SCHEMA_VERSION = "test-only.schema";
	static final String TEST_ONLY_STRUCTURE_VERSION = "test-only.structure";
	static final Instant OBSERVED_AT = Instant.parse("2026-11-04T03:00:00Z");

	private static final ObjectMapper MAPPER = new ObjectMapper();

	private NoticeStorageFlowFixture() {
	}

	/** 실호출 고정 자료 {@code service-notice-list-multiple.json} 첫 공고. 다른 테스트와 겹치지 않게 공고번호만 바꾼다. */
	static ServiceNoticeItem fixtureItem() throws Exception {
		JsonNode root;
		try (InputStream in = NoticeStorageFlowFixture.class.getResourceAsStream(
			"/procurement/notice/service-notice-list-multiple.json")) {
			root = MAPPER.readTree(in);
		}
		ObjectNode node = ((ObjectNode) root.at("/response/body/items/0")).deepCopy();
		node.put("bidNtceNo", "F26" + UUID.randomUUID().toString().replace("-", "").substring(0, 10).toUpperCase());
		return MAPPER.convertValue(node, ServiceNoticeItem.class);
	}

	/** 같은 공고의 다른 원천 차수(새 입력). */
	static ServiceNoticeItem withOrder(ServiceNoticeItem item, String order) {
		ObjectNode node = MAPPER.valueToTree(item);
		node.put("bidNtceOrd", order);
		return MAPPER.convertValue(node, ServiceNoticeItem.class);
	}

	/** 목록 호출 041 한 행(기관·금액 원천 위치가 가리킬 호출). */
	static UUID apiCall(JdbcTemplate jdbc) {
		UUID id = IdGenerator.newId();
		jdbc.update("""
			INSERT INTO api_call (id, source_system, service_name, operation_name, schema_version, adapter_version,
			                      mapping_version, policy_version, request_params_json, request_scope_json,
			                      requested_at, call_status, response_availability, response_metadata_json)
			VALUES (?, 'G2B', 'BidPublicInfoService', 'getBidPblancListInfoServc', 'v1', 'v1', 'v1', 'v1',
			        '{}'::jsonb, '{}'::jsonb, now(), 'IN_PROGRESS', 'NOT_STORED', '{}'::jsonb)
			""", id);
		return id;
	}

	/**
	 * 한 페이지 트랜잭션 안에서 부른다고 가정한 흐름. 정상 판정이 아니면 아무것도 쓰지 않는다.
	 *
	 * @return 정상 판정으로 등록까지 갔으면 각 단계 결과, 아니면 등록 거절 결과만
	 */
	static FlowResult run(OpportunityRegistry registry, NoticeRevisionWriter revisions, NoticeBasicDataWriter basicData,
		ServiceNoticeItem item, UUID apiCallId, int itemIndex) {
		ObservedServiceNotice notice = ObservedServiceNotice.from(item);
		CancellationJudgment judgment = NoticeCancellationJudge.judge(notice);
		RegistrationOutcome outcome = registry.register(judgment, OBSERVED_AT);
		if (!(outcome instanceof RegistrationOutcome.Registered registered)) {
			return new FlowResult(outcome, null, null);
		}
		UUID opportunityId = registered.registration().id();
		DraftOutcome draft = revisions.createDraftIfAbsent(testOnlyDraft(opportunityId, notice));
		NoticeBasicDataWriter.Result stored = basicData.write(draft.revisionId(), item, new SourceRecord(apiCallId, itemIndex));
		return new FlowResult(outcome, draft, stored);
	}

	private static DraftRevision testOnlyDraft(UUID opportunityId, ObservedServiceNotice notice) {
		ServiceNoticeItem item = notice.item();
		String marker = item.bidNtceNo() + "-" + notice.sourceNoticeOrder();
		NoticeInputComponents testOnlyInput = NoticeInputComponents.listItemOnly(TEST_ONLY_SCHEMA_VERSION,
			NoticeCanonicalJson.sha256Hex("test-only-input:" + marker));
		return new DraftRevision(opportunityId, notice.sourceNoticeOrder(), item.untyNtceNo(), item.srvceDivNm(),
			item.bidNtceNm(), null, testOnlyInput, TEST_ONLY_STRUCTURE_VERSION, "test-only-canonical:" + marker,
			Map.of("test_only", true), List.of(), QualityState.initialCollecting(), OBSERVED_AT);
	}

	record FlowResult(RegistrationOutcome registration, DraftOutcome draft, NoticeBasicDataWriter.Result basicData) {
	}
}
