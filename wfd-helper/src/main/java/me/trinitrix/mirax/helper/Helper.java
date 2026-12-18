package me.trinitrix.mirax.helper;

import android.content.Context;
import android.content.pm.LauncherApps;
import android.content.pm.PackageManager;
import android.net.LocalServerSocket;
import android.net.LocalSocket;
import android.os.Looper;
import android.os.UserHandle;
import android.util.Log;
import me.trinitrix.mirax.shell.ShellContext;
import me.trinitrix.mirax.wfd.PrimarySinkBeacon;
import java.io.ByteArrayOutputStream;
import java.io.Closeable;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.ServerSocket;
import java.nio.channels.ServerSocketChannel;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.IntUnaryOperator;
import java.util.function.Supplier;

/**
 * Privileged helper process for WFD, wm-size, and fixed activity launch commands.
 * Root serves the abstract Unix socket; shell accepts wake nonces for Binder commands.
 *
 * Typical start on a rooted device (from Mirax via {@code su}):
 * {@code CLASSPATH=<installed-apk> app_process /system/bin me.trinitrix.mirax.helper.Helper}
 * An optional first argument is a Wi-Fi Direct name to advertise immediately.
 */
public final class Helper {
    public static final String SOCKET_NAME = "mirax-helper";
    public static final int COMMAND_TIMEOUT_MS = 5000;
    public static final int MAX_COMMAND_BYTES = 4096;
    private static final String TAG = "MiraxHelper";
    private static final String MIRAX_PACKAGE = "me.trinitrix.mirax";
    private static final ScheduledExecutorService TIMEOUTS = Executors.newSingleThreadScheduledExecutor(
            task -> {
                Thread thread = new Thread(task, "mirax-helper-timeouts");
                thread.setDaemon(true);
                return thread;
            });

    /** Maximum concurrent clients; the ninth connection is rejected instead of queued. */
    static final int MAX_CLIENTS = 8;
    /** Cap for subprocess output; keeps a rogue child from growing the helper heap. */
    static final int PROCESS_OUTPUT_LIMIT_BYTES = 8 * 1024;
    /** Bounded wait for one privileged subprocess before the child is killed. */
    static final int PROCESS_TIMEOUT_MS = 3000;
    /** Bounded wait for a killed child to be reaped before returning. */
    static final int PROCESS_KILL_WAIT_MS = 500;
    /** Poll step while waiting for staged pipe bytes or child exit. */
    static final int PROCESS_POLL_MS = 20;
    /** Client worker threads; SynchronousQueue gives zero queueing and fast reject. */
    private static final AtomicInteger CLIENT_SEQUENCE = new AtomicInteger(0);
    private static final ThreadPoolExecutor CLIENTS = new ThreadPoolExecutor(
            MAX_CLIENTS,
            MAX_CLIENTS,
            60L,
            TimeUnit.SECONDS,
            new SynchronousQueue<>(),
            task -> {
                Thread thread = new Thread(task,
                        "mirax-helper-client-" + CLIENT_SEQUENCE.incrementAndGet());
                thread.setDaemon(true);
                return thread;
            });
    private static final AtomicBoolean RUNNING = new AtomicBoolean(true);
    private static PrimarySinkBeacon beacon;
    private static final GestureLeaseRegistry GESTURE_REGISTRY = new GestureLeaseRegistry();

    private Helper() {}

