package me.trinitrix.mirax.gesture

import android.os.IBinder
import android.view.IWindowSession
import com.google.common.truth.Truth.assertThat
import java.lang.reflect.Modifier
import me.trinitrix.mirax.gesture.PerRootSessionFacade.SessionMethod
import org.junit.Assert.assertThrows
import org.junit.Test

/** @return A15 4e43ad12 IWindow.aidl:56-131, not production-catalogue-generated expectations. */
private fun callbacks35(): List<SessionMethod> {
    fun callback(name: String, vararg parameters: String) = SessionMethod(name, "void", parameters.toList(),
        ownerName = "android.view.IWindow")
    return listOf(
        callback("executeCommand", "java.lang.String", "java.lang.String", "android.os.ParcelFileDescriptor"),
        callback("resized", "android.window.ClientWindowFrames", "boolean", "android.util.MergedConfiguration",
            "android.view.InsetsState", "boolean", "boolean", "int", "int", "boolean", "android.window.ActivityWindowInfo"),
        callback("insetsControlChanged", "android.view.InsetsState", "android.view.InsetsSourceControl\$Array"),
        callback("showInsets", "int", "boolean", "android.view.inputmethod.ImeTracker\$Token"),
        callback("hideInsets", "int", "boolean", "android.view.inputmethod.ImeTracker\$Token"),
        callback("moved", "int", "int"), callback("dispatchAppVisibility", "boolean"), callback("dispatchGetNewSurface"),
        callback("closeSystemDialogs", "java.lang.String"),
        callback("dispatchWallpaperOffsets", "float", "float", "float", "float", "float", "boolean"),
        callback("dispatchWallpaperCommand", "java.lang.String", "int", "int", "int", "android.os.Bundle", "boolean"),
        callback("dispatchDragEvent", "android.view.DragEvent"), callback("dispatchWindowShown"),
        callback("requestAppKeyboardShortcuts", "com.android.internal.os.IResultReceiver", "int"),
        callback("requestScrollCapture", "android.view.IScrollCaptureResponseListener"),
        callback("dumpWindow", "android.os.ParcelFileDescriptor"),
    )
}

/** @return Independent A14 callback changes, including its positively sourced direct-control array. */
private fun callbacks34(): List<SessionMethod> = callbacks35().filterNot { it.name == "dumpWindow" }.map {
    when (it.name) {
        "resized" -> it.copy(parameterTypes = it.parameterTypes.dropLast(1))
        "insetsControlChanged" -> it.copy(parameterTypes = listOf("android.view.InsetsState", "[Landroid.view.InsetsSourceControl;"))
        else -> it
    }
} + SessionMethod("updatePointerIcon", "void", listOf("float", "float"), ownerName = "android.view.IWindow")

/** @return Deliberately relocated test metadata; the runtime must not assume AIDL numeric ranges. */
private fun codes(methods: List<SessionMethod>): Map<String, Int> =
    methods.mapIndexed { index, method -> method.name to index + 41 }.toMap()

/** @return Public-abstract metadata of the pinned generated IWindow declarations. */
private fun modifiers(methods: List<SessionMethod>): Map<String, Int> =
    methods.associate { it.name to (Modifier.PUBLIC or Modifier.ABSTRACT) }

/**
 * Vanilla's on05 rom-contract/selected-declarations-raw-dex.txt:4-33 records the direct
 * callbacks, Binder remove parameter and presence of forciblyShownTypes and mDisplayFlags.
 * The numeric layout mask is modeled, not observed.
 */
internal fun probeVanillaMixedDeclarations(): Boolean {
    val declarations = callbacks34()
    val catalog = GesturePlatformContract.selectCallbacks(declarations, codes(declarations), modifiers(declarations))
    return GesturePlatformContract.usesObservedControls(
        GesturePlatformContract.resolveSession().methods,
        GesturePlatformContract.LayoutContract(0x10000000, true, true),
        catalog,
    )
}

/**
 * Independently selected known-profile ownership modes; both are admitted established modes.
 * Direct false is a valid selection, not a denial; null means no selection, never Direct.
 */
