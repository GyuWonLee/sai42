import type { Verification } from '../../auth/lib/verification'

/** Notice reading is available to candidates, but not pending or disconnected members. */
export const canRecordNoticeRead = (status: Verification | undefined) => status === 'verified' || status === 'candidate'
