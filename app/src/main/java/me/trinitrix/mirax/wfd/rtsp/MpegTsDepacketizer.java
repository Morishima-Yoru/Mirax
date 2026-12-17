package me.trinitrix.mirax.wfd.rtsp;

import android.util.Log;
import androidx.annotation.Nullable;
import java.io.ByteArrayOutputStream;
import java.util.ArrayDeque;
import java.util.Arrays;
import java.util.BitSet;

/** Pulls H.264 access units and LPCM audio out of Wi-Fi Display RTP (MP2T, payload type 33). */
public final class MpegTsDepacketizer {
    /** Observes a complete AVC access unit attributed to an accepted selection. */
    @FunctionalInterface
    public interface AvcObserver {
        /**
         * Called synchronously on the RTP reader, before polling.
         *
         * @param epoch positive accepted-selection epoch of the access unit
         * @param accessUnit complete AVC PES payload; read-only, shared with the video queue
         */
        void onCompleteAvc(int epoch, byte[] accessUnit);
    }

    static final int MAX_AVC_OBSERVATION_BYTES = 262_144;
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
        boolean unbounded;
        final ArrayDeque<Sample> units = new ArrayDeque<>();

        void discard() {
            pes.reset();
            need = -1;
            origin = null;
            unbounded = false;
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
    private final Legacy legacy;
    private final me.trinitrix.mirax.wfd.PlaybackTelemetry telemetry;

    /** Creates a depacketizer without an AVC observer. */
    public MpegTsDepacketizer() {
        delivery = null;
        legacy = null;
        telemetry = null;
    }

    MpegTsDepacketizer(Delivery delivery) {
        this(delivery, null);
    }

    MpegTsDepacketizer(Delivery delivery, me.trinitrix.mirax.wfd.PlaybackTelemetry telemetry) {
        this.delivery = delivery;
        this.legacy = null;
        this.telemetry = telemetry;
    }

    /**
     * Creates a depacketizer with an optional AVC observer.
     *
     * @param observer observer for complete, attributed AVC, or null for media delivery only
     */
    public MpegTsDepacketizer(AvcObserver observer) {
        delivery = null;
        legacy = new Legacy(observer);
        telemetry = null;
    }

    /** Accepts already ordered datagrams; the legacy caller does not require unique RTP sequences. */
    public void pushRtp(byte[] packet, int length) {
        if (legacy != null) {
            legacy.pushRtp(packet, length, 0);
            return;
        }
        WfdRtpHeader header = packet == null ? null : RtcpReporterKt.parseWfdRtpHeader(packet, length);
        if (header != null) pushRtp(packet, header, 0, 0);
    }

    /**
     * Accepts an RTP packet with its caller-validated attribution.
     *
     * @param packet RTP datagram buffer
     * @param length number of datagram bytes in the buffer
     * @param epoch accepted-selection epoch, or a nonpositive value if unattributable
     */
    public void pushRtp(byte[] packet, int length, int epoch) {
        if (legacy != null) {
            legacy.pushRtp(packet, length, epoch);
        } else {
            pushRtp(packet, length);
        }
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
        if (legacy != null) return legacy.poll();
        Sample sample = video.units.poll();
        return sample == null ? null : sample.bytes;
    }

    /** @return 48 kHz stereo signed PCM in Android's little-endian byte order, or null. */
    public byte[] pollAudio() {
        if (legacy != null) return legacy.pollAudio();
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
            track.unbounded = length == 0;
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
        if (track == video && telemetry != null) {
            long completionMs = Math.max(0L, (completedAtNanos - track.arrivalNanos) / 1_000_000L);
            telemetry.recordPesCompletion(track.unbounded, completionMs);
        }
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

    /** Original observer-aware demux, active only when constructed with an AvcObserver. */
    private static final class Legacy {
        private static final int MAX_PES_HEADER_STUFFING_BYTES = 32;
        private static final int INVALID_PES_HEADER = -1;
        private static final int NO_WITNESS_STREAM_ID = -1;

        private int videoPid = -1;
        private int audioPid = -1;
        private int pmtPid = -1;
        private final ByteArrayOutputStream pes = new ByteArrayOutputStream();
        private int pesNeed = -1;
        private boolean pesOpen = false;
        private final ArrayDeque<byte[]> units = new ArrayDeque<byte[]>();
        private final ByteArrayOutputStream audioPes = new ByteArrayOutputStream();
        private int audioPesNeed = -1;
        private boolean audioPesOpen = false;
        private int audioContinuity = -1;
        private final ArrayDeque<byte[]> audioUnits = new ArrayDeque<byte[]>();
        private AvcObservation avc;

        Legacy(@Nullable AvcObserver observer) {
            avc = observer == null ? null : new AvcObservation(observer);
        }

        byte[] poll() {
            return units.poll();
        }

        byte[] pollAudio() {
            return audioUnits.poll();
        }

        void pushRtp(byte[] packet, int length, int epoch) {
            if (avc != null && epoch <= 0) {
                avc.rejectPacket();
                // Unattributable packets cannot supply the next sequence or program mapping.
                avc.allowSequenceRestart = true;
            }
            if (packet == null || length < 12 || (avc != null && length > packet.length)
                    || (packet[0] & 0xC0) != 0x80 || (packet[1] & 0x7F) != 33) {
                rejectObservedPacket();
                return;
            }
            boolean padding = ((packet[0] >> 5) & 1) != 0;
            boolean extension = ((packet[0] >> 4) & 1) != 0;
            int csrc = packet[0] & 0x0F;
            int offset = 12 + csrc * 4;
            if (extension) {
                if (offset + 4 > length) {
                    rejectObservedPacket();
                    return;
                }
                offset += 4 + readUnsignedShort(packet, offset + 2) * 4;
            }
            int pad = padding ? packet[length - 1] & 0xFF : 0;
            int end = length - pad;
            if (avc != null && epoch > 0) {
                int size = end - offset;
                if ((padding && pad == 0) || size < 188 || size % 188 != 0) {
                    avc.rejectPacket();
                } else {
                    avc.acceptRtp(packet, epoch);
                }
            }
            while (offset + 188 <= end) {
                pushTs(packet, offset);
                offset += 188;
            }
        }

        private void rejectObservedPacket() {
            if (avc != null) {
                avc.rejectPacket();
            }
        }

        /**
         * Processes one TS packet in the received RTP payload.
         *
         * @param packet RTP datagram bytes
         * @param offset start of the TS packet in the datagram
         */
        private void pushTs(byte[] packet, int offset) {
            if ((packet[offset] & 0xFF) != 0x47) {
                rejectObservedPacket();
                return;
            }
            int pid = ((packet[offset + 1] & 0x1F) << 8) | (packet[offset + 2] & 0xFF);
            boolean pusi = (packet[offset + 1] & 0x40) != 0;
            int adapt = (packet[offset + 3] >> 4) & 0x3;
            int payload = offset + 4;
            int packetEnd = offset + 188;
            int adaptLen = 0;
            if (adapt == 2 || adapt == 3) {
                adaptLen = packet[payload] & 0xFF;
                payload += 1 + adaptLen;
            }
            AvcObservation observation = avc;
            boolean attributable = observation != null && observation.packetAccepted;
            if (attributable) {
                if ((packet[offset + 1] & 0x80) != 0 || (packet[offset + 3] & 0xC0) != 0
                        || adapt == 0 || (adapt == 2 ? pusi || payload != packetEnd : payload >= packetEnd)
                        || (adaptLen > 0 && !intactAdaptation(packet, offset + 5, payload))
                        || (adapt != 2 && !pusi && (pid == 0 || pid == pmtPid))) {
                    observation.rejectPacket();
                    attributable = false;
                } else if (pid == observation.avcPid) {
                    attributable = observation.acceptVideoCounter(packet[offset + 3] & 0x0F, adapt != 2);
                }
            }
            if (adapt == 2 || payload >= packetEnd) {
                return;
            }
            if (pid == 0 && pusi) {
                parsePsi(packet, payload, packetEnd, true, attributable);
                return;
            }
            if (pid == pmtPid && pusi) {
                parsePsi(packet, payload, packetEnd, false, attributable);
                return;
            }
            if (pid == audioPid && audioPid >= 0) {
                int continuity = packet[offset + 3] & 0x0F;
                if ((packet[offset + 1] & 0x80) != 0 || (audioContinuity >= 0
                        && continuity != ((audioContinuity + 1) & 0x0F))) {
                    audioPesOpen = false;
                    audioPes.reset();
                }
                audioContinuity = continuity;
                if ((packet[offset + 1] & 0x80) == 0 && (pusi || audioPesOpen)) {
                    pushAudioTs(packet, payload, packetEnd, pusi);
                }
                return;
            }
            if (pid != videoPid || videoPid < 0) {
                return;
            }
            if (pusi) {
                if (payload + 9 > packetEnd || packet[payload] != 0 || packet[payload + 1] != 0
                        || packet[payload + 2] != 1) {
                    finishPes(NO_WITNESS_STREAM_ID);
                    return;
                }
                int pesLen = readUnsignedShort(packet, payload + 4);
                int headerStart = payload + 6;
                int headerLen = packet[headerStart + 2] & 0xFF;
                int data = headerStart + 3 + headerLen;
                int declaredPayloadBytes = pesLen - 3 - headerLen;
                int stuffingBytes = INVALID_PES_HEADER;
                if (attributable && pid == observation.avcPid && data <= packetEnd
                        && (pesLen == 0 || (declaredPayloadBytes > 0 && declaredPayloadBytes >= packetEnd - data))) {
                    stuffingBytes = videoPesHeaderStuffingBytes(packet, headerStart, data);
                }
                boolean intactHeader = stuffingBytes != INVALID_PES_HEADER;
                // Apply the stuffing limit to unbounded attribution without changing bounded observation.
                int witnessStreamId = intactHeader && stuffingBytes <= MAX_PES_HEADER_STUFFING_BYTES
                        ? packet[payload + 3] & 0xFF : NO_WITNESS_STREAM_ID;
                finishPes(witnessStreamId);
                pes.reset();
                pesOpen = true;
                pesNeed = Math.max(declaredPayloadBytes, 0);
                if (avc != null && intactHeader && (pesLen != 0 || witnessStreamId != NO_WITNESS_STREAM_ID)) {
                    avc.pesEpoch = avc.epoch;
                    avc.pesStreamId = witnessStreamId;
                }
                appendPes(packet, data, packetEnd);
                return;
            }
            if (pesOpen) {
                appendPes(packet, payload, packetEnd);
            }
        }

        /**
         * Appends video payload bytes and finishes a bounded PES once its declared payload is present.
         *
         * @param packet RTP datagram bytes
         * @param from start of the video payload to append
         * @param to exclusive end of the TS packet
         */
        private void appendPes(byte[] packet, int from, int to) {
            if (from >= to) {
                if (pesNeed > 0 && pes.size() >= pesNeed) {
                    finishPes(NO_WITNESS_STREAM_ID);
                }
                return;
            }
            int take = to - from;
            if (pesNeed > 0) {
                int remain = pesNeed - pes.size();
                if (remain <= 0) {
                    finishPes(NO_WITNESS_STREAM_ID);
                    return;
                }
                if (take > remain) {
                    // The TS adaptation field, not the PES payload, must carry transport stuffing.
                    if (avc != null) {
                        avc.pesEpoch = 0;
                    }
                    take = remain;
                }
            }
            pes.write(packet, from, take);
            if (pesNeed > 0 && pes.size() >= pesNeed) {
                finishPes(NO_WITNESS_STREAM_ID);
            }
        }

        /**
         * Queues the open video PES for playback and reports it only if attributable and complete.
         *
         * @param nextStreamId stream ID of a qualifying next header, or {@link #NO_WITNESS_STREAM_ID} if none
         */
        private void finishPes(int nextStreamId) {
            if (!pesOpen) {
                return;
            }
            pesOpen = false;
            byte[] au = pes.toByteArray();
            int expected = pesNeed;
            pes.reset();
            pesNeed = -1;
            if (au.length > 0) {
                units.add(au);
            }
            if (avc != null) {
                int epoch = avc.pesEpoch;
                avc.pesEpoch = 0;
                boolean complete = expected > 0 ? au.length == expected
                        : nextStreamId != NO_WITNESS_STREAM_ID && nextStreamId == avc.pesStreamId
                                && au.length >= 65_536 && au.length <= MAX_AVC_OBSERVATION_BYTES;
                if (epoch > 0 && complete) {
                    try {
                        avc.observer.onCompleteAvc(epoch, au);
                    } catch (Exception ignored) {
                        Log.w("MiraxDemux", "Disabling AVC observer after callback failure");
                        avc = null;
                    }
                }
            }
        }

        /**
         * Reassembles one LPCM PES on the advertised audio PID.
         *
         * @param packet RTP bytes containing the TS packet
         * @param payload first byte after the TS header/adaptation field
         * @param packetEnd exclusive end of the TS packet
         * @param pusi whether this TS packet starts a new PES
         */
        private void pushAudioTs(byte[] packet, int payload, int packetEnd, boolean pusi) {
            if (pusi) {
                audioPesOpen = false;
                audioPes.reset();
                if (payload + 9 > packetEnd || (packet[payload] & 0xFF) != 0
                        || (packet[payload + 1] & 0xFF) != 0
                        || (packet[payload + 2] & 0xFF) != 1
                        || (packet[payload + 3] & 0xFF) != 0xBD) {
                    return;
                }
                int pesLen = ((packet[payload + 4] & 0xFF) << 8) | (packet[payload + 5] & 0xFF);
                int headerLen = packet[payload + 8] & 0xFF;
                int data = payload + 9 + headerLen;
                audioPesNeed = pesLen - 3 - headerLen;
                if (pesLen == 0 || audioPesNeed <= 0 || data > packetEnd) {
                    return;
                }
                audioPesOpen = true;
                payload = data;
            }
            if (audioPesOpen) {
                int take = Math.min(packetEnd - payload, audioPesNeed - audioPes.size());
                if (take > 0) {
                    audioPes.write(packet, payload, take);
                }
                if (audioPes.size() == audioPesNeed) {
                    byte[] frame = audioPes.toByteArray();
                    audioPesOpen = false;
                    audioPes.reset();
                    if (frame.length < 4 || (frame[0] & 0xFF) != 0xA0
                            || (frame[1] & 0xFF) == 0 || (frame[3] & 0xFF) != 0x11
                            || frame.length != 4 + (frame[1] & 0xFF) * 320) {
                        return;
                    }
                    byte[] pcm = new byte[frame.length - 4];
                    for (int i = 4; i < frame.length; i += 2) {
                        pcm[i - 4] = frame[i + 1];
                        pcm[i - 3] = frame[i];
                    }
                    audioUnits.add(pcm);
                }
            }
        }

        private void parsePsi(byte[] packet, int payload, int packetEnd, boolean pat, boolean attributable) {
            int pointer = packet[payload] & 0xFF;
            int start = payload + 1 + pointer;
            if (start + 3 >= packetEnd) {
                if (attributable) {
                    avc.rejectMap(pat);
                }
                return;
            }
            int tableId = packet[start] & 0xFF;
            int sectionLen = ((packet[start + 1] & 0x0F) << 8) | (packet[start + 2] & 0xFF);
            int sectionEnd = start + 3 + sectionLen;
            boolean intact = attributable && tableId == (pat ? 0x00 : 0x02)
                    && isStuffing(packet, payload + 1, start)
                    && (pat || pmtPid == avc.pmtPid) && intactPsi(packet, start, sectionEnd, packetEnd, pat);
            if (attributable && !intact) {
                avc.rejectMap(pat);
            }
            if (sectionEnd > packetEnd) {
                sectionEnd = packetEnd;
            }
            if (pat) {
                if (tableId != 0x00) {
                    return;
                }
                int pos = start + 8;
                if (pos + 4 <= sectionEnd) {
                    int program = readUnsignedShort(packet, pos);
                    int pid = ((packet[pos + 2] & 0x1F) << 8) | (packet[pos + 3] & 0xFF);
                    if (program != 0) {
                        pmtPid = pid;
                    }
                    if (intact) {
                        if (program != 0 && validProgramPid(pid) && (packet[pos + 2] & 0xE0) == 0xE0) {
                            avc.acceptPat(program, pid, readInt(packet, sectionEnd - 4));
                        } else {
                            avc.rejectMap(true);
                        }
                    }
                }
                return;
            }
            if (tableId != 0x02 || start + 12 >= packetEnd) {
                return;
            }
            int infoLen = ((packet[start + 10] & 0x0F) << 8) | (packet[start + 11] & 0xFF);
            int pos = start + 12 + infoLen;
            int bodyEnd = sectionEnd - 4;
            intact = intact && readUnsignedShort(packet, start + 3) == avc.program
                    && (packet[start + 8] & 0xE0) == 0xE0 && (packet[start + 10] & 0xF0) == 0xF0
                    && pos <= bodyEnd && intactDescriptors(packet, start + 12, pos);
            if (intact) {
                avc.seenEsPids.clear();
            }
            int videoType = -1;
            while (pos + 5 <= bodyEnd && pos + 5 <= packetEnd) {
                int streamType = packet[pos] & 0xFF;
                int pid = ((packet[pos + 1] & 0x1F) << 8) | (packet[pos + 2] & 0xFF);
                int esLen = ((packet[pos + 3] & 0x0F) << 8) | (packet[pos + 4] & 0xFF);
                int next = pos + 5 + esLen;
                if (intact) {
                    intact = validProgramPid(pid) && pid != pmtPid && !avc.seenEsPids.get(pid)
                            && (packet[pos + 1] & 0xE0) == 0xE0 && (packet[pos + 3] & 0xF0) == 0xF0
                            && next <= bodyEnd && intactDescriptors(packet, pos + 5, next);
                    avc.seenEsPids.set(pid);
                }
                if (streamType == 0x1B || streamType == 0x24) {
                    videoPid = pid;
                    if (intact) {
                        intact = videoType == -1;
                        videoType = streamType;
                    }
                } else if (streamType == 0x83) {
                    audioPid = pid;
                }
                pos = next;
            }
            if (attributable) {
                if (intact && pos == bodyEnd && videoType == 0x1B) {
                    avc.acceptPmt(videoPid, readInt(packet, bodyEnd));
                } else {
                    avc.rejectMap(false);
                }
            }
        }

        private static boolean intactAdaptation(byte[] packet, int start, int end) {
            int flags = packet[start] & 0xFF;
            // shortcut: Skip adaptation extensions; extend if a source needs their nested fields.
            if ((flags & 0x81) != 0) {
                return false;
            }
            int pos = start + 1 + 6 * Integer.bitCount(flags & 0x18) + ((flags & 0x04) != 0 ? 1 : 0);
            if ((flags & 0x02) != 0) {
                if (pos >= end) {
                    return false;
                }
                pos += 1 + (packet[pos] & 0xFF);
            }
            return pos <= end && isStuffing(packet, pos, end);
        }

        /**
         * Validates the supported video PES header and counts its stuffing separately from timestamps.
         *
         * @param packet RTP bytes containing the PES header
         * @param header offset of the PES flags after the packet length field
         * @param data start of the media payload, already checked against the TS packet end
         * @return stuffing byte count, or {@link #INVALID_PES_HEADER} on validation failure
         */
        private static int videoPesHeaderStuffingBytes(byte[] packet, int header, int data) {
            int flags = packet[header + 1] & 0xFF;
            int ptsDts = flags >> 6;
            int timestamps = header + 3;
            int timestampBytes = ptsDts == 3 ? 10 : (ptsDts == 2 ? 5 : 0);
            int stuffingStart = timestamps + timestampBytes;
            // shortcut: Only PTS/DTS optional fields are attributed; extend if a source needs others.
            if ((packet[header - 3] & 0xF0) != 0xE0 || (packet[header] & 0xF0) != 0x80
                    || (flags & 0x3F) != 0 || ptsDts == 1 || stuffingStart > data) {
                return INVALID_PES_HEADER;
            }
            boolean intact = (ptsDts == 0 || intactTimestamp(packet, timestamps, ptsDts))
                    && (ptsDts != 3 || intactTimestamp(packet, timestamps + 5, 1))
                    && isStuffing(packet, stuffingStart, data);
            return intact ? data - stuffingStart : INVALID_PES_HEADER;
        }

        private static boolean intactTimestamp(byte[] packet, int start, int prefix) {
            return (packet[start] & 0xF1) == ((prefix << 4) | 1)
                    && (packet[start + 2] & packet[start + 4] & 1) != 0;
        }

        private static boolean intactPsi(byte[] packet, int start, int end, int packetEnd, boolean pat) {
            // shortcut: Only complete single-program, single-section PSI is attributed; extend with PSI reassembly.
            if (end > packetEnd || end - start < 16 || (pat && end - start != 16)
                    || (packet[start + 1] & 0xF0) != 0xB0 || (packet[start + 5] & 0xC1) != 0xC1
                    || packet[start + 6] != 0 || packet[start + 7] != 0 || !isStuffing(packet, end, packetEnd)) {
                return false;
            }
            int crc = -1;
            for (int i = start; i < end; i++) {
                crc ^= (packet[i] & 0xFF) << 24;
                for (int bit = 0; bit < 8; bit++) {
                    crc = (crc << 1) ^ (crc < 0 ? 0x04C11DB7 : 0);
                }
            }
            return crc == 0;
        }

        private static boolean intactDescriptors(byte[] packet, int start, int end) {
            while (start + 2 <= end) {
                start += 2 + (packet[start + 1] & 0xFF);
            }
            return start == end;
        }

        private static boolean isStuffing(byte[] packet, int start, int end) {
            for (int i = start; i < end; i++) {
                if (packet[i] != (byte) 0xFF) {
                    return false;
                }
            }
            return true;
        }

        private static boolean validProgramPid(int pid) {
            return pid >= 0x10 && pid < 0x1FFF;
        }

        private static int readUnsignedShort(byte[] packet, int offset) {
            return ((packet[offset] & 0xFF) << 8) | (packet[offset + 1] & 0xFF);
        }

        private static int readInt(byte[] packet, int offset) {
            return (readUnsignedShort(packet, offset) << 16) | readUnsignedShort(packet, offset + 2);
        }

        /** Tracks attribution only; media bytes and delivery remain owned by the demux. */
        private static final class AvcObservation {
            final AvcObserver observer;
            final BitSet seenEsPids = new BitSet(0x2000);
            int epoch;
            int ssrc;
            int sequence = -1;
            boolean allowSequenceRestart;
            boolean packetAccepted;
            int program;
            int pmtPid = -1;
            int patCrc;
            int avcPid = -1;
            int pmtCrc;
            int videoCounter = -1;
            int pesEpoch;
            int pesStreamId;

            AvcObservation(AvcObserver observer) {
                this.observer = observer;
            }

            void acceptRtp(byte[] packet, int epoch) {
                int packetSsrc = readInt(packet, 8);
                if (this.epoch != epoch) {
                    rejectPacket();
                    this.epoch = epoch;
                    ssrc = packetSsrc;
                    sequence = -1;
                }
                if (ssrc != packetSsrc) {
                    rejectPacket();
                    return;
                }
                int next = readUnsignedShort(packet, 2);
                int advance = (next - sequence) & 0xFFFF;
                // Late or duplicate datagrams must not move the anchor backward.
                if (sequence >= 0 && (advance == 0 || advance >= 0x8000)) {
                    rejectPacket();
                    return;
                }
                boolean gap = sequence >= 0 && advance != 1 && !allowSequenceRestart;
                sequence = next;
                allowSequenceRestart = false;
                if (gap) {
                    rejectPacket();
                } else {
                    packetAccepted = true;
                }
            }

            void rejectPacket() {
                packetAccepted = false;
                rejectMap(true);
            }

            void rejectMap(boolean pat) {
                if (pat) {
                    pmtPid = -1;
                }
                avcPid = -1;
                videoCounter = -1;
                pesEpoch = 0;
            }

            void acceptPat(int program, int pid, int crc) {
                if (this.program != program || pmtPid != pid || patCrc != crc) {
                    rejectMap(false);
                    this.program = program;
                    pmtPid = pid;
                    patCrc = crc;
                }
            }

            void acceptPmt(int pid, int crc) {
                if (avcPid != pid || pmtCrc != crc) {
                    rejectMap(false);
                    avcPid = pid;
                    pmtCrc = crc;
                }
            }

            boolean acceptVideoCounter(int counter, boolean payload) {
                boolean contiguous = videoCounter < 0 || ((videoCounter + (payload ? 1 : 0)) & 0x0F) == counter;
                videoCounter = counter;
                if (!contiguous) {
                    pesEpoch = 0;
                }
                return contiguous;
            }
        }
    }
}
