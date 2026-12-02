package a509.sai42.analysis.e2e;

import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.springframework.jdbc.core.JdbcTemplate;

import a509.sai42.common.entity.IdGenerator;
import a509.sai42.common.idempotency.RequestHasher;
import a509.sai42.company.api.PerformanceRecord;
import a509.sai42.company.api.SourceCoverage;
import a509.sai42.company.profile.FrozenInputs;
import a509.sai42.integration.support.ApiCallRecorder;
import a509.sai42.integration.support.ApiCallRequest;
import tools.jackson.databind.json.JsonMapper;

/**
 * 종단 시험의 BE1 기업 자료(확정 프로필 053 하나). 항목(054 → 051 → 052 → 050·049)과 근거(055 → 056, 고정 본문·해시)를
 * BE1 조회 서비스가 읽는 모양 그대로 넣는다(DbCompanyProfileQueryServiceTest·RevisionEvidenceTextIntegrationTest와 같은 표).
 * <ul>
 *   <li>기업 규모: 회원 입력 소기업 또는 공공 출처(금융위) 대기업.</li>
 *   <li>수행 실적 1건(고정본 {@code frozen_inputs_json}): AI v5.1 사례 {@code performance-joint-conditional}의 {@code sole-met}과 같은 모양
 *       (단독·완료·기업 귀속 6.6억, 공고일 기준 3년 안 완료) — 5억 이상 단일 실적 조건 충족. 근거는 회원 입력 056 하나.
 *       수집 상태는 모두 정상 완료(9.6 "회사 비교 완료").</li>
 *   <li>연결 회원(ADMIN·CONNECTED)과 관심 분야(TECH).</li>
 * </ul>
 */
final class E2eCompanyFixture {

	/** @param size 기업 규모 코드, @param publicSize 규모를 공공 출처(금융위)로 넣을지 */
	record Spec(String size, boolean publicSize) {
	}

	record Company(UUID company, UUID user, UUID profile, UUID projectEvidence, UUID project) {
	}

	private final JdbcTemplate jdbc;
	private final JsonMapper json;
	private final ApiCallRecorder apiCalls;

	E2eCompanyFixture(JdbcTemplate jdbc, JsonMapper json, ApiCallRecorder apiCalls) {
		this.jdbc = jdbc;
		this.json = json;
		this.apiCalls = apiCalls;
	}

