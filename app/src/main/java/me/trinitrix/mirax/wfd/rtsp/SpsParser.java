package me.trinitrix.mirax.wfd.rtsp;

import android.util.Log;

/**
 * Reads visible width and height out of an H.264 SPS NAL, including frame cropping.
 * Used to confirm the stream Windows actually sent.
 */
public final class SpsParser {
    public static final class Size {
        public final int width;
        public final int height;
        public final int frameNumBits;
        public final boolean frameMbsOnly;
        public final boolean separateColourPlane;
        public final int profileIdc;
        public final int levelIdc;
        /** Present fixed-rate progressive VUI timing; zero when absent or ambiguous. */
        public final long vuiNumUnitsInTick;
        public final long vuiTimeScale;
        public final boolean vuiFixedFrameRate;

        public Size(int width, int height) {
            this(width, height, 4, true, false, -1, -1, 0L, 0L, false);
        }

        private Size(int width, int height, int frameNumBits, boolean frameMbsOnly, boolean separateColourPlane,
                     int profileIdc, int levelIdc, long vuiNumUnitsInTick, long vuiTimeScale,
                     boolean vuiFixedFrameRate) {
            this.width = width;
            this.height = height;
            this.frameNumBits = frameNumBits;
            this.frameMbsOnly = frameMbsOnly;
            this.separateColourPlane = separateColourPlane;
            this.profileIdc = profileIdc;
            this.levelIdc = levelIdc;
            this.vuiNumUnitsInTick = vuiNumUnitsInTick;
            this.vuiTimeScale = vuiTimeScale;
            this.vuiFixedFrameRate = vuiFixedFrameRate;
        }
    }

    /** Verified whole progressive fps in 1..120, exact integer or exact 1000/1001 nominal; else 0. */
    public static int verifiedVuiFrameRate(Size info) {
        if (info == null || !info.vuiFixedFrameRate || info.vuiNumUnitsInTick <= 0L
                || info.vuiTimeScale <= 0L) {
            return 0;
        }
        long units = info.vuiNumUnitsInTick;
        long scale = info.vuiTimeScale;
        if (units > Long.MAX_VALUE / 2L) return 0;
        long perFrame = 2L * units;
        if (scale % perFrame == 0L) {
            long fps = scale / perFrame;
            return fps >= 1L && fps <= 120L ? (int) fps : 0;
        }
        if (perFrame > Long.MAX_VALUE / 1000L || scale > Long.MAX_VALUE / 1001L) return 0;
        long numerator = scale * 1001L;
        long denominator = perFrame * 1000L;
        if (numerator % denominator != 0L) return 0;
        long nominal = numerator / denominator;
        return nominal >= 1L && nominal <= 120L ? (int) nominal : 0;
    }

    private SpsParser() {}

    public static Size parseAnnexB(byte[] data) {
        if (data == null) {
            return null;
        }
        int i = 0;
        while (i + 4 < data.length) {
            int start = -1;
            int header = 0;
            if (data[i] == 0 && data[i + 1] == 0 && data[i + 2] == 1) {
                start = i + 3;
                header = 3;
            } else if (i + 4 < data.length
                    && data[i] == 0 && data[i + 1] == 0 && data[i + 2] == 0 && data[i + 3] == 1) {
                start = i + 4;
                header = 4;
            }
            if (start < 0) {
                i++;
                continue;
            }
            int next = start;
            while (next + 3 < data.length) {
                if (data[next] == 0 && data[next + 1] == 0
                        && (data[next + 2] == 1
                        || (data[next + 2] == 0 && next + 3 < data.length && data[next + 3] == 1))) {
                    break;
                }
                next++;
            }
            if (next + 3 >= data.length) {
                next = data.length;
            }
            int nalType = data[start] & 0x1F;
            if (nalType == 7) {
                Size size = parseNal(data, start, next - start);
                if (size != null) {
                    return size;
                }
            }
            if (header == 0) {
                i++;
            } else {
                i = next;
            }
        }
        return null;
    }

    private static final String TAG = "MiraxSps";

    /** Size lookup tolerates malformed optional VUI; binding callers use {@link #parseNalStrict}. */
    public static Size parseNal(byte[] nal, int off, int len) {
        return parseNal(nal, off, len, false);
    }

    /** Binding validation requires a complete VUI declaration when VUI is present. */
    public static Size parseNalStrict(byte[] nal, int off, int len) {
        return parseNal(nal, off, len, true);
    }

