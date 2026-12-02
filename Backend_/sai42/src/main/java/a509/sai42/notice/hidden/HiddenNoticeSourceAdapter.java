package a509.sai42.notice.hidden;

import java.util.Objects;
import java.util.Set;
import java.util.UUID;

import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import a509.sai42.recommendation.api.HiddenNoticeSource;

/**
 * BE3 추천 요약(아침 요약 등)이 숨긴 공고를 빼는 데 쓰는 포트 구현.
 *
 * <ul>
 *   <li>숨김은 공고(ANNOUNCEMENT) 단위로 저장한다(149). 추천은 신청 단위로도 나오므로, 숨긴 공고의 id와 그 공고에 딸린
 *       신청 단위 id를 함께 돌려준다. 부르는 쪽은 카드의 공고 id가 이 집합에 있으면 뺀다.</li>
 *   <li>권한 검사는 하지 않는다. 부르는 쪽이 사용자·기업 연결을 확인한 뒤 쓴다.</li>
 *   <li>숨긴 공고가 없으면 빈 집합이다. 조회 장애는 예외로 올린다(빈 집합으로 바꾸지 않는다).</li>
 * </ul>
 */
@Component
public class HiddenNoticeSourceAdapter implements HiddenNoticeSource {

	private final HiddenNoticeRepository repository;

	HiddenNoticeSourceAdapter(HiddenNoticeRepository repository) {
		this.repository = repository;
	}

	@Override
	@Transactional(readOnly = true)
	public Set<UUID> hiddenNoticeIds(UUID userId, UUID companyId) {
		Objects.requireNonNull(userId, "userId");
		Objects.requireNonNull(companyId, "companyId");
		return repository.findHiddenWithUnits(userId, companyId);
	}
}
