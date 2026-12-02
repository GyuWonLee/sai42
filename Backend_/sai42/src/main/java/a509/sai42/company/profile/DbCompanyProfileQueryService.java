package a509.sai42.company.profile;

import java.sql.Date;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.OptionalLong;
import java.util.UUID;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import a509.sai42.common.domain.DataBasis;
import a509.sai42.company.adminchange.AdminChangeReviewRepository;
import a509.sai42.company.api.CompanyProfileQueryService;
import a509.sai42.company.api.CompanyProfileSnapshot;
import a509.sai42.company.api.EvidenceAvailability;
import a509.sai42.company.api.EvidenceAvailability.SourceStatus;
import a509.sai42.company.api.EvidenceAvailability.Status;
import a509.sai42.company.api.MissingField;
import a509.sai42.company.api.PerformanceRecord;
import a509.sai42.company.api.PerformanceSnapshot;
import a509.sai42.company.api.ProfileFields;
import a509.sai42.company.api.ProfileItem;
import a509.sai42.company.api.ProfileItem.ResolutionStatus;
import a509.sai42.company.api.RevisionEvidence;
import a509.sai42.company.profile.collect.PatentObservations;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

/**
 * 기업 프로필 조회 실제 구현(API 명세 3.13, ERD 051~056). 모든 프로필에 등록되며, 확정(FINALIZED)된 053 버전만 읽는다.
 * <ul>
 *   <li>항목: 054 → 051 대표값. 범위(scope_json)별로 한 항목이다. 범위 하나라도 값이 있는 field는 missingInformation에
 *       넣지 않고, 모든 범위가 값을 확보하지 못한(INSUFFICIENT) field와 고정본 missingFields의 field만 넣는다</li>
 *   <li>사전 버전·값 없음 사유: 053 frozen_inputs_json 고정본(profileFieldsVersion, missingFields)</li>
 *   <li>항목 출처: 052 PRIMARY 입력의 049 관측(041 api_call 출처) 또는 050 보완</li>
 *   <li>항목 근거: 그 항목의 052 입력(관측·보완)과 연결된 055를 가진 같은 버전의 056 ID</li>
 *   <li>수행 이력·수집 상태: 053 frozen_inputs_json 고정본을 그대로 반환(확정 이후 다시 계산하지 않음)</li>
 * </ul>
 * 잠금을 잡지 않는다. 확정 경합 검사는 호출자(`analysis` 최종화)가 잠금 아래에서 다시 호출해 비교한다.
 */
@Service
@Transactional(readOnly = true)
public class DbCompanyProfileQueryService implements CompanyProfileQueryService {

	static final String PUBLIC_SOURCE_CONFIRMED = "PUBLIC_SOURCE_CONFIRMED";
	static final String MEMBER_CONFIRMED = "MEMBER_CONFIRMED";
	static final String UNVERIFIED = "UNVERIFIED";
	// v4 이전 확정본의 KIPRIS 이름 일치 특허(회원 확인 전, patentCandidates 등). 기업 근거로 쓰지 않는다
	static final String CANDIDATE = "CANDIDATE";
	static final String KIPRIS_PATENT = "KIPRIS_PATENT";

	private static final TypeReference<Map<String, Object>> SCOPE = new TypeReference<>() {
	};
	private static final String REVISION_COLUMNS = """
		id, revision_no, profile_hash, basis_at, frozen_inputs_json::text AS frozen_inputs
		""";

	private final NamedParameterJdbcTemplate jdbc;
	private final JsonMapper jsonMapper;
	private final RevisionEvidenceRepository revisionEvidence;

	// 다른 모듈 테스트가 직접 만드는 생성자(근거 저장소는 같은 jdbc로 만든다)
	public DbCompanyProfileQueryService(NamedParameterJdbcTemplate jdbc, JsonMapper jsonMapper) {
		this(jdbc, jsonMapper, new RevisionEvidenceRepository(jdbc));
	}

	@Autowired
	DbCompanyProfileQueryService(NamedParameterJdbcTemplate jdbc, JsonMapper jsonMapper,
		RevisionEvidenceRepository revisionEvidence) {
		this.jdbc = jdbc;
		this.jsonMapper = jsonMapper;
		this.revisionEvidence = revisionEvidence;
	}

	@Override
	public Optional<CompanyProfileSnapshot> findLatestProfile(UUID companyId, DataBasis dataBasis) {
		return latestRevision(companyId, dataBasis).map(revision -> toSnapshot(companyId, dataBasis, revision));
	}