    public static void main(String[] args) {
        int uid = android.os.Process.myUid();
        Log.i(TAG, "starting uid=" + uid);
        if (!HelperCommandChannel.isPublisherUid(uid)) {
            Log.e(TAG, "helper requires UID 0 or 2000");
            return;
        }
        try {
            Looper.prepareMainLooper();
        } catch (Exception ignored) {
        }
        final Context context;
        try {
            context = ShellContext.create();
        } catch (Throwable err) {
            Log.e(TAG, "shell context init failed", err);
            return;
        }
        beacon = new PrimarySinkBeacon(Looper.getMainLooper());
        // Context is ready before authorization; UID probes still precede WFD initialization.
        final Closeable listener;
        try {
            if (uid == 0) {
                LocalServerSocket server = new LocalServerSocket(SOCKET_NAME);
                listener = server;
                startAccept(server, server::accept, client -> handleAccepted(client, context), SOCKET_NAME);
            } else {
                ServerSocketChannel channel = ServerSocketChannel.open();
                try {
                    channel.bind(HelperCommandChannel.WAKE_ADDRESS, MAX_CLIENTS);
                } catch (IOException err) {
                    channel.close();
                    throw err;
                }
                ServerSocket server = channel.socket();
                listener = server;
                startAccept(server, server::accept, client -> HelperCommandChannel.handleWake(client, context),
                        HelperCommandChannel.WAKE_ADDRESS.toString());
            }
        } catch (IOException err) {
            Log.e(TAG, "bind helper listener failed", err);
            return;
        }

        if (!beacon.initialize(context)) {
            Log.e(TAG, "WFD beacon init failed");
            RUNNING.set(false);
            try {
                listener.close();
            } catch (IOException err) {
                Log.w(TAG, "close helper listener after beacon init failure failed", err);
            }
            return;
        }
        if (args != null && args.length > 0 && args[0] != null && !args[0].isEmpty()) {
            Log.i(TAG, "advertise from argument \"" + args[0] + "\"");
            beacon.startAdvertising(args[0]);
        }
        Looper.loop();
    }

    @FunctionalInterface
    private interface AcceptClient<C> {
        C accept() throws IOException;
    }

    private static <C extends Closeable> void startAccept(Closeable server, AcceptClient<C> accept,
            Consumer<C> handle, String address) {
        Thread thread = new Thread(() -> serve(server, accept, handle), "mirax-helper-socket");
        thread.setDaemon(true);
        thread.start();
        Log.i(TAG, "listening on " + address);
    }

    /**
     * Accepts client connections and hands each one to a bounded worker pool.
     *
     * <p>The accept thread never runs commands itself, so one slow or partial
     * client cannot starve later clients (for example the UID probe). At most
     * {@link #MAX_CLIENTS} clients run concurrently; extra connections are
     * closed immediately. Beacon calls stay on worker threads and remain safe
     * because {@link PrimarySinkBeacon} posts every mutation to its looper and
     * only shares volatile reads.
     *
     * @param server bound listener
     * @param accept blocking accept operation for the listener
     * @param handle worker operation for each accepted client
     */
    private static <C extends Closeable> void serve(Closeable server, AcceptClient<C> accept,
            Consumer<C> handle) {
        try (server) {
            while (RUNNING.get()) {
                C accepted;
                try {
                    accepted = accept.accept();
                } catch (IOException err) {
                    if (RUNNING.get()) Log.w(TAG, "accept failed", err);
                    continue;
                }
                if (!offerClient(() -> handle.accept(accepted))) {
                    try {
                        accepted.close();
                    } catch (IOException closeErr) {
                        Log.w(TAG, "closing rejected client failed", closeErr);
                    }
                }
            }
        } catch (Exception err) {
            Log.e(TAG, "server failed", err);
        } finally {
            shutdownExecutors();
        }
    }

    /**
     * Offers a task to the bounded client pool without queueing.
     *
     * @param task client work to run
     * @return true when the pool accepted the task, false when all workers are busy
     */
    static boolean offerClient(Runnable task) {
        try {
            CLIENTS.execute(task);
            return true;
        } catch (RejectedExecutionException err) {
            Log.w(TAG, "client rejected: pool full", err);
            return false;
        }
    }

