using System;

internal static class Ac21SystemPage
{
    internal sealed record Encoded(byte[] Bytes, ulong StoredSize, ulong LogicalSize,
        ulong RepeatCount, ulong StoredCrc, ulong LogicalCrc);

    // Fixed-layout page maps use raw storage. Section maps use match compression;
    // unaligned lengths always need an explicit LZ77 stream for AutoCAD.
    public static Encoded Encode(byte[] logical,ulong fileSeed, bool literalStream=false, bool matchStream=false)
    {
        ArgumentNullException.ThrowIfNull(logical);
        if(logical.Length==0)throw new ArgumentException("Empty AC21 system page");
        byte[] stored=logical;
        // AutoCAD rejects a raw system page with a non-aligned logical length;
        // keep an explicit LZ77 stream for that case.
        if(literalStream || matchStream || (logical.Length&7)!=0) {
            using var stream=new System.IO.MemoryStream();
            var compressor=new ACadSharp.IO.DWG.DwgLZ77AC21Compressor();
            if(matchStream)compressor.CompressMatches(logical,0,logical.Length,stream);
            else compressor.Compress(logical,0,logical.Length,stream);
            if(stream.Length<logical.Length || literalStream || (logical.Length&7)!=0)stored=stream.ToArray();
        }
        int aligned=checked((stored.Length+7)&~7);
        int minimumBlocks=checked((aligned*2+238)/239);
        int pageSize=Math.Max(1024,checked((minimumBlocks*255+31)&~31));
        // Match read_system_page's exclusive DBG_MAX_COUNT bound in both readers.
        if(pageSize>=1024*1024)
            throw new NotSupportedException("AC21 metadata exceeds the qualified reader page bound");
        int capacity=checked(pageSize/255*239);
        int repeats=capacity/aligned;
        if(repeats<2)throw new InvalidOperationException("AC21 system-page repetition");
        var repeated=new byte[checked(aligned*repeats)];
        for(int i=0;i<repeats;i++)stored.CopyTo(repeated,i*aligned);
        int blocks=checked((repeated.Length+238)/239);
        byte[] encoded=Ac21ReedSolomon.EncodeMetadata(repeated,blocks);
        if(encoded.Length>pageSize)throw new InvalidOperationException("AC21 system-page capacity");
        Array.Resize(ref encoded,pageSize);
        ulong crc=Ac21Crc64.SystemPage(logical,fileSeed);
        return new Encoded(encoded,(ulong)stored.Length,(ulong)logical.Length,
            (ulong)repeats,Ac21Crc64.SystemPage(stored,fileSeed),crc);
    }
}
