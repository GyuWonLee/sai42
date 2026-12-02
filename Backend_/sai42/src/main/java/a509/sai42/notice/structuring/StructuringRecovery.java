package a509.sai42.notice.structuring;

import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

import org.springframework.boot.context.properties.ConfigurationProperties;

import a509.sai42.notice.structuring.PostprocessRequest.Extraction;

/**
 * 지정한 공고 버전 한 건의 구조화 복구(AI 11-12, AI 후처리 500으로 닫힌 시도 재개). {@code revision-id}가 비어 있으면 아무 일도 하지 않는다.
 * <ul>
 *   <li>그 버전의 시도는 AI 기본 스펙 대신 여기 고정한 추출 버전(보관 응답을 만든 major·profile·프롬프트)으로 요청한다 — 기본 스펙이 바뀌어도
 *       요청 SHA가 보관 응답과 같게.</li>
 *   <li>그 버전의 시도는 stage1을 새로 보내지 않는다. 같은 요청의 보관 응답(끝까지 받음·본문 SHA 일치)이 없으면 보내지 않고 끝낸다
 *       ({@value #STAGE1_NOT_REUSABLE}). stage2는 시도 안에서 한 번만 나간다(가운데 구간 구조상 단계당 한 번).</li>
 *   <li>새 시도는 지금처럼 운영자 재시도 승인(163)이 있어야 시작된다. 실행기·자동 승인 스위치와는 따로다.</li>
 * </ul>
 *
 * @param schemaMajor 보관 응답을 만든 요청 major(예: 2)
 */
@ConfigurationProperties(prefix = "sai42.notice.structuring.recovery")
public record StructuringRecovery(UUID revisionId, String profile, String schemaVersion, String segmentationVersion,
								  String stage1PromptVersion, String stage2PromptVersion, Integer schemaMajor) {

	public static final String STAGE1_NOT_REUSABLE = "RECOVERY_STAGE1_NOT_REUSABLE";
	public static final StructuringRecovery NONE = new StructuringRecovery(null, null, null, null, null, null, null);

	public StructuringRecovery {
		if (revisionId != null) {
			for (String v : new String[] {profile, schemaVersion, segmentationVersion, stage1PromptVersion, stage2PromptVersion}) {
				if (v == null || v.isBlank()) {
					throw new IllegalArgumentException("구조화 복구는 추출 버전(profile·schema-version·segmentation-version·"
						+ "stage1-prompt-version·stage2-prompt-version)을 모두 고정해야 합니다.");
				}
			}
			if (schemaMajor == null || !PostprocessRequest.SUPPORTED_MAJORS.contains(schemaMajor)) {
				throw new IllegalArgumentException("구조화 복구 schema-major는 " + PostprocessRequest.SUPPORTED_MAJORS + " 중 하나여야 합니다.");
			}
		}
	}

	/** 이 공고 버전이 복구 대상이면 고정한 추출 버전. */
	public Optional<Extraction> pinnedFor(UUID revision) {
		if (revisionId == null || !Objects.equals(revisionId, revision)) {
			return Optional.empty();
		}
		return Optional.of(new Extraction(profile, schemaVersion, segmentationVersion, stage1PromptVersion, stage2PromptVersion,
			schemaMajor));
	}
}
