package a509.sai42.notice.structuring;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;

import a509.sai42.support.IntegrationTest;

/**
 * 결과 세트(R)·근거 쓰기 SECURITY DEFINER 함수는 PUBLIC이 실행할 수 없다(AI 11-11 지적, V202611111100_02).
 */
@IntegrationTest
class ResultSetFunctionPrivilegeTest {

	@Autowired
	JdbcTemplate jdbc;

	@Test
	void 결과_세트_쓰기_함수는_PUBLIC_실행_권한이_없다() {
		List<String> publicExecutable = jdbc.queryForList("""
			SELECT p.oid::regprocedure::text
			FROM pg_proc p
			WHERE p.proname IN ('fn_be2_open_result_set', 'fn_be2_store_result_set_items', 'fn_be2_store_result_set_rows',
			                    'fn_be2_seal_result_set', 'fn_be2_discard_result_set', 'fn_be2_store_entity_evidence')
			  AND (p.proacl IS NULL
			       OR EXISTS (SELECT 1 FROM aclexplode(p.proacl) a WHERE a.grantee = 0 AND a.privilege_type = 'EXECUTE'))
			""", String.class);
		assertThat(publicExecutable).isEmpty();
		assertThat(jdbc.queryForObject("SELECT count(*) FROM pg_proc WHERE proname IN ('fn_be2_open_result_set', "
			+ "'fn_be2_store_result_set_items', 'fn_be2_store_result_set_rows', 'fn_be2_seal_result_set', "
			+ "'fn_be2_discard_result_set', 'fn_be2_store_entity_evidence')", Integer.class)).isEqualTo(7);
	}
}
