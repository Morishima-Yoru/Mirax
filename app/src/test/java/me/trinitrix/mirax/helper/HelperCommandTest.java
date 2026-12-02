package me.trinitrix.mirax.helper;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.IntUnaryOperator;
import org.junit.Test;

/** Validates helper command framing before privileged execution. */
public class HelperCommandTest {
    /** Root and shell do not depend on a working package lookup. */
    @Test
    public void privilegedPeers_skipPackageLookup() {
        IntUnaryOperator unavailable = uid -> {
            throw new AssertionError("Privileged peer must not query packages");
        };
        assertTrue(Helper.isAuthorizedPeer(0, unavailable));
        assertTrue(Helper.isAuthorizedPeer(2000, unavailable));
    }

    /** The exact installed Mirax UID preserves the platform's existing shared-UID trust model. */
    @Test
    public void exactMiraxUid_isAuthorized() {
        assertTrue(Helper.isAuthorizedPeer(10289, uid -> 10289));
    }

    /** An unrelated UID or missing installation cannot authorize a caller. */
    @Test
    public void unrelatedOrMissingMiraxUid_isDenied() {
        assertFalse(Helper.isAuthorizedPeer(10291, uid -> 10289));
        assertFalse(Helper.isAuthorizedPeer(10289, uid -> -1));
        assertFalse(Helper.isAuthorizedPeer(1000, uid -> {
            throw new AssertionError("Non-application system UID must not query packages");
        }));
    }

    /** A secondary user's full kernel UID, not only its appId, selects the package lookup. */
    @Test
    public void secondaryUser_passesFullPeerUidToLookup() {
        AtomicInteger queriedUid = new AtomicInteger(-1);
        assertTrue(Helper.isAuthorizedPeer(1_010_289, uid -> {
            queriedUid.set(uid);
            return 1_010_289;
        }));
        assertEquals(1_010_289, queriedUid.get());
        assertFalse(Helper.isAuthorizedPeer(1_010_289, uid -> 10289));
        assertFalse(Helper.isAuthorizedPeer(10289, uid -> 1_010_289));
    }

    /** A public package-manager failure cannot open the privileged command dispatcher. */
    @Test
    public void packageLookupFailure_isDenied() {
        assertFalse(Helper.isAuthorizedPeer(10289, uid -> {
            throw new IllegalStateException("package manager unavailable");
        }));
    }

    /** A recycled or temporarily uninstalled identity must be checked again on the next connection. */
    @Test
    public void changedPackageOwnership_doesNotReuseAuthorization() {
        AtomicInteger installedUid = new AtomicInteger(10289);
        AtomicInteger lookups = new AtomicInteger();
        IntUnaryOperator lookup = uid -> {
            lookups.incrementAndGet();
            return installedUid.get();
        };
        assertTrue(Helper.isAuthorizedPeer(10289, lookup));
        installedUid.set(10315);
        assertFalse(Helper.isAuthorizedPeer(10289, lookup));
        installedUid.set(-1);
        assertFalse(Helper.isAuthorizedPeer(10289, lookup));
        installedUid.set(10289);
        assertTrue(Helper.isAuthorizedPeer(10289, lookup));
        assertEquals(4, lookups.get());
    }

    /** A legitimate new Mirax UID is accepted without retaining the previous numeric UID. */
    @Test
    public void reinstalledMirax_usesCurrentUid() {
        AtomicInteger installedUid = new AtomicInteger(10289);
        IntUnaryOperator lookup = uid -> installedUid.get();
        assertTrue(Helper.isAuthorizedPeer(10289, lookup));
        installedUid.set(10315);
        assertFalse(Helper.isAuthorizedPeer(10289, lookup));
        assertTrue(Helper.isAuthorizedPeer(10315, lookup));
    }

    /** Accepts a complete command frame. */
    @Test
    public void completeCommand_isAccepted() throws Exception {
        assertEquals("UID", Helper.readCommand(bytes("UID\n")));
    }

    /** The exact no-argument command reaches only the fixed launcher. */
    @Test
    public void showProjection_withoutArgumentsLaunchesAndAcknowledges() throws Exception {
        ByteArrayOutputStream response = new ByteArrayOutputStream();
        AtomicInteger launches = new AtomicInteger();
        Helper.handleCommand(Helper.readCommand(bytes("SHOW_PROJECTION\n")), response,
                launches::incrementAndGet);
        assertEquals(1, launches.get());
        assertEquals("OK\n", response.toString(StandardCharsets.UTF_8));
    }

