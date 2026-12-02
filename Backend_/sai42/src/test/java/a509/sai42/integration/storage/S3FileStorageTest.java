package a509.sai42.integration.storage;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.HexFormat;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.http.ContentDisposition;
import org.springframework.web.util.UriComponentsBuilder;
import org.springframework.web.util.UriUtils;

import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.core.ResponseInputStream;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.http.AbortableInputStream;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.*;
import software.amazon.awssdk.services.s3.presigner.S3Presigner;

class S3FileStorageTest {
	S3Client client;
	S3Presigner presigner;
	S3FileStorage storage;

	@BeforeEach
	void setUp() {
		client = mock(S3Client.class);
		presigner = mock(S3Presigner.class);
		storage = new S3FileStorage(client, presigner,
			new S3StorageProperties("test-bucket", "ap-northeast-2", 1024L), Duration.ofMinutes(10));
	}

	@Test
	void uploadUsesConditionalWriteAndReturnsActualDigest() throws Exception {
		byte[] bytes = "document".getBytes(StandardCharsets.UTF_8);
		AtomicReference<byte[]> uploaded = new AtomicReference<>();
		when(client.putObject(any(PutObjectRequest.class), any(RequestBody.class))).thenAnswer(invocation -> {
			RequestBody body = invocation.getArgument(1);
			try (InputStream in = body.contentStreamProvider().newStream()) {
				uploaded.set(in.readAllBytes());
			}
			return PutObjectResponse.builder().build();
		});
		StoredFile result = storage.store(StorageArea.COMPANY_DOCUMENTS, "2026/10/test.pdf", new ByteArrayInputStream(bytes), "application/pdf");
		assertThat(uploaded.get()).isEqualTo(bytes);
		assertThat(result.size()).isEqualTo(bytes.length);
		assertThat(result.sha256()).isEqualTo(HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes)));
		ArgumentCaptor<PutObjectRequest> request = ArgumentCaptor.forClass(PutObjectRequest.class);
		verify(client).putObject(request.capture(), any(RequestBody.class));
		assertThat(request.getValue().key()).isEqualTo("company-documents/2026/10/test.pdf");
		assertThat(request.getValue().ifNoneMatch()).isEqualTo("*");
		assertThat(request.getValue().serverSideEncryption()).isEqualTo(ServerSideEncryption.AES256);
	}

	@Test
	void conflictingUploadFailsWithoutUnconditionalRetry() {
		when(client.putObject(any(PutObjectRequest.class), any(RequestBody.class))).thenThrow(failure(412));
		assertThatThrownBy(() -> storage.store(StorageArea.NOTICE_ATTACHMENTS, "test.pdf", new ByteArrayInputStream(new byte[1]), null))
			.isInstanceOf(StorageException.class).hasNoCause();
		verify(client, times(1)).putObject(any(PutObjectRequest.class), any(RequestBody.class));
	}

	@Test
	void oversizeAndBrokenInputNeverUpload() {
		assertThatThrownBy(() -> storage.store(StorageArea.COMPANY_DOCUMENTS, "large.pdf", new ByteArrayInputStream(new byte[1025]), null))
			.isInstanceOf(StorageException.class);
		InputStream broken = new InputStream() {
			@Override public int read() throws java.io.IOException { throw new java.io.IOException("test read failure"); }
		};
		assertThatThrownBy(() -> storage.store(StorageArea.COMPANY_DOCUMENTS, "broken.pdf", broken, null))
			.isInstanceOf(StorageException.class);
		verifyNoInteractions(client);
	}

	@Test
	void readReturnsStreamAndMissingIsDistinctFromAccessFailure() throws Exception {
		when(client.getObject(any(GetObjectRequest.class))).thenReturn(new ResponseInputStream<>(GetObjectResponse.builder().build(),
			AbortableInputStream.create(new ByteArrayInputStream(new byte[]{42}))));
		try (InputStream in = storage.open(StorageArea.COMPANY_DOCUMENTS, "a.pdf")) {
			assertThat(in.read()).isEqualTo(42);
		}
		when(client.getObject(any(GetObjectRequest.class))).thenThrow(failure(404));
		assertThatThrownBy(() -> storage.open(StorageArea.COMPANY_DOCUMENTS, "a.pdf")).isInstanceOf(StoredObjectNotFoundException.class);
		when(client.getObject(any(GetObjectRequest.class))).thenThrow(failure(403));
		when(client.headObject(any(HeadObjectRequest.class))).thenThrow(failure(403));
		when(client.listObjectsV2(any(ListObjectsV2Request.class))).thenThrow(failure(403));
		assertThatThrownBy(() -> storage.open(StorageArea.COMPANY_DOCUMENTS, "a.pdf"))
			.isExactlyInstanceOf(StorageException.class).hasNoCause();
	}

	@Test
	void prefixRestrictedMissingKeyUsesExactListing() {
		when(client.headObject(any(HeadObjectRequest.class))).thenThrow(failure(403));
		when(client.listObjectsV2(any(ListObjectsV2Request.class))).thenReturn(ListObjectsV2Response.builder().build());
		assertThat(storage.exists(StorageArea.COMPANY_DOCUMENTS, "missing.pdf")).isFalse();
		ArgumentCaptor<ListObjectsV2Request> request = ArgumentCaptor.forClass(ListObjectsV2Request.class);
		verify(client).listObjectsV2(request.capture());
		assertThat(request.getValue().prefix()).isEqualTo("company-documents/missing.pdf");
		assertThat(request.getValue().maxKeys()).isEqualTo(1);
		when(client.listObjectsV2(any(ListObjectsV2Request.class))).thenReturn(ListObjectsV2Response.builder()
			.contents(S3Object.builder().key("company-documents/missing.pdf").build()).build());
		assertThatThrownBy(() -> storage.exists(StorageArea.COMPANY_DOCUMENTS, "missing.pdf")).isExactlyInstanceOf(StorageException.class);
	}

	@Test
	void missingDeleteReturnsFalseAndExistingDeleteReturnsTrue() {
		when(client.headObject(any(HeadObjectRequest.class))).thenThrow(failure(404));
		assertThat(storage.delete(StorageArea.NOTICE_ATTACHMENTS, "a.pdf")).isFalse();
		verify(client, never()).deleteObject(any(DeleteObjectRequest.class));
		when(client.headObject(any(HeadObjectRequest.class))).thenReturn(HeadObjectResponse.builder().build());
		assertThat(storage.delete(StorageArea.NOTICE_ATTACHMENTS, "a.pdf")).isTrue();
		verify(client).deleteObject(any(DeleteObjectRequest.class));
	}

	@Test
	void unsafeKeysAndAffiliationSigningAreRejectedBeforeAwsCalls() {
		for (String key : new String[]{"../a", "/a", "a/../b", "a\\b", "a?x=1", ""}) {
			assertThatThrownBy(() -> storage.exists(StorageArea.COMPANY_DOCUMENTS, key)).isInstanceOf(IllegalArgumentException.class);
		}
		assertThatThrownBy(() -> storage.createSignedReadUrl(StorageArea.AFFILIATION_DOCUMENTS, "a.pdf", Duration.ofMinutes(1)))
			.isInstanceOf(IllegalArgumentException.class);
		verifyNoInteractions(client, presigner);
	}

	@Test
	void signedReadUrlHasRealGetSignatureAndLimitedTtlWithoutNetwork() {
		try (S3Presigner real = S3Presigner.builder().region(Region.AP_NORTHEAST_2)
			.credentialsProvider(StaticCredentialsProvider.create(AwsBasicCredentials.create("test-access-key", "test-secret-key"))).build()) {
			storage = new S3FileStorage(client, real, new S3StorageProperties("test-bucket", "ap-northeast-2", null), Duration.ofMinutes(10));
			when(client.headObject(any(HeadObjectRequest.class))).thenReturn(HeadObjectResponse.builder().build());
			URI url = storage.createSignedReadUrl(StorageArea.NOTICE_ATTACHMENTS, "a.pdf", Duration.ofMinutes(2));
			assertThat(url.getScheme()).isEqualTo("https");
			assertThat(url.getPath()).isEqualTo("/notice-attachments/a.pdf");
			assertThat(url.getQuery()).contains("X-Amz-Expires=120", "X-Amz-Signature=").doesNotContain("response-content-disposition");

			String filename = "과업지시서 + 부록(1).hwp";
			String disposition = ContentDisposition.attachment().filename(filename, StandardCharsets.UTF_8).build().toString();
			URI download = storage.createSignedReadUrl(StorageArea.NOTICE_ATTACHMENTS, "a.hwp", Duration.ofMinutes(5), disposition);
			var params = UriComponentsBuilder.fromUri(download).build().getQueryParams();
			assertThat(params.getFirst("X-Amz-Expires")).isEqualTo("300");
			assertThat(params.getFirst("X-Amz-Signature")).isNotBlank();
			String header = UriUtils.decode(params.getFirst("response-content-disposition"), StandardCharsets.UTF_8);
			assertThat(header).isEqualTo(disposition);
			assertThat(ContentDisposition.parse(header).getFilename()).isEqualTo(filename);
		}
	}

	@Test
	void invalidTtlNeverSigns() {
		for (Duration ttl : new Duration[]{Duration.ZERO, Duration.ofSeconds(-1), Duration.ofMinutes(11)}) {
			assertThatThrownBy(() -> storage.createSignedReadUrl(StorageArea.COMPANY_DOCUMENTS, "a.pdf", ttl))
				.isInstanceOf(IllegalArgumentException.class);
		}
		verifyNoInteractions(client, presigner);
	}

	private S3Exception failure(int status) {
		S3Exception.Builder builder = S3Exception.builder();
		builder.statusCode(status);
		builder.message("SDK secret URL must not reach application logs");
		return (S3Exception) builder.build();
	}
}
