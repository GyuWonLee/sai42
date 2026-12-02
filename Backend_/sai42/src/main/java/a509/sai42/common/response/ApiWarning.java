package a509.sai42.common.response;

/**
 * 요청을 실패시키지 않는 경고(API 명세 3.5 경고 코드).
 */
public record ApiWarning(String code, String message) {
}
