package me.trinitrix.mirax.wfd

import com.google.common.truth.Truth.assertThat
import org.junit.Assert.assertThrows
import org.junit.Test
import java.lang.reflect.InvocationTargetException
import java.net.SocketException

/** Exercises the real sequencer with native operations only replaced. */
class P2pNetworkBinderTest {
    @Test
    fun localTcpSuccess_optionalInvokedFailureCannotDowngrade() {
        val cause = SecurityException("legacy denied")
        val native = BindingPlatformFixture().apply { legacy = BindingPlatformFixture.failed(cause) }
        val result = native.bind()
        assertThat(result).isInstanceOf(P2pBindingResult.KnownLocalSuccess::class.java)
        assertThat(result.issues.map { it.cause }).contains(cause)
        assertThat(native.events).containsExactly("address", "local-bind", "legacy-cm").inOrder()
    }

    @Test
    fun missingAddressAndInterface_remainsUnknownWithMetadataCause() {
        val cause = SecurityException("metadata denied")
        val native = BindingPlatformFixture.unknown().apply {
            iface = BindingPlatformFixture.unavailable("interface metadata unavailable", cause)
        }
        val result = native.bind()
        assertThat(result).isInstanceOf(P2pBindingResult.FallbackUnknown::class.java)
        assertThat(result.issues.map { it.cause }).contains(cause)
        assertThat(result.diagnostic()).contains("interface metadata unavailable")
    }

    @Test
    fun unavailableFd_isUnknownNotFailure() {
        val native = BindingPlatformFixture().apply {
            isBound = true
            fd = BindingPlatformFixture.unavailable("FD null/invalid")
        }
        assertThat(native.bind()).isInstanceOf(P2pBindingResult.FallbackUnknown::class.java)
        assertThat(native.events).doesNotContain("libcore")
    }

    @Test
    fun unavailableMethods_areUnknownNotFailure() {
        val native = BindingPlatformFixture().apply { isTcp = false; isBound = true }
        val result = native.bind()
        assertThat(result).isInstanceOf(P2pBindingResult.FallbackUnknown::class.java)
        assertThat(result.diagnostic()).contains("method missing")
        assertThat(native.events).containsExactly("address", "interface", "fd", "libcore", "os").inOrder()
    }

    @Test
    fun localInvocationFailure_followedByMissingInterface_retainsFailureCause() {
        val cause = SocketException("local denied")
        val native = BindingPlatformFixture.failure(cause)
        val result = native.bind()
        assertThat(result).isInstanceOf(P2pBindingResult.Failure::class.java)
        assertThat((result as P2pBindingResult.Failure).cause).isSameInstanceAs(cause)
        assertThat(native.events).containsExactly("address", "local-bind", "interface").inOrder()
    }

    @Test
    fun localInvocationFailure_followedByMissingFd_cannotTurnUnknown() {
        val cause = SocketException("local denied")
        val native = BindingPlatformFixture().apply {
            local = { throw cause }
            fd = BindingPlatformFixture.unavailable("FD inaccessible")
        }
        val result = native.bind()
        assertThat(result).isInstanceOf(P2pBindingResult.Failure::class.java)
        assertThat((result as P2pBindingResult.Failure).cause).isSameInstanceAs(cause)
    }

    @Test
    fun deviceInvocationFailure_followedByMissingOs_retainsUnwrappedCause() {
        val cause = SocketException("device denied")
        val native = BindingPlatformFixture.deviceFailure(InvocationTargetException(cause)).apply { isBound = true }
        val result = native.bind()
        assertThat(result).isInstanceOf(P2pBindingResult.Failure::class.java)
        assertThat((result as P2pBindingResult.Failure).cause).isSameInstanceAs(cause)
        assertThat(native.events).containsExactly("address", "interface", "fd", "libcore", "os").inOrder()
    }

    @Test
    fun originalFallbackSuccess_winsOverLocalAndLibcoreFailures() {
        val local = SocketException("local failed")
        val device = SecurityException("device failed")
        val native = BindingPlatformFixture().apply {
            this.local = { throw local }
            libcore = BindingPlatformFixture.failed(device)
            os = listOf(P2pBindingStep.Value(value = { events.add("os-bind"); Unit }))
        }
        val result = native.bind()
        assertThat(result).isInstanceOf(P2pBindingResult.KnownLocalSuccess::class.java)
        assertThat(result.issues.map { it.cause }).containsAtLeast(local, device)
        assertThat(native.events).containsExactly("address", "local-bind", "interface", "fd", "libcore", "os", "os-bind").inOrder()
    }

    @Test
    fun libcoreSuccess_doesNotAttemptOs() {
        val native = BindingPlatformFixture().apply {
            isBound = true
            libcore = P2pBindingStep.Value(value = { events.add("device-bind"); Unit })
        }
        assertThat(native.bind()).isInstanceOf(P2pBindingResult.KnownLocalSuccess::class.java)
        assertThat(native.events).doesNotContain("os")
    }

    @Test
    fun allInvocationsFail_preserveDistinctCausesWithoutSelfSuppression() {
        val local = SocketException("local failed")
        val device = SocketException("libcore failed")
        val os = SocketException("Os failed")
        val native = BindingPlatformFixture().apply {
            this.local = { throw local }
            libcore = BindingPlatformFixture.failed(device)
            this.os = listOf(BindingPlatformFixture.failed(os), BindingPlatformFixture.failed(local))
        }
        val result = native.bind()
        assertThat(result).isInstanceOf(P2pBindingResult.Failure::class.java)
        val failure = assertThrows(IllegalStateException::class.java) { result.requireUsable() }
        assertThat(failure.cause).isSameInstanceAs(local)
        assertThat(failure.suppressed.toList()).containsExactly(device, os)
        assertThat(local.suppressed).isEmpty()
        assertThat(result.issues.mapNotNull { it.cause }).containsExactly(local, device, os, local).inOrder()
    }

    @Test
    fun preboundTcp_preservesPortWithoutAnotherLocalBind() {
        val native = BindingPlatformFixture().apply { isBound = true }
        native.bind()
        assertThat(native.events).doesNotContain("local-bind")
        assertThat(native.events).doesNotContain("legacy-cm")
        assertThat(native.isBound).isTrue()
    }

    @Test
    fun preboundUdp_preservesPortWithoutLocalTcpBind() {
        val native = BindingPlatformFixture().apply { isTcp = false; isBound = true }
        native.bind()
        assertThat(native.events).doesNotContain("local-bind")
        assertThat(native.events).doesNotContain("legacy-cm")
        assertThat(native.isBound).isTrue()
    }

    @Test
    fun connectedTcp_rejectedBeforeAnyLookupOrReroute() {
        val native = BindingPlatformFixture().apply { isConnected = true; isBound = true }
        assertThat(native.bind()).isInstanceOf(P2pBindingResult.Failure::class.java)
        assertThat(native.events).isEmpty()
    }

    @Test
    fun connectedUdp_rejectedBeforeAnyLookupOrReroute() {
        val native = BindingPlatformFixture().apply { isTcp = false; isConnected = true; isBound = true }
        assertThat(native.bind()).isInstanceOf(P2pBindingResult.Failure::class.java)
        assertThat(native.events).isEmpty()
    }
}
