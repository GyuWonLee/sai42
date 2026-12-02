package a509.sai42.company.profile;

import static org.assertj.core.api.Assertions.assertThat;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;

import a509.sai42.common.domain.DataBasis;
import a509.sai42.common.entity.IdGenerator;
import a509.sai42.company.CompanyRepository;
import a509.sai42.company.api.CompanyProfileSnapshot;
import a509.sai42.company.api.EvidenceAvailability;
import a509.sai42.company.api.EvidenceAvailability.SourceStatus;
import a509.sai42.company.api.EvidenceAvailability.Status;
import a509.sai42.company.api.MissingField;
import a509.sai42.company.api.MissingField.Reason;
import a509.sai42.company.api.PerformanceRecord;
import a509.sai42.company.api.PerformanceRecord.AmountBasis;
import a509.sai42.company.api.PerformanceRecord.AmountScope;
import a509.sai42.company.api.PerformanceRecord.PartyRole;
import a509.sai42.company.api.PerformanceRecord.PerformanceType;
import a509.sai42.company.api.PerformanceSnapshot;
import a509.sai42.company.api.ProfileFields;
import a509.sai42.company.api.ProfileItem;
import a509.sai42.company.api.ProfileItem.ResolutionStatus;
import a509.sai42.company.api.SourceCoverage;
import a509.sai42.company.api.SourceCoverage.Attempt;
import a509.sai42.company.api.SourceCoverage.CollectionState;
import a509.sai42.integration.support.ApiCallRecorder;
import a509.sai42.integration.support.ApiCallRequest;
import a509.sai42.support.IntegrationTest;
import a509.sai42.user.User;
import a509.sai42.user.UserRepository;
import tools.jackson.databind.json.JsonMapper;

/**
 * 실제 프로필 조회(API 명세 3.13, ERD 051~056). 조회 규칙만 보려고 확정 프로필을 DB에 직접 넣는다
 * (확정 서비스와 함께 보는 테스트는 ProfileFinalizerTest).
 */
@IntegrationTest
class DbCompanyProfileQueryServiceTest {

	private static final Instant BASIS_AT = Instant.parse("2026-10-30T00:00:00Z");

	@Autowired
	DbCompanyProfileQueryService service;

	@Autowired
	JdbcTemplate jdbc;

	@Autowired
	ApiCallRecorder apiCallRecorder;

	@Autowired
	CompanyRepository companies;

	@Autowired
	UserRepository users;

	@Autowired
	TransactionTemplate transactionTemplate;

	@Autowired
	JsonMapper jsonMapper;

	private UUID companyId;

	@BeforeEach
	void setUp() {
		companyId = createCompany();
	}

	@Test
	void 확정_프로필이_없으면_정보_준비_중이다() {
		assertThat(service.findLatestProfile(companyId, DataBasis.COMPANY_SHARED)).isEmpty();
		assertThat(service.findLatestProfileVersion(companyId, DataBasis.COMPANY_SHARED)).isEmpty();
		assertThat(service.findPerformanceRecords(companyId, DataBasis.COMPANY_SHARED)).isEmpty();
	}

	@Test
	void 최신_확정_프로필의_항목_출처_기준일_검증_상태_근거를_돌려준다() {
		UUID observation = observation("FSC", "GetCorpBasicInfoService_V2", ProfileFields.COMPANY_NAME, "\"테스트기업\"",
			"VERIFIED");
		Revision revision = revision(DataBasis.COMPANY_SHARED, 1, frozen(List.of(), List.of()));
		UUID value = value(revision, ProfileFields.COMPANY_NAME, "\"테스트기업\"", LocalDate.parse("2026-10-20"),
			"RESOLVED", 0);
		source(value, observation, null, "PRIMARY");
		UUID evidence = revisionEvidence(revision, evidence(observation, null, "AVAILABLE"));
		UUID missing = value(revision, ProfileFields.ANNUAL_REVENUE, "\"\"", null, "INSUFFICIENT", 1);
		source(missing, observation("NTS", "nts-businessman", ProfileFields.ANNUAL_REVENUE, "\"\"", "UNKNOWN"), null,
			"PRIMARY");

		CompanyProfileSnapshot profile = service.findLatestProfile(companyId, DataBasis.COMPANY_SHARED).orElseThrow();

		assertThat(profile.revisionId()).isEqualTo(revision.id());
		assertThat(profile.profileVersion()).isEqualTo(1);
		assertThat(profile.profileHash()).isEqualTo("hash-1");
		assertThat(profile.basisAt()).isEqualTo(BASIS_AT);
		assertThat(profile.missingInformation()).containsExactly(ProfileFields.ANNUAL_REVENUE);
		ProfileItem name = profile.item(ProfileFields.COMPANY_NAME).orElseThrow();
		assertThat(name.itemId()).isEqualTo(value);
		assertThat(name.value()).isEqualTo("테스트기업");
		assertThat(name.sourceType()).isEqualTo("FSC_CORP_OUTLINE");
		assertThat(name.effectiveDate()).isEqualTo(LocalDate.parse("2026-10-20"));
		assertThat(name.verificationStatus()).isEqualTo("PUBLIC_SOURCE_CONFIRMED");
		assertThat(name.evidenceIds()).containsExactly(evidence);
	}

