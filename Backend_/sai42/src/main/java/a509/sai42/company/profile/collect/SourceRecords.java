package a509.sai42.company.profile.collect;

import java.math.BigDecimal;
import java.sql.Date;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.time.temporal.ChronoUnit;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Component;

import a509.sai42.common.idempotency.RequestHasher;
import a509.sai42.collection.SourceCollector.Failed;
import a509.sai42.collection.SyncJob;
import a509.sai42.common.entity.IdGenerator;
import tools.jackson.databind.json.JsonMapper;

/**
 * 수집기 공통 적재 도구. 원천 위치(source_ref_json)를 만들고 공통 관측(ERD 049)을 넣는다.
 * <ul>
 *   <li>관측은 추가 전용이다. 같은 호출·위치·필드·범위면 ON CONFLICT DO NOTHING(재실행에도 한 번만)</li>
 *   <li>값을 못 받은 항목은 SQL NULL + value_status(NOT_PROVIDED 등)로 남긴다. 0이나 "아님"으로 바꾸지 않는다</li>
 * </ul>
 * 호출자 트랜잭션 안에서 쓴다(외부 호출은 그 밖에서 끝낸다).
 */
@Component
public class SourceRecords {

	public static final ZoneId KST = ZoneId.of("Asia/Seoul");
	public static final String PAGE_LIMIT_EXCEEDED = "PAGE_LIMIT_EXCEEDED";
	static final String NORMALIZATION_VERSION = "v1";
	private static final DateTimeFormatter BASIC_DATE = DateTimeFormatter.BASIC_ISO_DATE;

	/**
	 * 쪽·건수 안전 상한에 걸려 남은 결과를 받지 못함. 받은 것은 저장하되 작업은 완료로 두지 않는다(재시도 안 함).
	 * 수집 상태가 SUCCEEDED가 아니므로 소비자는 받지 못한 범위를 "없음"으로 해석하지 않는다.
	 */
	static Failed pageLimitExceeded(String message) {
		return new Failed(PAGE_LIMIT_EXCEEDED, message, false);
	}

	private final NamedParameterJdbcTemplate jdbc;
	private final JsonMapper jsonMapper;
	private final Clock clock;

	public SourceRecords(NamedParameterJdbcTemplate jdbc, JsonMapper jsonMapper, Clock clock) {
		this.jdbc = jdbc;
		this.jsonMapper = jsonMapper;
		this.clock = clock;
	}

	public Instant now() {
		return clock.instant().truncatedTo(ChronoUnit.MICROS);
	}

	public LocalDate today() {
		return LocalDate.now(clock.withZone(KST));
	}

	/**
	 * 원천 위치(fn_check_source_ref_json). 위치·경로는 JSON Pointer다. 행 전체를 가리키면 sourceFieldPath는 "/".
	 */
	public String sourceRef(Source source, String recordLocator, String sourceFieldPath) {
		return jsonMapper.writeValueAsString(sourceRefMap(source, recordLocator, sourceFieldPath));
	}

	public String sourceRefs(Source source, String recordLocator, String sourceFieldPath) {
		return jsonMapper.writeValueAsString(List.of(sourceRefMap(source, recordLocator, sourceFieldPath)));
	}

	private static Map<String, Object> sourceRefMap(Source source, String recordLocator, String sourceFieldPath) {
		Map<String, Object> ref = new LinkedHashMap<>();
		ref.put("schema_version", 1);
		ref.put("api_call_id", source.apiCallId().toString());
		ref.put("record_locator", recordLocator);
		ref.put("source_field_path", sourceFieldPath);
		ref.put("source_system", source.sourceSystem());
		ref.put("operation_name", source.operationName());
		return ref;
	}

	/**
	 * 공통 관측 1건. 같은 호출·위치·원천 경로·필드·범위가 이미 있으면 넣지 않는다.
	 *
	 * @return 새로 넣었으면 true
	 */
	public boolean observe(Observation observation) {
		return observe(observation, null);
	}

