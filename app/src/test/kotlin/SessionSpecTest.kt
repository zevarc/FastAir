import com.google.common.truth.Truth.assertThat
import com.mob.lee.fastair.base.Ports
import com.mob.lee.fastair.base.SessionSpec
import com.mob.lee.fastair.io.HandshakeCodec
import org.junit.Test

class SessionSpecTest {

    @Test
    fun groupNotFormedIsInvalid() {
        val result = SessionSpec.parse("192.168.49.1", isGroupOwner = false, groupFormed = false)
        assertThat(result).isInstanceOf(SessionSpec.Result.Invalid::class.java)
        assertThat((result as SessionSpec.Result.Invalid).error)
            .isEqualTo(SessionSpec.Error.GROUP_NOT_FORMED)
    }

    @Test
    fun clientRequiresNonBlankHost() {
        val missing = SessionSpec.parse(null, isGroupOwner = false, groupFormed = true)
        assertThat((missing as SessionSpec.Result.Invalid).error)
            .isEqualTo(SessionSpec.Error.MISSING_HOST)
        val blank = SessionSpec.parse("   ", isGroupOwner = false, groupFormed = true)
        assertThat((blank as SessionSpec.Result.Invalid).error)
            .isEqualTo(SessionSpec.Error.MISSING_HOST)
    }

    @Test
    fun serverDoesNotRequireHost() {
        val result = SessionSpec.parse(null, isGroupOwner = true, groupFormed = true)
        assertThat(result).isInstanceOf(SessionSpec.Result.Ready::class.java)
        val spec = (result as SessionSpec.Result.Ready).spec
        assertThat(spec.isHost).isTrue()
        assertThat(spec.host).isEmpty()
    }

    @Test
    fun clientWithHostIsReadyAndTrimmed() {
        val result = SessionSpec.parse("  192.168.49.1  ", isGroupOwner = false, groupFormed = true)
        val spec = (result as SessionSpec.Result.Ready).spec
        assertThat(spec.isHost).isFalse()
        assertThat(spec.host).isEqualTo("192.168.49.1")
    }

    @Test
    fun servicePortsAreDistinct() {
        assertThat(setOf(Ports.FILE, Ports.MESSAGE, Ports.HTTP)).hasSize(3)
        assertThat(Ports.HTTP).isNotEqualTo(9527)
    }

    @Test
    fun handshakeCodecRoundTrip() {
        val bytes = HandshakeCodec.encode(
            HandshakeCodec.PROTOCOL_VERSION,
            HandshakeCodec.SERVICE_FILE,
            "device|with\nweird-id"
        )
        val payload = HandshakeCodec.decode(bytes)
        assertThat(payload).isNotNull()
        assertThat(payload!!.protocolVersion).isEqualTo(HandshakeCodec.PROTOCOL_VERSION)
        assertThat(payload.serviceType).isEqualTo(HandshakeCodec.SERVICE_FILE)
        assertThat(payload.deviceId).doesNotContain("|")
        assertThat(payload.deviceId).doesNotContain("\n")
    }

    @Test
    fun handshakeCodecRejectsMalformedPayload() {
        assertThat(HandshakeCodec.decode("NOPE|1|1|device".toByteArray())).isNull()
        assertThat(HandshakeCodec.decode("FA|x|1|device".toByteArray())).isNull()
        assertThat(HandshakeCodec.decode("FA|1|1|".toByteArray())).isNull()
    }
}
