using System;
using System.IO;
using System.Collections.Generic;

// Private transport, never a DWG file and never a candidate for source commit.
internal static class Ac21Donor
{
    public static bool IsEnvelope(Stream input)
    {
        long position=input.Position;Span<byte> magic=stackalloc byte[8];
        int n=input.Read(magic);input.Position=position;
        return n==8 && magic.SequenceEqual("CGD21\0\0\0"u8);
    }
    public static Dictionary<string,byte[]> Read(Stream input)
    {
        if(!IsEnvelope(input))throw new InvalidDataException("Invalid AC21 donor signature");
        using var reader=new BinaryReader(input,System.Text.Encoding.UTF8,true);
        reader.ReadBytes(8);var result=new Dictionary<string,byte[]>();
        foreach(var name in new[]{"AcDb:AcDbObjects","AcDb:Handles"}) {
            ulong size=reader.ReadUInt64();
            if(size==0 || size>256UL*1024*1024 || size>(ulong)(input.Length-input.Position))
                throw new InvalidDataException("Invalid AC21 donor section length");
            var bytes=new byte[checked((int)size)];input.ReadExactly(bytes);result.Add(name,bytes);
        }
        if(input.Position!=input.Length)throw new InvalidDataException("Trailing AC21 donor data");
        return result;
    }
}