    /**
     * Handles one accepted client under its own socket timeout and deadline.
     *
     * <p>The per-client watchdog closes a stuck connection after
     * {@link #COMMAND_TIMEOUT_MS}; workers are daemon threads owned by this process.
     *
     * @param client accepted client socket, always closed here
     * @param context initialized shell-attributed Context for public package lookup
     */
    static void handleAccepted(LocalSocket client, Context context) {
        try (LocalSocket owned = client) {
            owned.setSoTimeout(COMMAND_TIMEOUT_MS);
            ScheduledFuture<?> deadline = closeOnTimeout(owned);
            try {
                int peerUid = owned.getPeerCredentials().getUid();
                if (!isAuthorizedPeer(peerUid,
                        uid -> installedMiraxUid(context, uid))) {
                    Log.w(TAG, "rejecting unauthorized peer uid=" + peerUid);
                    return;
                }
                handleClient(owned);
            } finally {
                deadline.cancel(false);
            }
        } catch (Exception err) {
            Log.w(TAG, "client exchange failed", err);
        }
    }

    /**
     * Closes a stalled connection even if a worker is blocked in framework I/O.
     * @param client owned connection
     * @return watchdog to cancel when the exchange ends
     */
    static ScheduledFuture<?> closeOnTimeout(Closeable client) {
        return TIMEOUTS.schedule(() -> {
            try {
                client.close();
            } catch (IOException err) {
                Log.w(TAG, "closing timed-out client failed", err);
            }
        }, COMMAND_TIMEOUT_MS, TimeUnit.MILLISECONDS);
    }

    /**
     * Shuts down helper executors after the accept loop ends.
     *
     * <p>Runs at most once per process: the accept loop only ends on socket
     * close or process stop, and all workers are daemon threads, so shutdown
     * never blocks device operation.
     */
    static void shutdownExecutors() {
        CLIENTS.shutdown();
        TIMEOUTS.shutdown();
    }

    /**
     * Check privileged clients or the Mirax UID installed for the kernel peer's Android user.
     * @param peerUid kernel-reported caller UID
     * @param miraxUidLookup public package lookup, invoked for each application connection
     * @return whether the peer may issue a helper command
     */
    static boolean isAuthorizedPeer(int peerUid, IntUnaryOperator miraxUidLookup) {
        if (peerUid == 0 || peerUid == 2000) return true;
        if (peerUid < android.os.Process.FIRST_APPLICATION_UID) return false;
        try {
            return peerUid == miraxUidLookup.applyAsInt(peerUid);
        } catch (RuntimeException err) {
            Log.w(TAG, "cannot resolve authorized peer uid=" + peerUid, err);
            return false;
        }
    }

    /**
     * Resolve the current Mirax installation for the peer's Android user through public SDK APIs.
     * @param context initialized shell-attributed Context
     * @param peerUid full kernel-reported caller UID
     * @return installed Mirax UID, or -1 if the package or query service is unavailable
     */
    static int installedMiraxUid(Context context, int peerUid) {
        LauncherApps launcher = context.getSystemService(LauncherApps.class);
        if (launcher == null) {
            Log.w(TAG, "launcher query service unavailable");
            return -1;
        }
        try {
            // Android 14 getPackagesForUid can retain a missing-package result across install-existing.
            return launcher.getApplicationInfo(MIRAX_PACKAGE, 0,
                    UserHandle.getUserHandleForUid(peerUid)).uid;
        } catch (PackageManager.NameNotFoundException err) {
            Log.w(TAG, "Mirax package unavailable for peer uid=" + peerUid, err);
            return -1;
        }
    }

    /**
     * Reads one complete command frame, rejecting EOF before a newline.
     *
     * @param input client stream
     * @return decoded command
     * @throws IOException on incomplete or oversized input
     */
    static String readCommand(InputStream input) throws IOException {
        ByteArrayOutputStream frame = new ByteArrayOutputStream();
        int value;
        while ((value = input.read()) != -1) {
            if (value == '\n') {
                String line = frame.toString(StandardCharsets.UTF_8);
                if (line.endsWith("\r")) line = line.substring(0, line.length() - 1);
                if (line.isEmpty()) throw new IOException("empty helper command");
                return line;
            }
            if (frame.size() >= MAX_COMMAND_BYTES) throw new IOException("helper command too long");
            frame.write(value);
        }
        throw new IOException("incomplete helper command");
    }

