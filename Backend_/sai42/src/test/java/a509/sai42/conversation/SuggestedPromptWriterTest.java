package a509.sai42.conversation;

import static org.assertj.core.api.Assertions.*;

import java.time.*;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import a509.sai42.conversation.SuggestedPromptService.Prompt;
import a509.sai42.conversation.SuggestedPromptWriter.Candidate;
import a509.sai42.conversation.SuggestedPromptWriter.Reply;
import tools.jackson.databind.json.JsonMapper;

/** LLM 제안: 캐시·비동기·예산·검증·대체(공급자는 가짜, 실제 호출 없음). */
class SuggestedPromptWriterTest {
	UUID company = UUID.randomUUID();
	JsonMapper json = new JsonMapper();
	Candidate size = new Candidate(new Prompt("company:RI:SIZE:R3", "회사 규모만 입력하면 확인할 수 있는 공고가 3건 있어요. 지금 같이 채워 볼까요?",
		"회사 규모 정보를 채우려면?", "REQUIRED_INFORMATION"), "회사 규모", Set.of("3"));
	Candidate cert = new Candidate(new Prompt("company:RI:CERT:N2", "직접생산확인서 정보가 없어 아직 확인하지 못한 공고가 2건 있어요. 지금 같이 채워 볼까요?",
		"직접생산확인서는 어떻게 확인하나요?", "REQUIRED_INFORMATION"), "직접생산확인서", Set.of("2"));
	List<Candidate> candidates = List.of(size, cert);
	AtomicInteger calls = new AtomicInteger();
	AtomicInteger budget = new AtomicInteger(10);

	SuggestedPromptWriter writer(boolean enabled, String reply) {
		return new SuggestedPromptWriter(enabled, 10, null, json, (s, u) -> {
			calls.incrementAndGet();
			if (reply == null) throw new java.io.IOException("timeout");
			return new Reply(reply, 500, 120);
		}, Clock.fixed(Instant.parse("2026-11-16T06:00:00Z"), ZoneOffset.UTC), Runnable::run) {
			@Override
			boolean reserve(UUID c) {return budget.getAndDecrement() > 0;}
		};
	}

	String reply(String... items) {return "{\"prompts\":[" + String.join(",", items) + "]}";}

	String item(String id, String prompt, String request) {return "{\"id\":\"" + id + "\",\"prompt\":\"" + prompt + "\",\"request\":\"" + request + "\"}";}

	@Test
	void disabledReturnsRuleAndNeverCalls() {
		var w = writer(false, reply());
		assertThat(w.write(company, "company", null, candidates)).containsExactly(size.rule(), cert.rule());
		assertThat(calls.get()).isZero();
	}

	/** 첫 요청은 규칙 문장(화면을 막지 않음), 생성 후 같은 입력은 캐시의 LLM 문장. LLM이 고른 순서를 따르고 key·basis는 후보 것. */
	@Test
	void firstRuleThenCachedLlmInChosenOrder() {
		var w = writer(true, reply(
			item("c2", "이 공고들은 직접생산확인서가 필요해요. 확인서를 갖고 계시면 2건을 바로 확인해 드릴게요.", "직접생산확인서를 어떻게 등록하나요?"),
			item("c1", "회사 규모를 알려 주시면 3건의 공고를 더 확인할 수 있어요.", "회사 규모는 어디에 입력하나요?")));
		// 직접 실행기라 첫 호출 안에서 생성까지 끝나지만, 반환은 생성 전 규칙 문장이다.
		assertThat(w.write(company, "company", null, candidates)).containsExactly(size.rule(), cert.rule());
		var second = w.write(company, "company", null, candidates);
		assertThat(second).extracting(Prompt::key).containsExactly(cert.rule().key(), size.rule().key());
		assertThat(second.getFirst().prompt()).startsWith("이 공고들은 직접생산확인서");
		assertThat(second).allSatisfy(p -> assertThat(p.basis()).isEqualTo("REQUIRED_INFORMATION"));
		assertThat(calls.get()).isEqualTo(1);
	}

