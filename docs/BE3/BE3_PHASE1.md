# BE3 phase-1 Flyway installation

Implemented from the confirmed C02 contract on 2026-11-04, from `origin/ec` at `182d011`.
The subsequent discussion of quality-denied request completion and READY recovery notifications is not included.

## Installation scope

Twelve new `_03` migrations, `V202611052100_03` through `V202611052111_03`:

1. 133 quality policy store, immutable policy body and fixed v1 seed.
2. `fn_quality_policy`: current 133 policy, deterministic reasons and `POLICY_MISSING` deny result.
3. Existing normalized application-context, hash and result-summary validators.
4. Revision-chain and advisory-lock helpers, extracted from workflow files without duplicate definitions.
5. BE2-approved `fn_check_quality_decision_json(jsonb, boolean DEFAULT false)`.
6. Fourteen BE3 domains and twelve result/job/dispatch/invalidation tables and indexes.
7. Internal foreign keys.
8. External foreign keys only to already supplied owner tables.
9. Integrity function definitions only; their phase-2 triggers are not installed.
10. `v_operational_readiness` with `security_invoker=true`.
11. Reanalysis acceptance function definition only.
12. Invalidation function definitions, including stable `user_supplements.item_id` tracing across versions.

133 makes thirteen BE3 tables in total. `d_judgment_status` is BE3-owned and is not assumed to be a BE1 prerequisite.
The installed validator is the actual closed-schema implementation; no TEST_ONLY domains or permissive validators
are imported. Functions with fixed object references bind to Flyway's default schema; production uses `public`,
while isolated installation tests can migrate separate schemas.

The 2026-11-05 fetch found `origin/backend` at `2304030` (maximum `202611051810_02`) and the largest fetched branch version at `202611051820_01`. This revision renumbers the unmerged twelve-file installation to `V202611052100_03` through `V202611052111_03`. See `be3-phase1-renumbering.json` for the old/new mapping. No deployed database was queried; verify that no old file has been applied before using this package. If any has been applied, stop and design follow-up migrations rather than renaming or repairing history. Recheck backend
and open MR versions immediately before a backend merge. Never amend an already applied migration or enable
out-of-order migration as a workaround.

## Phase 1 remains inactive

The creation transaction revokes PUBLIC/application table privileges, dependent sequence privileges and function
execution, including direct grants automatically created by ALTER DEFAULT PRIVILEGES. This includes the readiness
view, whose default ACL otherwise follows ON TABLES privileges. If `sai42_app` exists and still has effective
read/write/function execution rights through ownership or role membership, migration fails instead of claiming isolation.
REVOKE does not remove privileges held by another inherited role; membership is not changed to hide that failure.
An absent runtime role is not created by Flyway. Any role provisioned later must follow the same inactive ACL policy.

No Gateway, worker, outbox consumer, publication trigger or runtime activation helper is enabled here. Readiness
and pure-check functions are also not granted to the application by these migrations; diagnostic use is by the owner
or a separately reviewed read-only role. Owner tests are not evidence that app workflows may execute.

**Infrastructure prerequisites before operational deployment:** the current `infra/prod/after-migration-grants.sql`
would regrant DML on every owned business table and the existing validation could then pass despite the broken
isolation. Excluding BE3 only from grants, without changing `Migrate.java`, instead causes Business grants missing.
The infra owner must use the same explicit object-list file for blanket grants and generic business validation,
and separately check phase-specific effective privileges. Views are already outside the existing relkind r/p grants;
their effective SELECT denial must still be checked. This implementation does not modify infra-owned files or claim
that grants remain closed if the old blanket grant script is executed afterward. Confirm actual roles, owners,
membership, schema CREATE and default ACLs with infra; do not infer production settings from local tests.
Shared BE1/BE2 tables and global default privileges are not changed by BE3 migrations.

### C02 object inventory and deployment gate (2026-11-04)

`be3-phase1-objects.tsv` is the BE3 delivery inventory: kind, schema, name, complete input argument types.
The `-` marker means no arguments (or not applicable to tables/views); it is not a PostgreSQL type.
The file contains **13 tables, 1 view and 35 functions** in public. The previously reported 33 functions was an
incorrect count; the exact SQL definitions and PostgreSQL16 catalog are the verification basis. No dependent
serial/identity sequences are expected. Infra can consume this explicit file as the common list; the actual
deployment path and reader integration remain infra-owned work. Do not copy a second independently maintained list.
The migration test resolves every signature, verifies effective application ACLs, and detects unlisted BE3 functions.

1. Merge infra changes and verify the list/grants/checker are actually installed on the deployment execution path.
2. Before BE3 migration, absent BE3 objects are allowed; the list itself must still be present and valid.
3. Recheck maximum migration version and compare this inventory with the BE3 commit being deployed.
4. Apply BE3 migrations; now required objects must all exist. Open application traffic only after privilege checks
   pass. On failure stop activation of the new version.
