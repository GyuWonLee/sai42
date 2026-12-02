package a509.sai42.analysis.llm;

import java.util.*;
import java.math.BigDecimal;
import java.net.URI;
import java.time.Instant;
import a509.sai42.analysis.input.NoticeAdoptedEvidenceSource.*;
import a509.sai42.analysis.input.NoticeFixedInputSource.*;
import a509.sai42.analysis.llm.api.*;
import a509.sai42.analysis.llm.api.NoticeMethodEnrichment.*;
import a509.sai42.analysis.llm.application.AdoptedNoticePreparation;
import a509.sai42.common.domain.DataBasis;

public final class AdoptedNoticeFixtures {
    public static final UUID VERSION=UUID.randomUUID(),BUNDLE=UUID.randomUUID(),DOC=UUID.randomUUID(),PARENT=UUID.randomUUID(),LEAF=UUID.randomUUID(),PRICE=UUID.randomUUID(),TASK=UUID.randomUUID(),RULE=UUID.randomUUID();
    public static final Span QUALITY=new Span(UUID.randomUUID(),DOC,3,"P001","수행계획의 우수성을 정성 평가하며 배점은 90점이다.");
    public static final Span PRICE_SOURCE=new Span(UUID.randomUUID(),DOC,4,"P002","입찰가격 평가 배점은 10점이다.");
    public static final Span TASK_SOURCE=new Span(UUID.randomUUID(),DOC,null,"P003","검색 구축 및 운영 매뉴얼을 제출한다.");
    public static final Span RULE_SOURCE=new Span(UUID.randomUUID(),DOC,null,"P004","면허 A 또는 면허 B를 보유해야 한다.");
    private AdoptedNoticeFixtures(){}
    public static FixedInput fixed(){
        var ready=new Area(AreaStatus.READY_DATA,null);var tasks=new Area(AreaStatus.READY_DATA,null,null,null,TaskEvidenceState.ADOPTED_013);
        return new FixedInput(VERSION,2,BUNDLE,1,"fixed-content",ready,
            List.of(new EligibilityRule(RULE,null,"CONDITION","OR",true,"면허 A 또는 면허 B","PARTICIPATING_COMPANY",null,null,"postprocess/v2","processor/v1",List.of(RULE_SOURCE.spanId()))),
            ready,List.of(new EvaluationCriterion(PARENT,null,"TECHNICAL","기술",null,new BigDecimal("90"),"점",null,false,0),
                new EvaluationCriterion(LEAF,PARENT,"TECHNICAL","수행 계획","예외·기준 시점 원문",new BigDecimal("90"),"점",null,true,1),
                new EvaluationCriterion(PRICE,null,"PRICE","가격",null,new BigDecimal("10"),"점",null,true,2)),
            List.of(new StageSummary("TECHNICAL",StageKind.TECHNICAL,new BigDecimal("90"),new BigDecimal("90"),0),new StageSummary("PRICE",StageKind.PRICE,new BigDecimal("10"),new BigDecimal("10"),0)),
            tasks,List.of(new CoreTask(TASK,"검색 구축","원문 기술","운영 매뉴얼","원문 범위",List.of(TASK_SOURCE.spanId()))),
            List.of(new TaskWeight(TASK,BigDecimal.ONE,"weights/v1","원문")));
    }
    public static Snapshot evidence(){return new Snapshot(VERSION,BUNDLE,1,Map.of(RULE,List.of(RULE_SOURCE),PARENT,List.of(QUALITY),LEAF,List.of(QUALITY),PRICE,List.of(PRICE_SOURCE),TASK,List.of(TASK_SOURCE)));}
    public static AdoptedNoticePreparation prepared(){return new AdoptedNoticePreparation(fixed(),evidence());}
    public static Input input(){return new Input(new DocumentExtractionInput(UUID.randomUUID(),UUID.randomUUID(),UUID.randomUUID(),DataBasis.PUBLIC_ONLY,
        UUID.randomUUID(),VERSION,List.of(new AssessmentDocument(DOC,VERSION,"RFP","a".repeat(64),100,"application/pdf",URI.create("https://bucket.test/file?signature=private"),Instant.parse("2030-01-01T00:00:00Z")))),prepared());}
    public static Response response(Input input){return response(input,Method.QUALITATIVE,List.of(new Citation(QUALITY.spanId(),"수행계획의 우수성을 정성 평가",3)));}
    public static Response response(Input input,Method method,List<Citation> citations){return new Response(input.documents().requestId(),input.checksum(),input.documents().documentManifestHash(),input.adopted().checksum(),List.of(new Item(LEAF,method,"원문에 명시된 정성 방식",citations)));}
}
