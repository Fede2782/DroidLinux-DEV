// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 Fede2782

package org.droidlinux.app.terminal

import org.junit.Assert.assertEquals
import org.junit.Test

class TerminalSessionServiceTest {
    @Test
    fun formatsSingularAndPluralTabCountsCleanly() {
        assertEquals("1 terminal tab open", TerminalSessionService.formatSessionSummary(1))
        assertEquals("2 terminal tabs open", TerminalSessionService.formatSessionSummary(2))
        assertEquals("5 terminal tabs open", TerminalSessionService.formatSessionSummary(5))
    }
}
