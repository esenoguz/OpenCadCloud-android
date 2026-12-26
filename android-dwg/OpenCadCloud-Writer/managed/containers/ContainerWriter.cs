using System;
using System.IO;
using System.Linq;
using System.Reflection;
using System.Text;
using System.Text.Json;
using System.Security.Cryptography;
using System.Collections.Generic;
using ACadSharp;
using ACadSharp.IO;
using ACadSharp.IO.DWG;
using ACadSharp.IO.DWG.DwgStreamWriters;
using ACadSharp.IO.DWG.DwgStreamReaders;
using ACadSharp.Header;

// Container-only experiment: no CAD object is converted into another object model.
// Every logical section is carried byte-for-byte, including unknown classes/data.
internal static partial class ContainerWriter
{
    sealed record ObjectPrefixProof(string Input, int Length, DwgFileHeaderAC21 Header);

    static ObjectPrefixProof ReleaseObjectPrefix(string input, DwgFileHeaderAC21 header,
        Dictionary<string,byte[]> original, Dictionary<string,byte[]> expected)
    {
        const string name="AcDb:AcDbObjects";
        var bytes=original[name];
        if(!expected[name].AsSpan().StartsWith(bytes))
            throw new InvalidDataException("Original object prefix changed before packaging");
        var proof=new ObjectPrefixProof(input,bytes.Length,header);
        original[name]=Array.Empty<byte>();
        return proof;
    }

