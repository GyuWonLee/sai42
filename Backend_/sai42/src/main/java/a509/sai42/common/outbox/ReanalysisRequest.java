package a509.sai42.common.outbox;

import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

import com.fasterxml.jackson.annotation.JsonInclude;

/**
 * 재분석 요청 본문(API 명세 10.1). outbox payload_json과 같은 모양이다.
 *
 * @param dispatchRequestId outbox 행 ID. `reanalysis` 모듈은 이 값으로 중복 접수를 막는다
 * @param dataBasis         PUBLIC_ONLY 또는 COMPANY_SHARED
 * @param trigger           d_reanalysis_trigger 값(예: COMPANY_PROFILE_CHANGED)
 * @param changeType        ADDED·MODIFIED·REMOVED
 * @param affectedNoticeIds 영향 공고. 비어 있거나 미지정(null)이면 `reanalysis` 모듈이 대상을 고른다
 */
public record ReanalysisRequest(UUID dispatchRequestId, UUID companyId, String dataBasis, String trigger,
								String changeType, ChangedResource changedResource, SourceVersions sourceVersions,
								List<UUID> affectedNoticeIds, Instant requestedAt,
								@JsonInclude(JsonInclude.Include.NON_NULL) Ready ready) {

	public ReanalysisRequest(UUID dispatchRequestId, UUID companyId, String dataBasis, String trigger,
		String changeType, ChangedResource changedResource, SourceVersions sourceVersions,
		List<UUID> affectedNoticeIds, Instant requestedAt) {
		this(dispatchRequestId, companyId, dataBasis, trigger, changeType, changedResource, sourceVersions,
			affectedNoticeIds, requestedAt, null);
	}

	public ReanalysisRequest {
		// 미지정(null)과 빈 목록을 구분해 둔다(원문 보존, 10.1). 기본값은 접수 쪽에서 적용한다
		affectedNoticeIds = affectedNoticeIds == null ? null : List.copyOf(affectedNoticeIds);
		if ("NOTICE_VERSION_READY".equals(trigger) != (ready != null)) {
			throw new IllegalArgumentException("READY data is required only for NOTICE_VERSION_READY");
		}
		if (ready != null && (!"MODIFIED".equals(changeType) || changedResource == null || sourceVersions == null
			|| !"NOTICE_VERSION".equals(changedResource.type()) || sourceVersions.noticeVersionId() == null
			|| !sourceVersions.noticeVersionId().toString().equals(changedResource.id())
			|| sourceVersions.noticeVersionNo() == null || sourceVersions.noticeVersionNo() <= 0
			|| !sourceVersions.noticeVersionNo().equals(changedResource.version()))) {
			throw new IllegalArgumentException("READY request must identify the same notice version in both fields");
		}
	}

	public record Ready(UUID eventId, Transition transition, Bundle bundle) {
		public Ready {
			Objects.requireNonNull(transition, "transition");
			Objects.requireNonNull(bundle, "bundle");
			if (!transition.transitionId().equals(eventId)) {
				throw new IllegalArgumentException("READY eventId must match transitionId");
			}
		}
	}

	public record Transition(UUID transitionId, long seq, UUID parentNoticeVersionId) {
		public Transition {
			Objects.requireNonNull(transitionId, "transitionId");
			Objects.requireNonNull(parentNoticeVersionId, "parentNoticeVersionId");
			if (seq <= 0) throw new IllegalArgumentException("READY sequence must be positive");
		}
	}

	public record Bundle(UUID bundleId, long pointerSeq) {
		public Bundle {
			Objects.requireNonNull(bundleId, "bundleId");
			if (pointerSeq <= 0) throw new IllegalArgumentException("READY pointer sequence must be positive");
		}
	}

	/**
	 * @param type    변경 자원 종류(예: COMPANY_PROFILE, COMPANY_DOCUMENT)
	 * @param id      자원 ID
	 * @param version 같은 자원 안의 선후 판단용 버전
	 */
	public record ChangedResource(String type, String id, Long version) {
	}

	/**
	 * `reanalysis` 모듈은 정수 버전으로 선후를 판정한다.
	 */
	public record SourceVersions(Long companyProfileVersion, UUID noticeVersionId, Long noticeVersionNo) {
	}
}
