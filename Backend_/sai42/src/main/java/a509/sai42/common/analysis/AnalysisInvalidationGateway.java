package a509.sai42.common.analysis;

/**
 * 분석 무효화 연결부(API 명세 10.2 AnalysisInvalidationService와 같은 계약). `analysis` 모듈이 구현 빈을 제공한다.
 * `company`·`notice` 모듈이 근거를 지우는 변경(문서 삭제, 직접 보완 삭제 등)과 같은 트랜잭션 안에서, 기업 행을 잠그기 전에 호출한다.
 * REQUIRES_NEW나 별도 HTTP로 나누지 않는다(실패하면 원 변경과 함께 롤백).
 */
public interface AnalysisInvalidationGateway {

	/**
	 * 같은 invalidationId를 다시 받으면 처음 결과를 돌려준다(멱등).
	 *
	 * @return 무효로 바꾼 분석 수
	 * @throws RuntimeException 무효화하지 못하면 던진다. 호출한 쪽은 503 ANALYSIS_INVALIDATION_FAILED로 전체를 되돌린다
	 */
	InvalidationResult invalidate(AnalysisInvalidation request);
}