    static bool VerifyObjectPrefix(ObjectPrefixProof proof, byte[] objects)
    {
        if(objects.Length<proof.Length)return false;
        using var input=JobFiles.Read(proof.Input);
        Ac21SectionVerifier.Verify(input,proof.Header,"AcDb:AcDbObjects",objects.AsSpan(0,proof.Length));
        return true;
    }
    sealed record BlockChange(ulong[] Handles, bool Created, bool Existing, ulong Control, ulong[] DrawingAdded, ulong ModelAdded, ulong DrawingBlock) {
        public ulong RetiredDimension { get; init; }
        public ulong[] UnusedDimensions { get; init; } = Array.Empty<ulong>();
        public bool Changed(int operation)=>Created || (Existing && operation==2) ||
            (operation is 3 or 4 && DrawingBlock!=0) || RetiredDimension!=0;
        // A native AC1015 standalone text operation addresses two model records directly.
        public ulong TextPair(int operation,ulong target) =>
            (operation is 1 or 2) && !Created && !Existing ? target : 0;
        public ulong[] Removed(int operation,ulong target) {
            if(RetiredDimension!=0 || UnusedDimensions.Length!=0) {
                var headers=UnusedDimensions.AsEnumerable();
                if(RetiredDimension!=0)headers=headers.Append(RetiredDimension);
                var records=headers.SelectMany(h=>Enumerable.Range(0,7).Select(i=>checked(h+(ulong)i)));
                return (operation==5 ? records.Append(target) : records).ToArray();
            }
            if(operation==5)return new[]{target};
            if(operation!=2)return Array.Empty<ulong>();
            return Existing?Handles.Concat(new[]{target,target+1}).ToArray():new[]{target,target+1};
        }
        public int Added(int operation)=>(operation>=3?DrawingAdded.Length:operation==0?2:0)+(Created?4:0);
    }
    static void CheckControl(string donorPath,string kind,ulong added,ulong removed,ulong[] batch=null,
        ulong[] unused=null) {
        using var before=JsonDocument.Parse(JobFiles.Text(donorPath+".before-"+kind+".json"));
        using var after=JsonDocument.Parse(JobFiles.Text(donorPath+".after-"+kind+".json"));
        var excluded=new[]{"size","bitsize","address","hdlpos","index","entries","num_entries"};
        var a=before.RootElement.EnumerateObject().Where(p=>!excluded.Contains(p.Name)).ToDictionary(p=>p.Name,p=>p.Value);
        var b=after.RootElement.EnumerateObject().Where(p=>!excluded.Contains(p.Name)).ToDictionary(p=>p.Name,p=>p.Value);
        if(a.Count!=b.Count || a.Any(p=>!b.TryGetValue(p.Key,out var v)||!JsonElement.DeepEquals(p.Value,v)))
            throw new InvalidDataException(kind+" control properties changed");
        static ulong Ref(JsonElement e)=>e.EnumerateArray().Last().GetUInt64();
        static JsonElement[] Entries(JsonElement e) {
            if(e.TryGetProperty("entries",out var refs))return refs.EnumerateArray().ToArray();
            // LibreDWG omits both zero-length vectors and their zero count.
            if(!e.TryGetProperty("num_entries",out var count) || count.GetUInt32()==0)return Array.Empty<JsonElement>();
            throw new InvalidDataException("Missing nonempty control entries");
        }
        var oldRefs=Entries(before.RootElement);
        var newRefs=Entries(after.RootElement);
        var removals=(unused ?? Array.Empty<ulong>()).ToHashSet();
        if(removed!=0 && !removals.Add(removed))throw new InvalidDataException("Duplicate block removal");
        var found=oldRefs.Select(Ref).Where(removals.Contains).ToArray();
        if(found.Length!=removals.Count || !removals.SetEquals(found))
            throw new InvalidDataException("Missing or repeated block reference");
        var kept=oldRefs.Where(v=>!removals.Contains(Ref(v))).ToArray();
        var additions=batch ?? (added!=0 ? new[]{added} : Array.Empty<ulong>());
        if(newRefs.Length!=kept.Length+additions.Length || kept.Where((v,i)=>!JsonElement.DeepEquals(v,newRefs[i])).Any() ||
            !newRefs.Skip(kept.Length).Select(Ref).SequenceEqual(additions))
            throw new InvalidDataException("Original table entries changed");
    }
    static int Verify(Dictionary<string,byte[]> original, DwgFileHeaderAC18 before,
        Dictionary<string,byte[]> rewritten, DwgFileHeaderAC18 after,
        int operation, ulong target, ulong layer, ulong layerControl, BlockChange block, ObjectPrefixProof prefixProof=null, ulong[] linkedNeighbors=null)
    {
        if (before.AcadVersion!=after.AcadVersion || !original.Keys.OrderBy(x=>x).SequenceEqual(rewritten.Keys.OrderBy(x=>x)))
            throw new InvalidDataException("Version or logical section set changed");
        var objects=rewritten["AcDb:AcDbObjects"];
        bool prefix=prefixProof==null?objects.AsSpan().StartsWith(original["AcDb:AcDbObjects"]):
            VerifyObjectPrefix(prefixProof,objects);
        var changed=original.Where(p=>!p.Value.SequenceEqual(rewritten[p.Key])).Select(p=>p.Key).ToArray();
        if (!prefix || changed.Except(new[]{"AcDb:Header","AcDb:AcDbObjects","AcDb:Handles"}).Any())
            throw new InvalidDataException("Original object bytes or unrelated sections changed");
        var a=Handles(original,before); var b=Handles(rewritten,after);
        var removed=block.Removed(operation,target).ToHashSet();
        if(a.Keys.Except(removed).Any(h=>!b.ContainsKey(h)) || removed.Any(h=>b.ContainsKey(h)) ||
           b.Count-a.Count!=block.Added(operation)-removed.Count+(layer!=0?1:0))
            throw new InvalidDataException("Original handle removed or unexpected entity count");
        var hr=new DwgHeaderReader(before.AcadVersion,DwgStreamReaderBase.GetStreamHandler(before.AcadVersion,new MemoryStream(original["AcDb:Header"])),new CadHeader());
        hr.Read(before.AcadMaintenanceVersion,out var pointers);
        bool modelReplaced=operation!=1 || block.Created;
        var protectedHandles=a.Where(p=>!removed.Contains(p.Key) && !(modelReplaced && p.Key==pointers.MODEL_SPACE) && !(linkedNeighbors?.Contains(p.Key)??false) && p.Key!=layerControl && !(block.Changed(operation) && p.Key==block.Control) &&
            !(operation is 1 or 2 && (p.Key==target || p.Key==target+1)) && !(operation==4 && p.Key==target));
        if(protectedHandles.Any(p=>!b.TryGetValue(p.Key,out var offset)||offset!=p.Value))
            throw new InvalidDataException("Original object mapping changed");
        var finalHeader=new CadHeader();
        new DwgHeaderReader(after.AcadVersion,DwgStreamReaderBase.GetStreamHandler(after.AcadVersion,new MemoryStream(rewritten["AcDb:Header"])),finalHeader).Read(after.AcadMaintenanceVersion,out _);
        if(!original["AcDb:Header"].SequenceEqual(rewritten["AcDb:Header"]) &&
           !PatchSeed(original["AcDb:Header"],before,finalHeader.HandleSeed).SequenceEqual(rewritten["AcDb:Header"]))
            throw new InvalidDataException("Header variables changed beyond HANDSEED and CRC");
        return 0;
    }
    static Dictionary<ulong,long> Handles(Dictionary<string,byte[]> sections, DwgFileHeaderAC18 fh)
        => new DwgHandleReader(fh.AcadVersion, DwgStreamReaderBase.GetStreamHandler(fh.AcadVersion,
            new MemoryStream(sections["AcDb:Handles"]))).Read();

