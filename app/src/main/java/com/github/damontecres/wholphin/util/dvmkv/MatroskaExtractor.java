/*
 * Copyright (C) 2016 The Android Open Source Project
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package com.github.damontecres.wholphin.util.dvmkv;

import static com.google.common.base.Preconditions.checkArgument;
import static com.google.common.base.Preconditions.checkNotNull;
import static com.google.common.base.Preconditions.checkState;
import static java.lang.Math.max;
import static java.lang.Math.min;
import static java.lang.annotation.ElementType.TYPE_USE;

import android.util.Pair;
import android.util.SparseArray;
import androidx.annotation.CallSuper;
import androidx.annotation.IntDef;
import androidx.annotation.Nullable;
import androidx.media3.common.C;
import androidx.media3.common.ColorInfo;
import androidx.media3.common.DrmInitData;
import androidx.media3.common.DrmInitData.SchemeData;
import androidx.media3.common.Format;
import androidx.media3.common.Metadata;
import androidx.media3.common.MimeTypes;
import androidx.media3.common.ParserException;
import androidx.media3.common.util.Log;
import androidx.media3.common.util.NullableType;
import androidx.media3.common.util.ParsableByteArray;
import androidx.media3.common.util.UnstableApi;
import androidx.media3.common.util.Util;
import androidx.media3.container.DolbyVisionConfig;
import androidx.media3.container.NalUnitUtil;
import androidx.media3.extractor.AacUtil;
import androidx.media3.extractor.AvcConfig;
import androidx.media3.extractor.ChunkIndex;
import androidx.media3.extractor.Extractor;
import androidx.media3.extractor.ExtractorInput;
import androidx.media3.extractor.ExtractorOutput;
import androidx.media3.extractor.ExtractorsFactory;
import androidx.media3.extractor.HevcConfig;
import androidx.media3.extractor.MpegAudioUtil;
import androidx.media3.extractor.PositionHolder;
import androidx.media3.extractor.SeekMap;
import androidx.media3.extractor.SeekPoint;
import androidx.media3.extractor.TrackOutput;
import androidx.media3.extractor.TrueHdSampleRechunker;
import androidx.media3.extractor.text.SubtitleParser;
import androidx.media3.extractor.text.SubtitleTranscodingExtractorOutput;
import com.google.common.collect.ImmutableList;
import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.lang.annotation.Documented;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import org.checkerframework.checker.nullness.qual.EnsuresNonNull;
import org.checkerframework.checker.nullness.qual.MonotonicNonNull;
import org.checkerframework.checker.nullness.qual.RequiresNonNull;

/** Extracts data from the Matroska and WebM container formats. */
@UnstableApi
public class MatroskaExtractor implements Extractor {

  /**
   * Creates a factory for {@link MatroskaExtractor} instances with the provided {@link
   * SubtitleParser.Factory}.
   */
  public static ExtractorsFactory newFactory(SubtitleParser.Factory subtitleParserFactory) {
    return () -> new Extractor[] {new MatroskaExtractor(subtitleParserFactory)};
  }

  /**
   * Creates a factory for {@link MatroskaExtractor} instances with the provided {@link
   * SubtitleParser.Factory} and optional Dolby Vision sample hook.
   */
  public static ExtractorsFactory newFactory(
      SubtitleParser.Factory subtitleParserFactory,
      @Nullable DolbyVisionSampleTransformer dolbyVisionSampleTransformer) {
    return () ->
        new Extractor[] {
          new MatroskaExtractor(subtitleParserFactory, /* flags= */ 0, dolbyVisionSampleTransformer)
        };
  }

  /**
   * Flags controlling the behavior of the extractor. Possible flag values are {@link
   * #FLAG_DISABLE_SEEK_FOR_CUES} and {#FLAG_EMIT_RAW_SUBTITLE_DATA}.
   */
  @Documented
  @Retention(RetentionPolicy.SOURCE)
  @Target(TYPE_USE)
  @IntDef(
      flag = true,
      value = {FLAG_DISABLE_SEEK_FOR_CUES, FLAG_EMIT_RAW_SUBTITLE_DATA})
  public @interface Flags {}

  /**
   * Hook invoked for Dolby Vision related Matroska data.
   *
   * <p>This is a phase-2 integration seam for DV7 conversion experiments. The extractor keeps
   * existing behavior unless this hook is provided.
   */
  public interface DolbyVisionSampleTransformer {

    /** Opt in to retaining an unmodified IDR for this track's decoder, including on resume. */
    default boolean needsDolbyVisionIdr() {
      return false;
    }

    /**
     * Returns whether this transformer actually wants to process samples for the given track.
     */
    default boolean shouldTransform(
        @Nullable String codecs, @Nullable byte[] dolbyVisionConfigBytes) {
      return true;
    }

    /**
     * Called when Dolby Vision BlockAdditional data is encountered for an HEVC track.
     *
     * @param blockAdditionalData Block additional payload bytes.
     * @param blockAddIdType Dolby Vision BlockAddIdType ({@code dvcc}/{@code dvvc}).
     * @param dolbyVisionConfigBytes Track-level Dolby Vision config bytes, if available.
     * @return Payload to retain for the associated sample, or null to keep original data.
     */
    @Nullable
    default byte[] onDolbyVisionBlockAdditionalData(
        byte[] blockAdditionalData, int blockAddIdType, @Nullable byte[] dolbyVisionConfigBytes) {
      return null;
    }

    /**
     * Called before writing an HEVC sample that has pending Dolby Vision block-additional bytes.
     *
     * <p>Current spike wiring is telemetry/inspection only. A future phase may allow replacing the
     * sample payload at this point.
     */
    default void onHevcSample(
        int sampleSizeBytes,
        @Nullable byte[] blockAdditionalData,
        @Nullable byte[] dolbyVisionConfigBytes) {}

    /**
     * Optionally rewrites an HEVC sample payload.
     *
     * <p>Reads the first {@code sampleLength} bytes of {@code sampleLengthDelimitedData}. A non-null
     * result is the transformer's reusable buffer, valid for {@link #lastTransformedSampleLength()}
     * bytes and only until the next call; null keeps the original payload.
     *
     * @param sampleLengthDelimitedData Sample payload in length-delimited NAL format.
     * @param sampleLength Number of valid bytes in {@code sampleLengthDelimitedData}.
     * @param nalUnitLengthFieldLength Length field size in bytes.
     * @param blockAdditionalData Block additional payload associated with this sample.
     * @param dolbyVisionConfigBytes Track-level Dolby Vision config bytes, if available.
     * @return Reusable buffer with the rewritten sample, or null to keep original.
     */
    @Nullable
    default byte[] transformHevcSample(
        byte[] sampleLengthDelimitedData,
        int sampleLength,
        int nalUnitLengthFieldLength,
        @Nullable byte[] blockAdditionalData,
        @Nullable byte[] dolbyVisionConfigBytes) {
      return null;
    }

    /** Valid byte count of the buffer returned by the last {@link #transformHevcSample} call. */
    default int lastTransformedSampleLength() {
      return 0;
    }

    /**
     * Optionally rewrites an AV1 sample payload (a temporal unit of OBUs).
     *
     * <p>Same contract as {@link #transformHevcSample}: reads the first
     * {@code sampleLength} bytes; a non-null result uses
     * {@link #lastTransformedSampleLength()} as its valid length.
     */
    @Nullable
    default byte[] transformAv1Sample(byte[] sample, int sampleLength) {
      return null;
    }

    /**
     * Optionally rewrites Dolby Vision codec signaling for output {@link Format}.
     *
     * <p>This is used when sample-level metadata conversion changes the effective Dolby Vision
     * profile (for example DV7 to DV8.1), but container-level codec signaling would otherwise still
     * advertise the source profile.
     *
     * @param codecs Existing codec string (for example {@code dvhe.07.06}).
     * @param dolbyVisionConfigBytes Track-level Dolby Vision config bytes, if available.
     * @return Replacement codec string, or null to keep original signaling.
     */
    @Nullable
    default String onDolbyVisionCodecString(
        @Nullable String codecs, @Nullable byte[] dolbyVisionConfigBytes) {
      return null;
    }

    /**
     * Returns whether this transformer still wants a one-shot peek at an HEVC Dolby Vision RPU
     * NAL (type 62) to inspect stream metadata (e.g. MEL/FEL, CM version) without rewriting
     * samples.
     */
    default boolean needsDolbyVisionRpuInspection() {
      return false;
    }

    /**
     * Called once with the raw bytes of an in-band HEVC UNSPEC 62 RPU NAL when sample rewriting
     * is inactive. Returns {@code true} once metadata has been inspected so subsequent samples
     * bypass inspection completely.
     */
    default boolean onDolbyVisionRpuNal(
        byte[] rpuNalData, @Nullable byte[] dolbyVisionConfigBytes) {
      return false;
    }
  }

  /**
   * Flag to disable seeking for cues.
   *
   * <p>Normally (i.e. when this flag is not set) the extractor will seek to the cues element if its
   * position is specified in the seek head and if it's after the first cluster. Setting this flag
   * disables seeking to the cues element. If the cues element is after the first cluster then the
   * media is treated as being unseekable.
   */
  public static final int FLAG_DISABLE_SEEK_FOR_CUES = 1;

  /**
   * Flag to use the source subtitle formats without modification. If unset, subtitles will be
   * transcoded to {@link MimeTypes#APPLICATION_MEDIA3_CUES} during extraction.
   */
  public static final int FLAG_EMIT_RAW_SUBTITLE_DATA = 1 << 1; // 2

  /**
   * @deprecated Use {@link #newFactory(SubtitleParser.Factory)} instead.
   */
  @Deprecated
  public static final ExtractorsFactory FACTORY =
      () ->
          new Extractor[] {
            new MatroskaExtractor(SubtitleParser.Factory.UNSUPPORTED, FLAG_EMIT_RAW_SUBTITLE_DATA)
          };

  private static final String TAG = "MatroskaExtractor";

  // Encoders repeat the alternative transfer SEI on random access points, so a few leading
  // samples cover streams whose first sample doesn't carry it.
  private static final int MAX_HEVC_ALTERNATIVE_TRANSFER_SAMPLES = 8;

  // One-shot inspection cap for in-band UNSPEC 62 RPU NALs when full sample rewriting is off.
  private static final int MAX_DOVI_RPU_INSPECT_SAMPLES = 5;
  private static final int MAX_DOVI_RPU_NAL_SIZE = 64 * 1024;

  private static final int UNSET_ENTRY_ID = -1;

  private static final int BLOCK_STATE_START = 0;
  private static final int BLOCK_STATE_HEADER = 1;
  private static final int BLOCK_STATE_DATA = 2;

  /** Lives on a single track's Format, never shared between source files. */
  public static final class DolbyVisionPrimer {
    @Nullable public volatile byte[] idr;
    private boolean pending = true;
  }

  private static final int MAX_DV_PEEK_BYTES = 1024 * 1024;
  // Bounds for the early DTS mime scan that peeks ahead right after the Tracks element.
  private static final int MAX_EARLY_DTS_SCAN_BYTES = 8 * 1024 * 1024;
  private static final int MAX_EARLY_DTS_FRAME_BYTES = 256 * 1024;
  private static final int MAX_EBML_HEADER_SIZE = 12; // 4-byte id + 8-byte data size.
  private static final int MAX_SEEK_HEAD_FOLLOWS = 4;
  // Cues up to this size are read in one go and walked in memory (see readWholeCues), which holds
  // them twice for a moment (the peek buffer and the copy). Remuxes carry 1-2 MB of them; larger
  // ones are read element by element as before.
  private static final int MAX_WHOLE_CUES_BYTES = 4 * 1024 * 1024;
  private static final int MAX_EBML_ID_BYTES = 4;

  private static final String DOC_TYPE_MATROSKA = "matroska";
  private static final String DOC_TYPE_WEBM = "webm";
  private static final String CODEC_ID_VP8 = "V_VP8";
  private static final String CODEC_ID_VP9 = "V_VP9";
  private static final String CODEC_ID_AV1 = "V_AV1";
  private static final String CODEC_ID_MPEG2 = "V_MPEG2";
  private static final String CODEC_ID_MPEG4_SP = "V_MPEG4/ISO/SP";
  private static final String CODEC_ID_MPEG4_ASP = "V_MPEG4/ISO/ASP";
  private static final String CODEC_ID_MPEG4_AP = "V_MPEG4/ISO/AP";
  private static final String CODEC_ID_H264 = "V_MPEG4/ISO/AVC";
  private static final String CODEC_ID_H265 = "V_MPEGH/ISO/HEVC";
  private static final String CODEC_ID_FOURCC = "V_MS/VFW/FOURCC";
  private static final String CODEC_ID_THEORA = "V_THEORA";
  private static final String CODEC_ID_VORBIS = "A_VORBIS";
  private static final String CODEC_ID_OPUS = "A_OPUS";
  private static final String CODEC_ID_AAC = "A_AAC";
  private static final String CODEC_ID_MP2 = "A_MPEG/L2";
  private static final String CODEC_ID_MP3 = "A_MPEG/L3";
  private static final String CODEC_ID_AC3 = "A_AC3";
  private static final String CODEC_ID_E_AC3 = "A_EAC3";
  private static final String CODEC_ID_TRUEHD = "A_TRUEHD";
  private static final String CODEC_ID_DTS = "A_DTS";
  private static final String CODEC_ID_DTS_EXPRESS = "A_DTS/EXPRESS";
  private static final String CODEC_ID_DTS_LOSSLESS = "A_DTS/LOSSLESS";
  private static final String CODEC_ID_FLAC = "A_FLAC";
  private static final String CODEC_ID_ACM = "A_MS/ACM";
  private static final String CODEC_ID_PCM_INT_LIT = "A_PCM/INT/LIT";
  private static final String CODEC_ID_PCM_INT_BIG = "A_PCM/INT/BIG";
  private static final String CODEC_ID_PCM_FLOAT = "A_PCM/FLOAT/IEEE";
  private static final String CODEC_ID_SUBRIP = "S_TEXT/UTF8";
  private static final String CODEC_ID_ASS = "S_TEXT/ASS";
  private static final String CODEC_ID_SSA = "S_TEXT/SSA";
  private static final String CODEC_ID_VTT = "S_TEXT/WEBVTT";
  private static final String CODEC_ID_VOBSUB = "S_VOBSUB";
  private static final String CODEC_ID_PGS = "S_HDMV/PGS";
  private static final String CODEC_ID_DVBSUB = "S_DVBSUB";

  private static final int VORBIS_MAX_INPUT_SIZE = 8192;
  private static final int OPUS_MAX_INPUT_SIZE = 5760;
  private static final int ENCRYPTION_IV_SIZE = 8;

  private static final int ID_EBML = 0x1A45DFA3;
  private static final int ID_EBML_READ_VERSION = 0x42F7;
  private static final int ID_DOC_TYPE = 0x4282;
  private static final int ID_DOC_TYPE_READ_VERSION = 0x4285;
  private static final int ID_SEGMENT = 0x18538067;
  private static final int ID_SEGMENT_INFO = 0x1549A966;
  private static final int ID_SEEK_HEAD = 0x114D9B74;
  private static final int ID_SEEK = 0x4DBB;
  private static final int ID_SEEK_ID = 0x53AB;
  private static final int ID_SEEK_POSITION = 0x53AC;
  private static final int ID_INFO = 0x1549A966;
  private static final int ID_TIMECODE_SCALE = 0x2AD7B1;
  private static final int ID_DURATION = 0x4489;
  private static final int ID_CLUSTER = 0x1F43B675;
  private static final int ID_TIME_CODE = 0xE7;
  private static final int ID_SIMPLE_BLOCK = 0xA3;
  private static final int ID_BLOCK_GROUP = 0xA0;
  private static final int ID_BLOCK = 0xA1;
  private static final int ID_BLOCK_DURATION = 0x9B;
  private static final int ID_BLOCK_ADDITIONS = 0x75A1;
  private static final int ID_BLOCK_MORE = 0xA6;
  private static final int ID_BLOCK_ADD_ID = 0xEE;
  private static final int ID_BLOCK_ADDITIONAL = 0xA5;
  private static final int ID_REFERENCE_BLOCK = 0xFB;
  private static final int ID_TRACKS = 0x1654AE6B;
  private static final int ID_TRACK_ENTRY = 0xAE;
  private static final int ID_TRACK_NUMBER = 0xD7;
  private static final int ID_TRACK_TYPE = 0x83;
  private static final int ID_FLAG_DEFAULT = 0x88;
  private static final int ID_FLAG_FORCED = 0x55AA;
  private static final int ID_DEFAULT_DURATION = 0x23E383;
  private static final int ID_MAX_BLOCK_ADDITION_ID = 0x55EE;
  private static final int ID_BLOCK_ADDITION_MAPPING = 0x41E4;
  private static final int ID_BLOCK_ADD_ID_TYPE = 0x41E7;
  private static final int ID_BLOCK_ADD_ID_EXTRA_DATA = 0x41ED;
  private static final int ID_NAME = 0x536E;
  private static final int ID_CODEC_ID = 0x86;
  private static final int ID_CODEC_PRIVATE = 0x63A2;
  private static final int ID_CODEC_DELAY = 0x56AA;
  private static final int ID_SEEK_PRE_ROLL = 0x56BB;
  private static final int ID_DISCARD_PADDING = 0x75A2;
  private static final int ID_VIDEO = 0xE0;
  private static final int ID_PIXEL_WIDTH = 0xB0;
  private static final int ID_PIXEL_HEIGHT = 0xBA;
  private static final int ID_DISPLAY_WIDTH = 0x54B0;
  private static final int ID_DISPLAY_HEIGHT = 0x54BA;
  private static final int ID_DISPLAY_UNIT = 0x54B2;
  private static final int ID_AUDIO = 0xE1;
  private static final int ID_CHANNELS = 0x9F;
  private static final int ID_AUDIO_BIT_DEPTH = 0x6264;
  private static final int ID_SAMPLING_FREQUENCY = 0xB5;
  private static final int ID_CONTENT_ENCODINGS = 0x6D80;
  private static final int ID_CONTENT_ENCODING = 0x6240;
  private static final int ID_CONTENT_ENCODING_ORDER = 0x5031;
  private static final int ID_CONTENT_ENCODING_SCOPE = 0x5032;
  private static final int ID_CONTENT_COMPRESSION = 0x5034;
  private static final int ID_CONTENT_COMPRESSION_ALGORITHM = 0x4254;
  private static final int ID_CONTENT_COMPRESSION_SETTINGS = 0x4255;

  /** Matroska {@code ContentCompAlgo} value for zlib-compressed sample payloads. */
  private static final int CONTENT_COMPRESSION_ZLIB = 0;
  /** Matroska {@code ContentCompAlgo} value for header stripping. */
  private static final int CONTENT_COMPRESSION_HEADER_STRIP = 3;
  /** Track has no Matroska content compression configured. */
  private static final int CONTENT_COMPRESSION_NONE = -1;
  private static final int ID_CONTENT_ENCRYPTION = 0x5035;
  private static final int ID_CONTENT_ENCRYPTION_ALGORITHM = 0x47E1;
  private static final int ID_CONTENT_ENCRYPTION_KEY_ID = 0x47E2;
  private static final int ID_CONTENT_ENCRYPTION_AES_SETTINGS = 0x47E7;
  private static final int ID_CONTENT_ENCRYPTION_AES_SETTINGS_CIPHER_MODE = 0x47E8;
  private static final int ID_CUES = 0x1C53BB6B;
  private static final int ID_CUE_POINT = 0xBB;
  private static final int ID_CUE_TIME = 0xB3;
  private static final int ID_CUE_TRACK = 0xF7;
  private static final int ID_CUE_TRACK_POSITIONS = 0xB7;
  private static final int ID_CUE_CLUSTER_POSITION = 0xF1;
  private static final int ID_CUE_RELATIVE_POSITION = 0xF0;
  private static final int ID_LANGUAGE = 0x22B59C;
  private static final int ID_PROJECTION = 0x7670;
  private static final int ID_PROJECTION_TYPE = 0x7671;
  private static final int ID_PROJECTION_PRIVATE = 0x7672;
  private static final int ID_PROJECTION_POSE_YAW = 0x7673;
  private static final int ID_PROJECTION_POSE_PITCH = 0x7674;
  private static final int ID_PROJECTION_POSE_ROLL = 0x7675;
  private static final int ID_STEREO_MODE = 0x53B8;
  private static final int ID_COLOUR = 0x55B0;
  private static final int ID_COLOUR_RANGE = 0x55B9;
  private static final int ID_COLOUR_BITS_PER_CHANNEL = 0x55B2;
  private static final int ID_COLOUR_TRANSFER = 0x55BA;
  private static final int ID_COLOUR_PRIMARIES = 0x55BB;
  private static final int ID_MAX_CLL = 0x55BC;
  private static final int ID_MAX_FALL = 0x55BD;
  private static final int ID_MASTERING_METADATA = 0x55D0;
  private static final int ID_PRIMARY_R_CHROMATICITY_X = 0x55D1;
  private static final int ID_PRIMARY_R_CHROMATICITY_Y = 0x55D2;
  private static final int ID_PRIMARY_G_CHROMATICITY_X = 0x55D3;
  private static final int ID_PRIMARY_G_CHROMATICITY_Y = 0x55D4;
  private static final int ID_PRIMARY_B_CHROMATICITY_X = 0x55D5;
  private static final int ID_PRIMARY_B_CHROMATICITY_Y = 0x55D6;
  private static final int ID_WHITE_POINT_CHROMATICITY_X = 0x55D7;
  private static final int ID_WHITE_POINT_CHROMATICITY_Y = 0x55D8;
  private static final int ID_LUMNINANCE_MAX = 0x55D9;
  private static final int ID_LUMNINANCE_MIN = 0x55DA;

  /**
   * BlockAddID value for ITU T.35 metadata in a VP9 track. See also
   * https://www.webmproject.org/docs/container/.
   */
  private static final int BLOCK_ADDITIONAL_ID_VP9_ITU_T_35 = 4;

  /**
   * BlockAddIdType value for Dolby Vision configuration with profile <= 7. See also
   * https://www.matroska.org/technical/codec_specs.html.
   */
  private static final int BLOCK_ADD_ID_TYPE_DVCC = 0x64766343;

  /**
   * BlockAddIdType value for Dolby Vision configuration with profile > 7. See also
   * https://www.matroska.org/technical/codec_specs.html.
   */
  private static final int BLOCK_ADD_ID_TYPE_DVVC = 0x64767643;

  private static final int LACING_NONE = 0;
  private static final int LACING_XIPH = 1;
  private static final int LACING_FIXED_SIZE = 2;
  private static final int LACING_EBML = 3;

  private static final int FOURCC_COMPRESSION_DIVX = 0x58564944;
  private static final int FOURCC_COMPRESSION_H263 = 0x33363248;
  private static final int FOURCC_COMPRESSION_VC1 = 0x31435657;

  /** The maximum number of chunks to scan when searching for a thumbnail. */
  private static final int MAX_CHUNKS_TO_SCAN_FOR_THUMBNAIL = 20;

  /** The maximum duration to scan for a thumbnail, in microseconds. */
  private static final long MAX_DURATION_US_TO_SCAN_FOR_THUMBNAIL = 10_000_000L;

