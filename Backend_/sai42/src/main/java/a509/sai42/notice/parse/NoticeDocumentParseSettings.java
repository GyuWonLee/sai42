package a509.sai42.notice.parse;

import java.time.Duration;
import java.util.Objects;

/**
 * 공고 문서 AI 파싱 실행기 설정. <b>모든 값에 기본값이 없다.</b> AI 전달 예시의 값(URL 유효기간·폴링 간격 등)은 운영값이 아니며,
 * 운영 값은 AI 담당자 회신(서명 URL 최소 유효기간 등)과 BE2 정책 확정 뒤 설정으로 넣는다.
 *
 * @param policyVersion  015 {@code policy_version}에 남길 BE2 처리 정책 버전
 * @param signedUrlTtl   AI에 넘길 서명 URL 유효기간. 저장소 최대 유효기간({@code signedUrlMaxTtl})을 넘으면 저장소가 거절한다
 * @param pollInterval   접수·재예약 뒤 다음 상태 조회까지의 간격
 * @param leaseDuration  폴링 한 건을 점유하는 시간(실행기가 죽으면 이 시간 뒤 다른 실행기가 다시 고른다)
 * @param submitTimeout  015 QUEUED(접수 응답 미확인)로 이 시간이 지나면 다음 접수 때 같은 키로 다시 보낸다. 접수 HTTP 호출의 최대
 *                       소요 시간(연결·응답 타임아웃 합)보다 길어야 한다. AI는 POST 응답 시간 상한을 보장하지 않으므로 운영 측정 후 정한다
 */
public record NoticeDocumentParseSettings(String policyVersion, Duration signedUrlTtl, Duration pollInterval,
										  Duration leaseDuration, Duration submitTimeout) {

	public NoticeDocumentParseSettings {
		if (policyVersion == null || policyVersion.isBlank()) {
			throw new IllegalArgumentException("policyVersion이 필요합니다.");
		}
		positive(signedUrlTtl, "signedUrlTtl");
		positive(pollInterval, "pollInterval");
		positive(leaseDuration, "leaseDuration");
		positive(submitTimeout, "submitTimeout");
	}

	private static void positive(Duration value, String name) {
		Objects.requireNonNull(value, name);
		if (value.isNegative() || value.isZero()) {
			throw new IllegalArgumentException(name + "은(는) 양수여야 합니다.");
		}
	}
}
