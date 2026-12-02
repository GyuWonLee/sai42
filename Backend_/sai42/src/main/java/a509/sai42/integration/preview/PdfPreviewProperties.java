package a509.sai42.integration.preview;

import java.nio.file.Path;
import java.time.Duration;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.util.unit.DataSize;

/**
 * PDF 변환 공용 부품 설정. 기본값은 application.yml(sai42.document.preview).
 *
 * @param enabled  변환기가 설치된 서버에서만 true(꺼져 있으면 부품 빈이 없다)
 * @param python   파이썬 실행 경로
 * @param script   변환기({@code convert.py}) 경로
 * @param workDir  변환 임시 폴더를 만들 곳
 * @param timeout  한 번 변환의 상한. 넘으면 프로세스(자식 포함)를 강제 종료한다(변환기 자체 상한 120초 + 여유)
 * @param maxBytes 입력·출력 파일 상한
 * @param busyWait 다른 변환이 끝나기를 기다리는 시간. 넘으면 BUSY
 * @param setupCheckInterval 설치·설정 오류로 쉬는 동안 {@code --check}로 다시 확인하는 간격
 * @param setupAlertInterval 쉬는 동안 오류 로그를 다시 남기는 간격
 */
@ConfigurationProperties(prefix = "sai42.document.preview")
public record PdfPreviewProperties(boolean enabled, String python, String script, Path workDir, Duration timeout,
								   DataSize maxBytes, Duration busyWait, Duration setupCheckInterval,
								   Duration setupAlertInterval) {
}
