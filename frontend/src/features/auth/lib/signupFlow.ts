import { DEMO_MODE } from '../../../shared/api/httpClient'
import { DEFAULT_USER, MEMBERS } from '../../company/data/company'
import { fieldCode } from '../../company/data/businessFields'
import type { BusinessLookup } from '../../company/api/companyLookup'
import { autoVerify, signupVerification, type AutoCheck, type Verification } from './verification'

/*
 * 가입 흐름 흉내(API v3 6.1 이메일 인증 · 6.2 회원가입). 서버가 없으니 규칙만 화면에서 똑같이 따른다.
 * 코드 5분 · 재발송 60초 · 5회 틀리면 잠금(새 인증 요청) · 인증 완료 증명은 10분 안에 가입에 1회
 */
export const CODE_TTL_MS = 5 * 60_000
export const RESEND_WAIT_MS = 60_000
export const MAX_CODE_FAILS = 5
export const PROOF_TTL_MS = 10 * 60_000

/**
 * 개발 서버 전용 시나리오(주소 ?signup=…):
 * taken = 어떤 이메일이든 이미 가입됨(409) · fast-expiry = 코드 30초 · 재발송 10초 · autologin-fail = 가입은 되고 자동 로그인만 실패
 */
export type SignupMode = 'taken' | 'fast-expiry' | 'autologin-fail'
export function signupMode(): SignupMode | null {
  if (!(import.meta.env?.DEV && DEMO_MODE) || typeof location === 'undefined') return null
  const mode = new URLSearchParams(location.search).get('signup')
  return mode === 'taken' || mode === 'fast-expiry' || mode === 'autologin-fail' ? mode : null
}
const codeTtl = () => (signupMode() === 'fast-expiry' ? 30_000 : CODE_TTL_MS)
const resendWait = () => (signupMode() === 'fast-expiry' ? 10_000 : RESEND_WAIT_MS)

export type EmailChallenge = {
  id: string
  email: string
  /** 시연용으로 화면에 보여 주는 코드. 실제로는 메일로만 간다 */
  code: string
  expiresAt: number
  resendAt: number
  fails: number
  locked: boolean
  /** 인증 완료 증명의 만료 시각(확인에 성공하면 생긴다) */
  proofExpiresAt?: number
  /** 서버가 준 인증 완료 증명(emailVerificationProof). 사업자 확인 · 가입에 그대로 보낸다 */
  proof?: string
}

/** 서버 발급 · 재발송 응답을 화면 상태로. 재발송이면 틀린 횟수는 이어받는다(잠금은 서버가 판단) */
export function challengeFromServer(issued: { challengeId: string; codeExpiresAt: string; resendAvailableAt: string; devCode?: string | null }, email: string, previous?: EmailChallenge | null): EmailChallenge {
  return { id: issued.challengeId, email: normalize(email), code: issued.devCode ?? '', expiresAt: Date.parse(issued.codeExpiresAt), resendAt: Date.parse(issued.resendAvailableAt), fails: previous?.id === issued.challengeId ? previous.fails : 0, locked: false }
}
export type EmailCodeError = 'EMAIL_ALREADY_EXISTS' | 'EMAIL_VERIFICATION_CODE_INVALID' | 'EMAIL_VERIFICATION_EXPIRED' | 'EMAIL_VERIFICATION_LOCKED' | 'RESEND_TOO_SOON'

// 시연용 계정 이메일(로그인 화면 '역할별로 둘러보기')은 이미 가입되어 있다
const DEMO_EMAILS = [DEFAULT_USER.email, ...MEMBERS.map(m => m.email), 'sample-e22fe82b@example.invalid', 'sample-97c9823f@example.invalid', 'sample-64114201@example.invalid']
const normalize = (email: string) => email.trim().toLowerCase()
const newCode = () => String(Math.floor(100000 + Math.random() * 900000))