    private static Size parseNal(byte[] nal, int off, int len, boolean strictVui) {
        try {
            byte[] rbsp = ebspToRbsp(nal, off, len);
            int last = rbsp.length - 1;
            while (last >= 0 && rbsp[last] == 0) last--;
            if (last < 4) return null;
            // The stop bit and alignment zeros cannot supply missing SPS fields.
            int endBit = (last + 1) * 8 - Integer.numberOfTrailingZeros(rbsp[last] & 0xff) - 1;
            BitReader br = new BitReader(rbsp, endBit);
            int nalHeader = br.u(8);
            if ((nalHeader & 0x9F) != 7 || (nalHeader & 0x60) == 0) return null;
            int profile = br.u(8);
            if ((br.u(8) & 3) != 0) return null;
            int levelIdc = br.u(8);
            if (br.ue() > 31) return null;
            int chroma = 1;
            boolean separateColourPlane = false;
            if (isHighProfile(profile)) {
                chroma = br.ue();
                if (chroma > 3) return null;
                if (chroma == 3) separateColourPlane = br.u(1) == 1;
                if (br.ue() > 6 || br.ue() > 6) return null;
                br.u(1);
                if (br.u(1) == 1) {
                    int count = chroma != 3 ? 8 : 12;
                    for (int i = 0; i < count; i++) {
                        if (br.u(1) == 1) {
                            skipScalingList(br, i < 6 ? 16 : 64);
                        }
                    }
                }
            }
            int log2MaxFrameNumMinus4 = br.ue();
            if (log2MaxFrameNumMinus4 > 12) return null;
            int pocType = br.ue();
            if (pocType == 0) {
                if (br.ue() > 12) return null;
            } else if (pocType == 1) {
                br.u(1);
                br.se();
                br.se();
                int cycles = br.ue();
                if (cycles > 255) return null;
                for (int i = 0; i < cycles; i++) {
                    br.se();
                }
            } else if (pocType != 2) {
                return null;
            }
            if (br.ue() > 16) return null;
            br.u(1);
            int widthMbs = br.ue() + 1;
            int heightMaps = br.ue() + 1;
            boolean frameMbsOnly = br.u(1) == 1;
            if (!frameMbsOnly) br.u(1);
            br.u(1);
            int fieldsPerFrame = frameMbsOnly ? 1 : 2;
            long width = widthMbs * 16L;
            long height = heightMaps * 16L * fieldsPerFrame;
            if (br.u(1) == 1) {
                int left = br.ue();
                int right = br.ue();
                int top = br.ue();
                int bottom = br.ue();
                int cropX = 1;
                int cropY = 1;
                if (chroma == 1) {
                    cropX = 2;
                    cropY = 2;
                } else if (chroma == 2) {
                    cropX = 2;
                    cropY = 1;
                }
                width -= ((long) left + right) * cropX;
                height -= ((long) top + bottom) * cropY * fieldsPerFrame;
            }
            long vuiNumUnits = 0L;
            long vuiTimeScale = 0L;
            boolean vuiFixed = false;
            boolean vuiMalformed = false;
            if (br.u(1) == 1) {
                try {
                    VuiTiming timing = parseVui(br);
                    if (timing.present && frameMbsOnly && timing.fixedFrameRate && !timing.picStructPresent) {
                        vuiNumUnits = timing.numUnitsInTick;
                        vuiTimeScale = timing.timeScale;
                        vuiFixed = true;
                    }
                } catch (RuntimeException ex) {
                    Log.w(TAG, "Malformed SPS VUI; declared timing unusable", ex);
                    if (strictVui) return null;
                    // Sizes remain usable without optional VUI metadata.
                    vuiMalformed = true;
                }
            }
            if ((!vuiMalformed && br.hasBits()) || width <= 0 || height <= 0
                    || width > Integer.MAX_VALUE || height > Integer.MAX_VALUE) {
                return null;
            }
            return new Size((int) width, (int) height, log2MaxFrameNumMinus4 + 4, frameMbsOnly,
                separateColourPlane, profile, levelIdc, vuiNumUnits, vuiTimeScale, vuiFixed);
        } catch (RuntimeException ex) {
            return null;
        }
    }

    /** SPS fields shared by size lookup and slice attribution. */
    static final class SpsSize {
        final Size size;
        final int id;
        final boolean progressive;
        final int frameNumBits;
        final boolean separateColourPlane;
        final int qpBdOffsetY;
        final int pocLsbBits;
        final boolean pocDeltaPresent;

        SpsSize(Size size, int id, boolean progressive, int frameNumBits, boolean separateColourPlane,
                int qpBdOffsetY, int pocLsbBits, boolean pocDeltaPresent) {
            this.size = size;
            this.id = id;
            this.progressive = progressive;
            this.frameNumBits = frameNumBits;
            this.separateColourPlane = separateColourPlane;
            this.qpBdOffsetY = qpBdOffsetY;
            this.pocLsbBits = pocLsbBits;
            this.pocDeltaPresent = pocDeltaPresent;
        }
    }

