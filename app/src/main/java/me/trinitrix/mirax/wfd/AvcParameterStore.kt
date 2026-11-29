package me.trinitrix.mirax.wfd

import me.trinitrix.mirax.wfd.rtsp.SpsParser
import java.util.Arrays

/**
 * Bounded H.264 parameter set store managing full 32 SPS and 256 PPS lifecycles.
 *
 * Implements ITU-T H.264 Section 7.4.1.2 activation, byte-level deduplication,
 * tombstone isolation for corrupted updates, and bounded version pinning.
 *
 * Budgets (contract v3.1): [MAX_MEMORY_BYTES] covers retained parameter-set
 * payload (`rawNal`) only. Bookkeeping objects are bounded by count, not by
 * measurement: at most 288 current/pending slots (32 SPS + 256 PPS) plus at most
 * 48 pinned versions (24 in-flight pictures x 2 parameter sets), i.e. 336
 * instances of [SpsVersion]/[PpsVersion]/[PendingPps] with fixed-width fields.
 * No claim is made that these object headers sum to a measured heap figure.
 *
 * Every budget decision is transactional: the candidate totals are computed from
 * the untouched state, both caps are judged, and only then is the state committed
 * once. A rejection may tombstone the new binding but never rewrites existing
 * pins or existing accounting.
 */
internal class AvcParameterStore {
    companion object {
        const val MAX_SPS_COUNT = 32
        const val MAX_PPS_COUNT = 256
        const val MAX_ACTIVE_VERSIONS = 336
        const val MAX_MEMORY_BYTES = 8 * 1024 * 1024 // 8 MiB owned payload cap
    }

    class SpsVersion(
        val versionId: Long,
        val id: Int,
        val rawNal: ByteArray,
        val info: SpsParser.SpsInfo,
    ) {
        var pinCount: Int = 0
        var isCurrent: Boolean = true

        /** Arrival sequence of the last successful syntax validation of these bytes. */
        var verifiedAt: Long = 0L
    }

    class PpsVersion(
        val versionId: Long,
        val id: Int,
        val spsId: Int,
        val rawNal: ByteArray,
    ) {
        var pinCount: Int = 0
        var isCurrent: Boolean = true

        /** SPS version this PPS was last fully validated against, or -1. */
        var validatedSpsVersion: Long = -1L

        /** Result of that validation; null until it has run for [validatedSpsVersion]. */
        var info: SpsParser.PpsInfo? = null
    }

    class ActiveConfig(
        val sps: SpsVersion,
        val pps: PpsVersion,
    ) {
        fun pin() {
            sps.pinCount++
            pps.pinCount++
        }

        fun unpin(store: AvcParameterStore) {
            store.unpin(sps, pps)
        }

        fun consolidatedCsd(): ByteArray {
            val spsBytes = sps.rawNal
            val ppsBytes = pps.rawNal
            val csd = ByteArray(4 + spsBytes.size + 4 + ppsBytes.size)
            csd[3] = 1
            System.arraycopy(spsBytes, 0, csd, 4, spsBytes.size)
            val ppsOffset = 4 + spsBytes.size
            csd[ppsOffset + 3] = 1
            System.arraycopy(ppsBytes, 0, csd, ppsOffset + 4, ppsBytes.size)
            return csd
        }
    }

    /** Outcome of one activation attempt, so the decoder can trace the real cause. */
    internal sealed class ResolveResult {
        class Pinned(val config: ActiveConfig) : ResolveResult()

        /** The access unit itself is unreadable: slice header or size. */
        object CorruptAu : ResolveResult()

        /** The bitstream is readable but no valid parameter set can serve it. */
        object ConfigMissing : ResolveResult()
    }

    private class PendingPps(
        val ppsId: Int,
        val spsId: Int,
        val rawNal: ByteArray,
    )

    private val currentSps = arrayOfNulls<SpsVersion>(MAX_SPS_COUNT)
    private val currentPps = arrayOfNulls<PpsVersion>(MAX_PPS_COUNT)
    private val pendingPps = arrayOfNulls<PendingPps>(MAX_PPS_COUNT)
    private val tombstoneSps = BooleanArray(MAX_SPS_COUNT)
    private val tombstonePps = BooleanArray(MAX_PPS_COUNT)

