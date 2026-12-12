package com.opencadcloud.independent

import android.os.ParcelFileDescriptor
import android.system.OsConstants
import java.io.IOException
import java.io.InputStream

/** Reopenable read-only capability bound by the broker to one job snapshot. */
class DescriptorAnnotationSource(broker: Broker?) : AnnotationTransaction.Source {
    fun interface Broker {
        @Throws(IOException::class)
        fun open(flags: Int): ParcelFileDescriptor?
    }
    private val broker = requireNotNull(broker) { "Missing source broker" }

    @Throws(IOException::class)
    override fun open(): InputStream {
        val descriptor = broker.open(OsConstants.O_RDONLY or OsConstants.O_NOFOLLOW)
            ?: throw IOException("Missing source descriptor")
        return ParcelFileDescriptor.AutoCloseInputStream(descriptor)
    }
}
