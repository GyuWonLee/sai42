package a509.sai42.notice.fixedinput;

import java.io.IOException;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import a509.sai42.analysis.input.NoticeFixedInputSource.AreaStatus;
import a509.sai42.analysis.input.NoticeFixedInputSource.FixedInput;
import a509.sai42.analysis.input.NoticeFixedInputSource.TaskAreaReason;
import a509.sai42.analysis.input.NoticeFixedInputSource.TaskWeight;
import tools.jackson.databind.json.JsonMapper;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** Replays the three BE2 test-DB snapshots through the current BE2-to-BE3 adapter. */
class Be2FixedInputSampleContractTest {
    private record Sample(UUID noticeVersionId, NoticeFixedInput be2FixedInput, FixedInput be3Port) {}

    @ParameterizedTest
    @ValueSource(strings={"1_ready.json","2_no_core_tasks.json","3_empty_confirmed.json"})
    void fixedInputMatchesProducerSample(String filename) throws IOException {
        Sample sample;
        try (var stream = Objects.requireNonNull(getClass().getResourceAsStream("/contracts/be2-fixed-input/" + filename))) {
            sample = new JsonMapper().readValue(stream, Sample.class);
        }
        var source = mock(NoticeFixedInputService.class);
        var jdbc = mock(NamedParameterJdbcTemplate.class);
        var raw = sample.be2FixedInput();
        var expected = sample.be3Port();
        when(source.fixedInput(sample.noticeVersionId())).thenReturn(raw);
        Map<String, Object> bundle = new HashMap<>();
        // The sample's empty eligibility area carries the same S2 ref used by the adapter for all areas.
        bundle.put("review_snapshot_id", expected.eligibilityArea().proofRef());
        bundle.put("weight_policy_version", raw.adoption().weightPackageId() == null ? null : "equal-weight/v1");
        when(jdbc.queryForMap(anyString(), any(MapSqlParameterSource.class))).thenReturn(bundle);

        var actual = new NoticeFixedInputPortAdapter(source, jdbc, mock(CoreTaskEvidenceSpans.class)).fixedInput(sample.noticeVersionId()).orElseThrow();

        // 표본은 규칙 버전 칸(BE3) 이전 형식이라, 어댑터가 묶음 행에서 만드는 규칙 버전을 붙여 비교한다
        var rv = NoticeFixedInputPortAdapter.ruleVersions(bundle);
        assertEquals(new FixedInput(expected.noticeVersionId(), expected.revisionNo(), expected.bundleId(), expected.pointerSeq(),
            expected.contentHash(), expected.eligibilityArea(), expected.eligibilityRules(), expected.criteriaArea(),
            expected.criteria(), expected.stages(), expected.tasksArea(), expected.tasks(), expected.weights(), rv), actual);
        assertEquals(raw.adoption().weightPackageId() == null ? null : "equal-weight/v1",
            actual.ruleVersions() == null ? null : actual.ruleVersions().weights());
        verify(jdbc).queryForMap(anyString(),
            argThat((MapSqlParameterSource params) -> raw.adoption().bundleId().equals(params.getValue("bundle"))));
        switch (actual.tasksArea().status()) {
            case READY_DATA -> {
                assertEquals(3, raw.coreTasks().size());
                var merged = raw.coreTasks().stream().filter(task -> "MERGED".equals(task.disposition())).findFirst().orElseThrow();
                assertFalse(actual.tasks().stream().anyMatch(task -> task.taskId().equals(merged.requirementId())));
                assertEquals(2, actual.tasks().size());
                assertEquals(actual.tasks().stream().map(task -> task.taskId()).toList(),
                    actual.weights().stream().map(TaskWeight::taskId).toList());
                assertTrue(actual.ready());
                assertNull(actual.tasksArea().reason());
            }
            case NOT_READY -> {
                assertEquals("NO_CORE_TASKS", raw.adoption().taskReadiness());
                assertNull(raw.adoption().taskSelectionId());
                assertNull(actual.tasksArea().proofRef());
                assertEquals(List.of("tasks"), actual.notReadyAreas());
                // S3 없는 NO_CORE_TASKS = 핵심 과업 미선정(BE2)
                assertEquals(TaskAreaReason.CORE_TASKS_NOT_SELECTED, actual.tasksArea().reason());
                assertNull(actual.tasksArea().taskSelectionId());
            }
            case EMPTY_CONFIRMED -> {
                assertEquals("NONE_FOUND", raw.tasks().reason());
                assertEquals(TaskAreaReason.NONE_FOUND, actual.tasksArea().reason());
                assertNull(actual.tasksArea().taskSelectionId());
                assertEquals(actual.eligibilityArea().proofRef(), actual.tasksArea().proofRef());
                assertTrue(actual.tasks().isEmpty());
                assertTrue(actual.weights().isEmpty());
                assertTrue(actual.ready());
            }
        }

        if (actual.tasksArea().status() == AreaStatus.EMPTY_CONFIRMED) {
            bundle.put("review_snapshot_id", null);
            var withoutProof = new NoticeFixedInputPortAdapter(source, jdbc, mock(CoreTaskEvidenceSpans.class)).fixedInput(sample.noticeVersionId()).orElseThrow();
            assertEquals(AreaStatus.NOT_READY, withoutProof.tasksArea().status());
        }
    }

