import { http } from './request'
import type {
  ApproveReviewPayload,
  RejectReviewPayload,
  ReviewDecisionVO,
  ReviewEventVO,
  ReviewItemVO,
} from '../types/entities'

export const getReviewQueue = () =>
  http.get<ReviewItemVO[]>('/agent/reviews')

export const getReviewEvents = (runId: number) =>
  http.get<ReviewEventVO[]>(`/agent/reviews/${runId}/events`)

export const claimReview = (runId: number) =>
  http.post<ReviewItemVO>(`/agent/reviews/${runId}/claim`)

export const approveReview = (runId: number, payload: ApproveReviewPayload = {}) =>
  http.post<ReviewDecisionVO>(`/agent/reviews/${runId}/approve`, payload)

export const rejectReview = (runId: number, payload: RejectReviewPayload) =>
  http.post<ReviewDecisionVO>(`/agent/reviews/${runId}/reject`, payload)