    // Only the seven records in the writer's private dimension block may leave
    // the handle map. Check their types against the input, independently of the donor.
    static void CheckDimensionRecords(byte[] objects,Dictionary<ulong,long> map,
        ACadVersion version,ulong target,ulong header) {
        using var stream=new MemoryStream(objects,false);
        var reader=DwgStreamReaderBase.GetStreamHandler(version,stream);
        ObjectType TypeAt(ulong handle) {
            reader.Position=map[handle];
            reader.ReadModularShort();
            if(version>=ACadVersion.AC1024)reader.ReadModularChar();
            return reader.ReadObjectType();
        }
        if(target!=0 && TypeAt(target) is not (ObjectType.DIMENSION_LINEAR or ObjectType.DIMENSION_ALIGNED))
            throw new InvalidDataException("Expected a dimension");
        var types=new[]{ObjectType.BLOCK_HEADER,ObjectType.BLOCK,ObjectType.LINE,ObjectType.LINE,
            ObjectType.LINE,ObjectType.MTEXT,ObjectType.ENDBLK};
        for(int i=0;i<types.Length;i++)
            if(TypeAt(checked(header+(ulong)i))!=types[i])
                throw new InvalidDataException("Unexpected dimension block record");
    }

    static void OverlayObjects(Dictionary<string,byte[]> original, Dictionary<string,byte[]> donor,
        Dictionary<string,byte[]> expected, DwgFileHeaderAC18 fh, int operation, ulong target, ulong layer, ulong layerControl, BlockChange block)
    {
        var oldMap = Handles(original, fh);
        var newMap = Handles(donor, fh);
        if(block.RetiredDimension!=0)
            CheckDimensionRecords(original["AcDb:AcDbObjects"],oldMap,fh.AcadVersion,target,block.RetiredDimension);
        foreach(ulong stale in block.UnusedDimensions)
            CheckDimensionRecords(original["AcDb:AcDbObjects"],oldMap,fh.AcadVersion,0,stale);
        var added = newMap.Keys.Except(oldMap.Keys).ToArray();
        if (added.Length != block.Added(operation)+(layer!=0?1:0)) throw new InvalidDataException("Unexpected new handles");
        if(operation>=3 && (!added.Where(h=>layer==0 || h!=layer).OrderBy(h=>h).SequenceEqual(block.DrawingAdded.OrderBy(h=>h)) || added.Any(oldMap.ContainsKey)))throw new InvalidDataException("Drawing handle mismatch");
        if(layer!=0 && (!added.Contains(layer) || !oldMap.ContainsKey(layerControl))) throw new InvalidDataException("Invalid layer handles");
        if(operation is 1 or 2 && (!oldMap.ContainsKey(target) || !oldMap.ContainsKey(target+1)))
            throw new InvalidDataException("Markup handles not found");
        var hr = new DwgHeaderReader(fh.AcadVersion, DwgStreamReaderBase.GetStreamHandler(fh.AcadVersion,
            new MemoryStream(original["AcDb:Header"])), new CadHeader());
        hr.Read(fh.AcadMaintenanceVersion, out var pointers);
        ulong model = pointers.MODEL_SPACE ?? throw new InvalidDataException("No model space handle");
        if(layer!=0 && layerControl!=pointers.LAYER_CONTROL_OBJECT)throw new InvalidDataException("Wrong layer control");
        if(block.Changed(operation) && block.Control!=pointers.BLOCK_CONTROL_OBJECT)throw new InvalidDataException("Wrong block control");
        if(block.Created && block.Handles.Any(h=>!added.Contains(h)))throw new InvalidDataException("Missing block records");
        if(block.Existing && block.Handles.Any(h=>!oldMap.ContainsKey(h)))throw new InvalidDataException("Missing original block");
        if (!oldMap.ContainsKey(model)) throw new InvalidDataException("Missing original model space");
        var map = oldMap;
        var blob = donor["AcDb:AcDbObjects"];
        IEnumerable<ulong> replace=added.Concat(operation==1?new[]{target,target+1}:operation==4?new[]{target}:Array.Empty<ulong>());
        if(operation>=4 && !oldMap.ContainsKey(target))throw new InvalidDataException("Drawing target missing");
        if(operation!=1 || block.Created)replace=replace.Append(model);
        if(block.Changed(operation))replace=replace.Append(block.Control);
        if(layer!=0) replace=replace.Concat(new[]{layer,layerControl}).Distinct();
        // A donor contains only model space and the selected annotation pair.
        // Original-object retention is proved against the final source overlay,
        // not against this deliberately sparse intermediate file.
        if (!newMap.ContainsKey(model) || replace.Any(h=>!newMap.ContainsKey(h)) ||
            newMap.Keys.Except(replace.Append(model)).Any())
            throw new InvalidDataException("Unexpected or missing donor records");
        foreach(var handle in block.Removed(operation,target))map.Remove(handle);
        var ranges=new List<(ulong Handle,int Start,int Length)>();
        int total=original["AcDb:AcDbObjects"].Length;
        foreach (ulong handle in replace)
        {
            var r = DwgStreamReaderBase.GetStreamHandler(fh.AcadVersion, new MemoryStream(blob));
            long start = newMap[handle]; r.Position = start;
            long size = r.ReadModularShort();
            if(fh.AcadVersion>=ACadVersion.AC1024)r.ReadModularChar(); // R2010+ handle-stream bit length
            long end = checked(r.Position + size);
            if (size <= 0 || end + 2 > blob.Length) throw new InvalidDataException("Invalid donor object bounds");
            ushort crc = CRC8StreamHandler.GetCRCValue(0xc0c1, blob, start, end-start);
            if (BitConverter.ToUInt16(blob, (int)end) != crc) throw new InvalidDataException("Donor object CRC mismatch");
            int length=checked((int)(end+2-start));total=checked(total+length);
            ranges.Add((handle,checked((int)start),length));
        }
        // Handle-map growth and source-page decode scratch are dead here. On
        // AC21 collect them before source and overlay object arrays coexist.
        if(fh is DwgFileHeaderAC21)GC.Collect();
        using var objects=new MemoryStream(total);
        objects.Write(original["AcDb:AcDbObjects"]);
        foreach(var range in ranges) {
            map[range.Handle]=objects.Position;objects.Write(blob,range.Start,range.Length);
        }
        if(objects.Length!=total || objects.Capacity!=total)throw new InvalidDataException("Object assembly length mismatch");
        using var handles = new MemoryStream();
        new DwgHandleWriter(fh.AcadVersion, handles, map).Write();
        expected["AcDb:AcDbObjects"] = objects.GetBuffer();
        expected["AcDb:Handles"] = handles.ToArray();
    }
    static byte[] PatchSeed(byte[] original, DwgFileHeaderAC18 fh, ulong next)
    {
        var bytes = (byte[])original.Clone();
        var value = new CadHeader();
        var stream = DwgStreamReaderBase.GetStreamHandler(fh.AcadVersion, new MemoryStream(bytes));
        var reader = new DwgHeaderReader(fh.AcadVersion, stream, value);
        reader.Read(fh.AcadMaintenanceVersion, out _);
        int size = checked((int)(reader.SeedBitLength / 8) - 1);
        if (next < value.HandleSeed) next = value.HandleSeed;
        if (size < 1 || size > 8 || reader.SeedBitLength % 8 != 0 || (size < 8 && next >= (1UL << (8 * size))))
            throw new NotSupportedException("Handle width expansion requires a separate verified bitstream path");
        // Some producers retain bytes after the header end sentinel. The descriptor
        // length is not the CRC location. Require the sentinel AND a valid original CRC.
        byte[] sentinel={0x30,0x84,0xe0,0xdc,0x02,0x21,0xc7,0x56,0xa0,0x83,0x97,0x47,0xb1,0x92,0xcc,0xa0};
        int end=-1;
        for(int i=22;i<=bytes.Length-sentinel.Length;i++) {
            if(!bytes.AsSpan(i,sentinel.Length).SequenceEqual(sentinel))continue;
            int candidate=i-2;
            if(BitConverter.ToUInt16(bytes,candidate)==CRC8StreamHandler.GetCRCValue(0xc0c1,bytes,16,candidate-16)) {
                if(end>=0)throw new InvalidDataException("Ambiguous header CRC boundary");
                end=candidate;
            }
        }
        if(end<0 || reader.SeedBitPosition+reader.SeedBitLength>end*8L)
            throw new InvalidDataException("Original header CRC boundary not verified");
        var oldCrc = CRC8StreamHandler.GetCRCValue(0xc0c1, bytes, 16, end-16);
        if (BitConverter.ToUInt16(bytes, end) != oldCrc) throw new InvalidDataException("Original header CRC mismatch");
        // Leave the code/size byte and every other variable bit unchanged.
        for (int i=0;i<size*8;i++)
        {
            long bit = reader.SeedBitPosition + 8 + i;
            int mask = 1 << (7-(int)(bit%8));
            bool set = ((next >> (size*8-1-i)) & 1) != 0;
            bytes[bit/8] = (byte)(set ? bytes[bit/8] | mask : bytes[bit/8] & ~mask);
        }
        var crc = CRC8StreamHandler.GetCRCValue(0xc0c1, bytes, 16, end-16);
        bytes[end] = (byte)crc; bytes[end+1] = (byte)(crc>>8);
        return bytes;
    }
    internal static Dictionary<string, byte[]> Sections(string path, out DwgFileHeaderAC18 header, string[] selected = null)
    {
        using(var envelope=JobFiles.Read(path))if(DonorEnvelope.IsEnvelope(envelope)) {
            if(selected==null || !selected.OrderBy(n=>n).SequenceEqual(new[]{"AcDb:AcDbObjects","AcDb:Handles"}.OrderBy(n=>n)))
                throw new InvalidDataException("A donor envelope cannot be used as a source drawing");
            return DonorEnvelope.Read(envelope,out header);
        }
        using(var transport=JobFiles.Read(path))if(Ac21Donor.IsEnvelope(transport)) {
            header=new DwgFileHeaderAC21(ACadVersion.AC1021);
            return Ac21Donor.Read(transport);
        }
        using var input=JobFiles.Read(path);
        using var reader = new DwgReader(input);
        var physicalHeader=reader.readFileHeader();
        if(physicalHeader.AcadVersion==ACadVersion.AC1015)
            return Ac15Container.Sections(path,(DwgFileHeaderAC15)physicalHeader,out header);
        header = physicalHeader as DwgFileHeaderAC18
            ?? throw new NotSupportedException("Unsupported DWG container");
        if (header.SecurityType != 0) throw new NotSupportedException("Secured DWG is not supported");

        var result = new Dictionary<string, byte[]>();
        foreach (var pair in header.Descriptors)
        {
            if (selected != null && !selected.Contains(pair.Key)) continue;
            var d = pair.Value;
            ulong limit=256UL*1024*1024;
            if(header is DwgFileHeaderAC21)limit=768UL*1024*1024;
            if (d.Encrypted == 1 || d.CompressedSize > limit)
                throw new NotSupportedException("Encrypted or oversized section: " + pair.Key);
            if(header is DwgFileHeaderAC21 paged) {
                result.Add(pair.Key,Ac21SectionVerifier.Read(input,paged,pair.Key));
                continue;
            }
            using var section = header is DwgFileHeaderAC21 ac21
                ? reader.getSectionBuffer21(ac21,pair.Key)
                : reader.getSectionBuffer18(header,pair.Key);
            // The descriptor is the logical length; page padding is not CAD data.
            var buffer = new byte[checked((int)d.CompressedSize)];
            if(section.Length < buffer.Length)
                throw new InvalidDataException($"Short logical section {pair.Key} in {Path.GetFileName(path)}: expected {buffer.Length}, decoded {section.Length}; pages {d.LocalSections.Count}");
            section.ReadExactly(buffer);
            result.Add(pair.Key, buffer);
        }
        return result;
    }

