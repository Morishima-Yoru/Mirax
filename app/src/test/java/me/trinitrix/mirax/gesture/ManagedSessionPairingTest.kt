package me.trinitrix.mirax.gesture

import com.google.common.truth.Truth.assertThat
import java.util.concurrent.CountDownLatch
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import org.junit.Test

/** Tests the actual W pairing state with plain reference identities, not Android Binder stubs. */
class ManagedSessionPairingTest {
    /** Deliberately equal values still represent distinct opaque capabilities. */
    private data class Capability(val value: Int = 1)

    @Test
    fun oneOwnerRegistersThenPairsTheExactSession() {
        val lease = GestureLeaseState { 0L }
        val pairing = ManagedSessionPairing<Capability>(lease, 100, 200)
        val lifetime = Capability()
        val session = Capability()

        assertThat(pairing.claimOwner(300, lifetime)).isEqualTo(ManagedSessionPairing.Result.ACCEPTED)
        assertThat(pairing.isRegistered(300, lifetime)).isFalse()
        assertThat(pairing.completeRegistration(300, lifetime)).isEqualTo(ManagedSessionPairing.Result.ACCEPTED)
        assertThat(pairing.isRegistered(300, lifetime)).isTrue()
        assertThat(pairing.claimSession(300, lifetime, session)).isEqualTo(ManagedSessionPairing.Result.ACCEPTED)
        assertThat(pairing.completePair(300, lifetime, session)).isEqualTo(ManagedSessionPairing.Result.ACCEPTED)
        assertThat(pairing.isPaired(300, lifetime, session)).isTrue()
    }

    @Test
    fun hostHelperAndInvalidPidsCannotClaimG() {
        val pairing = ManagedSessionPairing<Capability>(GestureLeaseState { 0L }, 100, 200)
        listOf(0, -1, 100, 200).forEach { pid ->
            assertThat(pairing.claimOwner(pid, Capability())).isEqualTo(ManagedSessionPairing.Result.REJECTED)
        }
        assertThat(pairing.claimOwner(300, Capability())).isEqualTo(ManagedSessionPairing.Result.ACCEPTED)
    }

    @Test
    fun duplicateRegistrationCannotReplaceTheClaim() {
        val pairing = ManagedSessionPairing<Capability>(GestureLeaseState { 0L }, 100, 200)
        val lifetime = Capability()
        pairing.claimOwner(300, lifetime)

        assertThat(pairing.claimOwner(300, lifetime)).isEqualTo(ManagedSessionPairing.Result.REJECTED)
        assertThat(pairing.claimOwner(301, Capability())).isEqualTo(ManagedSessionPairing.Result.REJECTED)
        assertThat(pairing.completeRegistration(300, lifetime)).isEqualTo(ManagedSessionPairing.Result.ACCEPTED)
        assertThat(pairing.completeRegistration(300, lifetime)).isEqualTo(ManagedSessionPairing.Result.REJECTED)
    }

    @Test
    fun wrongPidAndEqualButNotIdenticalLifetimeCannotCompleteRegistration() {
        val pairing = ManagedSessionPairing<Capability>(GestureLeaseState { 0L }, 100, 200)
        val lifetime = Capability()
        pairing.claimOwner(300, lifetime)

        assertThat(pairing.completeRegistration(301, lifetime)).isEqualTo(ManagedSessionPairing.Result.REJECTED)
        assertThat(pairing.completeRegistration(300, Capability())).isEqualTo(ManagedSessionPairing.Result.REJECTED)
        assertThat(pairing.completeRegistration(300, lifetime)).isEqualTo(ManagedSessionPairing.Result.ACCEPTED)
    }

    @Test
    fun closeBeforeClaimCannotRegisterOrRearm() {
        val pairing = ManagedSessionPairing<Capability>(GestureLeaseState { 0L }, 100, 200)
        val lifetime = Capability()
        pairing.close()
        pairing.close()

        assertThat(pairing.claimOwner(300, lifetime)).isEqualTo(ManagedSessionPairing.Result.TERMINAL)
        assertThat(pairing.completeRegistration(300, lifetime)).isEqualTo(ManagedSessionPairing.Result.TERMINAL)
        assertThat(pairing.isRegistered(300, lifetime)).isFalse()
    }

