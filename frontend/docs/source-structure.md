# 프론트 소스 구조와 이름

2026-11-06 기준. 기존 URL, 화면 디자인, API 계약, 저장 키와 동작을 유지하면서 소스 위치와 파일명을 정리했다. 프로젝트 루트는 `frontend/`, 패키지명은 `sai42-frontend`다. Vite 진입점, 빌드 명령과 정적 리소스 경로는 유지한다.

개발·빌드 작업 디렉터리는 `frontend/`, 빌드 결과는 `frontend/dist/`를 사용한다. 브라우저에 이미 저장된 시연 데이터가 유지되도록 기존 저장 키는 변경하지 않는다.

## 파일을 두는 기준

| 위치 | 책임 |
| --- | --- |
| `src/app/App.tsx` | 라우트와 페이지 지연 로딩 |
| `src/app/store.tsx` | 여러 기능이 함께 쓰는 기존 전역 상태 |
| `src/app/layout/` | 사이드바·콘텐츠·채팅 영역을 조합하는 공통 틀 |
| `src/app/dev/` | 개발 검토 진입 도구 |
| `src/app/styles/` | 전역 테마와 디자인 시스템 |
| `src/features/<기능>/pages/` | 라우트 진입 화면, API·예시 화면 선택 |
| `src/features/<기능>/components/` | 해당 기능의 화면 구성 요소 |
| `src/features/<기능>/api/` | 서버 호출, 응답 타입, 조회 어댑터 |
| `src/features/<기능>/model/` | 대화·분석·자료함 등 상태 모델과 Provider |
| `src/features/<기능>/lib/` | 계산·조건·변환·기능별 보조 로직 |
| `src/features/<기능>/data/` | 기존 예시 데이터·카탈로그·개발 응답 |
| `src/features/<기능>/styles/` | 해당 기능 전용 CSS |
| `src/shared/` | 특정 기능에 속하지 않는 UI·브랜드·모션·HTTP·도구 |

기능 간 공통으로 쓰더라도 업무 의미가 특정 기능에 속하면 그 기능에 둔다. 예를 들어 공고 추천 기준은 `notices/lib/recommendations.ts`, 관심 분야 선택은 `company/components/CompanyInterests.tsx`에서 제공한다. 기존 전역 상태와 기능 간 의존 관계를 이번 작업에서 새로 설계하지는 않았다.

## 이름 규칙

- 폴더: 소문자. 기능명은 `preparation`처럼 의미가 분명한 이름을 사용한다.
- 페이지: `HomePage.tsx`, `PreparationPage.tsx`처럼 `PascalCase + Page.tsx`.
- 컴포넌트: `NoticeSummary.tsx`, `PreparationSchedule.tsx`처럼 `PascalCase.tsx`.
- 로직·모델: `noticeQuestions.ts`, `preparationSchedule.ts`처럼 역할이 드러나는 `camelCase.ts`.
- API: `profileApi.ts`, `noticeApi.ts`. 공통 요청 처리는 `shared/api/httpClient.ts`.
- 스타일: `notice-detail.css`, `preparation-schedule.css`처럼 `kebab-case.css`.
- 테스트: 대상 모듈과 맞춘 `*.test.ts`. 기존 실행 명령을 유지하도록 `tests/` 바로 아래에 둔다.
- import: 실제 소유 파일을 상대 경로로 명시한다. 대형 공통 barrel 파일로 다시 모으지 않는다.

## 자주 찾는 이전 경로

아래 경로는 모두 `src/` 기준이다.