internal fun probeObservedMode(): Boolean {
    val declarations = callbacks35()
    val catalog = GesturePlatformContract.selectCallbacks(declarations, codes(declarations), modifiers(declarations))
    return GesturePlatformContract.usesObservedControls(
        GesturePlatformContract.resolveSession().methods,
        GesturePlatformContract.LayoutContract(0x10000000, true, true),
        catalog,
    )
}

/** @return Independently selected legacy Direct mode using the existing pinned declarations. */
internal fun probeDirectMode(): Boolean {
    val declarations = callbacks34()
    val catalog = GesturePlatformContract.selectCallbacks(declarations, codes(declarations), modifiers(declarations))
    val methods = GesturePlatformContract.resolveSession().methods.filterNot { it.name == "remove" } +
        SessionMethod("remove", "void", listOf("android.view.IWindow"), rootWindowIndices = setOf(0))
    return GesturePlatformContract.usesObservedControls(
        methods,
        GesturePlatformContract.LayoutContract(0x12000000, false, true),
        catalog,
    )
}

/** Independent legacy/compact IWindow and C1 source shapes; no native/Looper or future-OS claim. */
class GesturePlatformContractTest {

    /** @return Primary-derived compact declarations plus the unchanged pinned core, not production expectations. */
    private fun callbacksQpr(): List<SessionMethod> {
        val compact = PinnedCompactWindowCallbacks::class.java.declaredMethods.map {
            GesturePlatformContract.shape(it).copy(ownerName = "android.view.IWindow")
        }
        return callbacks35().filterNot { old -> compact.any { it.name == old.name } } + compact
    }

    /** @return Real matching-capture generated metadata for the compact declarations. */
    private fun qprCodes(actual: List<SessionMethod>): Map<String, Int> = codes(actual) +
        PinnedCompactWindowCallbacks::class.java.declaredMethods.associate {
            it.name to GesturePlatformContract.transactionCode(PinnedCompactWindowCallbacks.Stub::class.java,
                PinnedCompactWindowCallbacks::class.java, it.name)
        }

    @Test
    fun compactQprCoreAndOpaqueExtrasUseActualGeneratedMetadata() {
        val actual = callbacksQpr()
        val sourceModifiers = PinnedCompactWindowCallbacks::class.java.declaredMethods.associate { it.name to it.modifiers }
        val selected = GesturePlatformContract.selectCallbacks(actual, qprCodes(actual), modifiers(actual) + sourceModifiers)
        assertThat(selected.methods).hasSize(actual.size)
        assertThat(selected.methods.getValue(9).parameterTypes).containsExactly("android.view.WindowRelayoutResult",
            "boolean", "boolean", "int", "boolean", "boolean").inOrder()
        assertThat(selected.methods.getValue(14).parameterTypes).containsExactly("boolean", "int").inOrder()
        assertThat(selected.methods.getValue(8).name).isEqualTo("windowFocusInTaskChanged")
        assertThat(selected.managedCodes.map { selected.methods.getValue(it).name }).containsExactly("resized", "insetsControlChanged")
        assertThat(selected.managedCodes).doesNotContain(8)
        assertThat(GesturePlatformContract.usesCompactResize(selected)).isTrue()
        assertThat(GesturePlatformContract.usesObservedControls(GesturePlatformContract.resolveSession().methods,
            GesturePlatformContract.LayoutContract(0x10000000, true, true), selected)).isTrue()
        assertThat(GesturePlatformContract.usesCompactResize(GesturePlatformContract.selectCallbacks(
            callbacks35(), codes(callbacks35()), modifiers(callbacks35())))).isFalse()
    }

