package a509.sai42.notice.version;

import java.util.Objects;
import java.util.Optional;

/**
 * 나라장터 용역 공고 1건의 취소 판정 결과.
 *
 * <p>구현 타입은 모두 패키지 밖에서 만들 수 없다. 판정은 {@link NoticeCancellationJudge}만 만들고,
 * 공고 등록 진입점({@link OpportunityRegistry#register})은 이 타입만 받아 {@link Kind#NORMAL}만 등록한다.
 * 그래서 "정상 판정이 끝난 공고만 ACTIVE로 등록된다"는 전제가 주석이 아니라 타입·접근 범위로 보장된다.</p>
 */
public sealed interface CancellationJudgment permits NormalJudgment, CancelledJudgment, UndeterminedJudgment {

	/** 판정 대상 관측. */
	ObservedServiceNotice notice();

	/** 원문 {@code ntceKindNm}. 원천이 주지 않았으면 null. 다듬지 않은 원문 그대로다. */
	String observedKind();

	Kind kind();

	/** {@link Kind#UNDETERMINED}일 때만 값이 있다. */
	default Optional<UndeterminedReason> undeterminedReason() {
		return Optional.empty();
	}

	enum Kind {
		/** 공식 자료가 정상(취소 아님)으로 명시한 값이 정확히 일치. 등록 대상 */
		NORMAL,
		/** 공식 자료의 취소 값({@code 취소공고})이 정확히 일치. 등록하지 않음(취소 저장·전환은 별도 계약) */
		CANCELLED,
		/** 정상으로도 취소로도 확정할 수 없음. 등록하지 않음(판정 보류, 보류 기록 구조는 별도 계약) */
		UNDETERMINED
	}

	enum UndeterminedReason {
		/** {@code ntceKindNm}이 없음(null·빈 문자열) */
		KIND_MISSING,
		/** 공식 자료에 없는 값, 또는 공백·변형이 섞여 정확히 일치하지 않는 값 */
		KIND_UNKNOWN,
		/** 공고번호 재확인 조회(inqryDiv=2)가 실패 */
		RECHECK_FAILED,
		/** 재확인 조회 결과가 최초 관측과 다름 */
		RECHECK_MISMATCH
	}
}

/** 정상 판정. 패키지 밖에서 생성할 수 없다. */
record NormalJudgment(ObservedServiceNotice notice, String observedKind) implements CancellationJudgment {

	NormalJudgment {
		Objects.requireNonNull(notice, "notice");
		Objects.requireNonNull(observedKind, "observedKind");
	}

	@Override
	public Kind kind() {
		return Kind.NORMAL;
	}
}

/** 취소 판정. 패키지 밖에서 생성할 수 없다. */
record CancelledJudgment(ObservedServiceNotice notice, String observedKind) implements CancellationJudgment {

	CancelledJudgment {
		Objects.requireNonNull(notice, "notice");
		Objects.requireNonNull(observedKind, "observedKind");
	}

	@Override
	public Kind kind() {
		return Kind.CANCELLED;
	}
}

/** 판정 보류. 패키지 밖에서 생성할 수 없다. */
record UndeterminedJudgment(ObservedServiceNotice notice, String observedKind, UndeterminedReason reason)
		implements CancellationJudgment {

	UndeterminedJudgment {
		Objects.requireNonNull(notice, "notice");
		Objects.requireNonNull(reason, "reason");
	}

	@Override
	public Kind kind() {
		return Kind.UNDETERMINED;
	}

	@Override
	public Optional<UndeterminedReason> undeterminedReason() {
		return Optional.of(reason);
	}
}
