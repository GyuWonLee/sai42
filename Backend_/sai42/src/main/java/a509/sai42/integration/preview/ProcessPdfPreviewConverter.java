package a509.sai42.integration.preview;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.util.Arrays;
import java.util.List;
import java.util.Set;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.stereotype.Component;

import a509.sai42.integration.preview.PreviewResult.Outcome;
import jakarta.annotation.PreDestroy;

/**
 * AI 변환기({@code convert.py})를 프로세스로 실행한다:
 * {@code <python> <script> --input <작업 폴더/source.확장자> --output <작업 폴더/preview.pdf>}.
 * <ul>
 *   <li>서버당 동시 1건(부르는 쪽 모두 합계, 기다린 순서대로). {@code busyWait} 안에 자리가 안 나면 BUSY</li>
 *   <li>입력이 상한을 넘으면 변환하지 않고 PERMANENT</li>
 *   <li>상한 시간을 넘으면 프로세스와 자식 프로세스를 강제 종료하고 RETRYABLE</li>
 *   <li>종료 코드 0이어도 출력이 PDF가 아니거나 상한을 넘으면 RETRYABLE(원인을 모르면 손상으로 단정하지 않는다)</li>
 *   <li>종료 코드 4는 stderr JSON의 {@code code}로 나눈다. 설치·설정 원인이면 이 서버가 쉰다:
 *       쉬는 동안 {@link #convert}는 변환기 없이 SETUP, {@link #ready}는 false이고 1분마다 {@code --check}로 확인해
 *       통과(0)하면 다시 돈다. 호출별 원인(OUTPUT_EXISTS 등)은 쉬지 않고 그 문서만 RETRYABLE</li>
 *   <li>변환 스크립트가 없거나 읽을 수 없으면 실행하지 않고 설치·설정 오류로 쉰다(파이썬이 "can't open file"로 2를 내
 *       문서 영구 실패가 되지 않게). 종료 코드 2는 변환기가 stderr JSON {@code code}로 문서 판정을
 *       남긴 경우만 PERMANENT이고, JSON이 없으면(인자 오류 등) 문서 탓이 아니므로 역시 쉰다</li>
 * </ul>
 * 종료 코드 계약(0/2/3/4)이 변환기에 반영되기 전에는 실패가 모두 1이라 RETRYABLE로 다룬다.
 */
@Component
@ConditionalOnProperty(name = "sai42.document.preview.enabled", havingValue = "true")
@EnableConfigurationProperties(PdfPreviewProperties.class)
public class ProcessPdfPreviewConverter implements PdfPreviewConverter {

	static final int EXIT_OK = 0;
	static final int EXIT_PERMANENT = 2;
	static final int EXIT_SETUP = 4;
	// convert.py load_configuration(--check가 확인하는 원인). 그 밖의 4는 호출별 원인이다
	static final Set<String> SERVER_SETUP_CODES = Set.of("DEPENDENCY_MISSING", "CONVERTER_NOT_CONFIGURED",
		"ABSOLUTE_PATH_REQUIRED", "EXECUTABLE_UNAVAILABLE", "PROFILE_UNAVAILABLE", "JAVA_UNAVAILABLE");
	private static final long CHECK_TIMEOUT_SECONDS = 30;
	private static final Pattern CODE = Pattern.compile("\"code\"\\s*:\\s*\"([A-Z_]+)\"");
	private static final Logger log = LoggerFactory.getLogger(ProcessPdfPreviewConverter.class);
	private static final byte[] PDF_SIGNATURE = "%PDF-".getBytes(StandardCharsets.US_ASCII);

	private final PdfPreviewProperties properties;
	private final Clock clock;
	private final Semaphore slot = new Semaphore(1, true);
	private final Path root;
	// 설치·설정 오류로 쉬는 중이면 다음 확인 시각, 아니면 null
	private Instant nextCheckAt;
	private Instant lastAlertAt;

	ProcessPdfPreviewConverter(PdfPreviewProperties properties, Clock clock) throws IOException {
		this.properties = properties;
		this.clock = clock;
		this.root = Files.createTempDirectory(Files.createDirectories(properties.workDir()), "instance-");
	}