    @Test
    fun compactKnownNamesNeverFallThroughToOpaqueNotifications() {
        val actual = callbacksQpr()
        val changedNames = setOf("resized", "dispatchAppVisibility", "showInsets", "hideInsets",
            "dispatchWallpaperOffsets", "dispatchWallpaperCommand")
        actual.filter { it.name in changedNames }.forEach { known ->
            val malformed = known.copy(parameterTypes = known.parameterTypes + "android.os.IBinder")
            assertThrows(IllegalStateException::class.java) {
                GesturePlatformContract.selectCallbacks(actual.filterNot { it.name == known.name } + malformed,
                    qprCodes(actual), modifiers(actual))
            }
            assertThrows(IllegalArgumentException::class.java) {
                GesturePlatformContract.selectCallbacks(actual + malformed, qprCodes(actual), modifiers(actual))
            }
        }
        val resize = actual.single { it.name == "resized" }
        listOf(resize.copy(ownerName = "foreign.IWindow"), resize.copy(returnType = "boolean"),
            resize.copy(parameterTypes = listOf("android.os.IBinder") + resize.parameterTypes.drop(1))).forEach { invalid ->
            assertThrows(IllegalStateException::class.java) {
                GesturePlatformContract.selectCallbacks(actual.filterNot { it.name == "resized" } + invalid,
                    qprCodes(actual), modifiers(actual))
            }
        }
        val selected = GesturePlatformContract.selectCallbacks(actual, qprCodes(actual), modifiers(actual))
        val invalid = selected.copy(methods = selected.methods +
            (9 to resize.copy(parameterTypes = listOf("foreign.Result") + resize.parameterTypes.drop(1))))
        assertThrows(IllegalArgumentException::class.java) {
            GesturePlatformContract.usesObservedControls(GesturePlatformContract.resolveSession().methods,
                GesturePlatformContract.LayoutContract(0x10000000, true, true), invalid)
        }
        assertThrows(IllegalArgumentException::class.java) {
            GesturePlatformContract.selectCallbacks(actual, qprCodes(actual), modifiers(actual) + ("resized" to Modifier.PUBLIC))
        }
    }

    @Test
    fun opaqueNotificationsRequireExactOwnerVoidAbstractModifiersAndUniqueMetadata() {
        val actual = callbacksQpr()
        val extra = actual.single { it.name == "windowFocusInTaskChanged" }
        listOf(extra.copy(ownerName = "foreign.IWindow"), extra.copy(returnType = "boolean")).forEach { invalid ->
            assertThrows(IllegalArgumentException::class.java) {
                GesturePlatformContract.selectCallbacks(actual.filterNot { it.name == extra.name } + invalid,
                    qprCodes(actual), modifiers(actual))
            }
        }
        listOf(Modifier.PUBLIC, Modifier.PRIVATE or Modifier.ABSTRACT,
            Modifier.PUBLIC or Modifier.STATIC, Modifier.PUBLIC or Modifier.ABSTRACT or Modifier.STATIC).forEach { invalid ->
            assertThrows(IllegalArgumentException::class.java) {
                GesturePlatformContract.selectCallbacks(actual, qprCodes(actual), modifiers(actual) + (extra.name to invalid))
            }
        }
        listOf(qprCodes(actual) - extra.name, qprCodes(actual) + (extra.name to 9),
            qprCodes(actual) + (extra.name to 0)).forEach { invalid ->
            assertThrows(IllegalArgumentException::class.java) { GesturePlatformContract.selectCallbacks(actual, invalid, modifiers(actual)) }
        }
        assertThrows(IllegalArgumentException::class.java) {
            GesturePlatformContract.selectCallbacks(actual, qprCodes(actual), modifiers(actual) - extra.name)
        }
        assertThrows(IllegalArgumentException::class.java) {
            GesturePlatformContract.transactionCode(InvalidCallbackMetadata.Stub::class.java, InvalidCallbackMetadata::class.java, "resized")
        }
        assertThrows(IllegalArgumentException::class.java) {
            GesturePlatformContract.transactionCode(InvalidCallbackMetadata.Stub::class.java, InvalidCallbackMetadata::class.java, "invalidRange")
        }
        assertThrows(IllegalArgumentException::class.java) {
            GesturePlatformContract.transactionCode(PinnedCompactWindowCallbacks.Stub::class.java, InvalidCallbackMetadata::class.java, "resized")
        }
        assertThrows(NoSuchFieldException::class.java) {
            GesturePlatformContract.transactionCode(PinnedCompactWindowCallbacks.Stub::class.java, PinnedCompactWindowCallbacks::class.java, "unknownNotification")
        }
    }