/** 이미 가입된 이메일인지: 시연용 계정 + 이 브라우저에서 가입한 계정 */
export function isRegisteredEmail(email: string) {
  const value = normalize(email)
  return signupMode() === 'taken' || DEMO_EMAILS.includes(value) || !!createdAccount(value)
}

/** 코드 발급(6.1). 이미 가입된 이메일이면 409. previous가 있으면 60초 대기를 이어받는다 */
export function requestEmailCode(email: string, previous?: EmailChallenge | null, now = Date.now()): { error: 'EMAIL_ALREADY_EXISTS' | 'RESEND_TOO_SOON' } | { challenge: EmailChallenge } {
  if (isRegisteredEmail(email)) return { error: 'EMAIL_ALREADY_EXISTS' }
  if (previous && normalize(previous.email) === normalize(email) && now < previous.resendAt) return { error: 'RESEND_TOO_SOON' }
  return { challenge: { id: `ch_${now.toString(36)}`, email: normalize(email), code: newCode(), expiresAt: now + codeTtl(), resendAt: now + resendWait(), fails: 0, locked: false } }
}

/** 재발송: 이전 코드는 바로 무효. 틀린 횟수는 그대로 둔다. 잠겼으면 재발송이 아니라 새 인증 요청을 해야 한다 */
export function resendEmailCode(challenge: EmailChallenge, now = Date.now()): { error: 'RESEND_TOO_SOON' | 'EMAIL_VERIFICATION_LOCKED' } | { challenge: EmailChallenge } {
  if (challenge.locked) return { error: 'EMAIL_VERIFICATION_LOCKED' }
  if (now < challenge.resendAt) return { error: 'RESEND_TOO_SOON' }
  return { challenge: { ...challenge, code: newCode(), expiresAt: now + codeTtl(), resendAt: now + resendWait() } }
}

/** 코드 확인: 만료 · 불일치 · 5회 실패 잠금. 맞으면 10분짜리 인증 완료 증명이 생긴다 */
export function confirmEmailCode(challenge: EmailChallenge, typed: string, now = Date.now()): { challenge: EmailChallenge; error?: Exclude<EmailCodeError, 'EMAIL_ALREADY_EXISTS' | 'RESEND_TOO_SOON'> } {
  if (challenge.locked) return { challenge, error: 'EMAIL_VERIFICATION_LOCKED' }
  if (now > challenge.expiresAt) return { challenge, error: 'EMAIL_VERIFICATION_EXPIRED' }
  if (typed !== challenge.code) {
    const fails = challenge.fails + 1
    const locked = fails >= MAX_CODE_FAILS
    return { challenge: { ...challenge, fails, locked }, error: locked ? 'EMAIL_VERIFICATION_LOCKED' : 'EMAIL_VERIFICATION_CODE_INVALID' }
  }
  return { challenge: { ...challenge, proofExpiresAt: now + PROOF_TTL_MS } }
}

/** 남은 시간 표시(분:초) */
export const clock = (ms: number) => {
  const s = Math.max(0, Math.ceil(ms / 1000))
  return `${Math.floor(s / 60)}:${String(s % 60).padStart(2, '0')}`
}

/**
 * 비밀번호 규칙(10-28 팀 결정 + 10-29 BE): 8~16자, 영문 대소문자 · 숫자 · 특수문자 32자만, 영문 · 숫자 · 특수문자 각 1자 이상.
 * 특수문자 32자 ! " # $ % & ' ( ) * + , - . / : ; < = > ? @ [ \ ] ^ _ ` { | } ~ 는 공백을 뺀 ASCII 기호 전부라
 * 허용 글자 = 0x21~0x7E. 한국어 자판의 ₩ 키는 \ 로 들어간다
 */