	@Override
	public OptionalLong findLatestProfileVersion(UUID companyId, DataBasis dataBasis) {
		return latestRevision(companyId, dataBasis).map(revision -> OptionalLong.of(revision.revisionNo()))
			.orElse(OptionalLong.empty());
	}

	@Override
	public List<PerformanceRecord> findPerformanceRecords(UUID companyId, DataBasis dataBasis) {
		return latestRevision(companyId, dataBasis).map(revision -> frozen(revision).records()).orElse(List.of());
	}

	@Override
	public Optional<CompanyProfileSnapshot> findProfile(UUID companyId, DataBasis dataBasis, UUID revisionId) {
		return revision(companyId, dataBasis, revisionId).map(revision -> toSnapshot(companyId, dataBasis, revision));
	}

	@Override
	public Optional<PerformanceSnapshot> findPerformanceSnapshot(UUID companyId, DataBasis dataBasis,
		UUID revisionId) {
		return revision(companyId, dataBasis, revisionId).map(revision -> {
			FrozenInputs frozen = frozen(revision);
			return new PerformanceSnapshot(companyId, dataBasis, revision.id(), revision.revisionNo(),
				revision.basisAt(), frozen.records(), frozen.sourceCoverage());
		});
	}

	/**
	 * 요청한 056 ID마다 현재 사용 가능 여부(EvidenceAvailability 경계). 먼저 조회 허용 범위(같은 기업·요청한 확정 버전·
	 * dataBasis 정책)를 보고, 범위 밖은 NOT_FOUND다. 범위 안이면 055 원천 상태와 연결 보완 항목의 현재 유효성을 본다.
	 * 연결 기업 문서 삭제 여부는 문서 삭제 기능과 함께 검사를 추가한다.
	 */
	@Override
	public List<EvidenceAvailability> findEvidenceAvailability(UUID companyId, DataBasis dataBasis, UUID revisionId,
		Collection<UUID> revisionEvidenceIds) {
		if (revisionEvidenceIds.isEmpty()) {
			return List.of();
		}
		Map<UUID, EvidenceRow> rows = revision(companyId, dataBasis, revisionId)
			.map(revision -> evidenceRows(revision.id(), companyId, revisionEvidenceIds))
			.orElse(Map.of());
		return revisionEvidenceIds.stream().map(id -> availability(id, rows.get(id), dataBasis)).toList();
	}

	/**
	 * 요청한 056 ID마다 고정 내용(RevisionEvidence 경계). 범위는 findEvidenceAvailability와 같다(확정 버전·같은 기업,
	 * PUBLIC_ONLY면 회원 자료 근거 제외). field는 이 버전의 해시 입력(canonical_text) 첫 줄이고, 되찾지 못한 옛 근거만 055 값을 쓴다.
	 */
	@Override
	public List<RevisionEvidence> findRevisionEvidence(UUID companyId, DataBasis dataBasis, UUID revisionId,
		Collection<UUID> revisionEvidenceIds) {
		Set<UUID> ids = new LinkedHashSet<>(revisionEvidenceIds);
		if (ids.size() > MAX_REVISION_EVIDENCE) {
			throw new IllegalArgumentException("근거 ID는 한 번에 " + MAX_REVISION_EVIDENCE + "개까지 조회합니다.");
		}
		if (ids.isEmpty()) {
			return List.of();
		}
		Map<UUID, RevisionEvidenceRepository.Row> rows = revision(companyId, dataBasis, revisionId)
			.map(revision -> revisionEvidence.find(companyId, revision.id(), ids).stream()
				.collect(Collectors.toMap(RevisionEvidenceRepository.Row::id, row -> row)))
			.orElse(Map.of());
		return ids.stream().map(id -> {
			RevisionEvidenceRepository.Row row = rows.get(id);
			// PUBLIC_ONLY는 공개 원천 근거만 조회할 수 있다(findEvidenceAvailability와 같은 범위)
			if (row == null || (dataBasis == DataBasis.PUBLIC_ONLY && row.supplementId() != null)) {
				return RevisionEvidence.notFound(id);
			}
			return new RevisionEvidence(id, RevisionEvidence.Status.FOUND, content(row));
		}).toList();
	}

	private RevisionEvidence.Content content(RevisionEvidenceRepository.Row row) {
		String field = row.canonicalText() == null ? row.storedField()
			: row.canonicalText().substring(0, row.canonicalText().indexOf('\n'));
		Map<String, Object> scope = row.scopeJson() == null ? null : jsonMapper.readValue(row.scopeJson(), SCOPE);
		return new RevisionEvidence.Content(row.evidenceType(), row.title(), field, scope == null ? Map.of() : scope,
			row.valueJson() == null ? null : jsonMapper.readValue(row.valueJson(), Object.class), row.canonicalText(),
			row.evidenceHash(), source(row));
	}

