import { describe, expect, it } from 'vitest'
import { formatDate, formatDateTime } from './time'

// Expectations are built from the same instant's local getters, so the
// suite passes in any TZ; the point is "local, not the UTC string".
const localParts = (iso: string) => {
  const d = new Date(iso)
  const p = (n: number) => String(n).padStart(2, '0')
  return {
    date: `${d.getFullYear()}-${p(d.getMonth() + 1)}-${p(d.getDate())}`,
    time: `${p(d.getHours())}:${p(d.getMinutes())}:${p(d.getSeconds())}`,
  }
}

describe('formatDateTime', () => {
  it('renders an offset timestamp in local time', () => {
    const iso = '2026-09-25T14:15:55.601825+00:00'
    const { date, time } = localParts(iso)
    expect(formatDateTime(iso)).toBe(`${date} ${time}`)
  })

  it('renders a Z timestamp with nanoseconds in local time', () => {
    const iso = '2026-09-25T00:30:31.148171185Z'
    const { date, time } = localParts('2026-09-25T00:30:31.148Z')
    expect(formatDateTime(iso)).toBe(`${date} ${time}`)
  })

  it('does not echo the UTC wall clock when the zone differs', () => {
    const iso = '2026-09-25T14:15:55Z'
    const offsetMin = new Date(iso).getTimezoneOffset()
    if (offsetMin !== 0) expect(formatDateTime(iso)).not.toBe('2026-09-25 14:15:55')
  })

  it('shows a dash for missing values and passes unparseable text through', () => {
    expect(formatDateTime(null)).toBe('—')
    expect(formatDateTime('')).toBe('—')
    expect(formatDateTime('not a date')).toBe('not a date')
  })
})

describe('formatDate', () => {
  it('uses the local calendar date, which can differ from the UTC date', () => {
    const iso = '2026-09-25T02:00:00Z' // still the 24th west of UTC
    expect(formatDate(iso)).toBe(localParts(iso).date)
    expect(formatDate(new Date(iso))).toBe(localParts(iso).date)
  })

  it('leaves a bare calendar date alone instead of shifting it to the UTC day', () => {
    expect(formatDate('2026-09-25')).toBe('2026-09-25')
  })
})
