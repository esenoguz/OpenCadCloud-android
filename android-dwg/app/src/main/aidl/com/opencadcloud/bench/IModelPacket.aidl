package com.opencadcloud.bench;
import android.os.ParcelFileDescriptor;

// One job, one verified DWG hash. Zero bytes requests a sealed read descriptor.
interface IModelPacket {
    ParcelFileDescriptor open(String hash, int bytes);
}
