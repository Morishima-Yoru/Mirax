package me.trinitrix.mirax.wfd.rtsp;

import java.util.Arrays;

/**
 * Reads H.264 Annex B access units and validates SPS, PPS, and Slice headers.
 */
public final class SpsParser {
    public static final int MAX_NAL_SIZE = 2_000_000;
    private static final int MAX_BITS_PER_PARAM = 16_000_000;

    /** 2^31 - 1, the largest magnitude allowed for POC offsets (Section 7.4.2.1.1). */
    private static final long MAX_POC_OFFSET = 2_147_483_647L;
    /** Largest level-adaptive DPB size; MaxDpbFrames is Min(mbsRatio, 16) (Section A.3.1). */
    private static final long MAX_DPB_FRAMES_CAP = 16L;
    /** Largest bit_depth_luma_minus8 the syntax allows, so QpBdOffsetY <= 36. */
    private static final int MAX_BIT_DEPTH_LUMA_MINUS8 = 6;
    /** 7.4.2.2: chroma_qp_index_offset and second_chroma_qp_index_offset are -12..12. */
    private static final long MAX_CHROMA_QP_INDEX_OFFSET = 12L;

    public static final class Size {
        public final int width;
        public final int height;
        /** SPS profile_idc, or -1 when unknown. */
        public final int profileIdc;
        /** SPS level_idc, or -1 when unknown. */
        public final int levelIdc;

        public Size(int width, int height) {
            this(width, height, -1, -1);
        }

        public Size(int width, int height, int profileIdc, int levelIdc) {
            this.profileIdc = profileIdc;
            this.levelIdc = levelIdc;
            this.width = width;
            this.height = height;
        }
    }

    public static final class SpsInfo {
        public final int spsId;
        public final int profileIdc;
        public final int levelIdc;
        public final int width;
        public final int height;
        /** PicSizeInMapUnits for FMO cross-checks (Section 7.4.2.1.1). */
        public final int picSizeInMapUnits;
        /** chroma_format_idc, defaulted to 4:2:0 for profiles without the field. */
        public final int chromaFormatIdc;
        /** bit_depth_luma_minus8, 0 for profiles without the field. */
        public final int bitDepthLumaMinus8;
        public final byte[] rawNal;

        public SpsInfo(int spsId, int profileIdc, int levelIdc, int width, int height,
                       int picSizeInMapUnits, int chromaFormatIdc, int bitDepthLumaMinus8,
                       byte[] rawNal) {
            this.spsId = spsId;
            this.profileIdc = profileIdc;
            this.levelIdc = levelIdc;
            this.width = width;
            this.height = height;
            this.picSizeInMapUnits = picSizeInMapUnits;
            this.chromaFormatIdc = chromaFormatIdc;
            this.bitDepthLumaMinus8 = bitDepthLumaMinus8;
            this.rawNal = rawNal;
        }
    }

    public static final class PpsInfo {
        public final int ppsId;
        public final int spsId;
        /** FMO map units declared by slice_group_map_type 6, or 0 when absent. */
        public final int picSizeInMapUnits;
        /** pic_init_qp_minus26, needed for the SPS bit-depth bound of 7.4.2.2. */
        public final int picInitQpMinus26;
        /** pic_init_qs_minus26, same bound as pic_init_qp_minus26. */
        public final int picInitQsMinus26;

        public PpsInfo(int ppsId, int spsId, int picSizeInMapUnits, int picInitQpMinus26,
                       int picInitQsMinus26) {
            this.ppsId = ppsId;
            this.spsId = spsId;
            this.picSizeInMapUnits = picSizeInMapUnits;
            this.picInitQpMinus26 = picInitQpMinus26;
            this.picInitQsMinus26 = picInitQsMinus26;
        }
    }

    public static final class SliceHeaderInfo {
        public final int ppsId;
        public final int firstMbInSlice;
        public final int sliceType;
        public final boolean isIdr;

        public SliceHeaderInfo(int ppsId, int firstMbInSlice, int sliceType, boolean isIdr) {
            this.ppsId = ppsId;
            this.firstMbInSlice = firstMbInSlice;
            this.sliceType = sliceType;
            this.isIdr = isIdr;
        }
    }

    private SpsParser() {}

    /**
     * Backward-compatible Annex B SPS dimensions reader.
     *
     * @param data Byte stream containing H.264 access units.
     * @return Decoded picture size or null when no valid SPS exists.
     */
    public static Size parseAnnexB(byte[] data) {
        if (data == null || data.length == 0 || data.length > MAX_NAL_SIZE) {
            return null;
        }
        int[] bounds = new int[3];
        int pos = 0;
        while (pos < data.length) {
            pos = findNextNal(data, pos, data.length - pos, bounds);
            if (pos < 0) {
                break;
            }
            if (bounds[2] == 7) {
                SpsInfo info = parseSps(data, bounds[0], bounds[1]);
                if (info != null) {
                    return new Size(info.width, info.height, info.profileIdc, info.levelIdc);
                }
            }
        }
        return null;
    }

