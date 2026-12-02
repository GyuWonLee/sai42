package a509.sai42.notice.structuring;

import java.util.Optional;

/**
 * 후처리 요청의 {@link PostprocessRequest.Extraction}(AI 추출 프로필·스키마·프롬프트 버전). AI 스펙 조회로 받는 값이다.
 * 구현 빈이 없거나 값이 없으면 {@link PostprocessModelStage#available()}이 false라 새 시도를 시작하지 않는다.
 */
public interface StructuringExtractionSource {

	Optional<PostprocessRequest.Extraction> current();
}
