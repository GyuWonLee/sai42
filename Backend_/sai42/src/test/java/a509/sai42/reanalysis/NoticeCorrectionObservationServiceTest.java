package a509.sai42.reanalysis;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;

import a509.sai42.common.domain.DataBasis;
import a509.sai42.common.exception.BusinessException;
import a509.sai42.reanalysis.api.NoticeDraftChangeSource;
import a509.sai42.reanalysis.api.NoticeDraftChangeSource.Change;
import a509.sai42.reanalysis.api.NoticeDraftChangeSource.Comparison;
import a509.sai42.reanalysis.api.NoticeDraftChangeSource.DocumentChange;
import a509.sai42.reanalysis.api.ReanalysisRequestCommand;
import a509.sai42.reanalysis.api.ReanalysisRequestCommand.*;
import a509.sai42.reanalysis.service.NoticeCorrectionObservationService;
import tools.jackson.databind.json.JsonMapper;

class NoticeCorrectionObservationServiceTest {
	final UUID notice = UUID.randomUUID(), unit = UUID.randomUUID(), unitV1 = UUID.randomUUID(), draft = UUID.randomUUID();
	final JsonMapper json = new JsonMapper();

	ReanalysisRequestCommand command(UUID company) {
		return new ReanalysisRequestCommand(UUID.randomUUID(), Producer.BE2, company, DataBasis.COMPANY_SHARED,
			Trigger.NOTICE_CORRECTION_DRAFTED, ChangeType.MODIFIED, new ChangedResource("NOTICE_VERSION", draft, 2L),
			new SourceVersions(null, draft, 2L), List.of(notice), Instant.parse("2026-11-07T01:00:00Z"), "{}");
	}

	@SuppressWarnings("unchecked")
	static <T> ObjectProvider<T> provider(T value) {
		ObjectProvider<T> p = mock(ObjectProvider.class);
		when(p.getIfAvailable()).thenReturn(value);
		return p;
	}

	@Test void eventShapeMatchesTheBe2NoticeVersionEnvelope() {
		assertDoesNotThrow(() -> command(null));
		assertThrows(IllegalArgumentException.class, () -> command(UUID.randomUUID()));
		assertThrows(IllegalArgumentException.class, () -> new ReanalysisRequestCommand(UUID.randomUUID(), Producer.BE2, null,
			DataBasis.PUBLIC_ONLY, Trigger.NOTICE_CORRECTION_DRAFTED, ChangeType.ADDED, new ChangedResource("NOTICE_VERSION", draft, 2L),
			new SourceVersions(null, draft, 2L), List.of(notice), Instant.now(), "{}"));
		assertThrows(IllegalArgumentException.class, () -> new ReanalysisRequestCommand(UUID.randomUUID(), Producer.BE1, null,
			DataBasis.PUBLIC_ONLY, Trigger.NOTICE_CORRECTION_DRAFTED, ChangeType.MODIFIED, new ChangedResource("NOTICE_VERSION", draft, 2L),
			new SourceVersions(null, draft, 2L), List.of(notice), Instant.now(), "{}"));
	}

	@Test void comparesEachUnitOnceAndRecordsOneJudgmentPerPublishedAnalysis() throws Exception {
		var jdbc = mock(NamedParameterJdbcTemplate.class);
		var drafts = mock(NoticeDraftChangeSource.class);
		UUID a1 = UUID.randomUUID(), a2 = UUID.randomUUID();
		when(jdbc.query(anyString(), any(MapSqlParameterSource.class), any(RowMapper.class))).thenAnswer(call -> {
			RowMapper<?> mapper = call.getArgument(2);
			var rs = mock(java.sql.ResultSet.class);
			when(rs.getObject("analysis_id", UUID.class)).thenReturn(a1, a2);
			when(rs.getObject("opportunity_id", UUID.class)).thenReturn(unit, unit);
			when(rs.getObject("opportunity_revision_id", UUID.class)).thenReturn(unitV1, unitV1);
			return List.of(mapper.mapRow(rs, 0), mapper.mapRow(rs, 1));
		});
		when(drafts.compare(unit)).thenReturn(new Comparison(unitV1, draft, List.of(),
			List.of(new DocumentChange(Change.REPLACED, "ntceSpecDocUrl1", "SPECIFICATION_ATTACHMENT", "h1", "h2")), true));
		var observations = ArgumentCaptor.forClass(MapSqlParameterSource.class);
		when(jdbc.queryForObject(contains("sp_be3_observe_correction_draft"), observations.capture(), eq(String.class)))
			.thenReturn("OBSERVED");
		var service = new NoticeCorrectionObservationService(jdbc, provider(drafts), json);
		var c = command(null);

		var result = service.observe(c);

		assertEquals("OBSERVED", result.disposition());
		assertNull(result.analysisJobId());
		verify(drafts, times(1)).compare(unit);
		var recorded = json.readTree((String) observations.getValue().getValue("observations"));
		assertEquals(2, recorded.size());
		for (var entry : recorded) {
			assertEquals("ANALYSIS_INPUT_CHANGED", entry.get("impact").asString());
			assertEquals(unitV1.toString(), entry.get("publishedVersionId").asString());
			assertEquals("document:ntceSpecDocUrl1", entry.get("inputChanges").get(0).asString());
		}
		assertEquals(notice, observations.getValue().getValue("notice"));
		assertEquals("COMPANY_SHARED", observations.getValue().getValue("basis"));
	}

	@Test void missingBe2ComparisonPortFailsInsteadOfObservingNothing() {
		var service = new NoticeCorrectionObservationService(mock(NamedParameterJdbcTemplate.class), provider(null), json);
		assertThrows(BusinessException.class, () -> service.observe(command(null)));
	}
}
