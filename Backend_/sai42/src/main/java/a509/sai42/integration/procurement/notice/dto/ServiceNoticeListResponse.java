package a509.sai42.integration.procurement.notice.dto;

import java.util.List;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;

/**
 * {@code getBidPblancListInfoServc} {@code type=json} 응답 구조.
 *
 * <p>이 용역 조회 오퍼레이션에서 실호출로 확인한 구조만 보장한다. 다른 나라장터 서비스·오퍼레이션에
 * 그대로 쓸 수 있다고 가정하지 않는다.</p>
 * <ul>
 *   <li>{@code response.body.items}는 {@code item} 래퍼 없는 배열이다. 1건이어도 원소 1개짜리 배열, 0건이면 {@code []}.</li>
 *   <li>{@code items}가 객체이거나 {@code {"item": [...]}}(XML 형태)이면 매핑하지 않고 파싱 오류로 본다.
 *       단일 객체 허용을 켜면 래퍼 객체가 필드가 모두 비어 있는 공고 1건으로 잘못 매핑될 수 있기 때문이다.</li>
 *   <li>{@code items} 키가 없거나 {@code null}이면 빈 목록으로 둔다. 정상 여부는 {@code totalCount}와 함께 클라이언트가 판정한다.</li>
 * </ul>
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public record ServiceNoticeListResponse(
		@JsonProperty("response") Payload payload
) {

	@JsonIgnoreProperties(ignoreUnknown = true)
	public record Payload(Header header, Body body) {
	}

	@JsonIgnoreProperties(ignoreUnknown = true)
	public record Header(String resultCode, String resultMsg) {
	}

	@JsonIgnoreProperties(ignoreUnknown = true)
	public record Body(Integer numOfRows, Integer pageNo, Long totalCount, List<ServiceNoticeItem> items) {
		public Body {
			items = items == null ? List.of() : List.copyOf(items);
		}
	}
}
