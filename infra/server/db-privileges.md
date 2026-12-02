# 운영 DB 계정·기본 권한 준비안

RDS 미지급으로 아직 실행하지 않았다. 59 최종 migration의 스키마/객체 소유자·Flyway history 위치를 확인한 뒤 지정 DB에서 적용한다. 아래 이름은 예시이며 실제 역할 생성·비밀번호 설정 스크립트가 아니다.

- Flyway 로그인/실제 객체 생성 역할: `sai42_migrator`. DDL과 migration 객체 소유.
- 앱 로그인: `sai42_app`. 필요한 테이블 DML·시퀀스 사용만 부여. migrator 역할 멤버십·스키마 CREATE·객체 소유권을 주지 않는다.
- 운영은 FLYWAY_USERNAME/FLYWAY_PASSWORD와 DB_USERNAME/DB_PASSWORD를 각각 주입한다. 로컬 fallback을 운영에 사용하지 않는다.

관리자에게 역할/권한 관리 권한이 있고 두 역할·DB·업무 스키마가 존재한다는 전제의 예제다. 실제 스키마를 `public`으로 확정한 것은 아니다.

```sql
GRANT CONNECT ON DATABASE sai42 TO sai42_migrator, sai42_app;
GRANT USAGE, CREATE ON SCHEMA public TO sai42_migrator;
GRANT USAGE ON SCHEMA public TO sai42_app;

-- 앞으로 migrator가 만드는 객체에만 적용된다.
ALTER DEFAULT PRIVILEGES FOR ROLE sai42_migrator IN SCHEMA public
  GRANT SELECT, INSERT, UPDATE, DELETE ON TABLES TO sai42_app;
ALTER DEFAULT PRIVILEGES FOR ROLE sai42_migrator IN SCHEMA public
  GRANT USAGE, SELECT ON SEQUENCES TO sai42_app;
```

기존 객체는 기본 권한 변경으로 소급되지 않는다. 지급 DB에 기존 객체가 있으면 소유자와 업무 테이블/시퀀스 목록을 확인한 뒤 대상별 GRANT를 추가한다. 앱에 TRUNCATE·DDL 권한은 부여하지 않는다. PUBLIC이나 다른 역할에서 얻는 CREATE/소유 권한이 없는지도 확인한다. 공유 스키마의 PUBLIC 권한을 무조건 바꾸는 명령은 넣지 않는다.

테이블 기본 권한은 이름별 제외를 지원하지 않으므로 같은 스키마에 새로 생성된 Flyway history에도 위 DML이 적용된다. 59의 이력 위치를 확인해 별도 이력 스키마 또는 최초 migration 뒤 이력 DML REVOKE를 정하고, 서비스 트래픽 개방 전에 앱의 history 수정 거부를 확인한다. 다른 스키마를 임의로 앱 설정에 추가하지 않는다.

적용 완료 판정: (1) migrator로 새 업무 테이블/identity 또는 sequence 생성 (2) 앱 CRUD·시퀀스 사용 성공 (3) 앱 CREATE/ALTER/DROP·history 수정 거부 (4) 다음 migration의 새 객체에도 기본 권한 적용. 실제 RDS 검증 전에는 권한 설정 완료로 보고하지 않는다.

근거: [PostgreSQL16 ALTER DEFAULT PRIVILEGES](https://www.postgresql.org/docs/16/sql-alterdefaultprivileges.html). 기본 권한은 객체를 실제 생성한 역할 기준이며 기존 객체에는 적용되지 않는다.
