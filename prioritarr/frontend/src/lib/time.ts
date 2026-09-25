/**
 * Timestamp display in the viewer's local time zone.
 *
 * The API returns instants as ISO-8601 in UTC ("…Z" / "…+00:00"). Slicing
 * those strings (`ts.slice(0, 19)`) shows UTC wall-clock time, which reads
 * 4–5 h off in Montreal. These helpers parse the instant and format it in
 * the browser's zone, keeping the sortable "YYYY-MM-DD HH:mm:ss" shape the
 * tables already use.
 *
 * Unparseable input is returned unchanged rather than hidden, so a format
 * surprise shows up on screen instead of as a blank cell.
 */

const pad = (n: number) => String(n).padStart(2, '0')

function parse(iso: string | null | undefined): Date | null {
  if (iso == null || iso === '') return null
  const d = new Date(iso)
  return Number.isNaN(d.getTime()) ? null : d
}

/** "2026-09-25 10:15:55" in local time; '—' for null/empty. */
export function formatDateTime(iso: string | null | undefined): string {
  if (iso == null || iso === '') return '—'
  const d = parse(iso)
  if (!d) return iso
  return `${formatDate(d)} ${pad(d.getHours())}:${pad(d.getMinutes())}:${pad(d.getSeconds())}`
}

/**
 * "2026-09-25" — the local calendar date of an instant (Date or ISO string).
 * A bare "YYYY-MM-DD" is already a calendar date and is returned as-is:
 * `new Date("2026-09-25")` means UTC midnight, which is the 24th here.
 */
export function formatDate(value: Date | string | null | undefined): string {
  if (value == null || value === '') return '—'
  if (typeof value === 'string' && /^\d{4}-\d{2}-\d{2}$/.test(value)) return value
  const d = value instanceof Date ? value : parse(value)
  if (!d) return String(value)
  return `${d.getFullYear()}-${pad(d.getMonth() + 1)}-${pad(d.getDate())}`
}