    /**
     * Finds the next NAL unit in an Annex B stream.
     *
     * @param data Raw byte array.
     * @param start Search offset.
     * @param length Search range length.
     * @param outBounds Array of at least length 3: [0]=start, [1]=length, [2]=nal_type.
     * @return Next search position (nalEnd), or -1 if no further NAL exists.
     */
    public static int findNextNal(byte[] data, int start, int length, int[] outBounds) {
        if (data == null || length <= 0 || start + length > data.length) {
            return -1;
        }
        int end = start + length;
        int i = start;
        int nalStart = -1;
        while (i + 2 < end) {
            if (data[i] == 0 && data[i + 1] == 0) {
                if (data[i + 2] == 1) {
                    nalStart = i + 3;
                    break;
                } else if (i + 3 < end && data[i + 2] == 0 && data[i + 3] == 1) {
                    nalStart = i + 4;
                    break;
                }
            }
            i++;
        }
        if (nalStart < 0 || nalStart >= end) {
            return -1;
        }
        int next = nalStart;
        while (next + 2 < end) {
            if (data[next] == 0 && data[next + 1] == 0) {
                if (data[next + 2] == 1) {
                    break;
                }
                if (next + 3 < end && data[next + 2] == 0 && data[next + 3] == 1) {
                    break;
                }
            }
            next++;
        }
        if (next + 2 >= end) {
            next = end;
        }
        outBounds[0] = nalStart;
        outBounds[1] = next - nalStart;
        outBounds[2] = data[nalStart] & 0x1F;
        return next;
    }

    public static Size parseNal(byte[] nal, int off, int len) {
        SpsInfo info = parseSps(nal, off, len);
        if (info == null) {
            return null;
        }
        return new Size(info.width, info.height, info.profileIdc, info.levelIdc);
    }