	@Test
	void 최신은_같은_근거_범위의_가장_큰_확정_버전이고_미확정_버전은_보지_않는다() {
		Revision first = revision(DataBasis.COMPANY_SHARED, 1, frozen(List.of(), List.of()));
		Revision second = revision(DataBasis.COMPANY_SHARED, 2, frozen(List.of(), List.of()));
		revision(DataBasis.PUBLIC_ONLY, 3, frozen(List.of(), List.of()));
		draftRevision(DataBasis.COMPANY_SHARED, 4);

		assertThat(service.findLatestProfileVersion(companyId, DataBasis.COMPANY_SHARED)).hasValue(2);
		assertThat(service.findLatestProfileVersion(companyId, DataBasis.PUBLIC_ONLY)).hasValue(3);
		assertThat(service.findProfile(companyId, DataBasis.COMPANY_SHARED, first.id())).isPresent();
		assertThat(service.findProfile(companyId, DataBasis.COMPANY_SHARED, second.id()).orElseThrow().profileVersion())
			.isEqualTo(2);
	}

	@Test
	void 다른_기업_다른_근거_범위_미확정_버전은_찾지_않는다() {
		Revision shared = revision(DataBasis.COMPANY_SHARED, 1, frozen(List.of(), List.of()));
		UUID draft = draftRevision(DataBasis.COMPANY_SHARED, 2);
		UUID otherCompany = createCompany();

		assertThat(service.findProfile(otherCompany, DataBasis.COMPANY_SHARED, shared.id())).isEmpty();
		assertThat(service.findProfile(companyId, DataBasis.PUBLIC_ONLY, shared.id())).isEmpty();
		assertThat(service.findProfile(companyId, DataBasis.COMPANY_SHARED, draft)).isEmpty();
		assertThat(service.findPerformanceSnapshot(otherCompany, DataBasis.COMPANY_SHARED, shared.id())).isEmpty();
	}

	@Test
	void 회원_보완_항목은_회원_확인_출처로_보인다() {
		UUID supplement = supplement(UUID.randomUUID(), 1, "ACTIVE", "VERIFIED");
		Revision revision = revision(DataBasis.COMPANY_SHARED, 1, frozen(List.of(), List.of()));
		UUID value = value(revision, ProfileFields.EMPLOYEE_COUNT, "42", null, "RESOLVED", 0);
		source(value, null, supplement, "PRIMARY");

		ProfileItem item = service.findLatestProfile(companyId, DataBasis.COMPANY_SHARED).orElseThrow()
			.item(ProfileFields.EMPLOYEE_COUNT).orElseThrow();

		assertThat(item.value()).isEqualTo(42);
		assertThat(item.sourceType()).isEqualTo("USER_SUPPLEMENT");
		assertThat(item.verificationStatus()).isEqualTo("MEMBER_CONFIRMED");
	}

