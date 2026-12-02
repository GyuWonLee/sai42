package a509.sai42.notice.version;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.junit.jupiter.api.Test;

import a509.sai42.notice.quality.QualityState;
import a509.sai42.notice.version.NoticeRevisionFinalization.Candidate;
import a509.sai42.notice.version.NoticeRevisionFinalization.Outcome;
import a509.sai42.notice.version.NoticeRevisionFinalization.SkipReason;

class NoticeFinalizationRunnerUnitTest {

	private static final Instant T = Instant.parse("2026-11-05T01:00:00Z");

	private final NoticeRevisionFinalization finalization = mock(NoticeRevisionFinalization.class);
	private final NoticeFinalizationRunner runner = new NoticeFinalizationRunner(finalization);

	@Test
	void 한_건이_예외로_실패해도_다음_후보를_계속_처리하고_집계한다() {
		Candidate a = new Candidate(UUID.randomUUID(), T);
		Candidate b = new Candidate(UUID.randomUUID(), T.plusSeconds(1));
		Candidate c = new Candidate(UUID.randomUUID(), T.plusSeconds(2));
		when(finalization.candidates(isNull(), anyInt())).thenReturn(List.of(a, b, c));
		when(finalization.finalizeIfReady(a.revisionId())).thenThrow(new IllegalStateException("boom"));
		when(finalization.finalizeIfReady(b.revisionId())).thenReturn(new Outcome.Finalized(b.revisionId(), 1, 2,
			new QualityState("NOT_READY", "SUCCEEDED", "NOT_STARTED", "NOT_STARTED", "UNREVIEWED"), T));
		when(finalization.finalizeIfReady(c.revisionId())).thenReturn(Outcome.Skipped.of(c.revisionId(),
			SkipReason.ATTACHMENT_PENDING, "1건"));
		when(finalization.supersededDrafts(anyInt())).thenReturn(List.of());

		NoticeFinalizationRunner.RunReport report = runner.runOnce(10, 100);

		assertThat(report).isEqualTo(new NoticeFinalizationRunner.RunReport(3, 1, Map.of(SkipReason.ATTACHMENT_PENDING, 1), 1,
			false, 0));
	}

	@Test
	void 가득_찬_페이지는_마지막_후보를_커서로_다음_페이지를_읽고_maxPerRun에_닿으면_멈춘다() {
		Candidate a = new Candidate(UUID.randomUUID(), T);
		Candidate b = new Candidate(UUID.randomUUID(), T.plusSeconds(1));
		when(finalization.candidates(isNull(), anyInt())).thenReturn(List.of(a));
		when(finalization.candidates(a, 1)).thenReturn(List.of(b));
		when(finalization.finalizeIfReady(any())).thenAnswer(inv -> Outcome.Skipped.of(inv.getArgument(0),
			SkipReason.INPUT_INCOMPLETE, null));
		when(finalization.supersededDrafts(anyInt())).thenReturn(List.of());

		NoticeFinalizationRunner.RunReport report = runner.runOnce(1, 2);

		assertThat(report.examined()).isEqualTo(2);
		assertThat(report.truncated()).isTrue();
		verify(finalization, never()).candidates(b, 1);
	}

	@Test
	void 잘못된_실행값과_설정값을_거절한다() {
		assertThatThrownBy(() -> runner.runOnce(0, 10)).isInstanceOf(IllegalArgumentException.class);
		assertThatThrownBy(() -> runner.runOnce(10, 5)).isInstanceOf(IllegalArgumentException.class);
		assertThatThrownBy(() -> new NoticeFinalizationProperties(true, Duration.ZERO, 10, 10))
			.isInstanceOf(IllegalArgumentException.class);
		assertThat(new NoticeFinalizationProperties(false, null, 0, 0))
			.isEqualTo(new NoticeFinalizationProperties(false, Duration.ofMinutes(10), 100, 1_000));
	}
}
