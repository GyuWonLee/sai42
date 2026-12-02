package a509.sai42.common.response;

import java.nio.charset.StandardCharsets;
import java.time.format.DateTimeParseException;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;
import java.util.function.Function;
import java.util.stream.Collectors;

import a509.sai42.common.exception.BusinessException;
import a509.sai42.common.exception.CommonErrorCode;
import a509.sai42.common.response.ErrorBody.FieldErrorDetail;

/**
 * cursor 목록(API 명세 3.2)의 커서 문자열. 마지막 항목의 정렬 키 값들을 '|'로 이어 URL-safe Base64(패딩 없음)로 만든다.
 * 무엇을 넣고 어떻게 읽을지는 목록마다 정한다.
 */
public final class CursorCodec {

	private static final String SEPARATOR = "|";

	private CursorCodec() {
	}

	public static String encode(Object... parts) {
		String raw = Arrays.stream(parts).map(String::valueOf).collect(Collectors.joining(SEPARATOR));
		return Base64.getUrlEncoder().withoutPadding().encodeToString(raw.getBytes(StandardCharsets.UTF_8));
	}

	/**
	 * @param partCount 정렬 키 개수. 다르면 잘못된 커서다
	 * @param parser    조각을 정렬 키로 바꾼다. IllegalArgumentException·DateTimeParseException은 잘못된 커서로 본다
	 * @return 커서가 없으면 null(첫 페이지)
	 * @throws BusinessException 422 VALIDATION_ERROR(fieldErrors[].field = cursor)
	 */
	public static <T> T decode(String cursor, int partCount, Function<String[], T> parser) {
		if (cursor == null || cursor.isBlank()) {
			return null;
		}
		try {
			String[] parts = new String(Base64.getUrlDecoder().decode(cursor), StandardCharsets.UTF_8)
				.split("\\" + SEPARATOR, -1);
			if (parts.length != partCount) {
				throw invalid();
			}
			return parser.apply(parts);
		} catch (IllegalArgumentException | DateTimeParseException e) {
			throw invalid();
		}
	}

	private static BusinessException invalid() {
		return new BusinessException(CommonErrorCode.VALIDATION_ERROR, CommonErrorCode.VALIDATION_ERROR.message(),
			List.of(new FieldErrorDetail("cursor", "올바르지 않은 cursor입니다.")));
	}
}
