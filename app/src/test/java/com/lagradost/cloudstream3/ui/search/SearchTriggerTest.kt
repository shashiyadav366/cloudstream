package com.lagradost.cloudstream3.ui.search

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SearchTriggerTest {
    @Test
    fun runsForANewQuery() {
        assertTrue(shouldSearchOnClose("avatar", null))
        assertTrue(shouldSearchOnClose("avatar", "avengers"))
    }

    @Test
    fun skipsAnAlreadySearchedQuery() {
        assertFalse(shouldSearchOnClose("avatar", "avatar"))
    }

    @Test
    fun skipsEmptyAndOneCharacterQueries() {
        assertFalse(shouldSearchOnClose(null, null))
        assertFalse(shouldSearchOnClose("", null))
        assertFalse(shouldSearchOnClose("a", null))
    }
}