	@Test
	void 같은_항목의_범위별_값은_각각_항목이고_범위가_없으면_빈_맵이다() {
		UUID observation = observation("FSC", "GetCorpBasicInfoService_V2", ProfileFields.COMPANY_NAME, "\"테스트기업\"",
			"VERIFIED");
		Revision revision = revision(DataBasis.COMPANY_SHARED, 1, frozen(List.of(), List.of()));
		source(value(revision, ProfileFields.COMPANY_NAME, "\"테스트기업\"", null, "RESOLVED", 0), observation, null,
			"PRIMARY");
		UUID supplement = supplement(UUID.randomUUID(), 1, "ACTIVE", "VERIFIED");
		UUID revenue2025 = value(revision, ProfileFields.ANNUAL_REVENUE,
			"{\"fiscalYear\": 2025, \"consolidation\": \"OFS\"}", "{\"amount\": 4100000000}", null, "RESOLVED", 1);
		source(revenue2025, null, supplement, "PRIMARY");
		UUID revenue2024 = value(revision, ProfileFields.ANNUAL_REVENUE,
			"{\"fiscalYear\": 2024, \"consolidation\": \"OFS\"}", "{\"amount\": 3200000000}", null, "RESOLVED", 1);
		source(revenue2024, null, supplement, "PRIMARY");
		// 2023년은 값을 확보하지 못했지만 다른 연도 값이 있으므로 missingInformation에 넣지 않는다
		UUID revenue2023 = value(revision, ProfileFields.ANNUAL_REVENUE,
			"{\"fiscalYear\": 2023, \"consolidation\": \"OFS\"}", "\"\"", null, "INSUFFICIENT", 1);
		source(revenue2023, null, supplement, "PRIMARY");

		CompanyProfileSnapshot profile = service.findLatestProfile(companyId, DataBasis.COMPANY_SHARED).orElseThrow();

		assertThat(profile.item(ProfileFields.COMPANY_NAME).orElseThrow().scope()).isEmpty();
		List<ProfileItem> revenues = profile.items(ProfileFields.ANNUAL_REVENUE);
		assertThat(revenues).extracting(ProfileItem::itemId).containsExactlyInAnyOrder(revenue2024, revenue2025);
		assertThat(revenues).extracting(item -> item.scope().get("fiscalYear")).containsExactlyInAnyOrder(2024, 2025);
		assertThat(revenues.getFirst().scope()).containsEntry("consolidation", "OFS");
		assertThat(profile.item(ProfileFields.ANNUAL_REVENUE)).isEmpty();
		assertThat(profile.missingInformation()).isEmpty();
	}

	@Test
	void 충돌_항목은_CONFLICT로_보이고_사전_버전과_값_없음_사유는_고정본에서_읽는다() {
		UUID supplement = supplement(UUID.randomUUID(), 1, "ACTIVE", "VERIFIED");
		MissingField missingSize = new MissingField(ProfileFields.COMPANY_SIZE, Reason.SOURCE_NOT_PROVIDED,
			List.of("FSC_CORP_OUTLINE"));
		Revision revision = revision(DataBasis.COMPANY_SHARED, 1,
			FrozenInputs.of("2026-10-30.v2", List.of(), List.of(), List.of(missingSize)).write(jsonMapper));
		source(value(revision, ProfileFields.EMPLOYEE_COUNT, "42", null, "CONFLICT", 0), null, supplement, "PRIMARY");

		CompanyProfileSnapshot profile = service.findLatestProfile(companyId, DataBasis.COMPANY_SHARED).orElseThrow();

		ProfileItem item = profile.item(ProfileFields.EMPLOYEE_COUNT).orElseThrow();
		assertThat(item.resolutionStatus()).isEqualTo(ResolutionStatus.CONFLICT);
		assertThat(item.verificationStatus()).isEqualTo("UNVERIFIED");
		assertThat(profile.profileFieldsVersion()).isEqualTo("2026-10-30.v2");
		assertThat(profile.missingFields()).containsExactly(missingSize);
		assertThat(profile.missingInformation()).containsExactly(ProfileFields.COMPANY_SIZE);
	}

