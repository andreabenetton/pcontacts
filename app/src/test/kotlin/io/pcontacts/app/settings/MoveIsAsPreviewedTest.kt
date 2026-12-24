// SPDX-License-Identifier: GPL-3.0-only
// SPDX-FileCopyrightText: 2026 pcontacts contributors

package io.pcontacts.app.settings

import io.pcontacts.core.contactswriter.LinkedContactCandidates
import io.pcontacts.core.contactswriter.UncarriedKind
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** The move to Proton goes only as the preview warned (review 2026-12-24, L3; ADR-0026). */
class MoveIsAsPreviewedTest {

    private fun now(rawContactId: Long?, vararg loss: UncarriedKind) = LinkedContactCandidates(
        protonRawContactId = null,
        name = null,
        candidates = emptyList(),
        movableRawContactId = rawContactId,
        uncarried = loss.toList()
    )

    @Test fun a_detail_added_after_the_preview_stops_the_move() {
        assertFalse(moveIsAsPreviewed(now(7L, UncarriedKind.EVENT), 7L, emptySet()))
        val grown = now(7L, UncarriedKind.EVENT, UncarriedKind.RELATION)
        assertFalse(moveIsAsPreviewed(grown, 7L, setOf(UncarriedKind.EVENT)))
    }

    @Test fun the_same_or_a_smaller_loss_than_previewed_lets_the_move_go() {
        assertTrue(moveIsAsPreviewed(now(7L), 7L, emptySet()))
        val twoEvents = now(7L, UncarriedKind.EVENT, UncarriedKind.EVENT)
        assertTrue(moveIsAsPreviewed(twoEvents, 7L, setOf(UncarriedKind.EVENT)))
        assertTrue(moveIsAsPreviewed(now(7L), 7L, setOf(UncarriedKind.SIP_ADDRESS)))
    }

    @Test fun another_row_than_the_one_previewed_stops_the_move() {
        assertFalse(moveIsAsPreviewed(now(8L), 7L, emptySet()))
        assertFalse(moveIsAsPreviewed(now(null), 7L, emptySet()))
    }
}
