package a509.sai42.analysis.notice;

import java.util.List;
import java.util.Objects;
import java.util.UUID;

import a509.sai42.analysis.input.StoredNoticeAssessmentDocumentSource;
import a509.sai42.analysis.llm.api.AssessmentDocument;
import a509.sai42.analysis.llm.api.AssessmentFailure;
import a509.sai42.analysis.llm.api.CanonicalHashing;
import a509.sai42.analysis.llm.application.AssessmentTransactionGuard;

/**
 * 원문 추출 모드(11-17)의 공고 단위 1단계. 워커가 입력 고정(트랜잭션) 전에 트랜잭션 밖에서 부른다.
 * 같은 공고 버전·같은 첨부 문서·같은 모델·프롬프트의 성공 추출이 있으면 다시 부르지 않는다(회사 수와 무관하게 공고당 1회).
 * <ol>
 *   <li>첨부 문서 목록({@link RevisionNoticeDocuments})과 바이트 대조·서명 URL({@link StoredNoticeAssessmentDocumentSource}).</li>
 *   <li>점유: 성공 행이 있으면 끝, 다른 작업자가 점유 중이거나 재시도 상한이면 보류(PLAN_NOT_READY, 유료 호출 없음).</li>
 *   <li>GMS 호출 → 응답 해석·검증({@link NoticeExtractionResponseReader}) → 성공 저장. 거절·실패는 사유 코드와 함께 남기고 보류한다.</li>
 * </ol>
 */
public final class NoticeExtractionStage {

	private final RevisionNoticeDocuments references;
	private final StoredNoticeAssessmentDocumentSource documents;
	private final GmsNoticeExtractionClient client;
	private final NoticeExtractionRepository repository;
	private final NoticeExtractionResponseReader reader = new NoticeExtractionResponseReader();
	private final String owner;
	private final int leaseSeconds;

	public NoticeExtractionStage(RevisionNoticeDocuments references, StoredNoticeAssessmentDocumentSource documents, GmsNoticeExtractionClient client,
		NoticeExtractionRepository repository, String owner, int leaseSeconds) {
		this.references = Objects.requireNonNull(references);
		this.documents = Objects.requireNonNull(documents);
		this.client = Objects.requireNonNull(client);
		this.repository = Objects.requireNonNull(repository);
		this.owner = Objects.requireNonNull(owner);
		this.leaseSeconds = leaseSeconds;
	}

	/** @param noticeVersionId 분석할 공고 버전(신청 단위 버전이면 추출은 부모 공고 버전 행으로 남는다) */
	public NoticeExtractionRepository.Row ensure(UUID noticeVersionId) {
		AssessmentTransactionGuard.requireOutside(AssessmentFailure.Stage.EXTRACTION);
		// 품질 차단·취소 공고는 유료 호출 없이 보류한다(BE2 고정 문서 포트와 같은 기준)
		if (!references.available(noticeVersionId)) throw hold("NOTICE_UNAVAILABLE: the notice is quality-blocked or cancelled");
		var named = references.named(noticeVersionId);
		if (named.isEmpty()) throw hold("NOTICE_DOCUMENTS_NOT_READY: the notice has no readable PDF attachment");
		UUID revision = references.documentRevision(noticeVersionId);
		List<AssessmentDocument> verified;
		try {
			verified = documents.findFixedDocuments(noticeVersionId, revision, 1);
		} catch (AssessmentFailure ex) {
			throw hold("NOTICE_DOCUMENTS_NOT_READY: " + ex.getMessage());
		}
		List<NoticeExtractionResponseReader.ManifestDocument> manifest = verified.stream().map(d -> new NoticeExtractionResponseReader.ManifestDocument(
			d.documentId(), d.role(), named.stream().filter(n -> n.document().documentId().equals(d.documentId())).findFirst()
				.map(RevisionNoticeDocuments.Named::fileName).orElse(null))).toList();
		String documentsChecksum = CanonicalHashing.sha256(verified.stream().map(AssessmentDocument::identity).toList());
		var config = client.configuration();
		var claim = repository.claim(revision, documentsChecksum, manifest, config, owner, leaseSeconds);
		if (claim instanceof NoticeExtractionRepository.Done done) return done.row();
		if (claim instanceof NoticeExtractionRepository.Busy) throw hold("NOTICE_EXTRACTION_IN_PROGRESS: another worker is extracting this notice");
		if (claim instanceof NoticeExtractionRepository.Exhausted exhausted) throw hold("NOTICE_EXTRACTION_FAILED: " + exhausted.errorCode());
		var claimed = (NoticeExtractionRepository.Claimed) claim;
		GmsNoticeExtractionClient.Outcome outcome;
		try {
			outcome = client.extract(claimed.requestId(), verified, manifest);
		} catch (AssessmentFailure ex) {
			repository.fail(claimed.id(), claimed.requestId(), false, code(ex), null, null);
			throw hold("NOTICE_EXTRACTION_FAILED: " + code(ex));
		} catch (RuntimeException ex) {
			repository.fail(claimed.id(), claimed.requestId(), false, "NOTICE_EXTRACTION_ERROR", null, null);
			throw ex;
		}
		NoticeExtractionItems items;
		try {
			items = reader.read(outcome.content(), claimed.requestId(), claimed.id(), manifest);
		} catch (AssessmentFailure ex) {
			repository.fail(claimed.id(), claimed.requestId(), true, code(ex), outcome.requestSha256(), outcome.content());
			throw hold("NOTICE_EXTRACTION_REJECTED: " + code(ex));
		}
		repository.succeed(claimed.id(), claimed.requestId(), outcome.requestSha256(), outcome.content(), items);
		return repository.find(claimed.id()).orElseThrow();
	}

	private static String code(AssessmentFailure ex) {
		String message = ex.getMessage() == null ? "" : ex.getMessage();
		return message.matches("[A-Z][A-Z0-9_:.-]{0,119}") ? message : "NOTICE_EXTRACTION_" + ex.kind().name();
	}

	private static AssessmentFailure hold(String message) {
		return new AssessmentFailure(AssessmentFailure.Stage.PLAN, AssessmentFailure.Kind.PLAN_NOT_READY, message);
	}
}
