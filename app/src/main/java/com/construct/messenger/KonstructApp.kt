package com.construct.messenger

import android.app.Application
import coil.ImageLoader
import coil.ImageLoaderFactory
import com.construct.messenger.data.repository.MediaRepository
import com.construct.messenger.media.CapturedChatMedia
import com.construct.messenger.media.MediaImages
import javax.inject.Inject
import com.construct.messenger.diagnostics.CoreLogLines
import com.construct.messenger.diagnostics.Diagnostics
import dagger.hilt.android.HiltAndroidApp
import kotlinx.coroutines.launch

/**
 * Application class — Hilt's dependency-injection root.
 *
 * `@HiltAndroidApp` triggers generation of the application-level DI container.
 * Without it any `@HiltViewModel` / `@AndroidEntryPoint` fails at runtime.
 * Registered in AndroidManifest.xml via `android:name=".KonstructApp"`.
 */
@HiltAndroidApp
class KonstructApp : Application(), ImageLoaderFactory {
    @Inject
    lateinit var media: MediaRepository

    @Inject
    lateinit var stickers: com.construct.messenger.stickers.StickerStore

    @Inject
    lateinit var calls: com.construct.messenger.calls.CallManager

    @Inject
    lateinit var readSync: com.construct.messenger.readsync.ReadSyncOutbox

    @Inject
    lateinit var callTelecom: com.construct.messenger.calls.CallTelecom

    @Inject
    lateinit var storage: com.construct.messenger.data.repository.StorageRepository

    @Inject
    lateinit var blockSync: com.construct.messenger.data.repository.BlockSyncService

    /** Built here so the old list of notes moves into the store now, not when Notes opens. */
    @Inject
    lateinit var notes: com.construct.messenger.data.repository.NotesRepository

    @Inject
    lateinit var selfChat: com.construct.messenger.data.repository.SelfChatToNotes

    /** Every `AsyncImage` in the app: message media among the images it can load. */
    override fun newImageLoader(): ImageLoader = MediaImages.loader(this, media)

    override fun onCreate() {
        // Before super: Hilt builds the graph there, and its first log lines belong in the file.
        Diagnostics.install(this)
        CoreLogLines.install()
        super.onCreate()
        CapturedChatMedia.pruneAbandoned(cacheDir)
        // The packs in the APK, into the sticker store — once each, off the main thread (iOS
        // seeds on every launch too; a pack already there costs one file check).
        kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.IO).launch { stickers.seedBundled() }
        kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.IO).launch { selfChat.move() }
        // Settings → Data & storage: "keep media for", then the limit — at each launch, as iOS.
        kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.IO).launch {
            storage.evictOld()
            storage.evictToQuota()
        }
        // Before any service can decrypt a call signal: the inbox keeps nothing for a late listener.
        calls.start()
        callTelecom.start()
        // Android takes the camera from an app nobody sees; the peer is told it is off rather
        // than left on a frozen frame. iOS does the same on didEnterBackground.
        androidx.lifecycle.ProcessLifecycleOwner.get().lifecycle.addObserver(object : androidx.lifecycle.DefaultLifecycleObserver {
            override fun onStart(owner: androidx.lifecycle.LifecycleOwner) {
                calls.setInBackground(false)
                // A block or unblock the server has not answered yet goes again (TODO 170).
                blockSync.sync()
            }
            override fun onStop(owner: androidx.lifecycle.LifecycleOwner) {
                calls.setInBackground(true)
                // What was read goes to our other devices now, not at the end of its window (TODO 153).
                readSync.flushSoon()
            }
        })
    }
}
