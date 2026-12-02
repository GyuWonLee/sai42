package a509.sai42.integration.preview;

import java.io.InputStream;

/**
 * 원본을 PDF로 바꾼다(사용법은 패키지 설명). 변환이 꺼져 있으면({@code sai42.document.preview.enabled=false}) 빈이 없다.
 */
public interface PdfPreviewConverter {

	/**
	 * 지금 변환할 수 있는지. false면 변환기 설치·설정 오류로 이 서버가 쉬는 중이다. 작업자는 문서를 잡지 않는다
	 * (대기 그대로, 실패로 세지 않고 원본도 받지 않는다). 쉬는 동안 1분마다 설정을 확인해 통과하면 true로 돌아온다.
	 */
	boolean ready();

	/**
	 * 트랜잭션 밖에서 부른다(변환은 최대 수 분). 원본 스트림은 부르는 쪽이 닫는다.
	 *
	 * @return 결과. 다 쓴 뒤 닫는다(임시 폴더 삭제)
	 */
	PreviewResult convert(InputStream source, PreviewSourceFormat format);
}
