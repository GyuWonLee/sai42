package a509.sai42.integration.storage;

import java.time.Duration;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * @param type               local(로컬 폴더) 또는 s3
 * @param localRoot          local 저장 폴더
 * @param signingSecret      local 서명 URL HMAC 비밀값
 * @param signedUrlBase      local 서명 URL의 앱 주소. AI 컨테이너에서 접근 가능한 주소로 둔다
 * @param signedUrlMaxTtl    서명 URL 최대 유효 시간
 */
@ConfigurationProperties(prefix = "sai42.file-storage")
public record FileStorageProperties(
	String type,
	String localRoot,
	String signingSecret,
	String signedUrlBase,
	Duration signedUrlMaxTtl
) {

	public FileStorageProperties {
		type = type == null || type.isBlank() ? "local" : type;
		localRoot = localRoot == null || localRoot.isBlank() ? "./storage" : localRoot;
		signedUrlBase = signedUrlBase == null || signedUrlBase.isBlank() ? "http://localhost:8080" : signedUrlBase;
		signedUrlMaxTtl = signedUrlMaxTtl == null ? Duration.ofMinutes(10) : signedUrlMaxTtl;
	}
}
