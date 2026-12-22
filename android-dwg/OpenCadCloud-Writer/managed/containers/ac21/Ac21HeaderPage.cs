using System;
using System.IO;
using ACadSharp.IO.DWG;

internal static class Ac21HeaderPage
{
    public static byte[] ReadLogical(byte[] page)
    {
        if(page.Length!=1024)throw new InvalidDataException("AC21 header page size");
        var decoded=Decode(page);int size=BitConverter.ToInt32(decoded,24);
        if(size==0 || size==int.MinValue || Math.Abs(size)>685)
            throw new InvalidDataException("AC21 header payload bounds");
        var logical=new byte[272];
        if(size<0) {
            if(size!=-272)throw new InvalidDataException("AC21 raw header size");
            decoded.AsSpan(32,272).CopyTo(logical);
        } else new DwgLZ77AC21Decompressor().Decompress(decoded,32,(uint)size,logical);
        ulong expected=BitConverter.ToUInt64(logical,264);
        Array.Clear(logical,264,8);
        if(Ac21Crc64.Calculate(logical,Ac21Crc64.Seed2(0,272))!=expected)
            throw new InvalidDataException("AC21 logical header CRC");
        BitConverter.GetBytes(expected).CopyTo(logical,264);
        return logical;
    }

    // Retain source checking sequence, encoded seed and check data: they depend
    // on the original random/CRC seed, not on section addresses. Reuse requires
    // both seeds to remain unchanged. Padding still needs AutoCAD qualification.
    public static byte[] Rewrite(byte[] sourcePage,byte[] logical)
    {
        var before=ReadLogical(sourcePage);
        if(logical.Length!=272 || !logical.AsSpan(240,24).SequenceEqual(before.AsSpan(240,24)))
            throw new InvalidDataException("AC21 header seed changes unsupported");
        logical=(byte[])logical.Clone();Array.Clear(logical,264,8);
        BitConverter.GetBytes(Ac21Crc64.Calculate(logical,Ac21Crc64.Seed2(0,272))).CopyTo(logical,264);
        var decoded=Decode(sourcePage);
        BitConverter.GetBytes(Ac21Crc64.Calculate(logical,Ac21Crc64.Seed2(0,272))).CopyTo(decoded,16);
        BitConverter.GetBytes(-272L).CopyTo(decoded,24);
        logical.CopyTo(decoded,32);
        decoded.AsSpan(0,304).CopyTo(decoded.AsSpan(304,304));
        var result=(byte[])sourcePage.Clone();
        Ac21ReedSolomon.EncodeMetadata(decoded,3).CopyTo(result,0);
        return result;
    }
    static byte[] Decode(byte[] page)
    {
        var decoded=new byte[717];
        for(int block=0;block<3;block++)for(int i=0;i<239;i++)decoded[block*239+i]=page[i*3+block];
        return decoded;
    }
}
