/**
 * Shared priority vocabulary. Matches the label strings Compute.kt
 * returns, so the UI can show a friendly "P1 Live-following" tooltip
 * without asking the backend for each row's label again.
 *
 * Keep this in sync with prioritarr-app/backend/.../priority/Compute.kt.
 */

export const PRIORITY_LABELS: Record<number, string> = {
  1: 'P1 Live-following',
  2: 'P2 Caught-up but lapsed',
  3: 'P3 A few unwatched',
  4: 'P4 Partial backfill',
  5: 'P5 Full backfill / dormant',
}

export const PRIORITY_CLASS: Record<number, string> = {
  1: 'bg-priority-1/20 text-priority-1 border-priority-1/50',
  2: 'bg-priority-2/20 text-priority-2 border-priority-2/50',
  3: 'bg-priority-3/20 text-priority-3 border-priority-3/50',
  4: 'bg-priority-4/20 text-priority-4 border-priority-4/50',
  5: 'bg-priority-5/20 text-priority-5 border-priority-5/50',
}

/**
 * True when a P1 `reason` string was produced by the new-arrival
 * boost's cascade branch rather than the "Live-following" engagement
 * branch. Both compute to priority=1, and `computePriority`'s actual
 * `label` ("P1 New arrival" vs. "P1 Live-following") is not persisted
 * anywhere the list/detail reads come from (the priority cache only
 * stores `reason`, and a cache-hit re-derives a generic "P{n} (cached)"
 * label) -- see Important 3 in the 2026-09-19 new-arrival-boost review.
 *
 * `season1_complete=` is the reliable marker: it's a key the boost's
 * reason string always emits (Compute.kt's Gate 0b) and no other
 * branch does, so this is cheap and doesn't require a DB migration to
 * persist a `label` column.
 */
export function isNewArrivalReason(reason?: string | null): boolean {
  return !!reason && reason.includes('season1_complete=')
}

/**
 * Display label for a priority, distinguishing the new-arrival boost
 * from ordinary "Live-following" so a boosted series is visibly
 * different in the series list and detail drawer (not just decodable
 * from the raw reason string).
 */
export function priorityLabel(priority: number, reason?: string | null): string {
  if (priority === 1 && isNewArrivalReason(reason)) return 'P1 New arrival'
  return PRIORITY_LABELS[priority] ?? `P${priority}`
}