	private RevisionEvidence.Source source(RevisionEvidenceRepository.Row row) {
		if (row.supplementId() == null) {
			return new RevisionEvidence.Source(RevisionEvidence.Kind.PUBLIC_SOURCE,
				ProfileSourceTypes.ofApiCall(row.sourceSystem(), row.serviceName()), row.observedAt(), null, null, null,
				null, null);
		}
		if (!"DOCUMENT_REVIEW".equals(row.supplementType())) {
			return new RevisionEvidence.Source(RevisionEvidence.Kind.MEMBER_INPUT, null, null, row.itemId(), null, null,
				null, null);
		}
		return new RevisionEvidence.Source(RevisionEvidence.Kind.DOCUMENT_REVIEW, null, null, row.itemId(),
			row.documentId(), row.extractionId(),
			row.locationJson() == null ? null : jsonMapper.readValue(row.locationJson(), SCOPE), row.rawText());
	}

	private static EvidenceAvailability availability(UUID id, EvidenceRow row, DataBasis dataBasis) {
		// PUBLIC_ONLY는 공개 원천 근거만 조회할 수 있다(회원 자료 근거는 범위 밖)
		if (row == null || (dataBasis == DataBasis.PUBLIC_ONLY && row.supplementId() != null)) {
			return new EvidenceAvailability(id, Status.NOT_FOUND, null, null);
		}
		SourceStatus source = SourceStatus.valueOf(row.availabilityStatus());
		if (source != SourceStatus.AVAILABLE) {
			return new EvidenceAvailability(id, Status.valueOf(source.name()), source, null);
		}
		if (row.supplementId() != null && !row.supplementCurrent()) {
			return new EvidenceAvailability(id, Status.BLOCKED, source, "연결 보완 항목이 삭제되었거나 새 버전으로 바뀌었습니다.");
		}
		if (row.held()) {
			return new EvidenceAvailability(id, Status.BLOCKED, source, "관리자 변경으로 새 관리자의 재확인을 기다리는 항목입니다.");
		}
		if (row.excluded()) {
			return new EvidenceAvailability(id, Status.BLOCKED, source, "회원이 지운 자동 수집 항목입니다.");
		}
		return new EvidenceAvailability(id, Status.AVAILABLE, source, null);
	}

	private Map<UUID, EvidenceRow> evidenceRows(UUID revisionId, UUID companyId, Collection<UUID> ids) {
		// 보완 항목은 같은 item_id의 최신 버전이 이 행이고 ACTIVE일 때만 현재 유효하다.
		// 자동 수집 근거는 그 대상을 회원이 지웠으면(company_profile_exclusions) 차단한다. 원천은 그대로라 SOURCE_DELETED가 아니다
		List<EvidenceRow> rows = jdbc.query("""
			SELECT re.id, e.availability_status, e.user_supplement_id,
			       (u.id IS NOT NULL AND u.item_status = 'ACTIVE' AND NOT EXISTS (
			           SELECT 1 FROM user_supplements newer
			           WHERE newer.company_id = u.company_id AND newer.item_id = u.item_id
			             AND newer.item_version > u.item_version)) AS supplement_current,
			       %s AS held,
			       %s AS excluded
			FROM company_profile_revision_evidence re
			JOIN company_evidence e ON e.id = re.company_evidence_id
			LEFT JOIN user_supplements u ON u.id = e.user_supplement_id
			LEFT JOIN source_observations o ON o.id = e.source_observation_id
			WHERE re.company_profile_revision_id = :revisionId AND e.company_id = :companyId AND re.id IN (:ids)
			""".formatted(AdminChangeReviewRepository.heldItem("u"),
				ProfileExclusionRepository.excludedEvidence(PatentObservations.RECORD_FIELD)),
			new MapSqlParameterSource().addValue("revisionId", revisionId).addValue("companyId", companyId)
			.addValue("ids", ids), (rs, rowNum) -> new EvidenceRow(rs.getObject("id", UUID.class),
			rs.getString("availability_status"), rs.getObject("user_supplement_id", UUID.class),
			rs.getBoolean("supplement_current"), rs.getBoolean("held"), rs.getBoolean("excluded")));
		return rows.stream().collect(Collectors.toMap(EvidenceRow::id, row -> row));
	}

