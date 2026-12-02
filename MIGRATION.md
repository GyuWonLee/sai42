# GitHub 이전 기록

- 이전일: 2026-12-02 (KST)
- 원본: SSAFY GitLab `s15-final/S15P31A509`
- 기준: 원본 `master`, 커밋 `e4b0644a44d3e9c0c38fd2185c6bfcb4fe82f016`
- 대상: `GyuWonLee/sai42`, 비공개, `main`
- 범위: 최종 통합본의 전체 추적 파일에서 아래 민감 자료를 제외한 스냅샷. 개발 브랜치·태그·과거 커밋·GitLab 이슈/MR·CI 변수·외부 저장소 객체는 이전하지 않았습니다.
- 과거 작성자 실명·이메일과 삭제된 민감정보를 전달하지 않도록 새 Git 기록으로 시작합니다. 원본 저장소는 변경하지 않았습니다.

## 개인정보 정리

팀원 실명을 익명 표기로 치환하고, 예시 도메인을 제외한 이메일을 일관된 `example.invalid` 주소로 치환했습니다. 연락처 패턴과 로컬 사용자 경로, 확인된 운영 공인 IP도 예시 값으로 치환했습니다. 테스트용 가상 개인정보와 마스킹 검증 코드는 유지합니다. 원본 2,822개 파일 중 9개 민감 가능 자료를 제외했습니다.

### 제외 파일

- `docs/images/company.jpg`
- `docs/images/home.jpg`
- `docs/images/landing.jpg`
- `docs/images/notice-detail.jpg`
- `docs/images/preparation.jpg`
- `docs/images/qualification.jpg`
- `docs/images/task-review.jpg`
- `exec/db/sai42_db_latest.dump`
- `frontend/public/demo/attachment.pdf`

운영 DB에서 만든 덤프는 이미 일부 익명화되어 있었지만 잔존 개인정보와 기업 자료를 충분히 검증할 수 없어 제외했습니다. 이미지 내부 텍스트와 PDF도 전부 비식별 처리되었다고 보장할 수 없어 제외했습니다. 브랜딩·기관 로고·일러스트는 보존했습니다.

## 검증

- Gitleaks 8.30.1로 원본과 정리본을 검사했습니다. 발견 14건은 테스트 UUID·요청 ID·SHA-256 해시·synthetic 토큰·SQL 함수 목록으로 확인했으며 실제 인증정보 발견으로 판단하지 않았습니다. 검출 항목을 숨기는 전역 예외 설정은 추가하지 않았습니다.
- 프론트엔드: `npm ci --ignore-scripts`, `npm test` (361개 통과), `npm run build` 통과.
- Python 244개 파일 구문 검사 통과.
- 일반 JSON 293개 파싱 통과. 주석이 허용되는 TypeScript 설정 2개는 일반 JSON 검사에서 제외하며 실제 TypeScript 빌드로 확인했습니다.
- Docker 엔진이 실행되지 않아 백엔드 Testcontainers 테스트와 전체 서비스 통합 실행은 검증하지 못했습니다.
- GitLab CI 구성은 참고용으로 보존했습니다. GitHub Actions 자동 배포나 원본 운영 서비스의 연결은 설정하지 않았습니다.

새 환경의 비밀값·외부 API 키·DB 초기 데이터는 별도로 설정해야 합니다. 운영 환경에서 사용하던 연락처·IP가 예시 값으로 바뀐 설정도 환경에 맞춰 지정해야 합니다.

## 기존 의존성 상태

`npm audit --omit=dev`에서 원본의 `react-router` 7.18.4에 high 등급 취약점 1개(관련 권고 2개)가 보고됐습니다. 이전 범위에서 의존성 버전은 변경하지 않았습니다. 배포 전 업데이트와 회귀 검증이 필요합니다.