    public static void Save(string input, string donorPath, string output, ulong nextHandle, int operation, ulong target,
        int batchCount=0, int batchWidth=0)
    {
        if(operation<0 || operation>5 || (operation is 1 or 2 or 4 or 5 && (target==0 || target==ulong.MaxValue)))
            throw new InvalidDataException("Invalid markup operation");
        ulong layer=0,layerControl=0;
        ulong[] batchModels=null, batchBlocks=null;
        BlockChange block;
        using(var metadata=JsonDocument.Parse(JobFiles.Text(donorPath+".annotation.json"))) {
            var m=metadata.RootElement;
            if(batchCount!=0) {
                if(operation!=3 || target!=0 || batchCount is <2 or >256 || batchWidth is not (1 or 6))
                    throw new InvalidDataException("Invalid append batch");
                var handles=m.GetProperty("drawingAdded").EnumerateArray().Select(v=>v.GetUInt64()).ToArray();
                if(handles.Length!=batchCount*batchWidth || handles.Distinct().Count()!=handles.Length ||
                    handles.Any(h=>h==0 || h>=nextHandle))
                    throw new InvalidDataException("Unexpected batch handles");
                // A cloud owns HEADER, BLOCK, polyline, MTEXT, ENDBLK and model INSERT.
                // A pen or text primitive is itself the sole new model-space handle.
                batchModels=Enumerable.Range(0,batchCount).Select(i=>handles[(i+1)*batchWidth-1]).ToArray();
                if(batchWidth==6) {
                    batchBlocks=Enumerable.Range(0,batchCount).Select(i=>handles[i*6]).ToArray();
                    for(int i=0;i<handles.Length;i+=6)
                        if(handles[i+2]+1!=handles[i+3])throw new InvalidDataException("Broken batch annotation pair");
                }
                block=new BlockChange(new ulong[4],false,false,m.GetProperty("blockControl").GetUInt64(),
                    handles,batchModels[0],batchBlocks?[0] ?? 0);
            } else {
            block=new BlockChange(m.GetProperty("group").EnumerateArray().Select(v=>v.GetUInt64()).ToArray(),
                m.GetProperty("groupCreated").GetInt32()==1,m.GetProperty("oldGrouped").GetInt32()==1,m.GetProperty("blockControl").GetUInt64(),
                operation>=3?m.GetProperty("drawingAdded").EnumerateArray().Select(v=>v.GetUInt64()).ToArray():Array.Empty<ulong>(),
                operation>=3?m.GetProperty("modelAdded").GetUInt64():0, operation>=3?m.GetProperty("drawingBlock").GetUInt64():0);
            if(operation>=3) {
                if(m.TryGetProperty("retiredDimension",out var retired) && retired.GetUInt64()!=0) {
                    if(operation is not (4 or 5) ||
                       (operation==4 && (block.DrawingAdded.Length!=7 || block.DrawingBlock==0)))
                        throw new InvalidDataException("Invalid dimension replacement");
                    block=block with { RetiredDimension=retired.GetUInt64() };
                }
                int cols=m.TryGetProperty("coordinateColumns",out var nc)?nc.GetInt32():3;
                if(m.TryGetProperty("unusedDimensions",out var unused) && unused.GetArrayLength()!=0) {
                    if(unused.GetArrayLength()>1024 ||
                       (operation==3 ? block.DrawingAdded.Length!=8 || block.DrawingBlock==0 : block.RetiredDimension==0))
                        throw new InvalidDataException("Unexpected dimension cleanup");
                    var headers=unused.EnumerateArray().Select(h=>h.GetUInt64()).Order().ToArray();
                    for(int i=0;i<headers.Length;i++) {
                        ulong h=headers[i];
                        if(h==0 || h>ulong.MaxValue-6 || (i>0 && h-headers[i-1]<7) ||
                           (target>=h && target<=h+6))
                            throw new InvalidDataException("Invalid display range");
                    }
                    block=block with { UnusedDimensions=headers };
                }
                if(cols!=3 && cols!=4) throw new InvalidDataException("Invalid coordinate columns");
                int rows=m.TryGetProperty("coordinateRows",out var nr)?nr.GetInt32():0;
                if(rows!=0 && ((operation!=3 && operation!=4) || rows<1 || rows>255 || block.DrawingBlock==0 ||
                    block.DrawingAdded.Length!=(operation==4?6:7)+2*cols+(cols+1)*rows))
                    throw new InvalidDataException("Invalid coordinate table manifest");
                if((rows==0 && block.DrawingAdded.Length>32) || block.DrawingAdded.Distinct().Count()!=block.DrawingAdded.Length || block.DrawingAdded.Any(h=>h==0 || (operation>=4&&h==target)))throw new InvalidDataException("Invalid drawing handles");
                if(operation==3 && (block.DrawingAdded.Length<1 || !block.DrawingAdded.Contains(block.ModelAdded)))throw new InvalidDataException("Missing new drawing entity");
                if(operation==4 && block.ModelAdded!=target)throw new InvalidDataException("Drawing replacement target mismatch");
                if(operation==5 && (block.DrawingAdded.Length!=0 || block.ModelAdded!=0 || block.DrawingBlock!=0))throw new InvalidDataException("Unexpected deletion records");
                if(operation>=4 && m.GetProperty("drawingTarget").GetUInt64()!=target)throw new InvalidDataException("Invalid drawing target");
                if(block.DrawingBlock!=0 && !block.DrawingAdded.Contains(block.DrawingBlock))throw new InvalidDataException("Missing drawing block");
            }
            }
            if(block.Handles.Length!=4 || (block.Created && block.Existing) ||
                ((block.Created || block.Existing) && (block.Handles.Any(h=>h==0) || block.Handles.Distinct().Count()!=4)))
                throw new InvalidDataException("Invalid annotation block manifest");
            if(block.Changed(operation))CheckControl(donorPath,"block",block.Created?block.Handles[0]:block.DrawingBlock,
                operation==2?block.Handles[0]:block.RetiredDimension,batchBlocks,block.UnusedDimensions);
            if(m.GetProperty("layerCreated").GetInt32()==1) {
                layer=m.GetProperty("layer").GetUInt64();layerControl=m.GetProperty("layerControl").GetUInt64();
                CheckControl(donorPath,"layer",layer,0);
            }
        }
        Encoding.RegisterProvider(CodePagesEncodingProvider.Instance);
        bool ac15;
        using(var stream=JobFiles.Read(input)) {var magic=new byte[6];stream.ReadExactly(magic);ac15=Encoding.ASCII.GetString(magic)=="AC1015";}
        using(var a=JsonDocument.Parse(JobFiles.Text(donorPath+".before-model.json")))
        using(var b=JsonDocument.Parse(JobFiles.Text(donorPath+".after-model.json"))) {
            // Index is the decoder's array position, not a persisted CAD field.
            var excluded=new[]{"size","bitsize","address","hdlpos","index","entities"};
            if(ac15)excluded=excluded.Concat(new[]{"first_entity","last_entity"}).ToArray();
            var before=a.RootElement.EnumerateObject().Where(p=>!excluded.Contains(p.Name)).ToDictionary(p=>p.Name,p=>p.Value);
            var updated=b.RootElement.EnumerateObject().Where(p=>!excluded.Contains(p.Name)).ToDictionary(p=>p.Name,p=>p.Value);
            if(before.Count!=updated.Count || before.Any(p=>!updated.TryGetValue(p.Key,out var v)||!JsonElement.DeepEquals(p.Value,v)))
                throw new InvalidDataException("Model-space properties failed preservation check");
            if(ac15) {
                Ac15Container.CheckModel(a.RootElement,b.RootElement,
                    operation==5?target:operation==3?block.ModelAdded:block.Handles[3],
                    operation==5?2:operation,donorPath,batchModels?.Last(),block.TextPair(operation,target));
            } else {
            var oldRefs=a.RootElement.GetProperty("entities").EnumerateArray().ToArray();
            var newRefs=b.RootElement.GetProperty("entities").EnumerateArray().ToArray();
            static ulong Ref(JsonElement element) {var values=element.EnumerateArray().ToArray();return values[^1].GetUInt64();}
            var modelTargets=operation is 0 or 3?Array.Empty<ulong>():operation>=4?new[]{target}:block.Existing?new[]{block.Handles[3]}:new[]{target,target+1};
            if(modelTargets.Any(h=>oldRefs.Count(v=>Ref(v)==h)!=1))
                throw new InvalidDataException("Markup is not uniquely owned by model space");
            var remove=operation is 2 or 5 || (operation==1 && block.Created);
            var kept=remove?oldRefs.Where(v=>!modelTargets.Contains(Ref(v))).ToArray():oldRefs;
            var additions=batchModels ?? (block.Created ? new[]{block.Handles[3]} :
                operation==3 ? new[]{block.ModelAdded} : Array.Empty<ulong>());
            if(newRefs.Length!=kept.Length+additions.Length || kept.Where((v,i)=>!JsonElement.DeepEquals(v,newRefs[i])).Any() ||
                !newRefs.Skip(kept.Length).Select(Ref).SequenceEqual(additions))
                throw new InvalidDataException("Model-space entity order changed");
            }
        }
        SaveCore(input,donorPath,output,nextHandle,operation,target,layer,layerControl,block,ac15);
    }

