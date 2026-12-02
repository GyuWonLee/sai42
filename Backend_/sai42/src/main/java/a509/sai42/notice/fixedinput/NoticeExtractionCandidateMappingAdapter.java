package a509.sai42.notice.fixedinput;

import java.util.Optional;
import java.util.UUID;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import a509.sai42.analysis.input.NoticeExtractionCandidateMappingSource;
import a509.sai42.analysis.llm.api.DocumentExtractionResponse;

/**
 * BE3 포트 {@link NoticeExtractionCandidateMappingSource}의 BE2 구현(187, 11-09 A안).
 *
 * <p>BE3가 1단계 추출 후보를 넘기면 {@link ExtractionCandidateMatcher}로 채택 고정 ID(010·012·대표 011)와 인용별 009를 계산하고
 * {@link ExtractionCandidateMappingStore}에 키(공고 버전, 추출 체크섬, 채택 묶음, 포인터 세대)마다 한 번 저장한다. 후보 전부와 채택 과업 전부가
 * 대응된 APPROVED 행만 값으로 돌려주고, 하나라도 남으면 PENDING_REVIEW(사람 검토 대기)로 저장하고 empty(승인 대기)를 돌려준다.</p>
 *
 * <p>스위치 {@code sai42.notice.candidate-mapping.enabled}(기본 false)가 꺼져 있으면 계산·저장 없이 항상 empty다. 켜면 자동 대응된
 * 공고에서 BE3 유료 2·3단계가 열릴 수 있으므로 팀 확인 뒤 켠다. 옛 체크섬 시그니처는 BE3가 지우기 전까지 항상 empty다.</p>
 */
@Component
public class NoticeExtractionCandidateMappingAdapter implements NoticeExtractionCandidateMappingSource {

	private static final Logger log = LoggerFactory.getLogger(NoticeExtractionCandidateMappingAdapter.class);

	private final ExtractionCandidateMatcher matcher;
	private final ExtractionCandidateMappingStore store;
	private final boolean enabled;

	@Autowired
	public NoticeExtractionCandidateMappingAdapter(ExtractionCandidateMatcher matcher, ExtractionCandidateMappingStore store,
												   @Value("${sai42.notice.candidate-mapping.enabled:false}") boolean enabled) {
		this.matcher = matcher;
		this.store = store;
		this.enabled = enabled;
	}

	@Override
	public Optional<CandidateMapping> findMapping(UUID noticeVersionId, DocumentExtractionResponse candidates) {
		if (!enabled) {
			return Optional.empty();
		}
		ExtractionCandidateMatcher.Matched matched = matcher.match(noticeVersionId, candidates);
		if (matched.bundleId() == null) {
			return Optional.empty();
		}
		ExtractionCandidateMappingStore.Stored stored = store.saveIfAbsent(noticeVersionId, candidates.checksum(), matched);
		if (!stored.approved()) {
			log.info("extraction_candidate_mapping_pending noticeVersionId={} mappingId={} unmatched={} unmatchedTasks={}",
				noticeVersionId, stored.id(), matched.unmatched().size(), matched.unmatchedTasks().size());
			return Optional.empty();
		}
		return Optional.of(new CandidateMapping(stored.candidateIds(), stored.bundleId(), stored.pointerSeq(), stored.approvedAt(),
			stored.approvalSource(), stored.citationSpans()));
	}
}