    /**
     * Parses an SPS NAL unit following ITU-T H.264 Section 7.3.2.1.1.
     *
     * @param nal NAL byte stream.
     * @param off Start offset of NAL header.
     * @param len NAL length.
     * @return Validated SpsInfo, or null if syntax is invalid or budget is exceeded.
     */
    public static SpsInfo parseSps(byte[] nal, int off, int len) {
        if (nal == null || len <= 0 || len > MAX_NAL_SIZE || off < 0 || off + len > nal.length) {
            return null;
        }
        try {
            byte[] rbsp = ebspToRbsp(nal, off, len);
            if (rbsp.length < 4) {
                return null;
            }
            BitReader br = new BitReader(rbsp);
            int nalHeader = br.u(8);
            // 7.4.1: nal_ref_idc shall not be 0 for SPS NAL units.
            if ((nalHeader & 0x80) != 0 || (nalHeader & 0x1F) != 7 || (nalHeader & 0x60) == 0) {
                return null;
            }
            int profile = br.u(8);
            br.u(8); // constraint_set flags + reserved_zero_2bits (ignored per 7.4.2.1.1)
            int level = br.u(8);
            int spsId = br.ue();
            if (spsId < 0 || spsId > 31) {
                return null;
            }
            int chroma = 1;
            int bitDepthLumaMinus8 = 0;
            if (isHighProfile(profile)) {
                chroma = br.ue();
                if (chroma < 0 || chroma > 3) {
                    return null;
                }
                if (chroma == 3) {
                    br.u(1); // separate_colour_plane_flag
                }
                bitDepthLumaMinus8 = br.ue();
                int bitDepthChromaMinus8 = br.ue();
                if (bitDepthLumaMinus8 < 0 || bitDepthLumaMinus8 > MAX_BIT_DEPTH_LUMA_MINUS8 ||
                    bitDepthChromaMinus8 < 0 || bitDepthChromaMinus8 > MAX_BIT_DEPTH_LUMA_MINUS8) {
                    return null;
                }
                br.u(1); // qpprime_y_zero_transform_bypass_flag
                if (br.u(1) == 1) { // seq_scaling_matrix_present_flag
                    int count = chroma != 3 ? 8 : 12;
                    for (int i = 0; i < count; i++) {
                        if (br.u(1) == 1) {
                            skipScalingList(br, i < 6 ? 16 : 64);
                        }
                    }
                }
            }
            int log2MaxFrameNumMinus4 = br.ue();
            if (log2MaxFrameNumMinus4 < 0 || log2MaxFrameNumMinus4 > 12) {
                return null;
            }
            int pocType = br.ue();
            if (pocType == 0) {
                int log2MaxPicOrderCntLsbMinus4 = br.ue();
                if (log2MaxPicOrderCntLsbMinus4 < 0 || log2MaxPicOrderCntLsbMinus4 > 12) {
                    return null;
                }
            } else if (pocType == 1) {
                br.u(1); // delta_pic_order_always_zero_flag
                // 7.4.2.1.1: offsets range from -2^31 + 1 to 2^31 - 1.
                checkPocOffset(br.seLong()); // offset_for_non_ref_pic
                checkPocOffset(br.seLong()); // offset_for_top_to_bottom_field
                long cycles = br.ueLong();
                if (cycles > 255L) {
                    return null;
                }
                for (long i = 0; i < cycles; i++) {
                    checkPocOffset(br.seLong());
                }
            } else if (pocType != 2) {
                return null;
            }
            long maxNumRefFrames = br.ueLong();
            // 7.4.2.1.1: max_num_ref_frames shall not exceed MaxDpbFrames, which is capped at 16.
            if (maxNumRefFrames > MAX_DPB_FRAMES_CAP) {
                return null;
            }
            br.u(1); // gaps_in_frame_num_value_allowed_flag
            long widthMbs = (long) br.ue() + 1L;
            long heightMaps = (long) br.ue() + 1L;
            int frameMbsOnly = br.u(1);
            // A.3.1: FrameHeightInMbs = PicHeightInMapUnits * (2 - frame_mbs_only_flag).
            long frameHeightInMbs = heightMaps * (frameMbsOnly == 1 ? 1L : 2L);
            long picSizeInMapUnits = widthMbs * heightMaps;
            if (picSizeInMapUnits <= 0L || picSizeInMapUnits > Integer.MAX_VALUE) {
                return null;
            }
            // A.3.1: MaxDpbFrames = Min(MaxDpbMbs / (PicWidthInMbs * FrameHeightInMbs), 16).
            long maxDpbFrames = -1L;
            long maxDpbMbs = maxDpbMbs(level);
            if (maxDpbMbs > 0L) {
                maxDpbFrames = Math.min(maxDpbMbs / (widthMbs * frameHeightInMbs), MAX_DPB_FRAMES_CAP);
                if (maxNumRefFrames > maxDpbFrames) {
                    return null;
                }
            }
            if (frameMbsOnly == 0) {
                br.u(1); // mb_adaptive_frame_field_flag
            }
            br.u(1); // direct_8x8_inference_flag
            long width = widthMbs * 16L;
            long height = frameHeightInMbs * 16L;
            if (br.u(1) == 1) { // frame_cropping_flag
                long left = br.ue();
                long right = br.ue();
                long top = br.ue();
                long bottom = br.ue();
                long cropX = 1L;
                long cropY = 1L;
                if (chroma == 1) {
                    cropX = 2L;
                    cropY = 2L;
                } else if (chroma == 2) {
                    cropX = 2L;
                    cropY = 1L;
                }
                width -= (left + right) * cropX;
                height -= (top + bottom) * cropY * (frameMbsOnly == 1 ? 1L : 2L);
            }
            if (width <= 0 || height <= 0 || width > Integer.MAX_VALUE || height > Integer.MAX_VALUE) {
                return null;
            }
            if (br.u(1) == 1) { // vui_parameters_present_flag
                parseVui(br, (int) maxNumRefFrames, maxDpbFrames);
            }
            br.rbspTrailingBits();
            byte[] rawNal = Arrays.copyOfRange(nal, off, off + len);
            return new SpsInfo(spsId, profile, level, (int) width, (int) height,
                (int) picSizeInMapUnits, chroma, bitDepthLumaMinus8, rawNal);
        } catch (RuntimeException ex) {
            return null;
        }
    }

    /**
     * Parses a PPS NAL unit following ITU-T H.264 Section 7.3.2.2 without SPS context.
     *
     * The scaling-matrix count depends on chroma_format_idc, so callers that know the
     * referenced SPS must use the five-argument overload.
     *
     * @param nal NAL byte stream.
     * @param off Start offset of NAL header.
     * @param len NAL length.
     * @return Validated PpsInfo, or null if syntax is invalid or budget is exceeded.
     */
    public static PpsInfo parsePps(byte[] nal, int off, int len) {
        return parsePps(nal, off, len, -1, -1);
    }

