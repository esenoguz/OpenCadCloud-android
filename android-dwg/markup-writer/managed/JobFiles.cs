using System;
using System.IO;
using System.Runtime.InteropServices;
using Microsoft.Win32.SafeHandles;

// The isolated Android UID receives only per-job FDs from the application's broker.
internal static class JobFiles
{
    [DllImport("cgwriterio",EntryPoint="cg_markup_fingerprint")]
    static extern int Hash([MarshalAs(UnmanagedType.LPUTF8Str)] string path,[Out] byte[] result);
    internal static (string Hash,long Length) Fingerprint(string path) {
        var result=new byte[40];
        if(Hash(path,result)!=0)throw new IOException("Writer source fingerprint failed");
        long size=System.Buffers.Binary.BinaryPrimitives.ReadInt64LittleEndian(result);
        if(size<6 || size>128L*1024*1024)throw new InvalidDataException("Source file size limit");
        return (Convert.ToHexString(result.AsSpan(8,32)),size);
    }
    [DllImport("cgwriterio",EntryPoint="cg_markup_open")]
    static extern int Open([MarshalAs(UnmanagedType.LPUTF8Str)] string path,int flags);
    internal static FileStream Read(string path) => Stream(path,0,FileAccess.Read);
    internal static FileStream Create(string path) => Stream(path,0xC2,FileAccess.ReadWrite);
    static FileStream Stream(string path,int flags,FileAccess access) {
        int fd=Open(path,flags);
        if(fd<0)throw new IOException("Writer capability denied: "+Path.GetFileName(path));
        return new FileStream(new SafeFileHandle((IntPtr)fd,true),access);
    }
    internal static string Text(string path) {using var r=new StreamReader(Read(path));return r.ReadToEnd();}
}
