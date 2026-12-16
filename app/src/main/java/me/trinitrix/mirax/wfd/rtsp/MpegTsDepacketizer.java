package me.trinitrix.mirax.wfd.rtsp;

import android.util.Log;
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

    /** Creates a depacketizer without an AVC observer. */
    public MpegTsDepacketizer() {
        this(null);
    }

    /**
     * Creates a depacketizer with an optional AVC observer.
     *
     * @param observer observer for complete, attributed AVC, or null
     */
    public MpegTsDepacketizer(AvcObserver observer) {
        avc = observer == null ? null : new AvcObservation(observer);
    }

    public void pushRtp(byte[] packet, int length) {
        pushRtp(packet, length, 0);
    }

    /**
     * Accepts an RTP packet with its caller-validated attribution.
     *
     * @param packet RTP datagram buffer
     * @param length number of datagram bytes in the buffer
     * @param epoch accepted-selection epoch, or a nonpositive value if unattributable
     */
    public void pushRtp(byte[] packet, int length, int epoch) {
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

    public byte[] poll() {
        return units.poll();
    }

    /** @return 48 kHz stereo signed PCM in Android's little-endian byte order, or null. */
    public byte[] pollAudio() {
        return audioUnits.poll();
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
