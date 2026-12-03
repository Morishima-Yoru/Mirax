package me.trinitrix.mirax.wfd.rtsp;

import java.io.ByteArrayOutputStream;
import java.util.ArrayDeque;
import java.util.Arrays;

/** Pulls H.264 access units and LPCM audio out of Wi-Fi Display RTP (MP2T, payload type 33). */
public final class MpegTsDepacketizer {
    /** One LPCM payload and its optional source-clock provenance. */
    public static final class AudioSample {
        public final byte[] bytes;
        public final Long sourcePts90k;

        /** @param bytes little-endian PCM; @param sourcePts90k valid 33-bit ticks, or null. */
        public AudioSample(byte[] bytes, Long sourcePts90k) {
            this.bytes = bytes;
            this.sourcePts90k = sourcePts90k;
        }
    }

    /**
     * One reassembled video PES sample with diagnostic provenance.
     *
     * <p>A sample is one PES payload, not proof of a single displayed frame.
     * Codec reordering, splits, or repeats may break any 1:1 PES-to-frame mapping.
     */
    public static final class VideoPesSample {
        /** Raw H.264 bytes of this PES payload (PES header excluded). */
        public final byte[] bytes;
        /**
         * PES PTS in 90 kHz ticks, or null when missing or malformed.
         *
         * <p>33-bit wrap is legitimate and stays numeric; no absolute time is inferred.
         */
        public final Long sourcePts90k;
        /** RTP sequence of the first TS fragment of this PES. */
        public final int rtpFirstSeq;
        /** RTP sequence of the last TS fragment of this PES. */
        public final int rtpLastSeq;
        /** RTP timestamp of the first TS fragment of this PES. */
        public final long rtpFirstTimestamp;
        /** RTP timestamp of the last TS fragment of this PES. */
        public final long rtpLastTimestamp;
        /** Count of video TS continuity gaps/duplicates observed inside this PES. */
        public final int continuityAnomalies;
        /**
         * True when this PES started with a continuity gap relative to the
         * previously observed video TS packet.
         *
         * <p>This describes the boundary before this PES, not corruption inside it.
         */
        public final boolean boundaryGap;
        /**
         * True when a declared PES length was cut short by a new PUSI or by a
         * bounded read before all declared payload bytes arrived.
         *
         * <p>False means merely not known truncated, NOT guaranteed complete: an
         * unbounded PES (declared length 0) can never prove completeness.
         */
        public final boolean truncated;
        /** True when any TS fragment of this PES had the transport error bit set. */
        public final boolean transportError;
        /**
         * First userspace receive timestamp of this PES in {@code System.nanoTime} units,
         * or null when the caller did not supply one.
         */
        public final Long firstArrivalNanoTime;
        /**
         * Last userspace receive timestamp of this PES in {@code System.nanoTime} units,
         * or null when the caller did not supply one.
         */
        public final Long lastArrivalNanoTime;