  /**
   * A template for the prefix that must be added to each subrip sample.
   *
   * <p>The display time of each subtitle is passed as {@code timeUs} to {@link
   * TrackOutput#sampleMetadata}. The start and end timecodes in this template are relative to
   * {@code timeUs}. Hence the start timecode is always zero. The 12 byte end timecode starting at
   * {@link #SUBRIP_PREFIX_END_TIMECODE_OFFSET} is set to a placeholder value, and must be replaced
   * with the duration of the subtitle.
   *
   * <p>Equivalent to the UTF-8 string: "1\n00:00:00,000 --> 00:00:00,000\n".
   */
  private static final byte[] SUBRIP_PREFIX =
      new byte[] {
        49, 10, 48, 48, 58, 48, 48, 58, 48, 48, 44, 48, 48, 48, 32, 45, 45, 62, 32, 48, 48, 58, 48,
        48, 58, 48, 48, 44, 48, 48, 48, 10
      };

  /** The byte offset of the end timecode in {@link #SUBRIP_PREFIX}. */
  private static final int SUBRIP_PREFIX_END_TIMECODE_OFFSET = 19;

  /**
   * The value by which to divide a time in microseconds to convert it to the unit of the last value
   * in a subrip timecode (milliseconds).
   */
  private static final long SUBRIP_TIMECODE_LAST_VALUE_SCALING_FACTOR = 1000;

  /** The format of a subrip timecode. */
  private static final String SUBRIP_TIMECODE_FORMAT = "%02d:%02d:%02d,%03d";

  /** Matroska specific format line for SSA subtitles. */
  private static final byte[] SSA_DIALOGUE_FORMAT =
      Util.getUtf8Bytes(
          "Format: Start, End, "
              + "ReadOrder, Layer, Style, Name, MarginL, MarginR, MarginV, Effect, Text");

  /**
   * A template for the prefix that must be added to each SSA sample.
   *
   * <p>The display time of each subtitle is passed as {@code timeUs} to {@link
   * TrackOutput#sampleMetadata}. The start and end timecodes in this template are relative to
   * {@code timeUs}. Hence the start timecode is always zero. The 12 byte end timecode starting at
   * {@link #SUBRIP_PREFIX_END_TIMECODE_OFFSET} is set to a placeholder value, and must be replaced
   * with the duration of the subtitle.
   *
   * <p>Equivalent to the UTF-8 string: "Dialogue: 0:00:00:00,0:00:00:00,".
   */
  private static final byte[] SSA_PREFIX =
      new byte[] {
        68, 105, 97, 108, 111, 103, 117, 101, 58, 32, 48, 58, 48, 48, 58, 48, 48, 58, 48, 48, 44,
        48, 58, 48, 48, 58, 48, 48, 58, 48, 48, 44
      };

  /** The byte offset of the end timecode in {@link #SSA_PREFIX}. */
  private static final int SSA_PREFIX_END_TIMECODE_OFFSET = 21;

  /**
   * The value by which to divide a time in microseconds to convert it to the unit of the last value
   * in an SSA timecode (1/100ths of a second).
   */
  private static final long SSA_TIMECODE_LAST_VALUE_SCALING_FACTOR = 10_000;

  /** The format of an SSA timecode. */
  private static final String SSA_TIMECODE_FORMAT = "%01d:%02d:%02d:%02d";

  /**
   * A template for the prefix that must be added to each VTT sample.
   *
   * <p>The display time of each subtitle is passed as {@code timeUs} to {@link
   * TrackOutput#sampleMetadata}. The start and end timecodes in this template are relative to
   * {@code timeUs}. Hence the start timecode is always zero. The 12 byte end timecode starting at
   * {@link #VTT_PREFIX_END_TIMECODE_OFFSET} is set to a placeholder value, and must be replaced
   * with the duration of the subtitle.
   *
   * <p>Equivalent to the UTF-8 string: "WEBVTT\n\n00:00:00.000 --> 00:00:00.000\n".
   */
  private static final byte[] VTT_PREFIX =
      new byte[] {
        87, 69, 66, 86, 84, 84, 10, 10, 48, 48, 58, 48, 48, 58, 48, 48, 46, 48, 48, 48, 32, 45, 45,
        62, 32, 48, 48, 58, 48, 48, 58, 48, 48, 46, 48, 48, 48, 10
      };

  /** The byte offset of the end timecode in {@link #VTT_PREFIX}. */
  private static final int VTT_PREFIX_END_TIMECODE_OFFSET = 25;

  /**
   * The value by which to divide a time in microseconds to convert it to the unit of the last value
   * in a VTT timecode (milliseconds).
   */
  private static final long VTT_TIMECODE_LAST_VALUE_SCALING_FACTOR = 1000;

  /** The format of a VTT timecode. */
  private static final String VTT_TIMECODE_FORMAT = "%02d:%02d:%02d.%03d";

  /** The length in bytes of a WAVEFORMATEX structure. */
  private static final int WAVE_FORMAT_SIZE = 18;

  /** Format tag indicating a WAVEFORMATEXTENSIBLE structure. */
  private static final int WAVE_FORMAT_EXTENSIBLE = 0xFFFE;

  /** Format tag for PCM. */
  private static final int WAVE_FORMAT_PCM = 1;

  /** Sub format for PCM. */
  private static final UUID WAVE_SUBFORMAT_PCM = new UUID(0x0100000000001000L, 0x800000AA00389B71L);

  /** Some HTC devices signal rotation in track names. */
  private static final Map<String, Integer> TRACK_NAME_TO_ROTATION_DEGREES;

  static {
    Map<String, Integer> trackNameToRotationDegrees = new HashMap<>();
    trackNameToRotationDegrees.put("htc_video_rotA-000", 0);
    trackNameToRotationDegrees.put("htc_video_rotA-090", 90);
    trackNameToRotationDegrees.put("htc_video_rotA-180", 180);
    trackNameToRotationDegrees.put("htc_video_rotA-270", 270);
    TRACK_NAME_TO_ROTATION_DEGREES = Collections.unmodifiableMap(trackNameToRotationDegrees);
  }

  private final EbmlReader reader;
  private final VarintReader varintReader;
  private final SparseArray<Track> tracks;
  private final boolean seekForCuesEnabled;
  private final boolean parseSubtitlesDuringExtraction;
  private final SubtitleParser.Factory subtitleParserFactory;
  @Nullable private final DolbyVisionSampleTransformer dolbyVisionSampleTransformer;

  /** Returns the Dolby Vision sample transformer, if one was provided at construction time. */
  @Nullable
  public DolbyVisionSampleTransformer getDolbyVisionSampleTransformer() {
    return dolbyVisionSampleTransformer;
  }

  // Temporary arrays.
  private final ParsableByteArray nalStartCode;
  private final ParsableByteArray nalLength;
  private final ParsableByteArray scratch;
  private final ParsableByteArray vorbisNumPageSamples;
  private final ParsableByteArray seekEntryIdBytes;
  private final ParsableByteArray sampleStrippedBytes;
  private final byte[] rpuNalPeekHeader = new byte[1];
  private final ParsableByteArray subtitleSample;
  private final ParsableByteArray encryptionInitializationVector;
  private final ParsableByteArray encryptionSubsampleData;
  private final ParsableByteArray supplementalData;
  private @MonotonicNonNull ByteBuffer encryptionSubsampleDataBuffer;

  // Reused per-sample read buffer for Dolby Vision conversion; grows to the largest sample.
  private byte[] dolbyVisionSampleBuffer = new byte[0];

  /** Reused zlib inflater for {@code ContentCompAlgo=0} tracks. */
  private final MatroskaZlibSampleDecompressor zlibSampleDecompressor =
      new MatroskaZlibSampleDecompressor();
  /**
   * When non-null, {@link #writeSampleData} is reading decompressed sample bytes from this buffer
   * instead of the upstream {@link ExtractorInput}.
   */
  @Nullable private ParsableByteArray zlibSampleSource;

  private long segmentContentSize;
  private long segmentContentPosition = C.INDEX_UNSET;
  private long timecodeScale = C.TIME_UNSET;
  private long durationTimecode = C.TIME_UNSET;
  private long durationUs = C.TIME_UNSET;
  private boolean isWebm;
  private boolean pendingEndTracks;

  /**
   * Set when the Tracks master element has been parsed but its publish/finish step is
   * deferred until {@link #read} regains control, so the early DTS scan can refine DTS mime
   * types from the upcoming cluster data before formats reach the track selector.
   */
  private boolean pendingFinishTracks;

  // Reused scratch for the early DTS peek scan; grows on demand up to the scan budget.
  private byte[] earlyDtsScanBuffer = new byte[64 * 1024];

  // The track corresponding to the current TrackEntry element, or null.
  @Nullable private Track currentTrack;

  // Whether a seek map has been sent to the output.
  private boolean sentSeekMap;

  // Master seek entry related elements.
  private int seekEntryId;
  private long seekEntryPosition;

  // Cue related elements.
  private final SparseArray<List<MatroskaSeekMap.CuePointData>> perTrackCues;
  private boolean inCuesElement;
  private long currentCueTimeUs = C.TIME_UNSET;
  private int currentCueTrackNumber = C.INDEX_UNSET;
  private long currentCueClusterPosition = C.INDEX_UNSET;
  private long currentCueRelativePosition = C.INDEX_UNSET;
  private int primarySeekTrackNumber = C.INDEX_UNSET;
  private boolean seekForCues;
  private long cuesContentPosition = C.INDEX_UNSET;
  private long pendingSeekHeadPosition = C.INDEX_UNSET;
  private boolean seekForSeekHead;
  private int followedSeekHeadCount;
  private long seekPositionAfterBuildingCues = C.INDEX_UNSET;
  // Cues the in-memory walk turned down, and where to go back to read them element by element.
  private long wholeCuesRejectedContentPosition = C.INDEX_UNSET;
  private long pendingWholeCuesRetryPosition = C.INDEX_UNSET;
  /** Off in tests that compare the in-memory walk with the reader. */
  boolean readCuesWhole = true;
  // Tracks placed after the Clusters (the SeekHead points at them): read them before any Cluster.
  private long tracksContentPosition = C.INDEX_UNSET;
  private boolean seekForTracks;
  private boolean seekedForTracks;
  private boolean returnFromTracks;
  private long seekPositionAfterReadingTracks = C.INDEX_UNSET;
  private long clusterTimecodeUs = C.TIME_UNSET;

  // Reading state.
  private boolean haveOutputSample;

  // Block reading state.
  private int blockState;
  private long blockTimeUs;
  private long blockDurationUs;
  private int blockSampleIndex;
  private int blockSampleCount;
  private int[] blockSampleSizes;
  private int blockTrackNumber;
  private int blockTrackNumberLength;
  private @C.BufferFlags int blockFlags;
  private int blockAdditionalId;
  private boolean blockHasReferenceBlock;
  private long blockGroupDiscardPaddingNs;

  // Sample writing state.
  private int sampleBytesRead;
  private int sampleBytesWritten;
  private int sampleCurrentNalBytesRemaining;
  private boolean sampleEncodingHandled;
  private boolean sampleSignalByteRead;
  private boolean samplePartitionCountRead;
  private int samplePartitionCount;
  private byte sampleSignalByte;
  private boolean sampleInitializationVectorRead;

  // Extractor outputs.
  private @MonotonicNonNull ExtractorOutput extractorOutput;

  /**
   * @deprecated Use {@link #MatroskaExtractor(SubtitleParser.Factory)} instead.
   */
  @Deprecated
  public MatroskaExtractor() {
    this(
        new DefaultEbmlReader(),
        FLAG_EMIT_RAW_SUBTITLE_DATA,
        SubtitleParser.Factory.UNSUPPORTED,
        /* dolbyVisionSampleTransformer= */ null);
  }

  /**
   * @deprecated Use {@link #MatroskaExtractor(SubtitleParser.Factory, int)} instead.
   */
  @Deprecated
  public MatroskaExtractor(@Flags int flags) {
    this(
        new DefaultEbmlReader(),
        flags | FLAG_EMIT_RAW_SUBTITLE_DATA,
        SubtitleParser.Factory.UNSUPPORTED,
        /* dolbyVisionSampleTransformer= */ null);
  }

  /**
   * Constructs an instance.
   *
   * @param subtitleParserFactory The {@link SubtitleParser.Factory} for parsing subtitles during
   *     extraction.
   */
  public MatroskaExtractor(SubtitleParser.Factory subtitleParserFactory) {
    this(
        new DefaultEbmlReader(),
        /* flags= */ 0,
        subtitleParserFactory,
        /* dolbyVisionSampleTransformer= */ null);
  }

  /**
   * Constructs an instance.
   *
   * @param subtitleParserFactory The {@link SubtitleParser.Factory} for parsing subtitles during
   *     extraction.
   * @param flags Flags that control the extractor's behavior.
   */
  public MatroskaExtractor(SubtitleParser.Factory subtitleParserFactory, @Flags int flags) {
    this(
        new DefaultEbmlReader(),
        flags,
        subtitleParserFactory,
        /* dolbyVisionSampleTransformer= */ null);
  }

  /**
   * Constructs an instance with an optional Dolby Vision sample hook.
   *
   * @param subtitleParserFactory The {@link SubtitleParser.Factory} for parsing subtitles during
   *     extraction.
   * @param flags Flags that control the extractor's behavior.
   * @param dolbyVisionSampleTransformer Optional hook for DV sample processing.
   */
  public MatroskaExtractor(
      SubtitleParser.Factory subtitleParserFactory,
      @Flags int flags,
      @Nullable DolbyVisionSampleTransformer dolbyVisionSampleTransformer) {
    this(new DefaultEbmlReader(), flags, subtitleParserFactory, dolbyVisionSampleTransformer);
  }

  /* package */ MatroskaExtractor(
      EbmlReader reader, @Flags int flags, SubtitleParser.Factory subtitleParserFactory) {
    this(
        reader,
        flags,
        subtitleParserFactory,
        /* dolbyVisionSampleTransformer= */ null);
  }

  /* package */ MatroskaExtractor(
      EbmlReader reader,
      @Flags int flags,
      SubtitleParser.Factory subtitleParserFactory,
      @Nullable DolbyVisionSampleTransformer dolbyVisionSampleTransformer) {
    this.reader = reader;
    this.reader.init(new InnerEbmlProcessor());
    this.subtitleParserFactory = subtitleParserFactory;
    this.dolbyVisionSampleTransformer = dolbyVisionSampleTransformer;
    this.perTrackCues = new SparseArray<>();
    seekForCuesEnabled = (flags & FLAG_DISABLE_SEEK_FOR_CUES) == 0;
    parseSubtitlesDuringExtraction = (flags & FLAG_EMIT_RAW_SUBTITLE_DATA) == 0;
    varintReader = new VarintReader();
    tracks = new SparseArray<>();
    scratch = new ParsableByteArray(4);
    vorbisNumPageSamples = new ParsableByteArray(ByteBuffer.allocate(4).putInt(-1).array());
    seekEntryIdBytes = new ParsableByteArray(4);
    nalStartCode = new ParsableByteArray(NalUnitUtil.NAL_START_CODE);
    nalLength = new ParsableByteArray(4);
    sampleStrippedBytes = new ParsableByteArray();
    subtitleSample = new ParsableByteArray();
    encryptionInitializationVector = new ParsableByteArray(ENCRYPTION_IV_SIZE);
    encryptionSubsampleData = new ParsableByteArray();
    supplementalData = new ParsableByteArray();
    blockSampleSizes = new int[1];
    pendingEndTracks = true;
  }

  @Override
  public final boolean sniff(ExtractorInput input) throws IOException {
    return new Sniffer().sniff(input);
  }

  @Override
  public final void init(ExtractorOutput output) {
    extractorOutput =
        parseSubtitlesDuringExtraction
            ? new SubtitleTranscodingExtractorOutput(output, subtitleParserFactory)
            : output;
  }

  @CallSuper
  @Override
  public void seek(long position, long timeUs) {
    clusterTimecodeUs = C.TIME_UNSET;
    blockState = BLOCK_STATE_START;
    pendingWholeCuesRetryPosition = C.INDEX_UNSET;
    reader.reset();
    varintReader.reset();
    resetWriteSampleData();
    inCuesElement = false;
    currentCueTimeUs = C.TIME_UNSET;
    currentCueTrackNumber = C.INDEX_UNSET;
    currentCueClusterPosition = C.INDEX_UNSET;
    currentCueRelativePosition = C.INDEX_UNSET;
    // To prevent creating duplicate cue points on a re-parse, clear any existing cue data if the
    // seek map has not yet been sent. Once sent, the cue data is considered final, and subsequent
    // Cues elements will be ignored by the parsing logic.
    if (!sentSeekMap) {
      perTrackCues.clear();
    }
    for (int i = 0; i < tracks.size(); i++) {
      tracks.valueAt(i).reset();
    }
  }

  @Override
  public final void release() {
    zlibSampleDecompressor.release();
  }

  @Override
  public final int read(ExtractorInput input, PositionHolder seekPosition) throws IOException {
    try {
      return readFromInput(input, seekPosition);
    } catch (EOFException e) {
      if (sentSeekMap) {
        Log.w(TAG, "MKV stream ended mid-element after seek map; treating as end of input");
        return finishReadAtEndOfInput();
      }
      throw e;
    } catch (ParserException e) {
      if (shouldTreatEbmlErrorAsEndOfInput(input, e)) {
        Log.w(TAG, "Ignoring truncated MKV tail: " + e.getMessage());
        return finishReadAtEndOfInput();
      }
      throw e;
    } catch (IllegalStateException e) {
      if (shouldTreatEbmlErrorAsEndOfInput(input, e)) {
        Log.w(TAG, "Ignoring truncated MKV tail: " + e.getMessage());
        return finishReadAtEndOfInput();
      }
      throw e;
    }
  }

  private int readFromInput(ExtractorInput input, PositionHolder seekPosition) throws IOException {
    haveOutputSample = false;
    boolean continueReading = true;
    while (continueReading && !haveOutputSample) {
      continueReading = reader.read(input);
      if (pendingFinishTracks) {
        pendingFinishTracks = false;
        // Input is positioned right after the Tracks element (typically the first cluster),
        // so the early scan can peek the first DTS block before formats are published.
        analyzePendingTracksEarly(input);
        finishTracksElement();
      }
      if (continueReading && maybeSeekForCues(seekPosition, input.getPosition())) {
        return Extractor.RESULT_SEEK;
      }
    }
    if (!continueReading) {
      return finishReadAtEndOfInput();
    }
    return Extractor.RESULT_CONTINUE;
  }

  private int finishReadAtEndOfInput() throws ParserException {
    if (pendingFinishTracks) {
      pendingFinishTracks = false;
      finishTracksElement();
    }
    for (int i = 0; i < tracks.size(); i++) {
      Track track = tracks.valueAt(i);
      track.assertOutputInitialized();
      track.outputPendingSampleMetadata();
    }
    return Extractor.RESULT_END_OF_INPUT;
  }

  private boolean shouldTreatEbmlErrorAsEndOfInput(ExtractorInput input, Throwable error) {
    if (!sentSeekMap || !isTruncatedEbmlTailError(error)) {
      return false;
    }
    long length = input.getLength();
    long position = input.getPosition();
    if (length == C.LENGTH_UNSET || length <= 0L) {
      return true;
    }
    long remaining = Math.max(0L, length - position);
    long tailBudget = Math.max(8L * 1024L * 1024L, length / 50L);
    return remaining <= tailBudget;
  }

  private static boolean isTruncatedEbmlTailError(Throwable error) {
    String message = error.getMessage();
    if (message == null) {
      return false;
    }
    return message.contains("No valid varint length mask found")
        || message.contains("EBML lacing sample size out of range");
  }

  /**
   * Maps an element ID to a corresponding type.
   *
   * @see EbmlProcessor#getElementType(int)
   */
  @CallSuper
  protected @EbmlProcessor.ElementType int getElementType(int id) {
    switch (id) {
      case ID_EBML:
      case ID_SEGMENT:
      case ID_SEEK_HEAD:
      case ID_SEEK:
      case ID_INFO:
      case ID_CLUSTER:
      case ID_TRACKS:
      case ID_TRACK_ENTRY:
      case ID_BLOCK_ADDITION_MAPPING:
      case ID_AUDIO:
      case ID_VIDEO:
      case ID_CONTENT_ENCODINGS:
      case ID_CONTENT_ENCODING:
      case ID_CONTENT_COMPRESSION:
      case ID_CONTENT_ENCRYPTION:
      case ID_CONTENT_ENCRYPTION_AES_SETTINGS:
      case ID_CUES:
      case ID_CUE_POINT:
      case ID_CUE_TRACK_POSITIONS:
      case ID_BLOCK_GROUP:
      case ID_BLOCK_ADDITIONS:
      case ID_BLOCK_MORE:
      case ID_PROJECTION:
      case ID_COLOUR:
      case ID_MASTERING_METADATA:
        return EbmlProcessor.ELEMENT_TYPE_MASTER;
      case ID_EBML_READ_VERSION:
      case ID_DOC_TYPE_READ_VERSION:
      case ID_SEEK_POSITION:
      case ID_TIMECODE_SCALE:
      case ID_TIME_CODE:
      case ID_BLOCK_DURATION:
      case ID_PIXEL_WIDTH:
      case ID_PIXEL_HEIGHT:
      case ID_DISPLAY_WIDTH:
      case ID_DISPLAY_HEIGHT:
      case ID_DISPLAY_UNIT:
      case ID_TRACK_NUMBER:
      case ID_TRACK_TYPE:
      case ID_FLAG_DEFAULT:
      case ID_FLAG_FORCED:
      case ID_DEFAULT_DURATION:
      case ID_MAX_BLOCK_ADDITION_ID:
      case ID_BLOCK_ADD_ID_TYPE:
      case ID_CODEC_DELAY:
      case ID_SEEK_PRE_ROLL:
      case ID_DISCARD_PADDING:
      case ID_CHANNELS:
      case ID_AUDIO_BIT_DEPTH:
      case ID_CONTENT_ENCODING_ORDER:
      case ID_CONTENT_ENCODING_SCOPE:
      case ID_CONTENT_COMPRESSION_ALGORITHM:
      case ID_CONTENT_ENCRYPTION_ALGORITHM:
      case ID_CONTENT_ENCRYPTION_AES_SETTINGS_CIPHER_MODE:
      case ID_CUE_TIME:
      case ID_CUE_CLUSTER_POSITION:
      case ID_CUE_RELATIVE_POSITION:
      case ID_CUE_TRACK:
      case ID_REFERENCE_BLOCK:
      case ID_STEREO_MODE:
      case ID_COLOUR_BITS_PER_CHANNEL:
      case ID_COLOUR_RANGE:
      case ID_COLOUR_TRANSFER:
      case ID_COLOUR_PRIMARIES:
      case ID_MAX_CLL:
      case ID_MAX_FALL:
      case ID_PROJECTION_TYPE:
      case ID_BLOCK_ADD_ID:
        return EbmlProcessor.ELEMENT_TYPE_UNSIGNED_INT;
      case ID_DOC_TYPE:
      case ID_NAME:
      case ID_CODEC_ID:
      case ID_LANGUAGE:
        return EbmlProcessor.ELEMENT_TYPE_STRING;
      case ID_SEEK_ID:
      case ID_BLOCK_ADD_ID_EXTRA_DATA:
      case ID_CONTENT_COMPRESSION_SETTINGS:
      case ID_CONTENT_ENCRYPTION_KEY_ID:
      case ID_SIMPLE_BLOCK:
      case ID_BLOCK:
      case ID_CODEC_PRIVATE:
      case ID_PROJECTION_PRIVATE:
      case ID_BLOCK_ADDITIONAL:
        return EbmlProcessor.ELEMENT_TYPE_BINARY;
      case ID_DURATION:
      case ID_SAMPLING_FREQUENCY:
      case ID_PRIMARY_R_CHROMATICITY_X:
      case ID_PRIMARY_R_CHROMATICITY_Y:
      case ID_PRIMARY_G_CHROMATICITY_X:
      case ID_PRIMARY_G_CHROMATICITY_Y:
      case ID_PRIMARY_B_CHROMATICITY_X:
      case ID_PRIMARY_B_CHROMATICITY_Y:
      case ID_WHITE_POINT_CHROMATICITY_X:
      case ID_WHITE_POINT_CHROMATICITY_Y:
      case ID_LUMNINANCE_MAX:
      case ID_LUMNINANCE_MIN:
      case ID_PROJECTION_POSE_YAW:
      case ID_PROJECTION_POSE_PITCH:
      case ID_PROJECTION_POSE_ROLL:
        return EbmlProcessor.ELEMENT_TYPE_FLOAT;
      default:
        return EbmlProcessor.ELEMENT_TYPE_UNKNOWN;
    }
  }

