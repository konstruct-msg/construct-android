package com.construct.messenger.ui.components

import org.junit.Assert.assertEquals
import org.junit.Test

/** The pack preview's footer is a pure decision (iOS `StickerPackPreviewAction.of`). */
class StickerPackPreviewActionTest {

    @Test
    fun anAbsentPackStillLoadingShowsProgress() {
        assertEquals(
            StickerPackPreviewAction.LOADING,
            stickerPackPreviewAction(present = false, installed = false, fetchFinished = false),
        )
    }

    @Test
    fun anAbsentPackAfterTheFetchIsUnavailable() {
        assertEquals(
            StickerPackPreviewAction.UNAVAILABLE,
            stickerPackPreviewAction(present = false, installed = false, fetchFinished = true),
        )
    }

    @Test
    fun aPresentInstalledPackOffersRemove() {
        assertEquals(
            StickerPackPreviewAction.REMOVE,
            stickerPackPreviewAction(present = true, installed = true, fetchFinished = true),
        )
        // Installed wins even if the fetch flag were somehow not set.
        assertEquals(
            StickerPackPreviewAction.REMOVE,
            stickerPackPreviewAction(present = true, installed = true, fetchFinished = false),
        )
    }

    @Test
    fun aPresentUninstalledPackOffersAdd() {
        assertEquals(
            StickerPackPreviewAction.ADD,
            stickerPackPreviewAction(present = true, installed = false, fetchFinished = true),
        )
    }
}
