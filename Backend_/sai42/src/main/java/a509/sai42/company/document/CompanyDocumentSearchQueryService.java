package a509.sai42.company.document;

import java.util.*;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import a509.sai42.company.api.MembershipQueryService;

/** Read-only company document allowlist for chat; no storage URI or original text crosses this boundary. */
@Service
public class CompanyDocumentSearchQueryService {
    private final JdbcClient db;
    private final MembershipQueryService members;
    public CompanyDocumentSearchQueryService(JdbcClient db, MembershipQueryService members) {
        this.db=db;this.members=members;
    }
    public record Document(UUID id,long contentVersion,String fileHash,String indexVersion,String title,String indexStatus) {}
    /**
     * 색인 전용 재파싱 중(REFRESHING)인 문서는 기존 색인이 만료 전까지 그대로 쓰이므로 검색 가능한 READY로 넘긴다
     * (색인 만료 전 재등록, 075 index_refresh_*).
     */
    public List<Document> allowed(UUID user,UUID company) {
        members.requireConnectedMember(user,company);
        var rows=db.sql("""
            SELECT d.id,d.content_version,f.content_hash,d.index_version,d.original_name,
                   CASE WHEN d.index_status='REFRESHING' THEN 'READY' ELSE d.index_status END AS index_status
            FROM company_documents d JOIN company_file_objects f ON f.id=d.company_file_object_id
            JOIN companies c ON c.id=d.company_id
            WHERE d.company_id=:company AND c.company_status='ACTIVE' AND d.document_status<>'DELETED'
              AND f.storage_status='STORED' AND d.index_status IN ('QUEUED','PROCESSING','READY','REFRESHING','FAILED')
            ORDER BY d.id LIMIT 65
            """).param("company",company).query((r,n)->new Document(r.getObject("id",UUID.class),
                r.getLong("content_version"),r.getString("content_hash"),r.getString("index_version"),
                r.getString("original_name"),r.getString("index_status"))).list();
        // Do not silently widen the allowlist or hide documents beyond the AI API's 64-document bound.
        if(rows.size()>64)throw new IllegalStateException("AI_SEARCH_LIMIT");
        return rows;
    }
}
