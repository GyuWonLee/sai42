package a509.sai42.integration.procurement.attachment;

import java.time.Duration;
import java.util.List;
import java.util.Locale;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * 공고 첨부 원본 다운로드 설정.
 *
 * @param allowedHosts    받을 수 있는 호스트. 같은 이름이거나 그 하위 도메인이면 허용한다(SSRF 방지).
 *                        기본값 g2b.go.kr은 나라장터 첨부 URL 기준이며 실제 원천 호스트 확인 후 조정한다
 * @param maxBytes        파일 1건 최대 크기. 넘으면 저장하지 않는다. 저장소 상한이 더 작으면 그 값을 쓴다(설정 빈에서 조정)
 * @param connectTimeout  연결 제한 시간
 * @param readTimeout     응답 헤더 수신 제한 시간
 * @param maxRedirects    따라갈 리다이렉트 최대 횟수. 리다이렉트마다 호스트를 다시 검사한다
 * @param downloadTimeout 헤더 수신 뒤 본문을 끝까지 받는 데 쓰는 전체 제한 시간. 본문 전송이 멈추거나 느려도 이 시간 안에 끝낸다
 */
@ConfigurationProperties(prefix = "integration.procurement.attachment")
public record AttachmentDownloadProperties(
		List<String> allowedHosts,
		Long maxBytes,
		Duration connectTimeout,
		Duration readTimeout,
		Integer maxRedirects,
		Duration downloadTimeout
) {

	public AttachmentDownloadProperties {
		allowedHosts = allowedHosts == null || allowedHosts.isEmpty()
			? List.of("g2b.go.kr")
			: allowedHosts.stream().map(host -> host.strip().toLowerCase(Locale.ROOT)).toList();
		maxBytes = maxBytes == null ? 100L * 1024 * 1024 : maxBytes;
		connectTimeout = connectTimeout == null ? Duration.ofSeconds(5) : connectTimeout;
		readTimeout = readTimeout == null ? Duration.ofSeconds(30) : readTimeout;
		maxRedirects = maxRedirects == null ? 3 : maxRedirects;
		downloadTimeout = downloadTimeout == null ? Duration.ofMinutes(2) : downloadTimeout;
		if (maxBytes <= 0) {
			throw new IllegalArgumentException("integration.procurement.attachment.max-bytes는 0보다 커야 합니다.");
		}
		if (maxRedirects < 0) {
			throw new IllegalArgumentException("integration.procurement.attachment.max-redirects는 0 이상이어야 합니다.");
		}
		requirePositive(connectTimeout, "connect-timeout");
		requirePositive(readTimeout, "read-timeout");
		requirePositive(downloadTimeout, "download-timeout");
	}

	/**
	 * 저장소 상한이 더 작으면 그 값으로 줄인 설정. 다운로더가 저장소보다 먼저 TOO_LARGE로 판단하게 한다.
	 */
	AttachmentDownloadProperties withStorageLimit(long storageMaxBytes) {
		if (storageMaxBytes >= maxBytes) {
			return this;
		}
		return new AttachmentDownloadProperties(allowedHosts, storageMaxBytes, connectTimeout, readTimeout,
			maxRedirects, downloadTimeout);
	}

	boolean allows(String host) {
		if (host == null || host.isBlank()) {
			return false;
		}
		String normalized = host.toLowerCase(Locale.ROOT);
		return allowedHosts.stream()
			.anyMatch(allowed -> normalized.equals(allowed) || normalized.endsWith("." + allowed));
	}

	private static void requirePositive(Duration value, String name) {
		if (value.isNegative() || value.isZero()) {
			throw new IllegalArgumentException("integration.procurement.attachment." + name + "는 0보다 커야 합니다.");
		}
	}
}