    @Test
    fun closeWhileDeathLinkIsCompletingCannotIssueCallback() {
        val pairing = ManagedSessionPairing<Capability>(GestureLeaseState { 0L }, 100, 200)
        val lifetime = Capability()
        pairing.claimOwner(300, lifetime)
        pairing.close()

        assertThat(pairing.completeRegistration(300, lifetime)).isEqualTo(ManagedSessionPairing.Result.TERMINAL)
        assertThat(pairing.claimOwner(301, Capability())).isEqualTo(ManagedSessionPairing.Result.TERMINAL)
    }

    @Test
    fun expiryDuringRegistrationClosesPairingWithoutResurrection() {
        val now = AtomicLong(0L)
        val lease = GestureLeaseState(now::get)
        val pairing = ManagedSessionPairing<Capability>(lease, 100, 200)
        val lifetime = Capability()
        pairing.claimOwner(300, lifetime)
        now.set(3_000L)

        assertThat(pairing.completeRegistration(300, lifetime)).isEqualTo(ManagedSessionPairing.Result.TERMINAL)
        assertThat(lease.renew().activeDeadlineMs).isEqualTo(GestureLeaseState.NO_DEADLINE_MS)
        assertThat(pairing.claimOwner(301, Capability())).isEqualTo(ManagedSessionPairing.Result.TERMINAL)
    }

    @Test
    fun wrongGAndLifetimeCannotReserveSession() {
        val pairing = ManagedSessionPairing<Capability>(GestureLeaseState { 0L }, 100, 200)
        val lifetime = Capability()
        pairing.claimOwner(300, lifetime)
        pairing.completeRegistration(300, lifetime)

        assertThat(pairing.claimSession(301, lifetime, Capability())).isEqualTo(ManagedSessionPairing.Result.REJECTED)
        assertThat(pairing.claimSession(300, Capability(), Capability())).isEqualTo(ManagedSessionPairing.Result.REJECTED)
        assertThat(pairing.claimSession(300, lifetime, Capability())).isEqualTo(ManagedSessionPairing.Result.ACCEPTED)
    }

    @Test
    fun sessionCannotPairBeforeRegistrationCompletes() {
        val pairing = ManagedSessionPairing<Capability>(GestureLeaseState { 0L }, 100, 200)
        val lifetime = Capability()
        pairing.claimOwner(300, lifetime)

        assertThat(pairing.claimSession(300, lifetime, Capability())).isEqualTo(ManagedSessionPairing.Result.REJECTED)
        assertThat(pairing.isRegistered(300, lifetime)).isFalse()
    }

    @Test
    fun duplicatePairAndSessionSubstitutionAreRejected() {
        val pairing = ManagedSessionPairing<Capability>(GestureLeaseState { 0L }, 100, 200)
        val lifetime = Capability()
        val session = Capability()
        pairing.claimOwner(300, lifetime)
        pairing.completeRegistration(300, lifetime)
        pairing.claimSession(300, lifetime, session)

        assertThat(pairing.claimSession(300, lifetime, session)).isEqualTo(ManagedSessionPairing.Result.REJECTED)
        assertThat(pairing.completePair(300, lifetime, Capability())).isEqualTo(ManagedSessionPairing.Result.REJECTED)
        assertThat(pairing.completePair(300, lifetime, session)).isEqualTo(ManagedSessionPairing.Result.ACCEPTED)
        assertThat(pairing.completePair(300, lifetime, session)).isEqualTo(ManagedSessionPairing.Result.REJECTED)
        assertThat(pairing.claimSession(300, lifetime, Capability())).isEqualTo(ManagedSessionPairing.Result.REJECTED)
        assertThat(pairing.isPaired(300, lifetime, Capability())).isFalse()
    }

