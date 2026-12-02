package a509.sai42.notice.fixedinput;

import java.util.*;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;
import a509.sai42.analysis.input.NoticeAdoptedEvidenceSource;
import a509.sai42.analysis.llm.api.AssessmentFailure;

/** BE2-owned projection: only current adopted entity links, DIRECT/EQUIVALENT and AVAILABLE 009. */
@Component
public class NoticeAdoptedEvidenceAdapter implements NoticeAdoptedEvidenceSource {
    private final NoticeFixedInputService fixedInputs;
    private final CoreTaskEvidenceSpans taskEvidence;
    private final NamedParameterJdbcTemplate jdbc;
    public NoticeAdoptedEvidenceAdapter(NoticeFixedInputService fixedInputs,CoreTaskEvidenceSpans taskEvidence,NamedParameterJdbcTemplate jdbc){
        this.fixedInputs=fixedInputs;this.taskEvidence=taskEvidence;this.jdbc=jdbc;
    }
    @Override @Transactional(readOnly=true)
    public Snapshot current(UUID version,UUID bundle,long pointer){
        var fixed=fixedInputs.fixedInput(version);
        if(fixed.adoption()==null||!fixed.adoption().bundleId().equals(bundle)||fixed.adoption().pointerSeq()!=pointer)
            throw hold("ADOPTION_CHANGED");
        Map<UUID,Set<UUID>> ids=new LinkedHashMap<>();
        var entityTypes=new HashMap<UUID,String>();
        fixed.eligibilityRules().forEach(r->{ids.put(r.ruleId(),new LinkedHashSet<>());entityTypes.put(r.ruleId(),"ELIGIBILITY_RULE");});
        fixed.evaluationCriteria().forEach(c->{ids.put(c.criterionId(),new LinkedHashSet<>());entityTypes.put(c.criterionId(),"EVALUATION_CRITERION");});
        if(!entityTypes.isEmpty())jdbc.query("""
            SELECT entity_id,entity_type,evidence_span_id FROM entity_evidence
            WHERE entity_id IN (:ids) AND link_role IN ('DIRECT','EQUIVALENT')
            """,Map.of("ids",entityTypes.keySet()),rs->{
                UUID id=rs.getObject("entity_id",UUID.class);
                if(Objects.equals(entityTypes.get(id),rs.getString("entity_type")))ids.get(id).add(rs.getObject("evidence_span_id",UUID.class));
            });
        taskEvidence.evidenceSpanIds(fixed).forEach((id,spans)->ids.put(id,new LinkedHashSet<>(spans)));
        Set<UUID> wanted=new LinkedHashSet<>();ids.values().forEach(wanted::addAll);
        Map<UUID,Span> found=new HashMap<>();
        if(!wanted.isEmpty())jdbc.query("""
            SELECT id,document_id,page_no,span_key,quote_text FROM evidence_span
            WHERE id IN (:ids) AND availability_status='AVAILABLE'
            """,Map.of("ids",wanted),rs->{
                var span=new Span(rs.getObject("id",UUID.class),rs.getObject("document_id",UUID.class),
                    (Integer)rs.getObject("page_no"),rs.getString("span_key"),rs.getString("quote_text"));
                found.put(span.spanId(),span);
            });
        // Missing/revoked source is not an empty item and must never be silently omitted.
        if(!found.keySet().equals(wanted))throw hold("ADOPTED_EVIDENCE_UNAVAILABLE");
        Map<UUID,List<Span>> byEntity=new LinkedHashMap<>();
        ids.forEach((id,spans)->byEntity.put(id,spans.stream().map(found::get).toList()));
        return new Snapshot(version,bundle,pointer,byEntity);
    }
    private static AssessmentFailure hold(String code){return new AssessmentFailure(AssessmentFailure.Stage.PLAN,AssessmentFailure.Kind.PLAN_NOT_READY,code+": adopted source is unavailable");}
}