	/**
	 * 후보(048)에서 나온 관측 1건. 확정은 승인(APPROVED)된 후보의 관측만 쓴다(거절하면 그 후보 관측이 모두 빠진다).
	 *
	 * @param candidateId 관측을 만든 후보(049 company_match_candidate_id). 후보와 무관하면 null
	 */
	public boolean observe(Observation observation, UUID candidateId) {
		Source source = observation.source();
		String scope = jsonMapper.writeValueAsString(observation.scope());
		String value = observation.value() == null ? null : jsonMapper.writeValueAsString(observation.value());
		String hash = RequestHasher.sha256(String.join("\n", observation.fieldCode(), scope, String.valueOf(value),
			String.valueOf(observation.valueRaw()), observation.valueStatus().name(),
			String.valueOf(observation.basisDate())));
		int inserted = jdbc.update("""
			INSERT INTO source_observations (id, company_id, company_match_candidate_id, api_call_id, field_code,
			    value_raw, value_json, unit, basis_date, observed_at, scope_json, normalization_version,
			    verification_status, value_status, observation_hash, record_locator, source_ref_json, source_field_path)
			VALUES (:id, :companyId, :candidateId, :callId, :field, :raw, CAST(:value AS jsonb), :unit, :basisDate,
			        :observedAt, CAST(:scope AS jsonb), :normalization, :verification, :valueStatus, :hash, :locator,
			        CAST(:ref AS jsonb), :fieldPath)
			ON CONFLICT ON CONSTRAINT uq_source_observations DO NOTHING
			""", new MapSqlParameterSource()
			.addValue("id", IdGenerator.newId()).addValue("companyId", source.companyId())
			.addValue("candidateId", candidateId).addValue("callId", source.apiCallId()).addValue("field", observation.fieldCode())
			.addValue("raw", observation.valueRaw()).addValue("value", value).addValue("unit", observation.unit())
			.addValue("basisDate", date(observation.basisDate())).addValue("observedAt", Timestamp.from(now()))
			.addValue("scope", scope).addValue("normalization", NORMALIZATION_VERSION)
			.addValue("verification", observation.verificationStatus())
			.addValue("valueStatus", observation.valueStatus().name()).addValue("hash", hash)
			.addValue("locator", observation.recordLocator())
			.addValue("ref", sourceRef(source, observation.recordLocator(), observation.sourceFieldPath()))
			.addValue("fieldPath", observation.sourceFieldPath()));
		return inserted == 1;
	}

	/** 수집 범위의 수집 모드 키(ProfileSyncService가 ProfileSyncMode 이름을 넣는다). */
	public static final String SCOPE_MODE = "mode";

	/**
	 * 처음 구축 요청(ProfileSyncMode.INITIAL_BUILD: 가입 직후 자동 수집·재가입·관리자의 처음부터 다시 수집)으로 만든 작업인지.
	 * 수집기가 조회 범위를 정할 때 쓴다(sync 패키지를 거꾸로 참조하지 않게 이름만 비교한다).
	 */
	public static boolean initialBuild(SyncJob job) {
		return "INITIAL_BUILD".equals(job.scope().get(SCOPE_MODE));
	}

	/**
	 * 수집 범위의 사업자번호(ProfileSyncService가 scope_json에 넣은 값).
	 */
	public static String bizno(SyncJob job) {
		Object bizno = job.scope().get("bizno");
		if (bizno == null) {
			throw new IllegalStateException("수집 범위에 사업자번호가 없습니다. jobId=" + job.id());
		}
		return bizno.toString();
	}

	/**
	 * 원천 날짜(yyyyMMdd). 비었거나 형식이 다르면 null(모름).
	 */
	public static LocalDate basicDate(String raw) {
		String text = raw == null ? null : raw.strip();
		if (text == null || text.length() != 8) {
			return null;
		}
		try {
			return LocalDate.parse(text, BASIC_DATE);
		} catch (DateTimeParseException e) {
			return null;
		}
	}

	/**
	 * 원천 날짜(yyyy-MM-dd, 뒤에 시각이 붙으면 앞 10자리만). 비었거나 형식이 다르면 null(모름).
	 */
	public static LocalDate parseIsoDate(String raw) {
		String text = raw == null ? "" : raw.strip();
		if (text.length() < 10) {
			return null;
		}
		try {
			return LocalDate.parse(text.substring(0, 10));
		} catch (DateTimeParseException e) {
			return null;
		}
	}

	/**
	 * 원천 숫자(천 단위 쉼표 허용). 비었거나 숫자가 아니면 null(모름).
	 */
	public static BigDecimal decimal(String raw) {
		String text = raw == null ? "" : raw.strip().replace(",", "");
		if (text.isEmpty()) {
			return null;
		}
		try {
			return new BigDecimal(text);
		} catch (NumberFormatException e) {
			return null;
		}
	}

	public static Date date(LocalDate date) {
		return date == null ? null : Date.valueOf(date);
	}

	/**
	 * 같은 응답 행(출처·기준일·위치)에서 여러 항목을 관측할 때 쓰는 도우미. 공공 확인 값(VERIFIED)만 남긴다.
	 */
	public RowRecorder row(Source source, LocalDate basisDate, String recordLocator) {
		return new RowRecorder(source, basisDate, recordLocator);
	}