	/** 입력 데이터가 바뀌면(건수 변경) 캐시 키가 달라져 다시 만든다. */
	@Test
	void changedDataRegenerates() {
		var w = writer(true, reply(item("c1", "회사 규모를 알려 주시면 3건을 더 확인할 수 있어요.", "회사 규모는 어디에 입력하나요?")));
		w.write(company, "company", null, candidates);
		var changed = new Candidate(new Prompt("company:RI:SIZE:R4", "회사 규모만 입력하면 확인할 수 있는 공고가 4건 있어요.", "r", "REQUIRED_INFORMATION"),
			"회사 규모", Set.of("4"));
		w.write(company, "company", null, List.of(changed, cert));
		assertThat(calls.get()).isEqualTo(2);
	}

	/** 없는 숫자·라벨 누락·자격 단정·너무 긴 문장은 그 항목만 규칙 문장으로. */
	@Test
	void invalidItemsFallBackPerItem() {
		var w = writer(true, null);
		var result = w.validate(reply(
			item("c1", "회사 규모를 알려 주시면 5건을 더 확인할 수 있어요.", "회사 규모는 어디에 입력하나요?"),
			item("c2", "직접생산확인서가 있으면 2건 모두 참여할 수 있어요.", "직접생산확인서 등록 방법은?")), candidates);
		assertThat(result).containsExactly(size.rule(), cert.rule());
		var mixed = w.validate(reply(
			item("c1", "규모를 알려 주시면 3건을 더 확인할 수 있어요.", "어디에 입력하나요?"),
			item("c2", "직접생산확인서를 보유하고 계신가요? 2건을 더 확인할 수 있어요.", "직접생산확인서 등록 방법은?")), candidates);
		assertThat(mixed.get(0)).isEqualTo(size.rule());
		assertThat(mixed.get(1).prompt()).startsWith("직접생산확인서를 보유");
		assertThat(w.validate(reply(item("c1", "가".repeat(130) + "회사 규모", "r요청입니다"))
			, candidates)).containsExactly(size.rule(), cert.rule());
	}

	@Test
	void unknownIdsDuplicatesAndBadJsonFallBack() {
		var w = writer(true, null);
		assertThat(w.validate("not json", candidates)).containsExactly(size.rule(), cert.rule());
		assertThat(w.validate("{\"x\":1}", candidates)).containsExactly(size.rule(), cert.rule());
		assertThat(w.validate(reply(item("c9", "회사 규모 3건", "요청 문장입니다")), candidates)).containsExactly(size.rule(), cert.rule());
		var dup = w.validate(reply(item("c1", "회사 규모를 알려 주시면 3건을 확인해요.", "회사 규모 입력 방법은?"),
			item("c1", "회사 규모 다시 3건", "회사 규모 입력 방법은?")), candidates);
		assertThat(dup).hasSize(1);
	}

	/** 공급자 실패·예산 초과는 캐시에 넣지 않고 규칙 문장 유지. 예산 초과면 호출도 하지 않는다. */
	@Test
	void providerFailureAndBudgetKeepRule() {
		var failing = writer(true, null);
		failing.write(company, "company", null, candidates);
		assertThat(failing.write(company, "company", null, candidates)).containsExactly(size.rule(), cert.rule());
		assertThat(calls.get()).isEqualTo(2);
		budget.set(0);
		calls.set(0);
		var w = writer(true, reply(item("c1", "회사 규모를 알려 주시면 3건을 더 확인할 수 있어요.", "회사 규모는 어디에 입력하나요?")));
		w.write(company, "company", null, candidates);
		assertThat(w.write(company, "company", null, candidates)).containsExactly(size.rule(), cert.rule());
		assertThat(calls.get()).isZero();
	}

	/** 공급자에 보내는 입력은 후보 사실(라벨·규칙 문장·허용 숫자)뿐이고 회사 ID는 들어가지 않는다. */
	@Test
	void userPromptCarriesOnlyCandidateFacts() {
		var w = writer(true, null);
		String user = w.userPrompt("company", candidates);
		assertThat(user).contains("\"label\":\"회사 규모\"").contains("\"allowedNumbers\":[\"3\"]").doesNotContain(company.toString());
		assertThat(SuggestedPromptWriter.SYSTEM).contains("JSON");
	}
}
