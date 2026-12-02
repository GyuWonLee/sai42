package a509.sai42.integration.procurement.attachment;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import a509.sai42.integration.procurement.attachment.AttachmentDownloadStatusPolicy.Decision;

class AttachmentDownloadStatusPolicyTest {

	@Test
	void URL_형식_오류만_한도와_관계없이_URL_INVALID다() {
		assertThat(decide(AttachmentDownloadFailure.INVALID_URL, false)).isEqualTo(Decision.URL_INVALID);
		assertThat(decide(AttachmentDownloadFailure.INVALID_URL, true)).isEqualTo(Decision.URL_INVALID);
	}

	@ParameterizedTest
	@EnumSource(value = AttachmentDownloadFailure.class, names = "INVALID_URL", mode = EnumSource.Mode.EXCLUDE)
	void 그_밖의_사유는_재시도_가능_여부와_관계없이_한도_전이면_다시_시도하고_한도에서_FAILED다(AttachmentDownloadFailure reason) {
		assertThat(decide(reason, false)).isEqualTo(Decision.RETRY);
		assertThat(decide(reason, true)).isEqualTo(Decision.FAILED);
	}

	@Test
	void 모든_실패_사유가_분류된다() {
		for (AttachmentDownloadFailure reason : AttachmentDownloadFailure.values()) {
			assertThat(decide(reason, false)).isNotNull();
		}
	}

	private static Decision decide(AttachmentDownloadFailure reason, boolean retryLimitReached) {
		return AttachmentDownloadStatusPolicy.decide(new AttachmentDownloadOutcome.Failed(reason, null), retryLimitReached);
	}
}