    /**
     * Parses a PPS NAL unit with the referenced SPS context when it is known.
     *
     * @param nal NAL byte stream.
     * @param off Start offset of NAL header.
     * @param len NAL length.
     * @param chromaFormatIdc Referenced SPS chroma_format_idc, or -1 when unknown.
     * @param bitDepthLumaMinus8 Referenced SPS bit_depth_luma_minus8, or -1 when unknown.
     * @return Validated PpsInfo, or null if syntax is invalid or budget is exceeded.
     */
    public static PpsInfo parsePps(byte[] nal, int off, int len, int chromaFormatIdc,
                                   int bitDepthLumaMinus8) {
        if (nal == null || len <= 0 || len > MAX_NAL_SIZE || off < 0 || off + len > nal.length) {
            return null;
        }
        // 7.4.2.2: pic_init_qp_minus26 >= -(26 + QpBdOffsetY) and <= 25.
        int qpBdOffsetY = bitDepthLumaMinus8 >= 0
            ? 6 * Math.min(bitDepthLumaMinus8, MAX_BIT_DEPTH_LUMA_MINUS8)
            : 6 * MAX_BIT_DEPTH_LUMA_MINUS8;
        long minInitQp = -(26L + qpBdOffsetY);
        try {
            byte[] rbsp = ebspToRbsp(nal, off, len);
            if (rbsp.length < 2) {
                return null;
            }
            BitReader br = new BitReader(rbsp);
            int nalHeader = br.u(8);
            // 7.4.1: nal_ref_idc shall not be 0 for PPS NAL units.
            if ((nalHeader & 0x80) != 0 || (nalHeader & 0x1F) != 8 || (nalHeader & 0x60) == 0) {
                return null;
            }
            int ppsId = br.ue();
            if (ppsId < 0 || ppsId > 255) {
                return null;
            }
            int spsId = br.ue();
            if (spsId < 0 || spsId > 31) {
                return null;
            }
            br.u(1); // entropy_coding_mode_flag
            br.u(1); // bottom_field_pic_order_in_frame_present_flag
            int numSliceGroupsMinus1 = br.ue();
            if (numSliceGroupsMinus1 < 0 || numSliceGroupsMinus1 > 7) {
                return null;
            }
            int fmoMapUnits = 0;
            if (numSliceGroupsMinus1 > 0) {
                int sliceGroupMapType = br.ue();
                if (sliceGroupMapType < 0 || sliceGroupMapType > 6) {
                    return null;
                }
                if (sliceGroupMapType == 0) {
                    for (int i = 0; i <= numSliceGroupsMinus1; i++) {
                        br.ue();
                    }
                } else if (sliceGroupMapType == 2) {
                    for (int i = 0; i < numSliceGroupsMinus1; i++) {
                        br.ue();
                        br.ue();
                    }
                } else if (sliceGroupMapType >= 3 && sliceGroupMapType <= 5) {
                    br.u(1); // slice_group_change_direction_flag
                    br.ue(); // slice_group_change_rate_minus1
                } else if (sliceGroupMapType == 6) {
                    long picSizeInMapUnitsMinus1 = br.ue();
                    int numGroups = numSliceGroupsMinus1 + 1;
                    int bits = 1;
                    while ((1 << bits) < numGroups) {
                        bits++;
                    }
                    long mapUnits = picSizeInMapUnitsMinus1 + 1L;
                    if (mapUnits > 16_000_000L || (mapUnits * bits) > br.bitsLeft()) {
                        return null;
                    }
                    for (long i = 0; i < mapUnits; i++) {
                        br.u(bits);
                    }
                    fmoMapUnits = (int) mapUnits;
                }
            }
            // 7.4.2.2: both default active counts are in 0..31.
            long numRefIdxL0Minus1 = br.ueLong();
            long numRefIdxL1Minus1 = br.ueLong();
            if (numRefIdxL0Minus1 > 31L || numRefIdxL1Minus1 > 31L) {
                return null;
            }
            br.u(1); // weighted_pred_flag
            br.u(2); // weighted_bipred_idc
            long picInitQpMinus26 = br.seLong();
            long picInitQsMinus26 = br.seLong();
            long chromaQpIndexOffset = br.seLong();
            if (picInitQpMinus26 < minInitQp || picInitQpMinus26 > 25L ||
                picInitQsMinus26 < minInitQp || picInitQsMinus26 > 25L ||
                Math.abs(chromaQpIndexOffset) > MAX_CHROMA_QP_INDEX_OFFSET) {
                return null;
            }
            br.u(1); // deblocking_filter_control_present_flag
            br.u(1); // constrained_intra_pred_flag
            br.u(1); // redundant_pic_cnt_present_flag
            if (br.hasMoreRbspData()) {
                int transform8x8 = br.u(1);
                if (br.u(1) == 1) { // pic_scaling_matrix_present_flag
                    // 7.3.2.2: 4:4:4 streams carry six extra 8x8 lists.
                    int count = 6 + ((chromaFormatIdc == 3 ? 6 : 2) * transform8x8);
                    for (int i = 0; i < count; i++) {
                        if (br.u(1) == 1) {
                            skipScalingList(br, i < 6 ? 16 : 64);
                        }
                    }
                }
                long secondChromaQpIndexOffset = br.seLong();
                if (Math.abs(secondChromaQpIndexOffset) > MAX_CHROMA_QP_INDEX_OFFSET) {
                    return null;
                }
            }
            br.rbspTrailingBits();
            return new PpsInfo(ppsId, spsId, fmoMapUnits, (int) picInitQpMinus26,
                (int) picInitQsMinus26);
        } catch (RuntimeException ex) {
            return null;
        }
    }

