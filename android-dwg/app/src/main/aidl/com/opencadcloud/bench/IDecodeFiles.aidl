package com.opencadcloud.bench;
import android.os.ParcelFileDescriptor;
interface IDecodeFiles {
    ParcelFileDescriptor open(String path, int flags);
    ParcelFileDescriptor temporary();
    long size(String path);
    int alter(String source, String destination);
    long[] memory();
}
