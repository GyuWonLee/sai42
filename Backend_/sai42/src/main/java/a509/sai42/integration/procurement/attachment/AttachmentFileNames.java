package a509.sai42.integration.procurement.attachment;

import java.util.Locale;
import java.util.Objects;
import java.util.Optional;
import java.util.function.IntPredicate;

import a509.sai42.integration.storage.FileStorage;

/**
 * 첨부 파일명의 원문·표시용 이름과 저장 키 확장자. 네 값을 섞지 않는다.
 *
 * <ul>
 *   <li><b>원천 파일명</b>: 원천 API 값({@link NoticeAttachmentSource#sourceFileName()}).</li>
 *   <li><b>응답 파일명</b>: 응답 Content-Disposition 값({@link AttachmentDownloadOutcome.Stored#responseFileName()}).</li>
 *   <li><b>원문</b>({@link #originalName}): 006 {@code original_name}에 넣는 값. DB에 넣을 수 없는 NUL·제어 문자와
 *       짝 없는 서로게이트만 빼고 그 밖에는 바꾸지 않는다(BE1 회신 2026-10-30, BE1 075 {@code original_name}과 같은 방식).</li>
 *   <li><b>표시용 이름</b>({@link #displayName}): 화면 표시·다운로드 헤더를 만들 때 원문에서 다시 계산한다.
 *       원문 자리에 저장하지 않는다.</li>
 *   <li><b>저장 키 확장자</b>({@link #storageKeyExtension}): {@link FileStorage#newKey}에 넘기는 키 표기일 뿐이며
 *       MIME·파일 형식 판정에 쓰지 않는다(007 형식은 저장 뒤 내용으로 따로 판정).</li>
 * </ul>
 *
 * <p><b>운영 저장 경로 미연결</b>: 저장 키 intent(BE1 공용 설계 대기)가 없어 저장 서비스에서 부르지 않는다.
 * 대체 이름({@link #fallbackName})은 BE2 제안이며, 006·출처 구조에 "만든 이름" 표시를 둘 곳이 없어 006에 기록하지 않는다.</p>
 */
public final class AttachmentFileNames {

	/** 저장 키 확장자를 읽을 수 없을 때 쓰는 값(BE1 회신 권장) */
	public static final String UNKNOWN_EXTENSION = "bin";

	private AttachmentFileNames() {
	}

	/**
	 * 006 {@code original_name} 후보: 원천 파일명 → 응답 파일명 순서. 원문이나 표시용 이름이 남지 않는 후보는 건너뛴다.
	 * 둘 다 없으면 빈 값이며 대체 이름은 여기서 만들지 않는다({@link #fallbackName}).
	 *
	 * @param responseFileName 응답 파일명. 다운로드 전이면 null
	 */
	public static Optional<FileName> select(NoticeAttachmentSource source, String responseFileName) {
		Objects.requireNonNull(source, "source");
		return candidate(source.sourceFileName(), FileName.Origin.SOURCE_API)
			.or(() -> candidate(responseFileName, FileName.Origin.RESPONSE_HEADER));
	}

	/**
	 * 파일명 후보가 모두 없을 때의 표시용 대체 이름(BE2 제안): 표준 공고서는 {@code 표준공고서}, 규격서는 {@code 규격서_순번}.
	 * 만든 이름임을 {@link FileName.Origin#GENERATED}로 함께 돌려준다.
	 */
	public static FileName fallbackName(NoticeAttachmentSource source) {
		Objects.requireNonNull(source, "source");
		String name = switch (source.role()) {
			case STANDARD_NOTICE -> "표준공고서";
			case SPECIFICATION_ATTACHMENT -> "규격서_" + source.slot();
		};
		return new FileName(name, FileName.Origin.GENERATED);
	}

	/**
	 * DB에 넣을 수 있게 NUL·제어 문자(Cc)와 짝 없는 서로게이트만 뺀 원문. 공백·경로 구분자·서식 문자는 그대로 둔다.
	 * 남는 값이 공백뿐이면 빈 값이다(006 {@code original_name} 공백 금지).
	 */
	public static Optional<String> originalName(String raw) {
		if (raw == null) {
			return Optional.empty();
		}
		String name = keep(raw, cp -> {
			int type = Character.getType(cp);
			return type != Character.CONTROL && type != Character.SURROGATE;
		});
		return name.isBlank() ? Optional.empty() : Optional.of(name);
	}

