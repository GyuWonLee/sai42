<a id="top"></a>

<div align="center">
  <img src="frontend/public/brand/sai42-door-soft-balanced.png" alt="사이42의 열린 문" width="320" />
  <h1>사이42 · sai42</h1>
  <h3>수많은 공고 사이, 우리 기업에 맞는 기회를 찾다.</h3>
  <p>공고를 찾는 순간부터 참여를 준비하는 순간까지.<br /><strong>공고와 우리 회사 사이</strong>를 AI로 연결합니다.</p>
  <br />
  <p>SSAFY 15기 자율프로젝트 · 개인 보관용 사본</p>
  <p><a href="exec/01_포팅매뉴얼.md">포팅 매뉴얼</a> · <a href="MIGRATION.md">이전 및 개인정보 정리 내역</a></p>
  <br />
  <img src="https://img.shields.io/badge/React-19-61DAFB?logo=react&amp;logoColor=white" alt="React 19" />
  <img src="https://img.shields.io/badge/TypeScript-3178C6?logo=typescript&amp;logoColor=white" alt="TypeScript" />
  <img src="https://img.shields.io/badge/Spring_Boot-6DB33F?logo=springboot&amp;logoColor=white" alt="Spring Boot" />
  <img src="https://img.shields.io/badge/FastAPI-009688?logo=fastapi&amp;logoColor=white" alt="FastAPI" />
  <img src="https://img.shields.io/badge/PostgreSQL-4169E1?logo=postgresql&amp;logoColor=white" alt="PostgreSQL" />
  <br /><br />
</div>



---