    private static void handleClient(LocalSocket client) throws Exception {
        handleCommand(readCommand(client.getInputStream()), client.getOutputStream(),
                Helper::bringProjectionToFront);
    }

    /**
     * Dispatches one authorized frame; projection launch accepts no target or arguments.
     *
     * @param line complete command frame without the newline
     * @param out response stream
     * @param showProjection fixed no-argument launcher
     * @throws Exception when command execution or response writing fails
     */
    static void handleCommand(String line, OutputStream out, Runnable showProjection) throws Exception {
        handleCommand(line, out, showProjection, GESTURE_REGISTRY);
    }

    /**
     * Dispatches one authorized frame with an injectable gesture registry for unit tests.
     *
     * @param line complete command frame without the newline
     * @param out response stream
     * @param showProjection fixed no-argument launcher
     * @param gestures gesture lease registry for spawn and kill commands
     * @throws Exception when command execution or response writing fails
     */
    static void handleCommand(String line, OutputStream out, Runnable showProjection,
            GestureLeaseRegistry gestures) throws Exception {
        if (line.equals("SPAWN_GESTURE_LEASE") || line.startsWith("SPAWN_GESTURE_LEASE\t")) {
            String[] fields = line.split("\t", -1);
            if (fields.length != 4) {
                writeLine(out, "ERR invalid gesture spawn");
                return;
            }
            writeLine(out, gestures.spawn(fields[1], fields[2], fields[3]));
            return;
        }
        if (line.equals("KILL_GESTURE_LEASE") || line.startsWith("KILL_GESTURE_LEASE\t")) {
            String[] fields = line.split("\t", -1);
            if (fields.length != 2) {
                writeLine(out, "ERR invalid gesture tag");
                return;
            }
            writeLine(out, gestures.kill(fields[1]));
            return;
        }
        if ("UID".equals(line)) {
            writeLine(out, Integer.toString(android.os.Process.myUid()));
            return;
        }
        if ("STOP".equals(line)) {
            stopProcess();
            writeLine(out, "OK");
            return;
        }
        if ("SHOW_PROJECTION".equals(line)) {
            showProjection.run();
            writeLine(out, "OK");
            return;
        }
        if (line.startsWith("WM_SIZE")) {
            String displayId = line.substring("WM_SIZE".length()).trim();
            writeLine(out, wmSize(displayId.isEmpty() ? -1 : Integer.parseInt(displayId)));
            return;
        }
        if ("GROUP".equals(line)) {
            writeLine(out, beacon.groupState());
            return;
        }
        String groupV2 = groupV2Response(line, () -> beacon.groupSnapshotV2(),
                epoch -> beacon.endSessionIfEpoch(epoch));
        if (groupV2 != null) {
            writeLine(out, groupV2);
            return;
        }
        if ("LISTENING".equals(line)) {
            writeLine(out, beacon.isListening() ? "YES" : "NO");
            return;
        }
        if ("FORGET_PAIRINGS".equals(line)) {
            beacon.forgetAllPairings();
            writeLine(out, "OK");
            return;
        }
        if ("PAIRING_STATE".equals(line)) {
            writeLine(out, beacon.getPairingState().name());
            return;
        }
        if ("END".equals(line)) {
            beacon.endSession();
            writeLine(out, "OK");
            return;
        }
        if ("STOP_ADVERTISE".equals(line)) {
            CountDownLatch stopped = new CountDownLatch(1);
            beacon.stopAdvertising(stopped::countDown);
            writeLine(out, stopped.await(COMMAND_TIMEOUT_MS - 500, TimeUnit.MILLISECONDS)
                    ? "OK" : "ERR stop timed out");
            return;
        }
        if (line.startsWith("ADVERTISE\t") || line.startsWith("ADVERTISE ")) {
            String payload = line.startsWith("ADVERTISE\t")
                    ? line.substring("ADVERTISE\t".length())
                    : line.substring("ADVERTISE ".length());
            int tab = payload.indexOf('\t');
            String name;
            String modes;
            if (tab >= 0) {
                name = payload.substring(0, tab);
                modes = payload.substring(tab + 1);
            } else {
                name = payload;
                modes = "";
            }
            Log.i(TAG, "advertise name=\"" + name + "\" modes=" + modes);
            beacon.startAdvertising(name);
            writeLine(out, "OK");
            return;
        }
        writeLine(out, "ERR unknown");
    }

