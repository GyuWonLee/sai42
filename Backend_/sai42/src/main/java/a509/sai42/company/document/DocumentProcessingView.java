package a509.sai42.company.document;

import java.util.UUID;

import a509.sai42.company.document.DocumentRepository.LatestRun;
import a509.sai42.company.document.processing.DocumentProcessingReasons;

/**
	* 문서 AI 처리 상태(6.12-1 processing). 화면 문구가 아니라 값으로 상태·사유·다음 행동을 준다.
	* 최신 처리 시도(077)로 판단하고, 보관 여부는 문서가 목록에 있다는 것으로 충분해 따로 두지 않는다.
	*
	* @param processingJobId    최신 처리 시도 ID(= extractionId). 아직 시작 전이면 null
	* @param reason             미지원·실패 사유(077 error_code). 그 밖에는 null
	* @param directInputSection 직접 입력으로 보낼 프로필 영역(6.9 섹션·실적). 해당 없으면 null
	* @param candidateCount     값 후보 수. 추출 전·실패면 null
	*/
public record DocumentProcessingView(UUID processingJobId, Status status, String reason, NextAction nextAction,
									 String directInputSection, Integer candidateCount, String supportTableVersion) {

	public enum Status {
		/** 시작 전·처리 중(작업이 2초마다 이어서 처리) */
		PROCESSING,
		/** GMS 예산 때문에 자동 추출을 기다림(reason = 대기 사유, 직접 입력 가능). 한도가 풀리면 이어서 처리 */
		WAITING,
		/** 후보가 있고 확인 전·일부 확인 */
		CANDIDATES_READY,
		/** 후보를 모두 확인함 */
		CONFIRMED,
		/** 처리는 끝났고 후보가 없음 */
		NO_CANDIDATES,
		/** 자동 추출 미지원·읽을 수 없음(reason). 보관은 정상 */
		UNSUPPORTED,
		/** 다시 시도해도 실패(reason). 다시 처리할 수 있다 */
		FAILED
	}

	public enum NextAction {
		NONE, CONFIRM_VALUES, DIRECT_INPUT, REPROCESS
	}

	static DocumentProcessingView of(DocumentType documentType, LatestRun run) {
		String section = directInputSection(documentType);
		if (run == null) {
			return view(null, Status.PROCESSING, null, NextAction.NONE, section, null);
		}
		return switch (run.runStatus()) {
			case "SUCCEEDED" -> {
				if ("CONFIRMED".equals(run.confirmationStatus())) {
					yield view(run.runId(), Status.CONFIRMED, null, NextAction.NONE, section, run.itemCount());
				}
				yield run.itemCount() == null || run.itemCount() == 0
					? view(run.runId(), Status.NO_CANDIDATES, null, NextAction.DIRECT_INPUT, section, run.itemCount())
					: view(run.runId(), Status.CANDIDATES_READY, null, NextAction.CONFIRM_VALUES, section,
						run.itemCount());
			}
			case "FAILED" -> DocumentProcessingReasons.securityReason(run.errorCode()) != null
				? view(run.runId(), Status.UNSUPPORTED, DocumentProcessingReasons.securityReason(run.errorCode()), NextAction.DIRECT_INPUT, section, null)
				: DocumentProcessingReasons.NOT_EXTRACTED.contains(run.errorCode())
				? view(run.runId(), Status.UNSUPPORTED, run.errorCode(), NextAction.DIRECT_INPUT, section, null)
				: view(run.runId(), Status.FAILED, run.errorCode(), NextAction.REPROCESS, section, null);
			// QUEUED·PROCESSING, 오래된 결과를 버린 CANCELLED(곧 새 시도가 이어짐). GMS 예산 대기면 기다림
			default -> run.waitReason() != null
				? view(run.runId(), Status.WAITING, run.waitReason(), NextAction.DIRECT_INPUT, section, null)
				: view(run.runId(), Status.PROCESSING, null, NextAction.NONE, section, null);
		};
	}

	private static DocumentProcessingView view(UUID runId, Status status, String reason, NextAction nextAction,
		String section, Integer candidateCount) {
		return new DocumentProcessingView(runId, status, reason, nextAction,
			nextAction == NextAction.DIRECT_INPUT ? section : null, candidateCount,
			DocumentProcessingReasons.SUPPORT_TABLE_VERSION);
	}

	// 실적 증빙 → 수행 실적, 인증서 → 등록·인증, 재무 → 재무. 포트폴리오·기타는 정해진 영역이 없다
	private static String directInputSection(DocumentType documentType) {
		return switch (documentType) {
			case PROJECT_EVIDENCE -> "PERFORMANCE";
			case CERTIFICATE -> "PROCUREMENT";
			case FINANCIAL -> "FINANCE";
			case PORTFOLIO, OTHER -> null;
		};
	}
}