    // Retired-but-pinned versions, split by type so no cast is needed to release them.
    private val pinnedSps = mutableListOf<SpsVersion>()
    private val pinnedPps = mutableListOf<PpsVersion>()
    private var pendingCount: Int = 0
    private var nextVersionId: Long = 1L
    private var totalStoredBytes: Long = 0L

    /**
     * Arrival sequence of parameter-set events of the same kind.
     *
     * Distinct from [nextVersionId] because a byte-identical resend verifies an
     * existing version without creating a new one.
     */
    private var paramEventSeq: Long = 0L

    /**
     * Sequence at which an SPS whose id could not be read arrived.
     *
     * Any SPS version verified at or before this point cannot serve a new binding,
     * so a stale sibling id cannot be borrowed. Already pinned pictures keep their
     * own versions. Only a real resend of the *used* id lifts the isolation.
     */
    private var unattributedSince: Long = -1L

    val versionCount: Int
        get() = currentSps.count { it != null } + currentPps.count { it != null } +
            pendingCount + pinnedSps.size + pinnedPps.size

    val memoryBytes: Long
        get() = totalStoredBytes

    /** Full PPS syntax validations performed; test-visible work counter. */
    internal var ppsParseCount: Int = 0
        private set

    /** Full SPS syntax validations performed; test-visible work counter. */
    internal var spsParseCount: Int = 0
        private set

    /**
     * Adds or refreshes one SPS.
     *
     * Publishes validated metadata only. Waiting PPS copies are not promoted or
     * parsed here: each picture validates the dependent PPS it actually needs, once
     * per SPS version.
     *
     * @param data Buffer holding the NAL.
     * @param off NAL start offset.
     * @param len NAL length.
     * @return The validated SPS metadata for trace/diagnostics, or null when rejected.
     */
    @Synchronized
    fun onSps(data: ByteArray, off: Int, len: Int): SpsParser.SpsInfo? {
        paramEventSeq++
        if (len <= 0 || len > SpsParser.MAX_NAL_SIZE) {
            return null
        }
        val lookupId = SpsParser.parseSpsId(data, off, len)
        if (lookupId in 0 until MAX_SPS_COUNT) {
            val cached = currentSps[lookupId]
            if (cached != null && retainedSliceEquals(cached.rawNal, data, off, len)) {
                cached.verifiedAt = paramEventSeq
                tombstoneSps[lookupId] = false
                return cached.info
            }
        }
        spsParseCount++
        val info = SpsParser.parseSps(data, off, len)
        if (info == null) {
            // The id is unreadable, so no single id can be blamed. New bindings are
            // isolated until the id actually being used is resent and verified.
            unattributedSince = paramEventSeq
            return null
        }
        val spsId = info.spsId
        val existing = currentSps[spsId]
        val rawNal = info.rawNal
        if (existing != null && Arrays.equals(existing.rawNal, rawNal)) {
            existing.verifiedAt = paramEventSeq
            tombstoneSps[spsId] = false
            return info
        }

        val retired = if (existing != null && existing.pinCount == 0) existing else null
        val reclaimBytes = retired?.rawNal?.size?.toLong() ?: 0L
        val candidateBytes = totalStoredBytes - reclaimBytes + rawNal.size
        // A pinned retiree stays counted, so it is never part of the reclaim.
        val candidateVersions = versionCount - (if (retired != null) 1 else 0) + 1
        if (candidateVersions > MAX_ACTIVE_VERSIONS || candidateBytes > MAX_MEMORY_BYTES) {
            tombstoneSps[spsId] = true
            return null
        }

        if (existing != null) {
            existing.isCurrent = false
            if (existing.pinCount > 0) {
                pinnedSps.add(existing)
            }
        }

        val newVersion = SpsVersion(nextVersionId++, spsId, rawNal, info)
        newVersion.verifiedAt = paramEventSeq
        currentSps[spsId] = newVersion
        totalStoredBytes = candidateBytes
        tombstoneSps[spsId] = false
        return info
    }

    @Synchronized
    fun onPps(data: ByteArray, off: Int, len: Int): Boolean {
        paramEventSeq++
        if (len <= 0 || len > SpsParser.MAX_NAL_SIZE || off < 0 || off > data.size - len) {
            tombstonePps.fill(true)
            return false
        }
        val ids = SpsParser.parsePpsIds(data, off, len)
        if (ids == null) {
            tombstonePps.fill(true)
            return false
        }
        val ppsId = ids[0]
        val spsId = ids[1]

        // PPS-before-SPS: keep the raw bytes and the two ids only. Reading the rest
        // would need chroma_format_idc, and guessing 4:2:0 mis-parses 4:4:4 scaling
        // matrices, so full validation waits for the picture that needs it.
        val activeSps = currentSps[spsId]
        if (activeSps == null || tombstoneSps[spsId]) {
            return holdPendingPps(ppsId, spsId, data, off, len)
        }
        return installPps(ppsId, spsId, data, off, len, activeSps)
    }

