// SPDX-License-Identifier: Apache-2.0
package com.pairspace.app

import com.pairspace.app.domain.InboxText
import org.junit.Assert.assertEquals
import org.junit.Test

/** Regression: geofence markers must never leak into user-visible inbox copy. */
class InboxTextTest {

    @Test
    fun `strips place and user markers`() {
        val body = "You are within 200 m of Home. PLACE:9b287200-d0b4-49f6-95bb-97384dd34363;USER:22216339-46fa-485e-88ea-e12cec5b8554"
        assertEquals("You are within 200 m of Home.", InboxText.forDisplay(body))
    }

    @Test
    fun `leaves plain bodies untouched`() {
        assertEquals("You checked in today.", InboxText.forDisplay("You checked in today."))
    }

    @Test
    fun `handles body that is only markers`() {
        assertEquals("", InboxText.forDisplay("PLACE:abc;USER:def").trim())
    }
}


