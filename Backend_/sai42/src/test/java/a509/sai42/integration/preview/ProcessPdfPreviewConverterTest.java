package a509.sai42.integration.preview;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.util.unit.DataSize;

import a509.sai42.integration.preview.PreviewResult.Outcome;

/**
 * 변환기 프로세스를 가짜로 바꿔 종료 코드 계약(0/2/3/4)·시간 초과·크기 상한·동시 1건·임시 폴더 정리와
 * 설치·설정 오류 때 서버 쉼·{@code --check} 복귀를 본다.
 */
class ProcessPdfPreviewConverterTest {

	private static final byte[] SOURCE = "hwpx-bytes".getBytes(StandardCharsets.UTF_8);

	@TempDir
	Path temp;

	MutableClock clock = new MutableClock();
	ProcessPdfPreviewConverter converter;
	Path script;
	// 가짜 변환기: 변환 호출은 종료 코드·출력·stderr, --check 호출은 종료 코드
	int convertExit;
	String convertOutput = "%PDF-1.7 fixture";
	String convertStderr = "";
	int checkExit;
	List<List<String>> commands = new ArrayList<>();

	@BeforeEach
	void setUp() throws IOException {
		script = Files.writeString(temp.resolve("convert.py"), "# fake converter");
		converter = spy(new ProcessPdfPreviewConverter(new PdfPreviewProperties(true, "python-x", script.toString(), temp,
			Duration.ofSeconds(1), DataSize.ofBytes(100), Duration.ofMillis(50), Duration.ofMinutes(1),
			Duration.ofMinutes(10)), clock));
		doAnswer(invocation -> {
			List<String> command = invocation.getArgument(0);
			commands.add(command);
			if (command.contains("--check")) {
				return process(checkExit);
			}
			Files.writeString(Path.of(command.get(5)), convertOutput);
			Files.writeString(invocation.getArgument(1), convertStderr);
			return process(convertExit);
		}).when(converter).start(any(), any());
	}

	@AfterEach
	void tearDown() {
		converter.close();
	}

	@Test
	void 종료_코드_0이고_PDF면_성공이고_결과를_닫으면_임시_폴더가_지워진다() throws Exception {
		Path pdf;
		try (PreviewResult result = convert()) {
			assertThat(result.outcome()).isEqualTo(Outcome.OK);
			pdf = result.pdf();
			assertThat(Files.readString(pdf)).startsWith("%PDF-");
			// 원본 사본은 성공하면 바로 지운다(오류 출력 파일만 남는다)
			assertThat(Files.list(pdf.getParent()).map(path -> path.getFileName().toString()))
				.containsExactlyInAnyOrder("preview.pdf", "converter.err");
		}
		assertThat(pdf.getParent()).doesNotExist();
		assertThat(commands.getFirst()).containsExactly("python-x", script.toString(), "--input",
			pdf.getParent().resolve("source.hwpx").toString(), "--output", pdf.toString());
	}

	@ParameterizedTest
	@CsvSource({"3, RETRYABLE", "1, RETRYABLE", "9, RETRYABLE"})
	void 종료_코드로_결과를_나눈다(int exit, Outcome expected) {
		convertExit = exit;

		try (PreviewResult result = convert()) {
			assertThat(result.outcome()).isEqualTo(expected);
			assertThat(result.pdf()).isNull();
		}
		assertThat(jobDirectories()).isEmpty();
		assertThat(converter.ready()).isTrue();
	}

	@Test
	void 종료_코드_0이어도_PDF가_아니거나_상한을_넘으면_다시_시도한다() {
		convertOutput = "not a pdf";
		try (PreviewResult result = convert()) {
			assertThat(result.outcome()).isEqualTo(Outcome.RETRYABLE);
		}
		convertOutput = "%PDF-" + "x".repeat(200);
		try (PreviewResult result = convert()) {
			assertThat(result.outcome()).isEqualTo(Outcome.RETRYABLE);
		}
	}

