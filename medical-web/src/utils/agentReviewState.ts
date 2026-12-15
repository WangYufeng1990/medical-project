import { ApiError } from '../api/createClient'
import type {
  AgentRisk,
  ApproveReviewPayload,
  RejectReviewPayload,
  ReviewItemVO,
} from '../types/entities'

/** Fixed staff-facing suffix appended by the agent worker; stripped before comparing edits. */
export const STAFF_DRAFT_NOTICE = 'Prepared for staff review; not medical advice.'
export const MAX_APPROVE_TEXT_LENGTH = 2000
export const MAX_REJECT_REASON_LENGTH = 500

export type QueueFilterMode = 'ALL' | 'READY' | 'HUMAN_ONLY' | 'MINE'

export interface QueueFilterOptions {
  mode: QueueFilterMode
  risk?: AgentRisk | 'ALL'
  clinicianOnly?: boolean
}

export type ReviewConflictKind =
  | 'STALE_DRAFT'
  | 'CLAIMED_BY_OTHER'
  | 'NOT_CLAIMED'
  | 'NOT_WAITING_REVIEW'
  | 'CONFLICT'

export interface ReviewConflict {
  kind: ReviewConflictKind
  message: string
  requiresRefresh: boolean
}

export interface RequestGuard {
  next: () => number
  isCurrent: (token: number) => boolean
  invalidate: () => void
}

const RISK_PRIORITY: Record<AgentRisk, number> = {
  EMERGENCY: 3,
  URGENT: 2,
  ROUTINE: 1,
}

export function isHumanOnly(item: ReviewItemVO): boolean {
  return (
    item.runId == null ||
    item.state !== 'WAITING_REVIEW' ||
    item.draft == null ||
    item.reason != null
  )
}

export function isClaimedByOther(item: ReviewItemVO): boolean {
  return item.claimedBy != null && !item.claimedByMe
}

export function canClaim(item: ReviewItemVO): boolean {
  return !isHumanOnly(item) && item.claimedBy == null
}

export function canDecide(item: ReviewItemVO): boolean {
  return !isHumanOnly(item) && item.claimedByMe
}

export function sortReviewQueue(items: readonly ReviewItemVO[]): ReviewItemVO[] {
  return [...items].sort((a, b) => {
    const riskA = a.risk != null ? (RISK_PRIORITY[a.risk] ?? 0) : 0
    const riskB = b.risk != null ? (RISK_PRIORITY[b.risk] ?? 0) : 0
    if (riskA !== riskB) return riskB - riskA

    if (a.requiresClinician !== b.requiresClinician) {
      return a.requiresClinician ? -1 : 1
    }

    return b.messageId - a.messageId
  })
}

export function filterReviewQueue(
  items: readonly ReviewItemVO[],
  options: QueueFilterOptions,
): ReviewItemVO[] {
  return items.filter((item) => {
    if (options.mode === 'READY' && isHumanOnly(item)) return false
    if (options.mode === 'HUMAN_ONLY' && !isHumanOnly(item)) return false
    if (options.mode === 'MINE' && (isHumanOnly(item) || !item.claimedByMe)) return false

    if (options.risk != null && options.risk !== 'ALL' && item.risk !== options.risk) {
      return false
    }
    if (options.clinicianOnly && !item.requiresClinician) return false
    return true
  })
}

export function reconcileSelection(
  items: readonly ReviewItemVO[],
  selectedMessageId: number | null,
): number | null {
  if (items.length === 0) return null
  if (selectedMessageId != null && items.some((item) => item.messageId === selectedMessageId)) {
    return selectedMessageId
  }
  return items[0].messageId
}

export function stripStaffNotice(text: string | null | undefined): string {
  const body = (text ?? '').trim()
  if (body.endsWith(STAFF_DRAFT_NOTICE)) {
    return body.slice(0, body.length - STAFF_DRAFT_NOTICE.length).trim()
  }
  return body
}

export function buildApprovePayload(
  originalDraft: string | null | undefined,
  editedText: string,
): ApproveReviewPayload {
  const normalized = stripStaffNotice(editedText)
  if (normalized === stripStaffNotice(originalDraft)) {
    return {}
  }
  return { finalText: normalized }
}

export function validateApproveText(text: string): string | null {
  const normalized = stripStaffNotice(text)
  if (normalized.length === 0) {
    return 'Reply text cannot be empty.'
  }
  if (normalized.length > MAX_APPROVE_TEXT_LENGTH) {
    return `Reply text must be at most ${MAX_APPROVE_TEXT_LENGTH} characters.`
  }
  return null
}

export function buildRejectPayload(reason: string): RejectReviewPayload {
  return { reason: reason.trim() }
}

export function validateRejectReason(reason: string): string | null {
  const trimmed = reason.trim()
  if (trimmed.length === 0) {
    return 'Rejection reason is required.'
  }
  if (trimmed.length > MAX_REJECT_REASON_LENGTH) {
    return `Rejection reason must be at most ${MAX_REJECT_REASON_LENGTH} characters.`
  }
  return null
}

export function applyClaimedItem(
  items: readonly ReviewItemVO[],
  claimed: ReviewItemVO,
): ReviewItemVO[] {
  return items.map((item) => (item.messageId === claimed.messageId ? claimed : item))
}

export function applyApprovedRun(
  items: readonly ReviewItemVO[],
  runId: number,
): ReviewItemVO[] {
  return items.filter((item) => item.runId !== runId)
}

export function applyRejectedRun(
  items: readonly ReviewItemVO[],
  runId: number,
): ReviewItemVO[] {
  return items.map((item) => {
    if (item.runId !== runId) return item
    return {
      ...item,
      state: 'REJECTED',
      intent: null,
      risk: null,
      requiresClinician: false,
      draft: null,
      reason: 'REJECTED',
      citations: [],
      validation: null,
      tool: null,
    }
  })
}

export function createRequestGuard(): RequestGuard {
  let current = 0
  return {
    next: () => {
      current += 1
      return current
    },
    isCurrent: (token: number) => token === current,
    invalidate: () => {
      current += 1
    },
  }
}

export function isConflictError(err: unknown): boolean {
  if (err instanceof ApiError) {
    return err.status === 409 || err.code === 409
  }
  if (typeof err === 'object' && err !== null && 'response' in err) {
    const response = (err as { response?: { status?: unknown } }).response
    return response?.status === 409
  }
  return false
}

export function classifyReviewConflict(err: unknown): ReviewConflict | null {
  if (!isConflictError(err)) return null
  const message = err instanceof Error ? err.message : 'Conflict while updating review.'
  const lower = message.toLowerCase()

  if (lower.includes('moved on') || lower.includes('latest unanswered message')) {
    return { kind: 'STALE_DRAFT', message, requiresRefresh: true }
  }
  if (lower.includes('claimed by another')) {
    return { kind: 'CLAIMED_BY_OTHER', message, requiresRefresh: true }
  }
  if (lower.includes('claim the run')) {
    return { kind: 'NOT_CLAIMED', message, requiresRefresh: false }
  }
  if (lower.includes('not waiting for review')) {
    return { kind: 'NOT_WAITING_REVIEW', message, requiresRefresh: true }
  }
  return { kind: 'CONFLICT', message, requiresRefresh: true }
}
