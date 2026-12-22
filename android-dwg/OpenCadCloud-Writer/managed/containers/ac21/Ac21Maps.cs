using System;
using System.Collections.Generic;
using System.IO;

// Lossless AC1021 map codec. Retain unknown descriptor fields and raw UTF-16
// names; normalizing either would break preservation of producer metadata.
internal static class Ac21Maps
{
    internal sealed record Page(long Size, long Id);
    internal sealed record Section(byte[] Header, byte[] Name, byte[] Pages);

    public static Page[] ReadPages(byte[] bytes)
    {
        if(bytes.Length%16!=0)throw new InvalidDataException("AC21 page map alignment");
        var result=new Page[bytes.Length/16];
        using var reader=new BinaryReader(new MemoryStream(bytes,false));
        for(int i=0;i<result.Length;i++) {
            long size=reader.ReadInt64(),id=reader.ReadInt64();
            if(size<=0 || id==0 || id==long.MinValue)
                throw new InvalidDataException("Invalid AC21 page record");
            result[i]=new Page(size,id);
        }
        return result;
    }

    public static byte[] WritePages(IEnumerable<Page> pages)
    {
        using var stream=new MemoryStream();using var writer=new BinaryWriter(stream);
        foreach(var page in pages) {
            if(page.Size<=0 || page.Id==0 || page.Id==long.MinValue)
                throw new InvalidDataException("Invalid AC21 page record");
            writer.Write(page.Size);writer.Write(page.Id);
        }
        return stream.ToArray();
    }

    public static Section[] ReadSections(byte[] bytes)
    {
        var result=new List<Section>();int offset=0;
        while(offset<bytes.Length) {
            if(bytes.Length-offset<64)throw new InvalidDataException("Truncated AC21 descriptor");
            var header=bytes.AsSpan(offset,64).ToArray();offset+=64;
            ulong nameSize=System.Buffers.Binary.BinaryPrimitives.ReadUInt64LittleEndian(header.AsSpan(32));
            ulong pageCount=System.Buffers.Binary.BinaryPrimitives.ReadUInt64LittleEndian(header.AsSpan(56));
            if((nameSize&1)!=0 || nameSize>(ulong)(bytes.Length-offset) ||
                pageCount>(ulong)(bytes.Length-offset-(long)nameSize)/56)
                throw new InvalidDataException("Invalid AC21 descriptor bounds");
            int n=checked((int)nameSize),p=checked((int)(pageCount*56));
            var name=bytes.AsSpan(offset,n).ToArray();offset+=n;
            var pages=bytes.AsSpan(offset,p).ToArray();offset+=p;
            result.Add(new Section(header,name,pages));
        }
        return result.ToArray();
    }

    public static byte[] WriteSections(IEnumerable<Section> sections)
    {
        using var stream=new MemoryStream();
        foreach(var section in sections) {
            if(section.Header.Length!=64 || (section.Name.Length&1)!=0 || section.Pages.Length%56!=0)
                throw new InvalidDataException("Invalid AC21 descriptor shape");
            var header=(byte[])section.Header.Clone();
            System.Buffers.Binary.BinaryPrimitives.WriteUInt64LittleEndian(header.AsSpan(32),(ulong)section.Name.Length);
            System.Buffers.Binary.BinaryPrimitives.WriteUInt64LittleEndian(header.AsSpan(56),(ulong)(section.Pages.Length/56));
            stream.Write(header);stream.Write(section.Name);stream.Write(section.Pages);
        }
        return stream.ToArray();
    }
}
