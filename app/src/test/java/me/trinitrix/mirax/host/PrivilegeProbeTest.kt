package me.trinitrix.mirax.host

import android.content.ContextWrapper
import com.google.common.truth.Truth.assertThat
import java.io.IOException
import org.junit.After
import org.junit.Before
import org.junit.Test

/** Async helper probe cache, coalescing and failure clearing (ADR 0012 item 4). */
class PrivilegeProbeTest {
    @Before
    fun setUp() {
        PrivilegeProbe.resetForTests()
    }

    @After
    fun tearDown() {
        PrivilegeProbe.resetForTests()
    }

    @Test
    fun probe_usesCachedHelperState_withoutExchangingInline() {
        val exchanges = mutableListOf<String>()
        PrivilegeProbe.exchangeCommand = { command, _ ->
            exchanges += command
            "2000"
        }

        assertThat(PrivilegeProbe.probe(ContextWrapper(null)).helperRunning).isFalse()
        assertThat(exchanges).isEmpty()

        val started = ArrayDeque<Runnable>()
        PrivilegeProbe.ioRunner = { started.addLast(it) }
        PrivilegeProbe.mainPoster = { }
        PrivilegeProbe.refreshHelperAsync { }
        assertThat(exchanges).isEmpty()
        started.removeFirst().run()

        assertThat(exchanges).containsExactly("UID")
        assertThat(PrivilegeProbe.probe(ContextWrapper(null)).helperRunning).isTrue()
        assertThat(exchanges).containsExactly("UID")
    }

    @Test
    fun refreshHelperAsync_coalescesRequests_andNotifiesOnChangeOnly() {
        val ioTasks = ArrayDeque<Runnable>()
        val mainTasks = ArrayDeque<Runnable>()
        val callbacks = mutableListOf<String>()
        val timeouts = mutableListOf<Int>()
        PrivilegeProbe.ioRunner = { ioTasks.addLast(it) }
        PrivilegeProbe.mainPoster = { mainTasks.addLast(it) }
        PrivilegeProbe.exchangeCommand = { command, timeoutMs ->
            assertThat(command).isEqualTo("UID")
            timeouts += timeoutMs
            "2000"
        }

        PrivilegeProbe.refreshHelperAsync { callbacks += "first" }
        PrivilegeProbe.refreshHelperAsync { callbacks += "latest" }
        assertThat(ioTasks).hasSize(1)
        assertThat(timeouts).isEmpty()

        ioTasks.removeFirst().run()
        assertThat(timeouts).containsExactly(PrivilegeProbe.UI_PROBE_TIMEOUT_MS)
        assertThat(PrivilegeProbe.cachedHelperRunning()).isTrue()
        assertThat(mainTasks).hasSize(1)
        mainTasks.removeFirst().run()
        assertThat(callbacks).containsExactly("latest")

        // Same result again: no callback or main post.
        PrivilegeProbe.refreshHelperAsync { callbacks += "same" }
        ioTasks.removeFirst().run()
        assertThat(mainTasks).isEmpty()
        assertThat(callbacks).containsExactly("latest")
    }

    @Test
    fun refreshHelperAsync_failure_clearsCachedStateAndNotifies() {
        val ioTasks = ArrayDeque<Runnable>()
        val mainTasks = ArrayDeque<Runnable>()
        val callbacks = mutableListOf<String>()
        PrivilegeProbe.ioRunner = { ioTasks.addLast(it) }
        PrivilegeProbe.mainPoster = { mainTasks.addLast(it) }
        PrivilegeProbe.exchangeCommand = { _, _ -> "2000" }

        PrivilegeProbe.refreshHelperAsync { }
        ioTasks.removeFirst().run()
        assertThat(PrivilegeProbe.cachedHelperRunning()).isTrue()
        mainTasks.clear()

        PrivilegeProbe.exchangeCommand = { _, _ -> throw IOException("Deadline") }
        PrivilegeProbe.refreshHelperAsync { callbacks += "failed" }
        ioTasks.removeFirst().run()
        assertThat(PrivilegeProbe.cachedHelperRunning()).isFalse()
        assertThat(mainTasks).hasSize(1)
        mainTasks.removeFirst().run()
        assertThat(callbacks).containsExactly("failed")
    }

    @Test
    fun helperUid_runtimeRejection_returnsNullInsteadOfCrashing() {
        PrivilegeProbe.exchangeCommand = { _, _ -> throw SecurityException("unexpected peer") }

        assertThat(PrivilegeProbe.helperUid(PrivilegeProbe.UI_PROBE_TIMEOUT_MS)).isNull()
    }
}
