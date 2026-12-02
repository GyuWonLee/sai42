package a509.sai42.company.api;

import java.util.List;
import java.util.Objects;

/**
 * 확정 프로필에서 값이 하나도 없는 항목과 그 이유. 공공 출처에서 수집하는 항목만 담는다
 * (직접 입력만 받는 항목은 담지 않는다). 범위별 누락(예: 특정 연도 매출)은 담지 않으며, `analysis` 모듈이 items(field)의 scope로 판단한다.
 *
 * @param field   항목 키(ProfileFields)
 * @param reason  값이 없는 이유
 * @param sources 이 항목을 주는 출처(SourceCoverage.source와 같은 이름). 이유를 판단한 순서대로
 */
public record MissingField(String field, Reason reason, List<String> sources) {

	public MissingField {
		Objects.requireNonNull(field, "field");
		Objects.requireNonNull(reason, "reason");
		sources = sources == null ? List.of() : List.copyOf(sources);
	}

	/**
	 * 값이 없는 이유. 여러 출처의 이유가 다르면 위에 있는 것을 고른다(값이 들어올 가능성이 큰 순서).
	 */
	public enum Reason {
		/** 출처는 응답했지만 그 값이 비어 있음(051 INSUFFICIENT). 예: 금융위 중소기업 여부 빈 값 */
		SOURCE_NOT_PROVIDED,
		/** 아직 수집하지 않았거나 수집 중. 이후 버전에서 값이 생길 수 있다 */
		NOT_COLLECTED,
		/** 마지막 수집이 최종 실패 */
		COLLECTION_FAILED,
		/** 출처 조회는 정상 완료됐지만 이 기업 자료가 없음(정상 0건). 예: 금융위 미등록 기업의 설립일 */
		NO_RECORD
	}
}