    @Test
    fun leaseCloseBeforePairIsAuthoritativeWithoutSeparatePairingClose() {
        val lease = GestureLeaseState { 0L }
        val pairing = ManagedSessionPairing<Capability>(lease, 100, 200)
        val lifetime = Capability()
        pairing.claimOwner(300, lifetime)
        pairing.completeRegistration(300, lifetime)
        lease.close(GestureLeaseState.CloseReason.RELEASED)

        assertThat(pairing.claimSession(300, lifetime, Capability())).isEqualTo(ManagedSessionPairing.Result.TERMINAL)
        assertThat(pairing.isRegistered(300, lifetime)).isFalse()
    }

    @Test
    fun closeDuringPairingPreventsLateHandoff() {
        val pairing = ManagedSessionPairing<Capability>(GestureLeaseState { 0L }, 100, 200)
        val lifetime = Capability()
        val session = Capability()
        pairing.claimOwner(300, lifetime)
        pairing.completeRegistration(300, lifetime)
        pairing.claimSession(300, lifetime, session)
        pairing.close()

        assertThat(pairing.completePair(300, lifetime, session)).isEqualTo(ManagedSessionPairing.Result.TERMINAL)
        assertThat(pairing.isPaired(300, lifetime, session)).isFalse()
        assertThat(pairing.claimOwner(301, Capability())).isEqualTo(ManagedSessionPairing.Result.TERMINAL)
    }

    @Test
    fun expiryAfterPairInvalidatesAllSuccessObservations() {
        val now = AtomicLong(0L)
        val pairing = ManagedSessionPairing<Capability>(GestureLeaseState(now::get), 100, 200)
        val lifetime = Capability()
        val session = Capability()
        pairing.claimOwner(300, lifetime)
        pairing.completeRegistration(300, lifetime)
        pairing.claimSession(300, lifetime, session)
        pairing.completePair(300, lifetime, session)
        now.set(3_000L)

        assertThat(pairing.isPaired(300, lifetime, session)).isFalse()
        assertThat(pairing.isRegistered(300, lifetime)).isFalse()
    }

    @Test
    fun concurrentRegistrationClaimsHaveOneWinner() {
        val pairing = ManagedSessionPairing<Capability>(GestureLeaseState { 0L }, 100, 200)
        val start = CyclicBarrier(2)
        val executor = Executors.newFixedThreadPool(2)
        try {
            val results = listOf(300, 301).map { pid ->
                executor.submit<ManagedSessionPairing.Result> {
                    start.await(5, TimeUnit.SECONDS)
                    pairing.claimOwner(pid, Capability())
                }
            }.map { it.get(10, TimeUnit.SECONDS) }
            assertThat(results.count { it == ManagedSessionPairing.Result.ACCEPTED }).isEqualTo(1)
            assertThat(results.count { it == ManagedSessionPairing.Result.REJECTED }).isEqualTo(1)
        } finally {
            executor.shutdownNow()
        }
    }

    @Test
    fun concurrentCloseBeforePairCompletionDeterministicallyRejectsReply() {
        val pairing = ManagedSessionPairing<Capability>(GestureLeaseState { 0L }, 100, 200)
        val lifetime = Capability()
        val session = Capability()
        pairing.claimOwner(300, lifetime)
        pairing.completeRegistration(300, lifetime)
        val claimed = CountDownLatch(1)
        val closed = CountDownLatch(1)
        val executor = Executors.newFixedThreadPool(2)
        try {
            val pairer = executor.submit<ManagedSessionPairing.Result> {
                check(pairing.claimSession(300, lifetime, session) == ManagedSessionPairing.Result.ACCEPTED)
                claimed.countDown()
                check(closed.await(5, TimeUnit.SECONDS))
                pairing.completePair(300, lifetime, session)
            }
            val closer = executor.submit {
                check(claimed.await(5, TimeUnit.SECONDS))
                pairing.close()
                closed.countDown()
            }
            closer.get(10, TimeUnit.SECONDS)
            assertThat(pairer.get(10, TimeUnit.SECONDS)).isEqualTo(ManagedSessionPairing.Result.TERMINAL)
            assertThat(pairing.isPaired(300, lifetime, session)).isFalse()
        } finally {
            executor.shutdownNow()
        }
    }
}
