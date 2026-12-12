package com.opencadcloud.independent

import android.os.ParcelFileDescriptor
import android.system.OsConstants
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream

/** One-shot stage; the broker owns path authorization and must honor open flags. */
class DescriptorAnnotationStage(broker: Broker?) : AnnotationOutput.Stage {
    fun interface Broker {
        @Throws(IOException::class)
        fun open(flags: Int): ParcelFileDescriptor?
    }
    private val broker = requireNotNull(broker) { "Missing output broker" }
    private var writer: ParcelFileDescriptor.AutoCloseOutputStream? = null
    private var attempted = false
    private var synced = false
    private var readAttempted = false

    @Throws(IOException::class)
    override fun openExclusive(): OutputStream {
        if (attempted) throw IOException("Stage already attempted")
        attempted = true
        val descriptor = broker.open(OsConstants.O_WRONLY or OsConstants.O_CREAT or
            OsConstants.O_EXCL or OsConstants.O_NOFOLLOW) ?: throw IOException("Missing output descriptor")
        return ParcelFileDescriptor.AutoCloseOutputStream(descriptor).also { writer = it }
    }

    @Throws(IOException::class)
    override fun sync(output: OutputStream?) {
        val current = writer ?: throw IOException("Foreign output stream")
        if (output !== current) throw IOException("Foreign output stream")
        current.fd.sync()
        synced = true
    }

    @Throws(IOException::class)
    override fun openRead(): InputStream {
        if (!synced || writer?.fd?.valid() != false || readAttempted)
            throw IOException("Stage not closed and synced, or read already attempted")
        readAttempted = true
        val descriptor = broker.open(OsConstants.O_RDONLY or OsConstants.O_NOFOLLOW)
            ?: throw IOException("Missing readback descriptor")
        return ParcelFileDescriptor.AutoCloseInputStream(descriptor)
    }
}