| 🚪 서비스 알아보기 | 🛠️ 기술 살펴보기 | 📚 개발 시작하기 |
| :--- | :--- | :--- |
| [프로젝트 소개](#overview) | [핵심 기술](#technology) | [디렉터리 구조](#structure) |
| [주요 기능](#features) | [시스템 구성](#architecture) | [로컬 실행](#getting-started) |
| [사용 흐름](#journey) | [기술 스택](#stack) | [관련 문서](#docs) |


---

<a id="overview"></a>

## 🚪 프로젝트 소개

> **“이 공고, 우리 회사가 참여할 수 있을까?”**

나라장터에서 공고를 찾았더라도 참가 자격, 수행 과업, 평가 기준은 여러 첨부 문서에 흩어져 있습니다. 기업 담당자는 긴 문서를 읽고 회사의 인증·실적과 하나씩 대조해야 합니다.

**사이42**는 공고 첨부에서 AI로 참가 자격과 평가 항목을 추출하고, 공공 API로 수집한 기업 프로필과 비교해 **참여를 검토할 공고와 그 근거**를 보여주는 서비스입니다. 공고 탐색에서 일정과 제출 서류를 관리하는 참여 준비로 이어집니다.

| 🔎 우리 회사에 맞게 | 📄 근거를 확인하며 | ✅ 준비까지 이어서 |
| :--- | :--- | :--- |
| 기업 정보와 관심 분야를 바탕으로 공고 탐색 | 참가 자격·과업·평가 기준과 회사 근거 비교 | 마감 일정·준비 항목·담당자 관리 |

<a id="features"></a>

## ✨ 주요 기능

| 기능 | 이렇게 사용해요 |
| :--- | :--- |
| 🏢 **기업 프로필** | 사업자 정보, 조달 등록, 실적, 특허 등 회사 정보를 모아 확인합니다. |
| 🎯 **맞춤 공고** | 참가 자격 충족 여부와 추천 이유를 살펴보고 검토할 공고를 찾습니다. |
| 🔎 **전체 공고 탐색** | 공고를 검색하고 필요한 조건으로 좁혀봅니다. |
| 📑 **공고 상세·판정** | 사업 개요, 주요 과업, 자격 조건, 평가 기준을 회사 정보와 함께 확인합니다. |
| 🔗 **원문·첨부 확인** | 분석 내용을 원문·첨부 및 정정 이력과 함께 검토합니다. |
| 💬 **공고 대화** | 공고와 회사 정보에 관해 질문하고 관련 근거를 확인합니다. |
| 📂 **자료함** | 회사 서류를 모아두고 참여 준비 항목에 연결합니다. |
| 🗓️ **참여 준비** | 관심 공고의 일정, 체크리스트, 제출 서류와 담당자를 관리합니다. |
| 👥 **팀 협업** | 팀 메모와 회사 소속·팀원 관리를 통해 함께 검토합니다. |

> 기능별 서버 연동 범위는 [프론트엔드 안내](frontend/README.md#api와-예시-화면)를 참고하세요. 추천·대화·자료함 등에는 시연 구현이 포함되어 있습니다.

---

## 화면 자료

아래 화면은 프론트엔드 데모 모드(`npm run dev:demo`)의 **예시 데이터**로 캡처했습니다. 운영 데이터가 포함된 화면 캡처와 원본 시연 PDF는 개인정보 보호를 위해 제외했습니다.

<p align="center">
  <img src="docs/images/demo/landing.jpg" width="800" alt="서비스 소개 화면" />
</p>

<div align="center">

| 맞춤 공고 | 공고 목록 |
| :---: | :---: |
| <img src="docs/images/demo/home.jpg" width="400" alt="적합도와 추천 이유를 보여주는 맞춤 공고 화면" /> | <img src="docs/images/demo/notices.jpg" width="400" alt="적합 분석 결과가 표시된 전체 공고 목록" /> |
| **공고 상세** | **참여 준비** |
| <img src="docs/images/demo/detail.jpg" width="400" alt="참가 자격과 과업 적합성을 요약한 공고 상세" /> | <img src="docs/images/demo/prepare.jpg" width="400" alt="공고별 마감 일정을 보여주는 참여 준비 화면" /> |

</div>

<a id="journey"></a>

## 🧭 사용자 흐름

```mermaid
flowchart LR
    A[기업 가입] --> B[회사 정보 확인]
    B --> C[맞춤 공고 탐색]
    C --> D[자격·과업·평가 기준 검토]
    D --> E[원문 근거 확인·질문]
    E --> F[참여 준비]
    F --> G[일정·서류·담당자 관리]
```

예를 들어, AI 상담 시스템 구축 경험이 있는 회사라면 관련 공고의 자격 조건과 과업을 회사 실적에 대조합니다. 추가로 확인할 내용은 원문과 대화에서 살펴본 뒤, 참여할 공고를 준비 목록에 넣어 마감과 제출 항목을 관리합니다.

<a id="technology"></a>

## 🧠 핵심 기술

| 기술 | 적용 내용 |
| :--- | :--- |
| **공고 문서 구조화** | PDF·HWPX·DOCX 등 첨부를 파싱하고 참가 자격·과업·평가 항목을 구조화합니다. HWP는 Windows worker에서 HWPX로 변환합니다. |
| **근거 추적** | 문서 버전과 근거 위치를 보존해 추출 결과를 원문에서 확인할 수 있도록 합니다. |
| **기업 정보 수집·비교** | 공공 API로 기업 정보를 수집하고 공고 조건과 비교합니다. 자격 충족과 과업 적합성은 구분해 다룹니다. |
| **문서 근거 재정렬** | BM25 및 선택적 cross-encoder 경로로 질문과 관련된 근거 후보를 재정렬합니다. |
| **대화 응답 스트리밍** | 공고·기업 정보 조회와 연결되는 대화 API와 SSE 응답 경로를 구성합니다. |

상세 계약과 지원 범위는 [AI 연동 계약](docs/ai/internal-api-contract.md), [대화 계약](docs/ai/chat-contract.md), [AI 서버 부록](exec/04_부록_AI서버.md)에서 확인할 수 있습니다.

<a id="architecture"></a>

## 🏗️ 시스템 구성

```mermaid
flowchart TB
    USER[사용자 브라우저] --> NGINX[Nginx · HTTPS]
    NGINX --> FE[React 정적 웹]
    NGINX --> BE[Spring Boot API]
    BE --> DB[(RDS PostgreSQL · pgvector)]
    BE --> REDIS[(Redis)]
    BE --> S3[AWS S3 · 문서 저장]
    BE --> PUBLIC[나라장터 · 기업 정보 공공 API]
    BE --> GMS[GMS · LLM]
    BE -->|전용 SSH 터널| AI[FastAPI · 문서 파싱·후처리·대화]
    WORKER[Windows HWP 변환 worker] -->|SSH 작업 큐| AI
```

백엔드와 AI 서버를 분리하고, AI API는 전용 SSH 터널로 연결합니다. 운영 구성과 배포 절차는 [포팅 매뉴얼](exec/01_포팅매뉴얼.md)에 정리했습니다.

<a id="stack"></a>

## 🛠️ 기술 스택

| 구분 | 기술 |
| :--- | :--- |
| **Frontend** | React 19 · TypeScript · Vite · Tailwind CSS · Motion |
| **Backend** | Java 21 · Spring Boot · Gradle · Flyway |
| **AI · 문서 처리** | Python 3.12 · FastAPI · PyMuPDF · python-hwpx · Docling · HWP SDK |
| **Data · Storage** | PostgreSQL 16 · pgvector · Redis · AWS S3 |
| **Infrastructure** | AWS EC2 · RDS · Nginx · Docker Compose · GitLab CI/CD |

## 프로젝트 기여

SSAFY 팀 프로젝트의 최종 통합 소스를 보관한 저장소입니다. 백엔드, AI·인프라, 프론트엔드·디자인의 협업 결과이며 개인 단독 개발 결과물이 아닙니다. 팀원의 실명과 연락처는 제거했습니다.

<a id="structure"></a>

## 🗂️ 디렉터리 구조

```text
.
├── frontend/          # React 웹 · 서비스 소개 · 기업/운영자 화면
├── Backend_/sai42/    # Spring Boot API · 수집 · 분석 · 참여 준비
├── ai-lab/            # 문서 파싱 · 구조화 후처리 · 대화 API
├── infra/             # 운영/로컬 환경 · CI/CD · 서버 구성
├── docs/              # API/기능 명세 · ERD · 기술 문서 · 화면 이미지
└── exec/              # 포팅 매뉴얼 · 외부 서비스 · 시연 시나리오
```

> 원본 `master` 최종 통합본을 `main`으로 이전했습니다. 개인정보가 담길 수 있는 과거 커밋과 개발 브랜치 기록은 포함하지 않습니다.

<a id="getting-started"></a>

## 🚀 로컬 실행

```bash
cd frontend
npm ci
npm run dev
```

서비스 소개는 `/`에서 확인할 수 있습니다. 예시 데이터로 둘러보려면 `npm run dev:demo`로 실행한 뒤 `/login`의 **역할별로 둘러보기**를 이용합니다.

DB 덤프는 제공하지 않으며 새 로컬 DB의 스키마는 Flyway로 생성합니다. GitLab CI 구성은 참고용으로 보존되었으며 GitHub 자동 배포는 설정하지 않았습니다. 운영 주소·연락처가 예시 값으로 치환된 설정은 각자 환경에 맞춰야 합니다.

전체 서비스의 환경 설정과 빌드·배포 순서는 [포팅 매뉴얼](exec/01_포팅매뉴얼.md)을 따릅니다.

| 파트 | 실행·설정 안내 |
| :--- | :--- |
| Frontend | [프론트엔드 README](frontend/README.md) |
| Backend | [백엔드 README](Backend_/sai42/README.md) |
| AI | [AI README](ai-lab/README.md) · [AI 서버 부록](exec/04_부록_AI서버.md) |
| Infrastructure | [로컬 환경](infra/local/README.md) · [운영 환경](infra/prod/README.md) |

<a id="docs"></a>

## 📚 관련 문서

| 문서 | 내용 |
| :--- | :--- |
| [제출 문서 모음](exec/README.md) | 포팅·외부 서비스·시연 안내 (DB 덤프 제외) |
| [포팅 매뉴얼](exec/01_포팅매뉴얼.md) | 실행 환경, 빌드, 배포와 복원 절차 |
| [외부 서비스](exec/02_외부서비스.md) | 외부 API와 연동 설정 |
| [시연 시나리오](exec/03_시연시나리오.md) | 기업 사용자·운영자 시연 흐름 |
| [기능 명세서](docs/사이42_기능명세서_2026-11-03.md) | 기능과 업무 규칙 |
| [API 명세서](docs/사이42_API명세서_2026-11-07.md) | 요청·응답과 연동 계약 |
| [통합 ERD](docs/사이42_통합ERD_최종v4_2026-11-07.md) | 데이터 모델과 관계 |
| [Git 협업 규칙](docs/git-convention.md) | 브랜치·커밋 규칙 |

---

<p align="center"><strong>공고와 우리 회사 사이, 사이42</strong><br /><br /><a href="#top">↑ 맨 위로</a></p>
