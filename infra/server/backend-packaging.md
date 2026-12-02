# 백엔드 이미지 패키징

현재 원격 backend의 `Backend_/sai42`를 그대로 빌드한다. Java 21, Spring Boot 4.1.1, Gradle wrapper 9.8.2는 기존 BE 설정이며 이번 작업에서 바꾸지 않았다.

저장소 루트에서:

```sh
docker build -t sai42-backend:local Backend_/sai42
```

Dockerfile은 공식 Temurin Java 21 JDK에서 `bootJar`를 만들고 JRE 이미지에는 JAR만 복사한다. 두 기반 이미지는 digest로 고정했다. Gradle 다운로드는 전용 BuildKit 캐시를 사용하며 호스트에 Java를 설치할 필요가 없다. 런타임은 UID/GID 10001로 실행한다. `EXPOSE 8080`은 이미지 메타데이터이고 호스트 포트를 공개하지 않는다.

`.dockerignore`는 빌드에 필요한 Gradle·src만 허용하고 `.env`·PEM·개인키·secrets 경로를 제외한다. 비밀값은 build ARG나 Dockerfile에 넣지 않고 실제 배포 때 주입한다. 소스에 직접 쓴 비밀값까지 자동 탐지해 주는 기능은 아니다.

## 2026-10-26 확인 결과

- 기준 backend: `6efb301c73acd82daea50a5c39bfa03018f8a715`.
- 실제 Docker 이미지 빌드 성공. Java 소스 컴파일·Spring Boot 실행 JAR 생성 확인.
- 포트와 네트워크가 없는 임시 컨테이너에서 UID 10001 및 실제 JAR의 Spring Boot layer 목록 읽기 성공.
- `bootJar` 검증이며 앱 통합 테스트·Spring 컨텍스트 시작·업무 API·운영 배포 성공은 아니다. 기존 BE 테스트를 임의로 추가하거나 비활성화하지 않았다.

## 실제 배포 전에 필요한 BE 산출물

현재 원격 backend의 application.properties에는 앱 이름만 있고 `.env.example`에는 공공 API 키 이름 4개만 있다. DB/Redis 운영 접속 설정과 Flyway migration은 확인되지 않았다. 아래 자료를 BE1 최종본과 대조한 뒤 운영 Compose를 작성한다.

| 필요한 자료 | 확인할 내용 |
|---|---|
| 운영 프로필·환경변수 예제 | DB·Redis·JWT·SMTP·저장소 등의 실제 키 이름과 필수 여부 |
| Flyway 코드와 설정 | 스키마·migration 이력, 계정 분리 여부, 실제 적용 시점 |
| 상태 확인 경로 | 프록시와 배포 검증에 사용할 경로·포트·인증 조건 |
| 운영 DB 접속 경로 | RDS 지급 상태 또는 합의한 임시 DB, TLS·CA 제공 경로 |
| AI 연동 구현 | FastAPI 서비스 코드·실행 명령·포트·필수 변수·BE 호출 계약 |

확인한 원격 브랜치에 Python 서비스 파일이 없고 로컬 ai-lab/scripts에도 FastAPI 앱이 없다. 실험 스크립트를 서비스로 간주하지 않는다. 없는 서비스를 위한 더미 앱·추측한 운영 Compose·미검증 외부 포트는 만들지 않는다.

BE 설정 반영을 기다리는 동안 GitLab Runner와 빌드 전용 CI는 별도로 준비할 수 있다. 자동 배포는 실제 앱 설정과 수동 기동 검증이 끝난 뒤 연결한다. GitLab Container Registry 제공 여부는 아직 확정되지 않았으므로 이미지 원격 보관 방식을 가정하지 않는다.