        /**
         * Creates one video PES sample.
         *
         * @param bytes raw H.264 bytes
         * @param sourcePts90k PES PTS in 90 kHz ticks, or null
         * @param rtpFirstSeq first RTP sequence number
         * @param rtpLastSeq last RTP sequence number
         * @param rtpFirstTimestamp first RTP timestamp
         * @param rtpLastTimestamp last RTP timestamp
         * @param continuityAnomalies continuity gap/duplicate count inside this PES
         * @param boundaryGap whether a continuity gap preceded this PES
         * @param truncated whether a declared PES length was cut short
         * @param transportError whether TEI was observed
         * @param firstArrivalNanoTime first receive timestamp, or null when unknown
         * @param lastArrivalNanoTime last receive timestamp, or null when unknown
         */
        public VideoPesSample(
                byte[] bytes,
                Long sourcePts90k,
                int rtpFirstSeq,
                int rtpLastSeq,
                long rtpFirstTimestamp,
                long rtpLastTimestamp,
                int continuityAnomalies,
                boolean boundaryGap,
                boolean truncated,
                boolean transportError,
                Long firstArrivalNanoTime,
                Long lastArrivalNanoTime) {
            this.bytes = bytes;
            this.sourcePts90k = sourcePts90k;
            this.rtpFirstSeq = rtpFirstSeq;
            this.rtpLastSeq = rtpLastSeq;
            this.rtpFirstTimestamp = rtpFirstTimestamp;
            this.rtpLastTimestamp = rtpLastTimestamp;
            this.continuityAnomalies = continuityAnomalies;
            this.boundaryGap = boundaryGap;
            this.truncated = truncated;
            this.transportError = transportError;
            this.firstArrivalNanoTime = firstArrivalNanoTime;
            this.lastArrivalNanoTime = lastArrivalNanoTime;
        }
    }
    private int videoPid = -1;
    private int audioPid = -1;
    private int pmtPid = -1;
    private final ByteArrayOutputStream pes = new ByteArrayOutputStream();
    private int pesNeed = -1;
    private boolean pesOpen = false;
    private final ArrayDeque<VideoPesSample> units = new ArrayDeque<VideoPesSample>();
    private int videoContinuity = -1;
    private int pesRtpFirstSeq;
    private int pesRtpLastSeq;
    private long pesRtpFirstTimestamp;
    private long pesRtpLastTimestamp;
    private Long pesSourcePts;
    private int pesContinuityAnomalies;
    private boolean pesBoundaryGap;
    private int pesTransportErrors;
    /** Audio-only scratch buffer that copies endian-swapped PCM without a staging array. */
    private static final class AudioPesStream extends ByteArrayOutputStream {
        /**
         * Validates the reassembled frame exactly as before, then fills one owned
         * PCM array directly from this scratch buffer.
         *
         * @return swap-filled PCM, or null when the header/size check fails.
         */
        byte[] copyPcm() {
            if (count < 4 || (buf[0] & 0xFF) != 0xA0
                    || (buf[1] & 0xFF) == 0 || (buf[3] & 0xFF) != 0x11
                    || count != 4 + (buf[1] & 0xFF) * 320) {
                return null;
            }
            byte[] pcm = new byte[count - 4];
            for (int i = 4; i < count; i += 2) {
                pcm[i - 4] = buf[i + 1];
                pcm[i - 3] = buf[i];
            }
            return pcm;
        }
    }

    private Long pesFirstArrivalNanos;
    private Long pesLastArrivalNanos;
    private final AudioPesStream audioPes = new AudioPesStream();
    private int audioPesNeed = -1;
    private boolean audioPesOpen = false;
    private Long audioPesSourcePts = null;
    private int audioContinuity = -1;
    private final ArrayDeque<AudioSample> audioUnits = new ArrayDeque<AudioSample>();

    /** Why one audio PES was discarded; counters only, no format change. */
    public enum AudioDropReason {
        TEI_RESET, CC_RESET, BAD_STARTCODE, BAD_LENGTH, BAD_LPCM_HEADER, UNKNOWN_PID
    }

    /** Rate-limited drop observer; invoked at most once per reason per 10 seconds. */
    public interface AudioDropListener {
        void onAudioDrop(AudioDropReason reason, long total);
    }

    private final long[] audioDropCounts = new long[AudioDropReason.values().length];
    private final long[] audioDropLastNoteMs = new long[AudioDropReason.values().length];
    private AudioDropListener audioDropListener;
    private long clockMs = -1L;

    /** Sets the drop observer; null detaches. */
    public void setAudioDropListener(AudioDropListener listener) {
        this.audioDropListener = listener;
    }

    /** Overrides the rate-limit clock for tests; negative restores wall clock. */
    public void setClockMsForTest(long value) {
        this.clockMs = value;
    }

    /** @return total drops for one reason since construction. */
    public long audioDropCount(AudioDropReason reason) {
        return audioDropCounts[reason.ordinal()];
    }

    private void noteAudioDrop(AudioDropReason reason) {
        long total = ++audioDropCounts[reason.ordinal()];
        AudioDropListener listener = audioDropListener;
        if (listener == null) {
            return;
        }
        long now = clockMs >= 0 ? clockMs : System.currentTimeMillis();
        long last = audioDropLastNoteMs[reason.ordinal()];
        if (total == 1 || now - last >= 10_000L) {
            audioDropLastNoteMs[reason.ordinal()] = now;
            listener.onAudioDrop(reason, total);
        }
    }

    public void pushRtp(byte[] packet, int length) {
        pushRtp(packet, length, null);
    }

