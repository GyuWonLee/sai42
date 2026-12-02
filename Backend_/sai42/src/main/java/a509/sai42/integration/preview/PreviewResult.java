package a509.sai42.integration.preview;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.stream.Stream;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 변환 결과. 성공이면 PDF 임시 파일이 있고, 닫으면 그 임시 폴더를 지운다.
 */
public final class PreviewResult implements AutoCloseable {

	private static final Logger log = LoggerFactory.getLogger(PreviewResult.class);

	/**
	 * 결과 종류(AI 변환기 종료 코드 계약 0/2/3/4).
	 */
	public enum Outcome {
		/** 검증된 PDF를 만들었다(종료 코드 0). */
		OK,
		/** 다시 해도 안 된다: 미지원 형식·확인된 손상·크기·쪽수 상한 초과(변환기 판정 JSON이 있는 종료 코드 2, 입력 크기 초과). */
		PERMANENT,
		/**
		 * 다시 하면 될 수 있다: 시간 초과·일시 오류·원인 미확인(종료 코드 3과 그 밖, PDF가 아닌 출력), 호출별 종료 코드 4
		 * (OUTPUT_EXISTS 등). 횟수를 센다.
		 */
		RETRYABLE,
		/**
		 * 변환기 설치·설정 오류(종료 코드 4의 설치·설정 원인, 실행 불가, 변환 스크립트 없음, 문서 판정 JSON 없는 종료 코드 2).
		 * 이 서버가 쉬기 시작한다. 횟수를 세지 않고
		 * {@link PdfPreviewConverter#ready()}가 다시 true가 될 때까지 기다린다.
		 */
		SETUP,
		/** 다른 변환이 자리를 쓰고 있다(서버당 1건). 횟수를 세지 않고 잠시 뒤 다시 부른다. */
		BUSY
	}

	private final Outcome outcome;
	private final Path pdf;
	private final Path workDir;

	private PreviewResult(Outcome outcome, Path pdf, Path workDir) {
		this.outcome = outcome;
		this.pdf = pdf;
		this.workDir = workDir;
	}

	/** 성공. 닫으면 workDir을 지운다(가짜 구현·테스트도 이것으로 만든다). */
	public static PreviewResult ok(Path pdf, Path workDir) {
		return new PreviewResult(Outcome.OK, pdf, workDir);
	}

	/** 실패·미룸(PDF 없음). */
	public static PreviewResult of(Outcome outcome) {
		if (outcome == Outcome.OK) {
			throw new IllegalArgumentException("성공 결과에는 PDF가 있어야 합니다");
		}
		return new PreviewResult(outcome, null, null);
	}

	public Outcome outcome() {
		return outcome;
	}

	/**
	 * @return 변환된 PDF. 성공이 아니면 null. 닫은 뒤에는 없다
	 */
	public Path pdf() {
		return pdf;
	}

	@Override
	public void close() {
		deleteTree(workDir);
	}

	static void deleteTree(Path path) {
		if (path == null || !Files.exists(path)) {
			return;
		}
		try (Stream<Path> files = Files.walk(path)) {
			for (Path file : files.sorted(Comparator.reverseOrder()).toList()) {
				Files.deleteIfExists(file);
			}
		} catch (IOException e) {
			// 결과 처리는 이미 끝났다. 남은 임시 파일은 서버가 내려갈 때 인스턴스 폴더째 지운다
			log.warn("변환 임시 폴더를 지우지 못했습니다: {} cause={}", path, e.getClass().getSimpleName());
		}
	}
}
