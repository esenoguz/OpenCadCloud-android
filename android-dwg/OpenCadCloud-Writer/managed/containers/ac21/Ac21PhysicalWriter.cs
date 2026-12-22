using System;
using System.Collections.Generic;
using System.IO;

// Physical page assembly only: no CAD object serialization. The input header,
// unchanged encoded pages and producer trailer remain opaque bytes.
internal static class Ac21PhysicalWriter
{
    const int HeaderSize=0x480;

    public static void Write(string input, string output, Ac21Maps.Page[] pages,
        IReadOnlyDictionary<long,byte[]> replacements)
    {
        if(string.Equals(Path.GetFullPath(input),Path.GetFullPath(output),StringComparison.OrdinalIgnoreCase))
            throw new InvalidDataException("AC21 assembly requires a separate output");
        using var source=File.OpenRead(input);
        Span<byte> signature=stackalloc byte[6];source.ReadExactly(signature);
        if(!signature.SequenceEqual("AC1021"u8) || source.Length<HeaderSize)
            throw new InvalidDataException("Not an AC1021 container");
        long end=HeaderSize;var ids=new HashSet<long>();
        foreach(var page in pages) {
            if(page.Id==0 || page.Id==long.MinValue || page.Size<=0 || !ids.Add(Math.Abs(page.Id)))
                throw new InvalidDataException("Invalid or duplicate AC21 page");
            end=checked(end+page.Size);
            if(end>source.Length)throw new InvalidDataException("AC21 page outside source");
            if(replacements.TryGetValue(page.Id,out var bytes) && bytes.LongLength!=page.Size)
                throw new InvalidDataException("Relocated AC21 pages require rebuilt maps");
        }
        foreach(var id in replacements.Keys)
            if(!ids.Contains(Math.Abs(id)))throw new InvalidDataException("Replacement page not found");
        using var destination=new FileStream(output,FileMode.CreateNew,FileAccess.Write,FileShare.None);
        byte[] buffer=new byte[64*1024];source.Position=0;
        Copy(source,destination,HeaderSize,buffer);
        foreach(var page in pages) {
            if(replacements.TryGetValue(page.Id,out var bytes)) {
                destination.Write(bytes);source.Position+=page.Size;
            } else Copy(source,destination,page.Size,buffer);
        }
        Copy(source,destination,source.Length-source.Position,buffer);
        destination.Flush(true);
    }

    static void Copy(Stream source,Stream destination,long count,byte[] buffer)
    {
        while(count>0) {
            int n=(int)Math.Min(count,buffer.Length);
            source.ReadExactly(buffer.AsSpan(0,n));destination.Write(buffer,0,n);count-=n;
        }
    }
}
