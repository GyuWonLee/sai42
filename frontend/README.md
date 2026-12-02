# 사이42 프론트엔드

공고 탐색, 회사 정보, 참여 검토와 준비를 연결하는 React·TypeScript 프론트엔드입니다. 서비스 화면과 개발용 예시 화면을 함께 관리합니다. 실제 API 연동 범위는 기능별로 다르므로 예시 데이터와 서버 응답을 구분합니다.

## 실행 및 검증

저장소의 `frontend` 디렉터리에서 실행합니다. 패키지명은 `sai42-frontend`입니다.

```bash
cd frontend
npm ci
npm run dev -- --host 127.0.0.1 --port 5189 --strictPort
npm test
npm run build
```

- `npm test`: `tests/*.test.ts` 실행
- `npm run build`: TypeScript 검사 후 운영 빌드 → `dist/`
- `npm run preview`: 운영 빌드 미리보기
- `npm run build:share`: 공유용 단일 HTML → `dist-share/index.html` (해시 라우팅·서버 없는 시연 모드)

## 소스 구조

```text
src/
├── main.tsx                 # Vite 진입점
├── app/                     # 라우터, 전역 상태, 공통 레이아웃, 개발 도구
│   ├── App.tsx
│   ├── store.tsx
│   ├── layout/
│   ├── dev/
│   └── styles/              # 전역 테마·디자인 시스템·공통 모션
├── features/                # 기능별 페이지·컴포넌트·API·로직·스타일
│   ├── auth/                # 로그인, 가입, 회사 소속 확인
│   ├── chat/                # 우측 대화, 전체 대화, 검색 연결
│   ├── company/             # 회사 프로필·관심 분야
│   ├── documents/           # 자료함
│   ├── home/                # 추천·전체·관심 분야 장면
│   ├── landing/             # 서비스 소개
│   ├── notices/             # 공고 목록·상세·검토
│   ├── preparation/         # 일정·체크리스트·접수
│   ├── settings/            # 설정·팀 관리
│   ├── admin/               # 운영자 화면
│   └── help/                # 사용 안내
├── shared/
│   ├── api/                 # 공통 HTTP·인증 토큰 처리
│   ├── brand/               # 브랜드·기관 로고
│   ├── lib/                 # 클립보드·이전 경로
│   ├── motion/              # 화면 전환·공통 애니메이션
│   └── ui/                  # 모달·입력·탭 등 공통 UI
└── assets/agencies/         # 기관 로고 원본과 출처

tests/                      # 기존 테스트와 fixtures
docs/                       # 구현·화면 기준 문서
public/                     # 경로로 제공하는 정적 리소스
```

각 기능에는 필요한 하위 폴더만 둡니다. 파일 배치와 이름 기준, 이전 경로 대응은 [소스 구조 안내](docs/source-structure.md)를 참고하세요.

## 주요 화면

| 주소 | 화면 | 페이지 파일 (`src/` 기준) |
| --- | --- | --- |
| `/` | 서비스 소개 | `features/landing/pages/LandingPage.tsx` |
| `/login`, `/signup` | 로그인·회원가입 | `features/auth/pages/` |
| `/home` | 맞춤 공고 | `features/home/pages/HomePage.tsx` |
| `/notices` | 공고 목록 | `features/notices/pages/NoticeListPage.tsx` |
| `/notices/:id` | 공고 상세 | `features/notices/pages/NoticeDetailPage.tsx` |
| `/company` | 회사 정보 | `features/company/pages/CompanyPage.tsx` |
| `/prepare` | 참여 준비 | `features/preparation/pages/PreparationPage.tsx` |
| `/documents` | 자료함 | `features/documents/pages/DocumentsPage.tsx` |
| `/settings` | 설정·팀 관리 | `features/settings/pages/SettingsPage.tsx` |
| `/verify` | 회사 소속·가입 요청 확인 | `features/auth/pages/VerificationPage.tsx` |
| `/admin` | 운영자 화면 | `features/admin/pages/AdminPage.tsx` |
| `/guide` | 사용 안내 | `features/help/pages/GuidePage.tsx` |
| `/search` | 이전 검색 주소 → 전체 대화로 연결 | `features/chat/pages/ChatRedirectPage.tsx` |

