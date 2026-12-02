package a509.sai42.recommendation.api;
import java.time.Instant;
import java.util.*;
/** BE3 consumer port for fixed-version cards, current cancellation, and evidence visibility. */
public interface NoticeCardSource {
    Map<Key,Card> cards(Set<Key> keys);
    record Key(UUID noticeId,UUID noticeVersionId) { public Key { Objects.requireNonNull(noticeId); Objects.requireNonNull(noticeVersionId); } }
    record Classification(String code,String parentCode) {
        public Classification { if(code==null || code.isBlank() || parentCode!=null && parentCode.isBlank()) throw new IllegalArgumentException(); }
    }
    record Deadline(String type,Instant at) {
        public Deadline { if(type==null || type.isBlank() || at==null) throw new IllegalArgumentException(); }
    }
    /**
     * 추정가격(FE 11-11 요청·확정, 8.1 카드. 배정예산 아님). 7.1 공고 목록 {@code amount}와 같은 값·같은 모양: 025 추정금액(ESTIMATED_PRICE) 정수와
     * 저장된 통화(원천이 통화를 주지 않았으면 null). 행이 없거나 정수로 못 읽었으면 카드의 amount가 null이다.
     */
    record Amount(long value,String currency) {}
    /**
     * @param amount 추정가격. 신청 단위 버전은 부모 공고 버전 값. 없으면 null
     * @param bidClassificationNo 신청 단위의 입찰 분류 번호(기초금액 bidClsfcNo, 단위 키 {@code CLS:{번호}}의 번호). 한 공고의 단위 카드는
     * 제목이 부모 공고 제목과 같으므로 이 값으로 구분한다. DEFAULT 단위·공고 단위면 null(빈 문자열도 null).
     *        나라장터 원천에 분류 이름은 없어 번호만 준다
     */
    record Card(String title,String organization,Set<Classification> classifications,Deadline deadline,
                boolean noticeEvidenceReadable,boolean cancelled,Amount amount,String bidClassificationNo) {
        public Card { Objects.requireNonNull(title); Objects.requireNonNull(organization); classifications=Set.copyOf(classifications);
            if(bidClassificationNo!=null && bidClassificationNo.isBlank()) bidClassificationNo=null; }
        /** 분류 번호를 아직 넘기지 않는 구현용(bidClassificationNo null). */
        public Card(String title,String organization,Set<Classification> classifications,Deadline deadline,
                    boolean noticeEvidenceReadable,boolean cancelled,Amount amount) {
            this(title,organization,classifications,deadline,noticeEvidenceReadable,cancelled,amount,null);
        }
        /** 추정가격·분류 번호를 아직 넘기지 않는 구현용(둘 다 null). */
        public Card(String title,String organization,Set<Classification> classifications,Deadline deadline,
                    boolean noticeEvidenceReadable,boolean cancelled) {
            this(title,organization,classifications,deadline,noticeEvidenceReadable,cancelled,null,null);
        }
    }
}
