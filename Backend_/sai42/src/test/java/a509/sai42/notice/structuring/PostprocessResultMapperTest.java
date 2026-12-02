package a509.sai42.notice.structuring;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;

import a509.sai42.common.entity.IdGenerator;
import a509.sai42.notice.structuring.NoticeResultSetStore.Input;
import a509.sai42.notice.structuring.NoticeResultSetStore.ItemTable;
import a509.sai42.notice.structuring.NoticeResultSetStore.Outcome;
import a509.sai42.notice.structuring.NoticeResultSetStore.SetSpec;
import a509.sai42.support.IntegrationTest;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * 구조화 실행기 ③-1 응답 → R 행 변환. 계약 합성 예시(02-final)를 변환해 실제 R에 저장·봉인까지 해서 DB 칸·제약과 맞는지 본다.
 */
@IntegrationTest
class PostprocessResultMapperTest {

	private static final Instant T = Instant.parse("2026-11-09T01:00:00Z");

	@Autowired
	NoticeResultSetStore store;

	@Autowired
	JdbcTemplate jdbc;

	@Autowired
	JsonMapper json;

	@Test
	void 계약_이행_조건만_필수에서_빼고_나머지_자격_조건과_묶음은_필수로_둔다() {
		JsonNode response = json.readTree("""
			{"eligibilityTree":{"tree":{"rootId":"n1","nodes":[
			{"id":"n1","kind":"LOGICAL","op":"AND","children":["n2","n3","n4"]},
			{"id":"n2","kind":"CONDITION","condition":"업종 등록","ruleType":"PARTICIPATION_ELIGIBILITY"},
			{"id":"n3","kind":"CONDITION","condition":"하도급 승인","ruleType":"CONTRACT_PERFORMANCE_RESTRICTION"},
			{"id":"n4","kind":"CONDITION","condition":"알 수 없음"}]}}}
			""");
		Map<Object, Object> mandatory = new java.util.HashMap<>();
		PostprocessResultMapper.eligibilityRules(response, json).forEach(r -> mandatory.put(r.get("item_id"), r.get("is_mandatory")));
		assertThat(mandatory).containsExactlyInAnyOrderEntriesOf(Map.of("n1", true, "n2", true, "n3", false, "n4", true));
	}

	@Test
	void 과업_글과_조건의_제어문자는_띄어쓰기_자리면_공백_하나로_바꾸고_줄_처음_끝이면_지우며_탭_줄바꿈은_남긴다() {
		JsonNode response = json.readTree("""
			{"items":[{"itemKey":"t1","area":"TASK","selectionIndex":0,"requiredness":"CONDITIONAL",
			"text":"\\u0000\\u0007시스템\\u001F 구축\\u007F\\n\\t세부\\r\\n내용\\u000B","requiredCondition":"선택\\u0001 시"},
			{"itemKey":"t2","area":"TASK","selectionIndex":1,"requiredness":"MANDATORY",
			"text":"2.\\u0001입찰(개찰)\\u0001일시\\u0001및\\u0001장소 * \\u0001제안서"},
			{"itemKey":"t3","area":"TASK","selectionIndex":2,"requiredness":"CONDITIONAL",
			"text":"조건 과업","requiredCondition":"\\u0001 \\u007F"},
			{"itemKey":"t4","area":"TASK","selectionIndex":3,"requiredness":"MANDATORY",
			"text":"\\u0085가\\u0085나\\u009F다\\u0080\\n라"},
			{"itemKey":"t5","area":"TASK","selectionIndex":4,"requiredness":"MANDATORY",
			"text":"과업\\n  \\u0001 \\u0001들여쓴 항목\\n  \\u0001\\n끝"}]}
			""");
		List<NoticeResultSetStore.Requirement> rows = PostprocessResultMapper.requirements(response);
		NoticeResultSetStore.Requirement r = rows.get(0);
		assertThat(r.title()).isEqualTo("시스템 구축");
		assertThat(r.description()).isEqualTo("시스템 구축\n\t세부\r\n내용");
		assertThat(r.requiredCondition()).isEqualTo("선택 시");
		// HWP 원문의 U+0001은 띄어쓰기 자리라 지우면 단어가 붙는다: 공백 하나로 바꾸고 앞뒤 공백과 합친다
		assertThat(rows.get(1).title()).isEqualTo("2. 입찰(개찰) 일시 및 장소 * 제안서");
		// 조건이 제어문자(DEL 포함)뿐이면 거른 뒤 빈 조건: CONDITIONAL이 아니라 UNKNOWN
		assertThat(rows.get(2).requiredness()).isEqualTo("UNKNOWN");
		assertThat(rows.get(2).requiredCondition()).isNull();
		assertThat(rows.get(2).mandatory()).isFalse();
		// C1(U+0080~U+009F)도 AI 범위와 같이 거른다. U+0085(NEL)도 줄바꿈이 아니라 제어문자로 본다
		assertThat(rows.get(3).description()).isEqualTo("가 나 다\n라");
		// 줄 처음 제어문자는 지우되 앞 들여쓰기 공백은 남긴다. 제어문자뿐인 줄은 공백까지 지운다(AI 리뷰)
		assertThat(rows.get(4).description()).isEqualTo("과업\n  들여쓴 항목\n\n끝");
	}

