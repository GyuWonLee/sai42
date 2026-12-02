// BE3 전체 고정 봉투 v1 교환 벡터 생성기(독립 참조 구현: Node JSON.stringify + UTF-16 키 정렬 = RFC 8785, 정수·문자열 전용)
// 사용: node gen-be3-envelope-vectors.mjs <BE2 표본 json> <출력 json>
import { readFileSync, writeFileSync } from 'node:fs';
import { createHash } from 'node:crypto';

const [, , samplePath, outPath] = process.argv;
const sample = JSON.parse(readFileSync(samplePath, 'utf8'));
const port = sample.be3Port;

function jcs(v) {
  if (v === null || typeof v === 'boolean') return JSON.stringify(v);
  if (typeof v === 'number') {
    if (!Number.isSafeInteger(v)) throw new Error('only safe integers: ' + v);
    return String(v);
  }
  if (typeof v === 'string') return JSON.stringify(v);
  if (Array.isArray(v)) return '[' + v.map(jcs).join(',') + ']';
  const keys = Object.keys(v).sort(); // 기본 정렬 = UTF-16 코드 단위
  return '{' + keys.map(k => JSON.stringify(k) + ':' + jcs(v[k])).join(',') + '}';
}
const sha = s => createHash('sha256').update(Buffer.from(s, 'utf8')).digest('hex');
const vector = (id, note, input) => { const c = jcs(input); return { id, note, input, canonical: c, sha256: sha(c) }; };
const clone = o => JSON.parse(JSON.stringify(o));
const sorted = a => [...new Set(a)].sort();

// ---- V1: BE2 v2 표본(3_ready_with_evidence) 기반 정상 봉투 ----
const reps = sample.manifest.representativeTasks_011_013_009_006;
const coreOf = {};
for (const r of reps) if (r.disposition === 'ADOPTED') coreOf[r.core_task_key] = r.requirement_id;
const evidence = {};
for (const r of reps) {
  if (!['DIRECT', 'EQUIVALENT'].includes(r.link_role)) continue;
  const task = r.disposition === 'MERGED' ? coreOf[r.merged_into_key] : r.requirement_id;
  (evidence[task] ??= []).push(r.evidence_span_id);
}
const tasks = port.tasks.map(t => ({ taskId: t.taskId, noticeEvidenceIds: sorted(evidence[t.taskId] ?? []) }))
  .sort((a, b) => (a.taskId < b.taskId ? -1 : 1));
const rs = sample.manifest.resultSet_R;
const v1 = {
  envelopeSchemaVersion: 'be3-fixed-input/v1',
  subject: { companyId: '01a1beb6-0000-7000-8000-00000000c001', opportunityId: '01a1beb6-0000-7000-8000-00000000a002', dataBasis: 'COMPANY_SHARED' },
  notice: { noticeVersionId: port.noticeVersionId, versionNo: port.revisionNo },
  adoption: {
    bundleId: port.bundleId, pointerSeq: port.pointerSeq, bundleContentHash: port.contentHash,
    resultSets: rs.map(r => ({ resultSetId: r.id, sealSchemaVersion: r.seal_schema_version, sealHash: sample.sealHash }))
      .sort((a, b) => (a.resultSetId < b.resultSetId ? -1 : 1)),
  },
  tasks,
  weights: {
    mode: port.weights[0].basis, policy: port.weights[0].weightVersion,
    values: Object.fromEntries(port.weights.map(w => [w.taskId, String(w.weight)])),
  },
  eligibilityRules: port.eligibilityRules.map((r, i) => ({
    ruleId: r.ruleId, parentRuleId: r.parentRuleId, ordinal: i, kind: r.kind, logicalOperator: r.logicalOperator,
    mandatory: r.mandatory, noticeEvidenceIds: [],
  })),
  evaluationCriteria: port.criteria.map((c, i) => ({
    criterionId: c.criterionId, parentId: c.parentId, ordinal: i,
    maxScore: c.officialPoints == null ? null : String(c.officialPoints), method: c.scoringMethodText,
  })),
  structuredLimits: [],
  profile: {
    profileVersion: 3,
    companyEvidence: [
      { evidenceId: '01a1beb6-0000-7000-8000-0000000e0001', contentHash: 'a'.repeat(64) },
      { evidenceId: '01a1beb6-0000-7000-8000-0000000e0002', contentHash: 'b'.repeat(64) },
    ],
  },
  catalog: { criteriaCatalogVersion: 'be3-criteria-catalog/v0-draft', reasonCodeVersion: 'be3-reason-codes/v1' },
};

