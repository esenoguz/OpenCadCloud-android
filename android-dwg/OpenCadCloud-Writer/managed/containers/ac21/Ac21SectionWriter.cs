using System;
using System.IO;
using System.Linq;
using System.Text;
using System.Collections.Generic;

internal static class Ac21SectionWriter
{
    public static byte[] Rewrite(byte[] source,byte[] pageMap,byte[] sectionMap,
        IReadOnlyDictionary<string,byte[]> changes)
    {
        var descriptors=Ac21Maps.ReadSections(sectionMap);
        var records=Ac21Maps.ReadPages(pageMap);
        var recordIds=records.Select(p=>p.Id).ToHashSet();
        long next=checked(records.Max(p=>Math.Abs(p.Id))+1);
        ulong seed=BitConverter.ToUInt64(Ac21HeaderPage.ReadLogical(source.AsSpan(128,1024).ToArray()),240);
        var pages=new Dictionary<long,byte[]>();var added=new List<Ac21Maps.Page>();
        var found=new HashSet<string>();
        var compressor=new ACadSharp.IO.DWG.DwgLZ77AC21Compressor();
        foreach(var descriptor in descriptors) {
            string name=Encoding.Unicode.GetString(descriptor.Name).TrimEnd('\0');
            if(!changes.TryGetValue(name,out var logical))continue;
            if(!found.Add(name))throw new InvalidDataException("Duplicate AC21 section name");
            ulong encryption=BitConverter.ToUInt64(descriptor.Header,16);
            ulong encoding=BitConverter.ToUInt64(descriptor.Header,48);
            ulong maximum=BitConverter.ToUInt64(descriptor.Header,8);
            if(encryption!=0 || encoding!=4 || maximum==0 || maximum>1024*1024)
                throw new InvalidDataException("Unqualified AC21 section encoding or page size");
            if(logical.Length==0)throw new InvalidDataException("Empty changed AC21 section");
            using var map=new MemoryStream();using var writer=new BinaryWriter(map);
            int offset=0,firstChanged=0;
            ulong originalLength=BitConverter.ToUInt64(descriptor.Header,0);
            if(name=="AcDb:AcDbObjects" && (ulong)logical.Length>=originalLength) {
                // Container overlays append records and preserve the original
                // prefix. Reuse its physical pages, not just its logical bytes.
                // The independent final page comparison still rejects any caller
                // that changed the prefix. A short final page can end mid-word.
                // Extending from that byte makes AutoCAD misread object CRCs even
                // though a sequential decoder verifies the logical bytes. Repack
                // from the first broken boundary, including older saved overlays.
                for(int i=0;i<descriptor.Pages.Length/56;i++) {
                    int at=i*56;
                    ulong start=BitConverter.ToUInt64(descriptor.Pages,at);
                    ulong size=BitConverter.ToUInt64(descriptor.Pages,at+24);
                    if(start<(ulong)offset)throw new InvalidDataException("AC21 preserved pages overlap");
                    if ((start & 7UL)!=0)throw new InvalidDataException("Unaligned AC21 object page origin");
                    if(start>originalLength || size>originalLength-start ||
                       (size & 7UL)!=0 || (start+size==originalLength && size<maximum)) {
                        if(start>(ulong)logical.Length)throw new InvalidDataException("AC21 preserved-page bounds");
                        offset=checked((int)start);break;
                    }
                    writer.Write(descriptor.Pages,at,56);
                    offset=checked((int)(start+size));firstChanged=i+1;
                }
            }
            int count=checked((int)(((long)logical.Length-offset+(long)maximum-1)/(long)maximum));
            for(int i=firstChanged;i<firstChanged+count;i++) {
                if(name=="AcDb:AcDbObjects" && (offset&7)!=0)
                    throw new InvalidDataException("Unaligned AC21 object page");
                int size=(int)Math.Min((long)maximum,logical.Length-(long)offset);
                var encoded=Ac21DataPage.Encode(logical.AsSpan(offset,size).ToArray(),seed,encoding,compressor);
                long id=i<descriptor.Pages.Length/56?BitConverter.ToInt64(descriptor.Pages,i*56+16):next++;
                if(id<=0 || !pages.TryAdd(id,encoded.Bytes))throw new InvalidDataException("Invalid AC21 changed-page ownership");
                if(!recordIds.Contains(id))added.Add(new(encoded.Bytes.Length,id));
                writer.Write((ulong)offset);writer.Write(encoded.LogicalSize);writer.Write(id);
                writer.Write(encoded.LogicalSize);writer.Write(encoded.StoredSize);
                writer.Write((ulong)encoded.Checksum);writer.Write(encoded.Crc);
                offset=checked(offset+size);
            }
            BitConverter.GetBytes((ulong)logical.Length).CopyTo(descriptor.Header,0);
            int index=Array.IndexOf(descriptors,descriptor);
            descriptors[index]=descriptor with {Pages=map.ToArray()};
        }
        if(changes.Keys.Any(k=>!found.Contains(k)))throw new InvalidDataException("Changed AC21 section absent from source");
        return Ac21MapRelocator.RebuildExisting(source,pageMap,Ac21Maps.WriteSections(descriptors),pages,added.ToArray());
    }
}