	@Test
	void 과업명은_쪽_너비로_꺾인_긴_줄이면_문장_끝이나_새_항목_전까지_이어_붙이고_짧은_제목_줄은_그대로_둔다() {
		String wrapped = "제안서(발표자료, 증빙서류 등 포함)에 입찰 대상 사업, 경쟁업체 등 입찰관련 사항에 대한 허위정보를 기재한 경우 관련";
		// 문장 중간에서 꺾인 줄은 다음 줄과 이어 붙이고, 문장이 끝나면 멈춘다
		assertThat(PostprocessResultMapper.title(wrapped + "\n서류는 무효로 합니다.\n그 밖의 안내 문장", "k"))
			.isEqualTo(wrapped + " 서류는 무효로 합니다.");
		// 다음 줄이 새 항목(번호·글머리)이거나 빈 줄이면 이어 붙이지 않는다
		assertThat(PostprocessResultMapper.title(wrapped + "\n가. 입찰 일시", "k")).isEqualTo(wrapped);
		assertThat(PostprocessResultMapper.title(wrapped + "\n\n다음 문단", "k")).isEqualTo(wrapped);
		// 짧은 제목 줄은 거기서 끝난 것으로 본다
		assertThat(PostprocessResultMapper.title("1. 시스템 구축\n통합 플랫폼을 구축하고 운영한다.", "k")).isEqualTo("1. 시스템 구축");
		// 이어 붙여도 200자에서 자른다
		assertThat(PostprocessResultMapper.title((wrapped + "\n").repeat(5), "k")).hasSize(200);
		assertThat(PostprocessResultMapper.title("  \n", "k")).isEqualTo("k");
		// 항목 머리는 "가.~하." 열네 글자만 본다. "등)", "함."으로 시작하는 줄은 앞 문장에 이어 붙인다
		assertThat(PostprocessResultMapper.title(wrapped + "\n등) 관련 서류 일체", "k")).isEqualTo(wrapped + " 등) 관련 서류 일체");
		assertThat(PostprocessResultMapper.title(wrapped + "\n함.", "k")).isEqualTo(wrapped + " 함.");
		// "필요"로 끝나는 줄은 문장 끝이 아니다
		String need = "공동수급체 구성원 모두가 입찰참가자격을 갖추어야 하며 별도 확인이 필요";
		assertThat(PostprocessResultMapper.title(need + "\n하다고 판단되면 서류를 낸다.", "k")).isEqualTo(need + " 하다고 판단되면 서류를 낸다.");
		// 숫자 뒤 점 다음에 숫자가 오면("3.5억원") 항목 번호가 아니다. "1. 목적"·"1)"은 새 항목
		assertThat(PostprocessResultMapper.title(wrapped + "\n3.5억원 이하 사업에 한한다.", "k")).isEqualTo(wrapped + " 3.5억원 이하 사업에 한한다.");
		assertThat(PostprocessResultMapper.title(wrapped + "\n1. 목적", "k")).isEqualTo(wrapped);
		assertThat(PostprocessResultMapper.title(wrapped + "\n1) 목적", "k")).isEqualTo(wrapped);
	}

	@Test
	void 과업명_맨_앞의_글머리_기호는_떼고_번호와_설명_원문은_그대로_둔다() {
		assertThat(PostprocessResultMapper.title("○ 작업장소 협의 시 수요기관이 제시한 보안요구사항 등", "k"))
			.isEqualTo("작업장소 협의 시 수요기관이 제시한 보안요구사항 등");
		assertThat(PostprocessResultMapper.title("※ 유의사항", "k")).isEqualTo("유의사항");
		assertThat(PostprocessResultMapper.title("- 데이터 수집", "k")).isEqualTo("데이터 수집");
		assertThat(PostprocessResultMapper.title("□○ 이중 기호", "k")).isEqualTo("이중 기호");
		// 번호는 순서 정보라 남긴다. 기호만 있는 줄이면 대체값
		assertThat(PostprocessResultMapper.title("1. 시스템 구축", "k")).isEqualTo("1. 시스템 구축");
		assertThat(PostprocessResultMapper.title("○", "k")).isEqualTo("k");
		// 설명은 원문 그대로(근거 대조용)
		JsonNode response = json.readTree("""
			{"items":[{"itemKey":"t1","area":"TASK","selectionIndex":0,"requiredness":"MANDATORY","text":"○ 보안 점검 수행"}]}
			""");
		NoticeResultSetStore.Requirement r = PostprocessResultMapper.requirements(response).getFirst();
		assertThat(r.title()).isEqualTo("보안 점검 수행");
		assertThat(r.description()).isEqualTo("○ 보안 점검 수행");
	}