| 이전 | 현재 |
| --- | --- |
| `App.tsx` | `app/App.tsx` |
| `store.tsx` | `app/store.tsx` |
| `index.css` | `app/styles/global.css` |
| `components/AppLayout.tsx` | `app/layout/AppLayout.tsx` |
| `pages/Home.tsx` | `features/home/pages/HomePage.tsx` |
| `pages/LandingScroll.tsx` | `features/landing/pages/LandingPage.tsx` |
| `pages/Landing.tsx` | `features/landing/pages/LandingPreviewPage.tsx` |
| `pages/Notices.tsx` | `features/notices/pages/NoticeListPage.tsx` |
| `pages/NoticeDetail.tsx` | `features/notices/pages/NoticeDetailPage.tsx` |
| `pages/NoticeDetailDesign.tsx` | `features/notices/pages/NoticeDetailPreviewPage.tsx` |
| `pages/Search.tsx` | `features/chat/pages/ChatRedirectPage.tsx` |
| `components/Assistant*.tsx` | `features/chat/components/Assistant*.tsx` |
| `pages/Prepare.tsx` | `features/preparation/pages/PreparationPage.tsx` |
| `components/PrepSchedule.tsx` | `features/preparation/components/PreparationSchedule.tsx` |
| `components/PrepDocumentChecklist.tsx` | `features/preparation/components/PreparationDocumentChecklist.tsx` |
| `components/GroupMap.tsx` | `features/notices/components/RecommendationMap.tsx` |
| `components/Access.tsx` | `features/auth/components/CompanyAccess.tsx` |
| `components/Motion.tsx` | `shared/motion/NavigationMotion.tsx` |
| `lib/api.ts` | `shared/api/httpClient.ts` |
| `lib/nav.ts` | `shared/lib/navigation.ts` |
| `lib/qa.ts` | `features/chat/lib/noticeQuestions.ts` |
| `lib/review.ts` | `features/chat/model/conversation.ts` |
| `lib/nudge.ts` | `features/chat/lib/assistantSuggestions.ts` |
| `lib/prep.ts` | `features/preparation/lib/preparation.ts` |
| `lib/requirements.ts` | `features/preparation/lib/documentRequirements.ts` |
| `lib/draft.ts` | `features/preparation/lib/preparationDraft.ts` |
| `lib/format.ts` | `features/notices/lib/noticeFormat.ts` |

## 기존 `components/ui.tsx` 분리

혼합된 UI 모듈은 아래 소유 파일에서 직접 import한다. 함수·컴포넌트의 기존 export 이름과 구현은 유지한다.

| 기존 export | 현재 파일 (`src/` 기준) |
| --- | --- |
| `btn`, `input` | `shared/ui/controlStyles.ts` |
| `Mark42`, `DoorMark`, `Logo` | `shared/brand/Logo.tsx` |
| `Tabs` | `shared/ui/Tabs.tsx` |
| `Panel`, `Section` | `shared/ui/Section.tsx` |
| `Field`, `CheckBox` | `shared/ui/Field.tsx` |
| `Hit` | `shared/ui/HighlightedText.tsx` |
| `Dropdown` | `shared/ui/Dropdown.tsx` |
| `CountUp` | `shared/ui/CountUp.tsx` |
| `StatusBadge`, `NewMark`, `UnseenMark`, `Dot` | `features/notices/components/NoticeStatus.tsx` |
| `CardBody`, `SummaryCard`, `NoticeCard` | `features/notices/components/NoticeCard.tsx` |
| `QUAL_CELL`, `QualBar` | `features/notices/components/QualificationBar.tsx` |
| `SaveButton` | `features/notices/components/SaveNoticeButton.tsx` |
| `recordFieldsOf`, `useSaveInterests`, `InterestChips`, `InterestPicker`, `InterestInline` | `features/company/components/CompanyInterests.tsx` |

## 데이터·스타일 수정 시

- `data/notices.ts`, `data/company.ts`는 기존 타입과 예시 데이터가 함께 있는 모듈이다. 위치만 옮겼으며 실제 서버 응답이라는 뜻이 아니다.
- `*Preview.ts`와 `*PreviewPage.tsx`는 개발 응답·디자인 예시다. 운영 화면의 조회 오류를 이 값으로 채우지 않는다.
- CSS의 내용과 로드 순서는 유지했다. 테마는 `app/styles/global.css`, 공통 스타일은 `app/styles/design-system.css`, 화면별 스타일은 각 기능의 `styles/`에서 찾는다.
- 자산은 `src/assets/agencies/`, `public/`에 유지한다. 파일명과 공개 URL을 바꾸면 외부 링크·출처 기록에 영향을 줄 수 있다.

## 확인 명령

```bash
npm test
npm run build
npm run build:share
```

구조를 다시 변경할 때는 정적 import뿐 아니라 지연 import, 테스트와 문서 경로도 함께 수정한다. 공고·회사·채팅·참여 준비를 실제로 열어 지연 로드와 스타일 적용을 확인한다.
