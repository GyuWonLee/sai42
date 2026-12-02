package a509.sai42.common.analysis;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import a509.sai42.common.exception.BusinessException;
import a509.sai42.common.exception.CommonErrorCode;

/**
 * 근거를 지우는 변경이 부르는 분석 무효화(10.2). `analysis` 모듈 구현 빈({@link AnalysisInvalidationGateway})이 있으면 항상 호출한다.
 * <ul>
 *   <li>구현 빈이 없을 때: {@code sai42.analysis.invalidation-required}가 true(기본, 운영)면 503으로 막는다.
 *       무효화 없이 근거를 지우면 `reanalysis` 모듈이 나중에 받는 REMOVED 요청은 이미 무효화된 것으로 보고 상태를 바꾸지 않으므로
 *       그 근거를 쓴 분석이 그대로 남는다. false(로컬·테스트)면 건너뛰고 경고 로그만 남긴다</li>
 *   <li>구현이 실패하면 503 ANALYSIS_INVALIDATION_FAILED(호출한 트랜잭션 전체를 되돌린다)</li>
 * </ul>
 */
@Component
public class AnalysisInvalidator {

	private static final Logger log = LoggerFactory.getLogger(AnalysisInvalidator.class);

	private final ObjectProvider<AnalysisInvalidationGateway> gateways;
	private final boolean required;

	public AnalysisInvalidator(ObjectProvider<AnalysisInvalidationGateway> gateways,
		@Value("${sai42.analysis.invalidation-required:true}") boolean required) {
		this.gateways = gateways;
		this.required = required;
	}

	/**
	 * @return 무효로 바꾼 분석 수. 구현이 없어 건너뛰었으면 null
	 */
	public Long invalidate(AnalysisInvalidation request) {
		AnalysisInvalidationGateway gateway = gateways.getIfAvailable();
		if (gateway == null) {
			if (required) {
				throw new BusinessException(CommonErrorCode.ANALYSIS_INVALIDATION_FAILED,
					"분석 연동을 준비하고 있어 지금은 삭제할 수 없습니다.");
			}
			log.warn("분석 무효화 구현이 없어 건너뜁니다(로컬·테스트 설정). reason={} target={}", request.reason(),
				request.target().type());
			return null;
		}
		try {
			return gateway.invalidate(request).invalidatedAnalysisCount();
		} catch (RuntimeException e) {
			log.warn("분석 무효화 실패 reason={} cause={}", request.reason(), e.getClass().getSimpleName());
			throw new BusinessException(CommonErrorCode.ANALYSIS_INVALIDATION_FAILED);
		}
	}
}