	Company create(Spec spec, UUID interestField) {
		UUID company = IdGenerator.newId();
		jdbc.update("INSERT INTO companies(id,business_registration_no,company_status) VALUES(?,?,'ACTIVE')", company,
			Long.toString(java.util.concurrent.ThreadLocalRandom.current().nextLong(1_000_000_000L, 10_000_000_000L)));
		UUID user = IdGenerator.newId();
		jdbc.update("""
			INSERT INTO users(id,email_normalized,email_domain,display_name,password_hash,service_role,account_status,email_verified_at)
			VALUES(?,?,'example.test','종단 시험 회원','not-a-password','USER','ACTIVE',now())""", user, user + "@example.test");
		jdbc.update("INSERT INTO company_members(id,user_id,company_id,company_role,connection_status,joined_at) VALUES(?,?,?,'ADMIN','CONNECTED',now())",
			IdGenerator.newId(), user, company);
		jdbc.update("""
			INSERT INTO company_interest_fields (company_id, business_field_id, selected_at, selected_by_user_id)
			VALUES (?, ?, now(), ?)""", company, interestField, user);

		// 고정본의 수집 시각은 프로필 기준 시각 이후일 수 없다(BE1 검사). DB 시각 정밀도(마이크로초)와 맞추려 초 단위로 자른다
		Instant basisAt = Instant.now().truncatedTo(java.time.temporal.ChronoUnit.SECONDS).minusSeconds(3600);
		UUID profile = IdGenerator.newId();
		// 수행 실적 1건(고정본)과 그 근거(회원 입력 056). 근거 ID를 먼저 정해 고정본에 넣는다
		UUID projectEvidence = IdGenerator.newId(), record = IdGenerator.newId();
		var performance = new PerformanceRecord(record, PerformanceRecord.PerformanceType.PROCUREMENT_CONTRACT,
			"공공 데이터 수집 및 의미 기반 검색 플랫폼 구축", "행정안전부", 660_000_000L, "KRW", null, null,
			"USER_SUPPLEMENT", "MEMBER_CONFIRMED", PerformanceRecord.PartyRole.SOLE, null, PerformanceRecord.AmountScope.COMPANY_SHARE,
			PerformanceRecord.AmountBasis.SOURCE_STATED, "USER_SUPPLEMENT", basisAt, List.of(projectEvidence), null, null, null, null,
			LocalDate.of(2024, 1, 1), PerformanceRecord.CompletionStatus.COMPLETED, LocalDate.now().minusYears(1));
		List<SourceCoverage> coverage = new ArrayList<>();
		for (String source : List.of("G2B_CONTRACT", "G2B_AWARD", "NTIS_PROJECT", "USER_SUPPLEMENT")) {
			coverage.add(new SourceCoverage(source, SourceCoverage.CollectionState.SUCCEEDED, basisAt, null, List.of(), null, null));
		}
		jdbc.update("""
			INSERT INTO company_profile_revisions(id,company_id,revision_no,schema_version,profile_status,profile_hash,
			    features_json,frozen_inputs_json,generation_policy_version,basis_at,finalized_at,change_reason,data_basis)
			VALUES(?,?,1,'1','FINALIZED',?,'{"schema_version":1,"collection_state":{}}',?::jsonb,'profile/v1',?,?,'TEST','COMPANY_SHARED')
			""", profile, company, "d".repeat(64), FrozenInputs.of(List.of(performance), coverage).write(json), Timestamp.from(basisAt),
			Timestamp.from(basisAt));
		memberEvidence(company, profile, user, "performanceRecords", "{\"title\":\"공공 데이터 수집·검색 플랫폼 구축\"}", "{}", projectEvidence);

		if (spec.publicSize()) publicValue(company, profile, "companySize", "\"" + spec.size() + "\"", basisAt, 0);
		else member(company, profile, user, "companySize", "{}", "\"" + spec.size() + "\"", basisAt, 0);
		return new Company(company, user, profile, projectEvidence, record);
	}

	/** 회원 입력 항목(050 보완 → 051 대표값·052 PRIMARY → 054)과 그 근거(055 → 056). */
	private void member(UUID company, UUID profile, UUID user, String field, String scope, String value, Instant basisAt, int order) {
		UUID supplement = memberEvidence(company, profile, user, field, value, scope, IdGenerator.newId());
		UUID resolved = resolved(company, profile, field, scope, value, basisAt, order);
		jdbc.update("""
			INSERT INTO resolved_profile_value_sources (id, resolved_profile_value_id, source_observation_id, user_supplement_id, input_role, source_order)
			VALUES (?, ?, NULL, ?, 'PRIMARY', 0)""", IdGenerator.newId(), resolved, supplement);
	}

	/** 회원 입력 보완(050)과 근거(055 → 056, 고정 본문·해시). @return 050 보완 ID */
	private UUID memberEvidence(UUID company, UUID profile, UUID user, String field, String value, String scope, UUID link) {
		UUID supplement = IdGenerator.newId(), evidence = IdGenerator.newId();
		jdbc.update("""
			INSERT INTO user_supplements(id,company_id,author_user_id,field_code,value_json,scope_json,supplement_type,verification_status,
			    submitted_at,item_id,item_version,item_status)
			VALUES(?,?,?,?,?::jsonb,?::jsonb,'DIRECT_INPUT','VERIFIED',now(),?,1,'ACTIVE')""",
			supplement, company, user, field, value, scope, IdGenerator.newId());
		String text = field + "\n" + scope + "\n" + value;
		String hash = RequestHasher.sha256(text);
		jdbc.update("""
			INSERT INTO company_evidence(id,company_id,user_supplement_id,evidence_type,title,structured_value_json,verification_status,
			    content_hash,availability_status)
			VALUES(?,?,?,'OTHER',?,jsonb_build_object('field',?::text,'scope',?::jsonb,'value',?::jsonb),'VERIFIED',?,'AVAILABLE')""",
			evidence, company, supplement, "USER_SUPPLEMENT " + field, field, scope, value, hash);
		jdbc.update("""
			INSERT INTO company_profile_revision_evidence(id,company_profile_revision_id,company_evidence_id,evidence_role,included_reason,
			    evidence_hash,canonical_text) VALUES(?,?,?,'GENERAL','E2E',?,?)""", link, profile, evidence, hash, text);
		return supplement;
	}