// ---- V2: 소수 문자열·정형 한도·최대 정수 ----
const v2 = clone(v1);
const [t1, t2] = v2.tasks.map(t => t.taskId);
v2.weights = { mode: 'MANUAL', policy: 'manual-weight/v1', values: { [t1]: '0.333333333333333333', [t2]: '0.666666666666666667' } };
v2.structuredLimits = [
  { limitId: '01a1beb6-0000-7000-8000-0000000f0002', source: 'BE3_EXTRACTION', kind: 'PERFORMANCE', operator: 'GTE', unit: 'COUNT', value: '2' },
  { limitId: '01a1beb6-0000-7000-8000-0000000f0001', source: 'BE2_010', kind: 'BUDGET', operator: 'LTE', unit: 'KRW', value: '300000000' },
].sort((a, b) => (a.limitId < b.limitId ? -1 : 1));
v2.adoption.pointerSeq = 9007199254740991;
v2.evaluationCriteria[0].maxScore = '12.5';

// ---- V4: 빈 집합·null 선택값(증명된 빈 과업) ----
const v4 = clone(v1);
v4.tasks = []; v4.weights = { mode: 'EQUAL', policy: 'equal-weight/v1', values: {} };
v4.eligibilityRules = [{ ruleId: v1.eligibilityRules[0].ruleId, parentRuleId: null, ordinal: 0, kind: 'LOGICAL', logicalOperator: null, mandatory: false, noticeEvidenceIds: [] }];
v4.evaluationCriteria = [{ criterionId: v1.evaluationCriteria[0].criterionId, parentId: null, ordinal: 0, maxScore: null, method: null }];
v4.profile.companyEvidence = [];
v4.subject.dataBasis = 'PUBLIC_ONLY';

// ---- V5: 자격 규칙 근거(BE2 회신 11-12: 010 규칙 노드 DIRECT·EQUIVALENT → 009) ----
const v5 = clone(v1);
v5.eligibilityRules[0].noticeEvidenceIds = sorted([v1.tasks[0].noticeEvidenceIds[0], '01a1beb6-0000-7000-8000-0000000d0001']);
const envelope = [
  vector('E1-normal', 'BE2 v2 표본 기반. 과업 근거 = 대표 011 + MERGED 구성원 011의 013 DIRECT·EQUIVALENT 009, 009 id 정렬', v1),
  vector('E2-decimals', '소수 문자열 가중치·한도, 정수 최대값 2^53-1', v2),
  vector('E4-empty', '빈 집합·null 선택값(증명된 빈 과업)', v4),
  vector('E5-rule-evidence', '자격 규칙 근거(010 규칙 DIRECT·EQUIVALENT 009, 정렬·중복 없음). 2026-11-12 추가', v5),
];

// ---- 거절 봉투: E1 변형 ----
const mutate = (id, note, f, text) => { const o = clone(v1); f(o); return { id, note, inputText: text ? text(JSON.stringify(o)) : JSON.stringify(o) }; };
const envelopeRejected = [
  mutate('missing-key', '필수 키 누락(catalog)', o => { delete o.catalog; }),
  mutate('extra-key', '추가 키(analysisId)', o => { o.analysisId = o.subject.companyId; }),
  mutate('null-for-absent', '필수 객체를 null로', o => { o.profile = null; }),
  mutate('wrong-version', '봉투 버전 불일치', o => { o.envelopeSchemaVersion = 'be3-fixed-input/v2'; }),
  mutate('unsorted-set', '근거 집합 역순', o => { o.tasks[1].noticeEvidenceIds.reverse(); }),
  mutate('duplicate-set', '근거 집합 중복', o => { o.tasks[0].noticeEvidenceIds.push(o.tasks[0].noticeEvidenceIds.at(-1)); }),
  mutate('unsorted-tasks', '과업 집합 역순', o => { o.tasks.reverse(); }),
  mutate('uppercase-uuid', 'UUID 대문자', o => { o.subject.companyId = o.subject.companyId.toUpperCase(); }),
  mutate('decimal-trailing-zero', '소수 끝 0', o => { o.weights.values[o.tasks[0].taskId] = '1.50'; }),
  mutate('decimal-exponent', '소수 지수 표기', o => { o.weights.values[o.tasks[0].taskId] = '1e3'; }),
  mutate('decimal-negative-zero', '-0', o => { o.evaluationCriteria[0].maxScore = '-0'; }),
  mutate('decimal-leading-plus', '+1', o => { o.evaluationCriteria[0].maxScore = '+1'; }),
  mutate('decimal-as-number', '소수를 JSON 숫자로', o => { o.evaluationCriteria[0].maxScore = 70; }),
  mutate('ordinal-gap', 'ordinal 불연속', o => { o.eligibilityRules[1].ordinal = 5; }),
  mutate('weights-keys-mismatch', '가중치 키 ≠ 과업 집합', o => { delete o.weights.values[o.tasks[0].taskId]; }),
  mutate('version-zero', '버전 0', o => { o.notice.versionNo = 0; }),
  mutate('negative-integer', '음수 정수', o => { o.profile.profileVersion = -1; }),
  mutate('integer-over-range', '2^53', o => { o.adoption.pointerSeq = 1; }, t => t.replace('"pointerSeq":1', '"pointerSeq":9007199254740992')),
  { id: 'unsorted-rule-evidence', note: '규칙 근거 집합 역순(2026-11-12 추가)', inputText: JSON.stringify((() => { const o = clone(v5); o.eligibilityRules[0].noticeEvidenceIds.reverse(); return o; })()) },
  mutate('float-integer', '정수 자리에 실수', o => { o.adoption.pointerSeq = 1; }, t => t.replace('"pointerSeq":1', '"pointerSeq":1.0')),
];

