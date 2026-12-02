package a509.sai42.company.api;

import java.time.Instant;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

import a509.sai42.common.domain.DataBasis;

/**
 * 프로필 버전 하나에 고정된 수행 이력과 출처별 수집 상태. 프로필은 과거 확정 버전인데 수행 이력만 최신이 섞이지 않도록
 * 같은 revisionId 기준으로 묶어 준다.
 *
 * <p>재현성: records·sourceCoverage·latestAttempt 전체를 프로필 확정 시 고정본(053 frozen_inputs_json)으로 저장하고
 * 조회 때 그대로 반환해 같은 revisionId는 항상 같은 결과다. 생성 시 검사하는 기준 시각(basisAt) 제한은
 * 고정본에 확정 이후 수집·재시도가 섞이지 않게 하는 보조 검사다.
 *
 * <p>records가 비어 있어도 sourceCoverage가 SUCCEEDED인 출처에 대해서만 "정상 0건"으로 본다.
 * 수행 이력의 출처(sourceType)는 모두 sourceCoverage에 있어야 한다.
 *
 * @param revisionId     ERD 053 company_profile_revisions.id
 * @param profileVersion ERD 053 revision_no
 * @param basisAt        ERD 053 basis_at. 이 시각 이후의 수집·재시도는 이 스냅샷에 들어오지 않는다
 * @param sourceCoverage 출처별 수집 상태. 출처는 중복되지 않는다
 */
public record PerformanceSnapshot(UUID companyId, DataBasis dataBasis, UUID revisionId, long profileVersion,
								  Instant basisAt, List<PerformanceRecord> records,
								  List<SourceCoverage> sourceCoverage) {

	public PerformanceSnapshot {
		Objects.requireNonNull(companyId, "companyId");
		Objects.requireNonNull(dataBasis, "dataBasis");
		Objects.requireNonNull(revisionId, "revisionId");
		Objects.requireNonNull(basisAt, "basisAt");
		if (profileVersion <= 0) {
			throw new IllegalArgumentException("profileVersion은 1 이상이어야 합니다.");
		}
		records = records == null ? List.of() : List.copyOf(records);
		sourceCoverage = sourceCoverage == null ? List.of() : List.copyOf(sourceCoverage);
		Set<String> sources = new HashSet<>();
		for (SourceCoverage coverage : sourceCoverage) {
			if (!sources.add(coverage.source())) {
				throw new IllegalArgumentException("sourceCoverage 출처가 중복됩니다: " + coverage.source());
			}
			if (coverage.collectedAt() != null && coverage.collectedAt().isAfter(basisAt)) {
				throw new IllegalArgumentException("프로필 기준 시각 이후 수집은 담지 않습니다: " + coverage.source());
			}
			if (coverage.latestAttempt() != null && coverage.latestAttempt().attemptedAt().isAfter(basisAt)) {
				throw new IllegalArgumentException("프로필 기준 시각 이후 시도는 담지 않습니다: " + coverage.source());
			}
		}
		for (PerformanceRecord record : records) {
			if (!sources.contains(record.sourceType())) {
				throw new IllegalArgumentException("수행 이력 출처의 수집 상태가 없습니다: " + record.sourceType());
			}
		}
	}
}
