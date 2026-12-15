import { describe, expect, it } from 'vitest'
import { ApiError } from '../api/createClient'
import type { ReviewItemVO } from '../types/entities'
import {
  applyApprovedRun,
  applyClaimedItem,
  applyRejectedRun,
  buildApprovePayload,
  buildRejectPayload,
  canClaim,
  canDecide,
  classifyReviewConflict,
  createRequestGuard,
  filterReviewQueue,
  isClaimedByOther,
  isConflictError,
  isHumanOnly,
  reconcileSelection,
  sortReviewQueue,
  stripStaffNotice,
  validateApproveText,
  validateRejectReason,
} from './agentReviewState'

function makeItem(overrides: Partial<ReviewItemVO> = {}): ReviewItemVO {
  return {
    messageId: 100,
    patientId: 10,
    runId: 50,
    state: 'WAITING_REVIEW',
    intent: 'APPOINTMENT',
    risk: 'ROUTINE',
    requiresClinician: false,
    draft: 'Here are your clinic hours.\n\nPrepared for staff review; not medical advice.',
    citations: [],
    validation: { ok: true, kind: 'PASS', reasons: [], rejectedReasons: [] },
    claimedBy: null,
    claimedByMe: false,
    reason: null,
    tool: null,
    ...overrides,
  }
}

describe('actionability predicates', () => {
  it('treats ready unclaimed WAITING_REVIEW item with draft as claimable only', () => {
    const item = makeItem()
    expect(isHumanOnly(item)).toBe(false)
    expect(isClaimedByOther(item)).toBe(false)
    expect(canClaim(item)).toBe(true)
    expect(canDecide(item)).toBe(false)
  })

  it('allows decision when claimed by me', () => {
    const item = makeItem({ claimedBy: 7, claimedByMe: true })
    expect(isHumanOnly(item)).toBe(false)
    expect(isClaimedByOther(item)).toBe(false)
    expect(canClaim(item)).toBe(false)
    expect(canDecide(item)).toBe(true)
  })

  it('handles falsy numeric claimedBy id (0) as claimed by another reviewer', () => {
    const item = makeItem({ claimedBy: 0, claimedByMe: false })
    expect(isClaimedByOther(item)).toBe(true)
    expect(canClaim(item)).toBe(false)
    expect(canDecide(item)).toBe(false)
  })

  it('recognizes all human-only variants as non-claimable and non-decidable', () => {
    const variants: ReviewItemVO[] = [
      makeItem({ runId: null, state: null, draft: null, reason: 'NO_RUN' }),
      makeItem({ state: 'REJECTED', draft: null, reason: 'REJECTED' }),
      makeItem({ state: 'FAILED', draft: null, reason: 'RUN_FAILED' }),
      makeItem({ state: 'WAITING_REVIEW', draft: null, reason: 'NO_RESULT' }),
    ]

    for (const item of variants) {
      expect(isHumanOnly(item)).toBe(true)
      expect(canClaim(item)).toBe(false)
      expect(canDecide(item)).toBe(false)
    }
  })
})