    /**
     * Starts only Mirax's exported entry activity as the current privileged process.
     *
     * @throws IllegalStateException when the bounded launch fails or is interrupted
     */
    public static void bringProjectionToFront() {
        try {
            Process process = new ProcessBuilder(projectionLaunchCommand())
                    .redirectErrorStream(true).start();
            String output = readProcessOutput(process, "show projection");
            if (output.isEmpty() || process.isAlive() || process.exitValue() != 0
                    || output.contains("Error") || output.contains("Exception")) {
                throw new IOException("am start failed: " + output);
            }
            Log.i(TAG, "show projection: " + output);
        } catch (InterruptedException err) {
            Thread.currentThread().interrupt();
            Log.w(TAG, "show projection interrupted", err);
            throw new IllegalStateException("show projection interrupted", err);
        } catch (Exception err) {
            Log.w(TAG, "show projection failed", err);
            throw new IllegalStateException("show projection failed", err);
        }
    }

    /** @return fixed argv with no caller-controlled target, user, flags, or extras */
    static String[] projectionLaunchCommand() {
        return new String[] {
                "/system/bin/am", "start", "--user", "current",
                "-n", "me.trinitrix.mirax/.ui.home.MainActivity",
                // NEW_TASK | SINGLE_TOP | REORDER_TO_FRONT; ui.projection.PictureActivity remains internal.
                "-f", "0x30020000",
        };
    }

    /**
     * Process only V2 group commands; return null for the legacy dispatcher.
     *
     * @param line complete request line
     * @param snapshot current owner snapshot supplier
     * @param end queues an epoch-guarded end
     * @return response line; QUEUED confirms handler acceptance only, null means unrelated
     */
    static String groupV2Response(String line, Supplier<String> snapshot, Function<String, Boolean> end) {
        if (line.startsWith("GROUP_V2")) {
            return "GROUP_V2".equals(line) ? snapshot.get() : "ERR malformed";
        }
        if (line.startsWith("END_V2")) {
            String epoch = line.startsWith("END_V2 ") ? line.substring("END_V2 ".length()) : null;
            if (!PrimarySinkBeacon.isValidGroupEpoch(epoch)) {
                return "ERR malformed";
            }
            return end.apply(epoch) ? "QUEUED" : "ERR unavailable";
        }
        return null;
    }

    /**
     * Run the {@code wm size} query as the current (shell) process.
     *
     * @param displayId display to query, or a negative value for plain {@code wm size}
     * @return the command output, or an empty string on failure
     */
    public static String wmSize(int displayId) {
        try {
            ProcessBuilder builder = displayId < 0
                    ? new ProcessBuilder("wm", "size")
                    : new ProcessBuilder("wm", "size", "-d", Integer.toString(displayId));
            builder.redirectErrorStream(true);
            return readWmSize(builder.start());
        } catch (InterruptedException err) {
            Thread.currentThread().interrupt();
            Log.w(TAG, "wm size interrupted", err);
            return "";
        } catch (Exception err) {
            Log.w(TAG, "wm size failed", err);
            return "";
        }
    }

    /**
     * Reads a wm-size child using the shared bounded subprocess reader.
     *
     * @param process started wm-size process
     * @return decoded command output, or an empty string if the process does not finish
     * @throws IOException when output cannot be read
     * @throws InterruptedException when the current thread is interrupted
     */
    static String readWmSize(Process process) throws IOException, InterruptedException {
        return readProcessOutput(process, "wm size");
    }