	@Test
	void 시간을_넘기면_프로세스를_강제_종료하고_다시_시도한다() throws Exception {
		Process process = process(0);
		when(process.waitFor(anyLong(), any(TimeUnit.class))).thenReturn(false);
		when(process.isAlive()).thenReturn(true);
		doAnswer(invocation -> process).when(converter).start(any(), any());

		try (PreviewResult result = convert()) {
			assertThat(result.outcome()).isEqualTo(Outcome.RETRYABLE);
		}
		verify(process).destroyForcibly();
	}

	@ParameterizedTest
	@ValueSource(strings = {"CONVERTER_NOT_CONFIGURED", "EXECUTABLE_UNAVAILABLE", "DEPENDENCY_MISSING",
		"PROFILE_UNAVAILABLE", "JAVA_UNAVAILABLE", "ABSOLUTE_PATH_REQUIRED"})
	void 설치_설정_오류면_서버가_쉬고_변환기를_다시_부르지_않는다(String code) {
		convertExit = 4;
		convertStderr = failure(code);

		try (PreviewResult result = convert()) {
			assertThat(result.outcome()).isEqualTo(Outcome.SETUP);
		}
		assertThat(converter.ready()).isFalse();
		// 쉬는 동안은 변환기를 띄우지 않고 바로 SETUP
		try (PreviewResult result = convert()) {
			assertThat(result.outcome()).isEqualTo(Outcome.SETUP);
		}
		assertThat(commands).hasSize(1);
	}

	@ParameterizedTest
	@ValueSource(strings = {"OUTPUT_EXISTS", "INVALID_ARGUMENT", "UNSAFE_CLEANUP_PATH"})
	void 호출별_종료_코드_4는_쉬지_않고_그_문서만_다시_시도한다(String code) {
		convertExit = 4;
		convertStderr = "converter noise\n" + failure(code);

		try (PreviewResult result = convert()) {
			assertThat(result.outcome()).isEqualTo(Outcome.RETRYABLE);
		}
		assertThat(converter.ready()).isTrue();
	}

	@Test
	void 변환기가_문서_판정을_남긴_종료_코드_2는_영구_실패이고_쉬지_않는다() {
		convertExit = 2;
		convertStderr = failure("INVALID_DOCUMENT");

		try (PreviewResult result = convert()) {
			assertThat(result.outcome()).isEqualTo(Outcome.PERMANENT);
		}
		assertThat(converter.ready()).isTrue();
	}

	@ParameterizedTest
	@ValueSource(strings = {"python: can't open file 'convert.py': [Errno 2] No such file or directory",
		"usage: convert.py [-h] [--input INPUT]\nconvert.py: error: unrecognized arguments: --foo"})
	void 문서_판정_없이_끝난_종료_코드_2는_문서_탓이_아니라_쉰다(String stderr) {
		convertExit = 2;
		convertStderr = stderr;

		try (PreviewResult result = convert()) {
			assertThat(result.outcome()).isEqualTo(Outcome.SETUP);
		}
		assertThat(converter.ready()).isFalse();
	}

	@Test
	void 변환_스크립트가_없으면_실행하지_않고_쉬다가_생기면_다시_변환한다() throws IOException {
		Files.delete(script);

		try (PreviewResult result = convert()) {
			assertThat(result.outcome()).isEqualTo(Outcome.SETUP);
		}
		assertThat(commands).isEmpty();
		assertThat(converter.ready()).isFalse();

		// 1분이 지나도 파일이 없으면 --check도 띄우지 않는다
		clock.advance(Duration.ofMinutes(2));
		assertThat(converter.ready()).isFalse();
		assertThat(commands).isEmpty();

		// 파일이 생기고 1분이 지나 --check가 통과하면 다시 변환한다
		Files.writeString(script, "# restored");
		clock.advance(Duration.ofMinutes(2));
		assertThat(converter.ready()).isTrue();
		assertThat(checks()).isOne();
		try (PreviewResult result = convert()) {
			assertThat(result.outcome()).isEqualTo(Outcome.OK);
		}
	}