    /**
     * Validates one PPS against a known SPS and installs it as the current version.
     *
     * @return true when the PPS is current and usable with [sps].
     */
    private fun installPps(
        ppsId: Int,
        spsId: Int,
        data: ByteArray,
        off: Int,
        len: Int,
        sps: SpsVersion,
    ): Boolean {
        val existing = currentPps[ppsId]
        val sameBytes = existing != null && existing.spsId == spsId &&
            retainedSliceEquals(existing.rawNal, data, off, len)
        // Reuse the already-validated parse result only for an exact byte
        // resend against the same SPS version; otherwise parse fresh below.
        val hit = if (sameBytes && existing.validatedSpsVersion == sps.versionId) {
            existing.info
        } else {
            null
        }
        val info = hit ?: run {
            ppsParseCount++
            SpsParser.parsePps(
                data,
                off,
                len,
                sps.info.chromaFormatIdc,
                sps.info.bitDepthLumaMinus8,
            )
        }
        if (info == null || !ppsMatchesSps(info, sps.info)) {
            tombstonePps[ppsId] = true
            return false
        }
        if (!combinedCsdFits(sps.rawNal.size, len)) {
            tombstonePps[ppsId] = true
            return false
        }

        if (sameBytes) {
            existing.validatedSpsVersion = sps.versionId
            existing.info = info
            tombstonePps[ppsId] = false
            clearPending(ppsId)
            return true
        }

        // One decision over every copy this install replaces: the retiring current
        // PPS (only when unpinned) and any waiting copy of the same id.
        val previous = pendingPps[ppsId]
        val retired = if (existing != null && existing.pinCount == 0) existing else null
        val reclaimBytes = (retired?.rawNal?.size?.toLong() ?: 0L) +
            (previous?.rawNal?.size?.toLong() ?: 0L)
        val reclaimVersions = (if (retired != null) 1 else 0) + (if (previous != null) 1 else 0)
        val candidateBytes = totalStoredBytes - reclaimBytes + len
        val candidateVersions = versionCount - reclaimVersions + 1
        if (candidateVersions > MAX_ACTIVE_VERSIONS || candidateBytes > MAX_MEMORY_BYTES) {
            tombstonePps[ppsId] = true
            return false
        }

        val rawNal = if (off == 0 && len == data.size && previous?.rawNal === data) {
            data
        } else {
            Arrays.copyOfRange(data, off, off + len)
        }

        if (existing != null) {
            existing.isCurrent = false
            if (existing.pinCount > 0) {
                pinnedPps.add(existing)
            }
        }
        if (previous != null) {
            pendingPps[ppsId] = null
            pendingCount--
        }

        val newVersion = PpsVersion(nextVersionId++, ppsId, spsId, rawNal)
        newVersion.validatedSpsVersion = sps.versionId
        newVersion.info = info
        currentPps[ppsId] = newVersion
        totalStoredBytes = candidateBytes
        tombstonePps[ppsId] = false
        return true
    }

    /**
     * Table 7-4 cross-check between a PPS and the SPS it references.
     *
     * Only the FMO picture size is checked here because that is the one PPS field
     * whose validity depends on the SPS. Every other range check is syntax-local and
     * lives in [SpsParser].
     */
    private fun ppsMatchesSps(pps: SpsParser.PpsInfo, sps: SpsParser.SpsInfo): Boolean =
        pps.picSizeInMapUnits == 0 || pps.picSizeInMapUnits == sps.picSizeInMapUnits

    /**
     * Merged `[SPS + PPS]` must fit one 2 MB codec input buffer (contract §0).
     *
     * Each parameter can be individually legal and still exceed the merged buffer,
     * so this is checked before either half is bound.
     */
    private fun combinedCsdFits(spsBytes: Int, ppsBytes: Int): Boolean =
        4L + spsBytes + 4L + ppsBytes <= SpsParser.MAX_NAL_SIZE.toLong()

