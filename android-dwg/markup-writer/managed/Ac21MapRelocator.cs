using System;
using System.IO;
using System.Linq;
using System.Collections.Generic;

// Append rebuilt system maps without reserializing any original CAD page.
internal static class Ac21MapRelocator
{
    public static byte[] RebuildExisting(byte[] source,byte[] pageMap,byte[] sectionMap,
        IReadOnlyDictionary<long,byte[]> replacements=null, Ac21Maps.Page[] added=null)
    {
        var originalHeader=source.AsSpan(128,1024).ToArray();
        var metadata=Ac21HeaderPage.ReadLogical(originalHeader);
        ulong Get(int i)=>BitConverter.ToUInt64(metadata,i);
        void Set(int i,ulong v)=>BitConverter.GetBytes(v).CopyTo(metadata,i);
        long map1=checked((long)Get(64)),map2=checked((long)Get(48));
        long section1=checked((long)Get(192)),section2=checked((long)Get(184));
        var ids=new HashSet<long>{map1,map2,section1,section2};
        if(ids.Count!=4)throw new InvalidDataException("AC21 duplicate system IDs");
        var original=Ac21Maps.ReadPages(pageMap);
        replacements ??=new Dictionary<long,byte[]>();added ??=Array.Empty<Ac21Maps.Page>();
        var originalIds=original.Select(p=>p.Id).ToHashSet();
        foreach(var p in added)
            if(p.Id<=0 || !originalIds.Add(p.Id) || !replacements.TryGetValue(p.Id,out var payload) || payload.LongLength!=p.Size)
                throw new InvalidDataException("Invalid added AC21 data page");
        foreach(var p in replacements)
            if(!originalIds.Contains(p.Key) || ids.Contains(p.Key) || p.Value.Length==0 || p.Value.Length%32!=0)
                throw new InvalidDataException("Invalid AC21 data page replacement");
        // The large section map exceeds readers' 1 MiB system-page bound
        // if stored as repeated literals. Compress it without changing any byte.
        // Page maps stay fixed-size to avoid circular layout dependencies.
        var sections=Ac21SystemPage.Encode(sectionMap,Get(240),matchStream:true);
        var shape=Ac21SystemPage.Encode(new byte[checked((original.Length+added.Length)*16)],Get(240));
        var records=original.Concat(added).Select(p=>p with {Size=p.Id==map1||p.Id==map2
            ?shape.Bytes.Length:p.Id==section1||p.Id==section2?sections.Bytes.Length:
                replacements.TryGetValue(p.Id,out var payload)?payload.Length:p.Size}).ToArray();
        var offsets=new Dictionary<long,ulong>();ulong position=0;
        foreach(var p in records) {if(!offsets.TryAdd(p.Id,position))throw new InvalidDataException("AC21 duplicate page ID");position=checked(position+(ulong)p.Size);}
        foreach(var id in ids)if(!offsets.ContainsKey(id))throw new InvalidDataException("AC21 missing system page");
        var maps=Ac21SystemPage.Encode(Ac21Maps.WritePages(records),Get(240));
        if(maps.Bytes.Length!=shape.Bytes.Length)throw new InvalidDataException("AC21 map layout instability");
        Set(8,position+1152+1024);Set(72,position);
        Set(96,(ulong)records.Length);Set(104,(ulong)records.Max(p=>Math.Abs(p.Id)));
        Set(16,maps.StoredCrc);Set(24,maps.RepeatCount);
        Set(40,offsets[map2]);Set(56,offsets[map1]);
        Set(80,maps.StoredSize);Set(88,maps.LogicalSize);Set(128,maps.LogicalCrc);
        Set(168,sections.LogicalCrc);Set(176,sections.StoredSize);Set(200,sections.LogicalSize);
        Set(208,sections.StoredCrc);Set(216,sections.RepeatCount);
        byte[] header=Ac21HeaderPage.Rewrite(originalHeader,metadata);
        using var output=new MemoryStream(checked((int)Get(8)));output.Write(source,0,1152);
        long sourcePosition=1152;
        foreach(var p in original) {
            if(sourcePosition+p.Size>source.LongLength)throw new InvalidDataException("AC21 source page bounds");
            if(p.Id==map1||p.Id==map2)output.Write(maps.Bytes);
            else if(p.Id==section1||p.Id==section2)output.Write(sections.Bytes);
            else if(replacements.TryGetValue(p.Id,out var payload))output.Write(payload);
            else output.Write(source,checked((int)sourcePosition),checked((int)p.Size));
            sourcePosition=checked(sourcePosition+p.Size);
        }
        foreach(var p in added)output.Write(replacements[p.Id]);
        output.Write(header);output.Position=128;output.Write(header);
        if(output.Length!=(long)Get(8))throw new InvalidDataException("AC21 file size mismatch");
        if(output.Capacity!=output.Length)throw new InvalidDataException("AC21 assembly capacity mismatch");
        var result=output.GetBuffer();
        // These preamble fields are absolute physical addresses, independent
        // of the section/page maps. Preserve their offset inside unchanged pages.
        foreach(int field in new[]{13,32,36,44}) {
            uint address=BitConverter.ToUInt32(source,field);
            if(address==0)continue;
            long old=1152;bool found=false;
            foreach(var p in original) {
                if(address>=old && address<old+p.Size) {
                    if(replacements.ContainsKey(p.Id)||ids.Contains(p.Id))
                        throw new InvalidDataException("AC21 absolute pointer targets rewritten page");
                    ulong relocated=checked(1152+offsets[p.Id]+(ulong)(address-old));
                    BitConverter.GetBytes(checked((uint)relocated)).CopyTo(result,field);found=true;break;
                }
                old=checked(old+p.Size);
            }
            if(!found)throw new InvalidDataException("AC21 absolute pointer outside source pages");
        }
        return result;
    }
    public static byte[] Rebuild(byte[] source,byte[] pageMap,byte[] sectionMap,bool literalStream=false)
    {
        var headerPage=source.AsSpan(128,1024).ToArray();
        var metadata=Ac21HeaderPage.ReadLogical(headerPage);
        ulong Get(int offset)=>BitConverter.ToUInt64(metadata,offset);
        void Set(int offset,ulong value)=>BitConverter.GetBytes(value).CopyTo(metadata,offset);
        var records=Ac21Maps.ReadPages(pageMap).ToList();
        long end=checked(1152+records.Sum(p=>p.Size));
        if(end!=(long)Get(72)+1152 || end+1024!=source.LongLength)
            throw new InvalidDataException("AC21 source page extent differs from backup header");
        if(!source.AsSpan(128,1024).SequenceEqual(source.AsSpan((int)end,1024)))
            throw new InvalidDataException("AC21 redundant header differs");
        long max=records.Max(p=>Math.Abs(p.Id));
        var sections=Ac21SystemPage.Encode(sectionMap,Get(240),literalStream);
        long section1=max+1,section2=max+2,map1=max+3,map2=max+4;
        records.Add(new(sections.Bytes.Length,section1));records.Add(new(sections.Bytes.Length,section2));
        // Map length depends only on record count, so determine its final page
        // capacity before encoding addresses and sizes into either copy.
        var shape=Ac21SystemPage.Encode(new byte[checked((records.Count+2)*16)],Get(240),literalStream);
        records.Add(new(shape.Bytes.Length,map1));records.Add(new(shape.Bytes.Length,map2));
        var maps=Ac21SystemPage.Encode(Ac21Maps.WritePages(records),Get(240),literalStream);
        if(maps.Bytes.Length!=shape.Bytes.Length)throw new InvalidDataException("AC21 map layout instability");
        ulong sectionsOffset=checked((ulong)end-1152);
        ulong mapsOffset=sectionsOffset+(ulong)sections.Bytes.Length*2;
        ulong backupOffset=mapsOffset+(ulong)maps.Bytes.Length*2;
        Set(8,backupOffset+1152+1024);
        Set(16,maps.StoredCrc);Set(24,maps.RepeatCount);
        Set(40,mapsOffset+(ulong)maps.Bytes.Length);Set(48,(ulong)map2);
        Set(56,mapsOffset);Set(64,(ulong)map1);Set(72,backupOffset);
        Set(80,maps.StoredSize);Set(88,maps.LogicalSize);
        Set(96,(ulong)records.Count);Set(104,(ulong)map2);Set(128,maps.LogicalCrc);
        Set(168,sections.LogicalCrc);Set(176,sections.StoredSize);
        Set(184,(ulong)section2);Set(192,(ulong)section1);Set(200,sections.LogicalSize);
        Set(208,sections.StoredCrc);Set(216,sections.RepeatCount);
        byte[] updated=Ac21HeaderPage.Rewrite(headerPage,metadata);
        using var output=new MemoryStream(checked((int)Get(8)));
        output.Write(source,0,checked((int)end));
        output.Write(sections.Bytes);output.Write(sections.Bytes);
        output.Write(maps.Bytes);output.Write(maps.Bytes);output.Write(updated);
        output.Position=128;output.Write(updated);
        if(output.Length!=(long)Get(8))throw new InvalidDataException("AC21 file size mismatch");
        return output.ToArray();
    }
}