	/**
	 * 화면 표시·다운로드 헤더용 이름. 제어·서식 문자(방향 전환 문자 등)를 빼고, 경로 구분자({@code /}·{@code \})가 있으면
	 * 마지막 구간만 남기고(RFC 6266 4.3), 앞뒤 공백을 지운다. {@code .}·{@code ..}·빈 값은 없는 것으로 본다.
	 */
	public static Optional<String> displayName(String raw) {
		if (raw == null) {
			return Optional.empty();
		}
		String name = keep(raw, cp -> {
			int type = Character.getType(cp);
			return type != Character.CONTROL && type != Character.FORMAT && type != Character.SURROGATE;
		});
		int separator = Math.max(name.lastIndexOf('/'), name.lastIndexOf('\\'));
		name = name.substring(separator + 1).strip();
		if (name.isEmpty() || name.equals(".") || name.equals("..")) {
			return Optional.empty();
		}
		return Optional.of(name);
	}

	/**
	 * 다운로드 전에 정하는 저장 키 확장자. 원천 파일명(표시용 이름 기준)의 마지막 확장자를 소문자로 읽고,
	 * {@link FileStorage#EXTENSION}(영숫자 1~10자)에 맞지 않거나 없으면 {@value #UNKNOWN_EXTENSION}이다.
	 * 응답 파일명은 키를 정한 뒤에 오므로 쓰지 않는다.
	 */
	public static String storageKeyExtension(NoticeAttachmentSource source) {
		Objects.requireNonNull(source, "source");
		return displayName(source.sourceFileName())
			.flatMap(AttachmentFileNames::extension)
			.orElse(UNKNOWN_EXTENSION);
	}

	/**
	 * 다운로드가 끝난 뒤 정하는 저장 키 확장자: 원천 파일명 → 응답 파일명(Content-Disposition) 순서로 읽는다. 원천 파일명이
	 * 없는 표준 공고서는 응답 파일명의 확장자를 쓴다. 둘 다 없거나 맞지 않으면 {@value #UNKNOWN_EXTENSION}.
	 */
	public static String storageKeyExtension(NoticeAttachmentSource source, String responseFileName) {
		Objects.requireNonNull(source, "source");
		return displayName(source.sourceFileName())
			.flatMap(AttachmentFileNames::extension)
			.or(() -> displayName(responseFileName).flatMap(AttachmentFileNames::extension))
			.orElse(UNKNOWN_EXTENSION);
	}

	private static Optional<FileName> candidate(String raw, FileName.Origin origin) {
		if (displayName(raw).isEmpty()) {
			return Optional.empty();
		}
		return originalName(raw).map(name -> new FileName(name, origin));
	}

	private static Optional<String> extension(String fileName) {
		int dot = fileName.lastIndexOf('.');
		if (dot <= 0 || dot == fileName.length() - 1) {
			return Optional.empty();
		}
		String extension = fileName.substring(dot + 1).toLowerCase(Locale.ROOT);
		return FileStorage.EXTENSION.matcher(extension).matches() ? Optional.of(extension) : Optional.empty();
	}

	private static String keep(String raw, IntPredicate allowed) {
		StringBuilder kept = new StringBuilder(raw.length());
		raw.codePoints().filter(allowed).forEach(kept::appendCodePoint);
		return kept.toString();
	}

	/**
	 * 고른 파일명과 그 출처.
	 *
	 * @param name   원문({@link #originalName} 기준). GENERATED면 만든 표시용 이름
	 * @param origin 이름의 출처
	 */
	public record FileName(String name, Origin origin) {

		public FileName {
			Objects.requireNonNull(name, "name");
			Objects.requireNonNull(origin, "origin");
		}

		/** 표시용 이름. 원문 자리에 저장하지 않는다 */
		public String displayName() {
			return AttachmentFileNames.displayName(name).orElseThrow();
		}

		public enum Origin {

			/** 원천 API 파일명 */
			SOURCE_API,

			/** 응답 Content-Disposition 파일명 */
			RESPONSE_HEADER,

			/** 후보가 모두 없어 역할·순번으로 만든 이름(BE2 제안, 006 기록 위치 없음) */
			GENERATED
		}
	}
}