	private Optional<Revision> latestRevision(UUID companyId, DataBasis dataBasis) {
		return jdbc.query("SELECT " + REVISION_COLUMNS + """
				FROM company_profile_revisions
				WHERE company_id = :companyId AND data_basis = :dataBasis AND profile_status = 'FINALIZED'
				  AND content_purged_at IS NULL
				ORDER BY revision_no DESC
				LIMIT 1
				""", params(companyId, dataBasis), DbCompanyProfileQueryService::revisionRow)
			.stream().findFirst();
	}

	// 마지막 회원이 떠난 기업 정리로 내용을 비운 확정본(content_purged_at)은 없는 것으로 본다
	private Optional<Revision> revision(UUID companyId, DataBasis dataBasis, UUID revisionId) {
		return jdbc.query("SELECT " + REVISION_COLUMNS + """
				FROM company_profile_revisions
				WHERE id = :revisionId AND company_id = :companyId AND data_basis = :dataBasis
				  AND profile_status = 'FINALIZED'
				  AND content_purged_at IS NULL
				""", params(companyId, dataBasis).addValue("revisionId", revisionId),
				DbCompanyProfileQueryService::revisionRow)
			.stream().findFirst();
	}

	private CompanyProfileSnapshot toSnapshot(UUID companyId, DataBasis dataBasis, Revision revision) {
		List<ValueRow> values = jdbc.query("""
			SELECT v.id, v.field_code, v.scope_json::text AS scope_json, v.value_json::text AS value_json, v.basis_date,
			       v.resolution_status, v.resolution_method
			FROM company_profile_revision_values rv
			JOIN resolved_profile_values v ON v.id = rv.resolved_profile_value_id
			WHERE rv.company_profile_revision_id = :revisionId
			ORDER BY rv.display_order, rv.field_code, rv.scope_key
			""", new MapSqlParameterSource("revisionId", revision.id()), (rs, rowNum) -> new ValueRow(
			rs.getObject("id", UUID.class), rs.getString("field_code"), rs.getString("scope_json"),
			rs.getString("value_json"), localDate(rs.getDate("basis_date")), rs.getString("resolution_status"),
			rs.getString("resolution_method")));
		Map<UUID, List<SourceRow>> sources = sources(values.stream().map(ValueRow::id).toList());
		Map<UUID, List<UUID>> evidenceByInput = evidenceByInput(revision.id());

		List<ProfileItem> items = new ArrayList<>();
		List<String> insufficient = new ArrayList<>();
		for (ValueRow value : values) {
			List<SourceRow> inputs = sources.getOrDefault(value.id(), List.of());
			Optional<SourceRow> primary = inputs.stream().filter(SourceRow::primary).findFirst();
			if ("INSUFFICIENT".equals(value.resolutionStatus()) || primary.isEmpty()) {
				insufficient.add(value.fieldCode());
				continue;
			}
			List<UUID> evidenceIds = inputs.stream()
				.flatMap(input -> evidenceByInput.getOrDefault(input.inputId(), List.of()).stream())
				.distinct().toList();
			items.add(new ProfileItem(value.id(), value.fieldCode(), jsonMapper.readValue(value.scopeJson(), SCOPE),
				jsonMapper.readValue(value.valueJson(), Object.class), primary.get().sourceType(), value.basisDate(),
				verificationStatus(value, primary.get()), evidenceIds,
				ResolutionStatus.valueOf(value.resolutionStatus())));
		}
		FrozenInputs frozen = frozen(revision);
		List<String> resolvedFields = items.stream().map(ProfileItem::field).toList();
		List<String> missing = Stream.concat(frozen.missingFields().stream().map(MissingField::field),
				insufficient.stream())
			.distinct().filter(field -> !resolvedFields.contains(field)).toList();
		return new CompanyProfileSnapshot(companyId, dataBasis, revision.id(), revision.revisionNo(),
			revision.profileHash(), revision.basisAt(), items, missing, frozen.profileFieldsVersion(),
			frozen.missingFields());
	}

	private static String verificationStatus(ValueRow value, SourceRow primary) {
		if (KIPRIS_PATENT.equals(primary.sourceType())) {
			// 빈 범위 patents만 확인된 특허다(회원 직접 입력 patents는 보완값이라 여기 오지 않는다).
			// v5는 특허고객번호로 받은 등록 특허(관측 VERIFIED)라 공공 출처 확인, v4는 회원이 맞음으로 확인한 특허(MANUAL_REVIEW)다.
			// 그 밖(v4 patentCandidates, v3 이전 patents)은 후보다
			if (!ProfileFields.PATENTS.equals(value.fieldCode())) {
				return CANDIDATE;
			}
			if ("MANUAL_REVIEW".equals(value.resolutionMethod())) {
				return MEMBER_CONFIRMED;
			}
			return "VERIFIED".equals(primary.verificationStatus()) ? PUBLIC_SOURCE_CONFIRMED : CANDIDATE;
		}
		if (!"RESOLVED".equals(value.resolutionStatus()) || !"VERIFIED".equals(primary.verificationStatus())) {
			return UNVERIFIED;
		}
		return primary.supplement() ? MEMBER_CONFIRMED : PUBLIC_SOURCE_CONFIRMED;
	}

