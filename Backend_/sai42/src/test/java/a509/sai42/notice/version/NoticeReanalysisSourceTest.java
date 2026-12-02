package a509.sai42.notice.version;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;

import a509.sai42.common.domain.DataBasis;
import a509.sai42.common.entity.IdGenerator;
import a509.sai42.common.exception.BusinessException;
import a509.sai42.notice.outbox.NoticeOutboxWriter;
import a509.sai42.notice.version.NoticeRevisionFinalizer.Finalized;
import a509.sai42.notice.version.NoticeRevisionWriter.DraftOutcome;
import a509.sai42.reanalysis.api.ReanalysisNoticeSource;
import a509.sai42.reanalysis.api.ReanalysisNoticeSource.Exclusion;
import a509.sai42.reanalysis.api.ReanalysisNoticeSource.ExclusionReason;
import a509.sai42.reanalysis.api.ReanalysisNoticeSource.QueryScope;
import a509.sai42.reanalysis.api.ReanalysisNoticeSource.TargetNotice;
import a509.sai42.reanalysis.api.ReanalysisNoticeSource.TargetQuery;
import a509.sai42.reanalysis.api.ReanalysisRequestCommand;
import a509.sai42.support.IntegrationTest;

/**
 * BE3 재분석 포트의 BE2 어댑터를 실제 DB(최종화·신청 단위 A안)로 검증한다.
 */
@IntegrationTest
class NoticeReanalysisSourceTest {

	private static final Instant T = Instant.parse("2026-11-06T02:00:00Z");

	@Autowired
	ReanalysisNoticeSource source;

	@Autowired
	NoticeRevisionWriter writer;

	@Autowired
	NoticeRevisionFinalizer finalizer;

	@Autowired
	TransactionTemplate tx;

	@Autowired
	JdbcTemplate jdbc;

	@Test
	void 원인이_공고_버전이면_달린_단위_전부_단위_버전이면_그_단위를_돌려준다() {
		Finalized f = finalizedWithUnits("1", "2");
		long no = f.revisionNo();

		List<UUID> fromParent = source.changedNotices(resource(f.revisionId(), no), versions(f.revisionId(), no));
		assertThat(fromParent).containsExactlyElementsOf(f.units().stream().map(ApplicationUnitWriter.Unit::unitId).toList());

		ApplicationUnitWriter.Unit unit = f.units().getFirst();
		assertThat(source.changedNotices(resource(unit.revisionId(), unit.revisionNo()),
			versions(unit.revisionId(), unit.revisionNo()))).containsExactly(unit.unitId());
		// 버전 번호 불일치는 거절(최신으로 대체 안 함)
		assertThatThrownBy(() -> source.changedNotices(resource(f.revisionId(), no + 1), versions(f.revisionId(), no + 1)))
			.isInstanceOf(BusinessException.class);
	}

	@Test
	void 공고_조회는_현재_공개_버전을_돌려주고_없는_공고는_404다() {
		Finalized f = finalizedWithUnits("1");
		ApplicationUnitWriter.Unit unit = f.units().getFirst();

		TargetNotice notice = source.notice(unit.unitId());
		assertThat(notice).isEqualTo(new TargetNotice(unit.unitId(), unit.revisionId(), unit.revisionNo(), "ACTIVE"));
		assertThatThrownBy(() -> source.notice(UUID.randomUUID())).isInstanceOf(BusinessException.class);
	}