    @Test
    fun callbackCatalogueBindsExactKnownMethodsToMetadataNotSdkRanges() {
        listOf(callbacks34(), callbacks35()).forEach { actual ->
            val selected = GesturePlatformContract.selectCallbacks(actual, codes(actual), modifiers(actual))
            assertThat(selected.methods).hasSize(actual.size)
            assertThat(selected.managedCodes.map { selected.methods.getValue(it).name })
                .containsExactly("resized", "insetsControlChanged")
            assertThat(selected.methods.keys).doesNotContain(2)
        }
        assertThat(GesturePlatformContract.transactionCode(IWindowSession.Stub::class.java, IWindowSession::class.java,
            "addToDisplayAsUser")).isEqualTo(2)
        assertThrows(IllegalArgumentException::class.java) {
            GesturePlatformContract.transactionCode(String::class.java, IWindowSession::class.java, "addToDisplayAsUser")
        }
    }

    @Test
    fun missingForeignWrongTypedAndAliasedCallbackMetadataRejects() {
        val actual = callbacks35()
        actual.filterNot { it.name == "dumpWindow" || it.name == "dispatchWindowShown" }.forEach { required ->
            assertThrows(IllegalArgumentException::class.java) {
                GesturePlatformContract.selectCallbacks(actual.filterNot { it.name == required.name },
                    codes(actual.filterNot { it.name == required.name }), modifiers(actual.filterNot { it.name == required.name }))
            }
        }
        val resize = actual.single { it.name == "resized" }
        listOf(resize.copy(ownerName = "foreign.IWindow"), resize.copy(returnType = "boolean"),
            resize.copy(parameterTypes = listOf("android.os.IBinder") + resize.parameterTypes.drop(1))).forEach { invalid ->
            assertThrows(IllegalStateException::class.java) {
                GesturePlatformContract.selectCallbacks(actual.filterNot { it.name == resize.name } + invalid, codes(actual), modifiers(actual))
            }
        }
        assertThrows(IllegalArgumentException::class.java) { GesturePlatformContract.selectCallbacks(actual + resize, codes(actual), modifiers(actual)) }
        assertThrows(IllegalArgumentException::class.java) {
            GesturePlatformContract.selectCallbacks(actual, codes(actual) + ("resized" to codes(actual).getValue("insetsControlChanged")), modifiers(actual))
        }
        assertThrows(IllegalArgumentException::class.java) { GesturePlatformContract.selectCallbacks(actual, emptyMap(), modifiers(actual)) }
    }

    @Test
    fun directAndObservedOwnershipRequireTheirCompletePositiveSourceShape() {
        val methods = GesturePlatformContract.resolveSession().methods
        val modern = GesturePlatformContract.selectCallbacks(callbacks35(), codes(callbacks35()), modifiers(callbacks35()))
        val legacy = GesturePlatformContract.selectCallbacks(callbacks34(), codes(callbacks34()), modifiers(callbacks34()))
        val modernLayout = GesturePlatformContract.LayoutContract(0x10000000, true, true)
        val legacyLayout = GesturePlatformContract.LayoutContract(0x12000000, false, true)
        assertThat(GesturePlatformContract.usesObservedControls(methods, modernLayout, modern)).isTrue()
        val legacyMethods = methods.filterNot { it.name == "remove" } +
            SessionMethod("remove", "void", listOf("android.view.IWindow"), rootWindowIndices = setOf(0))
        assertThat(GesturePlatformContract.usesObservedControls(legacyMethods, legacyLayout, legacy)).isFalse()
        assertThrows(IllegalArgumentException::class.java) {
            GesturePlatformContract.usesObservedControls(legacyMethods, legacyLayout.copy(hasDisplayFlags = false), legacy)
        }
        assertThrows("remove mismatch alone", IllegalArgumentException::class.java) {
            GesturePlatformContract.usesObservedControls(methods, legacyLayout, legacy)
        }
        assertThrows("forciblyShownTypes mismatch alone", IllegalArgumentException::class.java) {
            GesturePlatformContract.usesObservedControls(
                legacyMethods, legacyLayout.copy(hasForciblyShownTypes = true), legacy,
            )
        }
        assertThat(GesturePlatformContract.usesObservedControls(methods, modernLayout, legacy)).isFalse()
        assertThrows("fourth combination stays unknown", IllegalArgumentException::class.java) {
            GesturePlatformContract.usesObservedControls(legacyMethods, legacyLayout, modern)
        }
        assertThrows(IllegalArgumentException::class.java) { GesturePlatformContract.usesObservedControls(methods, legacyLayout, modern) }
    }

