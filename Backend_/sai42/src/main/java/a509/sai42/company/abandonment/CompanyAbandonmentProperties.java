package a509.sai42.company.abandonment;

import java.time.Duration;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * 마지막 연결 회원이 떠난 기업의 자료 정리(ERD 156). 기본값은 application.yml(sai42.company.abandonment).
 *
 * @param retention    마지막 연결 종료 뒤 자료를 남겨 두는 기간. 이 안에 다시 연결되면 정리를 취소한다
 * @param lease        작업이 대상을 집은 뒤 다른 실행이 다시 집지 않는 시간(처리 중 종료되면 이 시간 뒤 다시)
 * @param retryBackoff 정리가 실패한 뒤 다시 하기까지 기다리는 시간
 * @param batchSize    한 번에 정리하는 기업 수
 */
@ConfigurationProperties(prefix = "sai42.company.abandonment")
public record CompanyAbandonmentProperties(Duration retention, Duration lease, Duration retryBackoff, int batchSize) {
}
