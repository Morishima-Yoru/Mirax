package me.trinitrix.mirax.helper;

import android.content.AttributionSource;
import android.content.Context;
import android.os.Binder;
import android.os.Bundle;
import android.os.IBinder;
import android.os.Parcel;
import android.os.Process;
import android.os.SystemClock;
import android.os.UserHandle;
import android.util.Log;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.InvocationTargetException;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.ByteBuffer;
import java.nio.channels.SelectionKey;
import java.nio.channels.Selector;
import java.nio.channels.SocketChannel;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

/** Shell command transport shared by the APK and the standalone helper JAR. */
public final class HelperCommandChannel {
    /** Fixed loopback-only wake port: above 1023, below the 32768-60999 ephemeral range, distinct from 7236/19000/19002. */
    public static final InetSocketAddress WAKE_ADDRESS = new InetSocketAddress("127.0.0.1", 24638);
    public static final String AUTHORITY = "me.trinitrix.mirax.helper.rendezvous";
    public static final String PUBLISH = "publishCommand";
    public static final String EXTRA_COMMAND = "command";
    public static final String EXTRA_HOST_DEATH = "hostDeath";
    public static final String RESULT_OK = "ok";
    public static final String DESCRIPTOR = "me.trinitrix.mirax.helper.Command";
    public static final int TRANSACTION_EXCHANGE = IBinder.FIRST_CALL_TRANSACTION;
    private static final int MAX_NONCE_LENGTH = 64;
    private static final Pattern NONCE = Pattern.compile("[0-9a-f]{32,64}");
    private static final String TAG = "MiraxHelperAuth";

    private HelperCommandChannel() {}

    /** @return whether the kernel UID may publish a helper command Binder */
    public static boolean isPublisherUid(int uid) {
        return uid == 0 || uid == 2000;
    }

    /** @return whether the wake is a 32 to 64 character lowercase hex nonce */
    public static boolean isValidNonce(String nonce) {
        return nonce != null && NONCE.matcher(nonce).matches();
    }

    /** @return a short correlation ID without logging the nonce itself */
    public static String nonceId(String nonce) {
        try {
            byte[] hash = MessageDigest.getInstance("SHA-256").digest(nonce.getBytes(StandardCharsets.US_ASCII));
            StringBuilder id = new StringBuilder(12);
            for (int index = 0; index < 6; index++) {
                id.append(Integer.toHexString(0x100 | (hash[index] & 0xff)).substring(1));
            }
            return id.toString();
        } catch (NoSuchAlgorithmException err) {
            throw new IllegalStateException(err);
        }
    }

    /**
     * Owns one TCP wake and its one command on the already-admitted helper worker.
     * @param socket accepted IPv4 loopback connection; never used for output
     * @param context shell Context used to resolve the installed Mirax UID
     */
    static void handleWake(Socket socket, Context context) {
        long started = SystemClock.elapsedRealtime();
        long deadline = started + Helper.COMMAND_TIMEOUT_MS;
        ScheduledFuture<?> watchdog = Helper.closeOnTimeout(socket);
        String id = "none";
        int dispatch = 0;
        int replyBytes = 0;
        try (socket) {
            if (!socket.getInetAddress().equals(WAKE_ADDRESS.getAddress())) {
                throw new SecurityException("TCP wake requires IPv4 loopback");
            }
            String nonce = readWake(socket, deadline);
            id = nonceId(nonce);
            SocketChannel wake = socket.getChannel();
            wake.configureBlocking(false);
            requireIdle(wake);
            int helperUid = Process.myUid();
            int expectedUid = Helper.installedMiraxUid(context, helperUid);
            if (expectedUid < Process.FIRST_APPLICATION_UID || !UserHandle.getUserHandleForUid(helperUid)
                    .equals(UserHandle.getUserHandleForUid(expectedUid))) {
                throw new SecurityException("Mirax is not installed for the provider user");
            }
            try (Selector selector = Selector.open(); Endpoint endpoint = new Endpoint(nonce, expectedUid, deadline, selector)) {
                wake.register(selector, SelectionKey.OP_READ);
                requireIdle(wake);
                remaining(deadline);
                IBinder host = publish(nonce, endpoint);
                IBinder.DeathRecipient death = selector::wakeup;
                host.linkToDeath(death, 0);
                try {
                    Request request = awaitCommand(wake, endpoint, host, selector, deadline);
                    if (Helper.installedMiraxUid(context, helperUid) != expectedUid) {
                        throw new SecurityException("Mirax UID changed before command dispatch");
                    }
                    requireIdle(wake);
                    if (!host.isBinderAlive()) throw new EOFException("Mirax command host died");
                    remaining(request.deadline);
                    dispatch = 1;
                    ByteArrayOutputStream output = new ByteArrayOutputStream();
                    Helper.handleCommand(request.command, output, Helper::bringProjectionToFront);
                    byte[] bytes = output.toByteArray();
                    replyBytes = bytes.length;
                    request.reply.complete(bytes);
                } finally {
                    host.unlinkToDeath(death, 0);
                }
            }
        } catch (Exception err) {
            if (err instanceof InterruptedException) Thread.currentThread().interrupt();
            Log.d(TAG, "wake ended nonce_id=" + id + " reason=" + err);
        } finally {
            watchdog.cancel(false);
            Log.d(TAG, "wake nonce_id=" + id + " dispatch=" + dispatch + " binder_reply_bytes=" + replyBytes
                    + " tcp_reply_bytes=0 elapsed_ms=" + (SystemClock.elapsedRealtime() - started));
        }
    }

