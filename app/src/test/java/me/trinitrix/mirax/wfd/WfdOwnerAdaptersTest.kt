package me.trinitrix.mirax.wfd

import com.google.common.truth.Truth.assertThat
import java.lang.reflect.Proxy
import me.trinitrix.mirax.session.VideoMode
import me.trinitrix.mirax.session.WfdAdvertiseCommand
import me.trinitrix.mirax.session.WfdOwner
import me.trinitrix.mirax.shell.IMiraxShellService
import org.junit.After
import org.junit.Test

/** Wire encoding plus the three privileged-owner adapters. */
class WfdOwnerAdaptersTest {
    private val epoch = "01234567-89ab-cdef-0123-456789abcdef-1"
    private val up = "V2 $epoch UP 192.168.49.1"

    @After
    fun tearDown() {
        WfdOwnerBridge.resetForTests()
    }

    @Test
    fun wire_encodeModesUsesAsciiAndStableOrder() {
        val encoded = WfdOwnerWire.encodeModes(
            listOf(
                VideoMode(1920, 1080, 60),
                VideoMode(1280, 720, 60),
                VideoMode(1920, 1080, 30),
            ),
        )
        assertThat(encoded).isEqualTo("1280x720@60,1920x1080@30,1920x1080@60")
        assertThat(encoded).doesNotContain("×")
    }

    @Test
    fun wire_sanitizeNameReplacesTabAndNewline() {
        assertThat(WfdOwnerWire.sanitizeName("A\tB\nC")).isEqualTo("A B C")
    }

    @Test
    fun bridgeEncodeModes_delegatesToWire() {
        val modes = setOf(VideoMode(1280, 720, 60), VideoMode(1920, 1080, 60))
        assertThat(WfdOwnerBridge.encodeModes(modes)).isEqualTo(WfdOwnerWire.encodeModes(modes))
    }

    @Test
    fun shizukuAdapter_satisfiesTransport() {
        val calls = mutableListOf<String>()
        val service = Proxy.newProxyInstance(
            IMiraxShellService::class.java.classLoader,
            arrayOf(IMiraxShellService::class.java),
        ) { _, method, _ ->
            calls.add(method.name)
            when (method.name) {
                "groupSnapshotV2" -> up
                "endSessionIfEpoch" -> true
                else -> error("unexpected Binder call: ${method.name}")
            }
        } as IMiraxShellService
        val adapter: WfdOwnerTransport = ShizukuOwnerAdapter { service }
        assertThat(adapter.owner).isEqualTo(WfdOwner.SHIZUKU)
        val snapshot = checkNotNull(adapter.groupSnapshotV2())
        assertThat(adapter.endSessionIfEpoch(snapshot)).isTrue()
        assertThat(calls).containsExactly("groupSnapshotV2", "endSessionIfEpoch").inOrder()
    }

    @Test
    fun socketAdapters_satisfyTransportWithDistinctPaths() {
        val root: WfdOwnerTransport = RootSocketHelperAdapter { command ->
            if (command == "GROUP_V2") up else "QUEUED"
        }
        val manual: WfdOwnerTransport = ManualAdbSocketHelperAdapter { command ->
            if (command == "GROUP_V2") up else "QUEUED"
        }
        assertThat(root.owner).isEqualTo(WfdOwner.HELPER)
        assertThat(manual.owner).isEqualTo(WfdOwner.HELPER)
        assertThat((root as RootSocketHelperAdapter).pathName).isEqualTo("root")
        assertThat((manual as ManualAdbSocketHelperAdapter).pathName).isEqualTo("manual-adb")
        val rootSnapshot = checkNotNull(root.groupSnapshotV2())
        assertThat(root.endSessionIfEpoch(rootSnapshot)).isTrue()
        val manualSnapshot = checkNotNull(manual.groupSnapshotV2())
        assertThat(manual.endSessionIfEpoch(manualSnapshot)).isTrue()
    }

    @Test
    fun selectTransport_selectsRootOrManualAndNoneIsNull() {
        WfdOwnerBridge.rootHelperActive = { true }
        assertThat(WfdOwnerBridge.selectTransport(WfdOwner.HELPER)).isInstanceOf(RootSocketHelperAdapter::class.java)
        WfdOwnerBridge.rootHelperActive = { false }
        assertThat(WfdOwnerBridge.selectTransport(WfdOwner.HELPER))
            .isInstanceOf(ManualAdbSocketHelperAdapter::class.java)
        assertThat(WfdOwnerBridge.selectTransport(WfdOwner.NONE)).isNull()
    }

    @Test
    fun socketAdapters_blockExchangeWhenHelperPathsDisallowed() {
        val command = WfdAdvertiseCommand(WfdOwner.HELPER, "Desk", setOf(VideoMode(1280, 720, 60)))
        val root = RootSocketHelperAdapter(helperAllowed = { false })
        val manual = ManualAdbSocketHelperAdapter(helperAllowed = { false })
        assertThat(root.advertise(command)).isFalse()
        assertThat(manual.advertise(command)).isFalse()
        assertThat(root.groupSnapshotV2()).isNull()
        assertThat(manual.groupSnapshotV2()).isNull()
        assertThat(root.isListening()).isFalse()
        assertThat(manual.isListening()).isFalse()
        assertThat(root.pairingState()).isEqualTo("UNPAIRED")
        assertThat(manual.pairingState()).isEqualTo("UNPAIRED")
    }
}