  /**
   * Checks if the given id is that of a level 1 element.
   *
   * @see EbmlProcessor#isLevel1Element(int)
   */
  @CallSuper
  protected boolean isLevel1Element(int id) {
    return id == ID_SEGMENT_INFO || id == ID_CLUSTER || id == ID_CUES || id == ID_TRACKS;
  }

  /**
   * Called when the start of a master element is encountered.
   *
   * @see EbmlProcessor#startMasterElement(int, long, long)
   */
  @CallSuper
  protected void startMasterElement(int id, long contentPosition, long contentSize)
      throws ParserException {
    assertInitialized();
    switch (id) {
      case ID_SEGMENT:
        if (segmentContentPosition != C.INDEX_UNSET && segmentContentPosition != contentPosition) {
          throw ParserException.createForMalformedContainer(
              "Multiple Segment elements not supported", /* cause= */ null);
        }
        segmentContentPosition = contentPosition;
        segmentContentSize = contentSize;
        break;
      case ID_SEEK:
        seekEntryId = UNSET_ENTRY_ID;
        seekEntryPosition = C.INDEX_UNSET;
        break;
      case ID_CUES:
        if (!sentSeekMap) {
          inCuesElement = true;
        }
        break;
      case ID_CUE_POINT:
        if (!sentSeekMap) {
          assertInCues(id);
          currentCueTimeUs = C.TIME_UNSET;
        }
        break;
      case ID_CUE_TRACK_POSITIONS:
        if (!sentSeekMap) {
          assertInCues(id);
          currentCueTrackNumber = C.INDEX_UNSET;
          currentCueClusterPosition = C.INDEX_UNSET;
          currentCueRelativePosition = C.INDEX_UNSET;
        }
        break;
      case ID_CLUSTER:
        if (seekPositionAfterReadingTracks != C.INDEX_UNSET) {
          // The SeekHead's Tracks position led to a Cluster instead; go back and carry on.
          returnFromTracks = true;
          break;
        }
        if (shouldSeekForTracksBeforeCluster(
            tracks.size(), tracksContentPosition, contentPosition, seekedForTracks)) {
          // Tracks come after the Clusters. Read them first, or the Cues step below would end
          // tracks with none and the player would never start.
          seekForTracks = true;
          break;
        }
        if (!sentSeekMap) {
          // We need to build cues before parsing the cluster.
          if (seekForCuesEnabled && cuesContentPosition != C.INDEX_UNSET) {
            // We know where the Cues element is located. Seek to request it.
            seekForCues = true;
          } else if (shouldFollowNestedSeekHead(
              seekForCuesEnabled,
              cuesContentPosition,
              pendingSeekHeadPosition,
              followedSeekHeadCount)) {
            seekForSeekHead = true;
          } else {
            // We don't know where the Cues element is located. It's most likely omitted. Allow
            // playback, but disable seeking.
            extractorOutput.seekMap(new SeekMap.Unseekable(durationUs));
            sentSeekMap = true;
          }
        }
        break;
      case ID_BLOCK_GROUP:
        blockHasReferenceBlock = false;
        blockGroupDiscardPaddingNs = 0L;
        break;
      case ID_CONTENT_ENCODING:
        // TODO: check and fail if more than one content encoding is present.
        break;
      case ID_CONTENT_COMPRESSION:
        // Matroska defaults ContentCompAlgo to zlib when the element is present.
        getCurrentTrack(id).contentCompressionAlgorithm = CONTENT_COMPRESSION_ZLIB;
        break;
      case ID_CONTENT_ENCRYPTION:
        getCurrentTrack(id).hasContentEncryption = true;
        break;
      case ID_TRACK_ENTRY:
        currentTrack = new Track();
        currentTrack.isWebm = isWebm;
        break;
      case ID_MASTERING_METADATA:
        getCurrentTrack(id).hasColorInfo = true;
        break;
      default:
        break;
    }
  }

  /**
   * Called when the end of a master element is encountered.
   *
   * @see EbmlProcessor#endMasterElement(int)
   */
  @CallSuper
  protected void endMasterElement(int id) throws ParserException {
    assertInitialized();
    switch (id) {
      case ID_SEGMENT_INFO:
        if (timecodeScale == C.TIME_UNSET) {
          // timecodeScale was omitted. Use the default value.
          timecodeScale = 1000000;
        }
        if (durationTimecode != C.TIME_UNSET) {
          durationUs = scaleTimecodeToUs(durationTimecode);
        }
        break;
      case ID_SEEK:
        if (seekEntryId == UNSET_ENTRY_ID || seekEntryPosition == C.INDEX_UNSET) {
          throw ParserException.createForMalformedContainer(
              "Mandatory element SeekID or SeekPosition not found", /* cause= */ null);
        }
        if (seekEntryId == ID_CUES) {
          cuesContentPosition = seekEntryPosition;
        } else if (seekEntryId == ID_TRACKS) {
          tracksContentPosition = seekEntryPosition;
        } else if (seekEntryId == ID_SEEK_HEAD) {
          pendingSeekHeadPosition =
              nextNestedSeekHeadPosition(
                  seekEntryPosition,
                  cuesContentPosition,
                  pendingSeekHeadPosition,
                  seekPositionAfterBuildingCues);
        }
        break;
      case ID_SEEK_HEAD:
        maybeFollowPendingIndexAfterSeekHead();
        break;
      case ID_CUES:
        if (!sentSeekMap) {
          boolean hasAnyCues = false;
          for (int i = 0; i < perTrackCues.size(); i++) {
            if (!perTrackCues.valueAt(i).isEmpty()) {
              hasAnyCues = true;
              break;
            }
          }
          if (!hasAnyCues || durationUs == C.TIME_UNSET) {
            // Cues are missing, empty, or duration is unknown.
            extractorOutput.seekMap(new SeekMap.Unseekable(durationUs));
          } else {
            for (int i = 0; i < perTrackCues.size(); i++) {
              Collections.sort(perTrackCues.valueAt(i));
            }
            MatroskaSeekMap seekMap =
                new MatroskaSeekMap(
                    perTrackCues,
                    durationUs,
                    primarySeekTrackNumber,
                    segmentContentPosition,
                    segmentContentSize);
            extractorOutput.seekMap(seekMap);
          }
          sentSeekMap = true;
          inCuesElement = false;
          for (int i = 0; i < tracks.size(); i++) {
            Track track = tracks.valueAt(i);
            track.maybeAddThumbnailMetadata(
                perTrackCues, durationUs, segmentContentPosition, segmentContentSize);
            track.assertOutputInitialized();
            track.output.format(checkNotNull(track.format));
          }
          maybeEndTracks();
        }
        break;
      case ID_CUE_TRACK_POSITIONS:
        if (!sentSeekMap) {
          assertInCues(id);
          if (currentCueTimeUs != C.TIME_UNSET
              && currentCueTrackNumber != C.INDEX_UNSET
              && currentCueClusterPosition != C.INDEX_UNSET) {
            List<MatroskaSeekMap.CuePointData> trackCues = perTrackCues.get(currentCueTrackNumber);
            if (trackCues == null) {
              trackCues = new ArrayList<>();
              perTrackCues.put(currentCueTrackNumber, trackCues);
            }
            trackCues.add(
                new MatroskaSeekMap.CuePointData(
                    currentCueTimeUs,
                    /* clusterPosition= */ segmentContentPosition + currentCueClusterPosition,
                    /* relativePosition= */ currentCueRelativePosition));
          }
        }
        break;
      case ID_BLOCK_GROUP:
        if (blockState != BLOCK_STATE_DATA) {
          // We've skipped this block (due to incompatible track number).
          return;
        }
        Track track = tracks.get(blockTrackNumber);
        track.assertOutputInitialized();
        if (blockGroupDiscardPaddingNs > 0L && CODEC_ID_OPUS.equals(track.codecId)) {
          // For Opus, attach DiscardPadding to the block group samples as supplemental data.
          supplementalData.reset(
              ByteBuffer.allocate(8)
                  .order(ByteOrder.LITTLE_ENDIAN)
                  .putLong(blockGroupDiscardPaddingNs)
                  .array());
        }

        // Commit sample metadata.
        int sampleOffset = 0;
        for (int i = 0; i < blockSampleCount; i++) {
          sampleOffset += blockSampleSizes[i];
        }
        for (int i = 0; i < blockSampleCount; i++) {
          long sampleTimeUs = blockTimeUs + (i * track.defaultSampleDurationNs) / 1000;
          int sampleFlags = blockFlags;
          if (i == 0 && !blockHasReferenceBlock) {
            // If the ReferenceBlock element was not found in this block, then the first frame is a
            // keyframe.
            sampleFlags |= C.BUFFER_FLAG_KEY_FRAME;
          }
          int sampleSize = blockSampleSizes[i];
          sampleOffset -= sampleSize; // The offset is to the end of the sample.
          commitSampleToOutput(track, sampleTimeUs, sampleFlags, sampleSize, sampleOffset);
        }
        blockState = BLOCK_STATE_START;
        break;
      case ID_CONTENT_ENCODING:
        assertInTrackEntry(id);
        if (currentTrack.hasContentEncryption) {
          if (currentTrack.cryptoData == null) {
            throw ParserException.createForMalformedContainer(
                "Encrypted Track found but ContentEncKeyID was not found", /* cause= */ null);
          }
          currentTrack.drmInitData =
              new DrmInitData(
                  new SchemeData(
                      C.UUID_NIL, MimeTypes.VIDEO_WEBM, currentTrack.cryptoData.encryptionKey));
        }
        break;
      case ID_CONTENT_ENCODINGS:
        assertInTrackEntry(id);
        if (currentTrack.hasContentEncryption && currentTrack.sampleStrippedBytes != null) {
          throw ParserException.createForMalformedContainer(
              "Combining encryption and compression is not supported", /* cause= */ null);
        }
        break;
      case ID_TRACK_ENTRY:
        Track currentTrack = checkNotNull(this.currentTrack);
        if (currentTrack.codecId == null) {
          throw ParserException.createForMalformedContainer(
              "CodecId is missing in TrackEntry element", /* cause= */ null);
        } else {
          if (isCodecSupported(currentTrack.codecId)) {
            currentTrack.initializeFormat(currentTrack.number, dolbyVisionSampleTransformer);
            currentTrack.output = extractorOutput.track(currentTrack.number, currentTrack.type);
            // Publish a provisional format even when DTS analysis is pending. Withholding it
            // blocks endTracks() until the first DTS sample is read, but the loader can stop
            // before reaching it (LoadControl target reached with an unprepared period),
            // deadlocking startup: no endTracks -> no preparation -> no loading.
            currentTrack.output.format(checkNotNull(currentTrack.format));
            tracks.put(currentTrack.number, currentTrack);
          }
        }
        this.currentTrack = null;
        break;
      case ID_TRACKS:
        if (tracks.size() == 0) {
          throw ParserException.createForMalformedContainer(
              "No valid tracks were found", /* cause= */ null);
        }
        // Defer the publish/finish step until read() regains control: at that point the
        // input sits right after the Tracks element, so the early DTS scan can refine DTS
        // mime types from the upcoming cluster data BEFORE formats reach the track
        // selector. Publishing here would lock the selector to the provisional audio/dts
        // mime and force a late passthrough reconfiguration.
        pendingFinishTracks = true;
        if (seekPositionAfterReadingTracks != C.INDEX_UNSET) {
          returnFromTracks = true;
        }
        break;
      default:
        break;
    }
  }

  /**
   * Publishes parsed track formats (early, when not seeking for cues) and computes the
   * primary seek track. Runs from {@link #read} once the Tracks element has been consumed,
   * after the early DTS analysis had a chance to refine DTS mime types.
   */
  private void finishTracksElement() {
    // Determine the track to use for default seeking.
    int defaultVideoTrackNumber = C.INDEX_UNSET;
    int firstVideoTrackNumber = C.INDEX_UNSET;
    int defaultAudioTrackNumber = C.INDEX_UNSET;
    int firstAudioTrackNumber = C.INDEX_UNSET;

    // If we're not going to seek for cues, output the formats immediately.
    boolean mayBeSendFormatsEarly =
        !seekForCuesEnabled
            || (cuesContentPosition == C.INDEX_UNSET && pendingSeekHeadPosition == C.INDEX_UNSET);

    for (int i = 0; i < tracks.size(); i++) {
      Track trackItem = tracks.valueAt(i);

      @C.TrackType int trackType = trackItem.type;
      if (trackType == C.TRACK_TYPE_VIDEO) {
        if (trackItem.flagDefault) {
          defaultVideoTrackNumber = trackItem.number;
        }
        if (firstVideoTrackNumber == C.INDEX_UNSET) {
          firstVideoTrackNumber = trackItem.number;
        }
      } else if (trackType == C.TRACK_TYPE_AUDIO) {
        if (trackItem.flagDefault) {
          defaultAudioTrackNumber = trackItem.number;
        }
        if (firstAudioTrackNumber == C.INDEX_UNSET) {
          firstAudioTrackNumber = trackItem.number;
        }
      }

      if (mayBeSendFormatsEarly) {
        trackItem.assertOutputInitialized();
        trackItem.output.format(checkNotNull(trackItem.format));
      }
    }

    if (defaultVideoTrackNumber != C.INDEX_UNSET) {
      primarySeekTrackNumber = defaultVideoTrackNumber;
    } else if (firstVideoTrackNumber != C.INDEX_UNSET) {
      primarySeekTrackNumber = firstVideoTrackNumber;
    } else if (defaultAudioTrackNumber != C.INDEX_UNSET) {
      primarySeekTrackNumber = defaultAudioTrackNumber;
    } else if (firstAudioTrackNumber != C.INDEX_UNSET) {
      primarySeekTrackNumber = firstAudioTrackNumber;
    } else {
      primarySeekTrackNumber = tracks.size() > 0 ? tracks.valueAt(0).number : C.INDEX_UNSET;
    }

    if (mayBeSendFormatsEarly) {
      maybeEndTracks();
    }
  }

  /**
   * Called when an integer element is encountered.
   *
   * @see EbmlProcessor#integerElement(int, long)
   */
  @CallSuper
  protected void integerElement(int id, long value) throws ParserException {
    switch (id) {
      case ID_EBML_READ_VERSION:
        // Validate that EBMLReadVersion is supported. This extractor only supports v1.
        if (value != 1) {
          throw ParserException.createForMalformedContainer(
              "EBMLReadVersion " + value + " not supported", /* cause= */ null);
        }
        break;
      case ID_DOC_TYPE_READ_VERSION:
        // Validate that DocTypeReadVersion is supported. This extractor only supports up to v2.
        if (value < 1 || value > 2) {
          throw ParserException.createForMalformedContainer(
              "DocTypeReadVersion " + value + " not supported", /* cause= */ null);
        }
        break;
      case ID_SEEK_POSITION:
        // Seek Position is the relative offset beginning from the Segment. So to get absolute
        // offset from the beginning of the file, we need to add segmentContentPosition to it.
        seekEntryPosition = value + segmentContentPosition;
        break;
      case ID_TIMECODE_SCALE:
        timecodeScale = value;
        break;
      case ID_PIXEL_WIDTH:
        getCurrentTrack(id).width = (int) value;
        break;
      case ID_PIXEL_HEIGHT:
        getCurrentTrack(id).height = (int) value;
        break;
      case ID_DISPLAY_WIDTH:
        getCurrentTrack(id).displayWidth = (int) value;
        break;
      case ID_DISPLAY_HEIGHT:
        getCurrentTrack(id).displayHeight = (int) value;
        break;
      case ID_DISPLAY_UNIT:
        getCurrentTrack(id).displayUnit = (int) value;
        break;
      case ID_TRACK_NUMBER:
        getCurrentTrack(id).number = (int) value;
        break;
      case ID_FLAG_DEFAULT:
        getCurrentTrack(id).flagDefault = value == 1;
        break;
      case ID_FLAG_FORCED:
        getCurrentTrack(id).flagForced = value == 1;
        break;
      case ID_TRACK_TYPE:
        int matroskaTrackType = (int) value;
        switch (matroskaTrackType) {
          case 1: // Matroska video
            getCurrentTrack(id).type = C.TRACK_TYPE_VIDEO;
            break;
          case 2: // Matroska audio
            getCurrentTrack(id).type = C.TRACK_TYPE_AUDIO;
            break;
          case 17: // Matroska subtitle
            getCurrentTrack(id).type = C.TRACK_TYPE_TEXT;
            break;
          case 33: // Matroska metadata
            getCurrentTrack(id).type = C.TRACK_TYPE_METADATA;
            break;
          default:
            getCurrentTrack(id).type = C.TRACK_TYPE_UNKNOWN;
            break;
        }
        break;
      case ID_DEFAULT_DURATION:
        getCurrentTrack(id).defaultSampleDurationNs = (int) value;
        break;
      case ID_MAX_BLOCK_ADDITION_ID:
        getCurrentTrack(id).maxBlockAdditionId = (int) value;
        break;
      case ID_BLOCK_ADD_ID_TYPE:
        getCurrentTrack(id).blockAddIdType = (int) value;
        break;
      case ID_CODEC_DELAY:
        getCurrentTrack(id).codecDelayNs = value;
        break;
      case ID_SEEK_PRE_ROLL:
        getCurrentTrack(id).seekPreRollNs = value;
        break;
      case ID_DISCARD_PADDING:
        blockGroupDiscardPaddingNs = value;
        break;
      case ID_CHANNELS:
        getCurrentTrack(id).channelCount = (int) value;
        break;
      case ID_AUDIO_BIT_DEPTH:
        getCurrentTrack(id).audioBitDepth = (int) value;
        break;
      case ID_REFERENCE_BLOCK:
        blockHasReferenceBlock = true;
        break;
      case ID_CONTENT_ENCODING_ORDER:
        // This extractor only supports one ContentEncoding element and hence the order has to be 0.
        if (value != 0) {
          throw ParserException.createForMalformedContainer(
              "ContentEncodingOrder " + value + " not supported", /* cause= */ null);
        }
        break;
      case ID_CONTENT_ENCODING_SCOPE:
        // This extractor only supports the scope of all frames.
        if (value != 1) {
          throw ParserException.createForMalformedContainer(
              "ContentEncodingScope " + value + " not supported", /* cause= */ null);
        }
        break;
      case ID_CONTENT_COMPRESSION_ALGORITHM:
        if (value == CONTENT_COMPRESSION_ZLIB) {
          getCurrentTrack(id).contentCompressionAlgorithm = CONTENT_COMPRESSION_ZLIB;
        } else if (value == CONTENT_COMPRESSION_HEADER_STRIP) {
          getCurrentTrack(id).contentCompressionAlgorithm = CONTENT_COMPRESSION_HEADER_STRIP;
        } else {
          throw ParserException.createForMalformedContainer(
              "ContentCompAlgo " + value + " not supported", /* cause= */ null);
        }
        break;
      case ID_CONTENT_ENCRYPTION_ALGORITHM:
        // Only the value 5 (AES) is allowed according to the WebM specification.
        if (value != 5) {
          throw ParserException.createForMalformedContainer(
              "ContentEncAlgo " + value + " not supported", /* cause= */ null);
        }
        break;
      case ID_CONTENT_ENCRYPTION_AES_SETTINGS_CIPHER_MODE:
        // Only the value 1 is allowed according to the WebM specification.
        if (value != 1) {
          throw ParserException.createForMalformedContainer(
              "AESSettingsCipherMode " + value + " not supported", /* cause= */ null);
        }
        break;
      case ID_CUE_TIME:
        if (!sentSeekMap) {
          assertInCues(id);
          currentCueTimeUs = scaleTimecodeToUs(value);
        }
        break;
      case ID_CUE_TRACK:
        if (!sentSeekMap) {
          assertInCues(id);
          currentCueTrackNumber = (int) value;
        }
        break;
      case ID_CUE_CLUSTER_POSITION:
        if (!sentSeekMap) {
          assertInCues(id);
          if (currentCueClusterPosition == C.INDEX_UNSET) {
            currentCueClusterPosition = value;
          }
        }
        break;
      case ID_CUE_RELATIVE_POSITION:
        if (!sentSeekMap) {
          assertInCues(id);
          if (currentCueRelativePosition == C.INDEX_UNSET) {
            currentCueRelativePosition = value;
          }
        }
        break;
      case ID_TIME_CODE:
        clusterTimecodeUs = scaleTimecodeToUs(value);
        break;
      case ID_BLOCK_DURATION:
        blockDurationUs = scaleTimecodeToUs(value);
        break;
      case ID_STEREO_MODE:
        int layout = (int) value;
        assertInTrackEntry(id);
        switch (layout) {
          case 0:
            currentTrack.stereoMode = C.STEREO_MODE_MONO;
            break;
          case 1:
            currentTrack.stereoMode = C.STEREO_MODE_LEFT_RIGHT;
            break;
          case 3:
            currentTrack.stereoMode = C.STEREO_MODE_TOP_BOTTOM;
            break;
          case 15:
            currentTrack.stereoMode = C.STEREO_MODE_STEREO_MESH;
            break;
          default:
            break;
        }
        break;
      case ID_COLOUR_PRIMARIES:
        assertInTrackEntry(id);
        currentTrack.hasColorInfo = true;
        int colorSpace = ColorInfo.isoColorPrimariesToColorSpace((int) value);
        if (colorSpace != Format.NO_VALUE) {
          currentTrack.colorSpace = colorSpace;
        }
        break;
      case ID_COLOUR_TRANSFER:
        assertInTrackEntry(id);
        int colorTransfer = ColorInfo.isoTransferCharacteristicsToColorTransfer((int) value);
        if (colorTransfer != Format.NO_VALUE) {
          currentTrack.colorTransfer = colorTransfer;
        }
        break;
      case ID_COLOUR_BITS_PER_CHANNEL:
        assertInTrackEntry(id);
        currentTrack.hasColorInfo = true;
        currentTrack.bitsPerChannel = (int) value;
        break;
      case ID_COLOUR_RANGE:
        assertInTrackEntry(id);
        switch ((int) value) {
          case 1: // Broadcast range.
            currentTrack.colorRange = C.COLOR_RANGE_LIMITED;
            break;
          case 2:
            currentTrack.colorRange = C.COLOR_RANGE_FULL;
            break;
          default:
            break;
        }
        break;
      case ID_MAX_CLL:
        getCurrentTrack(id).maxContentLuminance = (int) value;
        break;
      case ID_MAX_FALL:
        getCurrentTrack(id).maxFrameAverageLuminance = (int) value;
        break;
      case ID_PROJECTION_TYPE:
        assertInTrackEntry(id);
        switch ((int) value) {
          case 0:
            currentTrack.projectionType = C.PROJECTION_RECTANGULAR;
            break;
          case 1:
            currentTrack.projectionType = C.PROJECTION_EQUIRECTANGULAR;
            break;
          case 2:
            currentTrack.projectionType = C.PROJECTION_CUBEMAP;
            break;
          case 3:
            currentTrack.projectionType = C.PROJECTION_MESH;
            break;
          default:
            break;
        }
        break;
      case ID_BLOCK_ADD_ID:
        blockAdditionalId = (int) value;
        break;
      default:
        break;
    }
  }

