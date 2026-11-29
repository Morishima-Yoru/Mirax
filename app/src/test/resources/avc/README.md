# AVC (H.264) Annex B Test Fixtures

Synthetically generated with FFmpeg `testsrc2` pattern and `libx264` encoder.
All fixtures are independently decodable, self-generated synthetic pattern/no third-party sample test streams adhering to ITU-T H.264 Annex B byte stream format.

## Environment & Tooling
- Encoder: FFmpeg 9.0.2-essentials_build-www.gyan.dev (gcc 16.2.0, Lavc63.1.102 libx264 core 164)
- Path: `C:/Users/User/AppData/Local/Temp/opencode/mirax/playback-c320f605/ffmpeg-tools-01/unpacked/ffmpeg-9.0.2-essentials_build/bin/ffmpeg.exe`
- Origin: Self-generated synthetic test pattern (`testsrc2`), no third-party sample.

## Fixture Index

| Fixture | Size | Profile / Level | Resolution | Frames | SPS ID | PPS ID | SHA-256 |
|---|---|---|---|---|---|---|---|
| `baseline_id0_16x16.h264` | 243 B | Constrained Baseline / 1.0 | 16x16 | 3 (1 IDR, 2 P) | 0 | 0 | `d7176fbd99d07c4e9fdda100c275dddc73606ce1149d25bdd189edd037d68cfd` |
| `baseline_id1_16x16.h264` | 244 B | Constrained Baseline / 1.0 | 16x16 | 3 (1 IDR, 2 P) | 1 | 1 | `8cf32f99b95f1a1ba83c9dd85a7eca314928bfb4ad19587ed3d22160cf0edf6b` |
| `high_id0_32x16.h264` | 423 B | High / 1.1 | 32x16 | 3 (1 IDR, 2 P) | 0 | 0 | `aa7236c8f54af76cf956141ef346e694b400bebb2a1bac9e2b39d3f179878d1a` |

Total size of all 3 fixtures: 910 bytes (< 1 KB).

---

## Fixture Details

### 1. `baseline_id0_16x16.h264`
- **Purpose**: Baseline profile stream with SPS/PPS id 0 and decodable IDR + P frames.
- **Generation Command**:
  ```bash
  ffmpeg -f lavfi -i testsrc2=size=16x16:rate=30 -frames:v 3 \
    -c:v libx264 -profile:v baseline -level 1.0 -tune zerolatency \
    -pix_fmt yuv420p -bsf:v "filter_units=remove_types=6" -an -f h264 \
    app/src/test/resources/avc/baseline_id0_16x16.h264 -y
  ```
- **Validation**:
  - Decode: `ffmpeg -v error -i baseline_id0_16x16.h264 -f null -` (Exit code: 0)
  - Stream: `h264 (Constrained Baseline), yuv420p, 16x16, 3 frames (1 IDR, 2 P)`
- **NAL Structure**:
  - `NAL #0` (0..25, 26B): Type 7 (SPS), ref_idc 3, seq_parameter_set_id = 0, 16x16, VUI present
    `000000016742c00ad91ec044000003000400000300f23c489920`
  - `NAL #1` (26..34, 9B): Type 8 (PPS), ref_idc 3, pic_parameter_set_id = 0, seq_parameter_set_id = 0
    `0000000168cb83cb20`
  - `NAL #2` (35..223, 189B): Type 5 (IDR Slice), ref_idc 3, pps_id = 0
    `00000165888437c4...`
  - `NAL #3` (224..232, 9B): Type 1 (P Slice), ref_idc 2, pps_id = 0
    `00000001419a381aea`
  - `NAL #4` (233..242, 10B): Type 1 (P Slice), ref_idc 2, pps_id = 0
    `00000001419a5405ba80`

### 2. `baseline_id1_16x16.h264`
- **Purpose**: Baseline profile stream with SPS/PPS id 1 for multi-set parameter interleaving validation.
- **Generation Command**:
  ```bash
  ffmpeg -f lavfi -i testsrc2=size=16x16:rate=30 -frames:v 3 \
    -c:v libx264 -profile:v baseline -level 1.0 -tune zerolatency \
    -x264-params sps-id=1 -pix_fmt yuv420p -bsf:v "filter_units=remove_types=6" -an -f h264 \
    app/src/test/resources/avc/baseline_id1_16x16.h264 -y
  ```