    /** Reads through cropping and leaves the reader at vui_parameters_present_flag. */
    static SpsSize readSpsSize(BitReader br) {
        int nalHeader = br.u(8);
        if ((nalHeader & 0x9F) != 7 || (nalHeader & 0x60) == 0) {
            throw new IllegalStateException("SPS NAL header");
        }
        int profile = br.u(8);
        if ((br.u(8) & 3) != 0) {
            throw new IllegalStateException("SPS reserved bits");
        }
        br.u(8);
        int id = br.ue(31);
        int chroma = 1;
        boolean separateColourPlane = false;
        int qpBdOffsetY = 0;
        if (isHighProfile(profile)) {
            chroma = br.ue(3);
            separateColourPlane = chroma == 3 && br.u(1) == 1;
            qpBdOffsetY = 6 * br.ue(6);
            br.ue(6);
            br.u(1);
            if (br.u(1) == 1) {
                int count = chroma != 3 ? 8 : 12;
                for (int i = 0; i < count; i++) {
                    if (br.u(1) == 1) {
                        skipScalingList(br, i < 6 ? 16 : 64);
                    }
                }
            }
        } else if (profile != 66 && profile != 77 && profile != 88) {
            throw new IllegalStateException("SPS profile");
        }
        int frameNumBits = br.ue(12) + 4;
        int pocType = br.ue(2);
        int pocLsbBits = 0;
        boolean pocDeltaPresent = false;
        if (pocType == 0) {
            pocLsbBits = br.ue(12) + 4;
        } else if (pocType == 1) {
            pocDeltaPresent = br.u(1) == 0;
            br.se();
            br.se();
            int cycles = br.ue(255);
            for (int i = 0; i < cycles; i++) {
                br.se();
            }
        }
        br.ue(16);
        br.u(1);
        long width = (br.ue() + 1L) * 16;
        long heightMaps = br.ue() + 1L;
        boolean progressive = br.u(1) == 1;
        if (!progressive) {
            br.u(1);
        }
        int frameFactor = progressive ? 1 : 2;
        long height = heightMaps * 16 * frameFactor;
        if (width > Integer.MAX_VALUE || height > Integer.MAX_VALUE) {
            throw new IllegalStateException("SPS coded dimensions");
        }
        br.u(1);
        if (br.u(1) == 1) {
            long left = br.ue();
            long right = br.ue();
            long top = br.ue();
            long bottom = br.ue();
            int cropX = chroma == 1 || chroma == 2 ? 2 : 1;
            int cropY = chroma == 1 ? 2 : 1;
            width -= (left + right) * cropX;
            height -= (top + bottom) * cropY * frameFactor;
        }
        if (width <= 0 || height <= 0) {
            throw new IllegalStateException("SPS cropped dimensions");
        }
        return new SpsSize(new Size((int) width, (int) height), id, progressive, frameNumBits, separateColourPlane,
                qpBdOffsetY, pocLsbBits, pocDeltaPresent);
    }

    private static final class VuiTiming {
        final boolean present;
        final long numUnitsInTick;
        final long timeScale;
        final boolean fixedFrameRate;
        final boolean picStructPresent;

        VuiTiming(boolean present, long numUnitsInTick, long timeScale,
                  boolean fixedFrameRate, boolean picStructPresent) {
            this.present = present;
            this.numUnitsInTick = numUnitsInTick;
            this.timeScale = timeScale;
            this.fixedFrameRate = fixedFrameRate;
            this.picStructPresent = picStructPresent;
        }
    }

    /** Validates VUI structure and retains fixed progressive timing evidence. */
    private static VuiTiming parseVui(BitReader br) {
        if (br.u(1) == 1 && br.u(8) == 255) br.u(32); // Extended SAR.
        if (br.u(1) == 1) br.u(1); // Overscan.
        if (br.u(1) == 1) {
            br.u(4); // Video format and full-range flag.
            if (br.u(1) == 1) br.u(24); // Colour description.
        }
        if (br.u(1) == 1) {
            br.ue();
            br.ue();
        }
        boolean present = false;
        long numUnits = 0L;
        long timeScale = 0L;
        boolean fixed = false;
        if (br.u(1) == 1) {
            numUnits = br.u(32) & 0xffffffffL;
            timeScale = br.u(32) & 0xffffffffL;
            if (numUnits == 0L || timeScale == 0L) throw new IllegalStateException("zero timing");
            present = true;
            fixed = br.u(1) == 1;
        }
        boolean nalHrd = br.u(1) == 1;
        if (nalHrd) skipHrd(br);
        boolean vclHrd = br.u(1) == 1;
        if (vclHrd) skipHrd(br);
        if (nalHrd || vclHrd) {
            boolean lowDelay = br.u(1) == 1;
            if (lowDelay && fixed) throw new IllegalStateException("low delay fixed rate");
        }
        boolean picStructPresent = br.u(1) == 1;
        if (br.u(1) == 1) {
            br.u(1);
            for (int i = 0; i < 6; i++) br.ue();
        }
        return new VuiTiming(present, numUnits, timeScale, fixed, picStructPresent);
    }