  /**
   * Called when a float element is encountered.
   *
   * @see EbmlProcessor#floatElement(int, double)
   */
  @CallSuper
  protected void floatElement(int id, double value) throws ParserException {
    switch (id) {
      case ID_DURATION:
        durationTimecode = (long) value;
        break;
      case ID_SAMPLING_FREQUENCY:
        getCurrentTrack(id).sampleRate = (int) value;
        break;
      case ID_PRIMARY_R_CHROMATICITY_X:
        getCurrentTrack(id).primaryRChromaticityX = (float) value;
        break;
      case ID_PRIMARY_R_CHROMATICITY_Y:
        getCurrentTrack(id).primaryRChromaticityY = (float) value;
        break;
      case ID_PRIMARY_G_CHROMATICITY_X:
        getCurrentTrack(id).primaryGChromaticityX = (float) value;
        break;
      case ID_PRIMARY_G_CHROMATICITY_Y:
        getCurrentTrack(id).primaryGChromaticityY = (float) value;
        break;
      case ID_PRIMARY_B_CHROMATICITY_X:
        getCurrentTrack(id).primaryBChromaticityX = (float) value;
        break;
      case ID_PRIMARY_B_CHROMATICITY_Y:
        getCurrentTrack(id).primaryBChromaticityY = (float) value;
        break;
      case ID_WHITE_POINT_CHROMATICITY_X:
        getCurrentTrack(id).whitePointChromaticityX = (float) value;
        break;
      case ID_WHITE_POINT_CHROMATICITY_Y:
        getCurrentTrack(id).whitePointChromaticityY = (float) value;
        break;
      case ID_LUMNINANCE_MAX:
        getCurrentTrack(id).maxMasteringLuminance = (float) value;
        break;
      case ID_LUMNINANCE_MIN:
        getCurrentTrack(id).minMasteringLuminance = (float) value;
        break;
      case ID_PROJECTION_POSE_YAW:
        getCurrentTrack(id).projectionPoseYaw = (float) value;
        break;
      case ID_PROJECTION_POSE_PITCH:
        getCurrentTrack(id).projectionPosePitch = (float) value;
        break;
      case ID_PROJECTION_POSE_ROLL:
        getCurrentTrack(id).projectionPoseRoll = (float) value;
        break;
      default:
        break;
    }
  }

  /**
   * Called when a string element is encountered.
   *
   * @see EbmlProcessor#stringElement(int, String)
   */
  @CallSuper
  protected void stringElement(int id, String value) throws ParserException {
    switch (id) {
      case ID_DOC_TYPE:
        // Validate that DocType is supported.
        if (!DOC_TYPE_WEBM.equals(value) && !DOC_TYPE_MATROSKA.equals(value)) {
          throw ParserException.createForMalformedContainer(
              "DocType " + value + " not supported", /* cause= */ null);
        }
        isWebm = Objects.equals(value, DOC_TYPE_WEBM);
        break;
      case ID_NAME:
        getCurrentTrack(id).name = value;
        break;
      case ID_CODEC_ID:
        getCurrentTrack(id).codecId = value;
        break;
      case ID_LANGUAGE:
        getCurrentTrack(id).language = value;
        break;
      default:
        break;
    }
  }

  /**
   * Called when a binary element is encountered.
   *
   * @see EbmlProcessor#binaryElement(int, int, ExtractorInput)
   */
  @CallSuper
  protected void binaryElement(int id, int contentSize, ExtractorInput input) throws IOException {
    switch (id) {
      case ID_SEEK_ID:
        Arrays.fill(seekEntryIdBytes.getData(), (byte) 0);
        input.readFully(seekEntryIdBytes.getData(), 4 - contentSize, contentSize);
        seekEntryIdBytes.setPosition(0);
        seekEntryId = (int) seekEntryIdBytes.readUnsignedInt();
        break;
      case ID_BLOCK_ADD_ID_EXTRA_DATA:
        handleBlockAddIDExtraData(getCurrentTrack(id), input, contentSize);
        break;
      case ID_CODEC_PRIVATE:
        assertInTrackEntry(id);
        currentTrack.codecPrivate = new byte[contentSize];
        input.readFully(currentTrack.codecPrivate, 0, contentSize);
        break;
      case ID_PROJECTION_PRIVATE:
        assertInTrackEntry(id);
        currentTrack.projectionData = new byte[contentSize];
        input.readFully(currentTrack.projectionData, 0, contentSize);
        break;
      case ID_CONTENT_COMPRESSION_SETTINGS:
        assertInTrackEntry(id);
        // This extractor only supports header stripping, so the payload is the stripped bytes.
        currentTrack.sampleStrippedBytes = new byte[contentSize];
        input.readFully(currentTrack.sampleStrippedBytes, 0, contentSize);
        break;
      case ID_CONTENT_ENCRYPTION_KEY_ID:
        byte[] encryptionKey = new byte[contentSize];
        input.readFully(encryptionKey, 0, contentSize);
        getCurrentTrack(id).cryptoData =
            new TrackOutput.CryptoData(
                C.CRYPTO_MODE_AES_CTR, encryptionKey, 0, 0); // We assume patternless AES-CTR.
        break;
      case ID_SIMPLE_BLOCK:
      case ID_BLOCK:
        // Please refer to http://www.matroska.org/technical/specs/index.html#simpleblock_structure
        // and http://matroska.org/technical/specs/index.html#block_structure
        // for info about how data is organized in SimpleBlock and Block elements respectively. They
        // differ only in the way flags are specified.

        if (blockState == BLOCK_STATE_START) {
          blockTrackNumber = (int) varintReader.readUnsignedVarint(input, false, true, 8);
          blockTrackNumberLength = varintReader.getLastLength();
          blockDurationUs = C.TIME_UNSET;
          blockState = BLOCK_STATE_HEADER;
          scratch.reset(/* limit= */ 0);
        }

        Track track = tracks.get(blockTrackNumber);

        // Ignore the block if we don't know about the track to which it belongs.
        if (track == null) {
          input.skipFully(contentSize - blockTrackNumberLength);
          blockState = BLOCK_STATE_START;
          return;
        }

        track.assertOutputInitialized();

        if (blockState == BLOCK_STATE_HEADER) {
          // Read the relative timecode (2 bytes) and flags (1 byte).
          readScratch(input, 3);
          int lacing = (scratch.getData()[2] & 0x06) >> 1;
          if (lacing == LACING_NONE) {
            blockSampleCount = 1;
            blockSampleSizes = ensureArrayCapacity(blockSampleSizes, 1);
            blockSampleSizes[0] = contentSize - blockTrackNumberLength - 3;
          } else {
            // Read the sample count (1 byte).
            readScratch(input, 4);
            blockSampleCount = (scratch.getData()[3] & 0xFF) + 1;
            blockSampleSizes = ensureArrayCapacity(blockSampleSizes, blockSampleCount);
            if (lacing == LACING_FIXED_SIZE) {
              int blockLacingSampleSize =
                  (contentSize - blockTrackNumberLength - 4) / blockSampleCount;
              Arrays.fill(blockSampleSizes, 0, blockSampleCount, blockLacingSampleSize);
            } else if (lacing == LACING_XIPH) {
              int totalSamplesSize = 0;
              int headerSize = 4;
              for (int sampleIndex = 0; sampleIndex < blockSampleCount - 1; sampleIndex++) {
                blockSampleSizes[sampleIndex] = 0;
                int byteValue;
                do {
                  readScratch(input, ++headerSize);
                  byteValue = scratch.getData()[headerSize - 1] & 0xFF;
                  blockSampleSizes[sampleIndex] += byteValue;
                } while (byteValue == 0xFF);
                totalSamplesSize += blockSampleSizes[sampleIndex];
              }
              blockSampleSizes[blockSampleCount - 1] =
                  contentSize - blockTrackNumberLength - headerSize - totalSamplesSize;
            } else if (lacing == LACING_EBML) {
              int totalSamplesSize = 0;
              int headerSize = 4;
              for (int sampleIndex = 0; sampleIndex < blockSampleCount - 1; sampleIndex++) {
                blockSampleSizes[sampleIndex] = 0;
                readScratch(input, ++headerSize);
                if (scratch.getData()[headerSize - 1] == 0) {
                  throw ParserException.createForMalformedContainer(
                      "No valid varint length mask found", /* cause= */ null);
                }
                long readValue = 0;
                for (int i = 0; i < 8; i++) {
                  int lengthMask = 1 << (7 - i);
                  if ((scratch.getData()[headerSize - 1] & lengthMask) != 0) {
                    int readPosition = headerSize - 1;
                    headerSize += i;
                    readScratch(input, headerSize);
                    readValue = (scratch.getData()[readPosition++] & 0xFF) & ~lengthMask;
                    while (readPosition < headerSize) {
                      readValue <<= 8;
                      readValue |= (scratch.getData()[readPosition++] & 0xFF);
                    }
                    // The first read value is the first size. Later values are signed offsets.
                    if (sampleIndex > 0) {
                      readValue -= (1L << (6 + i * 7)) - 1;
                    }
                    break;
                  }
                }
                if (readValue < Integer.MIN_VALUE || readValue > Integer.MAX_VALUE) {
                  throw ParserException.createForMalformedContainer(
                      "EBML lacing sample size out of range.", /* cause= */ null);
                }
                int intReadValue = (int) readValue;
                blockSampleSizes[sampleIndex] =
                    sampleIndex == 0
                        ? intReadValue
                        : blockSampleSizes[sampleIndex - 1] + intReadValue;
                totalSamplesSize += blockSampleSizes[sampleIndex];
              }
              blockSampleSizes[blockSampleCount - 1] =
                  contentSize - blockTrackNumberLength - headerSize - totalSamplesSize;
            } else {
              // Lacing is always in the range 0--3.
              throw ParserException.createForMalformedContainer(
                  "Unexpected lacing value: " + lacing, /* cause= */ null);
            }
          }

          int timecode = (scratch.getData()[0] << 8) | (scratch.getData()[1] & 0xFF);
          blockTimeUs = clusterTimecodeUs + scaleTimecodeToUs(timecode);
          boolean isKeyframe =
              track.type == C.TRACK_TYPE_AUDIO
                  || (id == ID_SIMPLE_BLOCK && (scratch.getData()[2] & 0x80) == 0x80);
          blockFlags = isKeyframe ? C.BUFFER_FLAG_KEY_FRAME : 0;
          blockState = BLOCK_STATE_DATA;
          blockSampleIndex = 0;
        }

        if (id == ID_SIMPLE_BLOCK) {
          // For SimpleBlock, we can write sample data and immediately commit the corresponding
          // sample metadata.
          while (blockSampleIndex < blockSampleCount) {
            int sampleSize =
                writeSampleData(
                    input, track, blockSampleSizes[blockSampleIndex], /* isBlockGroup= */ false);
            long sampleTimeUs =
                blockTimeUs + (blockSampleIndex * track.defaultSampleDurationNs) / 1000;
            commitSampleToOutput(track, sampleTimeUs, blockFlags, sampleSize, /* offset= */ 0);
            blockSampleIndex++;
          }
          blockState = BLOCK_STATE_START;
        } else {
          // For Block, we need to wait until the end of the BlockGroup element before committing
          // sample metadata. This is so that we can handle ReferenceBlock (which can be used to
          // infer whether the first sample in the block is a keyframe), and BlockAdditions (which
          // can contain additional sample data to append) contained in the block group. Just output
          // the sample data, storing the final sample sizes for when we commit the metadata.
          while (blockSampleIndex < blockSampleCount) {
            blockSampleSizes[blockSampleIndex] =
                writeSampleData(
                    input, track, blockSampleSizes[blockSampleIndex], /* isBlockGroup= */ true);
            blockSampleIndex++;
          }
        }

        break;
      case ID_BLOCK_ADDITIONAL:
        if (blockState != BLOCK_STATE_DATA) {
          return;
        }
        handleBlockAdditionalData(
            tracks.get(blockTrackNumber), blockAdditionalId, input, contentSize);
        break;
      default:
        throw ParserException.createForMalformedContainer(
            "Unexpected id: " + id, /* cause= */ null);
    }
  }

  protected void handleBlockAddIDExtraData(Track track, ExtractorInput input, int contentSize)
      throws IOException {
    if (track.blockAddIdType == BLOCK_ADD_ID_TYPE_DVVC
        || track.blockAddIdType == BLOCK_ADD_ID_TYPE_DVCC) {
      track.dolbyVisionConfigBytes = new byte[contentSize];
      input.readFully(track.dolbyVisionConfigBytes, 0, contentSize);
    } else {
      // Unhandled BlockAddIDExtraData.
      input.skipFully(contentSize);
    }
  }

  /**
   * Vendored copy of {@code DtsUtil.isSampleDtsHd} (a post-1.8.0 API not present in the stock
   * media3 this app links against in AAR mode). Relies only on long-standing public {@link DtsUtil}
   * APIs ({@code getFrameType}, {@code getDtsFrameSize}, {@code FRAME_TYPE_*}). Peeks the sample to
   * decide whether a DTS track carries a DTS-HD extension substream.
   */
  private static boolean isSampleDtsHd(ExtractorInput input, int sampleSize) throws IOException {
    ParsableByteArray sampleData = new ParsableByteArray(sampleSize);
    if (!input.peekFully(
        sampleData.getData(), /* offset= */ 0, sampleSize, /* allowEndOfInput= */ true)) {
      return false;
    }
    input.resetPeekPosition();
    // Equivalent to the post-1.8.0 ParsableByteArray.peekInt(): read the leading
    // int without consuming it (the 10-byte header is read from position 0 next).
    int word = sampleData.readInt();
    sampleData.setPosition(0);
    if (androidx.media3.extractor.DtsUtil.getFrameType(word) == androidx.media3.extractor.DtsUtil.FRAME_TYPE_CORE) {
      if (sampleData.bytesLeft() < 10) {
        return false;
      }
      byte[] header = new byte[10];
      sampleData.readBytes(header, /* offset= */ 0, /* length= */ 10);
      sampleData.setPosition(0);
      int frameSize = androidx.media3.extractor.DtsUtil.getDtsFrameSize(header);
      if (frameSize <= 0 || sampleData.bytesLeft() < frameSize + 4) {
        return false;
      }
      sampleData.skipBytes(frameSize);
      word = sampleData.readInt();
      return androidx.media3.extractor.DtsUtil.getFrameType(word) == androidx.media3.extractor.DtsUtil.FRAME_TYPE_EXTENSION_SUBSTREAM;
    }
    return false;
  }

  protected void handleBlockAdditionalData(
      Track track, int blockAdditionalId, ExtractorInput input, int contentSize)
      throws IOException {
    if (blockAdditionalId == BLOCK_ADDITIONAL_ID_VP9_ITU_T_35
        && CODEC_ID_VP9.equals(track.codecId)) {
      supplementalData.reset(contentSize);
      input.readFully(supplementalData.getData(), 0, contentSize);
    } else if (track.isHevc
        && (track.blockAddIdType == BLOCK_ADD_ID_TYPE_DVVC
            || track.blockAddIdType == BLOCK_ADD_ID_TYPE_DVCC)) {
      byte[] blockAdditionalData = new byte[contentSize];
      input.readFully(blockAdditionalData, 0, contentSize);
      track.pendingDolbyVisionBlockAdditionalData = blockAdditionalData;

      if (dolbyVisionSampleTransformer != null) {
        try {
          byte[] transformed =
              dolbyVisionSampleTransformer.onDolbyVisionBlockAdditionalData(
                  blockAdditionalData, track.blockAddIdType, track.dolbyVisionConfigBytes);
          if (transformed != null) {
            track.pendingDolbyVisionBlockAdditionalData = transformed;
          }
        } catch (RuntimeException e) {
          Log.w(
              TAG,
              "DolbyVisionSampleTransformer.onDolbyVisionBlockAdditionalData failed: "
                  + e.getMessage());
        }
      }
    } else {
      // Unhandled block additional data.
      input.skipFully(contentSize);
    }
  }

  @EnsuresNonNull("currentTrack")
  private void assertInTrackEntry(int id) throws ParserException {
    if (currentTrack == null) {
      throw ParserException.createForMalformedContainer(
          "Element " + id + " must be in a TrackEntry", /* cause= */ null);
    }
  }

  private void assertInCues(int id) throws ParserException {
    if (!inCuesElement) {
      throw ParserException.createForMalformedContainer(
          "Element " + id + " must be in a Cues", /* cause= */ null);
    }
  }

  /**
   * Returns the track corresponding to the current TrackEntry element.
   *
   * @throws ParserException if the element id is not in a TrackEntry.
   */
  protected Track getCurrentTrack(int currentElementId) throws ParserException {
    assertInTrackEntry(currentElementId);
    return currentTrack;
  }

  @RequiresNonNull("#1.output")
  private void commitSampleToOutput(
      Track track, long timeUs, @C.BufferFlags int flags, int size, int offset) {
    if (track.trueHdSampleRechunker != null) {
      track.trueHdSampleRechunker.sampleMetadata(
          track.output, timeUs, flags, size, offset, track.cryptoData);
    } else {
      if (CODEC_ID_SUBRIP.equals(track.codecId)
          || CODEC_ID_ASS.equals(track.codecId)
          || CODEC_ID_SSA.equals(track.codecId)
          || CODEC_ID_VTT.equals(track.codecId)) {
        if (blockSampleCount > 1) {
          Log.w(TAG, "Skipping subtitle sample in laced block.");
        } else if (blockDurationUs == C.TIME_UNSET) {
          Log.w(TAG, "Skipping subtitle sample with no duration.");
        } else {
          setSubtitleEndTime(track.codecId, blockDurationUs, subtitleSample.getData());
          // The Matroska spec doesn't clearly define whether subtitle samples are null-terminated
          // or the sample should instead be sized precisely. We truncate the sample at a null-byte
          // to gracefully handle null-terminated strings followed by garbage bytes.
          for (int i = subtitleSample.getPosition(); i < subtitleSample.limit(); i++) {
            if (subtitleSample.getData()[i] == 0) {
              subtitleSample.setLimit(i);
              break;
            }
          }
          // Note: If we ever want to support DRM protected subtitles then we'll need to output the
          // appropriate encryption data here.
          track.output.sampleData(subtitleSample, subtitleSample.limit());
          size += subtitleSample.limit();
        }
      }

      if ((flags & C.BUFFER_FLAG_HAS_SUPPLEMENTAL_DATA) != 0) {
        if (blockSampleCount > 1) {
          // There were multiple samples in the block. Appending the additional data to the last
          // sample doesn't make sense. Skip instead.
          supplementalData.reset(/* limit= */ 0);
        } else {
          // Append supplemental data.
          int supplementalDataSize = supplementalData.limit();
          track.output.sampleData(
              supplementalData, supplementalDataSize, TrackOutput.SAMPLE_DATA_PART_SUPPLEMENTAL);
          size += supplementalDataSize;
        }
      }
      track.output.sampleMetadata(timeUs, flags, size, offset, track.cryptoData);
    }
    if (track.isHevc) {
      track.pendingDolbyVisionBlockAdditionalData = null;
    }
    haveOutputSample = true;
  }

  /**
   * Ensures {@link #scratch} contains at least {@code requiredLength} bytes of data, reading from
   * the extractor input if necessary.
   */
  private void readScratch(ExtractorInput input, int requiredLength) throws IOException {
    if (scratch.limit() >= requiredLength) {
      return;
    }
    if (scratch.capacity() < requiredLength) {
      scratch.ensureCapacity(max(scratch.capacity() * 2, requiredLength));
    }
    input.readFully(scratch.getData(), scratch.limit(), requiredLength - scratch.limit());
    scratch.setLimit(requiredLength);
  }

