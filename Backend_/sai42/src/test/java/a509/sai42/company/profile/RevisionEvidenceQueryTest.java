package a509.sai42.company.profile;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.tuple;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;
import java.util.stream.IntStream;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.support.TransactionTemplate;

import a509.sai42.common.domain.DataBasis;
import a509.sai42.common.entity.IdGenerator;
import a509.sai42.common.idempotency.RequestHasher;
import a509.sai42.common.security.DevAuthenticationFilter;
import a509.sai42.company.CompanyRepository;
import a509.sai42.company.api.CompanyProfileQueryService;
import a509.sai42.company.api.CompanyProfileSnapshot;
import a509.sai42.company.api.EvidenceAvailability;
import a509.sai42.company.api.ProfileFields;
import a509.sai42.company.api.RevisionEvidence;
import a509.sai42.company.api.RevisionEvidence.Kind;
import a509.sai42.company.api.RevisionEvidence.Status;
import a509.sai42.company.profile.collect.SourceRecords;
import a509.sai42.company.profile.collect.SourceRecords.Observation;
import a509.sai42.company.profile.collect.SourceRecords.Source;
import a509.sai42.integration.support.ApiCallRecorder;
import a509.sai42.integration.support.ApiCallRequest;
import a509.sai42.support.IntegrationTest;
import a509.sai42.user.User;
import a509.sai42.user.UserRepository;
import tools.jackson.databind.json.JsonMapper;

/**
 * 분석 입력용 근거 고정 내용(findRevisionEvidence). 공공 관측·직접 입력은 실제 확정으로, 문서 확인 근거는 실제 문서 값 확인(6.13)으로 만든다.
 */
@IntegrationTest
@AutoConfigureMockMvc
class RevisionEvidenceQueryTest {

	private static final String CONFIRM = "/api/v1/companies/{companyId}/documents/{documentId}/extractions/"
		+ "{extractionId}/confirmation";

	@Autowired
	CompanyProfileQueryService profiles;

	@Autowired
	ProfileFinalizer finalizer;

	@Autowired
	SourceRecords records;

	@Autowired
	ApiCallRecorder apiCallRecorder;

	@Autowired
	MockMvc mockMvc;

	@Autowired
	CompanyRepository companies;

	@Autowired
	UserRepository users;

	@Autowired
	JdbcTemplate jdbc;

	@Autowired
	TransactionTemplate transactionTemplate;

	@Autowired
	JsonMapper jsonMapper;

	private UUID companyId;
	private UUID memberId;
	private UUID documentId;
	private UUID runId;
	private UUID supplementItemId;

	@BeforeEach
	void setUp() throws Exception {
		String brn = String.valueOf(ThreadLocalRandom.current().nextLong(1_000_000_000L, 9_999_999_999L));
		transactionTemplate.executeWithoutResult(status -> companies.insertIfAbsent(IdGenerator.newId(), brn, "테스트"));
		companyId = companies.findByBusinessRegistrationNo(brn).orElseThrow().getId();
		memberId = users.save(User.signUp("member-" + UUID.randomUUID() + "@sai42.co.kr", "회원", "{bcrypt}not-used",
			Instant.now())).getId();
		jdbc.update("""
			INSERT INTO company_members (id, user_id, company_id, company_role, connection_status, joined_at, created_at)
			VALUES (?, ?, ?, 'MEMBER', 'CONNECTED', now(), now() - interval '1 hour')
			""", IdGenerator.newId(), memberId, companyId);
		// 공공 관측
		UUID call = apiCallRecorder.start(ApiCallRequest.of("FSC", "GetCorpBasicInfoService_V2", "getCorpOutline_V2",
			Map.of(), Map.of()));
		records.observe(Observation.verified(new Source(companyId, call, "FSC", "getCorpOutline_V2"),
			ProfileFields.COMPANY_NAME, "주식회사 사이", null, LocalDate.parse("2026-10-30"), "/items/0", "/corpNm"));
		// 직접 입력
		supplementItemId = UUID.randomUUID();
		jdbc.update("""
			INSERT INTO user_supplements (id, company_id, author_user_id, field_code, value_json, scope_json,
			    supplement_type, verification_status, submitted_at, item_id, item_version, item_status)
			VALUES (?, ?, ?, ?, '{"amount": 100000000, "currency": "KRW"}'::jsonb,
			        '{"fiscalYear": 2025, "consolidation": "OFS"}'::jsonb, 'DIRECT_INPUT', 'UNVERIFIED', now(), ?, 1,
			        'ACTIVE')
			""", IdGenerator.newId(), companyId, memberId, ProfileFields.ANNUAL_REVENUE, supplementItemId);
		// 문서 확인(인증서 1건, 위치 있음)
		documentId = IdGenerator.newId();
		jdbc.update("""
			INSERT INTO company_documents (id, company_id, uploaded_by_user_id, document_type, original_name,
			    uploaded_at, document_status)
			VALUES (?, ?, ?, 'CERTIFICATE', '인증서.pdf', now(), 'PROCESSED')
			""", documentId, companyId, memberId);
		runId = IdGenerator.newId();
		jdbc.update("""
			INSERT INTO company_document_extraction_runs (id, company_document_id, run_status, attempt_no,
			    content_version, file_hash, extraction_version, item_count)
			VALUES (?, ?, 'SUCCEEDED', 1, 1, 'hash', 1, 1)
			""", runId, documentId);
		Map.of("certificationName", "\"ISO 9001\"", "validUntil", "\"2027-05-31\"").forEach((field, json) -> jdbc.update("""
			INSERT INTO company_document_extracted_values (id, company_document_extraction_run_id, field_code, item_order,
			    proposed_value_json, raw_text, location_json, proposal_status, candidate_id)
			VALUES (?, ?, ?, 1, jsonb_build_object('value', ?::jsonb, 'candidateId', 'cand-1', 'candidateStatus', 'AI_DRAFT'),
			        ?, '{"page": 1, "bbox": [10, 20, 30, 40]}'::jsonb, 'PROPOSED', ?)
			""", IdGenerator.newId(), runId, "CERTIFICATION." + field, json, "인증 " + field, "cand-1." + field));
		mockMvc.perform(put(CONFIRM, companyId, documentId, runId)
				.header(DevAuthenticationFilter.HEADER, memberId.toString())
				.header("Idempotency-Key", "key-" + UUID.randomUUID())
				.contentType(MediaType.APPLICATION_JSON).content("""
					{"confirmationMode":"FINAL","decisions":[
					  {"candidateId":"cand-1","decision":"ACCEPT","certType":"ISO_9001"}]}
					"""))
			.andExpect(status().isOk());
		finalizer.finalizeProfile(companyId, "TEST");
	}

