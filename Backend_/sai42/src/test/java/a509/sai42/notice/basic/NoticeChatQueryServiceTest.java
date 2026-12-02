package a509.sai42.notice.basic;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import java.util.*;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import tools.jackson.databind.json.JsonMapper;
import a509.sai42.notice.query.NoticeEvidenceService;
import a509.sai42.notice.query.NoticeEvidenceService.EvidenceItem;
import a509.sai42.notice.query.NoticeEvidenceService.PublicEvidence;
import a509.sai42.notice.query.NoticeEvidenceService.Status;
import a509.sai42.common.exception.BusinessException;
import a509.sai42.common.exception.CommonErrorCode;
import a509.sai42.common.response.CursorPage;
import a509.sai42.notice.query.NoticeQueryService;
import a509.sai42.notice.query.NoticeQueryService.ListQuery;
import a509.sai42.notice.query.NoticeViews.Detail;
import a509.sai42.notice.query.NoticeViews.ListItem;
import a509.sai42.notice.status.NoticeStatus;

/** Chat notice search/version delegate to API 7.1/7.2 NoticeQueryService (BE2 review). */
class NoticeChatQueryServiceTest {
    final NoticeQueryService notices = mock(NoticeQueryService.class);
    final NoticeEvidenceService evidence = mock(NoticeEvidenceService.class);
    final NoticeChatQueryService service = new NoticeChatQueryService(notices, evidence, new JsonMapper());
    final UUID user = UUID.randomUUID();

    @Test void search_uses_7_1_list_with_keyword_and_five_items() {
        var item = mock(ListItem.class);UUID id = UUID.randomUUID();
        when(item.noticeId()).thenReturn(id);when(item.title()).thenReturn("AI 100%_구축");when(item.status()).thenReturn(NoticeStatus.values()[0]);
        when(notices.list(eq(user), any())).thenReturn(new CursorPage<>(List.of(item), null, false));
        var rows = service.search(user, "100%_");
        var query = ArgumentCaptor.forClass(ListQuery.class);verify(notices).list(eq(user), query.capture());
        assertEquals("100%_", query.getValue().keyword(), "LIKE escaping is 7.1's job; keyword passes through unchanged");
        assertEquals(5, query.getValue().size());assertTrue(query.getValue().statuses().isEmpty());
        assertEquals(List.of(Map.of("id", id, "title", "AI 100%_구축", "status", NoticeStatus.values()[0].name())), rows);
    }
    @Test void blank_keyword_lists_without_filter_and_overlong_is_rejected() {
        when(notices.list(eq(user), any())).thenReturn(new CursorPage<>(List.of(), null, false));
        assertTrue(service.search(user, "  ").isEmpty());
        var query = ArgumentCaptor.forClass(ListQuery.class);verify(notices).list(eq(user), query.capture());assertNull(query.getValue().keyword());
        var error = assertThrows(BusinessException.class, () -> service.search(user, "가".repeat(81)));
        assertEquals(CommonErrorCode.VALIDATION_ERROR, error.getErrorCode());
    }
    @Test void evidence_uses_3_12_public_view_and_passes_only_available_quotes() {
        UUID notice = UUID.randomUUID(), version = UUID.randomUUID(), shown = UUID.randomUUID(), doc = UUID.randomUUID();
        var available = new EvidenceItem(shown, doc, "STANDARD_NOTICE", Status.AVAILABLE, "자격 원문", 3, 0, 5,
            Map.of("locationBasis", "DERIVED_HWPX", "paragraph", 2), "hash-1", "공고서.hwp");
        var blocked = new EvidenceItem(UUID.randomUUID(), doc, "STANDARD_NOTICE", Status.BLOCKED, null, null, null, null, null, null, null);
        var deleted = new EvidenceItem(UUID.randomUUID(), doc, "STANDARD_NOTICE", Status.DELETED, null, null, null, null, null, null, null);
        when(evidence.chatEvidence(user, notice)).thenReturn(new PublicEvidence(notice, version, "NOT_READY", List.of(available, blocked, deleted)));
        var rows = service.evidence(user, notice);
        assertEquals(1, rows.size());var row = rows.getFirst();
        assertEquals(shown, row.get("id"));assertEquals(doc, row.get("document_id"));assertEquals("자격 원문", row.get("quote_text"));
        assertEquals("hash-1", row.get("content_hash"));assertEquals(3, row.get("page_no"));assertEquals("공고서.hwp", row.get("original_name"));
        assertEquals(Map.of("locationBasis", "DERIVED_HWPX", "paragraph", 2), new JsonMapper().readValue((String) row.get("location"), Map.class));
        when(evidence.chatEvidence(user, notice)).thenThrow(new BusinessException(CommonErrorCode.STATE_CONFLICT));
        assertThrows(BusinessException.class, () -> service.evidence(user, notice), "lookup failure is not an empty source list");
    }
    @Test void latest_is_7_2_current_version_and_keeps_404_409() {
        UUID notice = UUID.randomUUID(), version = UUID.randomUUID();var detail = mock(Detail.class);
        when(detail.currentVersionId()).thenReturn(version);when(detail.noticeId()).thenReturn(notice);when(detail.title()).thenReturn("공고");
        when(notices.get(user, notice)).thenReturn(detail);
        assertEquals(version, service.latest(user, notice).get("id"));
        UUID draftOnly = UUID.randomUUID(), unknown = UUID.randomUUID();
        when(notices.get(user, draftOnly)).thenThrow(new BusinessException(CommonErrorCode.STATE_CONFLICT));
        when(notices.get(user, unknown)).thenThrow(new BusinessException(CommonErrorCode.RESOURCE_NOT_FOUND));
        assertEquals(CommonErrorCode.STATE_CONFLICT, assertThrows(BusinessException.class, () -> service.latest(user, draftOnly)).getErrorCode());
        assertEquals(CommonErrorCode.RESOURCE_NOT_FOUND, assertThrows(BusinessException.class, () -> service.latest(user, unknown)).getErrorCode());
    }
}
