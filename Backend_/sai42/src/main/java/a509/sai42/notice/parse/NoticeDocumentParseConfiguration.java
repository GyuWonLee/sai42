package a509.sai42.notice.parse;

import java.time.Clock;
import java.time.Duration;
import java.util.UUID;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.context.properties.bind.ConstructorBinding;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.JdbcTemplate;

import a509.sai42.integration.ai.parse.DocumentParseApiClient;
import a509.sai42.integration.storage.FileStorage;
import a509.sai42.notice.quality.DocumentProcessingRunRecorder;
import tools.jackson.databind.json.JsonMapper;

/**
 * 첫 개방은 지정한 DRAFT 버전 하나로 제한한다. 설정 누락은 시작 실패로 드러낸다.
 * {@code finalized-backfill=true}면 이미 확정된 공고(현재 확정 버전)의 문서도 파싱한다(지정 DRAFT 없이 이 모드만 켤 수 있음).
 */
@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(prefix = "sai42.notice.parse", name = "enabled", havingValue = "true")
@EnableConfigurationProperties(NoticeDocumentParseConfiguration.Properties.class)
public class NoticeDocumentParseConfiguration {

	@Bean
	NoticeDocumentParseRunner noticeDocumentParseRunner(DocumentProcessingRunRecorder recorder, JdbcTemplate jdbc,
		FileStorage storage, DocumentParseApiClient client, JsonMapper mapper, ParseResultSink sink, Clock clock,
		Properties properties) {
		return new NoticeDocumentParseRunner(recorder, jdbc, storage, client, mapper, sink, properties.settings(), clock);
	}

	@Bean
	NoticeDocumentParseScheduler noticeDocumentParseScheduler(NoticeDocumentParseRunner runner, JdbcTemplate jdbc,
		Clock clock, Properties properties, FileStorage storage) {
		return new NoticeDocumentParseScheduler(runner, jdbc, clock, properties, storage);
	}

	@ConfigurationProperties(prefix = "sai42.notice.parse")
	/**
	 * @param finalizedBackfill 확정 공고 모드: 공고(ANNOUNCEMENT)의 현재 확정 버전 문서를 파싱한다(구조화 S1과 같은 범위). 003 확정 내용은
	 *                          바꾸지 않고 006 상태·현재 파싱 선택은 결과 저장 DB 함수만 바꾼다
	 * @param maxAttempts       확정 공고 모드에서 문서당 최대 시도 수(같은 키 재접수는 새 시도 아님). 0이면 3
	 * @param retryBackoff      확정 공고 모드에서 종료 실패 뒤 새 시도까지 기다릴 시간. null이면 10분
	 * @param pollBatchSize     한 번 실행에서 결과를 확인(폴링)할 최대 시도 수. 0이면 batch-size와 같다. 접수(batch-size)를 천천히
	 *                          두더라도 이미 맡긴 작업의 결과는 더 많이 가져오도록 따로 둔다(11-15)
	 */
	public record Properties(UUID revisionId, String policyVersion, Duration signedUrlTtl, Duration pollInterval,
		Duration leaseDuration, Duration submitTimeout, Duration unconfirmedTimeout, int batchSize,
		boolean retryFormatMismatch, boolean finalizedBackfill, int maxAttempts, Duration retryBackoff,
		int pollBatchSize) {
		public Properties(UUID revisionId, String policyVersion, Duration signedUrlTtl, Duration pollInterval,
			Duration leaseDuration, Duration submitTimeout, Duration unconfirmedTimeout, int batchSize,
			boolean retryFormatMismatch, boolean finalizedBackfill, int maxAttempts, Duration retryBackoff) {
			this(revisionId, policyVersion, signedUrlTtl, pollInterval, leaseDuration, submitTimeout,
				unconfirmedTimeout, batchSize, retryFormatMismatch, finalizedBackfill, maxAttempts, retryBackoff, 0);
		}
		public Properties(UUID revisionId, String policyVersion, Duration signedUrlTtl, Duration pollInterval,
			Duration leaseDuration, Duration submitTimeout, Duration unconfirmedTimeout, int batchSize) {
			this(revisionId, policyVersion, signedUrlTtl, pollInterval, leaseDuration, submitTimeout,
				unconfirmedTimeout, batchSize, false);
		}
		public Properties(UUID revisionId, String policyVersion, Duration signedUrlTtl, Duration pollInterval,
			Duration leaseDuration, Duration submitTimeout, Duration unconfirmedTimeout, int batchSize,
			boolean retryFormatMismatch) {
			this(revisionId, policyVersion, signedUrlTtl, pollInterval, leaseDuration, submitTimeout,
				unconfirmedTimeout, batchSize, retryFormatMismatch, false, 0, null);
		}
		@ConstructorBinding
		public Properties {
			if (revisionId == null && !finalizedBackfill) {
				throw new IllegalArgumentException("notice.parse.revision-id 또는 finalized-backfill=true가 필요합니다.");
			}
			maxAttempts = maxAttempts <= 0 ? 3 : maxAttempts;
			retryBackoff = retryBackoff == null ? Duration.ofMinutes(10) : retryBackoff;
			if (retryBackoff.isNegative()) {
				throw new IllegalArgumentException("retry-backoff는 음수일 수 없습니다.");
			}
			new NoticeDocumentParseSettings(policyVersion, signedUrlTtl, pollInterval, leaseDuration, submitTimeout);
			if (unconfirmedTimeout == null || unconfirmedTimeout.compareTo(submitTimeout) <= 0) {
				throw new IllegalArgumentException("unconfirmed-timeout은 submit-timeout보다 커야 합니다.");
			}
			if (batchSize < 1 || batchSize > 20) {
				throw new IllegalArgumentException("batch-size는 1~20이어야 합니다.");
			}
			pollBatchSize = pollBatchSize == 0 ? batchSize : pollBatchSize;
			if (pollBatchSize < 1 || pollBatchSize > 50) {
				throw new IllegalArgumentException("poll-batch-size는 0(batch-size와 같음) 또는 1~50이어야 합니다.");
			}
		}

		NoticeDocumentParseSettings settings() {
			return new NoticeDocumentParseSettings(policyVersion, signedUrlTtl, pollInterval, leaseDuration, submitTimeout);
		}
	}
}