    /**
     * Pushes one RTP datagram with an optional userspace receive timestamp.
     *
     * @param packet RTP datagram bytes
     * @param length valid prefix length of {@code packet}
     * @param arrivalNanoTime {@code System.nanoTime} value captured by the caller at
     *     receive time, or null when unknown; negative values are kept as-is
     */
    public void pushRtp(byte[] packet, int length, Long arrivalNanoTime) {
        if (packet == null || length < 12) {
            return;
        }
        int version = (packet[0] >> 6) & 0x3;
        if (version != 2) {
            return;
        }
        boolean padding = ((packet[0] >> 5) & 1) != 0;
        boolean extension = ((packet[0] >> 4) & 1) != 0;
        int csrc = packet[0] & 0x0F;
        int payloadType = packet[1] & 0x7F;
        if (payloadType != 33) {
            return;
        }
        int offset = 12 + csrc * 4;
        if (extension) {
            if (offset + 4 > length) {
                return;
            }
            int extLen = ((packet[offset + 2] & 0xFF) << 8) | (packet[offset + 3] & 0xFF);
            offset += 4 + extLen * 4;
        }
        int end = length;
        if (padding) {
            int pad = packet[length - 1] & 0xFF;
            end -= pad;
        }
        int rtpSeq = ((packet[2] & 0xFF) << 8) | (packet[3] & 0xFF);
        long rtpTimestamp =
                ((packet[4] & 0xFFL) << 24)
                        | ((packet[5] & 0xFFL) << 16)
                        | ((packet[6] & 0xFFL) << 8)
                        | (packet[7] & 0xFFL);
        while (offset + 188 <= end) {
            pushTs(packet, offset, rtpSeq, rtpTimestamp, arrivalNanoTime);
            offset += 188;
        }
    }

    public byte[] poll() {
        VideoPesSample sample = units.poll();
        return sample == null ? null : sample.bytes;
    }

    /**
     * Pops the next reassembled video PES with its provenance.
     *
     * @return next sample, or null when the queue is empty
     */
    public VideoPesSample pollSample() {
        return units.poll();
    }

    /** @return 48 kHz stereo signed PCM in Android's little-endian byte order, or null. */
    public byte[] pollAudio() {
        AudioSample sample = pollAudioSample();
        return sample == null ? null : sample.bytes;
    }

    /** @return next audio payload with metadata, consuming the same queue as pollAudio. */
    public AudioSample pollAudioSample() {
        return audioUnits.poll();
    }

    private void pushTs(byte[] packet, int offset, int rtpSeq, long rtpTimestamp, Long arrivalNanoTime) {
        if ((packet[offset] & 0xFF) != 0x47) {
            return;
        }
        int pidAndFlags = packet[offset + 1];
        int pid = ((pidAndFlags & 0x1F) << 8) | (packet[offset + 2] & 0xFF);
        boolean pusi = (pidAndFlags & 0x40) != 0;
        int adaptationAndContinuity = packet[offset + 3];
        int adapt = (adaptationAndContinuity >> 4) & 0x3;
        int payload = offset + 4;
        int packetEnd = offset + 188;
        if (adapt == 2 || adapt == 3) {
            if (payload >= packetEnd) {
                return;
            }
            int adaptLen = packet[payload] & 0xFF;
            payload += 1 + adaptLen;
        }
        if (adapt == 2 || payload >= packetEnd) {
            return;
        }
        if (pid == 0 && pusi) {
            parsePsi(packet, payload, packetEnd, true);
            return;
        }
        if (pid == pmtPid && pusi) {
            parsePsi(packet, payload, packetEnd, false);
            return;
        }
        if (pid == audioPid && audioPid >= 0) {
            int continuity = adaptationAndContinuity & 0x0F;
            boolean audioTei = (packet[offset + 1] & 0x80) != 0;
            boolean ccReset = audioContinuity >= 0
                    && continuity != ((audioContinuity + 1) & 0x0F);
            if (audioTei || ccReset) {
                if (audioPesOpen || audioPes.size() > 0) {
                    noteAudioDrop(audioTei ? AudioDropReason.TEI_RESET : AudioDropReason.CC_RESET);
                }
                audioPesOpen = false;
                audioPes.reset();
            }
            audioContinuity = continuity;
            if (!audioTei && (pusi || audioPesOpen)) {
                pushAudioTs(packet, payload, packetEnd, pusi);
            }
            return;
        }
        if (pid != videoPid || videoPid < 0) {
            return;
        }
        int videoContinuityNow = adaptationAndContinuity & 0x0F;
        boolean videoTei = (packet[offset + 1] & 0x80) != 0;
        if (pusi) {
            finishPes();
            boolean boundaryGap = videoContinuity >= 0
                    && videoContinuityNow != ((videoContinuity + 1) & 0x0F);
            videoContinuity = videoContinuityNow;
            if (payload + 6 > packetEnd) {
                return;
            }
            if ((packet[payload] & 0xFF) != 0 || (packet[payload + 1] & 0xFF) != 0
                    || (packet[payload + 2] & 0xFF) != 1) {
                return;
            }
            int pesLen = ((packet[payload + 4] & 0xFF) << 8) | (packet[payload + 5] & 0xFF);
            int headerStart = payload + 6;
            if (headerStart + 3 > packetEnd) {
                return;
            }
            int headerLen = packet[headerStart + 2] & 0xFF;
            int data = headerStart + 3 + headerLen;
            Long pts = parseSourcePts(packet, headerStart, packetEnd);
            pes.reset();
            pesOpen = true;
            pesNeed = pesLen == 0 ? 0 : pesLen - 3 - headerLen;
            if (pesNeed < 0) {
                pesNeed = 0;
            }
            pesRtpFirstSeq = rtpSeq;
            pesRtpLastSeq = rtpSeq;
            pesRtpFirstTimestamp = rtpTimestamp;
            pesRtpLastTimestamp = rtpTimestamp;
            pesSourcePts = pts;
            pesContinuityAnomalies = 0;
            pesBoundaryGap = boundaryGap;
            pesTransportErrors = videoTei ? 1 : 0;
            pesFirstArrivalNanos = arrivalNanoTime;
            pesLastArrivalNanos = arrivalNanoTime;
            appendPes(packet, data, packetEnd);
            return;
        }
        if (!pesOpen) {
            videoContinuity = videoContinuityNow;
            return;
        }
        if (videoContinuity >= 0 && videoContinuityNow != ((videoContinuity + 1) & 0x0F)) {
            pesContinuityAnomalies++;
        }
        videoContinuity = videoContinuityNow;
        if (videoTei) {
            pesTransportErrors++;
        }
        pesRtpLastSeq = rtpSeq;
        pesRtpLastTimestamp = rtpTimestamp;
        if (arrivalNanoTime != null) {
            pesLastArrivalNanos = arrivalNanoTime;
        }
        appendPes(packet, payload, packetEnd);
    }