	@Test
	void 명시_공고는_선택하거나_정상_제외_사유를_붙인다() {
		Finalized ok = finalizedWithUnits("1");
		Finalized cancelledParent = finalizedWithUnits("1");
		Finalized cancelledUnit = finalizedWithUnits("1");
		Finalized blocked = finalizedWithUnits("1");
		UUID draftOnly = jdbc.queryForObject("SELECT opportunity_id FROM opportunity_revision WHERE id = ?", UUID.class,
			newDraft().revisionId());
		UUID missing = UUID.randomUUID();
		jdbc.update("UPDATE opportunity SET record_status = 'CANCELLED' WHERE id = (SELECT opportunity_id FROM opportunity_revision WHERE id = ?)",
			cancelledParent.revisionId());
		jdbc.update("UPDATE opportunity SET record_status = 'CANCELLED' WHERE id = ?", unitOf(cancelledUnit));
		jdbc.update("UPDATE opportunity_revision SET overall_status = 'BLOCKED' WHERE id = ?",
			blocked.units().getFirst().revisionId());
		classify(ok, "[]");

		ReanalysisNoticeSource.Selection selection = source.targets(UUID.randomUUID(), DataBasis.COMPANY_SHARED,
			new TargetQuery(QueryScope.EXPLICIT_NOTICES, List.of(unitOf(ok), unitOf(cancelledParent), unitOf(cancelledUnit),
				unitOf(blocked), draftOnly, missing), Map.of()));

		assertThat(selection.selected()).extracting(TargetNotice::noticeId).containsExactly(unitOf(ok));
		assertThat(selection.excluded()).extracting(Exclusion::noticeId, Exclusion::reason).containsExactly(
			org.assertj.core.groups.Tuple.tuple(unitOf(cancelledParent), ExclusionReason.NOTICE_CANCELLED),
			org.assertj.core.groups.Tuple.tuple(unitOf(cancelledUnit), ExclusionReason.UNIT_CANCELLED),
			org.assertj.core.groups.Tuple.tuple(unitOf(blocked), ExclusionReason.QUALITY_BLOCKED),
			org.assertj.core.groups.Tuple.tuple(draftOnly, ExclusionReason.NOT_FINALIZED),
			org.assertj.core.groups.Tuple.tuple(missing, ExclusionReason.NOT_FOUND));
		assertThat(selection.excluded()).allMatch(Exclusion::agreed);
	}

	@Test
	void 명시_공고는_서비스_범위_밖이면_정상_제외하고_분류_전이나_코드표_불일치면_분류_미준비로_던진다() {
		// BE3 11-09 요청: 139 명시 대상도 124 서비스 범위를 본다
		Finalized in = finalizedWithUnits("1");
		Finalized review = finalizedWithUnits("1");
		Finalized out = finalizedWithUnits("1");
		classify(in, "[]");
		classify(review, "[]", a509.sai42.notice.classification.NoticeScopeClassifier.RULES_VERSION, "REVIEW_REQUIRED");
		classify(out, "[]", a509.sai42.notice.classification.NoticeScopeClassifier.RULES_VERSION, "OUT_OF_SERVICE_SCOPE");

		ReanalysisNoticeSource.Selection selection = source.targets(UUID.randomUUID(), DataBasis.COMPANY_SHARED,
			new TargetQuery(QueryScope.EXPLICIT_NOTICES, List.of(unitOf(in), unitOf(review), unitOf(out)), Map.of()));
		assertThat(selection.selected()).extracting(TargetNotice::noticeId).containsExactly(unitOf(in), unitOf(review));
		assertThat(selection.excluded()).extracting(Exclusion::noticeId, Exclusion::reason)
			.containsExactly(org.assertj.core.groups.Tuple.tuple(unitOf(out), "OUT_OF_SERVICE_SCOPE"));

		// 분류 전 → NOT_READY 예외(정상 0건·제외와 구분, 재시도 대상). 관심 범위 테스트에 영향 없게 롤백
		Finalized unclassified = finalizedWithUnits("1");
		tx.executeWithoutResult(status -> {
			jdbc.update("DELETE FROM opportunity_classifications WHERE opportunity_revision_id = ?",
				unclassified.units().getFirst().revisionId());
			assertThatThrownBy(() -> source.targets(UUID.randomUUID(), DataBasis.COMPANY_SHARED,
				new TargetQuery(QueryScope.EXPLICIT_NOTICES, List.of(unitOf(in), unitOf(unclassified)), Map.of())))
				.isInstanceOfSatisfying(a509.sai42.notice.outbox.NoticeReanalysisSource.ClassificationNotReadyException.class, e -> assertThat(e.status())
					.isEqualTo(a509.sai42.notice.classification.NoticeClassificationStatus.NOT_READY));
			status.setRollbackOnly();
		});

		// 코드표 버전 불일치 → UNKNOWN 예외(롤백)
		Finalized incompatible = finalizedWithUnits("1");
		tx.executeWithoutResult(status -> {
			classify(incompatible, "[]", "be2-notice-scope-keyword/v1+tech-fields/V209901010000_02");
			assertThatThrownBy(() -> source.targets(UUID.randomUUID(), DataBasis.COMPANY_SHARED,
				new TargetQuery(QueryScope.EXPLICIT_NOTICES, List.of(unitOf(incompatible)), Map.of())))
				.isInstanceOfSatisfying(a509.sai42.notice.outbox.NoticeReanalysisSource.ClassificationNotReadyException.class, e -> assertThat(e.status())
					.isEqualTo(a509.sai42.notice.classification.NoticeClassificationStatus.UNKNOWN));
			status.setRollbackOnly();
		});
	}

