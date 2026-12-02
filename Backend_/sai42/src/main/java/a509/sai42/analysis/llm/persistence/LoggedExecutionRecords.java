package a509.sai42.analysis.llm.persistence;

/**
 * 운영 실행 기록(11-11): 단계별 상태를 로그로만 남긴다. 유료 호출의 권위 있는 기록(점유·송신·수신·검증·파기)은 원장이고,
 * 실행 기록 표는 아직 제안 단계(DDL·보관 기간 미정)라 따로 저장하지 않는다. 로그에는 식별자·상태·실패 종류만 남기고
 * 본문·회사 값은 남기지 않는다.
 */
public final class LoggedExecutionRecords implements AssessmentExecutionRepository {

	private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(LoggedExecutionRecords.class);

	@Override
	public void record(ExecutionRecord record) {
		log.info("analysis_llm_stage analysisId={} stage={} requestId={} status={} failureKind={} manifest={}",
			record.analysisId(), record.stage(), record.requestId(), record.status(), record.failureKind(), record.manifestChecksum());
	}
}
