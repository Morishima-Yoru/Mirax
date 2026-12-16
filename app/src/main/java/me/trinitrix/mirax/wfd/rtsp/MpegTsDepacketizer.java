package me.trinitrix.mirax.wfd.rtsp;

import androidx.annotation.Nullable;
import java.io.ByteArrayOutputStream;
import java.util.ArrayDeque;
import java.util.Arrays;

/** Pulls H.264 access units and LPCM audio out of Wi-Fi Display RTP (MP2T, payload type 33). */
public final class MpegTsDepacketizer {
    private static final int TS_BYTES = 188;
    private static final int MAX_PES_BYTES = 1024 * 1024;

    /** Complete AVC or PCM with nullable 33-bit PTS, PUSI origin and M from contributing RTP. */
    public static final class Sample {
        public final byte[] bytes;
        @Nullable public final Long pts90kHz;
        public final int rtpSequence;
        public final int rtpTimestamp;
        public final int ssrc;
        public final long arrivalNanos;
        public final boolean marker;

        Sample(byte[] bytes, Long pts90kHz, WfdRtpHeader origin, long arrivalNanos, boolean marker) {
            this.bytes = bytes;
            this.pts90kHz = pts90kHz;
            this.rtpSequence = origin.getSequence();
            this.rtpTimestamp = origin.getTimestamp();
            this.ssrc = origin.getSsrc();
            this.arrivalNanos = arrivalNanos;
            this.marker = marker;
        }
    }

    enum Damage { VIDEO, AUDIO, BOTH }

    /** Transfers completed media directly to the reader's bounded queues. */
    interface Delivery {
        void onSample(Sample sample, boolean audio, long completedAtNanos);
        void onDamage(Damage damage);
    }

    /** One PID's continuity and in-progress PES. */
    private static final class Track {
        int pid = -1;
        int cc = -1;
        final byte[] lastTs = new byte[TS_BYTES];
        final ByteArrayOutputStream pes = new ByteArrayOutputStream(1024);
        int need = -1;
        WfdRtpHeader origin;
        long arrivalNanos;
        Long pts90kHz;
        boolean marker;
        final ArrayDeque<Sample> units = new ArrayDeque<>();

        void discard() {
            pes.reset();
            need = -1;
            origin = null;
        }

        void reset() {
            discard();
            cc = -1;
        }

        boolean isDuplicate(byte[] packet, int offset) {
            for (int i = 0; i < TS_BYTES; i++) {
                if (packet[offset + i] != lastTs[i]) return false;
            }
            return true;
        }
    }

    private int programNumber = -1;
    private int pmtPid = -1;
    private long completedAtNanos;
    private final Track video = new Track();
    private final Track audio = new Track();
    private final Delivery delivery;

    public MpegTsDepacketizer() {
        this(null);
    }

    MpegTsDepacketizer(Delivery delivery) {
        this.delivery = delivery;
    }

    /** Accepts already ordered datagrams; the legacy caller does not require unique RTP sequences. */
    public void pushRtp(byte[] packet, int length) {
        WfdRtpHeader header = packet == null ? null : RtcpReporterKt.parseWfdRtpHeader(packet, length);
        if (header != null) pushRtp(packet, header, 0, 0);
    }

    /** Demuxes a validated, ordered RTP datagram, keeping separate receive and completion times. */
    void pushRtp(byte[] packet, WfdRtpHeader header, long arrivalNanos, long completedAtNanos) {
        this.completedAtNanos = completedAtNanos;
        if (!hasTsFraming(packet, header)) {
            discardIncomplete();
            flagDamage(Damage.BOTH);
            return;
        }
        for (int pos = header.getPayloadOffset(); pos < header.getPayloadEnd(); pos += TS_BYTES) {
            pushTs(packet, pos, header, arrivalNanos);
        }
    }

