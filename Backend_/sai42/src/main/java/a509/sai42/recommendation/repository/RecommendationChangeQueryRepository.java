package a509.sai42.recommendation.repository;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import a509.sai42.recommendation.dto.response.AnalysisChangeEvent;
import a509.sai42.recommendation.dto.response.AnalysisChangeEvent.*;
import a509.sai42.recommendation.pagination.AnalysisChangeCursorCodec.Position;

@Repository
public class RecommendationChangeQueryRepository {
    private final JdbcTemplate jdbc;
    public RecommendationChangeQueryRepository(JdbcTemplate jdbc) { this.jdbc = jdbc; }

    public List<AnalysisChangeEvent> find(UUID company, UUID notice, Position after, int limit) {
        // UNION is paginated as a whole. Never paginate each source and concatenate the pages.
        String sql = """
            WITH scope AS (SELECT ?::uuid company_id, ?::uuid opportunity_id), events AS (
              SELECT 'publication:' || c.id AS event_id, 'ANALYSIS_PUBLISHED' AS event_type,
                c.changed_at AS occurred_at, j.trigger_type AS trigger, n.id AS analysis_id,
                n.opportunity_revision_id AS notice_version_id,
                ni.target_notice_version_no AS notice_version_no, ni.target_profile_version AS profile_version,
                c.change_type::text, p.id AS before_id, p.analysis_version AS before_version,
                p.recommendation_group::text AS before_group, p.eligibility_summary::text AS before_eligibility,
                p.task_fit_summary::text AS before_fit, p.opportunity_revision_id AS before_notice_id,
                pi.target_notice_version_no AS before_notice_no, pi.target_profile_version AS before_profile,
                n.analysis_version, n.recommendation_group::text AS after_group,
                n.eligibility_summary::text AS after_eligibility, n.task_fit_summary::text AS after_fit,
                NULL::uuid AS invalidation_id, NULL::text AS reason,
                NULL::timestamptz AS invalidated_at, NULL::timestamptz AS source_occurred_at,
                NULL::uuid AS job_id, NULL::uuid AS item_id
              FROM recommendation_changes c JOIN scope s USING (company_id, opportunity_id)
              JOIN company_opportunity_analyses n ON n.id=c.new_analysis_id AND n.analysis_status='SUCCEEDED'
              LEFT JOIN company_opportunity_analyses p ON p.id=c.previous_analysis_id
              LEFT JOIN analysis_jobs j ON j.id=n.analysis_job_id
              LEFT JOIN analysis_job_items ni ON ni.id=n.analysis_job_item_id
              LEFT JOIN analysis_job_items pi ON pi.id=p.analysis_job_item_id
              WHERE c.data_basis='COMPANY_SHARED' AND n.data_basis=c.data_basis
              UNION ALL
              SELECT 'invalidation:' || inv.id || ':' || a.id, 'ANALYSIS_INVALIDATED', inv.processed_at,
                inv.reason::text, a.id, a.opportunity_revision_id, i.target_notice_version_no,
                i.target_profile_version, NULL::text, NULL::uuid, NULL::bigint,
                NULL::text, NULL::text, NULL::text, NULL::uuid, NULL::bigint, NULL::bigint,
                NULL::bigint, NULL::text, NULL::text, NULL::text,
                inv.id, inv.reason::text, a.invalidated_at, inv.occurred_at, NULL::uuid, NULL::uuid
              FROM company_opportunity_analyses a JOIN analysis_invalidations inv ON inv.id=a.invalidation_id
              JOIN v_analysis_identity ident ON ident.analysis_id=a.id
              JOIN scope s ON s.company_id=ident.company_id AND s.opportunity_id=ident.opportunity_id
              LEFT JOIN analysis_job_items i ON i.id=a.analysis_job_item_id
              WHERE a.data_basis='COMPANY_SHARED' AND a.current_validity='INVALIDATED'
              UNION ALL
              SELECT 'failure:' || i.id, 'ANALYSIS_FAILED', i.completed_at, j.trigger_type::text,
                NULL::uuid, NULL::uuid, i.target_notice_version_no, i.target_profile_version,
                NULL::text, NULL::uuid, NULL::bigint, NULL::text, NULL::text, NULL::text,
                NULL::uuid, NULL::bigint, NULL::bigint, NULL::bigint, NULL::text, NULL::text, NULL::text,
                NULL::uuid, NULL::text, NULL::timestamptz, NULL::timestamptz, j.id, i.id
              FROM analysis_job_items i JOIN analysis_jobs j ON j.id=i.analysis_job_id
              JOIN scope s ON s.company_id=i.company_id AND s.opportunity_id=i.opportunity_id
              WHERE i.data_basis='COMPANY_SHARED' AND j.data_basis=i.data_basis
                AND i.item_status='FAILED' AND i.completed_at IS NOT NULL
            ) SELECT * FROM events
            """;
        List<Object> args = new ArrayList<>(List.of(company, notice));
        if (after != null) {
            sql += " WHERE (occurred_at, event_id COLLATE \"C\") < (?, ?::text COLLATE \"C\")";
            args.add(Timestamp.from(after.occurredAt())); args.add(after.eventId());
        }
        sql += " ORDER BY occurred_at DESC, event_id COLLATE \"C\" DESC LIMIT ?";
        args.add(limit);
        return jdbc.query(sql, (rs, row) -> map(rs), args.toArray());
    }
    private AnalysisChangeEvent map(ResultSet r) throws SQLException {
        Versions versions = new Versions(uuid(r, "notice_version_id"), number(r, "notice_version_no"), number(r, "profile_version"));
        String type = r.getString("event_type");
        Publication publication = null; Invalidation invalidation = null; Failure failure = null;
        if (type.equals("ANALYSIS_PUBLISHED")) {
            PublishedAnalysis before = uuid(r,"before_id") == null ? null : new PublishedAnalysis(uuid(r,"before_id"),
                number(r,"before_version"),r.getString("before_group"),r.getString("before_eligibility"),r.getString("before_fit"),
                new Versions(uuid(r,"before_notice_id"),number(r,"before_notice_no"),number(r,"before_profile")));
            publication = new Publication(r.getString("change_type"), before, new PublishedAnalysis(uuid(r,"analysis_id"),
                number(r,"analysis_version"),r.getString("after_group"),r.getString("after_eligibility"),r.getString("after_fit"),versions));
        } else if (type.equals("ANALYSIS_INVALIDATED")) {
            invalidation = new Invalidation(uuid(r,"analysis_id"),uuid(r,"invalidation_id"),r.getString("reason"),
                time(r,"invalidated_at"),time(r,"source_occurred_at"));
        } else {
            // No error/retry policy is confirmed: never expose stored messages or invent retryability.
            failure = new Failure(uuid(r,"job_id"),uuid(r,"item_id"),new FailureError("INTERNAL_ERROR",null));
        }
        return new AnalysisChangeEvent(r.getString("event_id"),type,time(r,"occurred_at"),r.getString("trigger"),versions,
            publication,invalidation,failure);
    }
    private UUID uuid(ResultSet r, String key) throws SQLException { return r.getObject(key,UUID.class); }
    private Long number(ResultSet r, String key) throws SQLException { return r.getObject(key,Long.class); }
    private Instant time(ResultSet r, String key) throws SQLException {
        Timestamp value=r.getTimestamp(key); return value == null ? null : value.toInstant();
    }
}