    /**
     * Reads only seq_parameter_set_id from an SPS NAL prefix.
     *
     * Prefix identification only, not validation: the caller must still run the
     * full syntax parser on any miss. Bounded to header bits read straight from
     * the EBSP with no RBSP allocation.
     *
     * @param nal NAL byte stream.
     * @param off Start offset of NAL header.
     * @param len NAL length.
     * @return spsId 0..31, or -1 when the header or id is not decodable.
     */
    public static int parseSpsId(byte[] nal, int off, int len) {
        if (nal == null || len <= 0 || len > MAX_NAL_SIZE || off < 0 || off > nal.length - len) {
            return -1;
        }
        try {
            EbspReader br = new EbspReader(nal, off, len);
            int nalHeader = br.u(8);
            // 7.4.1: nal_ref_idc shall not be 0 for SPS NAL units.
            if ((nalHeader & 0x80) != 0 || (nalHeader & 0x1F) != 7 || (nalHeader & 0x60) == 0) {
                return -1;
            }
            br.u(24); // profile_idc, constraint flags, level_idc
            int spsId = br.ue();
            if (spsId < 0 || spsId > 31) {
                return -1;
            }
            return spsId;
        } catch (RuntimeException ex) {
            return -1;
        }
    }

    /**
     * Reads only pic_parameter_set_id and seq_parameter_set_id from a PPS NAL.
     *
     * Used while the referenced SPS is still unknown: the identification is bounded
     * to 128 header bits read straight from the EBSP, and the full syntax is parsed
     * once the SPS context exists.
     *
     * @param nal NAL byte stream.
     * @param off Start offset of NAL header.
     * @param len NAL length.
     * @return `[ppsId, spsId]`, or null when the header or ids are not decodable.
     */
    public static int[] parsePpsIds(byte[] nal, int off, int len) {
        if (nal == null || len <= 0 || len > MAX_NAL_SIZE || off < 0 || off + len > nal.length) {
            return null;
        }
        try {
            EbspReader br = new EbspReader(nal, off, len);
            int nalHeader = br.u(8);
            // 7.4.1: nal_ref_idc shall not be 0 for PPS NAL units.
            if ((nalHeader & 0x80) != 0 || (nalHeader & 0x1F) != 8 || (nalHeader & 0x60) == 0) {
                return null;
            }
            int ppsId = br.ue();
            int spsId = br.ue();
            if (ppsId < 0 || ppsId > 255 || spsId < 0 || spsId > 31) {
                return null;
            }
            return new int[] {ppsId, spsId};
        } catch (RuntimeException ex) {
            return null;
        }
    }

    /**
     * Parses the slice header to extract pic_parameter_set_id and slice type.
     *
     * @param nal Slice NAL byte stream.
     * @param off Start offset of NAL header.
     * @param len Available length.
     * @return SliceHeaderInfo or null if unparsable.
     */
    public static SliceHeaderInfo parseSliceHeader(byte[] nal, int off, int len) {
        if (nal == null || len <= 0 || off < 0 || off + len > nal.length) {
            return null;
        }
        try {
            // Read only the bits the three ue(v) fields need, straight from the
            // EBSP so an emulation prevention byte never lands on a window edge.
            EbspReader br = new EbspReader(nal, off, len);
            int nalHeader = br.u(8);
            if ((nalHeader & 0x80) != 0) {
                return null;
            }
            int nalType = nalHeader & 0x1F;
            if (nalType < 1 || nalType > 5) {
                return null;
            }
            int firstMbInSlice = br.ue();
            int sliceType = br.ue();
            int ppsId = br.ue();
            if (ppsId < 0 || ppsId > 255) {
                return null;
            }
            return new SliceHeaderInfo(ppsId, firstMbInSlice, sliceType, nalType == 5);
        } catch (RuntimeException ex) {
            return null;
        }
    }

    /**
     * Bounded EBSP bit reader for slice headers and PPS identification.
     *
     * Emulation prevention bytes are skipped as bytes are consumed, so a legal
     * `00 00 03` anywhere in the inspected prefix is not mistaken for
     * truncation. Only the header bits are read; the full NAL is still
     * validated strictly by [ebspToRbsp] when parameter sets are parsed.
     */
    private static final class EbspReader {
        private static final int MAX_HEADER_BITS = 128;

        private final byte[] data;
        private final int off;
        private final int len;
        private int index;
        private int currentByte = -1;
        private int bitInByte;
        private int zeros;
        private int bitsRead;

        EbspReader(byte[] data, int off, int len) {
            this.data = data;
            this.off = off;
            this.len = len;
        }

        private int nextByte() {
            while (index < len) {
                int b = data[off + index] & 0xFF;
                if (zeros >= 2 && b == 0x03) {
                    if (index + 1 >= len) {
                        throw new IllegalStateException("truncated emulation prevention byte");
                    }
                    index++;
                    zeros = 0;
                    continue;
                }
                index++;
                zeros = b == 0 ? zeros + 1 : 0;
                return b;
            }
            return -1;
        }