	@Test
	void 종료_코드_4인데_원인을_읽지_못하면_안전하게_쉰다() {
		convertExit = 4;

		try (PreviewResult result = convert()) {
			assertThat(result.outcome()).isEqualTo(Outcome.SETUP);
		}
		assertThat(converter.ready()).isFalse();
	}

	@Test
	void 변환기를_실행하지_못하면_설정_오류로_쉰다() throws Exception {
		doThrow(new IOException("no python")).when(converter).start(any(), any());

		try (PreviewResult result = convert()) {
			assertThat(result.outcome()).isEqualTo(Outcome.SETUP);
		}
		assertThat(converter.ready()).isFalse();
	}

	@Test
	void 쉬는_동안_1분마다_설정을_확인하고_통과하면_다시_변환한다() {
		convertExit = 4;
		convertStderr = failure("EXECUTABLE_UNAVAILABLE");
		convert().close();

		// 1분 전에는 확인하지 않는다
		clock.advance(Duration.ofSeconds(59));
		assertThat(converter.ready()).isFalse();
		assertThat(checks()).isZero();

		// 1분이 지나면 --check. 실패(4)면 계속 쉬고 다음 확인은 다시 1분 뒤
		clock.advance(Duration.ofSeconds(2));
		checkExit = 4;
		assertThat(converter.ready()).isFalse();
		assertThat(checks()).isOne();
		assertThat(converter.ready()).isFalse();
		assertThat(checks()).isOne();

		// 예상 못 한 오류(3)도 통과가 아니다
		clock.advance(Duration.ofMinutes(1));
		checkExit = 3;
		assertThat(converter.ready()).isFalse();

		// 통과(0)하면 다시 변환한다
		clock.advance(Duration.ofMinutes(1));
		checkExit = 0;
		convertExit = 0;
		assertThat(converter.ready()).isTrue();
		assertThat(commands.get(commands.size() - 1)).containsExactly("python-x", script.toString(), "--check");
		try (PreviewResult result = convert()) {
			assertThat(result.outcome()).isEqualTo(Outcome.OK);
		}
	}

	@Test
	void 설정_확인이_시간을_넘기면_계속_쉰다() throws Exception {
		convertExit = 4;
		convertStderr = failure("PROFILE_UNAVAILABLE");
		convert().close();
		Process hanging = process(0);
		when(hanging.waitFor(anyLong(), any(TimeUnit.class))).thenReturn(false);
		when(hanging.isAlive()).thenReturn(true);
		doAnswer(invocation -> hanging).when(converter).start(any(), any());

		clock.advance(Duration.ofMinutes(2));
		assertThat(converter.ready()).isFalse();
		verify(hanging).destroyForcibly();
	}

	@Test
	void 입력이_상한을_넘으면_변환하지_않고_다시_해도_안_되는_실패다() throws Exception {
		try (PreviewResult result = converter.convert(new ByteArrayInputStream(new byte[101]),
			PreviewSourceFormat.DOCX)) {
			assertThat(result.outcome()).isEqualTo(Outcome.PERMANENT);
		}
		verify(converter, never()).start(any(), any());
		assertThat(jobDirectories()).isEmpty();
	}

