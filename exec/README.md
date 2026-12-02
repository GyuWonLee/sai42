> **이전본 안내:** 운영 DB 덤프와 실제 화면 캡처·시연 PDF는 개인정보 보호를 위해 제외했습니다. 아래 원본 복원·시연 절차 중 해당 파일이 필요한 부분은 사용할 수 없습니다. 자세한 내용은 [이전 기록](../MIGRATION.md)을 확인하세요.

# 사이42(sai42) 포팅 매뉴얼

운영 서비스: https://sai42.kr

나라장터 공고 첨부에서 AI로 참가 자격·평가 항목을 추출하고, 공공 API로 수집한 기업 프로필과 비교해 참여 가능한 공고를 추천하는 서비스다. 이 폴더는 소스를 받은 사람이 빌드·배포·DB 복원까지 따라 할 수 있게 정리한 문서다. 소스 코드는 복사하지 않고 저장소 원본 파일을 상대 링크로 가리킨다.

## 제출 항목과 문서

| 제출 항목 | 문서 |
| --- | --- |
| 1. 빌드·배포 문서: JVM·웹서버·WAS 종류와 버전, 빌드 환경 변수, 배포 특이사항, 계정·프로퍼티 정의 파일 | [01_포팅매뉴얼.md](01_포팅매뉴얼.md), 별도 AI 서버는 [04_부록_AI서버.md](04_부록_AI서버.md) |
| 2. 외부 서비스 정보 | [02_외부서비스.md](02_외부서비스.md) |
| 3. DB 덤프 최신본 | [db/sai42_db_latest.dump](db/) (개인정보 Mock 처리), 설명 [db/README.md](db/README.md) |
| 4. 시연 시나리오 | [03_시연시나리오.md](03_시연시나리오.md) |

## 한눈에 보는 구성

| 구성 요소 | 제품·버전 | 위치 |
| --- | --- | --- |
| 웹서버 | Nginx (호스트, HTTPS 종료·정적 서빙·API 프록시) | SSAFY EC2 |
| WAS | Spring Boot 4.1.1 내장 Tomcat, Java 21 (Temurin) | SSAFY EC2, Docker |
| 프론트엔드 | React 19.2, TypeScript 6.0, Vite 8.3 | 정적 빌드 → Nginx |
| AI API | Python 3.12, FastAPI 0.162.0 (파싱·후처리·대화) | AWS EC2(CPU), systemd |
| HWP 변환 | 한컴 HWP SDK worker | Windows PC |
| RDB | PostgreSQL 16 + pgvector | AWS RDS |
| 캐시 | Redis 7.4.11 | SSAFY EC2, Docker |
| 객체 저장소 | AWS S3 | ap-northeast-2 |
| LLM | SSAFY GMS (OpenAI 호환) | 외부 |
| CI/CD | GitLab CI + SSH 고정 수신기 | `backend`/`frontend` 브랜치 |

## 저장소 구조

```text
S15P31A509/   (master = backend + frontend 브랜치 통합본)
├── Backend_/sai42/      Spring Boot API
├── frontend/            React 웹
├── ai-lab/notice_ai/    AI API (파싱·후처리·대화)
├── infra/
│   ├── prod/            운영 Compose, nginx, 배포 스크립트, 마이그레이션·권한 검사
│   ├── frontend/        FE 배포·배포 분기기
│   ├── ai/              AI 서버 systemd·배포 수신기
│   ├── server/          EC2 초기 구성, S3·DB 권한 문서
│   ├── local/           로컬 PostgreSQL·Redis
│   └── ci/              CI 보조
├── docs/                API 명세, AI 계약, BE 문서
└── exec/                이 폴더
```

## 처음부터 올리는 순서

1. EC2 두 대(웹·AI)와 RDS·S3를 준비한다. → [02 §4](02_외부서비스.md)
2. 웹 EC2에 Docker와 Nginx를 설치하고 보호 파일(`/opt/sai42/shared/secrets/runtime067/*.env`)을 만든다. → [01 §5.3, §6.1](01_포팅매뉴얼.md)
3. `migrate`로 스키마를 만들거나 [DB 덤프](db/README.md)를 복원한다.
4. Backend → Frontend → AI 서버 순서로 배포한다. → [01 §6](01_포팅매뉴얼.md), [04](04_부록_AI서버.md)
5. GitLab CI/CD 변수를 등록해 자동 배포를 켠다. → [01 §7](01_포팅매뉴얼.md)
6. 작업 스위치를 수집 → 첨부 → 파싱 → 구조화 순서로 하나씩 켠다.

## 비밀값

이 폴더에는 비밀번호, API 키, 토큰 값을 적지 않았다. 키 이름과 값이 있는 곳(서버 보호 파일, GitLab CI 변수)만 적었다.

## 남은 확인 항목

- `<FREEZE 후 확정>`: 개발 동결 후 운영 서버에서 실측해 채울 값(버전, 최종 커밋, 마이그레이션 번호, 덤프, 시연 계정)
- `TODO: 팀 확인`: 저장소만으로 확정할 수 없는 값(IDE, 도메인 등록처, GMS 발급 계정, Runner 호스트 등)

```bash
grep -rn "FREEZE 후\|TODO: 팀 확인" exec
```