    @Test
    fun sameMixedAbiRejectsResizeOnlyWhenBothCallbacksComeFromG() {
        val declarations = callbacks34()
        val transactionCodes = codes(declarations)
        val catalog = GesturePlatformContract.selectCallbacks(declarations, transactionCodes, modifiers(declarations))
        val resizeOnly = catalog.copy(managedCodes = setOf(transactionCodes.getValue("resized")))
        val gUid = 10_123
        val gPid = 300
        fun permits(name: String, uid: Int, pid: Int): Boolean = CanonicalWindowRelay.permitsCallback(
            resizeOnly, uid, pid, transactionCodes.getValue(name), IBinder.FLAG_ONEWAY, gUid, gPid,
            isPaired = true, isLive = true,
        )

        assertThat(permits("resized", gUid, gPid)).isTrue()
        assertThat(permits("insetsControlChanged", CanonicalWindowRelay.SYSTEM_UID, 0)).isTrue()
        assertThat(permits("insetsControlChanged", gUid, gPid)).isFalse()

        // r75 direct family is admitted: raw-array callbacks + remove(IBinder) + modern layout.
        assertThat(probeVanillaMixedDeclarations()).isFalse()
    }

    @Test
    fun onlyTwoCompleteControlFieldModifierPairsAreAccepted() {
        val immutable = Modifier.PRIVATE or Modifier.FINAL
        assertThat(ManagedWindowControls.acceptsFieldPair(immutable, immutable)).isTrue()
        assertThat(ManagedWindowControls.acceptsFieldPair(Modifier.PRIVATE, Modifier.PUBLIC)).isTrue()
        listOf(immutable to Modifier.PUBLIC, Modifier.PRIVATE to immutable, Modifier.PUBLIC to Modifier.PUBLIC,
            Modifier.PRIVATE to Modifier.PRIVATE, (Modifier.PRIVATE or Modifier.STATIC) to Modifier.PUBLIC,
            Modifier.PRIVATE to (Modifier.PUBLIC or Modifier.FINAL), Modifier.PRIVATE to (Modifier.PUBLIC or Modifier.VOLATILE)).forEach {
            assertThat(ManagedWindowControls.acceptsFieldPair(it.first, it.second)).isFalse()
        }
    }

    @Test
    fun animatorRequiresItsExactOwnerSingleFloatAndTrustedCode() {
        val known = SessionMethod("onAnimatorScaleChanged", "void", listOf("float"),
            ownerName = "android.view.IWindowSessionCallback")
        assertThat(GesturePlatformContract.selectAnimator(listOf(known), 37).transactionCode).isEqualTo(37)
        listOf(known.copy(ownerName = "foreign.Callback"), known.copy(returnType = "boolean"),
            known.copy(parameterTypes = listOf("android.os.IBinder")), known.copy(parameterTypes = listOf("double"))).forEach {
            assertThrows(IllegalArgumentException::class.java) { GesturePlatformContract.selectAnimator(listOf(it), 37) }
        }
        assertThrows(IllegalArgumentException::class.java) { GesturePlatformContract.selectAnimator(emptyList(), 37) }
        assertThrows(IllegalArgumentException::class.java) { GesturePlatformContract.selectAnimator(listOf(known, known), 37) }
        assertThrows(IllegalArgumentException::class.java) { GesturePlatformContract.selectAnimator(listOf(known), 0) }
    }
}
