package a509.sai42.analysis.worker;

import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.json.JsonMapper;
import a509.sai42.analysis.input.*;
import a509.sai42.analysis.eligibility.StructuredEligibilityService;
import a509.sai42.analysis.llm.application.ThreeStageAssessmentService;
import a509.sai42.analysis.llm.client.GmsNoticeMethodClient;
import a509.sai42.analysis.llm.config.*;
import a509.sai42.analysis.llm.persistence.*;

/** Default-off, independent from legacy extraction; both modes remain fixed in the execution manifest. */
@Configuration
@ConditionalOnProperty(name="sai42.analysis.llm.adopted-input.enabled",havingValue="true")
public class AdoptedNoticeAssessmentConfiguration {
    @Bean
    AdoptedNoticeAssessment adoptedNoticeAssessment(org.springframework.beans.factory.ObjectProvider<a509.sai42.analysis.notice.ExtractedNoticeInputs> extracted,
            org.springframework.beans.factory.ObjectProvider<NoticeFixedInputSource> fixed,
            org.springframework.beans.factory.ObjectProvider<NoticeAdoptedEvidenceSource> evidence,
            StoredNoticeAssessmentDocumentSource documents,GmsNoticeMethodClient methods,ThreeStageAssessmentService assessment,
            NamedParameterJdbcTemplate jdbc,CompanyAnalysisInputAssembler company,StructuredEligibilityService structured,
            ThreeStageManifestFactory manifests,LlmLedgerCommands commands,@Qualifier("be3LedgerWorker") Be3LedgerConnection worker,
            PlatformTransactionManager transactions,@Value("${sai42.analysis.worker.owner:be3-analysis-worker}") String owner,
            @Value("${sai42.analysis.ledger.lease-seconds:300}") int leaseSeconds,
            @Value("${sai42.analysis.ledger.response-max-bytes:1048576}") int responseMaxBytes){
        var reads=new TransactionTemplate(transactions);reads.setReadOnly(true);
        var assembler=new OperationalApprovedAssembler(jdbc,company,structured,manifests::create,new ClasspathCriteriaCatalog());
        // 고정 입력·근거는 분석이 고정한 묶음으로 읽는다(BE2 채택 묶음 또는 공고 추출, 11-17). 원문 추출 입력이 없는 조립이면 BE2 포트 그대로
        var inputs=extracted.getIfAvailable();
        return new AdoptedNoticeAssessment(inputs==null?fixed.getObject():inputs.fixedInputs(),inputs==null?evidence.getObject():inputs.evidence(),
            documents,methods,assembler,assessment,
            new LedgerCallAdapter(commands,responseMaxBytes),new LedgerCallRegistrar(worker.jdbc(),new JsonMapper()),reads,owner,leaseSeconds,inputs);
    }
}
