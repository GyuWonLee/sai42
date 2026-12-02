package a509.sai42.analysis.api;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * 회사 단위 필요 정보(§14, FE 요청 11-10). 회사 정보가 없어서 판정하지 못한 필수 조건을 같은 정보끼리 묶는다.
 * 공고 쪽 정보(조건 원문·대상)만 담고 회사 값·판정 사유는 담지 않는다.
 *
 * @param profileVersion 현재 공유 프로필 버전. 입력 직후 이 값이 바뀌기 전이면 FE는 "반영 대기"로 보인다(없으면 null)
 * @param items          묶음 키가 있는 항목
 * @param unclassified   키를 만들 수 없는 조건(대상 미상·분류 '기타' 등). FE는 "공고 원문 확인"으로 보인다
 */
public record RequiredInformationResult(Long profileVersion, List<Item> items, List<Unclassified> unclassified) {

	public RequiredInformationResult {
		items = List.copyOf(items);
		unclassified = List.copyOf(unclassified);
	}

	/**
	 * @param noticeCount         이 정보를 기다리는 공고 수(부모 공고 기준, 중복 제거, 필수 조건만)
	 * @param resolvesNoticeCount 이 정보가 그 공고의 마지막 남은 필수 부족 조건인 공고 수
	 * @param notices             마감이 가까운 순, 최대 {@value RequiredInformationResult#NOTICE_LIMIT}건
	 */
	public record Item(String key, String category, String requestedField, String documentType,
					   List<AnalysisNoticeSource.Target> targets, String requirement, int noticeCount, int resolvesNoticeCount,
					   List<NoticeRef> notices) {
		public Item {
			targets = List.copyOf(targets);
			notices = List.copyOf(notices);
		}
	}

	public record Unclassified(String requirement, int noticeCount, List<NoticeRef> notices) {
		public Unclassified {
			notices = List.copyOf(notices);
		}
	}

	/**
	 * @param noticeId       분석 단위(신청 단위) 공고 ID
	 * @param parentNoticeId 부모 공고 ID(BE2 포트가 주기 전에는 null)
	 * @param reanalysis     최신 재분석 작업 상태(QUEUED·PROCESSING). 없으면 null
	 */
	public record NoticeRef(UUID noticeId, UUID parentNoticeId, String title, Instant deadline, boolean mandatory,
							String reanalysis) {
	}

	public static final int NOTICE_LIMIT = 20;
}