    /** Prefixes, whitespace, targets, flags, and shell syntax cannot broaden the command. */
    @Test
    public void showProjection_withArgumentsOrDifferentSpellingIsRejected() throws Exception {
        AtomicInteger launches = new AtomicInteger();
        for (String command : new String[] {
                "show_projection", "SHOW_PROJECTION_EXTRA", " SHOW_PROJECTION",
                "SHOW_PROJECTION ", "SHOW_PROJECTION\t",
                "SHOW_PROJECTION me.trinitrix.mirax/.PictureActivity",
                "SHOW_PROJECTION me.trinitrix.mirax/.ui.projection.PictureActivity",
                "SHOW_PROJECTION\tother.package/.Activity",
                "SHOW_PROJECTION --user 0", "SHOW_PROJECTION -f 0",
                "SHOW_PROJECTION; id",
        }) {
            ByteArrayOutputStream response = new ByteArrayOutputStream();
            Helper.handleCommand(command, response, launches::incrementAndGet);
            assertEquals(command, "ERR unknown\n", response.toString(StandardCharsets.UTF_8));
        }
        assertEquals(0, launches.get());
    }

    /** Failed launches must not send the success acknowledgement. */
    @Test
    public void showProjection_launchFailureDoesNotAcknowledge() {
        ByteArrayOutputStream response = new ByteArrayOutputStream();
        assertThrows(IllegalStateException.class, () -> Helper.handleCommand(
                "SHOW_PROJECTION", response, () -> {
                    throw new IllegalStateException("am start failed");
                }));
        assertEquals(0, response.size());
    }

    /** The command never routes to a private activity or accepts an arbitrary user or intent. */
    @Test
    public void projectionLaunchCommand_hasFixedTargetCurrentUserAndFlags() {
        assertArrayEquals(new String[] {
                "/system/bin/am", "start", "--user", "current",
                "-n", "me.trinitrix.mirax/.ui.home.MainActivity", "-f", "0x30020000",
        }, Helper.projectionLaunchCommand());
    }

    /** A disconnected client must not execute its unfinished command. */
    @Test
    public void incompleteCommand_isRejected() throws Exception {
        assertThrows(IOException.class, () -> Helper.readCommand(bytes("STOP")));
        assertEquals("UID", Helper.readCommand(bytes("UID\n")));
    }

    /** Oversized input must not monopolize the privileged helper. */
    @Test
    public void oversizedCommand_isRejected() {
        assertThrows(IOException.class, () -> Helper.readCommand(bytes("x".repeat(4097) + "\n")));
    }

    /** A full worker pool rejects extra clients instead of queueing them. */
    @Test(timeout = 9000)
    public void fullPool_rejectsExtraClient() throws Exception {
        CountDownLatch release = new CountDownLatch(1);
        CountDownLatch entered = new CountDownLatch(Helper.MAX_CLIENTS);
        for (int index = 0; index < Helper.MAX_CLIENTS; index++) {
            assertTrue(Helper.offerClient(() -> {
                entered.countDown();
                try {
                    assertTrue(release.await(8, TimeUnit.SECONDS));
                } catch (InterruptedException err) {
                    Thread.currentThread().interrupt();
                }
            }));
        }
        assertTrue(entered.await(8, TimeUnit.SECONDS));
        assertFalse(Helper.offerClient(() -> {
        }));
        release.countDown();
    }

    /** Valid A and B spawns return OK and forward exact arguments to the launcher. */
    @Test
    public void gestureSpawn_validSlotsDispatchExactly() throws Exception {
        RecordingLauncher launcher = new RecordingLauncher();
        Helper.GestureLeaseRegistry registry = new Helper.GestureLeaseRegistry(launcher);
        String nonceA = "0123456789abcdef0123456789abcdef";
        String nonceB = "abcdef0123456789abcdef0123456789";

        assertEquals("OK\n", dispatch("SPAWN_GESTURE_LEASE\tA\ttag.a-1\t" + nonceA, registry));
        assertEquals("OK\n", dispatch("SPAWN_GESTURE_LEASE\tB\ttag_b.2\t" + nonceB, registry));

        assertEquals(List.of("A", "B"), launcher.slots);
        assertEquals(List.of("tag.a-1", "tag_b.2"), launcher.tags);
        assertEquals(List.of(nonceA, nonceB), launcher.nonces);
        registry.killAll();
    }

