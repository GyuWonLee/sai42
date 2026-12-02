package a509.sai42.company.document.processing;

import java.time.Duration;
import java.time.Instant;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * 기업 문서 처리 작업 설정. 기본값은 application.yml(sai42.document.processing), 작업 주기는 같은 곳의 interval.
 *
 * @param pollInterval      AI 상태 확인·다음 단계 재시도 간격(작업 주기와 같게 둔다)
 * @param signedUrlTtl      AI가 파일을 받는 서명 URL 유효 시간(저장소 상한 10분 이하)
 * @param lease             시도 점유 시간. AI·GMS 호출 하나가 끝날 만큼
 * @param maxAttempts       파싱 단계 문서당 최대 시도 수(첫 시도 포함, 새 시도마다 다시 파싱)
 * @param maxModelCalls     값 추출 GMS 최대 호출 수. 같은 기업의 같은 파일(내용 해시)에서 자동 재시도·다시 처리(6.12C)·지우고
 *                          다시 올린 문서를 모두 합한다
 * @param retryBackoff      다시 하기까지 기다리는 시간 × 지난 횟수
 * @param processingTimeout 접수 뒤 이 시간 안에 끝나지 않으면 실패로 본다
 * @param batchSize         한 번에 다루는 시도 수(단계마다)
 * @param indexEnabled      AI 검색 색인 등록을 할지. AI 색인 API가 준비되기 전까지 꺼 둔다(꺼져 있어도 등록 대기는 표시)
 * @param indexRetryBackoff 색인 등록 실패 뒤 다시 하기까지 기다리는 시간(횟수 제한 없음)
 * @param indexRefreshBefore 색인 만료 시각보다 이만큼 먼저 색인 전용 재파싱으로 갱신한다(AI 파싱 결과 보관 7일)
 * @param extractionEnabled 값 추출(GMS 호출)을 할지. GMS 키는 AI 대화와 같이 쓰므로, 비용 한도 장치가 생기기 전까지 꺼 둔다
 *                          (꺼져 있으면 파싱까지만 하고 추출은 켠 뒤 이어서 한다)
 */
@ConfigurationProperties(prefix = "sai42.document.processing")
record DocumentProcessingProperties(Duration pollInterval, Duration signedUrlTtl, Duration lease, int maxAttempts,
								   int maxModelCalls, Duration retryBackoff, Duration processingTimeout, int batchSize,
								   boolean indexEnabled, Duration indexRetryBackoff, Duration indexRefreshBefore,
								   boolean extractionEnabled) {

	/** times번 실패한 뒤 다시 하는 시각(간격은 실패 수만큼 늘린다). */
	Instant retryAt(Instant now, int times) {
		return now.plus(retryBackoff.multipliedBy(times));
	}

	/** 상대가 기다릴 시간(Retry-After)을 알려 줬으면 그만큼, 아니면 실패 수만큼 늘린 간격 뒤. */
	Instant retryAt(Instant now, int times, Duration retryAfter) {
		return retryAfter != null ? now.plus(retryAfter) : retryAt(now, times);
	}

	/** 접수한 지 처리 제한 시간이 지났는지. */
	boolean timedOut(Instant startedAt, Instant now) {
		return startedAt != null && startedAt.plus(processingTimeout).isBefore(now);
	}
}