  /**
   * Writes data for a single sample to the track output.
   *
   * @param input The input from which to read sample data.
   * @param track The track to output the sample to.
   * @param size The size of the sample data on the input side.
   * @param isBlockGroup Whether the samples are from a BlockGroup.
   * @return The final size of the written sample.
   * @throws IOException If an error occurs reading from the input.
   */
  @RequiresNonNull("#2.output")
  private int writeSampleData(ExtractorInput input, Track track, int size, boolean isBlockGroup)
      throws IOException {
    if (track.contentCompressionAlgorithm == CONTENT_COMPRESSION_ZLIB && zlibSampleSource == null) {
      zlibSampleSource = zlibSampleDecompressor.decompress(input, size);
      try {
        return writeSampleData(input, track, zlibSampleSource.limit(), isBlockGroup);
      } finally {
        zlibSampleSource = null;
      }
    }

    boolean deferSupplementalMainSampleSizePrefix = false;
    if (CODEC_ID_SUBRIP.equals(track.codecId)) {
      writeSubtitleSampleData(input, SUBRIP_PREFIX, size);
      return finishWriteSampleData();
    } else if (CODEC_ID_ASS.equals(track.codecId) || CODEC_ID_SSA.equals(track.codecId)) {
      writeSubtitleSampleData(input, SSA_PREFIX, size);
      return finishWriteSampleData();
    } else if (CODEC_ID_VTT.equals(track.codecId)) {
      writeSubtitleSampleData(input, VTT_PREFIX, size);
      return finishWriteSampleData();
    }

    if (track.waitingForDtsAnalysis) {
      checkNotNull(track.format);
      byte[] peekedData = new byte[size];
      boolean hasPeekData =
          zlibSampleSource != null
              ? peekSampleBytesFromBuffer(zlibSampleSource, peekedData, size)
              : input.peekFully(peekedData, 0, size, true);
      if (hasPeekData) {
        if (zlibSampleSource == null) {
          input.resetPeekPosition();
        }
        String mimeType = com.github.damontecres.wholphin.util.dvmkv.DtsUtil.getDtsAudioMimeType(peekedData);
        track.format = track.format.buildUpon().setSampleMimeType(mimeType).build();
      }
      track.output.format(track.format);
      track.waitingForDtsAnalysis = false;
      maybeEndTracks();
    }

    if (track.isHevc
        && track.hevcAlternativeTransferSamplesToCheck > 0
        && !track.requiresDolbyVisionTransform
        && !sampleEncodingHandled
        && sampleBytesRead == 0
        && zlibSampleSource == null
        && !track.hasContentEncryption
        && track.sampleStrippedBytes == null) {
      track.hevcAlternativeTransferSamplesToCheck--;
      maybeApplyHevcAlternativeTransfer(input, track, size);
    }

    TrackOutput output = track.output;
    if (!sampleEncodingHandled) {
      if (track.hasContentEncryption) {
        // If the sample is encrypted, read its encryption signal byte and set the IV size.
        // Clear the encrypted flag.
        blockFlags &= ~C.BUFFER_FLAG_ENCRYPTED;
        if (!sampleSignalByteRead) {
          input.readFully(scratch.getData(), 0, 1);
          sampleBytesRead++;
          if ((scratch.getData()[0] & 0x80) == 0x80) {
            throw ParserException.createForMalformedContainer(
                "Extension bit is set in signal byte", /* cause= */ null);
          }
          sampleSignalByte = scratch.getData()[0];
          sampleSignalByteRead = true;
        }
        boolean isEncrypted = (sampleSignalByte & 0x01) == 0x01;
        if (isEncrypted) {
          boolean hasSubsampleEncryption = (sampleSignalByte & 0x02) == 0x02;
          blockFlags |= C.BUFFER_FLAG_ENCRYPTED;
          if (!sampleInitializationVectorRead) {
            input.readFully(encryptionInitializationVector.getData(), 0, ENCRYPTION_IV_SIZE);
            sampleBytesRead += ENCRYPTION_IV_SIZE;
            sampleInitializationVectorRead = true;
            // Write the signal byte, containing the IV size and the subsample encryption flag.
            scratch.getData()[0] =
                (byte) (ENCRYPTION_IV_SIZE | (hasSubsampleEncryption ? 0x80 : 0x00));
            scratch.setPosition(0);
            output.sampleData(scratch, 1, TrackOutput.SAMPLE_DATA_PART_ENCRYPTION);
            sampleBytesWritten++;
            // Write the IV.
            encryptionInitializationVector.setPosition(0);
            output.sampleData(
                encryptionInitializationVector,
                ENCRYPTION_IV_SIZE,
                TrackOutput.SAMPLE_DATA_PART_ENCRYPTION);
            sampleBytesWritten += ENCRYPTION_IV_SIZE;
          }
          if (hasSubsampleEncryption) {
            if (!samplePartitionCountRead) {
              input.readFully(scratch.getData(), 0, 1);
              sampleBytesRead++;
              scratch.setPosition(0);
              samplePartitionCount = scratch.readUnsignedByte();
              samplePartitionCountRead = true;
            }
            int samplePartitionDataSize = samplePartitionCount * 4;
            scratch.reset(samplePartitionDataSize);
            input.readFully(scratch.getData(), 0, samplePartitionDataSize);
            sampleBytesRead += samplePartitionDataSize;
            short subsampleCount = (short) (1 + (samplePartitionCount / 2));
            int subsampleDataSize = 2 + 6 * subsampleCount;
            if (encryptionSubsampleDataBuffer == null
                || encryptionSubsampleDataBuffer.capacity() < subsampleDataSize) {
              encryptionSubsampleDataBuffer = ByteBuffer.allocate(subsampleDataSize);
            }
            encryptionSubsampleDataBuffer.position(0);
            encryptionSubsampleDataBuffer.putShort(subsampleCount);
            // Loop through the partition offsets and write out the data in the way ExoPlayer
            // wants it (ISO 23001-7 Part 7):
            //   2 bytes - sub sample count.
            //   for each sub sample:
            //     2 bytes - clear data size.
            //     4 bytes - encrypted data size.
            int partitionOffset = 0;
            for (int i = 0; i < samplePartitionCount; i++) {
              int previousPartitionOffset = partitionOffset;
              partitionOffset = scratch.readUnsignedIntToInt();
              if ((i % 2) == 0) {
                encryptionSubsampleDataBuffer.putShort(
                    (short) (partitionOffset - previousPartitionOffset));
              } else {
                encryptionSubsampleDataBuffer.putInt(partitionOffset - previousPartitionOffset);
              }
            }
            int finalPartitionSize = size - sampleBytesRead - partitionOffset;
            if ((samplePartitionCount % 2) == 1) {
              encryptionSubsampleDataBuffer.putInt(finalPartitionSize);
            } else {
              encryptionSubsampleDataBuffer.putShort((short) finalPartitionSize);
              encryptionSubsampleDataBuffer.putInt(0);
            }
            encryptionSubsampleData.reset(encryptionSubsampleDataBuffer.array(), subsampleDataSize);
            output.sampleData(
                encryptionSubsampleData,
                subsampleDataSize,
                TrackOutput.SAMPLE_DATA_PART_ENCRYPTION);
            sampleBytesWritten += subsampleDataSize;
          }
        }
      } else if (track.sampleStrippedBytes != null) {
        // If the sample has header stripping, prepare to read/output the stripped bytes first.
        sampleStrippedBytes.reset(track.sampleStrippedBytes, track.sampleStrippedBytes.length);
      }

      if (track.samplesHaveSupplementalData(isBlockGroup)) {
        blockFlags |= C.BUFFER_FLAG_HAS_SUPPLEMENTAL_DATA;
        supplementalData.reset(/* limit= */ 0);
        // If there is supplemental data, the structure of the sample data is:
        // encryption data (if any) || sample size (4 bytes) || sample data || supplemental data
        deferSupplementalMainSampleSizePrefix =
            (track.isHevc || CODEC_ID_AV1.equals(track.codecId))
                && track.requiresDolbyVisionTransform
                && dolbyVisionSampleTransformer != null;
        if (!deferSupplementalMainSampleSizePrefix) {
          int sampleSize = size + sampleStrippedBytes.limit() - sampleBytesRead;
          writeSupplementalMainSampleSizePrefix(output, sampleSize);
          sampleBytesWritten += 4;
        }
      }

      sampleEncodingHandled = true;
    }
    size += sampleStrippedBytes.limit();
    if (track.isHevc && track.requiresDolbyVisionTransform && dolbyVisionSampleTransformer != null) {
      try {
        // Phase-2 seam: sample event is surfaced here. Payload replacement is added in a later
        // step once DV conversion is wired for full HEVC access units.
        dolbyVisionSampleTransformer.onHevcSample(
            size, track.pendingDolbyVisionBlockAdditionalData, track.dolbyVisionConfigBytes);
      } catch (RuntimeException e) {
        Log.w(TAG, "DolbyVisionSampleTransformer.onHevcSample failed: " + e.getMessage());
      }
    }

    if (track.isHevc && track.requiresDolbyVisionTransform && dolbyVisionSampleTransformer != null) {
      int remainingSampleBytes = size - sampleBytesRead;
      if (dolbyVisionSampleBuffer.length < remainingSampleBytes) {
        int newSize = Math.max(remainingSampleBytes, dolbyVisionSampleBuffer.length * 2);
        newSize = (newSize + 262143) & ~262143; // Align to 256KB boundary
        dolbyVisionSampleBuffer = new byte[newSize];
      }
      byte[] sampleLengthDelimitedData = dolbyVisionSampleBuffer;
      writeToTarget(input, sampleLengthDelimitedData, /* offset= */ 0, remainingSampleBytes);
      sampleBytesRead += remainingSampleBytes;

      byte[] payloadToWrite = sampleLengthDelimitedData;
      int payloadLength = remainingSampleBytes;
      try {
        byte[] transformedPayload =
            dolbyVisionSampleTransformer.transformHevcSample(
                sampleLengthDelimitedData,
                remainingSampleBytes,
                track.nalUnitLengthFieldLength,
                track.pendingDolbyVisionBlockAdditionalData,
                track.dolbyVisionConfigBytes);
        if (transformedPayload != null) {
          payloadToWrite = transformedPayload;
          payloadLength = dolbyVisionSampleTransformer.lastTransformedSampleLength();
        }
      } catch (RuntimeException e) {
        Log.w(TAG, "DolbyVisionSampleTransformer.transformHevcSample failed: " + e.getMessage());
      }

      if (deferSupplementalMainSampleSizePrefix) {
        int annexBSize = getAnnexBSize(payloadToWrite, payloadLength, track.nalUnitLengthFieldLength);
        writeSupplementalMainSampleSizePrefix(output, annexBSize);
        sampleBytesWritten += 4;
        int bytesWritten =
            writeLengthDelimitedSampleAsAnnexB(
                output, payloadToWrite, payloadLength, track.nalUnitLengthFieldLength, track.codecId);
        sampleBytesWritten += bytesWritten;
      } else {
        int bytesWritten =
            writeLengthDelimitedSampleAsAnnexB(
                output, payloadToWrite, payloadLength, track.nalUnitLengthFieldLength, track.codecId);
        sampleBytesWritten += bytesWritten;
      }
    } else if (CODEC_ID_H264.equals(track.codecId) || track.isHevc) {
      // TODO: Deduplicate with Mp4Extractor.

      // Zero the top three bytes of the array that we'll use to decode nal unit lengths, in case
      // they're only 1 or 2 bytes long.
      byte[] nalLengthData = nalLength.getData();
      nalLengthData[0] = 0;
      nalLengthData[1] = 0;
      nalLengthData[2] = 0;
      int nalUnitLengthFieldLength = track.nalUnitLengthFieldLength;
      int nalUnitLengthFieldLengthDiff = 4 - track.nalUnitLengthFieldLength;
      boolean inspectRpuThisSample =
          track.isHevc
              && track.dolbyVisionRpuSamplesToInspect > 0
              && dolbyVisionSampleTransformer != null
              && dolbyVisionSampleTransformer.needsDolbyVisionRpuInspection()
              && !track.hasContentEncryption
              && zlibSampleSource == null
              && sampleStrippedBytes.limit() == 0;
      boolean inspectedRpuInSample = false;
      // NAL units are length delimited, but the decoder requires start code delimited units.
      // Loop until we've written the sample to the track output, replacing length delimiters with
      // start codes as we encounter them.
      while (sampleBytesRead < size) {
        if (sampleCurrentNalBytesRemaining == 0) {
          // Read the NAL length so that we know where we find the next one.
          writeToTarget(
              input, nalLengthData, nalUnitLengthFieldLengthDiff, nalUnitLengthFieldLength);
          sampleBytesRead += nalUnitLengthFieldLength;
          nalLength.setPosition(0);
          sampleCurrentNalBytesRemaining = nalLength.readUnsignedIntToInt();
          // Write a start code for the current NAL unit.
          nalStartCode.setPosition(0);
          output.sampleData(nalStartCode, 4);
          sampleBytesWritten += 4;
          if (inspectRpuThisSample
              && !inspectedRpuInSample
              && sampleCurrentNalBytesRemaining >= 2
              && sampleCurrentNalBytesRemaining <= MAX_DOVI_RPU_NAL_SIZE
              && sampleBytesRead + sampleCurrentNalBytesRemaining <= size) {
            boolean peeked;
            try {
              peeked = input.peekFully(rpuNalPeekHeader, 0, 1, /* allowEndOfInput= */ true);
            } finally {
              input.resetPeekPosition();
            }
            if (peeked && ((rpuNalPeekHeader[0] >> 1) & 0x3F) == 62) {
              byte[] rpuNal = new byte[sampleCurrentNalBytesRemaining];
              input.readFully(rpuNal, 0, rpuNal.length);
              sampleBytesRead += rpuNal.length;
              try {
                if (dolbyVisionSampleTransformer.onDolbyVisionRpuNal(
                    rpuNal, track.dolbyVisionConfigBytes)) {
                  inspectedRpuInSample = true;
                  track.dolbyVisionRpuSamplesToInspect = 0;
                }
              } catch (RuntimeException e) {
                Log.w(
                    TAG,
                    "DolbyVisionSampleTransformer.onDolbyVisionRpuNal failed: " + e.getMessage());
              }
              output.sampleData(new ParsableByteArray(rpuNal), rpuNal.length);
              sampleBytesWritten += rpuNal.length;
              sampleCurrentNalBytesRemaining = 0;
            }
          }
        } else {
          // Write the payload of the NAL unit.
          int bytesWritten = writeToOutput(input, output, sampleCurrentNalBytesRemaining);
          sampleBytesRead += bytesWritten;
          sampleBytesWritten += bytesWritten;
          sampleCurrentNalBytesRemaining -= bytesWritten;
        }
      }
      if (inspectRpuThisSample
          && !inspectedRpuInSample
          && track.dolbyVisionRpuSamplesToInspect > 0) {
        track.dolbyVisionRpuSamplesToInspect--;
      }
    } else if (CODEC_ID_AV1.equals(track.codecId)
        && track.requiresDolbyVisionTransform
        && dolbyVisionSampleTransformer != null
        && sampleStrippedBytes.limit() == 0) {
      int remainingSampleBytes = size - sampleBytesRead;
      if (dolbyVisionSampleBuffer.length < remainingSampleBytes) {
        int newSize = Math.max(remainingSampleBytes, dolbyVisionSampleBuffer.length * 2);
        newSize = (newSize + 262143) & ~262143;
        dolbyVisionSampleBuffer = new byte[newSize];
      }
      byte[] sampleData = dolbyVisionSampleBuffer;
      writeToTarget(input, sampleData, /* offset= */ 0, remainingSampleBytes);
      sampleBytesRead += remainingSampleBytes;

      byte[] payloadToWrite = sampleData;
      int payloadLength = remainingSampleBytes;
      try {
        byte[] transformedPayload =
            dolbyVisionSampleTransformer.transformAv1Sample(sampleData, remainingSampleBytes);
        if (transformedPayload != null) {
          payloadToWrite = transformedPayload;
          payloadLength = dolbyVisionSampleTransformer.lastTransformedSampleLength();
        }
      } catch (RuntimeException e) {
        Log.w(TAG, "DolbyVisionSampleTransformer.transformAv1Sample failed: " + e.getMessage());
      }

      if (deferSupplementalMainSampleSizePrefix) {
        writeSupplementalMainSampleSizePrefix(output, payloadLength);
        sampleBytesWritten += 4;
      }
      ParsableByteArray payload = new ParsableByteArray(payloadToWrite, payloadLength);
      output.sampleData(payload, payloadLength);
      sampleBytesWritten += payloadLength;
    } else {
      if (track.trueHdSampleRechunker != null) {
        checkState(sampleStrippedBytes.limit() == 0);
        track.trueHdSampleRechunker.startSample(input);
      }
      while (sampleBytesRead < size) {
        int bytesWritten = writeToOutput(input, output, size - sampleBytesRead);
        sampleBytesRead += bytesWritten;
        sampleBytesWritten += bytesWritten;
      }
    }

    if (CODEC_ID_VORBIS.equals(track.codecId)) {
      // Vorbis decoder in android MediaCodec [1] expects the last 4 bytes of the sample to be the
      // number of samples in the current page. This definition holds good only for Ogg and
      // irrelevant for Matroska. So we always set this to -1 (the decoder will ignore this value if
      // we set it to -1). The android platform media extractor [2] does the same.
      // [1]
      // https://android.googlesource.com/platform/frameworks/av/+/lollipop-release/media/libstagefright/codecs/vorbis/dec/SoftVorbis.cpp#314
      // [2]
      // https://android.googlesource.com/platform/frameworks/av/+/lollipop-release/media/libstagefright/NuMediaExtractor.cpp#474
      vorbisNumPageSamples.setPosition(0);
      output.sampleData(vorbisNumPageSamples, 4);
      sampleBytesWritten += 4;
    }

    return finishWriteSampleData();
  }

  /**
   * Applies the HDR transfer from an HEVC alternative transfer SEI when the container and VUI
   * declare none, so the decoder and display get HLG for streams that signal it only there.
   */
  private void maybeApplyHevcAlternativeTransfer(ExtractorInput input, Track track, int size)
      throws IOException {
    Format format = checkNotNull(track.format);
    if (HevcAlternativeTransferSei.declaresHdrTransfer(format)) {
      track.hevcAlternativeTransferSamplesToCheck = 0;
      return;
    }
    int preferredTransfer =
        HevcAlternativeTransferSei.peekPreferredTransfer(
            input, size, track.nalUnitLengthFieldLength);
    if (preferredTransfer == Format.NO_VALUE) {
      return;
    }
    track.hevcAlternativeTransferSamplesToCheck = 0;
    @C.ColorTransfer
    int colorTransfer = ColorInfo.isoTransferCharacteristicsToColorTransfer(preferredTransfer);
    if (!HevcAlternativeTransferSei.isHdrTransfer(colorTransfer)) {
      return;
    }
    track.format = HevcAlternativeTransferSei.withColorTransfer(format, colorTransfer);
    checkNotNull(track.output).format(track.format);
    Log.i(TAG, "HEVC alternative transfer SEI: preferred transfer " + preferredTransfer);
  }

  private int writeLengthDelimitedSampleAsAnnexB(
      TrackOutput output,
      byte[] sampleLengthDelimitedData,
      int dataLength,
      int nalUnitLengthFieldLength,
      String codecId)
      throws ParserException {
    if (nalUnitLengthFieldLength <= 0 || nalUnitLengthFieldLength > 4) {
      throw ParserException.createForMalformedContainer(
          "Invalid NAL length field size for " + codecId + ": " + nalUnitLengthFieldLength,
          /* cause= */ null);
    }

    ParsableByteArray source = new ParsableByteArray(sampleLengthDelimitedData, dataLength);
    int bytesWritten = 0;
    while (source.bytesLeft() > 0) {
      if (source.bytesLeft() < nalUnitLengthFieldLength) {
        throw ParserException.createForMalformedContainer(
            "Truncated NAL length for " + codecId, /* cause= */ null);
      }

      int nalLength = 0;
      for (int i = 0; i < nalUnitLengthFieldLength; i++) {
        nalLength = (nalLength << 8) | source.readUnsignedByte();
      }

      if (nalLength < 0 || source.bytesLeft() < nalLength) {
        throw ParserException.createForMalformedContainer(
            "Invalid NAL length for " + codecId + ": " + nalLength, /* cause= */ null);
      }

      nalStartCode.setPosition(0);
      output.sampleData(nalStartCode, 4);
      bytesWritten += 4;
      output.sampleData(source, nalLength);
      bytesWritten += nalLength;
    }

    return bytesWritten;
  }

  private static int getAnnexBSize(
      byte[] sampleLengthDelimitedData, int dataLength, int nalUnitLengthFieldLength) {
    if (nalUnitLengthFieldLength == 4) {
      return dataLength;
    }
    int annexBSize = 0;
    int offset = 0;
    while (offset + nalUnitLengthFieldLength <= dataLength) {
      int nalLength = 0;
      for (int i = 0; i < nalUnitLengthFieldLength; i++) {
        nalLength = (nalLength << 8) | (sampleLengthDelimitedData[offset + i] & 0xFF);
      }
      if (nalLength < 0 || offset + nalUnitLengthFieldLength + nalLength > dataLength) {
        break; // Stop parsing if data is malformed to prevent OutOfBounds
      }
      annexBSize += 4 + nalLength;
      offset += nalUnitLengthFieldLength + nalLength;
    }
    return annexBSize;
  }

  private byte[] convertLengthDelimitedSampleToAnnexB(
      byte[] sampleLengthDelimitedData, int dataLength, int nalUnitLengthFieldLength, String codecId)
      throws ParserException {
    if (nalUnitLengthFieldLength <= 0 || nalUnitLengthFieldLength > 4) {
      throw ParserException.createForMalformedContainer(
          "Invalid NAL length field size for " + codecId + ": " + nalUnitLengthFieldLength,
          /* cause= */ null);
    }

    ParsableByteArray source = new ParsableByteArray(sampleLengthDelimitedData, dataLength);
    ByteArrayOutputStream output = new ByteArrayOutputStream(dataLength + 64);
    while (source.bytesLeft() > 0) {
      if (source.bytesLeft() < nalUnitLengthFieldLength) {
        throw ParserException.createForMalformedContainer(
            "Truncated NAL length for " + codecId, /* cause= */ null);
      }
      int nalLength = 0;
      for (int i = 0; i < nalUnitLengthFieldLength; i++) {
        nalLength = (nalLength << 8) | source.readUnsignedByte();
      }
      if (nalLength < 0 || source.bytesLeft() < nalLength) {
        throw ParserException.createForMalformedContainer(
            "Invalid NAL length for " + codecId + ": " + nalLength, /* cause= */ null);
      }
      output.write(NalUnitUtil.NAL_START_CODE, 0, NalUnitUtil.NAL_START_CODE.length);
      output.write(source.getData(), source.getPosition(), nalLength);
      source.skipBytes(nalLength);
    }
    return output.toByteArray();
  }

  private void writeSupplementalMainSampleSizePrefix(TrackOutput output, int sampleSize) {
    scratch.reset(/* limit= */ 4);
    scratch.getData()[0] = (byte) ((sampleSize >> 24) & 0xFF);
    scratch.getData()[1] = (byte) ((sampleSize >> 16) & 0xFF);
    scratch.getData()[2] = (byte) ((sampleSize >> 8) & 0xFF);
    scratch.getData()[3] = (byte) (sampleSize & 0xFF);
    output.sampleData(scratch, 4, TrackOutput.SAMPLE_DATA_PART_SUPPLEMENTAL);
  }

  /**
   * Called by {@link #writeSampleData(ExtractorInput, Track, int, boolean)} when the sample has
   * been written. Returns the final sample size and resets state for the next sample.
   */
  private int finishWriteSampleData() {
    int sampleSize = sampleBytesWritten;
    resetWriteSampleData();
    return sampleSize;
  }

  /** Resets state used by {@link #writeSampleData(ExtractorInput, Track, int, boolean)}. */
  private void resetWriteSampleData() {
    sampleBytesRead = 0;
    sampleBytesWritten = 0;
    sampleCurrentNalBytesRemaining = 0;
    sampleEncodingHandled = false;
    sampleSignalByteRead = false;
    samplePartitionCountRead = false;
    samplePartitionCount = 0;
    sampleSignalByte = (byte) 0;
    sampleInitializationVectorRead = false;
    sampleStrippedBytes.reset(/* limit= */ 0);
  }

  private void writeSubtitleSampleData(ExtractorInput input, byte[] samplePrefix, int size)
      throws IOException {
    int sizeWithPrefix = samplePrefix.length + size;
    if (subtitleSample.capacity() < sizeWithPrefix) {
      // Initialize subripSample to contain the required prefix and have space to hold a subtitle
      // twice as long as this one.
      subtitleSample.reset(Arrays.copyOf(samplePrefix, sizeWithPrefix + size));
    } else {
      System.arraycopy(samplePrefix, 0, subtitleSample.getData(), 0, samplePrefix.length);
    }
    if (zlibSampleSource != null) {
      zlibSampleSource.readBytes(subtitleSample.getData(), samplePrefix.length, size);
    } else {
      input.readFully(subtitleSample.getData(), samplePrefix.length, size);
    }
    subtitleSample.setPosition(0);
    subtitleSample.setLimit(sizeWithPrefix);
    // Defer writing the data to the track output. We need to modify the sample data by setting
    // the correct end timecode, which we might not have yet.
  }