	@Test
	void 같은_머리_아래_번호가_다시_나온_제출_서류와_적용_주체_UNKNOWN_조건도_R에_저장된다() {
		JsonNode response = json.readTree("""
			{"submissionDocuments":{"lists":[
			  {"headingBlockId":"H1","context":"BID_SUBMISSION","documentId":"d","items":[
			    {"no":"1","text":"입찰서","requiredness":"MANDATORY"},{"no":"1","text":"제안서","requiredness":"MANDATORY"}]},
			  {"headingBlockId":"H1","context":"BID_SUBMISSION","documentId":"d","items":[
			    {"no":"1","text":"가격제안서","requiredness":"MANDATORY"}]}]},
			 "eligibilityTree":{"tree":{"rootId":"n1","nodes":[
			  {"id":"n1","kind":"CONDITION","condition":"주체 불분명 조건","subjectRole":"UNKNOWN","applicationScope":"ALL","ruleType":"PARTICIPATION_ELIGIBILITY"}]}}}
			""");
		var submissions = PostprocessResultMapper.submissionRequirements(response);
		assertThat(submissions).extracting(r -> r.get("item_id")).containsExactly("H1#1", "H1#1~2", "H1#1~3");
		assertThat(submissions).extracting(r -> r.get("canonical_path"))
			.containsExactly("/submissionDocuments/H1/1", "/submissionDocuments/H1/1~2", "/submissionDocuments/H1/1~3");
		var rules = PostprocessResultMapper.eligibilityRules(response, json);
		assertThat(rules).first().satisfies(r -> assertThat(r).containsEntry("subject_role", "UNKNOWN"));

		// 실제 R에 저장된다(중복 키·주체 역할 제약 위반 없음)
		UUID set = store.open(revision(), null, new SetSpec("BE2_NORMALIZER", "be2-test", "postprocess/v1", Map.of(), null, null),
			List.of(new Input("PARSE:prs-dup", "DOCUMENT", null, null, null, "c".repeat(64), Map.of())));
		assertThat(store.storeRows(set, ItemTable.SUBMISSION_REQUIREMENT, submissions)).isEqualTo(3);
		assertThat(store.storeRows(set, ItemTable.ELIGIBILITY_RULE, rules)).isEqualTo(1);
	}

