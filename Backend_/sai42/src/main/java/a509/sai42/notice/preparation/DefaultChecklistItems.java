package a509.sai42.notice.preparation;

import java.util.List;

/**
 * PRE-002 "추출하지 못한 경우 기본 항목과 원문 확인 안내"의 기본 제출 서류(FE 11-08 "자동이 좋다", FE 준비 화면 기준).
 *
 * <ul>
 *   <li>언제: 준비 시작 때 쓸 수 있는 공고 제출 서류(106)가 없고 출처가 {@code NOT_EXTRACTED}(추출 결과 없음)일 때만.
 *       {@code NONE_FOUND}(처리했으나 0건)는 "필수 제출 항목 없음" 확인 흐름이 있어 넣지 않는다.</li>
 *   <li>무엇을: FE 준비 화면(origin/frontend {@code noticeDocuments})의 본공고 "제출 서류" 기본 4개를 필수 공고 항목으로.
 *       자격 조건에 따라 붙는 서류(중소기업 확인서·직접생산확인증명서·실적증명서·ISMS)는 자격 판정(BE3) 결과가 있어야 하므로 넣지 않는다.</li>
 *   <li>항목 키 {@code default:<id>}, 출처 NOTICE(공고 항목처럼 체크·담당자만, 삭제 불가 — FE 제출 서류와 같음), 106 연결 없음.</li>
 *   <li>정정·재개 때 실제 제출 서류가 생기면 기본 항목은 지우지 않고 재확인 필요(OBSOLETE)로 돌린다({@link PreparationRevisionSync}).</li>
 * </ul>
 * 공식 조달 제출 규칙이 아니라 화면과 맞춘 기본값이며, 사용자가 공고 원문과 대조해 확인한다.
 */
final class DefaultChecklistItems {

	static final String KEY_PREFIX = "default:";
	static final String SET_VERSION = "pre002-default/v1";
	static final String DESCRIPTION = "공고에서 제출 서류를 찾지 못해 넣은 기본 항목입니다. 공고 원문과 대조해 실제로 내야 하는지 확인해 주세요.";

	record Item(String id, String title) {

		String key() {
			return KEY_PREFIX + id;
		}
	}

	static final List<Item> ITEMS = List.of(
		new Item("proposal", "제안서와 요약서"),
		new Item("price", "가격 입찰서"),
		new Item("registration", "경쟁입찰참가자격 등록증"),
		new Item("security", "보안 서약서"));

	private DefaultChecklistItems() {
	}

	static boolean isDefault(String itemKey) {
		return itemKey != null && itemKey.startsWith(KEY_PREFIX);
	}
}