  /**
   * Overwrites the end timecode in {@code subtitleData} with the correctly formatted time derived
   * from {@code durationUs}.
   *
   * <p>See documentation on {@link #SSA_DIALOGUE_FORMAT} and {@link #SUBRIP_PREFIX} for why we use
   * the duration as the end timecode.
   *
   * @param codecId The subtitle codec; must be {@link #CODEC_ID_SUBRIP}, {@link #CODEC_ID_ASS},
   *     {@link #CODEC_ID_SSA} or {@link #CODEC_ID_VTT}.
   * @param durationUs The duration of the sample, in microseconds.
   * @param subtitleData The subtitle sample in which to overwrite the end timecode (output
   *     parameter).
   */
  private static void setSubtitleEndTime(String codecId, long durationUs, byte[] subtitleData) {
    byte[] endTimecode;
    int endTimecodeOffset;
    switch (codecId) {
      case CODEC_ID_SUBRIP:
        endTimecode =
            formatSubtitleTimecode(
                durationUs, SUBRIP_TIMECODE_FORMAT, SUBRIP_TIMECODE_LAST_VALUE_SCALING_FACTOR);
        endTimecodeOffset = SUBRIP_PREFIX_END_TIMECODE_OFFSET;
        break;
      case CODEC_ID_ASS:
      case CODEC_ID_SSA:
        endTimecode =
            formatSubtitleTimecode(
                durationUs, SSA_TIMECODE_FORMAT, SSA_TIMECODE_LAST_VALUE_SCALING_FACTOR);
        endTimecodeOffset = SSA_PREFIX_END_TIMECODE_OFFSET;
        break;
      case CODEC_ID_VTT:
        endTimecode =
            formatSubtitleTimecode(
                durationUs, VTT_TIMECODE_FORMAT, VTT_TIMECODE_LAST_VALUE_SCALING_FACTOR);
        endTimecodeOffset = VTT_PREFIX_END_TIMECODE_OFFSET;
        break;
      default:
        throw new IllegalArgumentException();
    }
    System.arraycopy(endTimecode, 0, subtitleData, endTimecodeOffset, endTimecode.length);
  }

  /**
   * Formats {@code timeUs} using {@code timecodeFormat}, and sets it as the end timecode in {@code
   * subtitleSampleData}.
   */
  private static byte[] formatSubtitleTimecode(
      long timeUs, String timecodeFormat, long lastTimecodeValueScalingFactor) {
    checkArgument(timeUs != C.TIME_UNSET);
    byte[] timeCodeData;
    int hours = (int) (timeUs / (3600 * C.MICROS_PER_SECOND));
    timeUs -= (hours * 3600L * C.MICROS_PER_SECOND);
    int minutes = (int) (timeUs / (60 * C.MICROS_PER_SECOND));
    timeUs -= (minutes * 60L * C.MICROS_PER_SECOND);
    int seconds = (int) (timeUs / C.MICROS_PER_SECOND);
    timeUs -= (seconds * C.MICROS_PER_SECOND);
    int lastValue = (int) (timeUs / lastTimecodeValueScalingFactor);
    timeCodeData =
        Util.getUtf8Bytes(
            String.format(Locale.US, timecodeFormat, hours, minutes, seconds, lastValue));
    return timeCodeData;
  }

  /**
   * Writes {@code length} bytes of sample data into {@code target} at {@code offset}, consisting of
   * pending {@link #sampleStrippedBytes} and any remaining data read from {@code input}.
   */
  private void writeToTarget(ExtractorInput input, byte[] target, int offset, int length)
      throws IOException {
    int pendingStrippedBytes = min(length, sampleStrippedBytes.bytesLeft());
    if (zlibSampleSource != null) {
      zlibSampleSource.readBytes(
          target, offset + pendingStrippedBytes, length - pendingStrippedBytes);
    } else {
      input.readFully(target, offset + pendingStrippedBytes, length - pendingStrippedBytes);
    }
    if (pendingStrippedBytes > 0) {
      sampleStrippedBytes.readBytes(target, offset, pendingStrippedBytes);
    }
  }

  /**
   * Outputs up to {@code length} bytes of sample data to {@code output}, consisting of either
   * {@link #sampleStrippedBytes} or data read from {@code input}.
   */
  private int writeToOutput(ExtractorInput input, TrackOutput output, int length)
      throws IOException {
    int bytesWritten;
    int strippedBytesLeft = sampleStrippedBytes.bytesLeft();
    if (strippedBytesLeft > 0) {
      bytesWritten = min(length, strippedBytesLeft);
      output.sampleData(sampleStrippedBytes, bytesWritten);
    } else if (zlibSampleSource != null) {
      bytesWritten = min(length, zlibSampleSource.bytesLeft());
      output.sampleData(zlibSampleSource, bytesWritten);
    } else {
      bytesWritten = output.sampleData(input, length, false);
    }
    return bytesWritten;
  }

  private static boolean peekSampleBytesFromBuffer(
      ParsableByteArray source, byte[] target, int length) {
    if (source.bytesLeft() < length) {
      return false;
    }
    int position = source.getPosition();
    source.readBytes(target, 0, length);
    source.setPosition(position);
    return true;
  }

  /**
   * Updates the position of the holder to Cues element's position if the extractor configuration
   * permits use of master seek entry. After building Cues sets the holder's position back to where
   * it was before.
   *
   * @param seekPosition The holder whose position will be updated.
   * @param currentPosition Current position of the input.
   * @return Whether the seek position was updated.
   */
  private boolean maybeSeekForCues(PositionHolder seekPosition, long currentPosition) {
    if (pendingWholeCuesRetryPosition != C.INDEX_UNSET) {
      seekPosition.position = pendingWholeCuesRetryPosition;
      pendingWholeCuesRetryPosition = C.INDEX_UNSET;
      return true;
    }
    if (seekForTracks) {
      seekForTracks = false;
      seekedForTracks = true;
      seekPositionAfterReadingTracks = currentPosition;
      seekPosition.position = tracksContentPosition;
      return true;
    }
    if (returnFromTracks) {
      returnFromTracks = false;
      seekPosition.position = seekPositionAfterReadingTracks;
      seekPositionAfterReadingTracks = C.INDEX_UNSET;
      return true;
    }
    if (seekForSeekHead) {
      long target = pendingSeekHeadPosition;
      pendingSeekHeadPosition = C.INDEX_UNSET;
      seekForSeekHead = false;
      if (target < 0
          || target == currentPosition
          || followedSeekHeadCount >= MAX_SEEK_HEAD_FOLLOWS) {
        if (!sentSeekMap) {
          checkNotNull(extractorOutput).seekMap(new SeekMap.Unseekable(durationUs));
          sentSeekMap = true;
        }
        return false;
      }
      if (seekPositionAfterBuildingCues == C.INDEX_UNSET) {
        seekPositionAfterBuildingCues = currentPosition;
      }
      seekPosition.position = target;
      followedSeekHeadCount++;
      return true;
    }
    if (seekForCues) {
      if (seekPositionAfterBuildingCues == C.INDEX_UNSET) {
        seekPositionAfterBuildingCues = currentPosition;
      }
      seekPosition.position = cuesContentPosition;
      seekForCues = false;
      return true;
    }
    // After parsing Cues, seek back to original position if available. We will not do this unless
    // we seeked to get to the Cues in the first place.
    if (sentSeekMap && seekPositionAfterBuildingCues != C.INDEX_UNSET) {
      seekPosition.position = seekPositionAfterBuildingCues;
      seekPositionAfterBuildingCues = C.INDEX_UNSET;
      return true;
    }
    return false;
  }

  /**
   * Whether to jump to a Tracks element the SeekHead placed after this Cluster before parsing it.
   * Only once, and only when no tracks are known yet.
   */
  static boolean shouldSeekForTracksBeforeCluster(
      int trackCount, long tracksContentPosition, long clusterContentPosition, boolean alreadySought) {
    return trackCount == 0
        && !alreadySought
        && tracksContentPosition != C.INDEX_UNSET
        && tracksContentPosition > clusterContentPosition;
  }

  private void maybeFollowPendingIndexAfterSeekHead() {
    if (sentSeekMap || !seekForCuesEnabled || seekPositionAfterBuildingCues == C.INDEX_UNSET) {
      return;
    }
    if (cuesContentPosition != C.INDEX_UNSET) {
      seekForCues = true;
    } else if (shouldFollowNestedSeekHead(
        seekForCuesEnabled, cuesContentPosition, pendingSeekHeadPosition, followedSeekHeadCount)) {
      seekForSeekHead = true;
    } else {
      extractorOutput.seekMap(new SeekMap.Unseekable(durationUs));
      sentSeekMap = true;
    }
  }

  static boolean shouldFollowNestedSeekHead(
      boolean seekForCuesEnabled,
      long cuesContentPosition,
      long pendingSeekHeadPosition,
      int followedSeekHeadCount) {
    return seekForCuesEnabled
        && cuesContentPosition == C.INDEX_UNSET
        && pendingSeekHeadPosition != C.INDEX_UNSET
        && followedSeekHeadCount < MAX_SEEK_HEAD_FOLLOWS;
  }

  static long nextNestedSeekHeadPosition(
      long position,
      long cuesContentPosition,
      long pendingSeekHeadPosition,
      long seekPositionAfterBuildingCues) {
    if (position < 0 || position == cuesContentPosition || position == pendingSeekHeadPosition) {
      return pendingSeekHeadPosition;
    }
    if (seekPositionAfterBuildingCues != C.INDEX_UNSET
        && position <= seekPositionAfterBuildingCues) {
      return pendingSeekHeadPosition;
    }
    return position;
  }

  private long scaleTimecodeToUs(long unscaledTimecode) throws ParserException {
    if (timecodeScale == C.TIME_UNSET) {
      throw ParserException.createForMalformedContainer(
          "Can't scale timecode prior to timecodeScale being set.", /* cause= */ null);
    }
    return Util.scaleLargeTimestamp(unscaledTimecode, timecodeScale, 1000);
  }

  private static boolean isCodecSupported(String codecId) {
    switch (codecId) {
      case CODEC_ID_VP8:
      case CODEC_ID_VP9:
      case CODEC_ID_AV1:
      case CODEC_ID_MPEG2:
      case CODEC_ID_MPEG4_SP:
      case CODEC_ID_MPEG4_ASP:
      case CODEC_ID_MPEG4_AP:
      case CODEC_ID_H264:
      case CODEC_ID_H265:
      case CODEC_ID_FOURCC:
      case CODEC_ID_THEORA:
      case CODEC_ID_OPUS:
      case CODEC_ID_VORBIS:
      case CODEC_ID_AAC:
      case CODEC_ID_MP2:
      case CODEC_ID_MP3:
      case CODEC_ID_AC3:
      case CODEC_ID_E_AC3:
      case CODEC_ID_TRUEHD:
      case CODEC_ID_DTS:
      case CODEC_ID_DTS_EXPRESS:
      case CODEC_ID_DTS_LOSSLESS:
      case CODEC_ID_FLAC:
      case CODEC_ID_ACM:
      case CODEC_ID_PCM_INT_LIT:
      case CODEC_ID_PCM_INT_BIG:
      case CODEC_ID_PCM_FLOAT:
      case CODEC_ID_SUBRIP:
      case CODEC_ID_ASS:
      case CODEC_ID_SSA:
      case CODEC_ID_VTT:
      case CODEC_ID_VOBSUB:
      case CODEC_ID_PGS:
      case CODEC_ID_DVBSUB:
        return true;
      default:
        return false;
    }
  }

  /**
   * Returns an array that can store (at least) {@code length} elements, which will be either a new
   * array or {@code array} if it's not null and large enough.
   */
  private static int[] ensureArrayCapacity(@Nullable int[] array, int length) {
    if (array == null) {
      return new int[length];
    } else if (array.length >= length) {
      return array;
    } else {
      // Double the size to avoid allocating constantly if the required length increases gradually.
      return new int[max(array.length * 2, length)];
    }
  }

  @EnsuresNonNull("extractorOutput")
  private void assertInitialized() {
    checkNotNull(extractorOutput);
  }

  private void maybeEndTracks() {
    if (!pendingEndTracks) {
      return;
    }
    // Never gate endTracks() on waitingForDtsAnalysis: refining the DTS mime requires
    // reading media samples, but the loader is allowed to stop before the first sample
    // when the LoadControl target fills with an unprepared period. Gating here deadlocks
    // startup (observed as "Playback stuck buffering and not loading"). Instead, the early
    // peek scan in analyzePendingTracksEarly() usually refines the mime before formats
    // are published; tracks that escape it publish provisional audio/dts and get a late
    // format update from writeSampleData().
    checkNotNull(extractorOutput).endTracks();
    pendingEndTracks = false;
  }

  /**
   * Best-effort DTS refinement and optional Dolby Vision primer capture. The input
   * must be positioned right after the Tracks element (typically at the first cluster).
   * Peeks forward up to {@link #MAX_EARLY_DTS_SCAN_BYTES} looking for the first block of
   * each DTS track that is still awaiting analysis, and refines its format mime in place.
   * Any failure leaves tracks provisional; the late refinement in writeSampleData() still
   * applies in that case. Never consumes input; always resets the peek position.
   */
  private void analyzePendingTracksEarly(ExtractorInput input) {
    if (!needsEarlyScan(0)) {
      return;
    }
    try {
      input.resetPeekPosition();
      scanElementSequence(input, 0, MAX_EARLY_DTS_SCAN_BYTES, 0);
    } catch (IOException | RuntimeException e) {
      Log.w(TAG, "Early track analysis aborted: " + e.getMessage());
    } finally {
      try {
        input.resetPeekPosition();
      } catch (RuntimeException ignored) {
        // Nothing to reset.
      }
    }
  }

  private boolean needsEarlyScan(int cursor) {
    for (int i = 0; i < tracks.size(); i++) {
      Track track = tracks.valueAt(i);
      if (track.waitingForDtsAnalysis
          || (cursor < MAX_DV_PEEK_BYTES && track.primer != null && track.primer.pending)) {
        return true;
      }
    }
    return false;
  }

  private boolean ensureScanBytes(ExtractorInput input, int length) throws IOException {
    if (earlyDtsScanBuffer.length < length) {
      int newSize = earlyDtsScanBuffer.length;
      while (newSize < length) {
        newSize *= 2;
      }
      earlyDtsScanBuffer = Arrays.copyOf(earlyDtsScanBuffer, newSize);
    }
    // peekFully advances the peek cursor. All EBML offsets are relative to the end of Tracks.
    int buffered = (int) (input.getPeekPosition() - input.getPosition());
    return buffered >= length || input.peekFully(earlyDtsScanBuffer, buffered, length - buffered, true);
  }

  /**
   * Walks a sequence of EBML elements starting at {@code cursor} (a peek offset), descending
   * into clusters and block groups. Stops at the scan budget or once all requested
   * DTS formats and Dolby Vision primers have been inspected.
   */
  private void scanElementSequence(ExtractorInput input, int cursor, int sequenceEnd, int depth)
      throws IOException {
    if (depth > 2) {
      return;
    }
    while (cursor < sequenceEnd && needsEarlyScan(cursor)) {
      if (!ensureScanBytes(input, cursor + MAX_EBML_HEADER_SIZE)) {
        return;
      }
      int idLength = ebmlVintLength(earlyDtsScanBuffer[cursor] & 0xFF);
      if (idLength == 0 || idLength > 4) {
        return;
      }
      long id = readEbmlElementId(cursor, idLength);
      int sizeOffset = cursor + idLength;
      int sizeLength = ebmlVintLength(earlyDtsScanBuffer[sizeOffset] & 0xFF);
      if (sizeLength == 0) {
        return;
      }
      long dataSize = readEbmlVintValue(sizeOffset, sizeLength);
      boolean unknownSize = dataSize == (1L << (7 * sizeLength)) - 1;
      int dataStart = sizeOffset + sizeLength;
      long dataEndLong = unknownSize ? Long.MAX_VALUE : (long) dataStart + dataSize;
      int dataEnd = dataEndLong > sequenceEnd ? sequenceEnd : (int) dataEndLong;

      if (id == ID_CLUSTER || id == ID_BLOCK_GROUP) {
        scanElementSequence(input, dataStart, dataEnd, depth + 1);
        cursor = unknownSize ? sequenceEnd : dataEnd;
      } else if (id == ID_SIMPLE_BLOCK || id == ID_BLOCK) {
        analyzeEarlyBlock(input, dataStart, dataEnd);
        if (unknownSize) {
          return;
        }
        cursor = dataEnd;
      } else {
        if (unknownSize) {
          return;
        }
        cursor = dataEnd;
      }
    }
  }

  /**
   * Inspect one SimpleBlock/Block for a requested video primer or DTS format refinement.
   */
  private void analyzeEarlyBlock(ExtractorInput input, int dataStart, int dataEnd)
      throws IOException {
    if (dataEnd <= dataStart || !ensureScanBytes(input, dataStart + 8)) {
      return;
    }
    int trackNumberLength = ebmlVintLength(earlyDtsScanBuffer[dataStart] & 0xFF);
    if (trackNumberLength == 0) {
      return;
    }
    int trackNumber = (int) readEbmlVintValue(dataStart, trackNumberLength);
    Track track = tracks.get(trackNumber);
    if (track == null || (!track.waitingForDtsAnalysis && track.primer == null)) {
      return;
    }
    int pos = dataStart + trackNumberLength;
    if (pos + 3 > dataEnd) {
      return;
    }
    int flags = earlyDtsScanBuffer[pos + 2] & 0xFF;
    pos += 3; // Skip the 2-byte timecode and the flags byte.
    if (track.primer != null) {
      if (track.primer.pending) {
        track.primer.pending = false;
        if ((flags & 0x06) == 0 && dataEnd <= MAX_DV_PEEK_BYTES && pos < dataEnd
            && ensureScanBytes(input, dataEnd)) {
          byte[] sample = Arrays.copyOfRange(earlyDtsScanBuffer, pos, dataEnd);
          track.primer.idr = convertLengthDelimitedSampleToAnnexB(
              sample, sample.length, track.nalUnitLengthFieldLength, CODEC_ID_H265);
        }
      }
      return;
    }
    switch ((flags & 0x06) >> 1) {
      case 1: { // Xiph lacing.
        if (pos >= dataEnd) {
          return;
        }
        int laces = earlyDtsScanBuffer[pos++] & 0xFF;
        for (int i = 0; i < laces && pos < dataEnd; i++) {
          while (pos < dataEnd && (earlyDtsScanBuffer[pos] & 0xFF) == 0xFF) {
            pos++;
          }
          pos++;
        }
        break;
      }
      case 2: { // EBML lacing.
        if (pos >= dataEnd) {
          return;
        }
        pos++; // Lace count.
        if (pos >= dataEnd) {
          return;
        }
        int firstSizeLength = ebmlVintLength(earlyDtsScanBuffer[pos] & 0xFF);
        if (firstSizeLength == 0) {
          return;
        }
        pos += firstSizeLength; // First frame's signed size; frame data follows.
        break;
      }
      case 3: { // Fixed-size lacing.
        if (pos >= dataEnd) {
          return;
        }
        pos++; // Lace count.
        break;
      }
      default:
        break; // No lacing.
    }
    int frameLength = Math.min(dataEnd - pos, MAX_EARLY_DTS_FRAME_BYTES);
    if (frameLength < 16 || !ensureScanBytes(input, pos + frameLength)) {
      return;
    }
    String mimeType =
        DtsUtil.getDtsAudioMimeType(Arrays.copyOfRange(earlyDtsScanBuffer, pos, pos + frameLength));
    if (mimeType != null && !mimeType.equals(track.format.sampleMimeType)) {
      track.format = track.format.buildUpon().setSampleMimeType(mimeType).build();
    }
    track.waitingForDtsAnalysis = false;
  }

  private static int ebmlVintLength(int firstByte) {
    int mask = 0x80;
    for (int length = 1; length <= 8; length++) {
      if ((firstByte & mask) != 0) {
        return length;
      }
      mask >>= 1;
    }
    return 0;
  }

  private long readEbmlElementId(int offset, int length) {
    long value = 0;
    for (int i = 0; i < length; i++) {
      value = (value << 8) | (earlyDtsScanBuffer[offset + i] & 0xFF);
    }
    return value;
  }

  /** Reads an EBML variable-size integer value with the marker bit stripped. */
  private long readEbmlVintValue(int offset, int length) {
    long value = earlyDtsScanBuffer[offset] & (0xFF >>> length);
    for (int i = 1; i < length; i++) {
      value = (value << 8) | (earlyDtsScanBuffer[offset + i] & 0xFF);
    }
    return value;
  }

  /** Passes events through to the outer {@link MatroskaExtractor}. */
  private final class InnerEbmlProcessor implements EbmlProcessor {

    @Override
    public @ElementType int getElementType(int id) {
      return MatroskaExtractor.this.getElementType(id);
    }

    @Override
    public boolean isLevel1Element(int id) {
      return MatroskaExtractor.this.isLevel1Element(id);
    }

    @Override
    public void startMasterElement(int id, long contentPosition, long contentSize)
        throws ParserException {
      MatroskaExtractor.this.startMasterElement(id, contentPosition, contentSize);
    }

    @Override
    public void endMasterElement(int id) throws ParserException {
      MatroskaExtractor.this.endMasterElement(id);
    }

    @Override
    public void integerElement(int id, long value) throws ParserException {
      MatroskaExtractor.this.integerElement(id, value);
    }

    @Override
    public void floatElement(int id, double value) throws ParserException {
      MatroskaExtractor.this.floatElement(id, value);
    }

    @Override
    public void stringElement(int id, String value) throws ParserException {
      MatroskaExtractor.this.stringElement(id, value);
    }

    @Override
    public void binaryElement(int id, int contentsSize, ExtractorInput input) throws IOException {
      MatroskaExtractor.this.binaryElement(id, contentsSize, input);
    }

    @Override
    public boolean readWholeMasterElement(
        int id, long elementPosition, long contentPosition, long contentSize, ExtractorInput input)
        throws IOException {
      return id == ID_CUES
          && MatroskaExtractor.this.readWholeCues(
              elementPosition, contentPosition, contentSize, input);
    }
  }

  /**
   * Reads a Cues element in one go and passes its cue points to the same handlers the reader
   * calls. A remux's Cues hold a few hundred thousand tiny elements, and reading each of them
   * through the input took 0.3-1.4 s on TV boxes before playback could start.
   *
   * <p>Only Cues the in-memory walk handles exactly as the reader does are taken: well-formed
   * elements that stay inside their parent, CuePoints in the Cues and CueTrackPositions in a
   * CuePoint as the only masters, the four cue values as integers of up to 8 bytes, and elements
   * this extractor does not know, which the reader skips too. For anything else the extractor
   * seeks back to the element, and the reader reads it element by element as before.
   */
  private boolean readWholeCues(
      long elementPosition, long contentPosition, long contentSize, ExtractorInput input)
      throws IOException {
    if (!readCuesWhole
        || sentSeekMap
        || contentSize <= 0
        || contentSize > MAX_WHOLE_CUES_BYTES
        || contentPosition == wholeCuesRejectedContentPosition) {
      return false;
    }
    byte[] cues = new byte[(int) contentSize];
    // Peeked, so an I/O error leaves the input at the content, where the next attempt starts.
    input.peekFully(cues, 0, cues.length);
    // Cue element IDs are one byte, so their types are looked up once per Cues, not per element.
    int[] oneByteIdTypes = new int[0x80];
    Arrays.fill(oneByteIdTypes, -1);
    if (!isWalkableCues(cues, 0, cues.length, /* depth= */ 0, oneByteIdTypes)) {
      // The read position is still the content; the seek drops the peeked bytes with this input.
      input.resetPeekPosition();
      wholeCuesRejectedContentPosition = contentPosition;
      pendingWholeCuesRetryPosition = elementPosition;
      return true;
    }
    input.skipFully(cues.length);
    startMasterElement(ID_CUES, contentPosition, contentSize);
    walkCues(cues, 0, cues.length, contentPosition, oneByteIdTypes);
    endMasterElement(ID_CUES);
    return true;
  }

