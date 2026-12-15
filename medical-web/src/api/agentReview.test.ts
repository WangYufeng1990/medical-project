import { AxiosError, type AxiosAdapter, type InternalAxiosRequestConfig } from 'axios'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { tokenStore } from '../utils/auth'
import {
  approveReview,
  claimReview,
  getReviewEvents,
  getReviewQueue,
  rejectReview,
} from './agentReview'
import { createApiClient } from './createClient'
import request, { ApiError } from './request'

interface CapturedRequest {
  method?: string
  url?: string
  data?: unknown
  headers: Record<string, unknown>
}

function mockAdapter(
  handler: (config: InternalAxiosRequestConfig, captured: CapturedRequest) =>
    | { status: number; data: unknown; headers?: Record<string, string> }
    | Promise<{ status: number; data: unknown; headers?: Record<string, string> }>,
): { adapter: AxiosAdapter; requests: CapturedRequest[] } {
  const requests: CapturedRequest[] = []
  const adapter: AxiosAdapter = async (config) => {
    const rawHeaders = config.headers as Record<string, unknown> | undefined
    const captured: CapturedRequest = {
      method: config.method?.toUpperCase(),
      url: config.url,
      data: typeof config.data === 'string' ? JSON.parse(config.data) : config.data,
      headers: {
        Authorization:
          typeof (config.headers as { get?: (k: string) => unknown } | undefined)?.get === 'function'
            ? (config.headers as { get: (k: string) => unknown }).get('Authorization')
            : rawHeaders?.Authorization,
      },
    }
    requests.push(captured)

    const res = await handler(config, captured)
    if (res.status >= 400) {
      throw new AxiosError(
        `Request failed with status code ${res.status}`,
        'ERR_BAD_REQUEST',
        config,
        undefined,
        {
          data: res.data,
          status: res.status,
          statusText: 'Error',
          headers: res.headers ?? {},
          config,
        },
      )
    }
    return {
      data: res.data,
      status: res.status,
      statusText: 'OK',
      headers: res.headers ?? {},
      config,
    }
  }
  return { adapter, requests }
}

