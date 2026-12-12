using System;
using System.IO;
using ACadSharp.IO.DWG;

internal static class Ac21SectionVerifier
{
    public static void Verify(Stream input,DwgFileHeaderAC21 header,string name,ReadOnlySpan<byte> expected)
        => Transfer(input,header,name,expected,Span<byte>.Empty,true);

    public static byte[] Read(Stream input,DwgFileHeaderAC21 header,string name)
    {
        var result=new byte[checked((int)header.Descriptors[name].CompressedSize)];
        Transfer(input,header,name,ReadOnlySpan<byte>.Empty,result,false);
        return result;
    }

    static void Transfer(Stream input,DwgFileHeaderAC21 header,string name,
        ReadOnlySpan<byte> expected,Span<byte> destination,bool compare)
    {
        int length=compare?expected.Length:destination.Length;
        var section=header.Descriptors[name];
        // Match the established container gate: value 1 denotes encryption.
        // Clear FileDepList sections can retain producer value 2; preserve it.
        if(section.CompressedSize!=(ulong)length || header.SecurityType!=0 || section.Encrypted==1)
            throw new InvalidDataException("AC21 section length/security mismatch: "+name);
        ulong cursor=0;
        foreach(var page in section.LocalSections) {
            if(page.Offset<cursor || page.Offset>(ulong)length)
                throw new InvalidDataException("AC21 page order/bounds");
            if(compare && expected.Slice(checked((int)cursor),checked((int)(page.Offset-cursor))).IndexOfAnyExcept((byte)0)>=0)
                throw new InvalidDataException("AC21 nonzero sparse gap");
            int n=checked((int)Math.Min(page.DecompressedSize,(ulong)length-page.Offset));
            var wanted=compare?expected.Slice(checked((int)page.Offset),n):ReadOnlySpan<byte>.Empty;
            if(page.IsEmpty) {
                if(compare && wanted.IndexOfAnyExcept((byte)0)>=0)throw new InvalidDataException("AC21 empty page differs");
            } else {
                var record=header.Records[page.PageNumber];
                long start=checked(record.Seeker+1152L);
                if(page.DecompressedSize>1024*1024 || page.CompressedSize>2*1024*1024 ||
                    record.Size>4*1024*1024 || start<1152 || record.Size<0 || start>input.Length-record.Size)
                    throw new InvalidDataException("AC21 verification page bounds");
                input.Position=start;var physical=new byte[checked((int)record.Size)];input.ReadExactly(physical);
                var stored=new byte[checked((int)page.CompressedSize)];
                if(section.Encoding==4) {
                    int blocks=checked((int)((((page.CompressedSize+7)&~7UL)+250)/251));
                    if(checked(blocks*255)>physical.Length)throw new InvalidDataException("AC21 RS page truncated");
                    for(int i=0;i<stored.Length;i++)stored[i]=physical[(i%251)*blocks+i/251];
                } else if(section.Encoding==1) {
                    if(stored.Length>physical.Length)throw new InvalidDataException("AC21 raw page truncated");
                    physical.AsSpan(0,stored.Length).CopyTo(stored);
                } else throw new InvalidDataException("AC21 unknown page encoding");
                byte[] logical;
                if(page.CompressedSize==page.DecompressedSize)logical=stored;
                else {
                    logical=new byte[checked((int)page.DecompressedSize)];
                    new DwgLZ77AC21Decompressor().Decompress(stored,0,(uint)stored.Length,logical);
                }
                if(compare) {
                    if(!wanted.SequenceEqual(logical.AsSpan(0,n)))throw new InvalidDataException("AC21 section bytes differ: "+name);
                } else logical.AsSpan(0,n).CopyTo(destination.Slice(checked((int)page.Offset),n));
            }
            cursor=page.Offset+(ulong)n;
            if(cursor==(ulong)length)break;
        }
        if(cursor!=(ulong)length)throw new InvalidDataException("AC21 section coverage incomplete: "+name);
    }
}