	@Override
	public synchronized boolean ready() {
		if (nextCheckAt == null) {
			return true;
		}
		Instant now = clock.instant();
		if (now.isBefore(nextCheckAt)) {
			return false;
		}
		if (check()) {
			log.info("PDF 변환기 설정 확인을 통과해 변환을 다시 시작합니다");
			nextCheckAt = null;
			return true;
		}
		nextCheckAt = now.plus(properties.setupCheckInterval());
		if (now.isAfter(lastAlertAt.plus(properties.setupAlertInterval()))) {
			lastAlertAt = now;
			log.error("PDF 변환기 설치·설정 오류가 이어지고 있습니다. 운영 점검 필요(변환 중지 중)");
		}
		return false;
	}

	@Override
	public PreviewResult convert(InputStream source, PreviewSourceFormat format) {
		if (resting()) {
			return PreviewResult.of(Outcome.SETUP);
		}
		try {
			if (!slot.tryAcquire(properties.busyWait().toMillis(), TimeUnit.MILLISECONDS)) {
				return PreviewResult.of(Outcome.BUSY);
			}
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
			return PreviewResult.of(Outcome.BUSY);
		}
		Path job = null;
		try {
			job = Files.createTempDirectory(root, "job-");
			Path input = job.resolve("source." + format.extension());
			if (!copyWithinLimit(source, input)) {
				PreviewResult.deleteTree(job);
				return PreviewResult.of(Outcome.PERMANENT);
			}
			Path pdf = job.resolve("preview.pdf");
			Outcome outcome = run(input, pdf, job.resolve("converter.err"));
			if (outcome == Outcome.OK) {
				Files.delete(input);
				return PreviewResult.ok(pdf, job);
			}
			PreviewResult.deleteTree(job);
			return PreviewResult.of(outcome);
		} catch (IOException e) {
			// 원본을 읽거나 작업 폴더를 쓰지 못했다(저장소·디스크 일시 오류)
			log.warn("PDF 변환 준비 실패 format={} cause={}", format, e.getClass().getSimpleName());
			PreviewResult.deleteTree(job);
			return PreviewResult.of(Outcome.RETRYABLE);
		} finally {
			slot.release();
		}
	}

	private boolean copyWithinLimit(InputStream source, Path target) throws IOException {
		long limit = properties.maxBytes().toBytes();
		long total = 0;
		byte[] buffer = new byte[8192];
		try (OutputStream out = Files.newOutputStream(target)) {
			for (int count; (count = source.read(buffer)) != -1; ) {
				total += count;
				if (total > limit) {
					return false;
				}
				out.write(buffer, 0, count);
			}
		}
		return true;
	}

	private Outcome run(Path input, Path pdf, Path errors) {
		if (!scriptReady()) {
			rest("변환 스크립트가 없거나 읽을 수 없습니다 script=" + properties.script());
			return Outcome.SETUP;
		}
		Process process;
		try {
			process = start(List.of(properties.python(), properties.script(), "--input", input.toString(), "--output",
				pdf.toString()), errors);
		} catch (IOException e) {
			rest("변환기를 실행하지 못했습니다(파이썬·경로 확인)");
			return Outcome.SETUP;
		}
		try {
			if (!process.waitFor(properties.timeout().toMillis(), TimeUnit.MILLISECONDS)) {
				log.warn("PDF 변환 시간 초과로 강제 종료 timeout={}", properties.timeout());
				return Outcome.RETRYABLE;
			}
			int exit = process.exitValue();
			Outcome outcome = switch (exit) {
				case EXIT_OK -> validPdf(pdf) ? Outcome.OK : Outcome.RETRYABLE;
				case EXIT_PERMANENT -> permanentOutcome(errors);
				case EXIT_SETUP -> setupOutcome(errors);
				default -> Outcome.RETRYABLE;
			};
			if (outcome != Outcome.OK && outcome != Outcome.SETUP) {
				log.warn("PDF 변환 실패 exit={} outcome={}", exit, outcome);
			}
			return outcome;
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
			return Outcome.RETRYABLE;
		} finally {
			if (process.isAlive()) {
				process.descendants().forEach(ProcessHandle::destroyForcibly);
				process.destroyForcibly();
			}
		}
	}

