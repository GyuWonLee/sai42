package a509.sai42.notice.review;

import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/**
 * 공고 버전의 현재 B안 채택 묶음 조회(검수 충돌 검사용). B안(DB-03) 테이블이 설치되면 실제 구현으로 바꾼다.
 *
 * <p>검수 승인은 검토한 채택 묶음(bundleId·pointerSeq)이 지금 채택과 같을 때만 허용한다(BE3 11-05 회신). 채택이 없으면 normalization
 * 완료 근거도 없으므로 승인하지 않는다.</p>
 */
public interface NoticeAdoptionReader {

	/** 현재 채택 묶음. 채택이 없거나 B안이 설치되지 않았으면 empty. 호출자는 002·003 잠금을 잡은 TX 안에서 부른다. */
	Optional<CurrentAdoption> current(UUID revisionId);

	/**
	 * @param bundleId   불변 채택 묶음 id
	 * @param pointerSeq 공고 버전별 채택 포인터 세대(1부터)
	 */
	record CurrentAdoption(UUID bundleId, long pointerSeq) {

		public CurrentAdoption {
			Objects.requireNonNull(bundleId, "bundleId");
			if (pointerSeq < 1) {
				throw new IllegalArgumentException("pointerSeq는 1 이상이어야 합니다.");
			}
		}
	}
}
