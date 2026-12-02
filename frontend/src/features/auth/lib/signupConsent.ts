export const CONSENT_VERSION = '2026-10-23-draft'

export type SignupConsents = { service: boolean; privacy: boolean; updates: boolean }
export type SignupConsentRecord = SignupConsents & { version: string; acceptedAt: string }

export function hasRequiredConsents(value: SignupConsents) {
  return value.service === true && value.privacy === true
}

/** Store a snapshot only when the user completes signup. Optional email consent never gates signup. */
export function signupConsentRecord(value: SignupConsents, acceptedAt = new Date().toISOString()): SignupConsentRecord | null {
  if (!hasRequiredConsents(value)) return null
  return { ...value, version: CONSENT_VERSION, acceptedAt }
}
