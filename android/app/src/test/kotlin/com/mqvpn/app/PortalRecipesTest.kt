// SPDX-License-Identifier: Apache-2.0
package com.mqvpn.app

import com.mqvpn.app.service.PortalRecipes
import com.mqvpn.app.service.PortalStep
import org.junit.Assert.assertEquals
import org.junit.Test

class PortalRecipesTest {
    private fun box(on: Boolean) = PortalStep("portal.example", "input", "checkbox", "agb", "", "", "", on)
    private val go = PortalStep("portal.example", "button", "submit", "", "", "Kostenlos surfen", "", null)

    @Test
    fun boxKeepsItsPlaceAndLastState() {
        val t = PortalRecipes.tidy(listOf(box(true), box(false), box(true), go))
        assertEquals(listOf(box(true), go), t)
        assertEquals(listOf(box(false), go), PortalRecipes.tidy(listOf(box(true), go, box(false))).let { listOf(it[0], it[1]) })
    }

    @Test
    fun doubleClickCountsOnce() {
        assertEquals(listOf(go), PortalRecipes.tidy(listOf(go, go)))
    }

    @Test
    fun describe() {
        assertEquals("press \"Kostenlos surfen\"", go.describe())
        assertEquals("tick \"agb\"", box(true).describe())
    }
}