export const PASSWORD_MIN = 8
export const PASSWORD_MAX = 16
/** 영문 · 숫자 · 특수문자 중 빠진 종류(화면 안내용) */
export function passwordMissing(password: string): string[] {
  return ([['영문', /[A-Za-z]/], ['숫자', /[0-9]/], ['특수문자', /[\x21-\x2F\x3A-\x40\x5B-\x60\x7B-\x7E]/]] as const)
    .filter(([, re]) => !re.test(password)).map(([name]) => name)
}
export function passwordProblem(password: string): 'length' | 'chars' | 'mix' | null {
  if (/[^\x21-\x7E]/.test(password)) return 'chars'
  if (password.length < PASSWORD_MIN || password.length > PASSWORD_MAX) return 'length'
  if (passwordMissing(password).length) return 'mix'
  return null
}

export type SignupInput = { email: string; password: string; name: string; challenge: EmailChallenge; businessNumber: string; companyName: string; fields: string[]; lookup: BusinessLookup }
/** API 6.2 요청 본문 모양. 관심 분야는 화면 이름이 아니라 코드로 보낸다(신규 회사만) */
export function signupPayload(input: SignupInput) {
  return {
    email: normalize(input.email),
    password: input.password,
    name: input.name.trim(),
    challengeId: input.challenge.id,
    emailVerificationProof: input.challenge.proof ?? `proof_${input.challenge.id}`,
    businessRegistrationNumber: input.businessNumber.replace(/\D/g, ''),
    companyName: input.companyName.trim(),
    ...(input.lookup.existingCompany ? {} : { interestIndustries: input.fields.map(fieldCode).filter((code): code is string => !!code) }),
  }
}

export type SignupResult =
  | { ok: true; verification: Verification; check: AutoCheck; domainVerified: boolean; nextAction: 'START_SERVICE' | 'SUBMIT_AFFILIATION_DOCUMENTS' | 'WAIT_FOR_JOIN_APPROVAL'; warnings: 'AUTO_LOGIN_FAILED'[] }
  | { ok: false; code: 'EMAIL_VERIFICATION_EXPIRED' | 'EMAIL_VERIFICATION_REQUIRED' | 'EMAIL_ALREADY_EXISTS' | 'INTEREST_INDUSTRIES_REQUIRED' | 'BUSINESS_NOT_ACTIVE' }

/** 가입 처리(6.2 처리 순서 흉내): 인증 증명 → 사업자 상태 → 자동 확인 → 연결 결과. 자동 확인 결과는 여기서 처음 나온다 */
export function mockSignup(payload: ReturnType<typeof signupPayload>, challenge: EmailChallenge, lookup: BusinessLookup, now = Date.now()): SignupResult {
  if (!challenge.proofExpiresAt || challenge.email !== payload.email) return { ok: false, code: 'EMAIL_VERIFICATION_REQUIRED' }
  if (now > challenge.proofExpiresAt) return { ok: false, code: 'EMAIL_VERIFICATION_EXPIRED' }
  if (isRegisteredEmail(payload.email)) return { ok: false, code: 'EMAIL_ALREADY_EXISTS' }
  if (lookup.businessStatus !== 'ACTIVE') return { ok: false, code: 'BUSINESS_NOT_ACTIVE' }
  if (!lookup.existingCompany && !payload.interestIndustries?.length) return { ok: false, code: 'INTEREST_INDUSTRIES_REQUIRED' }
  const check = autoVerify(payload.businessRegistrationNumber, payload.email)
  const verification = signupVerification(check)
  return {
    ok: true,
    verification,
    check,
    domainVerified: check.passed,
    nextAction: verification === 'verified' ? 'START_SERVICE' : verification === 'candidate' ? 'SUBMIT_AFFILIATION_DOCUMENTS' : 'WAIT_FOR_JOIN_APPROVAL',
    warnings: signupMode() === 'autologin-fail' ? ['AUTO_LOGIN_FAILED'] : [],
  }
}

