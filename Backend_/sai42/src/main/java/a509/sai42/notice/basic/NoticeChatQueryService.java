package a509.sai42.notice.basic;

import java.util.*;
import org.springframework.stereotype.Service;
import a509.sai42.common.exception.BusinessException;
import a509.sai42.common.exception.CommonErrorCode;
import a509.sai42.notice.query.NoticeEvidenceService;
import a509.sai42.notice.query.NoticeQueryService;
import a509.sai42.notice.query.NoticeQueryService.ListQuery;
import tools.jackson.databind.json.JsonMapper;

/**
 * Chat read access to public notices (BE2 package/ownership). No direct SQL on BE2 tables.
 *
 * <p>Search and current version reuse API 7.1/7.2 {@link NoticeQueryService} (6.15: the chat notice search tool uses the same
 * query method): ANNOUNCEMENT only, latest FINALIZED, 404 unknown / 409 no FINALIZED, LIKE escaping, permissions.</p>
 *
 * <p>Evidence uses {@link NoticeEvidenceService#publicEvidence} (3.12 public view). Only {@code AVAILABLE} items become chat
 * sources; BLOCKED/DELETED items carry no quote and are left out, so a later re-check sees them as withdrawn.</p>
 */
@Service
public class NoticeChatQueryService {
    static final int SEARCH_SIZE = 5;
    static final int KEYWORD_MAX = 80;
    private final NoticeQueryService notices;
    private final NoticeEvidenceService evidence;
    private final JsonMapper json;
    public NoticeChatQueryService(NoticeQueryService notices, NoticeEvidenceService evidence, JsonMapper json) {
        this.notices=notices;this.evidence=evidence;this.json=json;
    }

    /** 7.2 current public version. Throws 404 RESOURCE_NOT_FOUND or 409 STATE_CONFLICT exactly like the detail API. */
    public Map<String,Object> latest(UUID user, UUID notice) {
        var detail = notices.get(user, notice);
        Map<String,Object> row = new LinkedHashMap<>();
        row.put("id", detail.currentVersionId());row.put("notice_id", detail.noticeId());row.put("notice_title", detail.title());
        return row;
    }
    /** 3.12 public evidence of the 7.2 current version; AVAILABLE items only, in the row shape ChatSources reads. */
    public List<Map<String,Object>> evidence(UUID user, UUID notice) {
        List<Map<String,Object>> rows = new ArrayList<>();
        for (var item : evidence.chatEvidence(user, notice).items()) {
            if (item.status() != NoticeEvidenceService.Status.AVAILABLE) continue;
            Map<String,Object> row = new LinkedHashMap<>();
            row.put("id", item.evidenceId());row.put("document_id", item.documentId());row.put("quote_text", item.quoteText());
            row.put("content_hash", item.contentHash());row.put("page_no", item.pageNo());
            row.put("location", item.location() == null ? "{}" : json.writeValueAsString(item.location()));
            row.put("original_name", item.originalName());
            rows.add(row);
        }
        return rows;
    }
    /** 7.1 list with keyword only, first page of {@value #SEARCH_SIZE}. */
    public List<Map<String,Object>> search(UUID user, String keyword) {
        if (keyword != null && keyword.length()>KEYWORD_MAX) throw new BusinessException(CommonErrorCode.VALIDATION_ERROR);
        var page = notices.list(user, ListQuery.of(keyword == null || keyword.isBlank() ? null : keyword, Set.of(), null, null, SEARCH_SIZE));
        List<Map<String,Object>> rows = new ArrayList<>();
        for (var item : page.items()) {
            Map<String,Object> row = new LinkedHashMap<>();
            row.put("id", item.noticeId());row.put("title", item.title());row.put("status", item.status().name());
            rows.add(row);
        }
        return rows;
    }
}
