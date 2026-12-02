# S3 파일 저장소 운영 설정

운영 환경 변수:

```dotenv
FILE_STORAGE_TYPE=s3
S3_BUCKET=a509-sai42-files-20261028
AWS_REGION=ap-northeast-2
S3_MAX_UPLOAD_BYTES=20971520
```

AWS SDK 기본 자격증명 체인을 사용한다. 기본 지급 BE 서버는 프로젝트 계정과 별도이므로 현재는 S3 전용 IAM 사용자 키를 배포 secret으로 주입한다. AWS_ACCESS_KEY_ID와 AWS_SECRET_ACCESS_KEY 값은 소스·이미지·명령행·로그에 쓰지 않는다. 해당 계정의 EC2로 옮기면 인스턴스 역할 사용으로 전환할 수 있다. 이 문서에 실제 키를 기록하지 않는다.

버킷 퍼블릭 차단·ACL 비활성·SSE-S3 유지. 서버가 company-documents/, notice-attachments/, affiliation-documents/에 Get/Put/Delete, 해당 prefix만 ListBucket, GetBucketLocation을 갖는다. affiliation-documents의 서버 읽기는 허용하지만 서비스는 그 영역의 서명 URL을 발급하지 않는다.

업로드는 최대 크기만큼 임시 파일에 중계해 SHA256을 계산하고, 조건부 PUT(If-None-Match: *)으로 저장한다. 크기 제한 초과 시 업로드하지 않는다. 임시 파일은 성공·실패 모두 정리한다. ETag를 SHA256으로 간주하지 않는다. 존재 확인에서 prefix 제한 정책으로 403을 받은 경우 정확한 키 prefix 나열로 없음과 권한 실패를 구분한다.

서명 URL은 GET 전용이며 기본 최대10분, S3 최대7일 범위로 제한한다. URL 원문·서명 query는 로그에 남기지 않는다. 단일 PUT 방식을 사용하며 multipart 업로드는 추가하지 않았다.

이 설정 추가만으로 실제 앱 배포·환경변수 주입·AWS에서 Java 구현 호출이 완료되는 것은 아니다. 해당 검증 결과와 CI/CD 적용 기록은 작업 기록에서 구분한다.
