import com.google.common.truth.Truth.assertThat
import com.mob.lee.fastair.io.ProtocolByte
import com.mob.lee.fastair.io.ProtocolType
import com.mob.lee.fastair.io.transfer.AcceptStatus
import com.mob.lee.fastair.io.transfer.DoneStatus
import com.mob.lee.fastair.io.transfer.FileAcceptPayload
import com.mob.lee.fastair.io.transfer.FileBeginPayload
import com.mob.lee.fastair.io.transfer.FileCancelPayload
import com.mob.lee.fastair.io.transfer.FileDataPayload
import com.mob.lee.fastair.io.transfer.FileDonePayload
import com.mob.lee.fastair.io.transfer.FileEndPayload
import com.mob.lee.fastair.io.transfer.FileErrorPayload
import com.mob.lee.fastair.io.transfer.TransferCodec
import org.junit.Test
import java.util.UUID

class TransferProtocolTest {

    private val id = UUID.randomUUID().toString()

    @Test
    fun beginRoundTrip() {
        val payload = FileBeginPayload(id, "照片 2026.jpg", 123456789L, 987654321L, "ab".repeat(32))
        val decoded = TransferCodec.decodeBegin(TransferCodec.encodeBegin(payload))
        assertThat(decoded).isEqualTo(payload)
    }

    @Test
    fun acceptRoundTrip() {
        val payload = FileAcceptPayload(id, AcceptStatus.RESUME, 4096L, "file(1).txt", "resumed")
        val decoded = TransferCodec.decodeAccept(TransferCodec.encodeAccept(payload))
        assertThat(decoded).isEqualTo(payload)
    }

    @Test
    fun dataRoundTripAndType() {
        val data = ByteArray(4096) { (it % 251).toByte() }
        val payload = FileDataPayload(id, 8192L, data)
        val encoded = TransferCodec.encodeData(payload)
        assertThat(encoded.getType()).isEqualTo(ProtocolType.FILE_DATA)
        val decoded = TransferCodec.decodeData(encoded)
        assertThat(decoded).isNotNull()
        assertThat(decoded!!.transferId).isEqualTo(id)
        assertThat(decoded.offset).isEqualTo(8192L)
        assertThat(decoded.data).isEqualTo(data)
    }

    @Test
    fun endDoneErrorCancelRoundTrip() {
        val end = FileEndPayload(id, 123456789L, "cd".repeat(32))
        assertThat(TransferCodec.decodeEnd(TransferCodec.encodeEnd(end))).isEqualTo(end)

        val done = FileDonePayload(id, DoneStatus.FAILED, "final.bin", "checksum mismatch")
        assertThat(TransferCodec.decodeDone(TransferCodec.encodeDone(done))).isEqualTo(done)

        val error = FileErrorPayload(id, 4, "bad")
        assertThat(TransferCodec.decodeError(TransferCodec.encodeError(error))).isEqualTo(error)

        val cancel = FileCancelPayload(id, "user canceled")
        assertThat(TransferCodec.decodeCancel(TransferCodec.encodeCancel(cancel))).isEqualTo(cancel)
    }

    @Test
    fun rejectEmptyOrMalformedPayload() {
        val empty = ProtocolByte.wrap(ByteArray(0), ProtocolType.FILE_BEGIN)
        assertThat(TransferCodec.decodeBegin(empty)).isNull()
        assertThat(TransferCodec.decodeBegin(ProtocolByte.wrap(ByteArray(0), ProtocolType.FILE_END))).isNull()
        val shortData = ProtocolByte.wrap(ByteArray(4), ProtocolType.FILE_DATA)
        assertThat(TransferCodec.decodeData(shortData)).isNull()
        val shortAccept = ProtocolByte.wrap(ByteArray(4), ProtocolType.FILE_ACCEPT)
        assertThat(TransferCodec.decodeAccept(shortAccept)).isNull()
    }
}
