package a509.sai42.notice.preorder;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;

import a509.sai42.common.entity.IdGenerator;
import a509.sai42.integration.procurement.attachment.AttachmentDownloadFailure;
import a509.sai42.integration.procurement.attachment.AttachmentFetchOutcome;
import a509.sai42.notice.attachment.NoticeAttachmentStorer;
import a509.sai42.notice.attachment.NoticeAttachmentStorer.Result;
import a509.sai42.support.IntegrationTest;

/** 사전규격 첨부(021) → 022 다운로드: 현재 관측 버전만 등록, 실패 사유 대응, 저장기 없으면 아무것도 안 함. */
@IntegrationTest
class PreSpecAttachmentDownloadsTest {

	@Autowired
	JdbcTemplate jdbc;

	@Autowired
	TransactionTemplate transaction;

	@Test
	void 저장기가_없으면_아무것도_하지_않는다() {
		PreSpecAttachmentDownloads downloads = new PreSpecAttachmentDownloads(jdbc, transaction,
			new StaticListableBeanFactory().getBeanProvider(NoticeAttachmentStorer.class));

		assertThat(downloads.run(10)).isEmpty();
	}

	@Test
	void 현재_관측_버전_첨부만_022에_등록하고_결과대로_상태를_남긴다() {
		UUID spec = preSpec(2);
		UUID old = attachment(spec, 1, 1, "https://www.g2b.go.kr/old");
		UUID ok = attachment(spec, 2, 1, "https://www.g2b.go.kr/ok");
		UUID bad = attachment(spec, 2, 2, "https://www.g2b.go.kr/bad");
		NoticeAttachmentStorer storer = mock(NoticeAttachmentStorer.class);
		when(storer.storeTo(any(), any())).thenAnswer(inv -> {
			var source = inv.getArgument(1, a509.sai42.integration.procurement.attachment.NoticeAttachmentSource.class);
			return source.sourceUrl().endsWith("bad")
				? new Result.DownloadFailed(new AttachmentFetchOutcome.Failed(AttachmentDownloadFailure.NOT_FOUND, 404))
				: new Result.Stored(UUID.randomUUID());
		});
		PreSpecAttachmentDownloads downloads = new PreSpecAttachmentDownloads(jdbc, transaction,
			new StaticListableBeanFactory(Map.of("storer", storer)).getBeanProvider(NoticeAttachmentStorer.class));

		List<PreSpecAttachmentDownloads.Outcome> outcomes = downloads.run(100).stream()
			.filter(o -> List.of(documentOf(ok), documentOf(bad)).contains(o.documentId())).toList();

		assertThat(documentOf(old)).isNull();
		assertThat(outcomes).extracting(PreSpecAttachmentDownloads.Outcome::status)
			.containsExactlyInAnyOrder("DOWNLOADED", "FAILED");
		assertThat(jdbc.queryForObject("SELECT download_status FROM pre_spec_documents WHERE pre_spec_attachment_id = ?",
			String.class, bad)).isEqualTo("FAILED");
		assertThat(jdbc.queryForObject("SELECT original_name FROM pre_spec_documents WHERE pre_spec_attachment_id = ?",
			String.class, ok)).startsWith("사전규격_");
	}

	@Test
	void 연결은_PENDING이고_미연결인_022에만_한_번() {
		UUID spec = preSpec(1);
		UUID attachment = attachment(spec, 1, 1, "https://www.g2b.go.kr/x");
		UUID document = IdGenerator.newId();
		jdbc.update("""
			INSERT INTO pre_spec_documents (id, pre_spec_attachment_id, original_name, download_status, extraction_status,
			    document_status) VALUES (?, ?, 'x', 'FAILED', 'NOT_STARTED', 'ACTIVE')
			""", document, attachment);

		assertThat(PreSpecAttachmentDownloads.link(document).link(jdbc, UUID.randomUUID(), "sha")).isFalse();
	}

	private UUID documentOf(UUID attachment) {
		return jdbc.query("SELECT id FROM pre_spec_documents WHERE pre_spec_attachment_id = ?",
			(rs, n) -> rs.getObject(1, UUID.class), attachment).stream().findFirst().orElse(null);
	}

	private UUID preSpec(long version) {
		UUID id = IdGenerator.newId();
		jdbc.update("""
			INSERT INTO pre_spec (id, source_system, registration_no, observation_version, source_refs_json)
			VALUES (?, 'G2B', ?, ?, '[]'::jsonb)
			""", id, "R26BD" + UUID.randomUUID().toString().substring(0, 8), version);
		return id;
	}

	private UUID attachment(UUID spec, long version, int seq, String url) {
		UUID id = IdGenerator.newId();
		jdbc.update("""
			INSERT INTO pre_spec_attachment (id, pre_spec_id, attachment_seq, observation_version, source_url,
			    source_refs_json, observed_at) VALUES (?, ?, ?, ?, ?, '[]'::jsonb, now())
			""", id, spec, seq, version, url);
		return id;
	}
}
