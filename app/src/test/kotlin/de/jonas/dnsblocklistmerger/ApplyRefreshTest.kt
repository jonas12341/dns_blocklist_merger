package de.jonas.dnsblocklistmerger

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import de.jonas.dnsblocklistmerger.data.AppDatabase
import de.jonas.dnsblocklistmerger.data.BlocklistRepository
import de.jonas.dnsblocklistmerger.data.DomainFileStore
import de.jonas.dnsblocklistmerger.data.SettingsRepository
import de.jonas.dnsblocklistmerger.download.BlocklistDownloader
import de.jonas.dnsblocklistmerger.download.Refresher
import de.jonas.dnsblocklistmerger.smb.AesGcmCipher
import de.jonas.dnsblocklistmerger.smb.PasswordStore
import de.jonas.dnsblocklistmerger.smb.SmbWriter
import de.jonas.dnsblocklistmerger.work.UpdateFlow
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import javax.crypto.KeyGenerator

/** #33: applying size or weights refreshes and writes again, never in parallel to a running refresh. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = android.app.Application::class)
class ApplyRefreshTest {
    @get:Rule val tmp = TemporaryFolder()

    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private lateinit var db: AppDatabase
    private lateinit var settings: SettingsRepository
    private lateinit var lists: BlocklistRepository
    private lateinit var publisher: OutputPublisher

    /** One entry per started refresh: the size it read. Each run ends when its gate is completed. */
    private val started = Channel<Pair<Int, CompletableDeferred<Unit>>>(Channel.UNLIMITED)

    @Before
    fun setUp() {
        db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext(), AppDatabase::class.java)
            .allowMainThreadQueries().build()
        val store = PreferenceDataStoreFactory.create(scope = scope, produceFile = { File(tmp.root, "s.preferences_pb") })
        settings = SettingsRepository(store)
        lists = BlocklistRepository(db, DomainFileStore(tmp.newFolder("lists")))
        val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        publisher = OutputPublisher(lists, settings, PasswordStore(store, AesGcmCipher { key }), SmbWriter())
    }

    @After
    fun tearDown() {
        scope.cancel()
        db.close()
    }

    private fun controller() = AppController(lists, settings, publisher, { onStart ->
        onStart()
        val gate = CompletableDeferred<Unit>()
        started.send(settings.current().maxKb to gate)
        gate.await()
        UpdateFlow.Report(0, 0, written = true, writeError = null)
    }, scope)

    private suspend fun nextRun() = withTimeout(5_000) { started.receive() }

    private suspend fun assertNoFurtherRun() = assertNull(withTimeoutOrNull(500) { started.receive() })

    @Test
    fun applyWithoutRunningRefreshStartsOne() = runBlocking<Unit> {
        val controller = controller()
        settings.setOutput(512, 10, 1)
        controller.refreshWithNewSettings()
        val (kb, gate) = nextRun()
        assertEquals(512, kb)
        gate.complete(Unit)
        assertNoFurtherRun()
    }

    @Test
    fun applyDuringARefreshStartsExactlyOneFollowUpWithTheNewValues() = runBlocking<Unit> {
        val controller = controller()
        controller.refresh()
        val (oldKb, running) = nextRun()
        assertEquals(4096, oldKb)

        settings.setOutput(512, 10, 1)
        controller.refreshWithNewSettings()
        settings.setOutput(256, 10, 1)
        controller.refreshWithNewSettings()
        assertNoFurtherRun()

        running.complete(Unit)
        val (kb, followUp) = nextRun()
        assertEquals(256, kb)
        followUp.complete(Unit)
        assertNoFurtherRun()
    }

    @Test
    fun applyDuringTheFollowUpQueuesAnotherOne() = runBlocking<Unit> {
        val controller = controller()
        controller.refreshWithNewSettings()
        val (_, first) = nextRun()
        settings.setOutput(512, 10, 1)
        controller.refreshWithNewSettings()
        first.complete(Unit)
        val (kb, second) = nextRun()
        assertEquals(512, kb)
        second.complete(Unit)
    }

    @Test
    fun updateFlowRunsOneAtATime() = runBlocking<Unit> {
        // The daily worker calls the flow directly, past the controller.
        val flow = UpdateFlow(Refresher(lists, settings, BlocklistDownloader()), settings, publisher)
        val release = CountDownLatch(1)
        val firstStarted = CompletableDeferred<Unit>()
        val secondStarted = CompletableDeferred<Unit>()
        val first = scope.async {
            flow.run {
                firstStarted.complete(Unit)
                release.await(5, TimeUnit.SECONDS)
            }
        }
        withTimeout(5_000) { firstStarted.await() }
        val second = scope.async { flow.run { secondStarted.complete(Unit) } }
        delay(500)
        assertEquals(false, secondStarted.isCompleted)
        release.countDown()
        withTimeout(5_000) {
            first.await()
            second.await()
        }
        assertEquals(true, secondStarted.isCompleted)
    }
}
