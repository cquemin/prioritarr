import { describe, expect, it } from 'vitest'
import { isNewArrivalReason, PRIORITY_LABELS, priorityLabel } from './priority'

describe('isNewArrivalReason', () => {
  it('is true for a reason string carrying the season1_complete= marker', () => {
    expect(isNewArrivalReason('added=2026-09-01T00:00:00Z, missing=12, season1_complete=false, tags=none')).toBe(true)
  })

  it('is false for an ordinary P1 Live-following reason', () => {
    expect(isNewArrivalReason('watch=85%, unwatched=2, missing=1, last_watch=0d, release=3d, hiatus=false')).toBe(false)
  })

  it('is false for null/undefined/empty reasons', () => {
    expect(isNewArrivalReason(null)).toBe(false)
    expect(isNewArrivalReason(undefined)).toBe(false)
    expect(isNewArrivalReason('')).toBe(false)
  })
})

describe('priorityLabel', () => {
  it('returns "P1 New arrival" when the reason carries the boost marker', () => {
    expect(priorityLabel(1, 'added=2026-09-01T00:00:00Z, missing=12, season1_complete=false, tags=none'))
      .toBe('P1 New arrival')
  })

  it('falls back to the generic P1 label when not boosted', () => {
    expect(priorityLabel(1, 'watch=85%, unwatched=2, missing=1, last_watch=0d, release=3d, hiatus=false'))
      .toBe(PRIORITY_LABELS[1])
  })

  it('never mislabels a non-P1 band even if the reason contains the marker', () => {
    // Defensive: season1_complete= is only ever emitted by the P1 boost
    // branch today, but priorityLabel must not apply the override to
    // any priority other than 1.
    expect(priorityLabel(5, 'season1_complete=false')).toBe(PRIORITY_LABELS[5])
  })

  it('passes through the generic label for every other band', () => {
    expect(priorityLabel(2, null)).toBe(PRIORITY_LABELS[2])
    expect(priorityLabel(3, null)).toBe(PRIORITY_LABELS[3])
    expect(priorityLabel(4, null)).toBe(PRIORITY_LABELS[4])
    expect(priorityLabel(5, null)).toBe(PRIORITY_LABELS[5])
  })
})
