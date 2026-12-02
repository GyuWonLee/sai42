package a509.sai42.integration.storage;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.core.io.InputStreamResource;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import a509.sai42.common.exception.BusinessException;
import a509.sai42.common.exception.CommonErrorCode;
import a509.sai42.integration.storage.LocalUrlSigner.Verification;

/**
 * local 저장소 서명 URL 읽기 경로. 인증 대신 서명·만료 시각으로 접근을 제한한다(S3 presigned URL 대체).
 * 서명이 틀리면 존재 여부를 숨기기 위해 404, 만료면 403 SIGNED_URL_EXPIRED.
 */
@RestController
@ConditionalOnProperty(prefix = "sai42.file-storage", name = "type", havingValue = "local", matchIfMissing = true)
class LocalSignedFileController {

	private final LocalFileStorage fileStorage;
	private final LocalUrlSigner signer;

	LocalSignedFileController(LocalFileStorage fileStorage, LocalUrlSigner signer) {
		this.fileStorage = fileStorage;
		this.signer = signer;
	}

	@GetMapping(LocalFileStorage.READ_PATH)
	ResponseEntity<InputStreamResource> read(
		@RequestParam String area,
		@RequestParam String key,
		@RequestParam long expires,
		@RequestParam String signature,
		@RequestParam(required = false) String disposition) {
		StorageArea storageArea = parseArea(area);
		Verification verification = signer.verify(storageArea, key, expires, signature, disposition);
		if (verification == Verification.INVALID || !storageArea.signedUrlAllowed()) {
			throw new BusinessException(CommonErrorCode.RESOURCE_NOT_FOUND);
		}
		if (verification == Verification.EXPIRED) {
			throw new BusinessException(CommonErrorCode.SIGNED_URL_EXPIRED);
		}
		if (!fileStorage.exists(storageArea, key)) {
			throw new BusinessException(CommonErrorCode.RESOURCE_NOT_FOUND);
		}
		var response = ResponseEntity.ok()
			.contentType(MediaType.APPLICATION_OCTET_STREAM)
			.cacheControl(CacheControl.noStore());
		if (disposition != null) {
			response.header(HttpHeaders.CONTENT_DISPOSITION, disposition);
		}
		return response.body(new InputStreamResource(fileStorage.open(storageArea, key)));
	}

	private static StorageArea parseArea(String area) {
		try {
			return StorageArea.valueOf(area);
		} catch (IllegalArgumentException e) {
			throw new BusinessException(CommonErrorCode.RESOURCE_NOT_FOUND);
		}
	}
}
