package a509.sai42.analysis.taskfit.integration;

import java.util.Objects;

import tools.jackson.databind.json.JsonMapper;

import a509.sai42.analysis.taskfit.TaskFitAssessmentStage;

/**
 * 분석 시도마다 9.6 클라이언트를 만든다(11-11). {@link LedgerTaskMatchClient}는 분석 시도 하나의 원장 CALL({@link LedgerTaskMatchClient.Binding})에
 * 묶여 싱글턴 빈으로 둘 수 없으므로, 운영 {@code Bindings}가 이 팩토리로 시도마다 만든다.
 */
public final class TaskMatchClientFactory {

	private final LedgerTaskMatchClient.AiEndpoint ai;
	private final LedgerTaskMatchClient.GmsTransport gms;
	private final String model;

	public TaskMatchClientFactory(LedgerTaskMatchClient.AiEndpoint ai, LedgerTaskMatchClient.GmsTransport gms, String model) {
		this.ai = Objects.requireNonNull(ai);
		this.gms = Objects.requireNonNull(gms);
		if (model == null || model.isBlank()) throw new IllegalArgumentException("model");
		this.model = model;
	}

	public LedgerTaskMatchClient client(LedgerTaskMatchClient.Binding binding) {
		return new LedgerTaskMatchClient(new TaskMatchWire(new JsonMapper()), ai, gms, model, binding);
	}

	/** 이 분석 시도의 과업 적합도 단계. */
	public TaskFitAssessmentStage stage(LedgerTaskMatchClient.Binding binding) {
		return new TaskFitAssessmentStage(client(binding));
	}
}