	@Test
	void 분류_미준비_예외는_공용_미준비_예외를_원인으로_달아_발송기가_대기로_처리한다() {
		// BE1: 공통 발송기는 원인 사슬에서 OutboxNotReadyException을 찾으면 시도 횟수를 세지 않고 기다린다
		for (var status : List.of(a509.sai42.notice.classification.NoticeClassificationStatus.NOT_READY,
			a509.sai42.notice.classification.NoticeClassificationStatus.UNKNOWN)) {
			var e = new a509.sai42.notice.outbox.NoticeReanalysisSource.ClassificationNotReadyException(status, 2);
			assertThat(e.getCause()).isInstanceOfSatisfying(a509.sai42.common.outbox.OutboxNotReadyException.class,
				cause -> assertThat(cause.reason())
					.isEqualTo(a509.sai42.common.outbox.OutboxNotReadyException.Reason.CLASSIFICATION_NOT_READY));
			assertThat(e.status()).isEqualTo(status);
		}
	}

	@org.springframework.beans.factory.annotation.Autowired
	a509.sai42.notice.classification.NoticeClassificationBackfillRunner classificationBackfill;

	@Test
	void 관심_범위는_124_TECH_분류로_고르고_같은_그룹의_다른_세부는_맞지_않는다() {
		classificationBackfill.runOnce(100_000);
		Finalized chatbot = finalizedWithUnits("1");
		Finalized vision = finalizedWithUnits("1");
		Finalized groupOnly = finalizedWithUnits("1");
		classify(chatbot, "[{\"code\":\"AI_CHATBOT\",\"parentCode\":\"AI\",\"level\":\"DETAIL\"}]");
		classify(vision, "[{\"code\":\"AI_VISION\",\"parentCode\":\"AI\",\"level\":\"DETAIL\"}]");
		classify(groupOnly, "[{\"code\":\"AI\",\"parentCode\":null,\"level\":\"GROUP_ONLY\"}]");

		List<UUID> byDetail = interest(Map.of("code", "AI_CHATBOT", "parentCode", "AI"));
		List<UUID> byGroup = interest(Map.of("code", "AI"));

		assertThat(byDetail).contains(unitOf(chatbot), unitOf(groupOnly)).doesNotContain(unitOf(vision));
		assertThat(byGroup).contains(unitOf(chatbot), unitOf(vision), unitOf(groupOnly));
		assertThat(source.targets(UUID.randomUUID(), DataBasis.COMPANY_SHARED, new TargetQuery(QueryScope.INTEREST_SCOPE,
			List.of(), Map.of("techFields", List.of()))).selected()).isEmpty();
	}

	@Test
	void 분류되지_않은_대상_버전이_있으면_정상_0건과_구분해_분류_미준비로_던진다() {
		Finalized unit = finalizedWithUnits("1");
		tx.executeWithoutResult(status -> {
			jdbc.update("DELETE FROM opportunity_classifications WHERE opportunity_revision_id = ?",
				unit.units().getFirst().revisionId());
			assertThatThrownBy(() -> interest(Map.of("code", "AI")))
				.isInstanceOf(a509.sai42.notice.outbox.NoticeReanalysisSource.ClassificationNotReadyException.class);
			status.setRollbackOnly();
		});
	}