describe('queue sorting and filtering', () => {
  it('sorts by risk, then requiresClinician, then messageId descending without mutating input', () => {
    const routineOlder = makeItem({ messageId: 10, risk: 'ROUTINE', requiresClinician: false })
    const routineNewer = makeItem({ messageId: 20, risk: 'ROUTINE', requiresClinician: false })
    const routineClinician = makeItem({ messageId: 5, risk: 'ROUTINE', requiresClinician: true })
    const urgent = makeItem({ messageId: 1, risk: 'URGENT', requiresClinician: false })
    const emergency = makeItem({ messageId: 2, risk: 'EMERGENCY', requiresClinician: true })
    const noRisk = makeItem({ messageId: 99, risk: null, requiresClinician: false })

    const input = [noRisk, routineOlder, urgent, routineNewer, emergency, routineClinician]
    const snapshot = [...input]

    const sorted = sortReviewQueue(input)

    expect(input).toEqual(snapshot)
    expect(sorted.map((i) => i.messageId)).toEqual([2, 1, 5, 20, 10, 99])
  })

  it('filters by mode, risk, and clinicianOnly', () => {
    const readyEmergency = makeItem({
      messageId: 1,
      runId: 11,
      risk: 'EMERGENCY',
      requiresClinician: true,
    })
    const mineUrgent = makeItem({
      messageId: 2,
      runId: 12,
      risk: 'URGENT',
      claimedBy: 5,
      claimedByMe: true,
    })
    const humanOnly = makeItem({
      messageId: 3,
      runId: null,
      state: null,
      risk: null,
      draft: null,
      reason: 'NO_RUN',
    })

    const queue = [readyEmergency, mineUrgent, humanOnly]

    expect(filterReviewQueue(queue, { mode: 'ALL' }).map((i) => i.messageId)).toEqual([1, 2, 3])
    expect(filterReviewQueue(queue, { mode: 'READY' }).map((i) => i.messageId)).toEqual([1, 2])
    expect(filterReviewQueue(queue, { mode: 'HUMAN_ONLY' }).map((i) => i.messageId)).toEqual([3])
    expect(filterReviewQueue(queue, { mode: 'MINE' }).map((i) => i.messageId)).toEqual([2])
    expect(
      filterReviewQueue(queue, { mode: 'ALL', risk: 'EMERGENCY' }).map((i) => i.messageId),
    ).toEqual([1])
    expect(
      filterReviewQueue(queue, { mode: 'ALL', clinicianOnly: true }).map((i) => i.messageId),
    ).toEqual([1])
  })
})

describe('selection reconciliation', () => {
  it('returns null for an empty queue', () => {
    expect(reconcileSelection([], 10)).toBeNull()
  })

  it('preserves existing selection including falsy id 0', () => {
    const queue = [makeItem({ messageId: 0 }), makeItem({ messageId: 10 })]
    expect(reconcileSelection(queue, 0)).toBe(0)
    expect(reconcileSelection(queue, 10)).toBe(10)
  })

  it('falls back to the first item when previous selection is missing or null', () => {
    const queue = [makeItem({ messageId: 77 }), makeItem({ messageId: 88 })]
    expect(reconcileSelection(queue, 999)).toBe(77)
    expect(reconcileSelection(queue, null)).toBe(77)
  })
})

describe('draft notice stripping, approve payload, and input validation', () => {
  it('strips trailing staff review notice and handles null or undefined', () => {
    expect(stripStaffNotice('Hello patient.\n\nPrepared for staff review; not medical advice.')).toBe(
      'Hello patient.',
    )
    expect(stripStaffNotice('  Plain body  ')).toBe('Plain body')
    expect(stripStaffNotice(null)).toBe('')
    expect(stripStaffNotice(undefined)).toBe('')
  })

  it('returns {} when draft body is unedited and { finalText } when edited, normalizing staff notice', () => {
    const draft = 'Clinic is open 8am-5pm.\n\nPrepared for staff review; not medical advice.'
    expect(buildApprovePayload(draft, '  Clinic is open 8am-5pm.  ')).toEqual({})
    expect(buildApprovePayload(draft, draft)).toEqual({})
    expect(buildApprovePayload(draft, '  Clinic is open 9am-5pm.  ')).toEqual({
      finalText: 'Clinic is open 9am-5pm.',
    })
    expect(
      buildApprovePayload(draft, 'Edited body.\n\nPrepared for staff review; not medical advice.'),
    ).toEqual({
      finalText: 'Edited body.',
    })
  })

  it('validates approve text bounds (1..2000 non-blank chars after notice stripping)', () => {
    expect(validateApproveText('   ')).toBeTruthy()
    expect(validateApproveText('Prepared for staff review; not medical advice.')).toBeTruthy()
    expect(validateApproveText('a'.repeat(2001))).toBeTruthy()
    expect(validateApproveText('a'.repeat(2000))).toBeNull()
  })

  it('validates reject reason bounds (1..500 non-blank chars) and trims payload', () => {
    expect(validateRejectReason('   ')).toBeTruthy()
    expect(validateRejectReason('r'.repeat(501))).toBeTruthy()
    expect(validateRejectReason('r'.repeat(500))).toBeNull()
    expect(buildRejectPayload('  Needs clinician callback  ')).toEqual({
      reason: 'Needs clinician callback',
    })
  })
})