    /**
     * Reads subprocess output with a bounded poll loop.
     *
     * <p>Never calls a blocking read: each iteration only consumes bytes
     * already reported by {@code available()}, capped at
     * {@link #PROCESS_OUTPUT_LIMIT_BYTES}. The loop ends when the child exits with
     * no bytes left, when output hits the cap, or when the deadline expires.
     * A live child on timeout is killed and yields an empty string, while an
     * exited child with a descendant-held pipe still returns staged bytes.
     * Interruption kills the child and propagates.
     *
     * @param process started subprocess with merged stderr
     * @param operation label for diagnostics
     * @return decoded command output, or an empty string if the process does not finish
     * @throws IOException when output cannot be read
     * @throws InterruptedException when the current thread is interrupted
     */
    private static String readProcessOutput(Process process, String operation)
            throws IOException, InterruptedException {
        final long deadlineNanos = System.nanoTime()
                + TimeUnit.MILLISECONDS.toNanos(PROCESS_TIMEOUT_MS);
        ByteArrayOutputStream captured = new ByteArrayOutputStream();
        byte[] chunk = new byte[1024];
        boolean timedOut = false;
        try (InputStream stdout = process.getInputStream()) {
            try {
                while (true) {
                    if (Thread.currentThread().isInterrupted()) {
                        throw new InterruptedException(operation + " read interrupted");
                    }
                    if (System.nanoTime() >= deadlineNanos) {
                        timedOut = true;
                        Log.w(TAG, operation + " timed out");
                        break;
                    }
                    int ready;
                    try {
                        ready = stdout.available();
                    } catch (IOException err) {
                        Log.w(TAG, operation + " stream closed", err);
                        break;
                    }
                    if (ready > 0) {
                        int room = PROCESS_OUTPUT_LIMIT_BYTES - captured.size();
                        if (room <= 0) {
                            break;
                        }
                        int want = Math.min(Math.min(ready, chunk.length), room);
                        int got = stdout.read(chunk, 0, want);
                        if (got < 0) {
                            break;
                        }
                        captured.write(chunk, 0, got);
                        if (captured.size() >= PROCESS_OUTPUT_LIMIT_BYTES) {
                            break;
                        }
                        continue;
                    }
                    if (!process.isAlive()) {
                        // The child is gone and no bytes are staged; a descendant
                        // may still hold the pipe, so return staged bytes instead
                        // of blocking for EOF.
                        break;
                    }
                    Thread.sleep(PROCESS_POLL_MS);
                }
            } finally {
                destroyAndWait(process);
            }
        }
        if (timedOut) {
            return "";
        }
        String text = captured.toString(StandardCharsets.UTF_8);
        int tail = text.length();
        while (tail > 0 && (text.charAt(tail - 1) == '\n' || text.charAt(tail - 1) == '\r')) {
            tail--;
        }
        return text.substring(0, tail);
    }

    /**
     * Forcibly terminates a live subprocess and waits briefly for it to be reaped.
     *
     * @param process subprocess to terminate
     */
    private static void destroyAndWait(Process process) {
        if (!process.isAlive()) {
            return;
        }
        process.destroyForcibly();
        try {
            if (!process.waitFor(PROCESS_KILL_WAIT_MS, TimeUnit.MILLISECONDS)) {
                Log.w(TAG, "subprocess still alive after forced kill");
            }
        } catch (InterruptedException err) {
            Thread.currentThread().interrupt();
        }
    }

    private static void stopProcess() {
        RUNNING.set(false);
        try {
            GESTURE_REGISTRY.killAll();
        } catch (Throwable ignored) {
        }
        try {
            beacon.stopAdvertising();
        } catch (Throwable ignored) {
        }
        Log.i(TAG, "stop requested");
        // Exit after the response flush; the client close path returns first.
        new Thread(() -> {
            try {
                Thread.sleep(50);
            } catch (InterruptedException ignored) {
            }
            System.exit(0);
        }, "mirax-helper-exit").start();
    }

