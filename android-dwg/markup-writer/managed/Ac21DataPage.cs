using System;
using System.IO;

internal static class Ac21DataPage
{
    internal sealed record Encoded(byte[] Bytes,ulong StoredSize,ulong LogicalSize,uint Checksum,ulong Crc);
    public static uint Checksum(ReadOnlySpan<byte> data,ulong seed)
    {
        seed=unchecked((seed+(uint)data.Length)*0x343fd+0x269ec3);
        uint a=(uint)seed&65535,b=(uint)(seed>>16)&65535;
        while(!data.IsEmpty) {
            int n=Math.Min(data.Length,0x15b0);var chunk=data[..n];
            while(chunk.Length>=8) {Add(chunk[..8],ref a,ref b);chunk=chunk[8..];}
            Add(chunk,ref a,ref b);a%=0xfff1;b%=0xfff1;data=data[n..];
        }
        return (b<<16)|(a&65535);
    }
    static void Add(ReadOnlySpan<byte> data,ref uint a,ref uint b)
    {
        int n=data.Length;
        if(n==4||n==8) {int half=n/2;Add(data[half..],ref a,ref b);Add(data[..half],ref a,ref b);}
        else if(n>2) {int split=n>4?4:2;Add(data[..split],ref a,ref b);Add(data[split..],ref a,ref b);}
        else foreach(byte v in data){a=unchecked(a+v);b=unchecked(b+a);}
    }
    public static Encoded Encode(byte[] logical,ulong seed,ulong encoding,
        ACadSharp.IO.DWG.DwgLZ77AC21Compressor compressor=null)
    {
        if(logical.Length==0)throw new InvalidDataException("Empty AC21 data page");
        if(encoding!=4)throw new InvalidDataException("Only qualified AC21 interleaved data encoding can be rewritten");
        byte[] stored=logical;
        {
            using var stream=new MemoryStream();
            (compressor??new ACadSharp.IO.DWG.DwgLZ77AC21Compressor()).CompressMatches(logical,0,logical.Length,stream);
            // Equal stored/logical lengths signal an uncompressed page. An
            // unaligned page must use a compressed stream, so an equal-length
            // match stream would be decoded as raw bytes. Use literal encoding
            // for that ambiguous case; its length includes explicit framing.
            if(stream.Length==logical.Length && (logical.Length&7)!=0) {
                stream.SetLength(0);
                (compressor??new ACadSharp.IO.DWG.DwgLZ77AC21Compressor()).Compress(logical,0,logical.Length,stream);
                if(stream.Length==logical.Length)throw new InvalidDataException("Ambiguous AC21 compressed page length");
            }
            if(stream.Length<logical.Length || (logical.Length&7)!=0)stored=stream.ToArray();
        }
        int aligned=checked((stored.Length+7)&~7);
        int blocks=checked((aligned+250)/251);
        var input=new byte[checked(blocks*251)];stored.CopyTo(input,0);
        byte[] bytes=Ac21ReedSolomon.EncodeData(input,blocks);
        Array.Resize(ref bytes,checked((bytes.Length+31)&~31));
        return new(bytes,(ulong)stored.Length,(ulong)logical.Length,Checksum(logical,seed),Ac21Crc64.SystemPage(stored,seed));
    }
}