    /**
     * Holds a PPS whose SPS is not usable yet, inside the same budget.
     *
     * The pending copy is real retained memory, so it is charged to the 8 MiB / 336
     * version budget. Only the two ids and the raw bytes are kept; the full syntax is
     * parsed once a picture needs it with the real SPS context.
     *
     * @return true when the pending copy is retained.
     */
    private fun holdPendingPps(ppsId: Int, spsId: Int, data: ByteArray, off: Int, len: Int): Boolean {
        val existing = currentPps[ppsId]
        val previous = pendingPps[ppsId]
        // A new PPS for this id must not keep a binding to an older pair alive, but a
        // pinned version is not reclaimable and stays charged.
        val retired = if (existing != null && existing.pinCount == 0) existing else null
        val reclaimBytes = (retired?.rawNal?.size?.toLong() ?: 0L) +
            (previous?.rawNal?.size?.toLong() ?: 0L)
        val reclaimVersions = (if (retired != null) 1 else 0) + (if (previous != null) 1 else 0)
        val candidateBytes = totalStoredBytes - reclaimBytes + len
        val candidateVersions = versionCount - reclaimVersions + 1
        if (candidateVersions > MAX_ACTIVE_VERSIONS || candidateBytes > MAX_MEMORY_BYTES) {
            tombstonePps[ppsId] = true
            return false
        }

        val rawNal = if (previous != null && previous.ppsId == ppsId && previous.spsId == spsId &&
            retainedSliceEquals(previous.rawNal, data, off, len)
        ) {
            previous.rawNal
        } else {
            Arrays.copyOfRange(data, off, off + len)
        }

        if (existing != null) {
            existing.isCurrent = false
            currentPps[ppsId] = null
            if (existing.pinCount > 0) {
                pinnedPps.add(existing)
            }
        }
        if (previous != null) {
            pendingCount--
        }
        pendingPps[ppsId] = PendingPps(ppsId, spsId, rawNal)
        pendingCount++
        totalStoredBytes = candidateBytes
        tombstonePps[ppsId] = false
        return true
    }

    /** Exact byte equality between a retained NAL and a borrowed slice. */
    private fun retainedSliceEquals(previous: ByteArray, data: ByteArray, off: Int, len: Int): Boolean {
        if (previous.size != len) {
            return false
        }
        for (i in 0 until len) {
            if (previous[i] != data[off + i]) {
                return false
            }
        }
        return true
    }

    private fun clearPending(ppsId: Int) {
        val previous = pendingPps[ppsId] ?: return
        totalStoredBytes -= previous.rawNal.size
        pendingPps[ppsId] = null
        pendingCount--
    }

    /**
     * Binds one PPS id already validated by the caller's NAL walk.
     *
     * Shares the single binding path with [resolve]; only folds the bounded VCL
     * header/id agreement the caller already collected. The caller must have
     * walked every NAL (storing later SPS/PPS like the old first pass) and may
     * stop further slice validation after the first error; binding runs only
     * after all headers are processed. Caps, tombstones, pending, SPS version
     * and ownership rules are identical to [resolve].
     *
     * @param expectedPpsId Caller-observed VCL PPS id, or -1 when none/invalid.
     * @param vclCorrupt True when the caller saw a malformed or mixed-PPS VCL.
     * @return A pinned configuration, or the typed reason it could not be built.
     */
    @Synchronized
    internal fun bindValidatedPpsId(expectedPpsId: Int, vclCorrupt: Boolean): ResolveResult {
        if (vclCorrupt) {
            return ResolveResult.CorruptAu
        }
        if (expectedPpsId < 0 || expectedPpsId >= MAX_PPS_COUNT) {
            return ResolveResult.ConfigMissing
        }
        if (tombstonePps[expectedPpsId]) {
            return ResolveResult.ConfigMissing
        }
        var pps = currentPps[expectedPpsId]
        if (pps == null) {
            // Lazy promotion: only the PPS this picture actually uses is validated, and
            // only now that its SPS context is known to exist.
            val waiting = pendingPps[expectedPpsId] ?: return ResolveResult.ConfigMissing
            val waitingSps = currentSps[waiting.spsId]
            if (waitingSps == null || tombstoneSps[waiting.spsId]) {
                return ResolveResult.ConfigMissing
            }
            if (!installPps(waiting.ppsId, waiting.spsId, waiting.rawNal, 0, waiting.rawNal.size, waitingSps)) {
                return ResolveResult.ConfigMissing
            }
            pps = currentPps[expectedPpsId] ?: return ResolveResult.ConfigMissing
        }
        val spsId = pps.spsId
        if (spsId < 0 || spsId >= MAX_SPS_COUNT || tombstoneSps[spsId]) {
            return ResolveResult.ConfigMissing
        }
        val sps = currentSps[spsId] ?: return ResolveResult.ConfigMissing
        // An SPS whose id could not be read isolates every binding whose used SPS was
        // not re-verified afterwards. Only that specific id needs a real resend.
        if (sps.verifiedAt <= unattributedSince) {
            return ResolveResult.ConfigMissing
        }
        if (pps.validatedSpsVersion != sps.versionId || pps.info == null) {
            // At most one full parse per PPS and SPS version.
            ppsParseCount++
            val info = SpsParser.parsePps(
                pps.rawNal,
                0,
                pps.rawNal.size,
                sps.info.chromaFormatIdc,
                sps.info.bitDepthLumaMinus8,
            )
            if (info == null || !ppsMatchesSps(info, sps.info)) {
                tombstonePps[expectedPpsId] = true
                return ResolveResult.ConfigMissing
            }
            pps.validatedSpsVersion = sps.versionId
            pps.info = info
        }
        if (!combinedCsdFits(sps.rawNal.size, pps.rawNal.size)) {
            tombstonePps[expectedPpsId] = true
            return ResolveResult.ConfigMissing
        }

        val config = ActiveConfig(sps, pps)
        config.pin()
        return ResolveResult.Pinned(config)
    }

