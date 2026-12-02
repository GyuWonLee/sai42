package a509.sai42.company.profile;

/**
 * 공공 자료 기준 시각(companies.public_data_reset_at) 조건. 마지막 회원이 떠난 기업을 정리하면 그 시각을 남기고, 그 전에 요청한
 * 수집은 쓰지 않는다. 다시 가입하면 새로 수집한 값으로만 만든다. 기준 시각과 같은 시각은 새 자료로 보고, 기준 시각이 없는 기업은
 * 제한이 없다.
 * <p>
 * 시각은 저장 시각이 아니라 <b>요청 시각</b>으로 본다. 관측의 observed_at은 응답을 저장한 시각이라, 정리 전에 요청한 수집이 정리
 * 뒤에 저장하면 새 자료처럼 보이기 때문이다(수집 상태·특허·R&amp;D가 쓰는 작업 요청 시각과 같은 기준).
 */
public final class PublicDataCutoff {

	private PublicDataCutoff() {
	}

	/**
	 * @param timeColumn      요청 시각 칸(예: 수집 작업의 {@code j.requested_at})
	 * @param companyIdColumn 같은 행의 기업 ID 칸(예: {@code c.company_id})
	 * @return 그 시각이 기준 시각 이후인지 보는 SQL 조건
	 */
	public static String after(String timeColumn, String companyIdColumn) {
		return "%s >= COALESCE((SELECT reset.public_data_reset_at FROM companies reset WHERE reset.id = %s), '-infinity')"
			.formatted(timeColumn, companyIdColumn);
	}

	/**
	 * 공공 관측(source_observations)이 기준 시각 이후에 요청한 수집에서 나왔는지. 관측을 만든 API 호출의 수집 작업 요청 시각,
	 * 작업 없이 만든 호출이면 호출 요청 시각으로 본다.
	 *
	 * @param observation 관측 표 별칭(별칭이 없으면 {@code source_observations})
	 */
	public static String observationAfter(String observation) {
		return """
			EXISTS (SELECT 1 FROM api_call cutoff_call
			        LEFT JOIN external_api_sync_jobs cutoff_job ON cutoff_job.id = cutoff_call.external_api_sync_job_id
			        WHERE cutoff_call.id = %s.api_call_id
			          AND %s)""".formatted(observation,
			after("COALESCE(cutoff_job.requested_at, cutoff_call.requested_at)", observation + ".company_id"));
	}
}