    /** Checks every TS boundary in the payload of a validated RTP header. */
    static boolean hasTsFraming(byte[] packet, WfdRtpHeader header) {
        int offset = header.getPayloadOffset();
        int end = header.getPayloadEnd();
        if ((end - offset) % TS_BYTES != 0) return false;
        for (int pos = offset; pos < end; pos += TS_BYTES) {
            if ((packet[pos] & 0xFF) != 0x47) return false;
        }
        return true;
    }

    /** Discards partial media after an RTP gap while keeping the current program map. */
    void discardIncomplete() {
        video.reset();
        audio.reset();
    }

    public byte[] poll() {
        Sample sample = video.units.poll();
        return sample == null ? null : sample.bytes;
    }

    /** @return 48 kHz stereo signed PCM in Android's little-endian byte order, or null. */
    public byte[] pollAudio() {
        Sample sample = audio.units.poll();
        return sample == null ? null : sample.bytes;
    }

    private void flagDamage(Track track) {
        flagDamage(track == audio ? Damage.AUDIO : Damage.VIDEO);
    }

    private void flagDamage(Damage damage) {
        if (delivery != null) delivery.onDamage(damage);
    }

    private void pushTs(byte[] packet, int offset, WfdRtpHeader header, long arrivalNanos) {
        int pid = ((packet[offset + 1] & 0x1F) << 8) | (packet[offset + 2] & 0xFF);
        Track track = pid == video.pid ? video : pid == audio.pid ? audio : null;
        boolean pusi = (packet[offset + 1] & 0x40) != 0;
        int control = packet[offset + 3] & 0xFF;
        int adapt = (control >> 4) & 0x3;
        int payload = offset + 4;
        int end = offset + TS_BYTES;
        boolean discontinuity = false;
        if ((packet[offset + 1] & 0x80) != 0 || (control & 0xC0) != 0 || adapt == 0) {
            if (track != null) {
                track.reset();
                flagDamage(track);
            }
            return;
        }
        if (adapt != 1) {
            int adaptLen = packet[payload] & 0xFF;
            payload += 1 + adaptLen;
            if ((adapt == 2 ? payload != end : payload >= end)
                    || !adaptationFits(packet, offset + 5, payload)) {
                if (track != null) {
                    track.reset();
                    flagDamage(track);
                }
                return;
            }
            discontinuity = adaptLen > 0 && (packet[offset + 5] & 0x80) != 0;
        }
        int cc = control & 15;
        if (track != null) {
            if (adapt != 2 && cc == track.cc && track.isDuplicate(packet, offset)) return;
            if (discontinuity) {
                track.reset();
                flagDamage(track);
            }
            if (adapt == 2) return;
            if (track.cc >= 0 && cc != ((track.cc + 1) & 15)) {
                track.discard();
                flagDamage(track);
                if (cc == track.cc) return;
            }
            track.cc = cc;
            System.arraycopy(packet, offset, track.lastTs, 0, TS_BYTES);
            pushPes(track, packet, payload, end, pusi, header, arrivalNanos);
        } else if (adapt != 2 && pusi && (pid == 0 || pid == pmtPid)) {
            parsePsi(packet, payload, end, pid == 0);
        }
    }

    private static boolean adaptationFits(byte[] packet, int flagsAt, int end) {
        if (flagsAt == end) return true;
        int flags = packet[flagsAt] & 0xFF;
        int pos = flagsAt + 1 + ((flags & 0x10) != 0 ? 6 : 0)
                + ((flags & 0x08) != 0 ? 6 : 0) + ((flags & 0x04) != 0 ? 1 : 0);
        if (pos > end) return false;
        if ((flags & 0x02) != 0) {
            if (pos == end) return false;
            pos += 1 + (packet[pos] & 0xFF);
        }
        if ((flags & 0x01) != 0) {
            if (pos >= end) return false;
            pos += 1 + (packet[pos] & 0xFF);
        }
        return pos <= end;
    }