    /**
     * Resolves the parameter sets an access unit needs and pins them.
     *
     * A waiting PPS is promoted and fully parsed here, for this picture only, and at
     * most once per SPS version. SPS arrival never triggers a PPS parse by itself.
     *
     * @param au One Annex B access unit.
     * @return A pinned configuration, or the typed reason it could not be built.
     */
    @Synchronized
    fun resolve(au: ByteArray): ResolveResult {
        if (au.size > SpsParser.MAX_NAL_SIZE) {
            return ResolveResult.CorruptAu
        }
        var expectedPpsId = -1
        val bounds = IntArray(3)
        var pos = 0
        while (pos < au.size) {
            pos = SpsParser.findNextNal(au, pos, au.size - pos, bounds)
            if (pos < 0) break
            val nalType = bounds[2]
            if (nalType in 1..5) {
                val sliceHeader = SpsParser.parseSliceHeader(au, bounds[0], bounds[1])
                    ?: return ResolveResult.CorruptAu
                if (expectedPpsId < 0) {
                    expectedPpsId = sliceHeader.ppsId
                } else if (sliceHeader.ppsId != expectedPpsId) {
                    // Inconsistent slice PPS IDs in the same AU: the unit is broken.
                    return ResolveResult.CorruptAu
                }
            }
        }
        return bindValidatedPpsId(expectedPpsId, false)
    }

    /**
     * Backward-compatible activation entry point returning only the pinned pair.
     *
     * @param au One Annex B access unit.
     * @return Pinned configuration, or null for any failure. Prefer [resolve] when
     *     the caller must distinguish a corrupt unit from missing parameters.
     */
    @Synchronized
    fun resolveAndPin(au: ByteArray): ActiveConfig? =
        (resolve(au) as? ResolveResult.Pinned)?.config

    @Synchronized
    fun unpin(sps: SpsVersion, pps: PpsVersion) {
        // The list removal is the release token, so a repeated unpin of the same
        // config cannot subtract the same bytes twice.
        if (sps.pinCount > 0) sps.pinCount--
        if (sps.pinCount == 0 && !sps.isCurrent && pinnedSps.remove(sps)) {
            totalStoredBytes -= sps.rawNal.size
        }
        if (pps.pinCount > 0) pps.pinCount--
        if (pps.pinCount == 0 && !pps.isCurrent && pinnedPps.remove(pps)) {
            totalStoredBytes -= pps.rawNal.size
        }
    }

    @Synchronized
    fun clear() {
        currentSps.fill(null)
        currentPps.fill(null)
        pendingPps.fill(null)
        pendingCount = 0
        tombstoneSps.fill(false)
        tombstonePps.fill(false)
        pinnedSps.clear()
        pinnedPps.clear()
        totalStoredBytes = 0L
        unattributedSince = -1L
        paramEventSeq = 0L
    }
}
