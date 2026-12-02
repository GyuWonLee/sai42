package a509.sai42.integration.storage;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.io.ByteArrayInputStream;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.test.web.servlet.MockMvc;

import a509.sai42.support.IntegrationTest;

@IntegrationTest
@AutoConfigureMockMvc
class LocalSignedFileControllerTest {

	@Autowired
	MockMvc mockMvc;

	@Autowired
	FileStorage fileStorage;

	@Test
	void 서명_URL로_로그인_없이_원본을_읽는다() throws Exception {
		String key = storeSample();
		URI url = fileStorage.createSignedReadUrl(StorageArea.COMPANY_DOCUMENTS, key, Duration.ofMinutes(5));

		mockMvc.perform(get(url.getPath() + "?" + url.getRawQuery()))
			.andExpect(status().isOk())
			.andExpect(content().bytes("원본".getBytes(StandardCharsets.UTF_8)));
	}

	@Test
	void 다운로드_URL은_서명한_파일명으로_저장하고_파일명을_바꾸거나_빼면_거절한다() throws Exception {
		String key = storeSample();
		String name = "입찰공고 + 별첨 & 안내.pdf";
		String disposition = ContentDisposition.attachment().filename(name, StandardCharsets.UTF_8).build().toString();
		URI url = fileStorage.createSignedReadUrl(StorageArea.COMPANY_DOCUMENTS, key, Duration.ofMinutes(5), disposition);
		var response = mockMvc.perform(get(url)).andExpect(status().isOk())
			.andExpect(content().bytes("원본".getBytes(StandardCharsets.UTF_8))).andReturn().getResponse();
		var header = ContentDisposition.parse(response.getHeader(HttpHeaders.CONTENT_DISPOSITION));
		assertThat(header.isAttachment()).isTrue();
		assertThat(header.getFilename()).isEqualTo(name);
		String stripped = url.toASCIIString().replaceFirst("&disposition=[^&]+", "");
		mockMvc.perform(get(URI.create(stripped))).andExpect(status().isNotFound());
		mockMvc.perform(get(URI.create(stripped + "&disposition=inline"))).andExpect(status().isNotFound());
	}

	@Test
	void 서명이_틀리면_404로_존재를_숨긴다() throws Exception {
		String key = storeSample();
		URI url = fileStorage.createSignedReadUrl(StorageArea.COMPANY_DOCUMENTS, key, Duration.ofMinutes(5));
		String tampered = url.getRawQuery().replaceAll("signature=[^&]+", "signature=forged");

		mockMvc.perform(get(url.getPath() + "?" + tampered))
			.andExpect(status().isNotFound())
			.andExpect(jsonPath("$.error.code").value("RESOURCE_NOT_FOUND"));
	}

	@Test
	void 만료된_서명은_403_SIGNED_URL_EXPIRED다() throws Exception {
		String key = storeSample();
		URI url = fileStorage.createSignedReadUrl(StorageArea.COMPANY_DOCUMENTS, key, Duration.ofMinutes(5));
		LocalUrlSigner signer = new LocalUrlSigner("test-only-file-signing-secret-0123456789", Clock.systemUTC());
		long expired = 1_000L;
		String query = "area=COMPANY_DOCUMENTS&key=" + key + "&expires=" + expired + "&signature="
			+ signer.sign(StorageArea.COMPANY_DOCUMENTS, key, expired);

		mockMvc.perform(get(url.getPath() + "?" + query))
			.andExpect(status().isForbidden())
			.andExpect(jsonPath("$.error.code").value("SIGNED_URL_EXPIRED"));
	}

	private String storeSample() {
		String key = FileStorage.newKey(StorageArea.COMPANY_DOCUMENTS, "pdf");
		fileStorage.store(StorageArea.COMPANY_DOCUMENTS, key,
			new ByteArrayInputStream("원본".getBytes(StandardCharsets.UTF_8)), "application/pdf");
		return key;
	}
}