	@Test
	void 서버당_한_건만_변환하고_자리가_나지_않으면_BUSY다() throws Exception {
		CountDownLatch started = new CountDownLatch(1);
		CountDownLatch release = new CountDownLatch(1);
		Process process = process(0);
		when(process.waitFor(anyLong(), any(TimeUnit.class))).thenAnswer(invocation -> {
			started.countDown();
			release.await(5, TimeUnit.SECONDS);
			return true;
		});
		doAnswer(invocation -> {
			Files.writeString(Path.of(invocation.<List<String>>getArgument(0).get(5)), "%PDF-1.7");
			return process;
		}).when(converter).start(any(), any());

		CompletableFuture<Outcome> first = CompletableFuture.supplyAsync(() -> {
			try (PreviewResult result = convert()) {
				return result.outcome();
			}
		});
		assertThat(started.await(5, TimeUnit.SECONDS)).isTrue();
		try (PreviewResult second = convert()) {
			assertThat(second.outcome()).isEqualTo(Outcome.BUSY);
		}
		release.countDown();
		assertThat(first.get(5, TimeUnit.SECONDS)).isEqualTo(Outcome.OK);
		// 자리가 나면 다시 받을 수 있다
		try (PreviewResult third = convert()) {
			assertThat(third.outcome()).isEqualTo(Outcome.OK);
		}
	}

	// 변환기가 설치된 곳에서만 직접 돌린다: PREVIEW_SMOKE_PYTHON(파이썬 경로)·PREVIEW_SMOKE_SOURCE(.hwpx·.docx 파일)
	@Test
	void 실제_변환기로_PDF를_만든다() throws Exception {
		String python = System.getenv("PREVIEW_SMOKE_PYTHON");
		String source = System.getenv("PREVIEW_SMOKE_SOURCE");
		Assumptions.assumeTrue(python != null && source != null, "explicit local smoke only");
		PreviewSourceFormat format = source.endsWith(".hwpx") ? PreviewSourceFormat.HWPX : PreviewSourceFormat.DOCX;
		ProcessPdfPreviewConverter real = new ProcessPdfPreviewConverter(new PdfPreviewProperties(true, python,
			"tools/document-preview/convert.py", temp, Duration.ofSeconds(150), DataSize.ofMegabytes(50),
			Duration.ofSeconds(1), Duration.ofMinutes(1), Duration.ofMinutes(10)), Clock.systemUTC());
		try (var in = Files.newInputStream(Path.of(source)); PreviewResult result = real.convert(in, format)) {
			assertThat(result.outcome()).isEqualTo(Outcome.OK);
			assertThat(Files.readString(result.pdf(), StandardCharsets.ISO_8859_1)).startsWith("%PDF-");
		} finally {
			real.close();
		}
	}

	private PreviewResult convert() {
		return converter.convert(new ByteArrayInputStream(SOURCE), PreviewSourceFormat.HWPX);
	}

	// convert.py 실패 출력(stderr JSON 한 줄)
	private static String failure(String code) {
		return "{\"schemaVersion\":\"document-pdf-converter.v1\",\"status\":\"FAILED\",\"code\":\"" + code
			+ "\",\"exitCode\":4,\"retryable\":false}\n";
	}

	private long checks() {
		return commands.stream().filter(command -> command.contains("--check")).count();
	}

	private static Process process(int exit) {
		Process process = mock(Process.class);
		try {
			when(process.waitFor(anyLong(), any(TimeUnit.class))).thenReturn(true);
		} catch (InterruptedException e) {
			throw new IllegalStateException(e);
		}
		when(process.exitValue()).thenReturn(exit);
		when(process.descendants()).thenAnswer(invocation -> Stream.empty());
		return process;
	}

	private List<Path> jobDirectories() {
		try (Stream<Path> instances = Files.list(temp)) {
			return instances.filter(Files::isDirectory).flatMap(instance -> {
				try {
					return Files.list(instance).filter(Files::isDirectory).toList().stream();
				} catch (IOException e) {
					throw new IllegalStateException(e);
				}
			}).toList();
		} catch (IOException e) {
			throw new IllegalStateException(e);
		}
	}

	private static final class MutableClock extends Clock {

		private Instant now = Instant.parse("2026-11-06T09:00:00Z");

		void advance(Duration duration) {
			now = now.plus(duration);
		}

		@Override
		public ZoneId getZone() {
			return ZoneOffset.UTC;
		}

		@Override
		public Clock withZone(ZoneId zone) {
			return this;
		}

		@Override
		public Instant instant() {
			return now;
		}
	}
}