/*
 * 이 브라우저에서 가입한 계정(시연용). 자동 로그인이 실패하면 로그인 화면에서 같은 이메일로 이 계정에 들어간다.
 * 비밀번호는 남기지 않는다. 저장소가 막혀 있어도 화면은 그대로 동작한다
 */
const ACCOUNTS_KEY = 'sai42-wireframe2.signup-accounts'
function readAccounts(): Record<string, Record<string, unknown>> {
  try {
    const raw = localStorage.getItem(ACCOUNTS_KEY)
    const parsed: unknown = raw ? JSON.parse(raw) : {}
    return parsed && typeof parsed === 'object' && !Array.isArray(parsed) ? (parsed as Record<string, Record<string, unknown>>) : {}
  } catch {
    return {}
  }
}
export function rememberAccount<T extends { email: string }>(profile: T) {
  try {
    localStorage.setItem(ACCOUNTS_KEY, JSON.stringify({ ...readAccounts(), [normalize(profile.email)]: profile }))
  } catch {
    /* 저장하지 못하면 다음 로그인은 일반 계정으로 들어간다 */
  }
}
export function createdAccount<T = Record<string, unknown>>(email: string): T | undefined {
  return readAccounts()[normalize(email)] as T | undefined
}

/*
 * 로그인(API 로그인 오류 규칙, 시연용 흉내). 계정이 없든 · 비밀번호가 틀렸든 · 잠겼든 같은 오류 하나(401 LOGIN_FAILED)로 답해
 * 계정이 있는지 드러내지 않는다. 계정(이메일)당 15분에 10번을 넘으면 429 TOO_MANY_REQUESTS.
 * 시연 계정 · 운영자는 시연용 비밀번호만 맞다. 이 브라우저에서 가입한 계정은 비밀번호를 남기지 않아 규칙에 맞는 비밀번호면 들어간다
 */
export const LOGIN_LIMIT = 10
export const LOGIN_WINDOW_MS = 15 * 60_000
export type LoginKind = 'demo' | 'created' | null
export type LoginResult = { ok: true } | { ok: false; code: 'LOGIN_FAILED' } | { ok: false; code: 'TOO_MANY_REQUESTS'; retryAfterMs: number }
export function checkLogin(kind: LoginKind, password: string, demoPassword: string, attempts: number[], now = Date.now()): LoginResult {
  const recent = attempts.filter(t => now - t < LOGIN_WINDOW_MS)
  if (recent.length >= LOGIN_LIMIT) return { ok: false, code: 'TOO_MANY_REQUESTS', retryAfterMs: LOGIN_WINDOW_MS - (now - Math.min(...recent)) }
  const ok = kind === 'demo' ? password === demoPassword : kind === 'created' ? !passwordProblem(password) : false
  return ok ? { ok: true } : { ok: false, code: 'LOGIN_FAILED' }
}

// 계정별 로그인 시도 시각(15분 창). 저장소가 막혀 있으면 이번 화면에서만 센다
const ATTEMPTS_KEY = 'sai42-wireframe2.login-attempts'
const memoryAttempts: Record<string, number[]> = {}
export function loginAttempts(email: string): number[] {
  try {
    const all = JSON.parse(localStorage.getItem(ATTEMPTS_KEY) ?? '{}') as Record<string, number[]>
    return all[normalize(email)] ?? []
  } catch {
    return memoryAttempts[normalize(email)] ?? []
  }
}
export function recordLoginAttempt(email: string, success: boolean, now = Date.now()) {
  const key = normalize(email)
  const next = success ? [] : [...loginAttempts(email).filter(t => now - t < LOGIN_WINDOW_MS), now]
  memoryAttempts[key] = next
  try {
    const all = JSON.parse(localStorage.getItem(ATTEMPTS_KEY) ?? '{}') as Record<string, number[]>
    localStorage.setItem(ATTEMPTS_KEY, JSON.stringify({ ...all, [key]: next }))
  } catch {
    /* 기억하지 못해도 이번 화면에서는 센다 */
  }
}