describe('local queue updates', () => {
  it('replaces claimed item immutably by messageId', () => {
    const first = makeItem({ messageId: 10, runId: 1 })
    const second = makeItem({ messageId: 20, runId: 2 })
    const queue = [first, second]
    const updated = makeItem({ messageId: 20, runId: 2, claimedBy: 8, claimedByMe: true })

    const next = applyClaimedItem(queue, updated)

    expect(next).not.toBe(queue)
    expect(queue[1].claimedByMe).toBe(false)
    expect(next[1].claimedBy).toBe(8)
    expect(next[1].claimedByMe).toBe(true)
  })

  it('removes approved run immutably', () => {
    const queue = [makeItem({ messageId: 10, runId: 1 }), makeItem({ messageId: 20, runId: 2 })]
    const next = applyApprovedRun(queue, 1)

    expect(queue).toHaveLength(2)
    expect(next.map((i) => i.runId)).toEqual([2])
  })

  it('transitions rejected run in-place to human-only REJECTED state matching backend itemFor()', () => {
    const item = makeItem({
      messageId: 10,
      patientId: 22,
      runId: 55,
      intent: 'CLINICAL_QUESTION',
      risk: 'URGENT',
      requiresClinician: true,
      claimedBy: 7,
      claimedByMe: true,
      citations: [
        {
          chunkId: 'c1',
          documentId: 'doc-1',
          documentVersion: 1,
          title: 'Policy',
          headingPath: ['Hours'],
          contentHash: 'a'.repeat(64),
        },
      ],
      tool: { name: 'get_appointments', status: 'ok', reason: null, facts: [] },
    })

    const next = applyRejectedRun([item], 55)

    expect(next).toHaveLength(1)
    expect(next[0]).toMatchObject({
      messageId: 10,
      patientId: 22,
      runId: 55,
      claimedBy: 7,
      claimedByMe: true,
      state: 'REJECTED',
      intent: null,
      risk: null,
      requiresClinician: false,
      draft: null,
      reason: 'REJECTED',
      citations: [],
      validation: null,
      tool: null,
    })
  })
})

describe('stale-response guard', () => {
  it('invalidates older tokens when a new token is issued or invalidate is called', () => {
    const guard = createRequestGuard()
    const t1 = guard.next()
    expect(guard.isCurrent(t1)).toBe(true)

    const t2 = guard.next()
    expect(guard.isCurrent(t1)).toBe(false)
    expect(guard.isCurrent(t2)).toBe(true)

    guard.invalidate()
    expect(guard.isCurrent(t2)).toBe(false)
  })
})

describe('conflict detection and classification', () => {
  it('detects 409 status or code and rejects non-409 errors', () => {
    expect(isConflictError(new ApiError('conflict', 409, 409))).toBe(true)
    expect(isConflictError(new ApiError('conflict', 200, 409))).toBe(true)
    expect(isConflictError({ response: { status: 409 } })).toBe(true)

    expect(isConflictError(new ApiError('forbidden', 403, 403))).toBe(false)
    expect(isConflictError(new Error('the conversation moved on since this draft was written'))).toBe(
      false,
    )
  })

  it('classifies each backend 409 message accurately', () => {
    expect(
      classifyReviewConflict(
        new ApiError('the conversation moved on since this draft was written', 409, 409),
      ),
    ).toMatchObject({ kind: 'STALE_DRAFT', requiresRefresh: true })

    expect(
      classifyReviewConflict(
        new ApiError("run is no longer the patient's latest unanswered message", 409, 409),
      ),
    ).toMatchObject({ kind: 'STALE_DRAFT', requiresRefresh: true })

    expect(
      classifyReviewConflict(new ApiError('run is claimed by another reviewer', 409, 409)),
    ).toMatchObject({ kind: 'CLAIMED_BY_OTHER', requiresRefresh: true })

    expect(
      classifyReviewConflict(new ApiError('claim the run before deciding', 409, 409)),
    ).toMatchObject({ kind: 'NOT_CLAIMED' })

    expect(
      classifyReviewConflict(new ApiError('run is not waiting for review', 409, 409)),
    ).toMatchObject({ kind: 'NOT_WAITING_REVIEW', requiresRefresh: true })

    expect(classifyReviewConflict(new ApiError('other conflict', 409, 409))).toMatchObject({
      kind: 'CONFLICT',
    })
  })
})