	@Test
	void 계약_예시를_매핑표대로_바꾸고_실제_R에_저장해_봉인할_수_있다() {
		JsonNode response = json.readTree(resource("02-final.response.json"));
		var mapped = PostprocessResultMapper.map(response, json);

		// 영역: 응답 이름 그대로 6개
		assertThat(mapped.areas()).extracting(NoticeResultSetStore.Area::area)
			.containsExactly("OVERVIEW", "ELIGIBILITY", "TASK", "EVALUATION", "BID_SUBMISSION", "DELIVERABLE");
		// 011: TASK·DELIVERABLE을 selectionIndex로 합친 하나의 순서
		assertThat(mapped.requirements()).extracting(NoticeResultSetStore.Requirement::type)
			.containsExactlyInAnyOrder("TASK", "DELIVERABLE", "DELIVERABLE");
		assertThat(mapped.requirements()).extracting(NoticeResultSetStore.Requirement::order).containsExactly(0, 1, 2);
		assertThat(mapped.requirements()).allSatisfy(r -> {
			assertThat(r.canonicalPath()).isEqualTo("/items/" + r.itemId());
			assertThat(r.mandatory()).isEqualTo("MANDATORY".equals(r.requiredness()));
		});
		// 010: 루트부터 트리 순서, 검수 전이라 전부 review_required
		assertThat(mapped.eligibilityRules()).first().satisfies(r -> {
			assertThat(r).containsEntry("item_id", "n1").containsEntry("rule_kind", "LOGICAL").containsEntry("parent_rule_id", null);
		});
		assertThat(mapped.eligibilityRules()).allSatisfy(r -> assertThat(r).containsEntry("review_required", true));
		assertThat(mapped.eligibilityRules()).hasSize(response.path("eligibilityTree").path("nodeCount").asInt());
		// 012: TOTAL 제외
		assertThat(mapped.evaluationCriteria()).noneMatch(r -> String.valueOf(r.get("item_id")).endsWith("/T"));
		// 012 평가 단계: 원문 라벨이 있는 것만, 자식은 부모 값을 물려받지 않음(AI 11-09)
		Map<Object, Object> stages = new java.util.HashMap<>();
		mapped.evaluationCriteria().forEach(r -> stages.put(r.get("item_id"), r.get("evaluation_stage")));
		assertThat(stages).containsEntry("V-2/G0", "TECHNICAL").containsEntry("V-2/I1", null).containsEntry("V-2/I2", null)
			.containsEntry("V-2/G3", "PRICE").containsEntry("V-2/I4", "PRICE").doesNotContainKey("V-2/I5");
		// 106: headingBlockId#no, 조건부는 조건 원문
		assertThat(mapped.submissionRequirements()).extracting(r -> r.get("item_id"))
			.contains("SYNA-p4-b1#1", "SYNA-p4-b1#2");
		assertThat(mapped.submissionRequirements()).filteredOn(r -> "SYNA-p4-b1#2".equals(r.get("item_id"))).first()
			.satisfies(r -> assertThat(r).containsEntry("requiredness", "CONDITIONAL")
				.containsEntry("required_condition", "공동수급 시").containsEntry("is_required", true)
				.containsEntry("submission_phase", "BID"));

		// 실제 R에 저장·봉인
		UUID revision = revision();
		UUID set = store.open(revision, null, new SetSpec("BE2_NORMALIZER", "be2-test", "postprocess/v1", Map.of(), null, null),
			List.of(new Input("PARSE:prs-SYNA-1", "DOCUMENT", null, null, null, "c".repeat(64), Map.of())));
		int written = store.storeItems(set, List.of(new Outcome("PARSE:prs-SYNA-1", "PROCESSED", true, Map.of())),
			mapped.areas(), mapped.requirements());
		assertThat(written).isEqualTo(mapped.requirements().size());
		assertThat(store.storeRows(set, ItemTable.ELIGIBILITY_RULE, mapped.eligibilityRules()))
			.isEqualTo(mapped.eligibilityRules().size());
		assertThat(store.storeRows(set, ItemTable.EVALUATION_CRITERION, mapped.evaluationCriteria()))
			.isEqualTo(mapped.evaluationCriteria().size());
		assertThat(store.storeRows(set, ItemTable.SUBMISSION_REQUIREMENT, mapped.submissionRequirements()))
			.isEqualTo(mapped.submissionRequirements().size());
		assertThat(store.seal(set, "c-" + set)).isNotNull();
		assertThat(jdbc.queryForObject("SELECT set_status FROM notice_result_set WHERE id = ?", String.class, set))
			.isEqualTo("SEALED");
		assertThat(jdbc.queryForObject("SELECT count(*) FROM requirement WHERE result_set_id = ?", Integer.class, set))
			.isEqualTo(mapped.requirements().size());
	}

	private UUID revision() {
		UUID opportunity = IdGenerator.newId();
		String key = "R26RM" + UUID.randomUUID().toString().replace("-", "").substring(0, 8).toUpperCase();
		jdbc.update("""
			INSERT INTO opportunity (id, source_system, notice_no, first_seen_at, last_seen_at, record_status,
			                         opportunity_kind, unit_type, source_record_key, source_unit_key)
			VALUES (?, 'G2B', ?, ?, ?, 'ACTIVE', 'PROCUREMENT', 'ANNOUNCEMENT', ?, '')
			""", opportunity, key, Timestamp.from(T), Timestamp.from(T), key);
		UUID id = IdGenerator.newId();
		jdbc.update("""
			INSERT INTO opportunity_revision (id, opportunity_id, revision_no, source_notice_order, notice_title,
			    schema_version, structure_version, input_hash, canonical_hash, canonical_payload, input_source_refs_json,
			    input_components_json, quality_state_json, overall_status, current_transition_seq, history_completeness,
			    revision_status, finalized_at)
			VALUES (?, ?, 1, '000', '구조화 저장', 'test', 'test', ?, ?, '{}'::jsonb, '[]'::jsonb,
			        '{"schema":"test","components":{"list_item":{"status":"NOT_COLLECTED","content_sha256":null},"basis_amount":{"status":"NOT_COLLECTED","content_sha256":null},"license_limit":{"status":"NOT_COLLECTED","content_sha256":null},"participation_region":{"status":"NOT_COLLECTED","content_sha256":null}}}'::jsonb,
			        '{"collection_status":"SUCCEEDED","extraction_status":"NOT_STARTED","normalization_status":"NOT_STARTED","review_status":"UNREVIEWED"}'::jsonb,
			        'NOT_READY', 1, 'UNKNOWN', 'FINALIZED', ?)
			""", id, opportunity, "in-" + id, "cn-" + id, Timestamp.from(T));
		return id;
	}

	private static String resource(String name) {
		try (InputStream in = PostprocessResultMapperTest.class.getResourceAsStream("/contract/postprocess-v1/" + name)) {
			return new String(in.readAllBytes(), StandardCharsets.UTF_8);
		} catch (java.io.IOException e) {
			throw new IllegalStateException(e);
		}
	}
}
