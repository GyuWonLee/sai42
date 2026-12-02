package a509.sai42.integration.procurement.notice;

import java.time.Duration;
import java.util.Objects;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * 조달청 나라장터 입찰공고정보서비스({@code BidPublicInfoService}) 연동 설정.
 *
 * <p>{@code serviceKey}가 비어 있어도 애플리케이션은 기동되며, 실제 호출 시점에 실패한다.
 *
 * <p>{@code operationSuffix}는 URL 경로의 오퍼레이션명 뒤에만 붙인다(2026-11-14: 운영계정 트래픽이 새 버전
 * {@code BidPublicInfoService02}의 {@code …02} 오퍼레이션에 적용돼 있어 그쪽을 부른다). 041 호출 기록·입력 해시·수집 조건에 쓰는
 * 오퍼레이션명 상수({@code *_OPERATION})는 바꾸지 않는다(바꾸면 기존 공고가 새 버전으로 잡히거나 수집 이어받기가 막힌다).</p>
 * 레코드 기본 {@code toString}은 서비스키를 그대로 노출하므로 재정의해 마스킹한다.</p>
 */
@ConfigurationProperties(prefix = "integration.procurement.bid-notice")
public record BidNoticeApiProperties(
		String baseUrl,
		String serviceKey,
		Duration connectTimeout,
		Duration readTimeout,
		String operationSuffix
) {

	/** 접미사 없이(옛 오퍼레이션 경로) 만드는 기존 생성자. 시험과 기존 호출용. */
	public BidNoticeApiProperties(String baseUrl, String serviceKey, Duration connectTimeout, Duration readTimeout) {
		this(baseUrl, serviceKey, connectTimeout, readTimeout, "");
	}

	@org.springframework.boot.context.properties.bind.ConstructorBinding
	public BidNoticeApiProperties {
		if (baseUrl == null || baseUrl.isBlank()) {
			throw new IllegalArgumentException("integration.procurement.bid-notice.base-url은 필수입니다.");
		}
		Objects.requireNonNull(connectTimeout, "integration.procurement.bid-notice.connect-timeout은 필수입니다.");
		Objects.requireNonNull(readTimeout, "integration.procurement.bid-notice.read-timeout은 필수입니다.");
		serviceKey = serviceKey == null ? "" : serviceKey;
		operationSuffix = operationSuffix == null ? "" : operationSuffix.strip();
		if (!operationSuffix.matches("[0-9A-Za-z]*")) {
			throw new IllegalArgumentException("integration.procurement.bid-notice.operation-suffix는 영문·숫자만 됩니다: " + operationSuffix);
		}
	}

	/** URL 경로에 쓰는 오퍼레이션 이름(기록용 이름 + 접미사). */
	public String operationPath(String operation) {
		return "/" + operation + operationSuffix;
	}

	public boolean hasServiceKey() {
		return !serviceKey.isBlank();
	}

	@Override
	public String toString() {
		return "BidNoticeApiProperties[baseUrl=%s, serviceKey=%s, connectTimeout=%s, readTimeout=%s, operationSuffix=%s]"
				.formatted(baseUrl, hasServiceKey() ? SensitiveValueMasker.MASK : "(미설정)", connectTimeout, readTimeout,
					operationSuffix);
	}
}