	/** 공공 출처 항목(041 호출 → 049 관측 → 051·052 → 054)과 그 근거(055 → 056). */
	private void publicValue(UUID company, UUID profile, String field, String value, Instant basisAt, int order) {
		UUID call = apiCalls.start(ApiCallRequest.of("FSC", "GetCorpBasicInfoService", "getCorpOutline", Map.of(), Map.of()));
		UUID observation = IdGenerator.newId();
		jdbc.update("""
			INSERT INTO source_observations (id, company_id, api_call_id, field_code, value_json, observed_at,
			    scope_json, normalization_version, verification_status, value_status, observation_hash,
			    record_locator, source_ref_json, source_field_path)
			VALUES (?, ?, ?, ?, ?::jsonb, ?, '{}'::jsonb, 'v1', 'VERIFIED', 'PRESENT', 'h', '/items/0', ?::jsonb, '/value')
			""", observation, company, call, field, value, Timestamp.from(basisAt),
			"{\"schema_version\":1,\"api_call_id\":\"" + call + "\",\"record_locator\":\"/items/0\",\"source_field_path\":\"/value\"}");
		UUID resolved = resolved(company, profile, field, "{}", value, basisAt, order);
		jdbc.update("""
			INSERT INTO resolved_profile_value_sources (id, resolved_profile_value_id, source_observation_id, user_supplement_id, input_role, source_order)
			VALUES (?, ?, ?, NULL, 'PRIMARY', 0)""", IdGenerator.newId(), resolved, observation);
		String text = field + "\n{}\n" + value;
		String hash = RequestHasher.sha256(text);
		UUID evidence = IdGenerator.newId();
		jdbc.update("""
			INSERT INTO company_evidence(id,company_id,source_observation_id,evidence_type,title,structured_value_json,verification_status,
			    content_hash,availability_status)
			VALUES(?,?,?,'OTHER',?,jsonb_build_object('field',?::text,'scope','{}'::jsonb,'value',?::jsonb),'VERIFIED',?,'AVAILABLE')""",
			evidence, company, observation, "FSC " + field, field, value, hash);
		jdbc.update("""
			INSERT INTO company_profile_revision_evidence(id,company_profile_revision_id,company_evidence_id,evidence_role,included_reason,
			    evidence_hash,canonical_text) VALUES(?,?,?,'GENERAL','E2E',?,?)""", IdGenerator.newId(), profile, evidence, hash, text);
	}

	private UUID resolved(UUID company, UUID profile, String field, String scope, String value, Instant basisAt, int order) {
		UUID id = IdGenerator.newId();
		jdbc.update("""
			INSERT INTO resolved_profile_values (id, company_id, field_code, value_json, basis_date, scope_json,
			    resolution_method, resolution_policy_version, normalization_version, resolution_reason,
			    resolution_status, conflict_code, value_hash, finalized_at, data_basis)
			VALUES (?, ?, ?, ?::jsonb, NULL, ?::jsonb, 'SOURCE_PRIORITY', 'test', 'v1', 'e2e', 'RESOLVED', NULL, 'h', ?, 'COMPANY_SHARED')
			""", id, company, field, value, scope, Timestamp.from(basisAt));
		jdbc.update("""
			INSERT INTO company_profile_revision_values (company_profile_revision_id, resolved_profile_value_id, field_code, scope_key, display_order)
			VALUES (?, ?, ?, fn_scope_key(?::jsonb), ?)""", profile, id, field, scope, order);
		return id;
	}
}