	// 종료 코드 2: 변환기가 JSON code로 문서 판정을 남겼으면 영구 실패. JSON이 없으면 파이썬·인자 수준 실패라 서버가 쉰다
	private Outcome permanentOutcome(Path errors) {
		if (errorCode(errors) != null) {
			return Outcome.PERMANENT;
		}
		rest("변환기가 문서 판정 없이 종료 코드 2로 끝났습니다(스크립트·인자 확인)");
		return Outcome.SETUP;
	}

	private boolean scriptReady() {
		Path script = Path.of(properties.script());
		return Files.isRegularFile(script) && Files.isReadable(script);
	}

	// 종료 코드 4: 설치·설정 원인(또는 원인을 읽지 못함)이면 서버가 쉬고, 호출별 원인이면 그 문서만 다시 시도한다
	private Outcome setupOutcome(Path errors) {
		String code = errorCode(errors);
		if (code == null || SERVER_SETUP_CODES.contains(code)) {
			rest("변환기 설치·설정 오류 code=" + code);
			return Outcome.SETUP;
		}
		log.error("PDF 변환기 호출 오류(종료 코드 4) code={}, 이 문서만 다시 시도", code);
		return Outcome.RETRYABLE;
	}

	private static String errorCode(Path errors) {
		try {
			List<String> lines = Files.readAllLines(errors, StandardCharsets.UTF_8);
			for (int i = lines.size() - 1; i >= 0; i--) {
				Matcher matcher = CODE.matcher(lines.get(i));
				if (matcher.find()) {
					return matcher.group(1);
				}
			}
		} catch (IOException e) {
			// 읽지 못하면 원인 모름
		}
		return null;
	}

	private synchronized boolean resting() {
		return nextCheckAt != null;
	}

	private synchronized void rest(String reason) {
		if (nextCheckAt != null) {
			return;
		}
		Instant now = clock.instant();
		nextCheckAt = now.plus(properties.setupCheckInterval());
		lastAlertAt = now;
		log.error("PDF 변환을 멈춥니다({}). 운영 점검 필요, {}마다 설정을 다시 확인합니다", reason,
			properties.setupCheckInterval());
	}

	// --check(설정 확인, 0.2초 안팎): 0일 때만 통과. 3·4·시간 초과·실행 불가는 실패
	private boolean check() {
		if (!scriptReady()) {
			return false;
		}
		Path errors = root.resolve("check.err");
		Process process = null;
		try {
			process = start(List.of(properties.python(), properties.script(), "--check"), errors);
			return process.waitFor(CHECK_TIMEOUT_SECONDS, TimeUnit.SECONDS) && process.exitValue() == EXIT_OK;
		} catch (IOException e) {
			return false;
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
			return false;
		} finally {
			if (process != null && process.isAlive()) {
				process.destroyForcibly();
			}
		}
	}

	// 테스트가 가짜 프로세스로 바꾼다. stdout은 버리고 stderr는 errors 파일로 받는다(종료 코드 4 원인)
	Process start(List<String> command, Path errors) throws IOException {
		return new ProcessBuilder(command).redirectOutput(ProcessBuilder.Redirect.DISCARD)
			.redirectError(errors.toFile()).start();
	}

	private boolean validPdf(Path pdf) {
		try {
			if (!Files.isRegularFile(pdf) || Files.size(pdf) > properties.maxBytes().toBytes()) {
				return false;
			}
			try (InputStream in = Files.newInputStream(pdf)) {
				return Arrays.equals(in.readNBytes(PDF_SIGNATURE.length), PDF_SIGNATURE);
			}
		} catch (IOException e) {
			return false;
		}
	}

	@PreDestroy
	void close() {
		PreviewResult.deleteTree(root);
	}
}
