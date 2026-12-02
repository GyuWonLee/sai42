package a509.sai42.analysis.notice;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.jdbc.core.namedparam.SqlParameterSource;

import a509.sai42.notice.attachment.NoticeAttachmentStorageLocation;

/**
 * 원문 추출 모드 1단계 첨부 범위(11-17): S3에 내려받은 공고 첨부를 역할과 무관하게 모두 PDF(원본 또는 READY 변환본)로 보낸다.
 * PDF로 보낼 수 없거나 파일 수·바이트 예산을 넘는 문서는 예전처럼 조용히 빠진다(BE2 파싱 본문은 쓰지 않는다).
 */
class NoticeExtractionDocumentsTest {

	static final UUID VERSION = UUID.fromString("00000000-0000-0000-0000-0000000000a1");
	static final Instant NOW = Instant.parse("2026-11-17T00:00:00Z");
	final NamedParameterJdbcTemplate jdbc = mock(NamedParameterJdbcTemplate.class);

	static Map<String, Object> row(String role, String name, String mime, boolean preview, long size) {
		Map<String, Object> r = new HashMap<>();
		r.put("document_id", UUID.nameUUIDFromBytes(name.getBytes()));
		r.put("role", role);
		r.put("original_name", name);
		r.put("storage_uri", NoticeAttachmentStorageLocation.toStorageUri("2026/11/" + UUID.randomUUID() + ".bin"));
		r.put("object_hash", "a".repeat(64));
		r.put("byte_size", size);
		r.put("mime_type", mime);
		if (preview) {
			r.put("pdf_uri", NoticeAttachmentStorageLocation.toStorageUri("2026/11/" + UUID.randomUUID() + ".pdf"));
			r.put("pdf_hash", "b".repeat(64));
			r.put("pdf_size", size);
		}
		return r;
	}

	RevisionNoticeDocuments documents(List<Map<String, Object>> rows, int maxFiles, long maxBytes) {
		return documents(rows, maxFiles, maxBytes, true);
	}

	@SuppressWarnings("unchecked")
	RevisionNoticeDocuments documents(List<Map<String, Object>> rows, int maxFiles, long maxBytes, boolean available) {
		when(jdbc.query(anyString(), any(SqlParameterSource.class), any(RowMapper.class))).thenAnswer(inv ->
			inv.<String>getArgument(0).contains("overall_status") ? List.of(available) : List.of(VERSION));
		when(jdbc.queryForList(anyString(), any(SqlParameterSource.class))).thenReturn(rows);
		return new RevisionNoticeDocuments(jdbc, Clock.fixed(NOW, ZoneOffset.UTC), maxFiles, maxBytes);
	}

	/** 공고 품질 BLOCKED·취소 공고는 BE2 고정 문서 포트처럼 첨부 목록이 비어 1단계를 부르지 않는다. */
	@Test
	void 품질_차단이나_취소_공고는_첨부_목록이_비어_있다() {
		var rows = List.of(row("STANDARD_NOTICE", "1. 공고문.pdf", "application/pdf", false, 100));
		var blocked = documents(rows, 20, 10_000, false);
		assertThat(blocked.available(VERSION)).isFalse();
		assertThat(blocked.named(VERSION)).isEmpty();
		assertThat(blocked.findAuthorizedFixedDocuments(VERSION, UUID.randomUUID(), 1)).isEmpty();
		assertThat(documents(rows, 20, 10_000, true).named(VERSION)).hasSize(1);
	}

	@Test
	void 역할과_무관하게_PDF로_보낼_수_있는_첨부를_모두_고르고_나머지는_조용히_뺀다() {
		var rows = List.of(
			row("STANDARD_NOTICE", "1. 공고문.pdf", "application/pdf", false, 100),
			row("SPECIFICATION_ATTACHMENT", "4. 제안요청서.hwp", "application/x-hwp", true, 200),
			row("SPECIFICATION_ATTACHMENT", "2. 평가표.pdf", "application/pdf", false, 50),
			row("SPECIFICATION_ATTACHMENT", "3. 서식.docx", "application/vnd.openxmlformats-officedocument.wordprocessingml.document", true, 30),
			row("SPECIFICATION_ATTACHMENT", "5. 별첨.zip", "application/zip", false, 70));
		var named = documents(rows, 20, 10_000).named(VERSION);

		assertThat(named).extracting(RevisionNoticeDocuments.Named::fileName)
			.containsExactly("1. 공고문.pdf", "4. 제안요청서.hwp", "2. 평가표.pdf", "3. 서식.docx");
		assertThat(named).allMatch(n -> "application/pdf".equals(n.document().mimeType()));
		assertThat(named.get(2).document().role()).isEqualTo("SPECIFICATION_ATTACHMENT");
		assertThat(documents(rows, 20, 10_000).findAuthorizedFixedDocuments(VERSION, UUID.randomUUID(), 1)).hasSize(4);
	}

	@Test
	void 파일_수나_바이트_예산을_넘는_문서는_조용히_뺀다() {
		var rows = List.of(
			row("STANDARD_NOTICE", "a.pdf", "application/pdf", false, 600),
			row("SPECIFICATION_ATTACHMENT", "b.pdf", "application/pdf", false, 600),
			row("SPECIFICATION_ATTACHMENT", "c.pdf", "application/pdf", false, 300),
			row("SPECIFICATION_ATTACHMENT", "d.pdf", "application/pdf", false, 10));
		assertThat(documents(rows, 20, 1_000).named(VERSION)).extracting(RevisionNoticeDocuments.Named::fileName)
			.containsExactly("a.pdf", "c.pdf", "d.pdf");
		assertThat(documents(rows, 2, 10_000).named(VERSION)).extracting(RevisionNoticeDocuments.Named::fileName)
			.containsExactly("a.pdf", "b.pdf");
	}
}
