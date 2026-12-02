package a509.sai42.conversation;

import java.util.*;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import a509.sai42.company.document.DocumentQueryService;

/** Reads existing document workflow only. Upload does not imply extraction or confirmation. */
@Service
public class ChatDocumentStatus {
    private final JdbcClient db;
    private final DocumentQueryService documents;
    public ChatDocumentStatus(JdbcClient db,DocumentQueryService documents){this.db=db;this.documents=documents;}
    public Map<String,Object> get(UUID user,UUID company,UUID document) {
        var visible=documents.get(user,company,document);
        var result=new LinkedHashMap<String,Object>();
        result.put("documentId",document.toString());result.put("uploadStatus","UPLOADED");
        result.put("processingStatus",visible.documentStatus());
        result.put("parsingStatus","NOT_SEPARATELY_RECORDED");
        var latest=db.sql("SELECT r.* FROM company_document_extraction_runs r JOIN company_documents d ON d.id=r.company_document_id WHERE d.id=:id AND d.company_id=:company AND r.content_version=d.content_version ORDER BY r.attempt_no DESC LIMIT 1")
            .param("id",document).param("company",company).query().listOfRows().stream().findFirst();
        result.put("extractionStatus",latest.map(r->r.get("run_status")).orElse("NOT_REQUESTED"));
        result.put("confirmationStatus",latest.map(r->r.get("confirmation_status")).orElse("NOT_REQUESTED"));
        result.put("profileApplicationStatus","NOT_APPLIED");
        if(latest.isPresent()) {
            var rows=db.sql("SELECT v.id,review.id AS review_id,review.review_result,EXISTS(SELECT 1 FROM user_supplements s WHERE s.company_document_value_review_id=review.id AND s.company_id=:company AND s.item_status='ACTIVE') AS applied FROM company_document_extracted_values v LEFT JOIN LATERAL (SELECT id,review_result FROM company_document_value_reviews WHERE company_document_extracted_value_id=v.id ORDER BY reviewed_at DESC,id DESC LIMIT 1) review ON true WHERE v.company_document_extraction_run_id=:run")
                .param("company",company).param("run",latest.get().get("id")).query().listOfRows();
            long accepted=rows.stream().filter(r->Set.of("ACCEPT","CORRECT").contains(Objects.toString(r.get("review_result"),""))).count();
            long applied=rows.stream().filter(r->Boolean.TRUE.equals(r.get("applied"))).count();
            long pending=rows.stream().filter(r->r.get("review_id")==null).count();
            result.put("candidateCount",rows.size());result.put("pendingReviewCount",pending);result.put("appliedCount",applied);
            result.put("profileApplicationStatus",applied>0?(applied==accepted&&pending==0?"APPLIED":"PARTIALLY_APPLIED"):accepted>0?"PENDING":"NOT_APPLIED");
        }
        return result;
    }
}
