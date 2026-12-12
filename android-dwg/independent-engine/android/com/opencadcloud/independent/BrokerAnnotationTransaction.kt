package com.opencadcloud.independent

import android.os.RemoteException
import com.opencadcloud.bench.IDecodeFiles
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean

/** Paths stay at the existing AIDL broker; final publication remains controller-owned. */
object BrokerAnnotationTransaction {
    @JvmStatic
    @Throws(IOException::class)
    fun execute(broker: IDecodeFiles?, sourcePath: String?, outputPath: String?, expectedSize: Long,
                expectedHash: ByteArray?, operation: AnnotationTransaction.Operation?,
                cancellation: AtomicBoolean?): AnnotationOutput.Receipt {
        require(broker != null && sourcePath != null && outputPath != null && sourcePath != outputPath) {
            "Invalid broker transaction binding"
        }
        val source = DescriptorAnnotationSource { flags ->
            try {
                if (broker.size(sourcePath) != expectedSize) throw IOException("Broker source size changed")
                broker.open(sourcePath, flags)
            } catch (disconnected: RemoteException) {
                throw IOException("Source broker disconnected", disconnected)
            }
        }
        val output = DescriptorAnnotationStage { flags ->
            try { broker.open(outputPath, flags) }
            catch (disconnected: RemoteException) { throw IOException("Output broker disconnected", disconnected) }
        }
        return AnnotationTransaction.execute(source, expectedSize, expectedHash, operation, output, cancellation)
    }
}
