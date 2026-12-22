using System;
using System.IO;
using System.Linq;
using System.Collections.Generic;
using ACadSharp.IO;
using ACadSharp.IO.DWG;

internal static class Ac21Container
{
    public static byte[] Rewrite(byte[] source,IReadOnlyDictionary<string,byte[]> changes)
    {
        using var input=new MemoryStream(source,false);
        using var reader=new DwgReader(input);
        var header=reader.readFileHeader() as DwgFileHeaderAC21
            ?? throw new InvalidDataException("Expected AC1021 source");
        if(header.SecurityType!=0 || header.VbaProjectAddr!=0 ||
            header.Descriptors.Keys.Any(n=>n.Contains("Signature")||n.Contains("VBA")))
            throw new InvalidDataException("Secured, signed or VBA AC1021 source");
        var m=header.CompressedMetadata;
        using var pagesInput=new MemoryStream(source,false);
        var pages=reader.getPageBuffer(m.PagesMapOffset,m.PagesMapSizeCompressed,
            m.PagesMapSizeUncompressed,m.PagesMapCorrectionFactor,239,pagesInput);
        var sections=reader.getPageBuffer((ulong)header.Records[(int)m.SectionsMapId].Seeker,
            m.SectionsMapSizeCompressed,m.SectionsMapSizeUncompressed,m.SectionsMapCorrectionFactor,239,pagesInput);
        byte[] result=Ac21SectionWriter.Rewrite(source,pages,sections,changes);
        using var output=new MemoryStream(result,false);using var check=new DwgReader(output);
        var after=check.readFileHeader() as DwgFileHeaderAC21
            ?? throw new InvalidDataException("AC1021 output version changed");
        if(!header.Descriptors.Keys.OrderBy(n=>n).SequenceEqual(after.Descriptors.Keys.OrderBy(n=>n)))
            throw new InvalidDataException("AC1021 section set changed");
        foreach(var name in header.Descriptors.Keys) {
            byte[] expected;
            if(changes.TryGetValue(name,out var changed))expected=changed;
            else {
                using var section=reader.getSectionBuffer21(header,name);
                expected=new byte[checked((int)header.Descriptors[name].CompressedSize)];section.ReadExactly(expected);
            }
            if(after.Descriptors[name].CompressedSize!=(ulong)expected.Length)
                throw new InvalidDataException("AC1021 logical section length changed: "+name);
            Ac21SectionVerifier.Verify(output,after,name,expected);
        }
        return result;
    }
}