    private static void SaveCore(string input,string donorPath,string output,ulong nextHandle,int operation,
        ulong target,ulong layer,ulong layerControl,BlockChange block,bool ac15,
        Dictionary<string,byte[]> preparedDonor=null,ACadVersion preparedVersion=ACadVersion.Unknown,
        Func<Dictionary<string,byte[]>,Dictionary<string,byte[]>,ulong[]> preparedLinks=null)
    {
        if (Path.GetFullPath(input)==Path.GetFullPath(output))
            throw new IOException("Output must be a new file");
        Ac21Trace.Mark(output,"before-source-sections");
        var original=Sections(input,out var header);
        // Release disposed decompression buffers/proof documents before the
        // original and overlay object arrays coexist in the isolated writer.
        GC.Collect();
        Ac21Trace.Mark(output,"source-sections-collected");
        bool qualifiedAc21=header.AcadVersion==ACadVersion.AC1021;
        if (!ac15 && !qualifiedAc21 && header.AcadVersion!=ACadSharp.ACadVersion.AC1018 && header.AcadVersion!=ACadSharp.ACadVersion.AC1024 && header.AcadVersion!=ACadSharp.ACadVersion.AC1027 && header.AcadVersion!=ACadSharp.ACadVersion.AC1032)
            throw new NotSupportedException("Only qualified DWG 2004/2007/2010/2013/2018 versions can be annotated");
        if(header.VbaProjectAddr!=0 || original.Any(p=>(p.Key.Contains("VBA")||p.Key.Contains("Signature"))&&p.Value.Length>0))
            throw new NotSupportedException("Signed or VBA drawings cannot be annotated");
        var expected=new Dictionary<string,byte[]>(original);
        Dictionary<string,byte[]> donor;
        if(preparedDonor==null) {
            donor=Sections(donorPath,out var donorHeader,new[]{"AcDb:AcDbObjects","AcDb:Handles"});
            if(header.AcadVersion!=donorHeader.AcadVersion)throw new InvalidDataException("Donor version mismatch");
        } else {
            donor=preparedDonor;
            if(header.AcadVersion!=preparedVersion)throw new InvalidDataException("Prepared donor version mismatch");
        }
        OverlayObjects(original,donor,expected,header,operation,target,layer,layerControl,block);
        var linkedNeighbors=ac15?(preparedLinks!=null?preparedLinks(original,expected):
            Ac15Container.LinkChain(original,expected,donorPath,
                operation==5?target:operation==3?block.ModelAdded:block.Handles[3],
                operation==5?2:operation,donorPath==null?0:block.TextPair(operation,target))):Array.Empty<ulong>();
        Ac21Trace.Mark(output,"objects-overlaid");
        // The final gate re-reads source pages and compares every original byte.
        // Do not retain a second full object section during repack.
        var prefixProof=qualifiedAc21?ReleaseObjectPrefix(input,(DwgFileHeaderAC21)header,original,expected):null;
        // Large handle maps and the assembly buffer are dead at this boundary.
        // Collect them before compression/verification in the isolated process.
        GC.Collect();
        if(operation is 0 or 3 or 4 || layer!=0 || block.Created)expected["AcDb:Header"]=PatchSeed(original["AcDb:Header"],header,nextHandle);
        var doc=new CadDocument(false) { Header=new CadHeader() };
        doc.Header.Version=header.AcadVersion;
        doc.Header.MaintenanceVersion=(short)header.AcadMaintenanceVersion;
        doc.Header.CodePage=CadUtils.GetCodePageName(header.DrawingCodePage);
        if(ac15) {
            Ac15Container.Write(input,output,expected,header);
        } else if(qualifiedAc21) {
            Ac21Trace.Mark(output,"before-repack");
            using var source=JobFiles.Read(input);
            var sourceBytes=new byte[checked((int)source.Length)];source.ReadExactly(sourceBytes);
            var changed=expected.Where(p=>!p.Value.SequenceEqual(original[p.Key])).ToDictionary(p=>p.Key,p=>p.Value);
            var result=Ac21Container.Rewrite(sourceBytes,changed);
            Ac21Trace.Mark(output,"after-repack");
            using var file=JobFiles.Create(output);file.Write(result);file.Flush(true);
        } else using(var file=JobFiles.Create(output)) {
            var writer=new DwgFileHeaderWriterAC18(file,Encoding.GetEncoding(1252),doc);
            foreach(var p in expected) {
                using var data=new MemoryStream(p.Value,0,p.Value.Length,false,true);
                writer.AddSection(p.Key,data,true,(int)header.Descriptors[p.Key].DecompressedSize);
            }
            writer.WriteFile(); file.Flush(true);
        }
        GC.Collect();
        DwgFileHeaderAC18 after;
        Dictionary<string,byte[]> actual;
        if(ac15) {
            actual=Ac15Container.VerifyOutput(input,output,expected,out after);
        } else if(qualifiedAc21) {
            Ac21Trace.Mark(output,"before-output-verification");
            using var stream=JobFiles.Read(output);using var reader=new DwgReader(stream);
            after=reader.readFileHeader() as DwgFileHeaderAC21 ?? throw new InvalidDataException("AC21 output format changed");
            if(!after.Descriptors.Keys.OrderBy(n=>n).SequenceEqual(expected.Keys.OrderBy(n=>n)))throw new InvalidDataException("AC21 output sections changed");
            foreach(var p in expected)Ac21SectionVerifier.Verify(stream,(DwgFileHeaderAC21)after,p.Key,p.Value);
            // Each expected byte has now been compared against independently
            // decoded output pages; no second full logical-section array needed.
            actual=expected;
        } else actual=Sections(output,out after);
        if(header.AcadVersion!=after.AcadVersion || expected.Count!=actual.Count ||
           expected.Any(p=>!actual.TryGetValue(p.Key,out var bytes)||!p.Value.SequenceEqual(bytes)))
            throw new InvalidDataException("Section preservation validation failed");
        Verify(original,header,actual,after,operation,target,layer,layerControl,block,prefixProof,linkedNeighbors);
    }
}


