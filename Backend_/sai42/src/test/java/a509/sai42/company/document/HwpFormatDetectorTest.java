package a509.sai42.company.document;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import org.apache.poi.poifs.filesystem.POIFSFileSystem;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.*;
import a509.sai42.common.exception.BusinessException;

class HwpFormatDetectorTest {
    // 업로드 시험도 HWP 5.0 시험 파일로 쓴다
    static byte[] fixture(int flags, boolean hwp) throws Exception {
        try (var fs = new POIFSFileSystem(); var out = new ByteArrayOutputStream()) {
            byte[] header = new byte[256];
            System.arraycopy("HWP Document File".getBytes(StandardCharsets.US_ASCII),0,header,0,17);
            header[35]=5;header[36]=(byte)flags;
            var root=fs.getRoot();root.createDocument(hwp?"FileHeader":"WordDocument",new ByteArrayInputStream(header));
            root.createDocument("DocInfo",new ByteArrayInputStream(new byte[1]));root.createDirectory("BodyText");
            fs.writeFilesystem(out);return out.toByteArray();
        }
    }
    @Test void hwp5_컨테이너만_명시적으로_허용한다() throws Exception {
        assertThat(DocumentFormatDetector.detect(fixture(1,true),true)).isEqualTo(DocumentFormat.HWP);
        assertThatThrownBy(()->DocumentFormatDetector.detect(fixture(1,true))).isInstanceOf(BusinessException.class);
    }
    @Test void 구형DOC_암호_배포용과_손상파일을_거절한다() throws Exception {
        for(byte[] input:new byte[][]{fixture(0,false),fixture(2,true),fixture(4,true),new byte[512]}) {
            assertThatThrownBy(()->DocumentFormatDetector.detect(input,true)).isInstanceOf(BusinessException.class);
        }
    }
}