    /** Invalid slot, tag, nonce, or field count is rejected without launching. */
    @Test
    public void gestureSpawn_invalidInputIsRejected() throws Exception {
        RecordingLauncher launcher = new RecordingLauncher();
        Helper.GestureLeaseRegistry registry = new Helper.GestureLeaseRegistry(launcher);
        String nonce = "0123456789abcdef0123456789abcdef";
        String longTag = "t".repeat(81);
        String[] commands = {
                "SPAWN_GESTURE_LEASE\tC\ttag1\t" + nonce,
                "SPAWN_GESTURE_LEASE\ta\ttag1\t" + nonce,
                "SPAWN_GESTURE_LEASE\t\ttag1\t" + nonce,
                "SPAWN_GESTURE_LEASE\tA\tbad tag\t" + nonce,
                "SPAWN_GESTURE_LEASE\tA\tbad/tag\t" + nonce,
                "SPAWN_GESTURE_LEASE\tA\t\t" + nonce,
                "SPAWN_GESTURE_LEASE\tA\t" + longTag + "\t" + nonce,
                "SPAWN_GESTURE_LEASE\tA\ttag1\t0123456789ABCDEF0123456789abcdef",
                "SPAWN_GESTURE_LEASE\tA\ttag1\t0123456789abcdef",
                "SPAWN_GESTURE_LEASE\tA\ttag1\t0123456789abcdef0123456789abcdeg",
                "SPAWN_GESTURE_LEASE\tA\ttag1\t",
                "SPAWN_GESTURE_LEASE\tA\ttag1",
                "SPAWN_GESTURE_LEASE\tA\ttag1\t" + nonce + "\textra",
                "SPAWN_GESTURE_LEASE",
        };
        for (String command : commands) {
            assertEquals(command, "ERR invalid gesture spawn\n", dispatch(command, registry));
        }
        assertTrue(launcher.slots.isEmpty());
    }

    /** Duplicate live tags are rejected and the cap is enforced until a child exits. */
    @Test
    public void gestureSpawn_duplicateAndCapAreEnforced() {
        List<FakeProcess> children = new ArrayList<>();
        RecordingLauncher launcher = new RecordingLauncher(children);
        Helper.GestureLeaseRegistry registry = new Helper.GestureLeaseRegistry(launcher);
        String nonce = "0123456789abcdef0123456789abcdef";
        assertEquals(4, Helper.GestureLeaseRegistry.MAX_GESTURE_CHILDREN);

        assertEquals("OK", registry.spawn("A", "tag1", nonce));
        assertEquals("ERR duplicate gesture tag", registry.spawn("B", "tag1", nonce));
        assertEquals("OK", registry.spawn("A", "tag2", nonce));
        assertEquals("OK", registry.spawn("A", "tag3", nonce));
        assertEquals("OK", registry.spawn("A", "tag4", nonce));
        assertEquals("ERR gesture limit", registry.spawn("A", "tag5", nonce));

        children.get(0).alive = false;
        assertEquals("OK", registry.spawn("A", "tag5", nonce));
        registry.killAll();
    }

    /** Kill removes only the targeted child and stays idempotent for unknown tags. */
    @Test
    public void gestureKill_targetsOnlyRequestedChild() throws Exception {
        List<FakeProcess> children = new ArrayList<>();
        RecordingLauncher launcher = new RecordingLauncher(children);
        Helper.GestureLeaseRegistry registry = new Helper.GestureLeaseRegistry(launcher);
        String nonce = "0123456789abcdef0123456789abcdef";
        assertEquals("OK", registry.spawn("A", "tag1", nonce));
        assertEquals("OK", registry.spawn("A", "tag2", nonce));

        assertEquals("OK\n", dispatch("KILL_GESTURE_LEASE\ttag1", registry));
        assertEquals(1, children.get(0).destroyed);
        assertEquals(0, children.get(1).destroyed);
        assertEquals("OK\n", dispatch("KILL_GESTURE_LEASE\ttag1", registry));
        assertEquals("OK\n", dispatch("KILL_GESTURE_LEASE\tunknown-tag", registry));
        assertEquals("ERR invalid gesture tag\n", dispatch("KILL_GESTURE_LEASE\tbad/tag", registry));
        assertEquals(1, children.get(0).destroyed);
        registry.killAll();
    }

    /** Malformed kill frames are rejected without touching tracked children. */
    @Test
    public void gestureKill_malformedFrameIsRejected() throws Exception {
        List<FakeProcess> children = new ArrayList<>();
        RecordingLauncher launcher = new RecordingLauncher(children);
        Helper.GestureLeaseRegistry registry = new Helper.GestureLeaseRegistry(launcher);
        String nonce = "0123456789abcdef0123456789abcdef";
        assertEquals("OK", registry.spawn("A", "tag1", nonce));

        assertEquals("ERR invalid gesture tag\n", dispatch("KILL_GESTURE_LEASE", registry));
        assertEquals("ERR invalid gesture tag\n",
                dispatch("KILL_GESTURE_LEASE\ttag1\textra", registry));
        assertEquals("ERR invalid gesture tag\n", dispatch("KILL_GESTURE_LEASE\t", registry));
        assertEquals(0, children.get(0).destroyed);
        registry.killAll();
    }