        int u(int n) {
            if (n < 0 || n > 32) {
                throw new IllegalArgumentException("invalid n: " + n);
            }
            bitsRead += n;
            if (bitsRead > MAX_HEADER_BITS) {
                throw new IllegalStateException("header bit budget exceeded");
            }
            int value = 0;
            for (int i = 0; i < n; i++) {
                if (bitInByte == 0) {
                    currentByte = nextByte();
                    if (currentByte < 0) {
                        throw new IllegalStateException("truncated header");
                    }
                    bitInByte = 8;
                }
                bitInByte--;
                value = (value << 1) | ((currentByte >> bitInByte) & 1);
            }
            return value;
        }

        int ue() {
            int leadingZeros = 0;
            while (u(1) == 0) {
                leadingZeros++;
                if (leadingZeros >= 31) {
                    throw new IllegalStateException("exp-golomb overflow");
                }
            }
            if (leadingZeros == 0) {
                return 0;
            }
            long value = ((1L << leadingZeros) | u(leadingZeros)) - 1L;
            if (value > Integer.MAX_VALUE) {
                throw new IllegalStateException("ue overflow");
            }
            return (int) value;
        }
    }

    /**
     * Parses the VUI syntax (Section E.1.1) and enforces the E.2.1/E.2.2
     * constraints that are decidable from the SPS alone.
     *
     * @param br Bit reader positioned at vui_parameters().
     * @param maxNumRefFrames max_num_ref_frames from the enclosing SPS.
     * @param maxDpbFrames MaxDpbFrames derived from the level, or -1 when unknown.
     */
    private static void parseVui(BitReader br, int maxNumRefFrames, long maxDpbFrames) {
        if (br.u(1) == 1) { // aspect_ratio_info_present_flag
            int aspectIdc = br.u(8);
            if (aspectIdc == 255) {
                br.u(16); // sar_width
                br.u(16); // sar_height
            }
        }
        if (br.u(1) == 1) { // overscan_info_present_flag
            br.u(1); // overscan_appropriate_flag
        }
        if (br.u(1) == 1) { // video_signal_type_present_flag
            br.u(3); // video_format
            br.u(1); // video_full_range_flag
            if (br.u(1) == 1) { // colour_description_present_flag
                br.u(8); // colour_primaries
                br.u(8); // transfer_characteristics
                br.u(8); // matrix_coefficients
            }
        }
        if (br.u(1) == 1) { // chroma_loc_info_present_flag
            // E.2.1: chroma_sample_loc_type_top_field and _bottom_field are in 0..5.
            long top = br.ueLong();
            long bottom = br.ueLong();
            if (top > 5L || bottom > 5L) {
                throw new IllegalStateException("chroma_sample_loc_type out of range");
            }
        }
        boolean fixedFrameRate = false;
        if (br.u(1) == 1) { // timing_info_present_flag
            long numUnitsInTick = br.uLong(32);
            long timeScale = br.uLong(32);
            // E.2.1: num_units_in_tick and time_scale are greater than 0.
            if (numUnitsInTick == 0L || timeScale == 0L) {
                throw new IllegalStateException("timing_info has a zero field");
            }
            fixedFrameRate = br.u(1) == 1; // fixed_frame_rate_flag
        }
        int nalCpbCnt = -1;
        int vclCpbCnt = -1;
        if (br.u(1) == 1) { // nal_hrd_parameters_present_flag
            nalCpbCnt = parseHrdParameters(br);
        }
        if (br.u(1) == 1) { // vcl_hrd_parameters_present_flag
            vclCpbCnt = parseHrdParameters(br);
        }
        if (nalCpbCnt >= 0 || vclCpbCnt >= 0) {
            boolean lowDelayHrd = br.u(1) == 1; // low_delay_hrd_flag
            if (lowDelayHrd) {
                // E.2.2: cpb_cnt_minus1 shall be 0 when low_delay_hrd_flag is 1.
                if (nalCpbCnt > 0 || vclCpbCnt > 0) {
                    throw new IllegalStateException("low_delay_hrd_flag with cpb_cnt_minus1 > 0");
                }
                // E.2.1: low_delay_hrd_flag shall be 0 when fixed_frame_rate_flag is 1.
                if (fixedFrameRate) {
                    throw new IllegalStateException("low_delay_hrd_flag with fixed_frame_rate_flag");
                }
            }
        }
        br.u(1); // pic_struct_present_flag
        if (br.u(1) == 1) { // bitstream_restriction_flag
            br.u(1); // motion_vectors_over_pic_boundaries_flag
            long maxBytesPerPicDenom = br.ueLong();
            long maxBitsPerMbDenom = br.ueLong();
            long log2MaxMvLengthHorizontal = br.ueLong();
            long log2MaxMvLengthVertical = br.ueLong();
            long maxNumReorderFrames = br.ueLong();
            long maxDecFrameBuffering = br.ueLong();
            // E.2.1: the four denominators/lengths are in 0..16.
            if (maxBytesPerPicDenom > 16L || maxBitsPerMbDenom > 16L ||
                log2MaxMvLengthHorizontal > 16L || log2MaxMvLengthVertical > 16L) {
                throw new IllegalStateException("bitstream restriction value out of range");
            }
            // E.2.1: max_num_reorder_frames shall not exceed max_dec_frame_buffering.
            if (maxNumReorderFrames > maxDecFrameBuffering) {
                throw new IllegalStateException("max_num_reorder_frames exceeds buffering");
            }
            // E.2.1: max_dec_frame_buffering shall not be less than max_num_ref_frames.
            if (maxDecFrameBuffering < maxNumRefFrames) {
                throw new IllegalStateException("max_dec_frame_buffering below max_num_ref_frames");
            }
            if (maxDpbFrames >= 0L && maxDecFrameBuffering > maxDpbFrames) {
                throw new IllegalStateException("max_dec_frame_buffering exceeds MaxDpbFrames");
            }
        }
    }