	@Test
	void 공공_관측_직접_입력_문서_확인_근거의_고정_내용을_준다() throws Exception {
		CompanyProfileSnapshot shared = profiles.findLatestProfile(companyId, DataBasis.COMPANY_SHARED).orElseThrow();
		UUID publicEvidence = evidence(shared, ProfileFields.COMPANY_NAME);
		UUID memberEvidence = evidence(shared, ProfileFields.ANNUAL_REVENUE);
		UUID documentEvidence = evidence(shared, ProfileFields.CERTIFICATIONS);

		List<RevisionEvidence> result = profiles.findRevisionEvidence(companyId, DataBasis.COMPANY_SHARED,
			shared.revisionId(), List.of(documentEvidence, publicEvidence, memberEvidence));

		assertThat(result).extracting(RevisionEvidence::revisionEvidenceId)
			.containsExactly(documentEvidence, publicEvidence, memberEvidence);
		assertThat(result).allSatisfy(item -> {
			assertThat(item.status()).isEqualTo(Status.FOUND);
			assertThat(RequestHasher.sha256(item.content().canonicalText())).isEqualTo(item.content().evidenceHash());
			assertThat(item.content().canonicalText()).startsWith(item.content().field() + "\n");
		});
		RevisionEvidence.Content document = result.get(0).content();
		assertThat(document.field()).isEqualTo(ProfileFields.CERTIFICATIONS);
		assertThat(document.source()).returns(Kind.DOCUMENT_REVIEW, RevisionEvidence.Source::kind)
			.returns(documentId, RevisionEvidence.Source::documentId)
			.returns(runId, RevisionEvidence.Source::extractionId)
			.satisfies(source -> assertThat(source.itemId()).isNotNull())
			.satisfies(source -> assertThat(source.location()).containsEntry("page", 1))
			.satisfies(source -> assertThat(source.sourceText()).startsWith("인증 "));
		RevisionEvidence.Content open = result.get(1).content();
		assertThat(open.field()).isEqualTo(ProfileFields.COMPANY_NAME);
		assertThat(open.value()).isEqualTo("주식회사 사이");
		assertThat(open.canonicalText()).isEqualTo(ProfileFields.COMPANY_NAME + "\n{}\n\"주식회사 사이\"");
		assertThat(open.source()).returns(Kind.PUBLIC_SOURCE, RevisionEvidence.Source::kind)
			.returns("FSC_CORP_OUTLINE", RevisionEvidence.Source::sourceCode)
			.returns(null, RevisionEvidence.Source::itemId)
			.satisfies(source -> assertThat(source.observedAt()).isNotNull());
		RevisionEvidence.Content member = result.get(2).content();
		assertThat(member.scope()).containsEntry("fiscalYear", 2025);
		assertThat(member.source()).returns(Kind.MEMBER_INPUT, RevisionEvidence.Source::kind)
			.returns(supplementItemId, RevisionEvidence.Source::itemId)
			.returns(null, RevisionEvidence.Source::documentId)
			.returns(null, RevisionEvidence.Source::location);
		System.out.println("REVISION_EVIDENCE_SAMPLE " + jsonMapper.writeValueAsString(result));
	}

