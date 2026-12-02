package a509.sai42.notice.parse;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;

import org.junit.jupiter.api.Test;

import a509.sai42.notice.parse.StoredBlocksHash.StoredBlock;

/** DB-03 1부 2.9 공동 테스트 벡터(BE2·BE3 11-05, sha256sum·PostgreSQL 재계산 일치) — Java 쪽. */
class StoredBlocksHashTest {

	static final String V1 = "0ca95bccc4493fdfe93d840c702946816000f1b5bb7be0a2a9f7f14331fe1e7b";
	static final String V1_QUOTE_0 = "992515a4cc71d53301505e43c2a5343b5f5edd8eb4789e1e22c616537cd8bf8b";
	static final String V1_QUOTE_2 = "854ef20cfe7b8740d34cb791fba7383bc06b11a7c8ff260eefbd29f206f947e3";
	static final String V2 = "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855";

	@Test
	void V1_저장_블록_두_개() {
		assertThat(StoredBlocksHash.quoteSha256("입찰 참가자격")).isEqualTo(V1_QUOTE_0);
		assertThat(StoredBlocksHash.quoteSha256("용역 기간: 6개월")).isEqualTo(V1_QUOTE_2);
		// 순서와 관계없이 block_index 오름차순으로 잇는다
		assertThat(StoredBlocksHash.compute(List.of(new StoredBlock("b-0003", 2, "TABLE_CELL", "용역 기간: 6개월"),
			new StoredBlock("b-0001", 0, "TEXT", "입찰 참가자격")))).isEqualTo(V1);
	}

	@Test
	void V2_저장_블록_없음은_빈_문자열_해시() {
		assertThat(StoredBlocksHash.compute(List.of())).isEqualTo(V2);
	}
}