## API와 예시 화면

- 공통 요청은 `src/shared/api/httpClient.ts`, 기능별 요청·응답 계약은 해당 기능의 `api/`에서 관리합니다.
- 로그인·가입, 회사 프로필·관심 분야·직접 입력, 가입 요청 처리에 서버 호출이 연결되어 있습니다.
- 공고 목록·필터·상세, 저장, 읽음, 원문·첨부, 정정 이력, 팀 메모에 서버 API를 연결했습니다. 제공되지 않은 값은 예시 데이터로 채우지 않습니다.
- 서버 계정의 참여 준비는 회사 준비 목록과 개인 저장 목록을 조회합니다. 항목 체크, 직접 추가·수정·삭제, 본인 담당 지정·해제, 보관 자료 연결, 제출 항목 검증, 중단·재개를 서버 응답으로 갱신합니다.
- `requiredness`와 조건을 함께 표시하며, 미확정 항목을 임의로 선택 처리하거나 완료 조건을 프론트에서 다시 계산하지 않습니다. 항목 버전과 준비 버전을 구분하고 `412` 충돌 시 최신 정보를 다시 불러옵니다.
- 기본 서류(`defaultItem`), 연결 서류의 유효기간·관리자 변경 재확인 대기(`reviewPending`), 목록·상세의 서비스 범위와 분류 사유를 표시합니다. 기존 서류 연결과 체크는 유지하며 새 연결 제안의 제외 여부는 서버가 판단합니다.
- 추천·대화·분석 및 시연 계정의 준비 동작은 기존 예시 구현이 남아 있습니다. 자료함 전체 업로드 흐름은 이번 BE2 연결 범위에 포함되지 않으며, 준비 항목의 자료 선택만 실제 회사 자료 목록을 사용합니다.
- 다른 팀원 지정에는 팀원 목록의 `userId`가 추가로 필요합니다. 현재 `memberId`를 담당자 ID로 대체하지 않습니다. 접수 기록은 시연 기능이며 서버의 `COMPLETED`는 준비 완료를 의미합니다.

개발 서버의 API 설정:

| 변수 | 기본값 | 용도 |
| --- | --- | --- |
| `VITE_API_BASE_URL` | `/api/v1` | 클라이언트 API 기준 경로 |
| `SAI42_API_PROXY_TARGET` | `http://localhost:8080` | Vite `/api` 프록시 대상 |

환경 설정은 로컬 `.env.local` 등을 사용합니다. 토큰은 환경변수나 저장소에 넣지 않습니다.

개발 검토 화면은 개발 빌드에서만 제공합니다. 예를 들어 `/notices?dev=notice-api`는 API 응답 예시, `/notices?dev=notice-design`은 목록 디자인 예시입니다. 실제 조회 오류를 예시 모드로 대체하지 않습니다.

## 관련 문서

- [소스 구조·파일명 규칙](docs/source-structure.md)
- [화면 표시 원칙](docs/display-principles.md)
- [공고 API 연결 및 개발 시나리오](docs/NOTICE_API_7_1_7_2_2026-11-05.md)
- [BE2 저장·참여 준비·첨부·메모 연동](docs/BE2_INTEGRATION_2026-11-07.md)
- [BE2 11-08 추가 계약: 기본 서류·분류·유효기간·재확인 대기](docs/BE2_CONTRACT_UPDATE_2026-11-08.md)
- [참여 준비 팝업](docs/PREPARATION_POPUP_2026-11-05.md)
- [랜딩 미리보기](docs/landing-preview.md)
- [서비스 용어](docs/service-glossary.md)
