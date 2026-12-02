package a509.sai42.analysis.worker;

import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import a509.sai42.reanalysis.adapter.ReanalysisRequestGatewayAdapter;
import static org.junit.jupiter.api.Assertions.*;

class AnalysisActivationTest {
    ApplicationContextRunner runner=new ApplicationContextRunner().withUserConfiguration(
        AnalysisWorker.class,AnalysisExecutionService.class,ReanalysisRequestGatewayAdapter.class);
    @Test void workerAndGatewayAreNotRegisteredByDefault() {
        runner.run(context->{assertNull(context.getStartupFailure());assertFalse(context.containsBean("analysisWorker"));
            assertEquals(0,context.getBeansOfType(AnalysisWorker.class).size());
            assertEquals(0,context.getBeansOfType(ReanalysisRequestGatewayAdapter.class).size());});
    }
    @Test void enablingWithoutActualPipelineFailsStartupInsteadOfInstallingNoOp() {
        runner.withPropertyValues("sai42.analysis-worker.enabled=true").run(context->assertNotNull(context.getStartupFailure()));
    }
    @Test void enablingGatewayWithoutTrustedProducerAdapterFailsStartup() {
        runner.withPropertyValues("sai42.analysis.reanalysis-gateway.enabled=true").run(context->assertNotNull(context.getStartupFailure()));
    }
}