- **Validation**:
  - Decode: `ffmpeg -v error -i baseline_id1_16x16.h264 -f null -` (Exit code: 0)
  - Stream: `h264 (Constrained Baseline), yuv420p, 16x16, 3 frames (1 IDR, 2 P)`
- **NAL Structure**:
  - `NAL #0` (0..25, 26B): Type 7 (SPS), ref_idc 3, seq_parameter_set_id = 1, 16x16, VUI present
    `000000016742c00a5647b0110000030001000003003c8f122648`
  - `NAL #1` (26..34, 9B): Type 8 (PPS), ref_idc 3, pic_parameter_set_id = 1, seq_parameter_set_id = 1
    `000000016848b83cb2`
  - `NAL #2` (35..223, 189B): Type 5 (IDR Slice), ref_idc 3, pps_id = 1
    `0000016588410df1...`
  - `NAL #3` (224..233, 10B): Type 1 (P Slice), ref_idc 2, pps_id = 1
    `0000000141990e06ba80`
  - `NAL #4` (234..243, 10B): Type 1 (P Slice), ref_idc 2, pps_id = 1
    `00000001419915016ea0`

### 3. `high_id0_32x16.h264`
- **Purpose**: High profile stream with SPS/PPS id 0 (different SPS bytes, 32x16, transform_8x8) for same-ID parameter set in-place update validation.
- **Generation Command**:
  ```bash
  ffmpeg -f lavfi -i testsrc2=size=32x16:rate=30 -frames:v 3 \
    -c:v libx264 -profile:v high -level 1.1 -tune zerolatency \
    -x264-params sps-id=0 -pix_fmt yuv420p -bsf:v "filter_units=remove_types=6" -an -f h264 \
    app/src/test/resources/avc/high_id0_32x16.h264 -y
  ```
- **Validation**:
  - Decode: `ffmpeg -v error -i high_id0_32x16.h264 -f null -` (Exit code: 0)
  - Stream: `h264 (High), yuv420p, 32x16, 3 frames (1 IDR, 2 P)`
- **NAL Structure**:
  - `NAL #0` (0..26, 27B): Type 7 (SPS), ref_idc 3, profile_idc = 100 (High), seq_parameter_set_id = 0, 32x16
    `000000016764000bacb2176022000003000200000300791e285490`
  - `NAL #1` (27..36, 10B): Type 8 (PPS), ref_idc 3, pic_parameter_set_id = 0, seq_parameter_set_id = 0, transform_8x8_mode_flag = 1
    `0000000168ebc3cb22c0`
  - `NAL #2` (37..396, 360B): Type 5 (IDR Slice), ref_idc 3, pps_id = 0
    `00000165888437d4...`
  - `NAL #3` (397..407, 11B): Type 1 (P Slice), ref_idc 2, pps_id = 0
    `00000001419a3b10e7b780`
  - `NAL #4` (408..422, 15B): Type 1 (P Slice), ref_idc 2, pps_id = 0
    `00000001419a4f0864ca610b7fa381`

---

## Extractable Valid Byte Sequences for Unit Tests

1. **Consolidated CSD (SPS + PPS)**:
   - `baseline_id0_16x16`: bytes `0..34` (35 bytes)
   - `baseline_id1_16x16`: bytes `0..34` (35 bytes)
   - `high_id0_32x16`: bytes `0..36` (37 bytes)
2. **Individual NAL Units**:
   - SPS-0 (Baseline): `00 00 00 01 67 42 c0 0a d9 1e c0 44 00 00 03 00 04 00 00 03 00 f2 3c 48 99 20`
   - PPS-0 (Baseline): `00 00 00 01 68 cb 83 cb 20`
   - SPS-1 (Baseline): `00 00 00 01 67 42 c0 0a 56 47 b0 11 00 00 03 00 01 00 00 03 00 3c 8f 12 26 48`
   - PPS-1 (Baseline): `00 00 00 01 68 48 b8 3c b2`
   - SPS-0 (High 32x16): `00 00 00 01 67 64 00 0b ac b2 17 60 22 00 00 03 00 02 00 00 03 00 79 1e 28 54 90`
   - PPS-0 (High 32x16): `00 00 00 01 68 eb c3 cb 22 c0`