	@Test
	void 수행_이력_스냅샷은_확정_시_고정본을_그대로_돌려준다() {
		PerformanceRecord record = new PerformanceRecord(UUID.randomUUID(), PerformanceType.PROCUREMENT_CONTRACT,
			"데이터 구축 용역", "조달청", 320_000_000L, "KRW", LocalDate.parse("2025-04-01"), LocalDate.parse("2025-12-31"),
			"G2B_CONTRACT", "PUBLIC_SOURCE_CONFIRMED", PartyRole.JOINT_MEMBER, new BigDecimal("40"),
			AmountScope.COMPANY_SHARE, AmountBasis.COMPUTED_FROM_SHARE, "G2B_CONTRACT", BASIS_AT,
			List.of(UUID.randomUUID()));
		List<SourceCoverage> coverage = List.of(
			new SourceCoverage("G2B_CONTRACT", CollectionState.PARTIAL, BASIS_AT.minusSeconds(60), "일부 기간 실패",
				List.of("period:2024-01-01/2024-01-31"), null,
				new Attempt(BASIS_AT.minusSeconds(30), CollectionState.FAILED, "시간 초과")),
			new SourceCoverage("NTIS_PROJECT", CollectionState.NOT_COLLECTED, null, null, null, null, null));
		Revision revision = revision(DataBasis.COMPANY_SHARED, 1, frozen(List.of(record), coverage));

		PerformanceSnapshot snapshot = service.findPerformanceSnapshot(companyId, DataBasis.COMPANY_SHARED,
			revision.id()).orElseThrow();

		assertThat(snapshot.revisionId()).isEqualTo(revision.id());
		assertThat(snapshot.basisAt()).isEqualTo(BASIS_AT);
		assertThat(snapshot.records()).containsExactly(record);
		assertThat(snapshot.sourceCoverage()).containsExactlyElementsOf(coverage);
		assertThat(service.findPerformanceRecords(companyId, DataBasis.COMPANY_SHARED)).containsExactly(record);
	}

	@Test
	void 근거_상태는_범위_밖_NOT_FOUND_원천_상태_연결_보완_항목_유효성으로_정한다() {
		UUID observation = observation("FSC", "GetCorpBasicInfoService_V2", ProfileFields.COMPANY_NAME, "\"x\"",
			"VERIFIED");
		UUID itemId = UUID.randomUUID();
		UUID supplementV1 = supplement(itemId, 1, "ACTIVE", "VERIFIED");
		UUID deleted = supplement(UUID.randomUUID(), 1, "DELETED", "VERIFIED");
		UUID current = supplement(UUID.randomUUID(), 1, "ACTIVE", "VERIFIED");
		Revision revision = revision(DataBasis.COMPANY_SHARED, 1, frozen(List.of(), List.of()));
		UUID available = revisionEvidence(revision, evidence(observation, null, "AVAILABLE"));
		UUID expired = revisionEvidence(revision, evidence(observation("NTS", "nts-businessman", "licenses", "\"y\"",
			"VERIFIED"), null, "EXPIRED"));
		UUID superseded = revisionEvidence(revision, evidence(null, supplementV1, "AVAILABLE"));
		supplement(itemId, 2, "ACTIVE", "VERIFIED");
		UUID deletedEvidence = revisionEvidence(revision, evidence(null, deleted, "AVAILABLE"));
		UUID memberEvidence = revisionEvidence(revision, evidence(null, current, "AVAILABLE"));
		Revision otherRevision = revision(DataBasis.COMPANY_SHARED, 2, frozen(List.of(), List.of()));
		UUID otherVersion = revisionEvidence(otherRevision, evidence(observation, null, "AVAILABLE"));
		UUID unknown = UUID.randomUUID();

		Map<UUID, EvidenceAvailability> shared = byId(service.findEvidenceAvailability(companyId,
			DataBasis.COMPANY_SHARED, revision.id(),
			List.of(available, expired, superseded, deletedEvidence, memberEvidence, otherVersion, unknown)));

		assertThat(shared.get(available).status()).isEqualTo(Status.AVAILABLE);
		assertThat(shared.get(expired).status()).isEqualTo(Status.EXPIRED);
		assertThat(shared.get(expired).sourceStatus()).isEqualTo(SourceStatus.EXPIRED);
		assertThat(shared.get(superseded).status()).isEqualTo(Status.BLOCKED);
		assertThat(shared.get(deletedEvidence).status()).isEqualTo(Status.BLOCKED);
		assertThat(shared.get(memberEvidence).status()).isEqualTo(Status.AVAILABLE);
		assertThat(shared.get(otherVersion).status()).isEqualTo(Status.NOT_FOUND);
		assertThat(shared.get(unknown).status()).isEqualTo(Status.NOT_FOUND);
		assertThat(shared.get(unknown).sourceStatus()).isNull();

		// 다른 기업으로 물으면 모두 범위 밖
		assertThat(service.findEvidenceAvailability(createCompany(), DataBasis.COMPANY_SHARED, revision.id(),
			List.of(available))).extracting(EvidenceAvailability::status).containsExactly(Status.NOT_FOUND);
	}