// ---- 범용 정규화 벡터 ----
const canonicalization = [
  vector('C1-numbers', '정수 범위 끝값·불리언·null·소수 문자열', { b: 9007199254740991, a: -9007199254740991, c: 0, d: [3, 1, 2], e: true, f: false, g: null, h: '0.333333333333333333' }),
  vector('C2-strings', '한글·이모지·제어문자 소문자 \\u 이스케이프·U+2028/2029 미이스케이프·/ 미이스케이프·DEL 원문', {
    ko: '한글 과업', emoji: '😀', ctl: '\u0001\u001f', ws: 'a\nb\tc\r\b\f', ls: '  ', bs: '\\', q: '"', slash: '/', del: '\u007f',
  }),
  vector('C3-utf16-key-order', '보조 평면 키(😀, D83D)가 U+FF61보다 앞(코드포인트 순서와 다름)', { '｡': 1, '😀': 2, a: 3, A: 4, 'é': 5, '': 6 }),
  vector('C4-nested-empty', '빈 객체·빈 배열·중첩 정렬', { x: {}, y: [], z: [{}], w: { b: { d: 1, c: 2 }, a: [] } }),
];
const canonicalizationRejected = [
  { id: 'float', note: 'JSON 실수', inputText: '{"a":1.5}' },
  { id: 'exponent', note: '지수 표기 숫자(AI canonicalizer 1e21 거절과 정렬)', inputText: '{"a":1e21}' },
  { id: 'float-integer-form', note: '1.0도 실수', inputText: '{"a":1.0}' },
  { id: 'over-range', note: '2^53', inputText: '{"a":9007199254740992}' },
  { id: 'under-range', note: '-2^53', inputText: '{"a":-9007199254740992}' },
  { id: 'duplicate-key', note: '중복 키', inputText: '{"a":1,"a":2}' },
  { id: 'lone-surrogate', note: '짝 없는 서로게이트', inputText: '{"a":"\\ud800"}' },
  { id: 'trailing-tokens', note: '뒤따르는 토큰', inputText: '{} {}' },
];

const out = {
  vectorsSchema: 'be3-envelope-vectors/v1',
  envelopeSchemaVersion: 'be3-fixed-input/v1',
  rules: [
    'RFC 8785(JCS): 키는 UTF-16 코드 단위 순서, 공백 없음, 문자열은 ECMAScript JSON.stringify 이스케이프(제어문자는 소문자 \\u00xx).',
    'sha256 = SHA-256(UTF-8 canonical) 소문자 hex.',
    'JSON 숫자는 정수만, |n| <= 2^53-1. 실수·지수 표기는 거절. 봉투 안 정수는 0 이상(버전·차수는 1 이상).',
    '소수는 문자열 ^-?(0|[1-9][0-9]*)(\\.[0-9]*[1-9])?$, "-0" 금지.',
    '집합 배열은 정렬 키 오름차순·중복 금지, 순서 배열은 ordinal 0부터 연속.',
    '필수 키 누락·추가 키 거절, 선택 값은 키를 두고 null.',
  ],
  source: 'contracts/be2-adoption-manifest/3_ready_with_evidence.json (BE2 v2 표본)',
  canonicalization, canonicalizationRejected, envelope, envelopeRejected,
};
writeFileSync(outPath, JSON.stringify(out, null, 2) + '\n', 'utf8');
console.log('envelope', envelope.map(e => e.id + ' ' + e.sha256));
console.log('canonicalization', canonicalization.map(e => e.id + ' ' + e.sha256));
