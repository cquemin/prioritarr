package org.yoshiz.app.prioritarr.backend.api.v2

import org.yoshiz.app.prioritarr.backend.config.EditableSettings
import kotlin.test.Test
import kotlin.test.assertEquals

class MergeEditableTest {
    @Test fun every_field_in_the_patch_persists() {
        // These were silently dropped by the old hand-written field list.
        val merged = mergeEditable(
            EditableSettings(),
            EditableSettings(subLadderMaxPerSweep = 9, subExtractEnabled = true, subUpgradeEnabled = true, p1FastEnabled = false),
        )
        assertEquals(9, merged.subLadderMaxPerSweep)
        assertEquals(true, merged.subExtractEnabled)
        assertEquals(true, merged.subUpgradeEnabled)
        assertEquals(false, merged.p1FastEnabled)
    }

    @Test fun null_in_the_patch_keeps_the_existing_value() {
        val merged = mergeEditable(EditableSettings(dryRun = false, sonarrUrl = "http://sonarr"), EditableSettings(logLevel = "DEBUG"))
        assertEquals(false, merged.dryRun)
        assertEquals("http://sonarr", merged.sonarrUrl)
        assertEquals("DEBUG", merged.logLevel)
    }
}