    private static void writeLine(OutputStream out, String text) throws Exception {
        out.write((text + "\n").getBytes(StandardCharsets.UTF_8));
        out.flush();
    }

    /**
     * Tracks a bounded set of gesture lease child processes.
     *
     * <p>Stateless with respect to PGE protection: child termination never touches
     * the helper beacon or any armed state, and the registry only reaps zombies
     * and prunes dead entries under lock.
     */
    static final class GestureLeaseRegistry {
        /** Maximum tracked gesture children; spawn beyond this is rejected. */
        static final int MAX_GESTURE_CHILDREN = 4;
        private static final String GESTURE_MAIN_CLASS = "me.trinitrix.mirax.gesture.GestureLeaseSpawner";
        private static final int TAG_MAX_LENGTH = 80;
        private static final int NONCE_MIN_LENGTH = 32;
        private static final int NONCE_MAX_LENGTH = 64;

        /**
         * Launches one gesture lease child process.
         */
        interface GestureChildLauncher {
            /**
             * Starts a gesture lease child for the given slot.
             *
             * @param slot {@code "A"} or {@code "B"}
             * @param tag validated caller tag, never part of argv
             * @param nonce validated lease nonce, passed via stdin only
             * @return started child process
             * @throws IOException when the child cannot start
             */
            Process launch(String slot, String tag, String nonce) throws IOException;
        }

        private final GestureChildLauncher launcher;
        private final Map<String, Process> children = new HashMap<>();
        private final Set<String> reservations = new HashSet<>();

        GestureLeaseRegistry() {
            this(GestureLeaseRegistry::launchProductionChild);
        }

        GestureLeaseRegistry(GestureChildLauncher launcher) {
            this.launcher = launcher;
        }

        /**
         * Spawns one gesture lease child for the given slot and tag.
         *
         * @param slot {@code "A"} or {@code "B"}
         * @param tag caller tag, 1..80 chars of {@code [A-Za-z0-9._-]}
         * @param nonce lowercase hex lease secret, 32..64 chars, stdin only
         * @return {@code "OK"} or an {@code "ERR ..."} line
         */
        String spawn(String slot, String tag, String nonce) {
            if (!isValidSlot(slot) || !isValidTag(tag) || !isValidNonce(nonce)) {
                return "ERR invalid gesture spawn";
            }
            synchronized (this) {
                pruneLocked();
                Process existing = children.get(tag);
                if ((existing != null && existing.isAlive()) || reservations.contains(tag)) {
                    return "ERR duplicate gesture tag";
                }
                if (children.size() + reservations.size() >= MAX_GESTURE_CHILDREN) {
                    return "ERR gesture limit";
                }
                reservations.add(tag);
            }
            Process child;
            try {
                child = launcher.launch(slot, tag, nonce);
            } catch (IOException err) {
                synchronized (this) {
                    reservations.remove(tag);
                }
                Log.w(TAG, "gesture spawn failed tag=" + tag, err);
                return "ERR gesture spawn failed";
            }
            synchronized (this) {
                reservations.remove(tag);
                children.put(tag, child);
            }
            Thread reaper = new Thread(() -> {
                try {
                    child.waitFor();
                } catch (InterruptedException ignored) {
                    Thread.currentThread().interrupt();
                }
                synchronized (GestureLeaseRegistry.this) {
                    if (children.get(tag) == child) {
                        children.remove(tag);
                    }
                }
            }, "mirax-gesture-reaper-" + tag);
            reaper.setDaemon(true);
            reaper.start();
            return "OK";
        }

        /**
         * Kills only the child tracked under the given tag.
         *
         * @param tag caller tag to remove
         * @return {@code "OK"} always; unknown or dead tags are idempotent
         */
        String kill(String tag) {
            if (!isValidTag(tag)) {
                return "ERR invalid gesture tag";
            }
            Process removed;
            synchronized (this) {
                removed = children.remove(tag);
            }
            if (removed != null) {
                removed.destroyForcibly();
            }
            return "OK";
        }