	@Test
	void 코드표_버전이_다른_분류가_있으면_UNKNOWN으로_던지고_매칭하지_않는다() {
		Finalized unit = finalizedWithUnits("1");
		tx.executeWithoutResult(status -> {
			classify(unit, "[{\"code\":\"AI\",\"parentCode\":null,\"level\":\"GROUP_ONLY\"}]",
				"be2-notice-scope-keyword/v1+tech-fields/V209901010000_02");
			assertThatThrownBy(() -> interest(Map.of("code", "AI")))
				.isInstanceOfSatisfying(a509.sai42.notice.outbox.NoticeReanalysisSource.ClassificationNotReadyException.class,
					e -> assertThat(e.status())
						.isEqualTo(a509.sai42.notice.classification.NoticeClassificationStatus.UNKNOWN));
			status.setRollbackOnly();
		});
		assertThat(a509.sai42.notice.classification.NoticeClassificationStatus.of(null))
			.isEqualTo(a509.sai42.notice.classification.NoticeClassificationStatus.NOT_READY);
		assertThat(a509.sai42.notice.classification.NoticeClassificationStatus.of(
			a509.sai42.notice.classification.NoticeScopeClassifier.RULES_VERSION))
			.isEqualTo(a509.sai42.notice.classification.NoticeClassificationStatus.READY);
	}

	private List<UUID> interest(Map<String, Object> field) {
		return source.targets(UUID.randomUUID(), DataBasis.COMPANY_SHARED, new TargetQuery(QueryScope.INTEREST_SCOPE,
			List.of(), Map.of("techFields", List.of(field)))).selected().stream().map(t -> t.noticeId()).toList();
	}

	private void classify(Finalized f, String codes) {
		classify(f, codes, a509.sai42.notice.classification.NoticeScopeClassifier.RULES_VERSION);
	}

	private void classify(Finalized f, String codes, String rulesVersion) {
		classify(f, codes, rulesVersion, "IN_SERVICE_SCOPE");
	}

	private void classify(Finalized f, String codes, String rulesVersion, String scope) {
		UUID revision = f.units().getFirst().revisionId();
		jdbc.update("DELETE FROM opportunity_classifications WHERE opportunity_revision_id = ?", revision);
		jdbc.update("""
			INSERT INTO opportunity_classifications (id, opportunity_revision_id, scope_status, business_field_codes_json,
			                                         classification_reason, basis_refs_json, rules_version, canonical_path)
			VALUES (?, ?, ?, CAST(? AS jsonb), 'test', '[]'::jsonb, ?, 'classification/TECH_SCOPE')
			""", IdGenerator.newId(), revision, scope, codes, rulesVersion);
	}

	// ---- 도우미 ----

	private static UUID unitOf(Finalized f) {
		return f.units().getFirst().unitId();
	}

	private DraftOutcome newDraft() {
		UUID opportunityId = NoticeRevisionIdempotencyTest.opportunity(jdbc);
		return tx.execute(status -> writer.createDraftIfAbsent(
			NoticeRevisionIdempotencyTest.draft(opportunityId, "000", "adp-" + UUID.randomUUID())));
	}

	private Finalized finalizedWithUnits(String... classifications) {
		DraftOutcome draft = newDraft();
		for (String no : classifications) {
			jdbc.update("""
				INSERT INTO notice_base_amount (id, opportunity_revision_id, bid_classification_no, canonical_item_id)
				VALUES (?, ?, ?, ?)
				""", IdGenerator.newId(), draft.revisionId(), no, "base/" + UUID.randomUUID());
		}
		return tx.execute(status -> finalizer.finalizeDraft(draft.revisionId(), T));
	}

	private static ReanalysisRequestCommand.ChangedResource resource(UUID revisionId, long no) {
		return new ReanalysisRequestCommand.ChangedResource(NoticeOutboxWriter.CHANGED_RESOURCE_TYPE, revisionId, no);
	}

	private static ReanalysisRequestCommand.SourceVersions versions(UUID revisionId, long no) {
		return new ReanalysisRequestCommand.SourceVersions(null, revisionId, no);
	}
}
