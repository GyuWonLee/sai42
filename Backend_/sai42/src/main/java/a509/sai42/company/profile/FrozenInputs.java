package a509.sai42.company.profile;

import java.util.List;

import a509.sai42.company.api.MissingField;
import a509.sai42.company.api.PerformanceRecord;
import a509.sai42.company.api.SourceCoverage;
import tools.jackson.databind.json.JsonMapper;

/**
 * 프로필 확정 시 053 frozen_inputs_json에 고정하는 분석 입력(API 명세 3.13).
 * 확정 후에는 다시 계산하지 않고 이 고정본을 그대로 반환한다. 읽기(조회)와 쓰기(확정)가 같은 형식을 쓴다.
 *
 * <p>profileFieldsVersion·missingFields는 형식 1에 추가한 필드다(운영 저장 전 추가라 변환 없음). 없으면 null·빈 목록으로 읽는다.
 *
 * @param schemaVersion        고정본 형식 버전. 형식이 바뀌면 올리고, 읽는 쪽은 아는 버전만 해석한다
 * @param profileFieldsVersion 확정 시점의 항목 사전 버전(ProfileFields.VERSION)
 * @param records              확정 시점의 수행 이력
 * @param sourceCoverage       확정 시점의 출처별 수집 상태(latestAttempt 포함)
 * @param missingFields        확정 시점에 값이 없는 공공 수집 항목과 이유
 */
public record FrozenInputs(int schemaVersion, String profileFieldsVersion, List<PerformanceRecord> records,
						   List<SourceCoverage> sourceCoverage, List<MissingField> missingFields) {

	public static final int SCHEMA_VERSION = 1;

	public FrozenInputs {
		if (schemaVersion != SCHEMA_VERSION) {
			throw new IllegalArgumentException("지원하지 않는 frozen_inputs_json 형식입니다: " + schemaVersion);
		}
		records = records == null ? List.of() : List.copyOf(records);
		sourceCoverage = sourceCoverage == null ? List.of() : List.copyOf(sourceCoverage);
		missingFields = missingFields == null ? List.of() : List.copyOf(missingFields);
	}

	public static FrozenInputs of(String profileFieldsVersion, List<PerformanceRecord> records,
		List<SourceCoverage> sourceCoverage, List<MissingField> missingFields) {
		return new FrozenInputs(SCHEMA_VERSION, profileFieldsVersion, records, sourceCoverage, missingFields);
	}

	/**
	 * 사전 버전·값 없음 사유 없이(조회 테스트용 고정본).
	 */
	public static FrozenInputs of(List<PerformanceRecord> records, List<SourceCoverage> sourceCoverage) {
		return of(null, records, sourceCoverage, List.of());
	}

	public static FrozenInputs read(JsonMapper jsonMapper, String json) {
		return jsonMapper.readValue(json, FrozenInputs.class);
	}

	public String write(JsonMapper jsonMapper) {
		return jsonMapper.writeValueAsString(this);
	}
}