5. Rerun the updated common grants and verify BE3 read/write/EXECUTE denial and existing BE1/BE2 privileges remain.

BE1 final review is complete (user-reported agreement on 2026-11-04): shared BE1 objects are untouched and deletion
continues to return 503 ANALYSIS_INVALIDATION_FAILED until the Gateway is ready. Infra operational checks,
runtime installer execution owner/timing and phase-2 activation approval remain open. No production deployment,
infra rerun verification or Gateway activation is performed by these changes.

The BE2 migration-order test accepts the agreed `_03` suffix; its duplicate, baseline/upgrade, migrate and validate
assertions remain intact.

## Deferred phase 2

- `processing_run` start/final-quality foreign keys and `requirement` result foreign key.
- Analysis identity/current recommendation/history views that require the full dependency set.
- Integrity trigger installation and full publication/finalization/block workflows.
- Explicit runtime grants, Gateway beans and operator-approved activation.
- B-plan result-set/adoption structure, new comparison-result schema, and durable LLM artifacts/execution stores.

Function bodies with phase-2 references are definitions only and must not be invoked before their dependencies and
integrity protection are installed. Existing COMPANY_SHARED zero-target and recovery-event decisions are not closed
by importing the legacy acceptance definition. No recommendation-quality recovery event or new disposition is added.
NOT_APPLICABLE in the policy seed still requires independently established applicability evidence; the policy function
does not generate that evidence. Policy schema v1 expects both allow flags true, as in the immutable approved v1 seed;
future policy schemas need explicit function/config compatibility review.

## Verification

PostgreSQL 16 Testcontainers tests use only the real migration directory. They cover fresh/multi-schema installation,
upgrade from the ec baseline, Flyway validate/repeated migrate, strict JSON shape and final-phase requirements,
policy reason priority/missing policy/immutability/current uniqueness, and effective application ACL rejection with
table/sequence/function default grants already configured. Existing owner-table privileges are preserved. The full
backend suite and bootJar are checked before push; no remote DB is migrated by this work.

2026-11-04 local results: all 23 new BE3 migration cases passed; the complete backend suite ran 1,162 cases
(1,160 passed, 2 skipped, 0 failed/errors) and bootJar succeeded. The fresh-install/upgrade ordering test also passed
with `_03` allowed. These are local PostgreSQL16 results, not a report of operational deployment or GitLab CI success.

2026-11-04 C02 follow-up: BE3 coverage increased to 27 cases (manifest/catalog/ACL and three inherited-default-ACL
failure paths); the migration-order test also passed. The complete backend suite ran 1,166 cases
(1,164 passed, 2 skipped, 0 failures/errors), and bootJar succeeded. See `BE3_C02_HANDOFF.md` for infra delivery.

## 2026-11-05 confirmed-contract refresh

- Existing `ec` already contains the three-stage GMS implementation. This branch also merges the missing fixed-input fingerprint commit `0a10aa0`; this does not approve new LLM result persistence or scoring policy.
- The 13 tables, 1 view, 35 function signatures and sequence expectation are unchanged. The object TSV is byte-identical to `9ed1ce7` (SHA-256 `d7e862bfe0e2bd2fd3c9c57f53401f771ecf3f6972399e113b0b9f18e87acd14`). Only the migration filenames are renumbered; compare the new immutable commit and package manifest before deployment.
- New PostgreSQL16 fixtures distinguish absent installation, orphan object without history, completed history without required view, changed installed checksum, and a middle-file failure leaving six earlier successful commits. These are tests, not an installed infra deployment checker.
- The owner-side structural fixture oracle does not replace effective-role/grants checks. A structure-complete result is not permission to open traffic.
- B-plan schema/IDs, full 103 reason mappings and set/count finalization, READY events/review, the new PLAN/CALL ledger and purge executor still require their remaining dependencies/contracts. They are not silently installed here.
- No operational app role, Gateway, worker, outbox consumer, general grants or runtime permission installer is activated. Keep this review separate from deployment approval.

2026-11-05 재번호 검증: PostgreSQL16 설치/부분 설치/ACL 등 BE3 31건 및 순서 검사 통과. 최신 backend0439d64와 동일 migration 집합(2304030 이후 migration 변경 없음)의 실제 SQL76개를 합친 격리DB에서도 BE3 31건 통과. ec 기반 전체 회귀1173건 중1171성공/2skip/실패·오류0, bootJar 통과. 무효화 테스트의 로컬 미추적 SQL 의존을 제거한 최종 실행 결과이며 운영 적용/권한 검증/원격 CI 결과가 아니다.