	@Test
	void PUBLIC_ONLY_버전에서_회원_자료_근거는_범위_밖이다() {
		UUID supplement = supplement(UUID.randomUUID(), 1, "ACTIVE", "VERIFIED");
		Revision publicOnly = revision(DataBasis.PUBLIC_ONLY, 1, frozen(List.of(), List.of()));
		UUID memberEvidence = revisionEvidence(publicOnly, evidence(null, supplement, "AVAILABLE"));

		assertThat(service.findEvidenceAvailability(companyId, DataBasis.PUBLIC_ONLY, publicOnly.id(),
			List.of(memberEvidence))).extracting(EvidenceAvailability::status).containsExactly(Status.NOT_FOUND);
	}

	// fixtures

	private record Revision(UUID id) {
	}

	private Revision revision(DataBasis dataBasis, long revisionNo, String frozenInputs) {
		UUID id = IdGenerator.newId();
		jdbc.update("""
			INSERT INTO company_profile_revisions (id, company_id, revision_no, schema_version, profile_status,
			    profile_hash, features_json, frozen_inputs_json, generation_policy_version, basis_at, finalized_at,
			    change_reason, data_basis)
			VALUES (?, ?, ?, '1', 'FINALIZED', ?, '{"schema_version":1,"collection_state":{}}'::jsonb, ?::jsonb,
			        'test', ?, ?, 'TEST', ?)
			""", id, companyId, revisionNo, "hash-" + revisionNo, frozenInputs, ts(BASIS_AT), ts(BASIS_AT),
			dataBasis.name());
		return new Revision(id);
	}

	private UUID draftRevision(DataBasis dataBasis, long revisionNo) {
		UUID id = IdGenerator.newId();
		jdbc.update("""
			INSERT INTO company_profile_revisions (id, company_id, revision_no, schema_version, profile_status,
			    profile_hash, features_json, frozen_inputs_json, generation_policy_version, basis_at, change_reason,
			    data_basis)
			VALUES (?, ?, ?, '1', 'DRAFT', 'draft', '{"schema_version":1,"collection_state":{}}'::jsonb,
			        '{}'::jsonb, 'test', ?, 'TEST', ?)
			""", id, companyId, revisionNo, ts(BASIS_AT), dataBasis.name());
		return id;
	}

	private String frozen(List<PerformanceRecord> records, List<SourceCoverage> coverage) {
		return FrozenInputs.of(records, coverage).write(jsonMapper);
	}

	private UUID value(Revision revision, String field, String valueJson, LocalDate basisDate, String status,
		int displayOrder) {
		return value(revision, field, "{}", valueJson, basisDate, status, displayOrder);
	}

	private UUID value(Revision revision, String field, String scopeJson, String valueJson, LocalDate basisDate,
		String status, int displayOrder) {
		UUID id = IdGenerator.newId();
		jdbc.update("""
			INSERT INTO resolved_profile_values (id, company_id, field_code, value_json, basis_date, scope_json,
			    resolution_method, resolution_policy_version, normalization_version, resolution_reason,
			    resolution_status, conflict_code, value_hash, finalized_at, data_basis)
			SELECT ?, company_id, ?, ?::jsonb, ?, ?::jsonb, 'SOURCE_PRIORITY', 'test', 'v1', 'test', ?, ?, 'h', ?,
			       data_basis
			FROM company_profile_revisions WHERE id = ?
			""", id, field, valueJson, basisDate == null ? null : java.sql.Date.valueOf(basisDate), scopeJson, status,
			"CONFLICT".equals(status) ? "PUBLIC_CHANGED_AFTER_CONFIRM" : null, ts(BASIS_AT), revision.id());
		jdbc.update("""
			INSERT INTO company_profile_revision_values (company_profile_revision_id, resolved_profile_value_id,
			    field_code, scope_key, display_order)
			VALUES (?, ?, ?, fn_scope_key(?::jsonb), ?)
			""", revision.id(), id, field, scopeJson, displayOrder);
		return id;
	}