describe('agentReview API client', () => {
  const originalAdapter = request.defaults.adapter

  beforeEach(() => {
    vi.spyOn(tokenStore, 'get').mockImplementation((key) =>
      key === 'token' ? 'test-staff-token' : null,
    )
  })

  afterEach(() => {
    request.defaults.adapter = originalAdapter
    vi.restoreAllMocks()
  })

  it('fetches the review queue with staff bearer token and unwraps Result', async () => {
    const items = [
      {
        messageId: 101,
        patientId: 12,
        runId: 42,
        state: 'WAITING_REVIEW',
        intent: 'APPOINTMENT',
        risk: 'ROUTINE',
        requiresClinician: false,
        draft: 'We can reschedule your visit.\n\nPrepared for staff review; not medical advice.',
        citations: [],
        validation: { ok: true, kind: 'PASS', reasons: [], rejectedReasons: [] },
        claimedBy: null,
        claimedByMe: false,
        reason: null,
        tool: null,
      },
    ]
    const mock = mockAdapter(() => ({ status: 200, data: { code: 200, message: 'ok', data: items } }))
    request.defaults.adapter = mock.adapter

    const result = await getReviewQueue()

    expect(result).toEqual(items)
    expect(mock.requests[0]).toMatchObject({
      method: 'GET',
      url: '/agent/reviews',
      headers: { Authorization: 'Bearer test-staff-token' },
    })
  })

  it('fetches review events for a run', async () => {
    const events = [
      {
        id: 1,
        runId: 42,
        action: 'DENIED',
        actorType: 'STAFF',
        actorId: 9,
        detail: 'APPROVED_409',
        createTime: '2026-12-14T10:00:00',
      },
    ]
    const mock = mockAdapter(() => ({ status: 200, data: { code: 200, message: 'ok', data: events } }))
    request.defaults.adapter = mock.adapter

    const result = await getReviewEvents(42)

    expect(result).toEqual(events)
    expect(mock.requests[0]).toMatchObject({
      method: 'GET',
      url: '/agent/reviews/42/events',
    })
  })

  it('claims a review run via POST', async () => {
    const claimed = {
      messageId: 101,
      patientId: 12,
      runId: 42,
      state: 'WAITING_REVIEW',
      intent: 'APPOINTMENT',
      risk: 'ROUTINE',
      requiresClinician: false,
      draft: 'Draft text',
      citations: [],
      validation: null,
      claimedBy: 7,
      claimedByMe: true,
      reason: null,
      tool: null,
    }
    const mock = mockAdapter(() => ({ status: 200, data: { code: 200, message: 'ok', data: claimed } }))
    request.defaults.adapter = mock.adapter

    const result = await claimReview(42)

    expect(result).toEqual(claimed)
    expect(mock.requests[0]).toMatchObject({
      method: 'POST',
      url: '/agent/reviews/42/claim',
    })
  })

  it('approves a review run with default empty body or edited finalText', async () => {
    const decision = {
      runId: 42,
      decision: 'APPROVED',
      actorId: 7,
      publishedMessageId: 500,
      finalText: 'Updated\n\nNotice',
      edited: true,
      noticeAppended: true,
    }
    const mock = mockAdapter(() => ({ status: 200, data: { code: 200, message: 'ok', data: decision } }))
    request.defaults.adapter = mock.adapter

    await approveReview(42)
    await approveReview(42, { finalText: 'Updated' })

    expect(mock.requests[0]).toMatchObject({
      method: 'POST',
      url: '/agent/reviews/42/approve',
      data: {},
    })
    expect(mock.requests[1]).toMatchObject({
      method: 'POST',
      url: '/agent/reviews/42/approve',
      data: { finalText: 'Updated' },
    })
  })

  it('rejects a review run with a required reason', async () => {
    const decision = {
      runId: 42,
      decision: 'REJECTED',
      actorId: 7,
      publishedMessageId: null,
      finalText: null,
      edited: false,
      noticeAppended: false,
    }
    const mock = mockAdapter(() => ({ status: 200, data: { code: 200, message: 'ok', data: decision } }))
    request.defaults.adapter = mock.adapter

    const result = await rejectReview(42, { reason: 'Needs clinician call' })

    expect(result).toEqual(decision)
    expect(mock.requests[0]).toMatchObject({
      method: 'POST',
      url: '/agent/reviews/42/reject',
      data: { reason: 'Needs clinician call' },
    })
  })

  it('rejects HTTP 409 conflict JSON with ApiError preserving status and code', async () => {
    const mock = mockAdapter(() => ({
      status: 409,
      data: { code: 409, message: 'the conversation moved on since this draft was written' },
    }))
    request.defaults.adapter = mock.adapter

    let caught: unknown
    try {
      await approveReview(42)
    } catch (err) {
      caught = err
    }

    expect(caught).toBeInstanceOf(Error)
    expect(caught).toBeInstanceOf(ApiError)
    expect(caught).toMatchObject({
      status: 409,
      code: 409,
      message: 'the conversation moved on since this draft was written',
    })
  })

  it('rejects HTTP 200 envelope with non-200 Result.code using ApiError', async () => {
    const mock = mockAdapter(() => ({
      status: 200,
      data: { code: 409, message: 'already decided' },
    }))
    request.defaults.adapter = mock.adapter

    await expect(claimReview(42)).rejects.toMatchObject({
      name: 'ApiError',
      status: 200,
      code: 409,
      message: 'already decided',
    })
  })

  it('rejects HTTP 429 without JSON body using ApiError with retry-after hint', async () => {
    const mock = mockAdapter(() => ({
      status: 429,
      data: null,
      headers: { 'retry-after': '15' },
    }))
    request.defaults.adapter = mock.adapter

    await expect(getReviewQueue()).rejects.toMatchObject({
      name: 'ApiError',
      status: 429,
      code: 429,
      message: 'Rate limited. Try again in 15s.',
    })
  })

  it('decodes Blob JSON error payload into ApiError', async () => {
    const client = createApiClient({
      tokenKey: 'token',
      refreshTokenKey: 'refreshToken',
      refreshUrl: '/api/v1/auth/refresh',
      loginPath: '/login',
    })
    const mock = mockAdapter(() => ({
      status: 409,
      data: new Blob([JSON.stringify({ code: 409, message: 'conflict' })], {
        type: 'application/json',
      }),
    }))
    client.instance.defaults.adapter = mock.adapter

    let caught: unknown
    try {
      await client.http.get('/agent/reviews', { responseType: 'blob' })
    } catch (err) {
      caught = err
    }

    expect(caught).toBeInstanceOf(ApiError)
    expect(caught).toMatchObject({
      status: 409,
      code: 409,
      message: 'conflict',
    })
  })
})
