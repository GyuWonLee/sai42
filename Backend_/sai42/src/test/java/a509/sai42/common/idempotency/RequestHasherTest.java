package a509.sai42.common.idempotency;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;

import org.junit.jupiter.api.Test;

class RequestHasherTest {

	@Test
	void 필드_순서가_달라도_같은_해시다() {
		Map<String, Object> first = new LinkedHashMap<>();
		first.put("email", "sample-a2793a14@example.invalid");
		first.put("companyName", "사이42");
		Map<String, Object> second = new LinkedHashMap<>();
		second.put("companyName", "사이42");
		second.put("email", "sample-a2793a14@example.invalid");

		assertThat(RequestHasher.builder().add("body", first).build())
			.isEqualTo(RequestHasher.builder().add("body", second).build());
	}

	@Test
	void 파일_내용이_다르면_다른_해시다() {
		String fileA = RequestHasher.sha256(new ByteArrayInputStream("A".getBytes(StandardCharsets.UTF_8)));
		String fileB = RequestHasher.sha256(new ByteArrayInputStream("B".getBytes(StandardCharsets.UTF_8)));

		String hashA = RequestHasher.builder().add("body", Map.of("type", "CERT")).addFileHash("file", fileA).build();
		String hashB = RequestHasher.builder().add("body", Map.of("type", "CERT")).addFileHash("file", fileB).build();

		assertThat(hashA).isNotEqualTo(hashB);
	}

	@Test
	void 스트림_해시와_바이트_해시가_같다() {
		byte[] bytes = "사이42".getBytes(StandardCharsets.UTF_8);

		assertThat(RequestHasher.sha256(new ByteArrayInputStream(bytes))).isEqualTo(RequestHasher.sha256(bytes));
	}
}
