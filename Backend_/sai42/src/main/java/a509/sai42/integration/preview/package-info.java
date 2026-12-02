/**
 * 원본 보기용 PDF 변환 공용 부품(기업 문서·공고 첨부 공용). 변환기({@code convert.py})는 `tools/document-preview`에 있다.
 * <p>
 * 부품은 원본 스트림과 형식을 받아 PDF 임시 파일을 돌려주기만 한다. 변환 상태 저장·작업자(선점·재시도)·저장소 저장·파일 행·
 * 삭제·정리는 부르는 쪽이 자기 영역에서 한다(`company`: 157·076·{@code company-documents/}, `notice`: 자기 상태·007·
 * {@code notice-attachments/}).
 * <pre>{@code
 * PdfPreviewConverter converter = converters.getIfAvailable(); // 변환이 꺼져 있으면 빈이 없다
 * if (converter == null || !converter.ready()) return;         // 설정 오류로 쉬는 중이면 문서를 잡지 않는다
 * // 문서 선점 후
 * try (InputStream source = storage.open(area, key);
 *      PreviewResult result = converter.convert(source, PreviewSourceFormat.HWPX)) {
 *     switch (result.outcome()) {
 *         case OK -> store(result.pdf());   // 닫기 전에 옮긴다(닫으면 임시 폴더가 지워진다)
 *         case PERMANENT -> markFailed();   // 다시 해도 안 됨(미지원·손상·크기 초과)
 *         case RETRYABLE -> retryLater();   // 시간 초과·일시 오류, 횟수를 센다
 *         case SETUP, BUSY -> waitAndRetry(); // 설정 오류(이후 ready() false)·다른 변환 중, 횟수를 세지 않는다
 *     }
 * }
 * }</pre>
 * 서버당 동시 변환은 1건이고(부르는 쪽 모두 합계) 기다린 순서대로 자리를 준다. 설정은 {@code sai42.document.preview.*}.
 */
package a509.sai42.integration.preview;
