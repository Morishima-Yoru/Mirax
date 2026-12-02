package me.trinitrix.mirax.wfd

import android.content.Context
import android.content.ContextWrapper
import android.os.IBinder
import com.google.common.truth.Truth.assertThat
import java.lang.reflect.Proxy
import me.trinitrix.mirax.session.SessionAction
import me.trinitrix.mirax.session.WfdOwner
import org.junit.After
import org.junit.Test

/**
 * Verifies bridge host callbacks without touching SessionHost.
 */
class WfdOwnerBridgeHostCallbacksTest {

    @After
    fun tearDown() {
        WfdOwnerBridge.resetForTests()
    }

    @Test
    fun onServiceDisconnected_invokesHostCommit() {
        val context = ContextWrapper(null)
        val commits = mutableListOf<Context>()
        WfdOwnerBridge.mainPoster = { it.run() }
        WfdOwnerBridge.delayedMainPoster = { _, _ -> }
        WfdOwnerBridge.hostCommit = { commits += it }
        WfdOwnerBridge.syncOwner(context, WfdOwner.SHIZUKU)
        val connection = WfdOwnerBridge.createShizukuConnection()

        connection.onServiceDisconnected(null)

        assertThat(commits).hasSize(1)
    }

    @Test
    fun onServiceConnected_invokesHostCommit() {
        val context = ContextWrapper(null)
        val commits = mutableListOf<Context>()
        WfdOwnerBridge.mainPoster = { it.run() }
        WfdOwnerBridge.delayedMainPoster = { _, _ -> }
        WfdOwnerBridge.hostCommit = { commits += it }
        WfdOwnerBridge.syncOwner(context, WfdOwner.SHIZUKU)
        val connection = WfdOwnerBridge.createShizukuConnection()

        connection.onServiceConnected(null, pingableBinder())

        assertThat(commits).hasSize(1)
    }

    @Test
    fun defaultArmResult_forwardsToConnectionEventSink() {
        val context = ContextWrapper(null)
        WfdOwnerBridge.syncOwner(context, WfdOwner.HELPER)
        val events = mutableListOf<SessionAction>()
        WfdOwnerBridge.connectionEventSink = { _, action -> events += action }

        WfdOwnerBridge.armResultConsumer(true)
        WfdOwnerBridge.armResultConsumer(false)

        assertThat(events).containsExactly(
            SessionAction.BeaconListening,
            SessionAction.BeaconFailed,
        ).inOrder()
    }

    @Test
    fun resetForTests_clearsHostCallbacks() {
        WfdOwnerBridge.hostCommit = { throw AssertionError("hostCommit must be cleared") }
        WfdOwnerBridge.connectionEventSink = { _, _ -> throw AssertionError("sink must be cleared") }

        WfdOwnerBridge.resetForTests()

        WfdOwnerBridge.hostCommit(ContextWrapper(null))
        WfdOwnerBridge.connectionEventSink(ContextWrapper(null), SessionAction.BeaconListening)
    }

    private fun pingableBinder(): IBinder {
        return Proxy.newProxyInstance(
            IBinder::class.java.classLoader,
            arrayOf(IBinder::class.java),
        ) { proxy, method, arguments ->
            when (method.name) {
                "pingBinder" -> true
                "equals" -> proxy === arguments?.get(0)
                "hashCode" -> System.identityHashCode(proxy)
                "toString" -> "pingableBinder"
                else -> null
            }
        } as IBinder
    }
}
