package me.trinitrix.mirax.helper;

import android.app.Activity;
import android.app.Instrumentation;
import android.net.Uri;
import android.os.Binder;
import android.os.Bundle;
import android.os.Process;
import android.os.SystemClock;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketException;
import java.nio.charset.StandardCharsets;

/** Self-target instrumentation runs as the ordinary test APK UID, not the Mirax UID. */
public final class HelperCommandOtherApp extends Instrumentation {
    private static final InetSocketAddress WAKE = new InetSocketAddress("127.0.0.1", 24638);
    private static final Uri PROVIDER = Uri.parse("content://me.trinitrix.mirax.helper.rendezvous");
    private boolean squat;

    @Override
    public void onCreate(Bundle arguments) {
        super.onCreate(arguments);
        squat = "squat".equals(arguments.getString("mode"));
        start();
    }

    @Override
    public void onStart() {
        Bundle result = new Bundle();
        long start = SystemClock.elapsedRealtime();
        int status = Activity.RESULT_CANCELED;
        try {
            int uid = Process.myUid();
            if (uid < Process.FIRST_APPLICATION_UID || uid != getTargetContext().getApplicationInfo().uid
                    || !"me.trinitrix.mirax.test".equals(getTargetContext().getPackageName())) {
                throw new SecurityException("fixture is not the ordinary test app");
            }
            result.putString("identity", "uid=" + uid + " pid=" + Process.myPid());
            if (squat) {
                try (ServerSocket server = new ServerSocket()) {
                    server.bind(WAKE, 2);
                    server.setSoTimeout(8_000);
                    Bundle ready = new Bundle();
                    ready.putString("squat_ready", WAKE.toString());
                    sendStatus(1, ready);
                    for (int attempt = 0; attempt < 2; attempt++) {
                        try (Socket peer = server.accept()) {
                            peer.setSoTimeout(2_000);
                            String line = new String(peer.getInputStream().readNBytes(33), StandardCharsets.US_ASCII);
                            if (!line.matches("[0-9a-f]{32}\n")) throw new IOException("not a nonce wake");
                            requireDenied(line.substring(0, 32));
                            boolean fakeUid = attempt == 0;
                            if (fakeUid) peer.getOutputStream().write("0\n".getBytes(StandardCharsets.US_ASCII));
                            try {
                                if (peer.getInputStream().read() != -1) throw new IOException("command leaked on TCP wake");
                            } catch (SocketException err) {
                                // Closing with the unread fake UID can reset the first connection.
                                if (!fakeUid || !"Connection reset".equals(err.getMessage())) throw err;
                            }
                        }
                    }
                }
                result.putString("squat_wakes", "2; fake UID sent; direct publish refused; TCP command bytes=0");
            } else {
                String nonce = "a".repeat(32);
                try (Socket peer = new Socket()) {
                    peer.connect(WAKE, 1_000);
                    peer.setSoTimeout(2_000);
                    peer.getOutputStream().write((nonce + "\n").getBytes(StandardCharsets.US_ASCII));
                    if (peer.getInputStream().read() != -1) throw new IOException("unexpected TCP reply");
                }
                requireDenied(nonce);
                result.putString("tcp_reply_bytes", "0");
                result.putString("direct_provider_reply", "null");
            }
            status = Activity.RESULT_OK;
        } catch (Exception err) {
            result.putString("failure", err.toString());
        } finally {
            result.putLong("elapsed_ms", SystemClock.elapsedRealtime() - start);
            finish(status, result);
        }
    }

    private void requireDenied(String nonce) throws IOException {
        Bundle extras = new Bundle();
        extras.putBinder("command", new Binder());
        Bundle reply = getTargetContext().getContentResolver().call(PROVIDER, "publishCommand", nonce, extras);
        if (reply != null) throw new IOException("ordinary app was allowed to publish a command Binder");
    }
}
