package a509.sai42.common.outbox;

/**
 * 재분석 접수 연결부(API 명세 10.1 POST /internal/v1/reanalysis-requests와 같은 계약). `reanalysis` 모듈이 구현 빈을 제공한다.
 * `company`·`notice` outbox 발송기가 호출하며, 구현 빈이 없으면 발송기는 행을 선점하지 않고 QUEUED로 둔다.
 */
public interface ReanalysisRequestGateway {

	/**
	 * 같은 dispatchRequestId를 다시 받으면 기존 결과(DUPLICATE)를 돌려준다.
	 *
	 * @param request      요청 본문(10.1). 원문 값을 바꾸지 않은 DTO다(빠진 값은 null)
	 * @param originalJson outbox에 저장한 요청 원문(payload_json). 136 멱등 비교는 이 원문으로 하고,
	 *                     기본값 적용(affectedNoticeIds 미지정 → 빈 목록 등)은 접수 쪽에서 원문과 따로 한다
	 * @return 분석 작업 ID와 처리 방식(CREATED·DUPLICATE·MERGED·STALE_IGNORED·OBSERVED, 10.1 응답 202)
	 * @throws OutboxNotReadyException 원천(공고 분류·공고 버전·기업 프로필)이 아직 준비 전이라 지금은 받을 수 없음.
	 *                                 발송기가 시도 횟수를 세지 않고 기다렸다 다시 보낸다
	 * @throws RuntimeException        그 밖에 접수하지 못하면 던진다. 발송기가 시도 횟수를 세며 재시도하고 상한이면 FAILED
	 */
	OutboxDelivery submit(ReanalysisRequest request, String originalJson);
}