	private void source(UUID valueId, UUID observationId, UUID supplementId, String role) {
		jdbc.update("""
			INSERT INTO resolved_profile_value_sources (id, resolved_profile_value_id, source_observation_id,
			    user_supplement_id, input_role, source_order)
			VALUES (?, ?, ?, ?, ?, 0)
			""", IdGenerator.newId(), valueId, observationId, supplementId, role);
	}

	private UUID observation(String sourceSystem, String serviceName, String field, String valueJson,
		String verificationStatus) {
		UUID callId = apiCallRecorder.start(ApiCallRequest.of(sourceSystem, serviceName, "op", Map.of(), Map.of()));
		UUID id = IdGenerator.newId();
		String locator = "/items/0";
		jdbc.update("""
			INSERT INTO source_observations (id, company_id, api_call_id, field_code, value_json, observed_at,
			    scope_json, normalization_version, verification_status, value_status, observation_hash,
			    record_locator, source_ref_json, source_field_path)
			VALUES (?, ?, ?, ?, ?::jsonb, ?, '{}'::jsonb, 'v1', ?, 'PRESENT', 'h', ?, ?::jsonb, '/value')
			""", id, companyId, callId, field, valueJson, ts(BASIS_AT), verificationStatus, locator,
			"{\"schema_version\":1,\"api_call_id\":\"" + callId + "\",\"record_locator\":\"" + locator
				+ "\",\"source_field_path\":\"/value\"}");
		return id;
	}

	private UUID supplement(UUID itemId, long itemVersion, String itemStatus, String verificationStatus) {
		UUID author = users.save(User.signUp("author-" + UUID.randomUUID() + "@sai42.co.kr", "작성자",
			"{bcrypt}not-used", Instant.now())).getId();
		UUID id = IdGenerator.newId();
		jdbc.update("""
			INSERT INTO user_supplements (id, company_id, author_user_id, field_code, value_json, scope_json,
			    supplement_type, verification_status, submitted_at, item_id, item_version, item_status)
			VALUES (?, ?, ?, 'employeeCount', '42'::jsonb, '{}'::jsonb, 'DIRECT_INPUT', ?, ?, ?, ?, ?)
			""", id, companyId, author, verificationStatus, ts(BASIS_AT), itemId, itemVersion, itemStatus);
		return id;
	}

	private UUID evidence(UUID observationId, UUID supplementId, String availability) {
		UUID id = IdGenerator.newId();
		jdbc.update("""
			INSERT INTO company_evidence (id, company_id, source_observation_id, user_supplement_id, evidence_type,
			    title, structured_value_json, verification_status, content_hash, availability_status)
			VALUES (?, ?, ?, ?, 'OTHER', '근거', '{}'::jsonb, 'VERIFIED', 'h', ?)
			""", id, companyId, observationId, supplementId, availability);
		return id;
	}

	private UUID revisionEvidence(Revision revision, UUID evidenceId) {
		UUID id = IdGenerator.newId();
		jdbc.update("""
			INSERT INTO company_profile_revision_evidence (id, company_profile_revision_id, company_evidence_id,
			    evidence_role, included_reason, evidence_hash)
			VALUES (?, ?, ?, 'GENERAL', 'test', 'h')
			""", id, revision.id(), evidenceId);
		return id;
	}

	private UUID createCompany() {
		String brn = String.valueOf(ThreadLocalRandom.current().nextLong(1_000_000_000L, 9_999_999_999L));
		transactionTemplate.executeWithoutResult(status -> companies.insertIfAbsent(IdGenerator.newId(), brn, "테스트"));
		return companies.findByBusinessRegistrationNo(brn).orElseThrow().getId();
	}

	private static java.sql.Timestamp ts(Instant instant) {
		return java.sql.Timestamp.from(instant);
	}

	private static Map<UUID, EvidenceAvailability> byId(List<EvidenceAvailability> results) {
		return results.stream().collect(java.util.stream.Collectors.toMap(EvidenceAvailability::revisionEvidenceId,
			result -> result));
	}
}