	private Map<UUID, List<SourceRow>> sources(List<UUID> valueIds) {
		if (valueIds.isEmpty()) {
			return Map.of();
		}
		List<SourceRow> rows = jdbc.query("""
			SELECT s.resolved_profile_value_id, s.input_role, s.source_observation_id, s.user_supplement_id,
			       COALESCE(o.verification_status, u.verification_status) AS verification_status,
			       a.source_system, a.service_name, u.supplement_type
			FROM resolved_profile_value_sources s
			LEFT JOIN source_observations o ON o.id = s.source_observation_id
			LEFT JOIN api_call a ON a.id = o.api_call_id
			LEFT JOIN user_supplements u ON u.id = s.user_supplement_id
			WHERE s.resolved_profile_value_id IN (:ids)
			ORDER BY s.source_order, s.id
			""", new MapSqlParameterSource("ids", valueIds), (rs, rowNum) -> {
			UUID supplementId = rs.getObject("user_supplement_id", UUID.class);
			UUID observationId = rs.getObject("source_observation_id", UUID.class);
			String sourceType = supplementId != null ? ProfileSourceTypes.ofSupplement(rs.getString("supplement_type"))
				: ProfileSourceTypes.ofApiCall(rs.getString("source_system"), rs.getString("service_name"));
			return new SourceRow(rs.getObject("resolved_profile_value_id", UUID.class),
				"PRIMARY".equals(rs.getString("input_role")), supplementId != null ? supplementId : observationId,
				supplementId != null, sourceType, rs.getString("verification_status"));
		});
		Map<UUID, List<SourceRow>> byValue = new LinkedHashMap<>();
		rows.forEach(row -> byValue.computeIfAbsent(row.valueId(), key -> new ArrayList<>()).add(row));
		return byValue;
	}

	// 관측·보완 ID → 같은 버전의 056 근거 ID
	private Map<UUID, List<UUID>> evidenceByInput(UUID revisionId) {
		Map<UUID, List<UUID>> byInput = new HashMap<>();
		jdbc.query("""
			SELECT re.id, COALESCE(e.source_observation_id, e.user_supplement_id) AS input_id
			FROM company_profile_revision_evidence re
			JOIN company_evidence e ON e.id = re.company_evidence_id
			WHERE re.company_profile_revision_id = :revisionId
			ORDER BY re.id
			""", new MapSqlParameterSource("revisionId", revisionId), rs -> {
			byInput.computeIfAbsent(rs.getObject("input_id", UUID.class), key -> new ArrayList<>())
				.add(rs.getObject("id", UUID.class));
		});
		return byInput;
	}

	private FrozenInputs frozen(Revision revision) {
		return FrozenInputs.read(jsonMapper, revision.frozenInputs());
	}

	private static MapSqlParameterSource params(UUID companyId, DataBasis dataBasis) {
		return new MapSqlParameterSource().addValue("companyId", companyId).addValue("dataBasis", dataBasis.name());
	}

	private static Revision revisionRow(ResultSet rs, int rowNum) throws SQLException {
		return new Revision(rs.getObject("id", UUID.class), rs.getLong("revision_no"), rs.getString("profile_hash"),
			rs.getObject("basis_at", OffsetDateTime.class).toInstant(), rs.getString("frozen_inputs"));
	}

	private static LocalDate localDate(Date date) {
		return date == null ? null : date.toLocalDate();
	}

	private record Revision(UUID id, long revisionNo, String profileHash, Instant basisAt, String frozenInputs) {
	}

	private record ValueRow(UUID id, String fieldCode, String scopeJson, String valueJson, LocalDate basisDate,
							String resolutionStatus, String resolutionMethod) {
	}

	/**
	 * @param inputId 049 관측 ID 또는 050 보완 ID
	 */
	private record SourceRow(UUID valueId, boolean primary, UUID inputId, boolean supplement, String sourceType,
							 String verificationStatus) {

		SourceRow {
			Objects.requireNonNull(inputId, "inputId");
		}
	}

	/**
	 * @param held 연결 보완 항목이 관리자 변경 재확인 보류 중
	 */
	private record EvidenceRow(UUID id, String availabilityStatus, UUID supplementId, boolean supplementCurrent,
							   boolean held, boolean excluded) {
	}
}