        /** Kills every tracked gesture child. */
        void killAll() {
            List<Process> snapshot;
            synchronized (this) {
                snapshot = new ArrayList<>(children.values());
                children.clear();
            }
            for (Process child : snapshot) {
                try {
                    child.destroyForcibly();
                } catch (RuntimeException err) {
                    Log.w(TAG, "gesture killAll failed", err);
                }
            }
        }

        /**
         * Builds the production argv for a gesture lease child.
         *
         * @param slot {@code "A"} or {@code "B"}
         * @param classpath resolved helper classpath
         * @return fixed argv with caller nonce never included
         */
        static String[] buildGestureSpawnCommand(String slot, String classpath) {
            String niceName = "me.trinitrix.mirax:gesture_lease_" + ("A".equals(slot) ? "a" : "b");
            return new String[] {
                    "app_process",
                    "-Djava.class.path=" + classpath,
                    "/system/bin",
                    "--nice-name=" + niceName,
                    GESTURE_MAIN_CLASS,
            };
        }

        /**
         * Starts one gesture lease child for the validated slot.
         *
         * @param slot {@code "A"} or {@code "B"}
         * @param tag validated caller tag, passed via stdin only
         * @param nonce validated lease nonce, passed via stdin only
         * @return started child process
         * @throws IOException when the child cannot start or rejects the payload
         */
        private static Process launchProductionChild(String slot, String tag, String nonce)
                throws IOException {
            String classpath = System.getenv("CLASSPATH");
            if (classpath == null || classpath.isEmpty()) {
                classpath = System.getProperty("java.class.path");
            }
            if (classpath == null || classpath.isEmpty()) {
                throw new IOException("gesture spawn missing classpath");
            }
            Process child = new ProcessBuilder(buildGestureSpawnCommand(slot, classpath))
                    .redirectInput(ProcessBuilder.Redirect.PIPE)
                    .redirectOutput(new File("/dev/null"))
                    .redirectError(new File("/dev/null"))
                    .start();
            String payload = slot + "\t" + nonce + "\n";
            try (OutputStream stdin = child.getOutputStream()) {
                stdin.write(payload.getBytes(StandardCharsets.UTF_8));
                stdin.flush();
            } catch (IOException err) {
                child.destroyForcibly();
                throw err;
            }
            return child;
        }

        /**
         * @param slot candidate slot name
         * @return whether it is exactly {@code "A"} or {@code "B"}
         */
        private static boolean isValidSlot(String slot) {
            return "A".equals(slot) || "B".equals(slot);
        }

        /**
         * @param tag candidate caller tag
         * @return whether it is 1..80 chars of {@code [A-Za-z0-9._-]}
         */
        private static boolean isValidTag(String tag) {
            if (tag == null || tag.isEmpty() || tag.length() > TAG_MAX_LENGTH) {
                return false;
            }
            for (int index = 0; index < tag.length(); index++) {
                char value = tag.charAt(index);
                boolean word = (value >= 'A' && value <= 'Z')
                        || (value >= 'a' && value <= 'z')
                        || (value >= '0' && value <= '9')
                        || value == '.' || value == '_' || value == '-';
                if (!word) {
                    return false;
                }
            }
            return true;
        }

        /**
         * @param nonce candidate lease nonce
         * @return whether it is 32..64 lowercase hex chars
         */
        private static boolean isValidNonce(String nonce) {
            if (nonce == null || nonce.length() < NONCE_MIN_LENGTH
                    || nonce.length() > NONCE_MAX_LENGTH) {
                return false;
            }
            for (int index = 0; index < nonce.length(); index++) {
                char value = nonce.charAt(index);
                boolean hex = (value >= '0' && value <= '9')
                        || (value >= 'a' && value <= 'f');
                if (!hex) {
                    return false;
                }
            }
            return true;
        }

        /** Drops tracked children that already exited; caller must hold the registry monitor. */
        private void pruneLocked() {
            children.entrySet().removeIf(entry -> !entry.getValue().isAlive());
        }
    }
}
