package a509.sai42.user.notification.delivery;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.EnumMap;
import java.util.Map;

import org.springframework.core.io.ClassPathResource;
import org.springframework.stereotype.Component;

import com.samskivert.mustache.Mustache;
import com.samskivert.mustache.Template;

/**
 * 알림 메일 본문 템플릿(resources/templates/notification/{종류}.html·.txt). HTML은 값을 이스케이프하고, 텍스트는 그대로 넣는다.
 * 템플릿은 로직이 없고(Mustache) 서버 시작 때 한 번 읽는다. 프런트엔드 시안이 오면 HTML 파일만 바꾼다.
 */
@Component
class NotificationTemplates {

	private final Map<NotificationType, Template> html = new EnumMap<>(NotificationType.class);
	private final Map<NotificationType, Template> text = new EnumMap<>(NotificationType.class);

	NotificationTemplates() {
		Mustache.Compiler htmlCompiler = Mustache.compiler().defaultValue("");
		Mustache.Compiler textCompiler = Mustache.compiler().defaultValue("").escapeHTML(false);
		for (NotificationType type : NotificationType.values()) {
			html.put(type, htmlCompiler.compile(read(type, "html")));
			text.put(type, textCompiler.compile(read(type, "txt")));
		}
	}

	String html(NotificationType type, Map<String, Object> model) {
		return html.get(type).execute(model);
	}

	String text(NotificationType type, Map<String, Object> model) {
		return text.get(type).execute(model);
	}

	private static String read(NotificationType type, String extension) {
		String path = "templates/notification/" + type.name().toLowerCase() + "." + extension;
		try (InputStream in = new ClassPathResource(path).getInputStream()) {
			return new String(in.readAllBytes(), StandardCharsets.UTF_8);
		} catch (IOException e) {
			throw new IllegalStateException("알림 메일 템플릿이 없습니다: " + path, e);
		}
	}
}