    private void pushPes(Track track, byte[] packet, int from, int end, boolean pusi,
            WfdRtpHeader header, long arrivalNanos) {
        if (pusi) {
            int data = pesDataOffset(track, packet, from, end);
            if (data < 0) {
                track.discard();
                flagDamage(track);
                return;
            }
            int length = word(packet, from + 4);
            if (track.need == 0) finishPes(track);
            if (track.need > 0) flagDamage(track);
            track.discard();
            track.need = length == 0 ? 0 : length - (data - from - 6);
            track.origin = header;
            track.arrivalNanos = arrivalNanos;
            track.pts90kHz = (packet[from + 7] & 0x80) == 0 ? null : readPts(packet, from + 9);
            track.marker = header.getMarker();
            from = data;
        }
        if (track.need < 0 || from >= end) return;
        int take = track.need == 0 ? end - from : Math.min(end - from, track.need - track.pes.size());
        if (take > MAX_PES_BYTES - track.pes.size()) {
            track.discard();
            flagDamage(track);
            return;
        }
        track.pes.write(packet, from, take);
        track.marker |= header.getMarker();
        if (track.need > 0 && track.pes.size() == track.need) finishPes(track);
    }

    private int pesDataOffset(Track track, byte[] packet, int from, int end) {
        if (end - from < 9 || packet[from] != 0 || packet[from + 1] != 0 || packet[from + 2] != 1
                || (packet[from + 6] & 0xF0) != 0x80) return -1;
        int stream = packet[from + 3] & 0xFF;
        if (track == audio ? stream != 0xBD : (stream & 0xF0) != 0xE0) return -1;
        int length = word(packet, from + 4);
        // shortcut: PES optional header must fit in the start TS, collect header fragments if needed.
        int headerLen = packet[from + 8] & 0xFF;
        int data = from + 9 + headerLen;
        if (data > end || (length == 0 ? track == audio : length <= 3 + headerLen)) return -1;
        int flags = packet[from + 7] & 0xFF;
        int ptsDts = flags >>> 6;
        int required = (ptsDts == 3 ? 10 : ptsDts == 2 ? 5 : 0)
                + ((flags & 0x20) != 0 ? 6 : 0) + ((flags & 0x10) != 0 ? 3 : 0)
                + Integer.bitCount(flags & 0x0D) + ((flags & 0x02) != 0 ? 2 : 0);
        if (ptsDts == 1 || headerLen < required
                || (ptsDts >= 2 && !validTimestamp(packet, from + 9, ptsDts))
                || (ptsDts == 3 && !validTimestamp(packet, from + 14, 1))) return -1;
        return data;
    }

    private static boolean validTimestamp(byte[] packet, int pos, int prefix) {
        return (packet[pos] & 0xF1) == ((prefix << 4) | 1)
                && (packet[pos + 2] & 1) != 0 && (packet[pos + 4] & 1) != 0;
    }

    private static long readPts(byte[] packet, int pos) {
        return ((long) (packet[pos] & 0x0E) << 29) | ((long) (packet[pos + 1] & 0xFF) << 22)
                | ((packet[pos + 2] & 0xFE) << 14) | ((packet[pos + 3] & 0xFF) << 7)
                | ((packet[pos + 4] & 0xFF) >>> 1);
    }

    private void finishPes(Track track) {
        byte[] bytes = track.pes.toByteArray();
        if (track == audio) {
            if (bytes.length < 4 || (bytes[0] & 0xFF) != 0xA0 || bytes[1] == 0 || bytes[3] != 0x11
                    || bytes.length != 4 + (bytes[1] & 0xFF) * 320) {
                track.discard();
                flagDamage(track);
                return;
            }
            byte[] pcm = new byte[bytes.length - 4];
            for (int i = 4; i < bytes.length; i += 2) {
                pcm[i - 4] = bytes[i + 1];
                pcm[i - 3] = bytes[i];
            }
            bytes = pcm;
        }
        if (bytes.length > 0) {
            Sample sample = new Sample(bytes, track.pts90kHz, track.origin, track.arrivalNanos, track.marker);
            if (delivery == null) track.units.add(sample);
            else delivery.onSample(sample, track == audio, completedAtNanos);
        }
        track.discard();
    }