    /**
     * Parses hrd_parameters() (Section E.1.2) and validates the E.2.2 ranges.
     *
     * @param br Bit reader positioned at hrd_parameters().
     * @return The declared cpb_cnt_minus1.
     */
    private static int parseHrdParameters(BitReader br) {
        long cpbCntMinus1 = br.ueLong();
        // E.2.2: cpb_cnt_minus1 is in 0..31.
        if (cpbCntMinus1 > 31L) {
            throw new IllegalStateException("invalid cpb_cnt_minus1: " + cpbCntMinus1);
        }
        br.u(4); // bit_rate_scale
        br.u(4); // cpb_size_scale
        long previousBitRate = 0L;
        long previousCpbSize = 0L;
        for (int i = 0; i <= (int) cpbCntMinus1; i++) {
            long bitRateValueMinus1 = br.ueLong();
            long cpbSizeValueMinus1 = br.ueLong();
            if (i > 0) {
                // E.2.2: bit_rate_value_minus1 increases and cpb_size_value_minus1
                // does not increase for SchedSelIdx > 0.
                if (bitRateValueMinus1 <= previousBitRate) {
                    throw new IllegalStateException("bit_rate_value_minus1 not increasing");
                }
                if (cpbSizeValueMinus1 > previousCpbSize) {
                    throw new IllegalStateException("cpb_size_value_minus1 increasing");
                }
            }
            previousBitRate = bitRateValueMinus1;
            previousCpbSize = cpbSizeValueMinus1;
            br.u(1); // cbr_flag
        }
        br.u(5); // initial_cpb_removal_delay_length_minus1
        br.u(5); // cpb_removal_delay_length_minus1
        br.u(5); // dpb_output_delay_length_minus1
        br.u(5); // time_offset_length
        return (int) cpbCntMinus1;
    }

    /**
     * Rejects picture order count offsets outside [-2^31 + 1, 2^31 - 1] (Section 7.4.2.1.1).
     *
     * @param offset Decoded offset_for_non_ref_pic, offset_for_top_to_bottom_field,
     *     or one offset_for_ref_frame element.
     */
    private static void checkPocOffset(long offset) {
        if (offset < -MAX_POC_OFFSET || offset > MAX_POC_OFFSET) {
            throw new IllegalStateException("POC offset out of range: " + offset);
        }
    }

