# sub-heal: find and repair damaged subtitle files

Status: approved 2026-12-25. Short design and plan in one document.

## Why
A read-only scan on 2026-12-25 found about 80 damaged files among 12,123
subtitles, nearly all French: empty, blanked with NUL bytes, or scrambled.
Dates cluster on the December 2021 disk incident and on 2026-07-26..28, just
after sub-extract went live (probably our own writes cut off by a crash; not
proven). Nothing heals them: sub-extract skips a language as soon as the
sidecar *exists*, and the ladder checks content for English only, by cue count.

## Behaviour
Daily job over every video root, for `<base>.en.srt` / `<base>.fr.srt`:

| Finding | Action |
|---|---|
| Damaged, video has a full text track | rebuild from it |
| Damaged, no usable track | set aside, ask Bazarr for that language |
| Under 20 cues, video has a full track | rebuild; otherwise leave alone (may be legitimate) |
| ASS content named `.srt` | report only |
| No video beside it | report only |
| Video unreadable | report only |

- The original is renamed `<name>.broken` (`.broken1`...), never deleted.
- If the Bazarr request fails, the original goes back, so it is retried next run.
- Files modified in the last 10 minutes are skipped (may still be being written).
- Report-only is a separate switch, on by default; the global dry run implies it.
- Findings go to `/config/sub-heal-report.json`; real changes are also audited.
- sub-extract re-reads and fsyncs what it wrote before the rename.

## Approaches
1. **Separate job (chosen).**
2. Extend the ladder: ties French to Whisper, priority and backoff rules.
3. One-off cleanup: fixes today's files, not the next ones.

## Non-goals
Damaged videos, other languages, movies via Radarr (a movie's file is set
aside and Bazarr's daily disk scan makes it wanted again), timing drift.

## Plan
1. `SubtitleHealth.kt`: `inspectSubtitle(ByteArray): SubtitleHealth`, with tests.
2. `SubtitleExtractor`: `fullTextTracks`, `replaceWithEmbedded` options, verified write.
3. `SubtitleHealer.kt`: `sweep(): HealReport`, with tests.
4. Settings, job, UI card, README.
5. Full tests, deploy report-only, compare the report with the scan above.