	@Test
	void 범위_밖_ID는_NOT_FOUND이고_요청_순서로_한_번씩_준다() {
		CompanyProfileSnapshot shared = profiles.findLatestProfile(companyId, DataBasis.COMPANY_SHARED).orElseThrow();
		CompanyProfileSnapshot open = profiles.findLatestProfile(companyId, DataBasis.PUBLIC_ONLY).orElseThrow();
		UUID memberEvidence = evidence(shared, ProfileFields.ANNUAL_REVENUE);
		UUID publicEvidence = evidence(open, ProfileFields.COMPANY_NAME);
		UUID unknown = UUID.randomUUID();

		// 같은 ID는 한 번, 요청 순서. 다른 버전(PUBLIC_ONLY판)의 근거와 없는 ID는 NOT_FOUND
		assertThat(profiles.findRevisionEvidence(companyId, DataBasis.COMPANY_SHARED, shared.revisionId(),
			List.of(unknown, memberEvidence, publicEvidence, memberEvidence)))
			.extracting(RevisionEvidence::revisionEvidenceId, RevisionEvidence::status)
			.containsExactly(tuple(unknown, Status.NOT_FOUND),
				tuple(memberEvidence, Status.FOUND),
				tuple(publicEvidence, Status.NOT_FOUND));
		// PUBLIC_ONLY 요청에서 회원 자료 근거, 다른 기업
		assertThat(profiles.findRevisionEvidence(companyId, DataBasis.PUBLIC_ONLY, open.revisionId(),
			List.of(memberEvidence, publicEvidence))).extracting(RevisionEvidence::status)
			.containsExactly(Status.NOT_FOUND, Status.FOUND);
		assertThat(profiles.findRevisionEvidence(UUID.randomUUID(), DataBasis.COMPANY_SHARED, shared.revisionId(),
			List.of(memberEvidence))).extracting(RevisionEvidence::status).containsExactly(Status.NOT_FOUND);
		assertThat(profiles.findRevisionEvidence(companyId, DataBasis.COMPANY_SHARED, shared.revisionId(), List.of()))
			.isEmpty();
		List<UUID> tooMany = IntStream.range(0, 101).mapToObj(i -> UUID.randomUUID()).toList();
		assertThatThrownBy(() -> profiles.findRevisionEvidence(companyId, DataBasis.COMPANY_SHARED,
			shared.revisionId(), tooMany)).isInstanceOf(IllegalArgumentException.class);
	}

	@Test
	void 지금_쓸_수_없는_근거도_고정_내용은_준다() {
		CompanyProfileSnapshot shared = profiles.findLatestProfile(companyId, DataBasis.COMPANY_SHARED).orElseThrow();
		UUID memberEvidence = evidence(shared, ProfileFields.ANNUAL_REVENUE);
		// 회원이 항목을 지움(새 DELETED 버전)
		jdbc.update("""
			INSERT INTO user_supplements (id, company_id, author_user_id, field_code, value_json, scope_json,
			    supplement_type, verification_status, submitted_at, item_id, item_version, item_status)
			VALUES (?, ?, ?, ?, '{"amount": 100000000, "currency": "KRW"}'::jsonb,
			        '{"fiscalYear": 2025, "consolidation": "OFS"}'::jsonb, 'DIRECT_INPUT', 'UNVERIFIED', now(), ?, 2,
			        'DELETED')
			""", IdGenerator.newId(), companyId, memberId, ProfileFields.ANNUAL_REVENUE, supplementItemId);

		assertThat(profiles.findEvidenceAvailability(companyId, DataBasis.COMPANY_SHARED, shared.revisionId(),
			List.of(memberEvidence))).extracting(EvidenceAvailability::status)
			.containsExactly(EvidenceAvailability.Status.BLOCKED);
		assertThat(profiles.findRevisionEvidence(companyId, DataBasis.COMPANY_SHARED, shared.revisionId(),
			List.of(memberEvidence))).singleElement()
			.returns(Status.FOUND, RevisionEvidence::status)
			.satisfies(item -> assertThat(item.content().source().itemId()).isEqualTo(supplementItemId));
	}

	@Test
	void 문서_위치가_없으면_location은_null이다() {
		CompanyProfileSnapshot shared = profiles.findLatestProfile(companyId, DataBasis.COMPANY_SHARED).orElseThrow();
		UUID documentEvidence = evidence(shared, ProfileFields.CERTIFICATIONS);
		// AI가 위치를 주지 않은 값(저장은 빈 객체)
		jdbc.update("UPDATE company_document_extracted_values SET location_json = '{}'::jsonb "
			+ "WHERE company_document_extraction_run_id = ?", runId);

		assertThat(profiles.findRevisionEvidence(companyId, DataBasis.COMPANY_SHARED, shared.revisionId(),
			List.of(documentEvidence))).singleElement()
			.satisfies(item -> assertThat(item.content().source())
				.returns(Kind.DOCUMENT_REVIEW, RevisionEvidence.Source::kind)
				.returns(null, RevisionEvidence.Source::location));
	}

	private static UUID evidence(CompanyProfileSnapshot profile, String field) {
		return profile.items(field).getFirst().evidenceIds().getFirst();
	}
}