    /** KillAll destroys every tracked child exactly once. */
    @Test
    public void gestureKillAll_killsEveryChild() {
        List<FakeProcess> children = new ArrayList<>();
        RecordingLauncher launcher = new RecordingLauncher(children);
        Helper.GestureLeaseRegistry registry = new Helper.GestureLeaseRegistry(launcher);
        String nonce = "0123456789abcdef0123456789abcdef";
        assertEquals("OK", registry.spawn("A", "tag1", nonce));
        assertEquals("OK", registry.spawn("B", "tag2", nonce));

        registry.killAll();
        assertEquals(1, children.get(0).destroyed);
        assertEquals(1, children.get(1).destroyed);
        registry.killAll();
        assertEquals(1, children.get(0).destroyed);
        assertEquals(1, children.get(1).destroyed);
    }

    /** Production argv carries classpath, nice name, and main class, but never the nonce. */
    @Test
    public void gestureSpawnCommand_hidesNonceAndNamesSlot() {
        String nonce = "0123456789abcdef0123456789abcdef";
        String[] commandA = Helper.GestureLeaseRegistry.buildGestureSpawnCommand("A", "/data/app/x.apk");
        assertArrayEquals(new String[] {
                "app_process",
                "-Djava.class.path=/data/app/x.apk",
                "/system/bin",
                "--nice-name=me.trinitrix.mirax:gesture_lease_a",
                "me.trinitrix.mirax.gesture.GestureLeaseSpawner",
        }, commandA);
        String[] commandB = Helper.GestureLeaseRegistry.buildGestureSpawnCommand("B", "/data/app/x.apk");
        assertEquals("--nice-name=me.trinitrix.mirax:gesture_lease_b", commandB[3]);
        assertEquals("me.trinitrix.mirax.gesture.GestureLeaseSpawner", commandB[4]);
        for (String[] command : new String[][] {commandA, commandB}) {
            for (String token : command) {
                assertFalse(token.contains(nonce));
            }
        }
    }

    private static String dispatch(String line, Helper.GestureLeaseRegistry registry) throws Exception {
        ByteArrayOutputStream response = new ByteArrayOutputStream();
        Helper.handleCommand(line, response, () -> {
            throw new AssertionError("Gesture command must not launch projection");
        }, registry);
        return response.toString(StandardCharsets.UTF_8);
    }

    private static ByteArrayInputStream bytes(String text) {
        return new ByteArrayInputStream(text.getBytes(StandardCharsets.UTF_8));
    }

    /** Records spawn arguments and returns controllable fake child processes. */
    private static final class RecordingLauncher
            implements Helper.GestureLeaseRegistry.GestureChildLauncher {
        private final List<String> slots = new ArrayList<>();
        private final List<String> tags = new ArrayList<>();
        private final List<String> nonces = new ArrayList<>();
        private final List<FakeProcess> children;

        private RecordingLauncher() {
            this(new ArrayList<>());
        }

        private RecordingLauncher(List<FakeProcess> children) {
            this.children = children;
        }

        @Override
        public Process launch(String slot, String tag, String nonce) {
            slots.add(slot);
            tags.add(tag);
            nonces.add(nonce);
            FakeProcess child = new FakeProcess();
            children.add(child);
            return child;
        }
    }

    /** Minimal controllable Process stub with toggleable liveness. */
    private static final class FakeProcess extends Process {
        private volatile boolean alive = true;
        private int destroyed;

        @Override
        public OutputStream getOutputStream() {
            return new ByteArrayOutputStream();
        }

        @Override
        public InputStream getInputStream() {
            return new ByteArrayInputStream(new byte[0]);
        }

        @Override
        public InputStream getErrorStream() {
            return new ByteArrayInputStream(new byte[0]);
        }

        @Override
        public synchronized int waitFor() throws InterruptedException {
            while (alive) {
                wait(50);
            }
            return 0;
        }

        @Override
        public int exitValue() {
            if (alive) {
                throw new IllegalThreadStateException("still alive");
            }
            return 0;
        }

        @Override
        public synchronized void destroy() {
            destroyed++;
            alive = false;
            notifyAll();
        }

        @Override
        public synchronized Process destroyForcibly() {
            destroyed++;
            alive = false;
            notifyAll();
            return this;
        }

        @Override
        public boolean isAlive() {
            return alive;
        }
    }
}
