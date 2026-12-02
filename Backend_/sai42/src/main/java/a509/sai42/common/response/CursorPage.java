package a509.sai42.common.response;

import java.util.List;

/**
 * cursor 방식 목록 응답의 data(API 명세 3.1·3.2).
 */
public record CursorPage<T>(List<T> items, String nextCursor, boolean hasNext) {

	public CursorPage {
		items = List.copyOf(items);
	}
}