    /**
     * Looks up MaxDpbMbs for a level_idc value (Table A-1).
     *
     * @param levelIdc SPS level_idc.
     * @return MaxDpbMbs, or -1 for a level outside Table A-1.
     */
    private static long maxDpbMbs(int levelIdc) {
        switch (levelIdc) {
            case 9: // level 1b
            case 10:
                return 396L;
            case 11:
                return 900L;
            case 12:
            case 13:
            case 20:
                return 2376L;
            case 21:
                return 4752L;
            case 22:
            case 30:
                return 8100L;
            case 31:
                return 18000L;
            case 32:
                return 20480L;
            case 40:
            case 41:
                return 32768L;
            case 42:
                return 34816L;
            case 50:
                return 110400L;
            case 51:
                return 184320L;
            case 60:
            case 61:
            case 62:
                return 696320L;
            default:
                return -1L;
        }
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
                // Table 7-2: delta_scale is bounded to [-128, 127].
                if (delta < -128 || delta > 127) {
                    throw new IllegalStateException("delta_scale out of range: " + delta);
                }
                next = (last + delta + 256) % 256;
            }
            last = next == 0 ? last : next;
        }
    }

    /**
     * Strips emulation prevention bytes into one exactly sized RBSP buffer.
     *
     * Pass 1 validates the EPB sequence and counts the output bytes, pass 2 fills
     * the single allocation. Two linear byte passes keep the peak at one RBSP
     * buffer instead of two, which is what the owned-payload budget assumes.
     *
     * @param nal Source byte array.
     * @param off Start offset of the NAL.
     * @param len NAL length.
     * @return RBSP bytes, exactly as long as the NAL minus removed EPBs.
     */
    public static byte[] ebspToRbsp(byte[] nal, int off, int len) {
        if (nal == null || len <= 0 || len > MAX_NAL_SIZE || off < 0 || off + len > nal.length) {
            throw new IllegalArgumentException("invalid NAL range: off=" + off + " len=" + len);
        }
        int outLen = 0;
        int zeros = 0;
        for (int i = 0; i < len; i++) {
            int b = nal[off + i] & 0xFF;
            if (zeros >= 2 && b == 0x03) {
                if (i + 1 >= len) {
                    throw new IllegalStateException("truncated emulation prevention byte at end of NAL");
                }
                int next = nal[off + i + 1] & 0xFF;
                if (next > 0x03) {
                    throw new IllegalStateException("invalid emulation prevention byte sequence 0x000003" + Integer.toHexString(next));
                }
                zeros = 0;
                continue;
            }
            outLen++;
            zeros = b == 0 ? zeros + 1 : 0;
        }
        byte[] out = new byte[outLen];
        int n = 0;
        zeros = 0;
        for (int i = 0; i < len; i++) {
            int b = nal[off + i] & 0xFF;
            if (zeros >= 2 && b == 0x03) {
                zeros = 0;
                continue;
            }
            out[n++] = (byte) b;
            zeros = b == 0 ? zeros + 1 : 0;
        }
        return out;
    }

    public static final class BitReader {
        private final byte[] data;
        private int bit;
        private int totalBitsRead = 0;

        public BitReader(byte[] data) {
            this.data = data;
        }

        public int bitsLeft() {
            return (data.length << 3) - bit;
        }

        public boolean hasMoreRbspData() {
            if (bit >= (data.length << 3)) {
                return false;
            }
            int totalBits = data.length << 3;
            int lastOne = -1;
            for (int b = totalBits - 1; b >= bit; b--) {
                int byteIndex = b >> 3;
                int shift = 7 - (b & 7);
                if (((data[byteIndex] >> shift) & 1) == 1) {
                    lastOne = b;
                    break;
                }
            }
            if (lastOne < 0) {
                return false;
            }
            return bit < lastOne;
        }

        public int u(int n) {
            long value = uLong(n);
            if (value > Integer.MAX_VALUE) {
                throw new IllegalStateException("u(" + n + ") overflow");
            }
            return (int) value;
        }

        /**
         * Reads an unsigned fixed-length field without sign loss.
         *
         * @param n Bit count, 0..32.
         * @return Field value as an unsigned long.
         */
        public long uLong(int n) {
            if (n < 0 || n > 32) {
                throw new IllegalArgumentException("invalid n: " + n);
            }
            totalBitsRead += n;
            if (totalBitsRead > MAX_BITS_PER_PARAM) {
                throw new IllegalStateException("bit read budget exceeded 16,000,000");
            }
            long v = 0L;
            for (int i = 0; i < n; i++) {
                int byteIndex = bit >> 3;
                if (byteIndex >= data.length) {
                    throw new IllegalStateException("truncated RBSP");
                }
                int shift = 7 - (bit & 7);
                v = (v << 1) | ((data[byteIndex] >> shift) & 1L);
                bit++;
            }
            return v;
        }

        /**
         * Reads an unsigned Exp-Golomb code up to 2^32 - 2 (Section 9.1).
         *
         * @return Decoded value as an unsigned long.
         */
        public long ueLong() {
            int zeros = 0;
            while (u(1) == 0) {
                zeros++;
                if (zeros > 31) {
                    throw new IllegalStateException("exp-golomb overflow");
                }
            }
            if (zeros == 0) {
                return 0L;
            }
            return ((1L << zeros) | uLong(zeros)) - 1L;
        }

        public int ue() {
            long value = ueLong();
            if (value > Integer.MAX_VALUE) {
                throw new IllegalStateException("ue overflow");
            }
            return (int) value;
        }

        /**
         * Reads a signed Exp-Golomb code whose magnitude may exceed 32 bits.
         *
         * @return Decoded value as a long.
         */
        public long seLong() {
            long code = ueLong();
            long value = (code + 1L) >>> 1;
            return (code & 1L) == 0L ? -value : value;
        }

        public int se() {
            long value = seLong();
            if (value < Integer.MIN_VALUE || value > Integer.MAX_VALUE) {
                throw new IllegalStateException("se overflow");
            }
            return (int) value;
        }

        /**
         * Consumes rbsp_trailing_bits() and rejects anything but zero bytes after it.
         *
         * Inside one NAL only trailing_zero_8bits may follow, which Annex B allows
         * as a byte-stream separator, so a non-zero tail means the unit is junk and
         * the parameter set must not be published as valid.
         */
        public void rbspTrailingBits() {
            if (u(1) != 1) {
                throw new IllegalStateException("rbsp_stop_one_bit missing");
            }
            while ((bit & 7) != 0) {
                if (u(1) != 0) {
                    throw new IllegalStateException("rbsp_trailing_bits non-zero padding");
                }
            }
            for (int byteIndex = bit >> 3; byteIndex < data.length; byteIndex++) {
                if (data[byteIndex] != 0) {
                    throw new IllegalStateException("non-zero byte after rbsp_trailing_bits");
                }
            }
        }
    }
}
