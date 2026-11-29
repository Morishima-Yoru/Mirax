package me.trinitrix.mirax

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.stringPreferencesKey
import com.google.common.truth.Truth.assertThat
import com.google.gson.Gson
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.runBlocking
import me.trinitrix.mirax.session.ConnectionHistoryImpl
import me.trinitrix.mirax.session.ConnectionRun
import me.trinitrix.mirax.session.ConnectionRunFact
import me.trinitrix.mirax.session.MiraxSession
import me.trinitrix.mirax.session.PrivilegeReport
import me.trinitrix.mirax.session.SessionAction
import me.trinitrix.mirax.session.SessionSettings
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** Real file-backed history contract, with no production initialization or persistence changes. */
class SessionHostHistoryPersistenceTest {
    @get:Rule
    val temporaryFolder = TemporaryFolder()

    /**
     * Owns distinct DataStore/repository lifetimes and joins actual repository children.
     *
     * @param file fixture-owned preferences file, reopened only after both jobs complete
     */
    private class HistoryFixture(file: File) {
        private val failures = CopyOnWriteArrayList<Throwable>()
        private val exceptionHandler = CoroutineExceptionHandler { _, failure -> failures.add(failure) }
        private val storeJob = Job()
        private val repositoryJob = Job()
        val store: DataStore<Preferences> = PreferenceDataStoreFactory.create(
            scope = CoroutineScope(Dispatchers.IO + storeJob + exceptionHandler),
            produceFile = { file },
        )
        val history = ConnectionHistoryImpl(
            store,
            CoroutineScope(Dispatchers.IO + repositoryJob + exceptionHandler),
        )

        /** Await initialization or completion writes, not elapsed time or private fields. */
        suspend fun awaitRepository() {
            while (true) {
                val children = repositoryJob.children.toList()
                if (children.isEmpty()) break
                children.joinAll()
            }
            assertThat(failures).isEmpty()
        }

        /** @return actual serialized runs read through the real DataStore data flow */
        suspend fun persistedRuns(): List<ConnectionRun> {
            awaitRepository()
            val json = requireNotNull(store.data.first()[stringPreferencesKey("connection_runs")])
            return Gson().fromJson(json, ConnectionHistoryImpl.getRunsType())
        }

        /** Finish both lifetimes before another store can open the same file. */
        suspend fun close() {
            repositoryJob.cancelAndJoin()
            storeJob.cancelAndJoin()
            assertThat(repositoryJob.isCompleted).isTrue()
            assertThat(storeJob.isCompleted).isTrue()
            assertThat(failures).isEmpty()
        }
    }

