package com.construct.messenger.stealth

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import uniffi.construct_core.privacyPassUnitCovers

/** **Canon:** construct-client `tokens::tests::a_message_to_an_account_is_one_spend_while_the_unit_covers`. */
class SpendUnitsTest {

    private var now = 1_765_000_000_000L
    private val units = SpendUnits { now }

    /**
     * Mutations that redden it: a new id for each envelope; a unit covered before an envelope paid;
     * a paid unit that never ages; one unit for every account.
     */
    @Test
    fun `a message to an account is one spend while the unit covers`() {
        val (id, covered) = units.unit("alice", "m1")
        assertFalse(covered)
        assertEquals(32, id.size)
        units.unit("alice", "m1").let { (again, stillUnpaid) ->
            assertArrayEquals(id, again)
            assertFalse(stillUnpaid)
        }

        units.paid("alice", "m1")
        now += 1
        units.unit("alice", "m1").let { (again, paid) ->
            assertArrayEquals(id, again)
            assertTrue(paid)
        }
        assertFalse("a unit is per account", units.unit("bob", "m1").first.contentEquals(id))

        // The server's unit is gone by the time the core says it no longer covers: pay again.
        val paidAt = now - 1
        while (privacyPassUnitCovers(paidAt, now)) now += 60_000
        assertFalse(units.unit("alice", "m1").second)
    }
}
