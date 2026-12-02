package a509.sai42.company.api;

import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

/**
 * 기업의 현재 관심 분야(ERD 058·059). 추천 필터(REC-001)는 분석 시점이 아니라 현재 관심 분야를 쓴다.
 * 관심 분야는 기업 단위 설정이라 근거 범위(dataBasis)와 관계없이 같다.
 *
 * @param fields    기업이 고른 코드. 그룹과 그 아래 세부를 함께 고를 수 있다
 * @param updatedAt 마지막 변경 시각. 고른 적이 없으면 null
 * @param version   변경 선후 비교용 정수(updatedAt의 epoch 마이크로초). 재분석 요청 changedResource.version과 같다. 없으면 0
 */
public record CompanyInterests(UUID companyId, List<InterestField> fields, Instant updatedAt, long version) {

	public CompanyInterests {
		Objects.requireNonNull(companyId, "companyId");
		fields = List.copyOf(fields);
	}

	/**
	 * @param kind       TECH 기술(추천 필터), INDUSTRY 산업(정렬 가점)
	 * @param parentCode 세부면 그룹 코드, 그룹이면 null. 공고에 세부가 없으면 그룹 단위로 매칭한다
	 */
	public record InterestField(String code, String kind, String parentCode) {
	}
}
