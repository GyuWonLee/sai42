package a509.sai42.notice.query;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

class NoticeDisplayTextTest {

	@Test
	void 원문_제어문자는_공백_하나로_바꾸고_줄_구조와_들여쓰기는_남긴다() {
		assertThat(NoticeDisplayText.text("입찰(개찰)\u0001 일시\u0001 및\u0001 장소")).isEqualTo("입찰(개찰) 일시 및 장소");
		assertThat(NoticeDisplayText.text("\u0001 - 「중소기업협동조합법」\u0001 제3조에\u0001")).isEqualTo("- 「중소기업협동조합법」 제3조에");
		assertThat(NoticeDisplayText.text("◇\n‘확인서’를\u0001 전자입찰서")).isEqualTo("◇\n‘확인서’를 전자입찰서");
		assertThat(NoticeDisplayText.text("가\u0085나\u007F다")).isEqualTo("가 나 다");
		assertThat(NoticeDisplayText.text(null)).isNull();
	}

	@Test
	void 이름은_맨_앞_글머리_기호를_떼고_글자_숫자가_없으면_뺀다() {
		assertThat(NoticeDisplayText.name("○(조달청\u0001 지침)\u0001 일반용역계약\u0001 특수조건")).isEqualTo("(조달청 지침) 일반용역계약 특수조건");
		assertThat(NoticeDisplayText.name("- 계약자는\u0001 계약체결\u0001 이후")).isEqualTo("계약자는 계약체결 이후");
		// 원문 목차·항목 번호로 시작하는 줄은 제목·조각으로 보고 과업 이름으로 쓰지 않는다(동그라미 번호 문장은 남긴다)
		assertThat(NoticeDisplayText.name("2.\u0001 입찰(개찰)\u0001 일시")).isNull();
		assertThat(NoticeDisplayText.name("VII. 별첨")).isNull();
		assertThat(NoticeDisplayText.name("3. 교내 연구교수 협의, 피드백 결과 보고서")).isNull();
		assertThat(NoticeDisplayText.name("가. 진행 중인 업무자료를 책상 등에 방치, 퇴근")).isNull();
		assertThat(NoticeDisplayText.name("(1) 현황 분석")).isNull();
		assertThat(NoticeDisplayText.placeholder("Ⅲ. 과업 내용")).isTrue();
		assertThat(NoticeDisplayText.name("③ 사업 수행과정에서 취득한 자료는 반납해야 한다.")).isEqualTo("③ 사업 수행과정에서 취득한 자료는 반납해야 한다");
		assertThat(NoticeDisplayText.name("2026년 데이터 구축")).isEqualTo("2026년 데이터 구축");
		assertThat(NoticeDisplayText.name("IoT 플랫폼 구축")).isEqualTo("IoT 플랫폼 구축");
		assertThat(NoticeDisplayText.name("(★필독)\u0001 투입인력")).isEqualTo("(★필독) 투입인력");
		assertThat(NoticeDisplayText.name("------------------------------")).isNull();
		assertThat(NoticeDisplayText.name("  ")).isNull();
		assertThat(NoticeDisplayText.name(null)).isNull();
		// 과업 이름 끝 마침표 하나는 뗀다. 숫자 뒤·말줄임은 남긴다
		assertThat(NoticeDisplayText.name("기관 자산형 자체 문제은행과 AI 문항 생성 구축.")).isEqualTo("기관 자산형 자체 문제은행과 AI 문항 생성 구축");
		assertThat(NoticeDisplayText.name("버전 2.")).isEqualTo("버전 2");
		assertThat(NoticeDisplayText.name("LLM v2.0.")).isEqualTo("LLM v2.0");
		assertThat(NoticeDisplayText.name("데이터 구축 2026．")).isEqualTo("데이터 구축 2026");
		assertThat(NoticeDisplayText.name("기타 등...")).isEqualTo("기타 등...");
		assertThat(NoticeDisplayText.name(".")).isNull();
		// 요구사항 표 항목 이름 칸이 과업으로 잡힌 것은 이름으로 보지 않고, 내용 끝에 붙은 항목 이름은 뗀다
		assertThat(NoticeDisplayText.name("요구사항 분류")).isNull();
		assertThat(NoticeDisplayText.name("요구사항 ID")).isNull();
		assertThat(NoticeDisplayText.name("상세 설명")).isNull();
		assertThat(NoticeDisplayText.name("보안 요구사항")).isNull();
		assertThat(NoticeDisplayText.name("출결 관리 연동(교내 전자 출결 시스템, 연동 방식은 착수 시 협의) 요구사항 분류"))
			.isEqualTo("출결 관리 연동(교내 전자 출결 시스템, 연동 방식은 착수 시 협의)");
		assertThat(NoticeDisplayText.name("OpenAPI 문서 제공")).isEqualTo("OpenAPI 문서 제공");
		assertThat(NoticeDisplayText.name("보안 요구사항 이행 점검 체계 구축")).isEqualTo("보안 요구사항 이행 점검 체계 구축");
		assertThat(NoticeDisplayText.placeholder("요구사항 ID")).isTrue();
		assertThat(NoticeDisplayText.placeholder("-----")).isTrue();
		assertThat(NoticeDisplayText.placeholder("OpenAPI 문서 제공")).isFalse();
		assertThat(NoticeDisplayText.placeholder(null)).isFalse();
	}

	@org.junit.jupiter.api.Test
	void 한_칸_글은_글머리_기호를_떼고_글자_숫자가_없으면_원래_글을_남긴다() {
		assertThat(NoticeDisplayText.label("○ 수요기관은\u0001 평가·점검할 수 있다")).isEqualTo("수요기관은 평가·점검할 수 있다");
		assertThat(NoticeDisplayText.label("-----")).isEqualTo("-----");
		assertThat(NoticeDisplayText.label("○ 협조하여야 합니다.")).isEqualTo("협조하여야 합니다.");
		assertThat(NoticeDisplayText.label(null)).isNull();
	}
}