    private static void skipHrd(BitReader br) {
        int count = br.ue() + 1;
        if (count > 32) throw new IllegalStateException("AVC cpb count");
        br.u(8);
        for (int i = 0; i < count; i++) {
            br.ue();
            br.ue();
            br.u(1);
        }
        br.u(20);
    }

    private static boolean isHighProfile(int profile) {
        switch (profile) {
            case 100:
            case 110:
            case 122:
            case 244:
            case 44:
            case 83:
            case 86:
            case 118:
            case 128:
            case 138:
            case 139:
            case 134:
            case 135:
                return true;
            default:
                return false;
        }
    }

    private static void skipScalingList(BitReader br, int size) {
        int last = 8;
        int next = 8;
        for (int j = 0; j < size; j++) {
            if (next != 0) {
                int delta = br.se();
                if (delta < -128 || delta > 127) {
                    throw new IllegalStateException("scaling list delta");
                }
                next = (last + delta + 256) % 256;
            }
            last = next == 0 ? last : next;
        }
    }

    static byte[] ebspToRbsp(byte[] nal, int off, int len) {
        return ebspToRbsp(nal, off, len, false);
    }

    static byte[] ebspToRbsp(byte[] nal, int off, int len, boolean strictEscapes) {
        if (off < 0 || len < 0 || len > nal.length - off) {
            throw new IllegalStateException("NAL bounds");
        }
        byte[] out = new byte[len];
        int n = 0;
        int zeros = 0;
        for (int i = 0; i < len; i++) {
            int b = nal[off + i] & 0xFF;
            if (zeros >= 2) {
                if (b == 3) {
                    if (strictEscapes && i + 1 < len && (nal[off + i + 1] & 0xFF) > 3) {
                        throw new IllegalStateException("invalid emulation prevention byte");
                    }
                    zeros = 0;
                    continue;
                }
                if (strictEscapes && b < 3) {
                    throw new IllegalStateException("unescaped NAL bytes");
                }
            }
            out[n++] = (byte) b;
            zeros = b == 0 ? zeros + 1 : 0;
        }
        if (n == len) {
            return out;
        }
        byte[] trimmed = new byte[n];
        System.arraycopy(out, 0, trimmed, 0, n);
        return trimmed;
    }

    static final class BitReader {
        private final byte[] data;
        private final int end;
        private int bit;

        BitReader(byte[] data) {
            this(data, data.length * 8);
        }

        BitReader(byte[] data, int end) {
            this.data = data;
            this.end = end;
        }

        boolean hasBits() {
            return bit < end;
        }

        int u(int n) {
            if (n > end - bit) throw new IllegalStateException("truncated");
            int v = 0;
            for (int i = 0; i < n; i++) {
                int byteIndex = bit >> 3;
                int shift = 7 - (bit & 7);
                v = (v << 1) | ((data[byteIndex] >> shift) & 1);
                bit++;
            }
            return v;
        }

        private long expGolomb() {
            int zeros = 0;
            while (u(1) == 0) {
                zeros++;
                if (zeros > 30) {
                    throw new IllegalStateException("exp-golomb");
                }
            }
            return (1L << zeros) - 1 + (u(zeros) & 0xFFFF_FFFFL);
        }

        int ue() {
            return ue(Integer.MAX_VALUE);
        }

        int ue(int max) {
            return (int) ue((long) max);
        }

        long ue(long max) {
            long value = expGolomb();
            if (value > max) {
                throw new IllegalStateException("unsigned exp-golomb range");
            }
            return value;
        }

        int se() {
            long code = expGolomb();
            long magnitude = (code + 1) / 2;
            long value = (code & 1) == 0 ? -magnitude : magnitude;
            if (value < Integer.MIN_VALUE || value > Integer.MAX_VALUE) {
                throw new IllegalStateException("signed exp-golomb range");
            }
            return (int) value;
        }

        boolean byteAligned() {
            return (bit & 7) == 0;
        }

        /** Detects data before the stop bit, excluding possible CABAC zero words. */
        boolean moreRbspData() {
            int last = data.length - 1;
            while (last >= 0 && data[last] == 0) {
                last--;
            }
            return last >= 0 && bit < last * 8L + 7 - Integer.numberOfTrailingZeros(data[last] & 0xFF);
        }

        void finishRbsp() {
            if (u(1) != 1 || u((8 - (bit & 7)) & 7) != 0 || (bit >> 3) != data.length) {
                throw new IllegalStateException("RBSP trailing bits");
            }
        }
    }
}