	public final class RowRecorder {

		private final Source source;
		private final LocalDate basisDate;
		private final String recordLocator;

		private RowRecorder(Source source, LocalDate basisDate, String recordLocator) {
			this.source = source;
			this.basisDate = basisDate;
			this.recordLocator = recordLocator;
		}

		/**
		 * 원문 문자열을 그대로 값으로 쓰는 항목. 빈 값이면 NOT_PROVIDED.
		 */
		public void text(String fieldCode, String value, String sourceFieldPath) {
			value(fieldCode, value, value, sourceFieldPath);
		}

		public void value(String fieldCode, Object value, String valueRaw, String sourceFieldPath) {
			observe(Observation.verified(source, fieldCode, value, valueRaw, basisDate, recordLocator,
				sourceFieldPath));
		}

		/**
		 * 범위가 있는 항목(지점 등). value가 null이면 NOT_PROVIDED.
		 */
		public void scoped(String fieldCode, Map<String, Object> scope, Object value, String valueRaw,
			String sourceFieldPath) {
			observe(new Observation(source, fieldCode, scope, value, valueRaw, null, basisDate, "VERIFIED",
				value == null ? ValueStatus.NOT_PROVIDED : ValueStatus.PRESENT, recordLocator, sourceFieldPath));
		}
	}

	/**
	 * ISO 날짜 문자열(YYYY-MM-DD). 모르면 null.
	 */
	public static String isoDate(LocalDate date) {
		return date == null ? null : date.toString();
	}

	/**
	 * 숫자만 남긴 값(법인등록번호 등). 숫자가 없으면 null.
	 */
	public static String digits(String raw) {
		if (raw == null) {
			return null;
		}
		String digits = raw.replaceAll("\\D", "");
		return digits.isEmpty() ? null : digits;
	}

	/**
	 * 코드·이름 쌍 관측값(listingStatus·taxType 등). 코드와 이름이 모두 없으면 null(모름).
	 */
	public static Map<String, Object> codeName(String code, String name) {
		if (code == null && name == null) {
			return null;
		}
		Map<String, Object> value = new LinkedHashMap<>();
		value.put("code", code);
		value.put("name", name);
		return value;
	}

	/**
	 * 상세 주소 관측값(headquartersAddress). 주소가 없으면 null(모름). 원천에 없는 칸은 null로 둔다.
	 */
	public static Map<String, Object> address(String postalCode, String address, String detail) {
		if (address == null) {
			return null;
		}
		Map<String, Object> value = new LinkedHashMap<>();
		value.put("postalCode", postalCode);
		value.put("address", address);
		value.put("detail", detail);
		return value;
	}

	/**
	 * 한 번의 외부 호출(041)과 그 결과가 귀속될 기업.
	 */
	public record Source(UUID companyId, UUID apiCallId, String sourceSystem, String operationName) {
	}

	/**
	 * ERD d_value_status. 값이 있으면 PRESENT, 원천이 비워 보냈으면 NOT_PROVIDED.
	 */
	public enum ValueStatus {
		PRESENT, NOT_PROVIDED, MASKED, UNKNOWN
	}

	/**
	 * 공통 관측 1건(ERD 049).
	 *
	 * @param fieldCode       항목 키(ProfileFields)
	 * @param scope           값의 범위. 없으면 빈 맵
	 * @param value           정규화한 값. 값이 없으면 null
	 * @param valueRaw        원천 문자열 그대로. 없으면 null
	 * @param basisDate       값의 기준일. 모르면 null
	 * @param recordLocator   응답 안 행 위치(JSON Pointer)
	 * @param sourceFieldPath 행 안 원천 필드 경로(JSON Pointer)
	 */
	public record Observation(Source source, String fieldCode, Map<String, Object> scope, Object value,
							  String valueRaw, String unit, LocalDate basisDate, String verificationStatus,
							  ValueStatus valueStatus, String recordLocator, String sourceFieldPath) {

		/**
		 * 범위 없는 공공 확인 값. value가 null이면 NOT_PROVIDED로 남긴다.
		 */
		public static Observation verified(Source source, String fieldCode, Object value, String valueRaw,
			LocalDate basisDate, String recordLocator, String sourceFieldPath) {
			return new Observation(source, fieldCode, Map.of(), value, valueRaw, null, basisDate, "VERIFIED",
				value == null ? ValueStatus.NOT_PROVIDED : ValueStatus.PRESENT, recordLocator, sourceFieldPath);
		}
	}
}