  private boolean isWalkableCues(
      byte[] data, int start, int end, int depth, int[] oneByteIdTypes) {
    int position = start;
    while (position < end) {
      int idLength = varintLength(data[position]);
      if (idLength > MAX_EBML_ID_BYTES || end - position < idLength) {
        return false;
      }
      int id = (int) assembleVarint(data, position, idLength, /* removeLengthMask= */ false);
      position += idLength;
      if (position >= end) {
        return false;
      }
      int sizeLength = varintLength(data[position]);
      if (sizeLength > 8 || end - position < sizeLength) {
        return false;
      }
      long size = assembleVarint(data, position, sizeLength, /* removeLengthMask= */ true);
      position += sizeLength;
      if (size < 0 || size > end - position) {
        return false;
      }
      int contentEnd = position + (int) size;
      switch (elementType(id, idLength, oneByteIdTypes)) {
        case EbmlProcessor.ELEMENT_TYPE_MASTER:
          // Only the layout muxers write is taken, so the walk is never more than two levels deep
          // however deep a file nests these; the reader keeps deeper nesting on the heap.
          int expectedMaster = depth == 0 ? ID_CUE_POINT : ID_CUE_TRACK_POSITIONS;
          if (depth > 1
              || id != expectedMaster
              || !isWalkableCues(data, position, contentEnd, depth + 1, oneByteIdTypes)) {
            return false;
          }
          break;
        case EbmlProcessor.ELEMENT_TYPE_UNSIGNED_INT:
          if (!isCueValue(id) || size > 8) {
            return false;
          }
          break;
        case EbmlProcessor.ELEMENT_TYPE_UNKNOWN:
          break;
        default:
          return false;
      }
      position = contentEnd;
    }
    return true;
  }

  /** Walks Cues accepted by {@link #isWalkableCues}, making the reader's calls in its order. */
  private void walkCues(
      byte[] data, int start, int end, long dataPosition, int[] oneByteIdTypes)
      throws ParserException {
    int position = start;
    while (position < end) {
      int idLength = varintLength(data[position]);
      int id = (int) assembleVarint(data, position, idLength, /* removeLengthMask= */ false);
      position += idLength;
      int sizeLength = varintLength(data[position]);
      long size = assembleVarint(data, position, sizeLength, /* removeLengthMask= */ true);
      position += sizeLength;
      int contentEnd = position + (int) size;
      switch (elementType(id, idLength, oneByteIdTypes)) {
        case EbmlProcessor.ELEMENT_TYPE_MASTER:
          startMasterElement(id, dataPosition + position, size);
          walkCues(data, position, contentEnd, dataPosition, oneByteIdTypes);
          endMasterElement(id);
          break;
        case EbmlProcessor.ELEMENT_TYPE_UNSIGNED_INT:
          long value = 0;
          for (int i = position; i < contentEnd; i++) {
            value = (value << 8) | (data[i] & 0xFF);
          }
          integerElement(id, value);
          break;
        default:
          break;
      }
      position = contentEnd;
    }
  }

  private @EbmlProcessor.ElementType int elementType(
      int id, int idLength, int[] oneByteIdTypes) {
    if (idLength != 1) {
      return getElementType(id);
    }
    int type = oneByteIdTypes[id & 0x7F];
    if (type < 0) {
      type = getElementType(id);
      oneByteIdTypes[id & 0x7F] = type;
    }
    return type;
  }

  /** The length of the varint starting with this byte; 9 when the byte has no length marker. */
  private static int varintLength(byte firstByte) {
    return Integer.numberOfLeadingZeros(firstByte & 0xFF) - 23;
  }

  private static boolean isCueValue(int id) {
    return id == ID_CUE_TIME
        || id == ID_CUE_TRACK
        || id == ID_CUE_CLUSTER_POSITION
        || id == ID_CUE_RELATIVE_POSITION;
  }

  private static long assembleVarint(
      byte[] data, int offset, int length, boolean removeLengthMask) {
    long value = data[offset] & 0xFFL;
    if (removeLengthMask) {
      value &= ~(0x80L >> (length - 1));
    }
    for (int i = 1; i < length; i++) {
      value = (value << 8) | (data[offset + i] & 0xFFL);
    }
    return value;
  }

  /** Holds data corresponding to a single track. */
  protected static final class Track {

    private static final int DISPLAY_UNIT_PIXELS = 0;
    private static final int MAX_CHROMATICITY = 50_000; // Defined in CTA-861.3.

    /** Default max content light level (CLL) that should be encoded into hdrStaticInfo. */
    private static final int DEFAULT_MAX_CLL = 1000; // nits.

    /** Default frame-average light level (FALL) that should be encoded into hdrStaticInfo. */
    private static final int DEFAULT_MAX_FALL = 200; // nits.

    // Common elements.
    public boolean isWebm;
    public @MonotonicNonNull String name;
    public @MonotonicNonNull String codecId;
    public int number;
    public @C.TrackType int type;
    public int defaultSampleDurationNs;
    public int maxBlockAdditionId;
    private int blockAddIdType;
    public boolean hasContentEncryption;
    public int contentCompressionAlgorithm = CONTENT_COMPRESSION_NONE;
    public byte @MonotonicNonNull [] sampleStrippedBytes;
    public TrackOutput.@MonotonicNonNull CryptoData cryptoData;
    public byte @MonotonicNonNull [] codecPrivate;
    public @MonotonicNonNull DrmInitData drmInitData;

    // Video elements.
    public int width = Format.NO_VALUE;
    public int height = Format.NO_VALUE;
    public int bitsPerChannel = Format.NO_VALUE;
    public int displayWidth = Format.NO_VALUE;
    public int displayHeight = Format.NO_VALUE;
    public int displayUnit = DISPLAY_UNIT_PIXELS;
    public @C.Projection int projectionType = Format.NO_VALUE;
    public float projectionPoseYaw = 0f;
    public float projectionPosePitch = 0f;
    public float projectionPoseRoll = 0f;
    public byte @MonotonicNonNull [] projectionData = null;
    public @C.StereoMode int stereoMode = Format.NO_VALUE;
    public boolean hasColorInfo = false;
    public @C.ColorSpace int colorSpace = Format.NO_VALUE;
    public @C.ColorTransfer int colorTransfer = Format.NO_VALUE;
    public @C.ColorRange int colorRange = Format.NO_VALUE;
    public int maxContentLuminance = DEFAULT_MAX_CLL;
    public int maxFrameAverageLuminance = DEFAULT_MAX_FALL;
    public float primaryRChromaticityX = Format.NO_VALUE;
    public float primaryRChromaticityY = Format.NO_VALUE;
    public float primaryGChromaticityX = Format.NO_VALUE;
    public float primaryGChromaticityY = Format.NO_VALUE;
    public float primaryBChromaticityX = Format.NO_VALUE;
    public float primaryBChromaticityY = Format.NO_VALUE;
    public float whitePointChromaticityX = Format.NO_VALUE;
    public float whitePointChromaticityY = Format.NO_VALUE;
    public float maxMasteringLuminance = Format.NO_VALUE;
    public float minMasteringLuminance = Format.NO_VALUE;
    public byte @MonotonicNonNull [] dolbyVisionConfigBytes;
    public byte @MonotonicNonNull [] pendingDolbyVisionBlockAdditionalData;

    // Audio elements. Initially set to their default values.
    public int channelCount = 1;
    public int audioBitDepth = Format.NO_VALUE;
    public int sampleRate = 8000;
    public long codecDelayNs = 0;
    public long seekPreRollNs = 0;
    public @MonotonicNonNull TrueHdSampleRechunker trueHdSampleRechunker;
    public boolean waitingForDtsAnalysis = false;

    // Text elements.
    public boolean flagForced;

    // Common track elements.
    public boolean flagDefault = true;
    private String language = "eng";

    // Set when the output is initialized. nalUnitLengthFieldLength is only set for H264/H265.
    public @MonotonicNonNull TrackOutput output;
    public @MonotonicNonNull Format format;
    public int nalUnitLengthFieldLength;
    public boolean requiresDolbyVisionTransform;
    @Nullable private DolbyVisionPrimer primer;
    public boolean isHevc;
    // Leading HEVC samples still to scan for an alternative transfer SEI.
    public int hevcAlternativeTransferSamplesToCheck = MAX_HEVC_ALTERNATIVE_TRANSFER_SAMPLES;
    // Leading HEVC Dolby Vision samples still eligible for one-shot RPU metadata inspection.
    public int dolbyVisionRpuSamplesToInspect;

    /** Builds the {@link Format} for the track. */
    @RequiresNonNull("codecId")
    public void initializeFormat(
        int trackId, @Nullable DolbyVisionSampleTransformer dolbyVisionSampleTransformer)
        throws ParserException {
      String mimeType;
      int maxInputSize = Format.NO_VALUE;
      @C.PcmEncoding int pcmEncoding = Format.NO_VALUE;
      @Nullable List<byte[]> initializationData = null;
      @Nullable String codecs = null;
      switch (codecId) {
        case CODEC_ID_VP8:
          mimeType = MimeTypes.VIDEO_VP8;
          break;
        case CODEC_ID_VP9:
          mimeType = MimeTypes.VIDEO_VP9;
          initializationData = codecPrivate == null ? null : ImmutableList.of(codecPrivate);
          break;
        case CODEC_ID_AV1:
          mimeType = MimeTypes.VIDEO_AV1;
          initializationData = codecPrivate == null ? null : ImmutableList.of(codecPrivate);
          break;
        case CODEC_ID_MPEG2:
          mimeType = MimeTypes.VIDEO_MPEG2;
          break;
        case CODEC_ID_MPEG4_SP:
        case CODEC_ID_MPEG4_ASP:
        case CODEC_ID_MPEG4_AP:
          mimeType = MimeTypes.VIDEO_MP4V;
          initializationData =
              codecPrivate == null ? null : Collections.singletonList(codecPrivate);
          break;
        case CODEC_ID_H264:
          mimeType = MimeTypes.VIDEO_H264;
          AvcConfig avcConfig = AvcConfig.parse(new ParsableByteArray(getCodecPrivate(codecId)));
          initializationData = avcConfig.initializationData;
          nalUnitLengthFieldLength = avcConfig.nalUnitLengthFieldLength;
          codecs = avcConfig.codecs;
          break;
        case CODEC_ID_H265:
          mimeType = MimeTypes.VIDEO_H265;
          HevcConfig hevcConfig = HevcConfig.parse(new ParsableByteArray(getCodecPrivate(codecId)));
          initializationData = hevcConfig.initializationData;
          nalUnitLengthFieldLength = hevcConfig.nalUnitLengthFieldLength;
          codecs = hevcConfig.codecs;
          break;
        case CODEC_ID_FOURCC:
          Pair<String, @NullableType List<byte[]>> pair =
              parseFourCcPrivate(new ParsableByteArray(getCodecPrivate(codecId)));
          mimeType = pair.first;
          initializationData = pair.second;
          break;
        case CODEC_ID_THEORA:
          // TODO: This can be set to the real mimeType if/when we work out what initializationData
          // should be set to for this case.
          mimeType = MimeTypes.VIDEO_UNKNOWN;
          break;
        case CODEC_ID_VORBIS:
          mimeType = MimeTypes.AUDIO_VORBIS;
          maxInputSize = VORBIS_MAX_INPUT_SIZE;
          initializationData = parseVorbisCodecPrivate(getCodecPrivate(codecId));
          break;
        case CODEC_ID_OPUS:
          mimeType = MimeTypes.AUDIO_OPUS;
          maxInputSize = OPUS_MAX_INPUT_SIZE;
          initializationData = new ArrayList<>(3);
          initializationData.add(getCodecPrivate(codecId));
          initializationData.add(
              ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN).putLong(codecDelayNs).array());
          initializationData.add(
              ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN).putLong(seekPreRollNs).array());
          break;
        case CODEC_ID_AAC:
          mimeType = MimeTypes.AUDIO_AAC;
          initializationData = Collections.singletonList(getCodecPrivate(codecId));
          AacUtil.Config aacConfig = AacUtil.parseAudioSpecificConfig(codecPrivate);
          // Update sampleRate and channelCount from the AudioSpecificConfig initialization data,
          // which is more reliable. See [Internal: b/10903778].
          sampleRate = aacConfig.sampleRateHz;
          channelCount = aacConfig.channelCount;
          codecs = aacConfig.codecs;
          break;
        case CODEC_ID_MP2:
          mimeType = MimeTypes.AUDIO_MPEG_L2;
          maxInputSize = MpegAudioUtil.MAX_FRAME_SIZE_BYTES;
          break;
        case CODEC_ID_MP3:
          mimeType = MimeTypes.AUDIO_MPEG;
          maxInputSize = MpegAudioUtil.MAX_FRAME_SIZE_BYTES;
          break;
        case CODEC_ID_AC3:
          mimeType = MimeTypes.AUDIO_AC3;
          break;
        case CODEC_ID_E_AC3:
          mimeType = MimeTypes.AUDIO_E_AC3;
          break;
        case CODEC_ID_TRUEHD:
          mimeType = MimeTypes.AUDIO_TRUEHD;
          trueHdSampleRechunker = new TrueHdSampleRechunker();
          break;
        case CODEC_ID_DTS:
        case CODEC_ID_DTS_EXPRESS:
          mimeType = MimeTypes.AUDIO_DTS; // temporary
          waitingForDtsAnalysis = true;
          break;
        case CODEC_ID_DTS_LOSSLESS:
          mimeType = MimeTypes.AUDIO_DTS_HD;
          break;
        case CODEC_ID_FLAC:
          mimeType = MimeTypes.AUDIO_FLAC;
          initializationData = Collections.singletonList(getCodecPrivate(codecId));
          break;
        case CODEC_ID_ACM:
          mimeType = MimeTypes.AUDIO_RAW;
          if (parseMsAcmCodecPrivate(new ParsableByteArray(getCodecPrivate(codecId)))) {
            pcmEncoding = Util.getPcmEncoding(audioBitDepth);
            if (pcmEncoding == C.ENCODING_INVALID) {
              pcmEncoding = Format.NO_VALUE;
              mimeType = MimeTypes.AUDIO_UNKNOWN;
              Log.w(
                  TAG,
                  "Unsupported PCM bit depth: "
                      + audioBitDepth
                      + ". Setting mimeType to "
                      + mimeType);
            }
          } else {
            mimeType = MimeTypes.AUDIO_UNKNOWN;
            Log.w(TAG, "Non-PCM MS/ACM is unsupported. Setting mimeType to " + mimeType);
          }
          break;
        case CODEC_ID_PCM_INT_LIT:
          mimeType = MimeTypes.AUDIO_RAW;
          pcmEncoding = Util.getPcmEncoding(audioBitDepth);
          if (pcmEncoding == C.ENCODING_INVALID) {
            pcmEncoding = Format.NO_VALUE;
            mimeType = MimeTypes.AUDIO_UNKNOWN;
            Log.w(
                TAG,
                "Unsupported little endian PCM bit depth: "
                    + audioBitDepth
                    + ". Setting mimeType to "
                    + mimeType);
          }
          break;
        case CODEC_ID_PCM_INT_BIG:
          mimeType = MimeTypes.AUDIO_RAW;
          if (audioBitDepth == 8) {
            pcmEncoding = C.ENCODING_PCM_8BIT;
          } else if (audioBitDepth == 16) {
            pcmEncoding = C.ENCODING_PCM_16BIT_BIG_ENDIAN;
          } else if (audioBitDepth == 24) {
            pcmEncoding = C.ENCODING_PCM_24BIT_BIG_ENDIAN;
          } else if (audioBitDepth == 32) {
            pcmEncoding = C.ENCODING_PCM_32BIT_BIG_ENDIAN;
          } else {
            pcmEncoding = Format.NO_VALUE;
            mimeType = MimeTypes.AUDIO_UNKNOWN;
            Log.w(
                TAG,
                "Unsupported big endian PCM bit depth: "
                    + audioBitDepth
                    + ". Setting mimeType to "
                    + mimeType);
          }
          break;
        case CODEC_ID_PCM_FLOAT:
          mimeType = MimeTypes.AUDIO_RAW;
          if (audioBitDepth == 32) {
            pcmEncoding = C.ENCODING_PCM_FLOAT;
          } else {
            pcmEncoding = Format.NO_VALUE;
            mimeType = MimeTypes.AUDIO_UNKNOWN;
            Log.w(
                TAG,
                "Unsupported floating point PCM bit depth: "
                    + audioBitDepth
                    + ". Setting mimeType to "
                    + mimeType);
          }
          break;
        case CODEC_ID_SUBRIP:
          mimeType = MimeTypes.APPLICATION_SUBRIP;
          break;
        case CODEC_ID_ASS:
        case CODEC_ID_SSA:
          mimeType = MimeTypes.TEXT_SSA;
          initializationData = ImmutableList.of(SSA_DIALOGUE_FORMAT, getCodecPrivate(codecId));
          break;
        case CODEC_ID_VTT:
          mimeType = MimeTypes.TEXT_VTT;
          break;
        case CODEC_ID_VOBSUB:
          mimeType = MimeTypes.APPLICATION_VOBSUB;
          initializationData = ImmutableList.of(getCodecPrivate(codecId));
          break;
        case CODEC_ID_PGS:
          mimeType = MimeTypes.APPLICATION_PGS;
          break;
        case CODEC_ID_DVBSUB:
          mimeType = MimeTypes.APPLICATION_DVBSUBS;
          // Init data: composition_page (2), ancillary_page (2)
          byte[] initializationDataBytes = new byte[4];
          System.arraycopy(getCodecPrivate(codecId), 0, initializationDataBytes, 0, 4);
          initializationData = ImmutableList.of(initializationDataBytes);
          break;
        default:
          throw ParserException.createForMalformedContainer(
              "Unrecognized codec identifier.", /* cause= */ null);
      }
      @Nullable String hevcCodecsString = codecs;
      boolean isDolbyVisionTrack = false;
      if (dolbyVisionConfigBytes != null) {
        @Nullable
        DolbyVisionConfig dolbyVisionConfig =
            DolbyVisionConfig.parse(new ParsableByteArray(this.dolbyVisionConfigBytes));
        if (dolbyVisionConfig != null) {
          if (DolbyVisionCompatibility.isStaleContainerDolbyVisionConfig(
              hasColorInfo, colorTransfer)) {
            Log.i(
                TAG,
                "Ignoring stale Matroska Dolby Vision config: track color metadata indicates SDR");
            dolbyVisionConfigBytes = null;
          } else {
          isDolbyVisionTrack = true;
          codecs = dolbyVisionConfig.codecs;
          mimeType = MimeTypes.VIDEO_DOLBY_VISION;
          if (dolbyVisionSampleTransformer != null) {
            @Nullable
            String transformedCodecs =
                    dolbyVisionSampleTransformer.onDolbyVisionCodecString(
                            codecs, this.dolbyVisionConfigBytes);
            if (transformedCodecs != null && !transformedCodecs.isEmpty()) {
              codecs = transformedCodecs;
            }
            if (codecs != null) {
              String lower = codecs.toLowerCase(Locale.ROOT);
              if (lower.startsWith("hvc1.") || lower.startsWith("hev1.")) {
                mimeType = MimeTypes.VIDEO_H265;
              }
            }
            if (MimeTypes.VIDEO_DOLBY_VISION.equals(mimeType) && hevcCodecsString != null) {
              if (DolbyVisionCompatibility.isHdr10BaseLayerModeActive()) {
                mimeType = MimeTypes.VIDEO_H265;
                codecs = hevcCodecsString;
              }
            }
          }
          }
        }
      } else if (dolbyVisionSampleTransformer != null && codecs != null) {
        String lower = codecs.toLowerCase(Locale.ROOT);
        if (lower.startsWith("dvhe.")
            || lower.startsWith("dvh1.")
            || lower.startsWith("dvav.")
            || lower.startsWith("dva1.")) {
          isDolbyVisionTrack = true;
          @Nullable
          String transformedCodecs =
              dolbyVisionSampleTransformer.onDolbyVisionCodecString(codecs, null);
          if (transformedCodecs != null && !transformedCodecs.isEmpty()) {
            codecs = transformedCodecs;
            //Check whether transformer downgraded to HEVC before assuming DV.
            String tLower = codecs.toLowerCase(Locale.ROOT);
            if (tLower.startsWith("hvc1.") || tLower.startsWith("hev1.")) {
              mimeType = MimeTypes.VIDEO_H265;
            } else {
              mimeType = MimeTypes.VIDEO_DOLBY_VISION;
            }
          }
        }
      }
      if (DolbyVisionCompatibility.shouldMapDolbyVisionProfile7(mimeType, codecs)) {
        // NOTE: Vendored for app-level (AAR) DV7 use. The original called
        // NalUnitUtil.getH265BaseLayerCodecsString(initializationData) (a
        // post-1.8.0 API absent from the stock media3 we link against). This
        // HEVC-fallback branch is gated by mapDv7ToHevcEnabled (never enabled
        // in the conversion path), so we use the self-contained codec mapping.
        mimeType = MimeTypes.VIDEO_H265;
        codecs = DolbyVisionCompatibility.chooseHevcCodecsString(codecs, null);
      }
      if (MimeTypes.VIDEO_DOLBY_VISION.equals(mimeType)
          && codecs != null) {
        String lowerCodecs = codecs.toLowerCase(Locale.ROOT);
        if (lowerCodecs.startsWith("dav1.") || lowerCodecs.startsWith("dva1.")) {
          initializationData = null;
        }
      }

      @C.SelectionFlags int selectionFlags = 0;
      selectionFlags |= flagDefault ? C.SELECTION_FLAG_DEFAULT : 0;
      selectionFlags |= flagForced ? C.SELECTION_FLAG_FORCED : 0;

