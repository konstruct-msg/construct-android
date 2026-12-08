package com.construct.messenger.viewmodel

import com.construct.messenger.data.model.DevicePlatform
import com.construct.messenger.data.model.LinkedDevice
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The undo window of signing out and deleting, and who may take other devices out (todo 375). */
class UndoWindowTest {

    @Test
    fun `the action is due once when the window runs out`() {
        val window = UndoWindow()
        window.start(3)
        assertEquals(3, window.secondsLeft)
        val ticks = List(5) { window.tick() }
        assertEquals(listOf(false, false, true, false, false), ticks)
        assertEquals(UndoWindow.Phase.Done, window.phase)
        assertNull(window.secondsLeft)
    }

    @Test
    fun `an aborted window does nothing`() {
        val window = UndoWindow()
        window.start(2)
        assertFalse(window.tick())
        window.abort()
        assertEquals(UndoWindow.Phase.Idle, window.phase)
        assertFalse("a tick after the abort must not fire it", window.tick())
    }

    @Test
    fun `a window that ran out cannot be aborted or started again`() {
        val window = UndoWindow()
        window.start(1)
        assertTrue(window.tick())
        window.abort()
        window.start(5)
        assertEquals(UndoWindow.Phase.Done, window.phase)
    }

    @Test
    fun `starting twice keeps the first window`() {
        val window = UndoWindow()
        window.start(3)
        assertFalse(window.tick())
        window.start(10)
        assertEquals(2, window.secondsLeft)
    }
}

class RemovingOtherDevicesTest {

    private fun device(id: String, current: Boolean, primary: Boolean) = LinkedDevice(
        id = id, name = id, platform = DevicePlatform.ANDROID, createdAt = 0,
        isCurrent = current, isPrimary = primary,
    )

    @Test
    fun `the primary removes others`() {
        val ui = DevicesUiState(devices = listOf(device("a", true, true), device("b", false, false)))
        assertTrue(ui.removesOthers)
    }

    @Test
    fun `a linked device does not`() {
        val ui = DevicesUiState(devices = listOf(device("a", false, true), device("b", true, false)))
        assertFalse(ui.removesOthers)
    }

    @Test
    fun `a list without this device says no`() {
        assertFalse(DevicesUiState(devices = listOf(device("a", false, true))).removesOthers)
        assertFalse(DevicesUiState().removesOthers)
    }
}