    @Test
    fun finishedHiddenWarningFailureAndReconnect_surviveActualStoreReopen() = runBlocking {
        val file = File(temporaryFolder.newFolder(), "history.preferences_pb")
        val first = HistoryFixture(file)
        val expected: List<ConnectionRun>
        try {
            first.awaitRepository()
            assertThat(first.history.runs()).isEmpty()
            val session = MiraxSession(
                SessionSettings(advertisingEnabled = true, provisioningConsumed = true),
                first.history,
            )
            session.report(PrivilegeReport(helperRunning = true))
            val native = RecordingSessionHostEffects(session)
            val host = SessionHostImplementation(session, native)
            host.dispatchConnectionEvent(SessionAction.BeginConnectionRun("offline-failed"))
            host.dispatchConnectionEvent(SessionAction.SetShowDebugMessages(false))
            native.calls.clear()
            for (line in 0..204) {
                val result = host.dispatchConnectionEvent(SessionAction.AppendConnectionLog(" W/MiraxSink: failure-$line "))
                assertThat(result.handshakeLog).isEmpty()
            }
            host.dispatchConnectionEvent(SessionAction.AppendConnectionLog(" \t "))
            assertThat(native.calls).containsExactlyElementsIn(List(206) { HostCall.REFRESH })
            val failedLines = (5..204).map { "W/MiraxSink: failure-$it" }
            assertThat(first.history.currentHandshakeLog().lines()).containsExactlyElementsIn(failedLines).inOrder()
            host.dispatchConnectionEvent(
                SessionAction.FinishConnectionRun(false, listOf(ConnectionRunFact("outcome", "offline failure"))),
            )
            first.awaitRepository()
            assertThat(first.persistedRuns().single().log.lines()).containsExactlyElementsIn(failedLines).inOrder()
            assertThat(first.persistedRuns().single().succeeded).isFalse()
            assertThat(first.persistedRuns().single().metadata).containsExactly(ConnectionRunFact("outcome", "offline failure"))
            host.dispatchConnectionEvent(SessionAction.BeginConnectionRun("offline-reconnect"))
            host.dispatchConnectionEvent(SessionAction.EnteredPlay)
            assertThat(host.dispatchConnectionEvent(SessionAction.AppendConnectionLog("W/MiraxSink: after PLAY")).handshakeLog).isEmpty()
            host.dispatchConnectionEvent(SessionAction.FinishConnectionRun(true, emptyList()))
            expected = first.history.runs()
            assertThat(first.persistedRuns()).containsExactlyElementsIn(expected).inOrder()
            assertThat(expected.map { it.remoteHost }).containsExactly("offline-reconnect", "offline-failed").inOrder()
            assertThat(expected.first().log).isEqualTo("W/MiraxSink: after PLAY")
            assertThat(expected.first().succeeded).isTrue()
            assertThat(file.length()).isGreaterThan(0L)
            println("real DataStore: initial load joined; failed/hidden/warning 200-line write and reconnect write awaited; finished=${expected.size}")
        } finally {
            first.close()
        }
        val reopened = HistoryFixture(file)
        try {
            reopened.awaitRepository()
            assertThat(reopened.history.runs()).containsExactlyElementsIn(expected).inOrder()
            assertThat(reopened.persistedRuns()).containsExactlyElementsIn(expected).inOrder()
            assertThat(reopened.history.activeRun()).isNull()
            println("real DataStore reopen: exact serialized timestamps, configuration, metadata, warning logs and order survived after first repository/store jobs completed")
        } finally {
            reopened.close()
        }
    }

    @Test
    fun moreThan500FinishedRuns_trimNewestFirstAndSurviveActualStoreReopen() = runBlocking {
        val file = File(temporaryFolder.newFolder(), "bounded-history.preferences_pb")
        val first = HistoryFixture(file)
        val expected: List<ConnectionRun>
        try {
            first.awaitRepository()
            for (run in 0..502) {
                first.history.start("offline-$run", listOf(ConnectionRunFact("attempt", "$run")))
                first.history.log(" W/MiraxSink: run-$run ")
                first.history.finish(run % 2 == 0, listOf(ConnectionRunFact("outcome", "run-$run")))
                // Await each real write so asynchronous serialization never races the next mutation.
                first.awaitRepository()
            }
            expected = first.history.runs()
            assertThat(expected.map { it.remoteHost }).containsExactlyElementsIn(
                (3..502).reversed().map { "offline-$it" },
            ).inOrder()
            assertThat(expected).hasSize(500)
            assertThat(expected.first().log).isEqualTo("W/MiraxSink: run-502")
            assertThat(expected.last().log).isEqualTo("W/MiraxSink: run-3")
            assertThat(first.persistedRuns()).containsExactlyElementsIn(expected).inOrder()
            println("real DataStore: 503 actual finishes/writes joined; 500 retained; newest=offline-502 oldest=offline-3")
        } finally {
            first.close()
        }
        val reopened = HistoryFixture(file)
        try {
            reopened.awaitRepository()
            assertThat(reopened.history.runs()).containsExactlyElementsIn(expected).inOrder()
            assertThat(reopened.persistedRuns()).containsExactlyElementsIn(expected).inOrder()
            assertThat(reopened.history.runs()).hasSize(500)
            println("real DataStore reopen: 500-run trim/order and exact payload verified; both prior jobs completed")
        } finally {
            reopened.close()
        }
    }
}