      Format.Builder formatBuilder = new Format.Builder();
      // TODO: Consider reading the name elements of the tracks and, if present, incorporating them
      // into the trackId passed when creating the formats.
      if (MimeTypes.isAudio(mimeType)) {
        formatBuilder
            .setChannelCount(channelCount)
            .setSampleRate(sampleRate)
            .setPcmEncoding(pcmEncoding);
      } else if (MimeTypes.isVideo(mimeType)) {
        if (displayUnit == Track.DISPLAY_UNIT_PIXELS) {
          displayWidth = displayWidth == Format.NO_VALUE ? width : displayWidth;
          displayHeight = displayHeight == Format.NO_VALUE ? height : displayHeight;
        }
        float pixelWidthHeightRatio = Format.NO_VALUE;
        if (displayWidth != Format.NO_VALUE && displayHeight != Format.NO_VALUE) {
          pixelWidthHeightRatio = ((float) (height * displayWidth)) / (width * displayHeight);
        }
        @Nullable ColorInfo colorInfo = null;
        if (hasColorInfo) {
          @Nullable byte[] hdrStaticInfo = getHdrStaticInfo();
          colorInfo =
              new ColorInfo.Builder()
                  .setColorSpace(colorSpace)
                  .setColorRange(colorRange)
                  .setColorTransfer(colorTransfer)
                  .setHdrStaticInfo(hdrStaticInfo)
                  .setLumaBitdepth(bitsPerChannel)
                  .setChromaBitdepth(bitsPerChannel)
                  .build();
        }
        int rotationDegrees = Format.NO_VALUE;

        if (name != null && TRACK_NAME_TO_ROTATION_DEGREES.containsKey(name)) {
          rotationDegrees = TRACK_NAME_TO_ROTATION_DEGREES.get(name);
        }
        if (projectionType == C.PROJECTION_RECTANGULAR
            && Float.compare(projectionPoseYaw, 0f) == 0
            && Float.compare(projectionPosePitch, 0f) == 0) {
          // The range of projectionPoseRoll is [-180, 180].
          if (Float.compare(projectionPoseRoll, 0f) == 0) {
            rotationDegrees = 0;
          } else if (Float.compare(projectionPoseRoll, 90f) == 0) {
            rotationDegrees = 90;
          } else if (Float.compare(projectionPoseRoll, -180f) == 0
              || Float.compare(projectionPoseRoll, 180f) == 0) {
            rotationDegrees = 180;
          } else if (Float.compare(projectionPoseRoll, -90f) == 0) {
            rotationDegrees = 270;
          }
        }
        // DefaultDuration is in nanoseconds per frame. Keep the declared rate for the
        // decoder even when display matching uses the interlaced field rate.
        if (defaultSampleDurationNs > 0) {
          float declaredFrameRate = 1_000_000_000f / defaultSampleDurationNs;
          if (declaredFrameRate >= 5f && declaredFrameRate <= 121f) {
            formatBuilder.setFrameRate(declaredFrameRate);
          }
        }
        formatBuilder
            .setWidth(width)
            .setHeight(height)
            .setPixelWidthHeightRatio(pixelWidthHeightRatio)
            .setRotationDegrees(rotationDegrees)
            .setProjectionData(projectionData)
            .setStereoMode(stereoMode)
            .setColorInfo(colorInfo);
      } else if (MimeTypes.APPLICATION_SUBRIP.equals(mimeType)
          || MimeTypes.TEXT_SSA.equals(mimeType)
          || MimeTypes.TEXT_VTT.equals(mimeType)
          || MimeTypes.APPLICATION_VOBSUB.equals(mimeType)
          || MimeTypes.APPLICATION_PGS.equals(mimeType)
          || MimeTypes.APPLICATION_DVBSUBS.equals(mimeType)) {
      } else {
        throw ParserException.createForMalformedContainer(
            "Unexpected MIME type.", /* cause= */ null);
      }

      if (name != null && !TRACK_NAME_TO_ROTATION_DEGREES.containsKey(name)) {
        formatBuilder.setLabel(name);
      }

      format =
          formatBuilder
              .setId(trackId)
              .setContainerMimeType(isWebm ? MimeTypes.VIDEO_WEBM : MimeTypes.VIDEO_MATROSKA)
              .setSampleMimeType(mimeType)
              .setMaxInputSize(maxInputSize)
              .setLanguage(language)
              .setSelectionFlags(selectionFlags)
              .setInitializationData(initializationData)
              .setCodecs(codecs)
              .setDrmInitData(drmInitData)
              .build();
      requiresDolbyVisionTransform =
          dolbyVisionSampleTransformer != null
              && dolbyVisionSampleTransformer.shouldTransform(codecs, dolbyVisionConfigBytes);
      isHevc = CODEC_ID_H265.equals(codecId);
      if (isHevc && !isWebm && !hasContentEncryption && drmInitData == null
          && contentCompressionAlgorithm == CONTENT_COMPRESSION_NONE
          && !requiresDolbyVisionTransform && "dvhe.08.03".equals(codecs)
          && MimeTypes.VIDEO_DOLBY_VISION.equals(mimeType)
          && dolbyVisionSampleTransformer != null && dolbyVisionSampleTransformer.needsDolbyVisionIdr()) {
        primer = new DolbyVisionPrimer();
        format = format.buildUpon().setCustomData(primer).build();
      }
      dolbyVisionRpuSamplesToInspect =
          (isHevc && isDolbyVisionTrack && dolbyVisionSampleTransformer != null)
              ? MAX_DOVI_RPU_INSPECT_SAMPLES
              : 0;
    }

    /** Forces any pending sample metadata to be flushed to the output. */
    @RequiresNonNull("output")
    public void outputPendingSampleMetadata() {
      if (trueHdSampleRechunker != null) {
        trueHdSampleRechunker.outputPendingSampleMetadata(output, cryptoData);
      }
    }

    /** Resets any state stored in the track in response to a seek. */
    public void reset() {
      if (trueHdSampleRechunker != null) {
        trueHdSampleRechunker.reset();
      }
      pendingDolbyVisionBlockAdditionalData = null;
    }

    /**
     * Returns true if supplemental data will be attached to the samples.
     *
     * @param isBlockGroup Whether the samples are from a BlockGroup.
     */
    private boolean samplesHaveSupplementalData(boolean isBlockGroup) {
      if (CODEC_ID_OPUS.equals(codecId)) {
        // At the end of a BlockGroup, a positive DiscardPadding value will be written out as
        // supplemental data for Opus codec. Otherwise (i.e. DiscardPadding <= 0) supplemental data
        // size will be 0.
        return isBlockGroup;
      }
      return maxBlockAdditionId > 0;
    }

    /** Returns the HDR Static Info as defined in CTA-861.3. */
    @Nullable
    private byte[] getHdrStaticInfo() {
      // Are all fields present.
      if (primaryRChromaticityX == Format.NO_VALUE
          || primaryRChromaticityY == Format.NO_VALUE
          || primaryGChromaticityX == Format.NO_VALUE
          || primaryGChromaticityY == Format.NO_VALUE
          || primaryBChromaticityX == Format.NO_VALUE
          || primaryBChromaticityY == Format.NO_VALUE
          || whitePointChromaticityX == Format.NO_VALUE
          || whitePointChromaticityY == Format.NO_VALUE
          || maxMasteringLuminance == Format.NO_VALUE
          || minMasteringLuminance == Format.NO_VALUE) {
        return null;
      }

      byte[] hdrStaticInfoData = new byte[25];
      ByteBuffer hdrStaticInfo = ByteBuffer.wrap(hdrStaticInfoData).order(ByteOrder.LITTLE_ENDIAN);
      hdrStaticInfo.put((byte) 0); // Type.
      hdrStaticInfo.putShort((short) ((primaryRChromaticityX * MAX_CHROMATICITY) + 0.5f));
      hdrStaticInfo.putShort((short) ((primaryRChromaticityY * MAX_CHROMATICITY) + 0.5f));
      hdrStaticInfo.putShort((short) ((primaryGChromaticityX * MAX_CHROMATICITY) + 0.5f));
      hdrStaticInfo.putShort((short) ((primaryGChromaticityY * MAX_CHROMATICITY) + 0.5f));
      hdrStaticInfo.putShort((short) ((primaryBChromaticityX * MAX_CHROMATICITY) + 0.5f));
      hdrStaticInfo.putShort((short) ((primaryBChromaticityY * MAX_CHROMATICITY) + 0.5f));
      hdrStaticInfo.putShort((short) ((whitePointChromaticityX * MAX_CHROMATICITY) + 0.5f));
      hdrStaticInfo.putShort((short) ((whitePointChromaticityY * MAX_CHROMATICITY) + 0.5f));
      hdrStaticInfo.putShort((short) (maxMasteringLuminance + 0.5f));
      hdrStaticInfo.putShort((short) (minMasteringLuminance + 0.5f));
      hdrStaticInfo.putShort((short) maxContentLuminance);
      hdrStaticInfo.putShort((short) maxFrameAverageLuminance);
      return hdrStaticInfoData;
    }

    /**
     * Finds the best thumbnail timestamp from the cue points and adds it to the track's format as
     * {@link ThumbnailMetadata}.
     */
    private void maybeAddThumbnailMetadata(
        SparseArray<List<MatroskaSeekMap.CuePointData>> perTrackCues,
        long durationUs,
        long segmentContentPosition,
        long segmentContentSize) {
      if (type != C.TRACK_TYPE_VIDEO) {
        return;
      }

      List<MatroskaSeekMap.CuePointData> cuePoints = perTrackCues.get(number);
      if (cuePoints == null || cuePoints.isEmpty()) {
        return;
      }

      long thumbnailTimestampUs =
          findBestThumbnailPresentationTimeUs(
              cuePoints, durationUs, segmentContentPosition, segmentContentSize);

      if (thumbnailTimestampUs != C.TIME_UNSET) {
        Metadata existingMetadata = checkNotNull(format).metadata;
        ThumbnailMetadata thumbnailMetadata = new ThumbnailMetadata(thumbnailTimestampUs);
        Metadata newMetadata =
            (existingMetadata == null)
                ? new Metadata(thumbnailMetadata)
                : existingMetadata.copyWithAppendedEntries(thumbnailMetadata);
        format = format.buildUpon().setMetadata(newMetadata).build();
      }
    }

    /**
     * Finds the best thumbnail timestamp from the provided cue points.
     *
     * <p>The heuristic seeks to find a visually interesting frame by assuming that a larger chunk
     * size corresponds to a more complex and representative frame. It calculates an approximate
     * bitrate for each chunk and selects the timestamp of the chunk with the highest bitrate.
     */
    private static long findBestThumbnailPresentationTimeUs(
        List<MatroskaSeekMap.CuePointData> cuePoints,
        long durationUs,
        long segmentContentPosition,
        long segmentContentSize) {
      if (cuePoints.isEmpty()) {
        return C.TIME_UNSET;
      }

      double maxBitrate = 0;
      int bestCueIndex = -1;
      int scanLimit = min(cuePoints.size(), MAX_CHUNKS_TO_SCAN_FOR_THUMBNAIL);

      for (int i = 0; i < scanLimit; i++) {
        MatroskaSeekMap.CuePointData cue = cuePoints.get(i);

        if (cue.timeUs > MAX_DURATION_US_TO_SCAN_FOR_THUMBNAIL) {
          break;
        }

        long bytesBetweenCues;
        long durationBetweenCuesUs;

        if (i < cuePoints.size() - 1) {
          MatroskaSeekMap.CuePointData nextCue = cuePoints.get(i + 1);
          bytesBetweenCues =
              (nextCue.clusterPosition + nextCue.relativePosition)
                  - (cue.clusterPosition + cue.relativePosition);
          durationBetweenCuesUs = nextCue.timeUs - cue.timeUs;
        } else {
          // Last cue point
          bytesBetweenCues =
              (segmentContentPosition + segmentContentSize)
                  - (cue.clusterPosition + cue.relativePosition);
          durationBetweenCuesUs = durationUs - cue.timeUs;
        }

        if (durationBetweenCuesUs > 0) {
          // This is an approximation of the bitrate for thumbnail heuristic.
          double bitrate = (double) bytesBetweenCues / durationBetweenCuesUs;
          if (bitrate > maxBitrate) {
            maxBitrate = bitrate;
            bestCueIndex = i;
          }
        }
      }

      return bestCueIndex == -1 ? C.TIME_UNSET : cuePoints.get(bestCueIndex).timeUs;
    }

    /**
     * Builds initialization data for a {@link Format} from FourCC codec private data.
     *
     * @return The codec MIME type and initialization data. If the compression type is not supported
     *     then the MIME type is set to {@link MimeTypes#VIDEO_UNKNOWN} and the initialization data
     *     is {@code null}.
     * @throws ParserException If the initialization data could not be built.
     */
    private static Pair<String, @NullableType List<byte[]>> parseFourCcPrivate(
        ParsableByteArray buffer) throws ParserException {
      try {
        buffer.skipBytes(16); // size(4), width(4), height(4), planes(2), bitcount(2).
        long compression = buffer.readLittleEndianUnsignedInt();
        if (compression == FOURCC_COMPRESSION_DIVX) {
          return new Pair<>(MimeTypes.VIDEO_DIVX, null);
        } else if (compression == FOURCC_COMPRESSION_H263) {
          return new Pair<>(MimeTypes.VIDEO_H263, null);
        } else if (compression == FOURCC_COMPRESSION_VC1) {
          // Search for the initialization data from the end of the BITMAPINFOHEADER. The last 20
          // bytes of which are: sizeImage(4), xPel/m (4), yPel/m (4), clrUsed(4), clrImportant(4).
          int startOffset = buffer.getPosition() + 20;
          byte[] bufferData = buffer.getData();
          for (int offset = startOffset; offset < bufferData.length - 4; offset++) {
            if (bufferData[offset] == 0x00
                && bufferData[offset + 1] == 0x00
                && bufferData[offset + 2] == 0x01
                && bufferData[offset + 3] == 0x0F) {
              // We've found the initialization data.
              byte[] initializationData = Arrays.copyOfRange(bufferData, offset, bufferData.length);
              return new Pair<>(MimeTypes.VIDEO_VC1, Collections.singletonList(initializationData));
            }
          }
          throw ParserException.createForMalformedContainer(
              "Failed to find FourCC VC1 initialization data", /* cause= */ null);
        }
      } catch (ArrayIndexOutOfBoundsException e) {
        throw ParserException.createForMalformedContainer(
            "Error parsing FourCC private data", /* cause= */ null);
      }

      Log.w(TAG, "Unknown FourCC. Setting mimeType to " + MimeTypes.VIDEO_UNKNOWN);
      return new Pair<>(MimeTypes.VIDEO_UNKNOWN, null);
    }

    /**
     * Builds initialization data for a {@link Format} from Vorbis codec private data.
     *
     * @return The initialization data for the {@link Format}.
     * @throws ParserException If the initialization data could not be built.
     */
    private static List<byte[]> parseVorbisCodecPrivate(byte[] codecPrivate)
        throws ParserException {
      try {
        if (codecPrivate[0] != 0x02) {
          throw ParserException.createForMalformedContainer(
              "Error parsing vorbis codec private", /* cause= */ null);
        }
        int offset = 1;
        int vorbisInfoLength = 0;
        while ((codecPrivate[offset] & 0xFF) == 0xFF) {
          vorbisInfoLength += 0xFF;
          offset++;
        }
        vorbisInfoLength += codecPrivate[offset++] & 0xFF;

        int vorbisSkipLength = 0;
        while ((codecPrivate[offset] & 0xFF) == 0xFF) {
          vorbisSkipLength += 0xFF;
          offset++;
        }
        vorbisSkipLength += codecPrivate[offset++] & 0xFF;

        if (codecPrivate[offset] != 0x01) {
          throw ParserException.createForMalformedContainer(
              "Error parsing vorbis codec private", /* cause= */ null);
        }
        byte[] vorbisInfo = new byte[vorbisInfoLength];
        System.arraycopy(codecPrivate, offset, vorbisInfo, 0, vorbisInfoLength);
        offset += vorbisInfoLength;
        if (codecPrivate[offset] != 0x03) {
          throw ParserException.createForMalformedContainer(
              "Error parsing vorbis codec private", /* cause= */ null);
        }
        offset += vorbisSkipLength;
        if (codecPrivate[offset] != 0x05) {
          throw ParserException.createForMalformedContainer(
              "Error parsing vorbis codec private", /* cause= */ null);
        }
        byte[] vorbisBooks = new byte[codecPrivate.length - offset];
        System.arraycopy(codecPrivate, offset, vorbisBooks, 0, codecPrivate.length - offset);
        List<byte[]> initializationData = new ArrayList<>(2);
        initializationData.add(vorbisInfo);
        initializationData.add(vorbisBooks);
        return initializationData;
      } catch (ArrayIndexOutOfBoundsException e) {
        throw ParserException.createForMalformedContainer(
            "Error parsing vorbis codec private", /* cause= */ null);
      }
    }

    /**
     * Parses an MS/ACM codec private, returning whether it indicates PCM audio.
     *
     * @return Whether the codec private indicates PCM audio.
     * @throws ParserException If a parsing error occurs.
     */
    private static boolean parseMsAcmCodecPrivate(ParsableByteArray buffer) throws ParserException {
      try {
        int formatTag = buffer.readLittleEndianUnsignedShort();
        if (formatTag == WAVE_FORMAT_PCM) {
          return true;
        } else if (formatTag == WAVE_FORMAT_EXTENSIBLE) {
          buffer.setPosition(WAVE_FORMAT_SIZE + 6); // unionSamples(2), channelMask(4)
          return buffer.readLong() == WAVE_SUBFORMAT_PCM.getMostSignificantBits()
              && buffer.readLong() == WAVE_SUBFORMAT_PCM.getLeastSignificantBits();
        } else {
          return false;
        }
      } catch (ArrayIndexOutOfBoundsException e) {
        throw ParserException.createForMalformedContainer(
            "Error parsing MS/ACM codec private", /* cause= */ null);
      }
    }

    /**
     * Checks that the track has an output.
     *
     * <p>It is unfortunately not possible to mark {@link MatroskaExtractor#tracks} as only
     * containing tracks with output with the nullness checker. This method is used to check that
     * fact at runtime.
     */
    @EnsuresNonNull("output")
    private void assertOutputInitialized() {
      checkNotNull(output);
    }

    @EnsuresNonNull("codecPrivate")
    private byte[] getCodecPrivate(String codecId) throws ParserException {
      if (codecPrivate == null) {
        throw ParserException.createForMalformedContainer(
            "Missing CodecPrivate for codec " + codecId, /* cause= */ null);
      }
      return codecPrivate;
    }
  }

  private static final class MatroskaSeekMap implements TrackAwareSeekMap, ChunkIndexProvider {

    @Nullable private final ChunkIndex chunkIndex;
    private final SparseArray<List<CuePointData>> perTrackCues;
    private final long durationUs;
    private final int primarySeekTrackNumber;

    public MatroskaSeekMap(
        SparseArray<List<CuePointData>> perTrackCues,
        long durationUs,
        int primarySeekTrackNumber,
        long segmentContentPosition,
        long segmentContentSize) {
      this.perTrackCues = perTrackCues;
      this.durationUs = durationUs;
      this.primarySeekTrackNumber = primarySeekTrackNumber;
      this.chunkIndex =
          buildChunkIndex(
              perTrackCues,
              durationUs,
              primarySeekTrackNumber,
              segmentContentPosition,
              segmentContentSize);
    }

    @Override
    public boolean isSeekable() {
      // The media is seekable overall only if the primary seek track has cue points.
      return isSeekable(primarySeekTrackNumber);
    }

    @Override
    public boolean isSeekable(int trackId) {
      List<CuePointData> cuePoints = perTrackCues.get(trackId);
      return cuePoints != null && !cuePoints.isEmpty();
    }

    @Override
    public long getDurationUs() {
      return durationUs;
    }

    @Override
    public SeekPoints getSeekPoints(long timeUs) {
      if (chunkIndex != null) {
        return chunkIndex.getSeekPoints(timeUs);
      }
      return new SeekPoints(SeekPoint.START);
    }

    @Override
    public SeekPoints getSeekPoints(long timeUs, int trackId) {
      List<CuePointData> cuePoints = perTrackCues.get(trackId);
      if ((cuePoints == null || cuePoints.isEmpty()) && trackId != primarySeekTrackNumber) {
        cuePoints = perTrackCues.get(primarySeekTrackNumber);
      }
      if (cuePoints == null || cuePoints.isEmpty()) {
        return new SeekPoints(SeekPoint.START);
      }

      int bestIndex =
          Util.binarySearchFloor(
              cuePoints,
              new CuePointData(timeUs, C.INDEX_UNSET, C.INDEX_UNSET),
              /* inclusive= */ true,
              /* stayInBounds= */ false);

      if (bestIndex != -1) {
        CuePointData bestCue = cuePoints.get(bestIndex);
        SeekPoint firstPoint = new SeekPoint(bestCue.timeUs, bestCue.clusterPosition);

        if (bestCue.timeUs < timeUs && bestIndex + 1 < cuePoints.size()) {
          CuePointData nextCue = cuePoints.get(bestIndex + 1);
          SeekPoint secondPoint = new SeekPoint(nextCue.timeUs, nextCue.clusterPosition);
          return new SeekPoints(firstPoint, secondPoint);
        } else {
          return new SeekPoints(firstPoint);
        }
      } else {
        CuePointData firstCue = cuePoints.get(0);
        return new SeekPoints(new SeekPoint(firstCue.timeUs, firstCue.clusterPosition));
      }
    }

    @Override
    @Nullable
    public ChunkIndex getChunkIndex() {
      return chunkIndex;
    }

    @Nullable
    private static ChunkIndex buildChunkIndex(
        SparseArray<List<CuePointData>> perTrackCues,
        long durationUs,
        int primarySeekTrackNumber,
        long segmentContentPosition,
        long segmentContentSize) {
      List<CuePointData> primaryTrackCuePoints = perTrackCues.get(primarySeekTrackNumber);
      if (primaryTrackCuePoints == null || primaryTrackCuePoints.isEmpty()) {
        return null;
      }

      int cuePointsSize = primaryTrackCuePoints.size();
      int[] sizes = new int[cuePointsSize];
      long[] offsets = new long[cuePointsSize];
      long[] durationsUs = new long[cuePointsSize];
      long[] timesUs = new long[cuePointsSize];

      for (int i = 0; i < cuePointsSize; i++) {
        CuePointData cue = primaryTrackCuePoints.get(i);
        timesUs[i] = cue.timeUs;
        offsets[i] = cue.clusterPosition;
      }

      for (int i = 0; i < cuePointsSize - 1; i++) {
        sizes[i] = (int) (offsets[i + 1] - offsets[i]);
        durationsUs[i] = timesUs[i + 1] - timesUs[i];
      }

      // Start from the last cue point and move backward until a valid duration is found.
      int lastValidIndex = cuePointsSize - 1;
      while (lastValidIndex > 0 && timesUs[lastValidIndex] >= durationUs) {
        lastValidIndex--;
      }

      // Calculate sizes and durations for the last valid index
      sizes[lastValidIndex] =
          (int) (segmentContentPosition + segmentContentSize - offsets[lastValidIndex]);
      durationsUs[lastValidIndex] = durationUs - timesUs[lastValidIndex];

      // If trailing cue points were found, truncate the arrays to the last valid index.
      if (lastValidIndex < cuePointsSize - 1) {
        Log.w(TAG, "Discarding trailing cue points with timestamps greater than total duration.");
        sizes = Arrays.copyOf(sizes, lastValidIndex + 1);
        offsets = Arrays.copyOf(offsets, lastValidIndex + 1);
        durationsUs = Arrays.copyOf(durationsUs, lastValidIndex + 1);
        timesUs = Arrays.copyOf(timesUs, lastValidIndex + 1);
      }

      return new ChunkIndex(sizes, offsets, durationsUs, timesUs);
    }

    private static final class CuePointData implements Comparable<CuePointData> {
      /** The timestamp of the cue point, in microseconds. */
      private final long timeUs;

      /** The absolute byte offset of the start of the cluster containing this cue point. */
      private final long clusterPosition;

      /**
       * The relative byte offset of the cue point's data block within its cluster.
       *
       * <p>Note: For seeking, use {@link #clusterPosition} to prevent A/V desync.
       */
      private final long relativePosition;

      private CuePointData(long timeUs, long clusterPosition, long relativePosition) {
        this.timeUs = timeUs;
        this.clusterPosition = clusterPosition;
        this.relativePosition = relativePosition;
      }

      @Override
      public int compareTo(CuePointData other) {
        return Long.compare(timeUs, other.timeUs);
      }

      @Override
      public boolean equals(@Nullable Object obj) {
        if (this == obj) {
          return true;
        }
        if (!(obj instanceof CuePointData)) {
          return false;
        }
        CuePointData other = (CuePointData) obj;
        return this.timeUs == other.timeUs
            && this.clusterPosition == other.clusterPosition
            && this.relativePosition == other.relativePosition;
      }

      @Override
      public int hashCode() {
        return Objects.hash(timeUs, clusterPosition, relativePosition);
      }
    }
  }
}
