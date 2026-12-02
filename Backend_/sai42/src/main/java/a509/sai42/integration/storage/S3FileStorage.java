package a509.sai42.integration.storage;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.Base64;
import java.util.HexFormat;
import java.util.Objects;
import java.util.regex.Pattern;

import software.amazon.awssdk.core.exception.SdkException;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.DeleteObjectRequest;
import software.amazon.awssdk.services.s3.model.GetObjectRequest;
import software.amazon.awssdk.services.s3.model.HeadObjectRequest;
import software.amazon.awssdk.services.s3.model.ListObjectsV2Request;
import software.amazon.awssdk.services.s3.model.PutObjectRequest;
import software.amazon.awssdk.services.s3.model.S3Exception;
import software.amazon.awssdk.services.s3.model.ServerSideEncryption;
import software.amazon.awssdk.services.s3.presigner.S3Presigner;
import software.amazon.awssdk.services.s3.presigner.model.GetObjectPresignRequest;

/** S3의 조건부 PUT으로 같은 키의 덮어쓰기를 방지한다. 입력은 제한 크기의 임시 파일로 중계한다. */
public class S3FileStorage implements FileStorage {

	private static final Pattern KEY = Pattern.compile("^[A-Za-z0-9][A-Za-z0-9._-]*(/[A-Za-z0-9][A-Za-z0-9._-]*)*$");
	private final S3Client client;
	private final S3Presigner presigner;
	private final S3StorageProperties properties;
	private final Duration maxTtl;

	public S3FileStorage(S3Client client, S3Presigner presigner, S3StorageProperties properties, Duration maxTtl) {
		if (maxTtl == null || maxTtl.isNegative() || maxTtl.isZero() || maxTtl.compareTo(Duration.ofDays(7)) > 0) {
			throw new IllegalArgumentException("S3 서명 URL 최대 유효 시간은 0 초과 7일 이하여야 합니다.");
		}
		this.client = client;
		this.presigner = presigner;
		this.properties = properties;
		this.maxTtl = maxTtl;
	}

	@Override
	public StoredFile store(StorageArea area, String key, InputStream content, String contentType) {
		String objectKey = objectKey(area, key);
		Path temporary = null;
		try {
			temporary = Files.createTempFile("sai42-s3-", ".upload");
			MessageDigest digest = MessageDigest.getInstance("SHA-256");
			long size = 0;
			try (InputStream in = content; OutputStream out = Files.newOutputStream(temporary)) {
				byte[] buffer = new byte[8192];
				int count;
				while ((count = in.read(buffer)) != -1) {
					if (count > properties.maxUploadBytes() - size) {
						throw new StorageException("파일 최대 업로드 크기를 초과했습니다.");
					}
					out.write(buffer, 0, count);
					digest.update(buffer, 0, count);
					size += count;
				}
			}
			byte[] hash = digest.digest();
			PutObjectRequest request = PutObjectRequest.builder().bucket(properties.bucket()).key(objectKey)
				.ifNoneMatch("*").contentType(contentType).serverSideEncryption(ServerSideEncryption.AES256)
				.checksumSHA256(Base64.getEncoder().encodeToString(hash)).build();
			client.putObject(request, RequestBody.fromFile(temporary));
			return new StoredFile(area, key, size, HexFormat.of().formatHex(hash), contentType);
		} catch (SdkException e) {
			// SDK 예외 원문은 URL·서명 헤더를 포함할 수 있으므로 상위 로그로 전달하지 않는다.
			throw new StorageException("S3 파일 저장 실패");
		} catch (IOException | NoSuchAlgorithmException e) {
			throw new StorageException("파일 업로드 준비 실패", e);
		} finally {
			if (temporary != null) {
				try {
					Files.deleteIfExists(temporary);
				} catch (IOException e) {
					throw new StorageException("업로드 임시 파일 정리 실패");
				}
			}
		}
	}

	@Override
	public InputStream open(StorageArea area, String key) {
		String objectKey = objectKey(area, key);
		try {
			return client.getObject(GetObjectRequest.builder().bucket(properties.bucket()).key(objectKey).build());
		} catch (S3Exception e) {
			if (e.statusCode() == 404 || (e.statusCode() == 403 && !exists(area, key))) {
				throw new StoredObjectNotFoundException(area, key);
			}
			throw new StorageException("S3 파일 읽기 실패");
		} catch (SdkException e) {
			throw new StorageException("S3 파일 읽기 실패");
		}
	}

	@Override
	public boolean exists(StorageArea area, String key) {
		String objectKey = objectKey(area, key);
		try {
			client.headObject(HeadObjectRequest.builder().bucket(properties.bucket()).key(objectKey).build());
			return true;
		} catch (S3Exception e) {
			if (e.statusCode() == 404) {
				return false;
			}
			// prefix 제한 ListBucket 정책에서는 없는 키의 HEAD도 403일 수 있다.
			// 허용된 정확한 prefix 조회로 없음과 권한 실패를 구분한다.
			if (e.statusCode() == 403) {
				try {
					var listed = client.listObjectsV2(ListObjectsV2Request.builder()
						.bucket(properties.bucket()).prefix(objectKey).maxKeys(1).build());
					if (listed.contents().stream().noneMatch(item -> item.key().equals(objectKey))) {
						return false;
					}
				} catch (SdkException listingFailure) {
					throw new StorageException("S3 파일 존재 확인 실패");
				}
			}
			throw new StorageException("S3 파일 존재 확인 실패");
		} catch (SdkException e) {
			throw new StorageException("S3 파일 존재 확인 실패");
		}
	}

	@Override
	public boolean delete(StorageArea area, String key) {
		if (!exists(area, key)) {
			return false;
		}
		try {
			client.deleteObject(DeleteObjectRequest.builder().bucket(properties.bucket()).key(objectKey(area, key)).build());
			return true;
		} catch (SdkException e) {
			throw new StorageException("S3 파일 삭제 실패");
		}
	}

	@Override
	public URI createSignedReadUrl(StorageArea area, String key, Duration ttl, String contentDisposition) {
		objectKey(area, key);
		if (!area.signedUrlAllowed()) {
			throw new IllegalArgumentException("해당 영역은 서명 URL을 발급하지 않습니다.");
		}
		if (ttl == null || ttl.isNegative() || ttl.isZero() || ttl.compareTo(maxTtl) > 0) {
			throw new IllegalArgumentException("서명 URL 유효 시간이 허용 범위를 벗어났습니다.");
		}
		if (!exists(area, key)) {
			throw new StoredObjectNotFoundException(area, key);
		}
		try {
			GetObjectRequest request = GetObjectRequest.builder().bucket(properties.bucket()).key(objectKey(area, key))
				.responseContentDisposition(contentDisposition).build();
			return presigner.presignGetObject(GetObjectPresignRequest.builder()
				.signatureDuration(ttl).getObjectRequest(request).build()).url().toURI();
		} catch (SdkException | java.net.URISyntaxException e) {
			throw new StorageException("S3 읽기 URL 생성 실패");
		}
	}

	private String objectKey(StorageArea area, String key) {
		Objects.requireNonNull(area, "저장 영역이 필요합니다.");
		if (key == null || !KEY.matcher(key).matches() || key.contains("..")) {
			throw new IllegalArgumentException("허용되지 않는 저장 키입니다.");
		}
		return area.prefix() + "/" + key;
	}
}
