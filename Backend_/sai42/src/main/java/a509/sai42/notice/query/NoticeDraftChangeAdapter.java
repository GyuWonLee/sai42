package a509.sai42.notice.query;

import java.util.UUID;

import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import a509.sai42.reanalysis.api.NoticeDraftChangeSource;
import tools.jackson.databind.json.JsonMapper;

/**
 * BE3 포트 {@link NoticeDraftChangeSource}(정정 DRAFT 비교)의 BE2 구현 — {@link NoticeDraftChangeService}를 포트 모양으로 바꾼다.
 *
 * <ul>
 *   <li>{@code publishedVersionId}: 요청한 공고·신청 단위의 현재 공개 버전. 신청 단위면 실제 비교 기준은 부모 공고 버전이다(단위에는 DRAFT가
 *       없음, A안).</li>
 *   <li>항목 값({@code before}·{@code after})은 화면 표시와 같은 문자열을 텍스트 노드로 준다. 값이 없으면 null.
 *       <b>기관 항목</b>({@code organization/NOTICE_AGENCY}·{@code organization/DEMAND_AGENCY})만 객체
 *       {@code {"code", "name"}}(각 원문, 없으면 null)로 준다 — BE3는 코드 변경을 입력 변경, 이름만 변경을 표시 전용으로 본다(11-07).</li>
 *   <li>DRAFT가 없으면 {@code draftVersionId} null·빈 변경, 공고 없음 404, 공개 버전 없음 409(서비스와 같음).</li>
 * </ul>
 */
@Component
public class NoticeDraftChangeAdapter implements NoticeDraftChangeSource {

	private final NoticeDraftChangeService service;
	private final JsonMapper jsonMapper;

	public NoticeDraftChangeAdapter(NoticeDraftChangeService service, JsonMapper jsonMapper) {
		this.service = service;
		this.jsonMapper = jsonMapper;
	}

	@Override
	@Transactional(readOnly = true)
	public Comparison compare(UUID noticeId) {
		NoticeDraftChangeService.DraftChanges changes = service.draftChanges(noticeId);
		return new Comparison(changes.publishedVersionId(), changes.draftVersionId(),
			changes.fields().stream().map(f -> {
				NoticeDraftChangeService.OrganizationValues org = changes.organizations().get(f.itemId());
				Object before = org != null ? org.before() : f.before();
				Object after = org != null ? org.after() : f.after();
				return new FieldChange(f.itemId(), f.label(), before == null ? null : jsonMapper.valueToTree(before),
					after == null ? null : jsonMapper.valueToTree(after));
			}).toList(),
			changes.documents().stream().map(d -> new DocumentChange(Change.valueOf(d.change()), d.sourceDocumentKey(),
				d.role(), d.beforeHash(), d.afterHash())).toList(),
			changes.documentsComparable());
	}
}