    private static Request awaitCommand(SocketChannel wake, Endpoint endpoint, IBinder host,
            Selector selector, long deadline) throws IOException {
        while (true) {
            int wait = remaining(deadline);
            requireIdle(wake);
            if (!host.isBinderAlive()) throw new EOFException("Mirax command host died");
            Request request = endpoint.pending();
            if (request != null) return request;
            selector.select(wait);
            selector.selectedKeys().clear();
        }
    }

    private static void requireIdle(SocketChannel wake) throws IOException {
        int read = wake.read(ByteBuffer.allocate(1));
        if (read < 0) throw new EOFException("TCP wake dropped");
        if (read != 0) throw new IOException("unexpected bytes after TCP wake");
    }

    private static String readWake(Socket socket, long deadline) throws IOException {
        InputStream input = socket.getInputStream();
        StringBuilder nonce = new StringBuilder(MAX_NONCE_LENGTH);
        while (nonce.length() <= MAX_NONCE_LENGTH) {
            socket.setSoTimeout(remaining(deadline));
            int value = input.read();
            if (value == '\n' && isValidNonce(nonce.toString())) return nonce.toString();
            if ((value < '0' || value > '9') && (value < 'a' || value > 'f')) {
                throw new IOException("invalid or incomplete TCP wake");
            }
            nonce.append((char) value);
        }
        throw new IOException("TCP wake exceeds nonce bound");
    }

    /**
     * Publishes as the shell process, on the provider for the same Android user (shell is user 0).
     * No context, binder identity, or attribution is taken from the TCP caller.
     */
    private static IBinder publish(String nonce, IBinder command) throws Exception {
        IBinder token = new Binder();
        Object manager = Class.forName("android.app.ActivityManager").getMethod("getService").invoke(null);
        try {
            var get = manager.getClass().getDeclaredMethod("getContentProviderExternal", String.class,
                    int.class, IBinder.class, String.class);
            get.setAccessible(true);
            Object holder = get.invoke(manager, AUTHORITY, 0, token, TAG);
            if (holder == null) throw new IOException("Mirax command provider unavailable");
            try {
                var field = holder.getClass().getDeclaredField("provider");
                field.setAccessible(true);
                Object provider = field.get(holder);
                var call = provider.getClass().getMethod("call", AttributionSource.class, String.class,
                        String.class, String.class, Bundle.class);
                call.setAccessible(true);
                Bundle extras = new Bundle();
                extras.putBinder(EXTRA_COMMAND, command);
                AttributionSource source = new AttributionSource.Builder(Process.myUid())
                        .setPackageName("com.android.shell").build();
                Bundle result = (Bundle) call.invoke(provider, source, AUTHORITY, PUBLISH, nonce, extras);
                if (result == null || !result.getBoolean(RESULT_OK)) {
                    throw new SecurityException("Mirax rejected command publication");
                }
                IBinder host = result.getBinder(EXTRA_HOST_DEATH);
                if (host == null || host instanceof Binder || !host.isBinderAlive()) {
                    throw new EOFException("missing live command host Binder");
                }
                return host;
            } finally {
                try {
                    var remove = manager.getClass().getDeclaredMethod("removeContentProviderExternalAsUser",
                            String.class, IBinder.class, int.class);
                    remove.setAccessible(true);
                    remove.invoke(manager, AUTHORITY, token, 0);
                } catch (ReflectiveOperationException err) {
                    Log.w(TAG, "cannot release external command provider", err);
                }
            }
        } catch (InvocationTargetException err) {
            throw new IOException("external command provider call failed", err.getCause());
        }
    }