    private void appendPes(byte[] packet, int from, int to) {
        if (from >= to) {
            if (pesNeed > 0 && pes.size() >= pesNeed) {
                finishPes();
            }
            return;
        }
        int take = to - from;
        if (pesNeed > 0) {
            int remain = pesNeed - pes.size();
            if (remain <= 0) {
                finishPes();
                return;
            }
            if (take > remain) {
                take = remain;
            }
        }
        pes.write(packet, from, take);
        if (pesNeed > 0 && pes.size() >= pesNeed) {
            finishPes();
        }
    }

    private void finishPes() {
        if (!pesOpen) {
            return;
        }
        pesOpen = false;
        byte[] au = pes.toByteArray();
        // Declared length known only when pesNeed > 0; short reads then mean cut off.
        boolean truncated = pesNeed > 0 && au.length < pesNeed;
        pes.reset();
        pesNeed = -1;
        if (au.length > 0) {
            units.add(
                    new VideoPesSample(
                            au,
                            pesSourcePts,
                            pesRtpFirstSeq,
                            pesRtpLastSeq,
                            pesRtpFirstTimestamp,
                            pesRtpLastTimestamp,
                            pesContinuityAnomalies,
                            pesBoundaryGap,
                            truncated,
                            pesTransportErrors > 0,
                            pesFirstArrivalNanos,
                            pesLastArrivalNanos));
        }
        pesSourcePts = null;
        pesContinuityAnomalies = 0;
        pesBoundaryGap = false;
        pesTransportErrors = 0;
        pesFirstArrivalNanos = null;
        pesLastArrivalNanos = null;
    }