    /** 9.6 과업 근거(BE3 11-10): 값은 그대로 싣고, 근거 있는 과업과 0건 과업이 섞일 때만 TASK_EVIDENCE_EMPTY로 보류한다. */
    @org.junit.jupiter.api.Test
    void taskEvidenceIsCarriedAndPartialEmptyIsHeld() throws IOException {
        Sample sample;
        try (var stream = Objects.requireNonNull(getClass().getResourceAsStream("/contracts/be2-fixed-input/1_ready.json"))) {
            sample = new JsonMapper().readValue(stream, Sample.class);
        }
        var source = mock(NoticeFixedInputService.class);
        var jdbc = mock(NamedParameterJdbcTemplate.class);
        var evidence = mock(CoreTaskEvidenceSpans.class);
        var raw = sample.be2FixedInput();
        when(source.fixedInput(sample.noticeVersionId())).thenReturn(raw);
        Map<String, Object> bundle = new HashMap<>();
        bundle.put("review_snapshot_id", sample.be3Port().eligibilityArea().proofRef());
        bundle.put("weight_policy_version", "equal-weight/v1");
        when(jdbc.queryForMap(anyString(), any(MapSqlParameterSource.class))).thenReturn(bundle);
        List<UUID> taskIds = sample.be3Port().tasks().stream().map(t -> t.taskId()).toList();
        UUID spanA = UUID.randomUUID();
        UUID spanB = UUID.randomUUID();
        var adapter = new NoticeFixedInputPortAdapter(source, jdbc, evidence);

        // 모든 과업에 근거가 있으면 READY, 값은 그대로(순서는 포트가 문자열 오름차순으로 다시 정렬)
        when(evidence.evidenceSpanIds(raw)).thenReturn(Map.of(taskIds.get(0), List.of(spanA, spanB), taskIds.get(1), List.of(spanB)));
        var full = adapter.fixedInput(sample.noticeVersionId()).orElseThrow();
        assertEquals(AreaStatus.READY_DATA, full.tasksArea().status());
        assertEquals(java.util.Set.of(spanA, spanB), java.util.Set.copyOf(full.tasks().get(0).evidenceSpanIds()));
        assertEquals(List.of(spanB), full.tasks().get(1).evidenceSpanIds());
        assertEquals(a509.sai42.analysis.input.NoticeFixedInputSource.TaskEvidenceState.ADOPTED_013, full.tasksArea().taskEvidenceState());

        // 일부 과업만 0건이면 보류
        when(evidence.evidenceSpanIds(raw)).thenReturn(Map.of(taskIds.get(0), List.of(spanA), taskIds.get(1), List.of()));
        var partial = adapter.fixedInput(sample.noticeVersionId()).orElseThrow();
        assertEquals(AreaStatus.NOT_READY, partial.tasksArea().status());
        assertEquals(TaskAreaReason.TASK_EVIDENCE_EMPTY, partial.tasksArea().reason());
        assertTrue(partial.tasks().isEmpty());
        assertTrue(partial.weights().isEmpty());

        // 전부 0건이고 TASK R에 013이 아예 없으면(013 도입 전 R) 그대로 READY
        when(evidence.evidenceSpanIds(raw)).thenReturn(Map.of());
        var legacy = adapter.fixedInput(sample.noticeVersionId()).orElseThrow();
        assertEquals(AreaStatus.READY_DATA, legacy.tasksArea().status());
        assertTrue(legacy.tasks().stream().allMatch(t -> t.evidenceSpanIds().isEmpty()));
        assertEquals(a509.sai42.analysis.input.NoticeFixedInputSource.TaskEvidenceState.ADOPTION_HAS_NO_013, legacy.tasksArea().taskEvidenceState());

        // 전부 0건이어도 TASK로 채택한 R에 과업 013이 있으면(근거 선정 누락 가능) 보류한다(BE3 11-10 과업 근거 상태 합의)
        when(evidence.adoptionHasRequirementEvidence(raw)).thenReturn(true);
        var missing = adapter.fixedInput(sample.noticeVersionId()).orElseThrow();
        assertEquals(AreaStatus.NOT_READY, missing.tasksArea().status());
        assertEquals(TaskAreaReason.TASK_EVIDENCE_EMPTY, missing.tasksArea().reason());
        assertTrue(missing.tasks().isEmpty());
        assertNull(missing.tasksArea().taskEvidenceState());
    }

    /** 과업 근거 상태 판정: 전부 근거 → ADOPTED_013, R에 013 없음·전부 0건 → ADOPTION_HAS_NO_013, 그 밖 → 보류. */
    @org.junit.jupiter.api.Test
    void taskEvidenceStateFollowsAgreement() {
        UUID span = UUID.randomUUID();
        var withSpan = new a509.sai42.analysis.input.NoticeFixedInputSource.CoreTask(UUID.randomUUID(), "과업", null, null, null, List.of(span));
        var empty = new a509.sai42.analysis.input.NoticeFixedInputSource.CoreTask(UUID.randomUUID(), "과업", null, null, null, List.of());
        assertEquals(NoticeFixedInputPortAdapter.TaskEvidence.ADOPTED_013,
            NoticeFixedInputPortAdapter.taskEvidence(List.of(withSpan, withSpan), true));
        assertEquals(NoticeFixedInputPortAdapter.TaskEvidence.ADOPTION_HAS_NO_013,
            NoticeFixedInputPortAdapter.taskEvidence(List.of(empty, empty), false));
        assertEquals(NoticeFixedInputPortAdapter.TaskEvidence.HELD,
            NoticeFixedInputPortAdapter.taskEvidence(List.of(empty, empty), true));
        assertEquals(NoticeFixedInputPortAdapter.TaskEvidence.HELD,
            NoticeFixedInputPortAdapter.taskEvidence(List.of(withSpan, empty), true));
    }
}