    private static int remaining(long deadline) throws SocketTimeoutException {
        long left = deadline - SystemClock.elapsedRealtime();
        if (left <= 0) throw new SocketTimeoutException("command deadline");
        return (int) left;
    }

    /** @return whether a synchronous transaction carries the expected full application UID */
    static boolean isCommandCaller(int expectedUid, int callingUid, int callingPid, int flags) {
        return expectedUid >= Process.FIRST_APPLICATION_UID && callingUid == expectedUid && callingPid > 0
                && (flags & IBinder.FLAG_ONEWAY) == 0;
    }

    /** @return one complete legacy command, with no second frame or trailing bytes */
    static String readFrame(byte[] frame) throws IOException {
        if (frame == null || frame.length > Helper.MAX_COMMAND_BYTES + 1) {
            throw new IOException("invalid Binder command size");
        }
        ByteArrayInputStream input = new ByteArrayInputStream(frame);
        String command = Helper.readCommand(input);
        if (input.available() != 0) throw new IOException("extra bytes after Binder command");
        return command;
    }

    /** One admitted transaction handed to its reserved wake worker, never a queued command. */
    private static final class Request {
        final String command;
        final long deadline;
        final CompletableFuture<byte[]> reply = new CompletableFuture<>();

        Request(String command, long deadline) {
            this.command = command;
            this.deadline = deadline;
        }
    }

    /** Binder threads authenticate and wait; only the wake worker can dispatch. */
    private static final class Endpoint extends Binder implements AutoCloseable {
        private final String nonce;
        private final int expectedUid;
        private final long deadline;
        private final Selector selector;
        private Request request;
        private boolean closed;

        Endpoint(String nonce, int expectedUid, long deadline, Selector selector) {
            this.nonce = nonce;
            this.expectedUid = expectedUid;
            this.deadline = deadline;
            this.selector = selector;
        }

        @Override
        protected boolean onTransact(int code, Parcel data, Parcel reply, int flags) {
            if (code != TRANSACTION_EXCHANGE) return false;
            int callerUid = Binder.getCallingUid();
            int callerPid = Binder.getCallingPid();
            Log.d(TAG, "binder caller_uid=" + callerUid + " caller_pid=" + callerPid + " expected_uid=" + expectedUid);
            try {
                if (reply == null || !isCommandCaller(expectedUid, callerUid, callerPid, flags)) {
                    throw new SecurityException("wrong Binder caller");
                }
                data.enforceInterface(DESCRIPTOR);
                if (!nonce.equals(data.readString())) throw new SecurityException("wrong command nonce");
                long requestedDeadline = Math.min(deadline, data.readLong());
                remaining(requestedDeadline);
                // Byte arrays have a 4-byte length and up to 3 bytes of padding.
                if (data.dataAvail() > Helper.MAX_COMMAND_BYTES + 8) throw new IOException("Binder frame too large");
                String command = readFrame(data.createByteArray());
                data.enforceNoDataAvail();
                Request admitted = new Request(command, requestedDeadline);
                synchronized (this) {
                    if (closed || request != null) throw new SecurityException("Binder command closed or consumed");
                    request = admitted;
                }
                selector.wakeup();
                byte[] bytes = admitted.reply.get(remaining(requestedDeadline), TimeUnit.MILLISECONDS);
                remaining(requestedDeadline);
                reply.writeNoException();
                reply.writeByteArray(bytes);
                return true;
            } catch (Exception err) {
                if (err instanceof InterruptedException) Thread.currentThread().interrupt();
                Log.d(TAG, "binder denied caller_uid=" + callerUid + " reason=" + err);
                throw new SecurityException("Helper Binder command failed: " + err.getMessage());
            }
        }

        synchronized Request pending() {
            return request;
        }

        @Override
        public synchronized void close() {
            closed = true;
            if (request != null) request.reply.completeExceptionally(new EOFException("command endpoint closed"));
        }
    }
}