    /**
     * Parses the PES PTS in 90 kHz ticks when present and well formed.
     *
     * <p>Returns null when PTS is absent, truncated, or has invalid marker bits.
     *
     * @param packet RTP bytes containing the TS packet
     * @param headerStart first PES optional header byte
     * @param packetEnd exclusive end of the TS packet
     * @return 33-bit PTS, or null
     */
    private Long parseSourcePts(byte[] packet, int headerStart, int packetEnd) {
        if (headerStart + 3 > packetEnd) {
            return null;
        }
        int flags2 = packet[headerStart + 1] & 0xFF;
        int headerLen = packet[headerStart + 2] & 0xFF;
        if ((flags2 & 0x80) == 0) {
            return null;
        }
        if (headerLen < 5 || headerStart + 3 + 5 > packetEnd) {
            return null;
        }
        int base = headerStart + 3;
        int b0 = packet[base] & 0xFF;
        int b1 = packet[base + 1] & 0xFF;
        int b2 = packet[base + 2] & 0xFF;
        int b3 = packet[base + 3] & 0xFF;
        int b4 = packet[base + 4] & 0xFF;
        if ((b0 >> 4) != 0x2 && (b0 >> 4) != 0x3) {
            return null;
        }
        if ((b0 & 1) != 1 || (b2 & 1) != 1 || (b4 & 1) != 1) {
            return null;
        }
        long pts = (((long) ((b0 >> 1) & 0x07)) << 30)
                | (((long) b1) << 22)
                | (((long) ((b2 >> 1) & 0x7F)) << 15)
                | (((long) b3) << 7)
                | ((long) ((b4 >> 1) & 0x7F));
        return pts;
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
                noteAudioDrop(AudioDropReason.BAD_STARTCODE);
                return;
            }
            int pesLen = ((packet[payload + 4] & 0xFF) << 8) | (packet[payload + 5] & 0xFF);
            int headerLen = packet[payload + 8] & 0xFF;
            int data = payload + 9 + headerLen;
            audioPesNeed = pesLen - 3 - headerLen;
            if (pesLen == 0 || audioPesNeed <= 0 || data > packetEnd) {
                noteAudioDrop(AudioDropReason.BAD_LENGTH);
                return;
            }
            int ptsDtsFlags = (packet[payload + 7] & 0xC0) >>> 6;
            int expectedPrefix = ptsDtsFlags == 2 ? 2 : 3;
            boolean validPtsHeader = (packet[payload + 6] & 0xC0) == 0x80
                    && (ptsDtsFlags == 2 || ptsDtsFlags == 3)
                    && headerLen >= (ptsDtsFlags == 3 ? 10 : 5)
                    && ((packet[payload + 9] & 0xF0) >>> 4) == expectedPrefix;
            audioPesSourcePts = validPtsHeader ? parseSourcePts(packet, payload + 6, packetEnd) : null;
            audioPesOpen = true;
            payload = data;
        }
        if (audioPesOpen) {
            int take = Math.min(packetEnd - payload, audioPesNeed - audioPes.size());
            if (take > 0) {
                audioPes.write(packet, payload, take);
            }
            if (audioPes.size() == audioPesNeed) {
                audioPesOpen = false;
                byte[] pcm = audioPes.copyPcm();
                audioPes.reset();
                if (pcm == null) {
                    noteAudioDrop(AudioDropReason.BAD_LPCM_HEADER);
                    return;
                }
                audioUnits.add(new AudioSample(pcm, audioPesSourcePts));
            }
        }
    }

    private void parsePsi(byte[] packet, int payload, int packetEnd, boolean pat) {
        if (payload >= packetEnd) {
            return;
        }
        int pointer = packet[payload] & 0xFF;
        int start = payload + 1 + pointer;
        if (start + 3 >= packetEnd) {
            return;
        }
        int tableId = packet[start] & 0xFF;
        int sectionLen = ((packet[start + 1] & 0x0F) << 8) | (packet[start + 2] & 0xFF);
        int sectionEnd = start + 3 + sectionLen;
        if (sectionEnd > packetEnd) {
            sectionEnd = packetEnd;
        }
        if (pat) {
            if (tableId != 0x00) {
                return;
            }
            int pos = start + 8;
            if (pos + 4 <= sectionEnd - 4 || pos + 4 <= sectionEnd) {
                if (pos + 4 <= start + 3 + sectionLen && pos + 4 <= packetEnd) {
                    int program = ((packet[pos] & 0xFF) << 8) | (packet[pos + 1] & 0xFF);
                    int pid = ((packet[pos + 2] & 0x1F) << 8) | (packet[pos + 3] & 0xFF);
                    if (program != 0) {
                        pmtPid = pid;
                    }
                }
            }
            return;
        }
        if (tableId != 0x02) {
            return;
        }
        if (start + 12 >= packetEnd) {
            return;
        }
        int infoLen = ((packet[start + 10] & 0x0F) << 8) | (packet[start + 11] & 0xFF);
        int pos = start + 12 + infoLen;
        boolean sawAudio = false;
        while (pos + 5 <= sectionEnd - 4 && pos + 5 <= packetEnd) {
            int streamType = packet[pos] & 0xFF;
            int pid = ((packet[pos + 1] & 0x1F) << 8) | (packet[pos + 2] & 0xFF);
            int esLen = ((packet[pos + 3] & 0x0F) << 8) | (packet[pos + 4] & 0xFF);
            if (streamType == 0x1B || streamType == 0x24) {
                videoPid = pid;
            } else if (streamType == 0x83) {
                audioPid = pid;
                sawAudio = true;
            }
            pos += 5 + esLen;
        }
        if (!sawAudio && audioPid < 0) {
            noteAudioDrop(AudioDropReason.UNKNOWN_PID);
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