    // shortcut: complete single-TS PSI sections only, reassemble if split tables are required.
    private void parsePsi(byte[] packet, int payload, int packetEnd, boolean pat) {
        int start = payload + 1 + (packet[payload] & 0xFF);
        if (start + 3 > packetEnd || packet[start] != (pat ? 0 : 2)
                || (packet[start + 1] & 0xF0) != 0xB0) return;
        int sectionLen = word(packet, start + 1) & 0x0FFF;
        int sectionEnd = start + 3 + sectionLen;
        if (sectionLen < (pat ? 9 : 13) || sectionEnd > packetEnd || (packet[start + 5] & 1) == 0) return;
        int end = sectionEnd - 4; // CRC bytes are reserved even in legacy vectors without a computed CRC.
        if (pat) {
            if ((end - start - 8) % 4 != 0) return;
            int program = -1;
            int pid = -1;
            for (int pos = start + 8; pos < end; pos += 4) {
                int candidate = word(packet, pos);
                if (candidate == 0) continue;
                program = candidate;
                pid = word(packet, pos + 2) & 0x1FFF;
                if (!isMediaPid(pid)) return;
                break;
            }
            if (pmtPid != pid || programNumber != program) {
                pmtPid = pid;
                programNumber = program;
                setTracks(-1, -1);
            }
            return;
        }
        if (word(packet, start + 3) != programNumber) return;
        int pos = start + 12 + (word(packet, start + 10) & 0x0FFF);
        if (pos > end) return;
        int videoPid = -1;
        int audioPid = -1;
        while (pos < end) {
            if (end - pos < 5) return;
            int type = packet[pos] & 0xFF;
            int pid = word(packet, pos + 1) & 0x1FFF;
            pos += 5 + (word(packet, pos + 3) & 0x0FFF);
            if (pos > end || !isMediaPid(pid) || pid == pmtPid) return;
            if (type == 0x1B && videoPid < 0) videoPid = pid;
            if (type == 0x83 && audioPid < 0) audioPid = pid;
        }
        if (videoPid >= 0 && videoPid == audioPid) return;
        setTracks(videoPid, audioPid);
    }

    private void setTracks(int videoPid, int audioPid) {
        boolean retireVideo = video.pid >= 0 && video.pid != videoPid;
        boolean retireAudio = audio.pid >= 0 && audio.pid != audioPid;
        setPid(video, videoPid);
        setPid(audio, audioPid);
        if (retireVideo && retireAudio) flagDamage(Damage.BOTH);
        else if (retireVideo) flagDamage(Damage.VIDEO);
        else if (retireAudio) flagDamage(Damage.AUDIO);
    }

    private static boolean isMediaPid(int pid) {
        return pid >= 0x10 && pid < 0x1FFF;
    }

    private static int word(byte[] packet, int offset) {
        return ((packet[offset] & 0xFF) << 8) | (packet[offset + 1] & 0xFF);
    }

    private static void setPid(Track track, int pid) {
        if (track.pid != pid) {
            track.reset();
            track.units.clear();
            track.pid = pid;
        }
    }

    /** Visible for tests that want a packet with a 12-byte RTP header. */
    public static byte[] rtpWrap(byte[] payload) {
        byte[] out = new byte[12 + payload.length];
        out[0] = (byte) 0x80;
        out[1] = 33;
        out[2] = 0;
        out[3] = 1;
        out[8] = 0;
        out[9] = 0;
        out[10] = 0;
        out[11] = 1;
        System.arraycopy(payload, 0, out, 12, payload.length);
        return out;
    }

    public static byte[] tsPacket(int pid, boolean pusi, int cc, byte[] payload) {
        byte[] pkt = new byte[188];
        Arrays.fill(pkt, (byte) 0xFF);
        pkt[0] = 0x47;
        pkt[1] = (byte) ((pusi ? 0x40 : 0x00) | ((pid >> 8) & 0x1F));
        pkt[2] = (byte) pid;
        pkt[3] = (byte) (0x10 | (cc & 0x0F));
        int n = Math.min(payload.length, 184);
        System.arraycopy(payload, 0, pkt, 4, n);
        return pkt;
    }
}
