using System;
using System.IO;
using System.Linq;
using System.Collections.Generic;
using System.Text.Json;
using ACadSharp;
using ACadSharp.Entities;
using ACadSharp.IO;
using ACadSharp.IO.DWG;
using ACadSharp.IO.DWG.DwgStreamReaders;
using ACadSharp.IO.Templates;

// AC1015 uses absolute object addresses. Keep the entire source in place and
// append records; only the header/handle section locators and their CRC change.
internal static class Ac15Container
{
    const string Objects="AcDb:AcDbObjects", Handles="AcDb:Handles", Header="AcDb:Header";
    static byte[] Bytes(string path) {using var s=JobFiles.Read(path);var b=new byte[checked((int)s.Length)];s.ReadExactly(b);return b;}
    internal static Dictionary<string,byte[]> Sections(string path,DwgFileHeaderAC15 physical,out DwgFileHeaderAC18 header)
    {
        var bytes=Bytes(path);
        header=new DwgFileHeaderAC18(ACadVersion.AC1015) {Records=physical.Records,DrawingCodePage=physical.DrawingCodePage,AcadMaintenanceVersion=physical.AcadMaintenanceVersion};
        byte[] Section(int n) {
            if(!physical.Records.TryGetValue(n,out var r) || r.Seeker<0 || r.Size<0 || r.Seeker>bytes.Length-r.Size)
                throw new InvalidDataException("Invalid AC15 section locator");
            return bytes.AsSpan(checked((int)r.Seeker),checked((int)r.Size)).ToArray();
        }
        return new() {{Objects,bytes},{Header,Section(0)},{Handles,Section(2)}};
    }
    static Dictionary<ulong,long> Map(byte[] bytes)=>new DwgHandleReader(ACadVersion.AC1015,
        DwgStreamReaderBase.GetStreamHandler(ACadVersion.AC1015,new MemoryStream(bytes))).Read();
    static ulong Ref(JsonElement e)=>e.EnumerateArray().Last().GetUInt64();
    internal static void CheckModel(JsonElement before,JsonElement after,ulong added,int operation,string donor,
        ulong? lastAdded=null,ulong textPair=0)
    {
        ulong first=Ref(before.GetProperty("first_entity"));
        ulong last=Ref(before.GetProperty("last_entity"));
        // Both annotation and drawing replacements retain the original model-space handle.
        if(operation is 1 or 4) {
            if(Ref(after.GetProperty("first_entity"))!=first || Ref(after.GetProperty("last_entity"))!=last)
                throw new InvalidDataException("AC15 edit changed model endpoints");
            return;
        }
        if(operation==2) {
            using var json=JsonDocument.Parse(JobFiles.Text(donor+".ac15.json"));var p=json.RootElement;
            var (start,end,previous,next)=Deletion(p,added,textPair);
            if(first==0 || last==0 || (first==start)!=(previous==0) || (last==end)!=(next==0) ||
               (start!=end && (first==end || last==start)) ||
               Ref(after.GetProperty("first_entity"))!=(first==start?next:first) ||
               Ref(after.GetProperty("last_entity"))!=(last==end?previous:last))
                throw new InvalidDataException("AC15 delete changed unrelated model endpoints");
            return;
        }
        if(Ref(after.GetProperty("last_entity"))!=(lastAdded ?? added) || Ref(after.GetProperty("first_entity"))!=(first!=0?first:added))
            throw new InvalidDataException("AC15 model chain endpoints changed unexpectedly");
    }
    static (ulong Start,ulong End,ulong Previous,ulong Next) Deletion(JsonElement proof,ulong single,ulong textPair)
    {
        ulong start=textPair==0?single:textPair;
        ulong end=textPair==0?single:checked(textPair+1);
        ulong previous=proof.GetProperty("previous").GetUInt64();
        ulong next=proof.GetProperty("next").GetUInt64();
        ulong removed=proof.GetProperty("removed").GetUInt64();
        ulong removedLast=proof.TryGetProperty("removedLast",out var last)?last.GetUInt64():removed;
        if(start==0 || removed!=start || removedLast!=end || previous==start || previous==end ||
           next==start || next==end || (previous!=0 && previous==next))
            throw new InvalidDataException("AC15 deletion identity or neighbors mismatch");
        return (start,end,previous,next);
    }

    // Read only the two model entities from their actual DWG records. A matching
    // first/last model handle alone cannot prove that an interior pair stayed linked.
    static (ulong Previous,ulong Next) TextLinks(Dictionary<string,byte[]> sections,ulong target)
    {
        const ACadVersion version=ACadVersion.AC1015;
        ulong frame=checked(target+1);
        var handles=new[]{target,frame};
        var pair=SelectedDonor.Select(version,sections[Objects],Map(sections[Handles]),handles,256*1024*1024);
        var context=new CadDocument(version);
        var builder=new DwgDocumentBuilder(version,context,new DwgReaderConfiguration {
            Failsafe=false,CaptureEntityEncoding=true
        });
        using var input=new MemoryStream(pair.Objects,false);
        var reader=new DwgObjectReader(version,builder,DwgStreamReaderBase.GetStreamHandler(version,input),
            new Queue<ulong>(handles),Map(pair.Handles),context.Classes);
        reader.Read();
        CadEntityTemplate Entity(ulong handle) {
            if(!builder.TryGetObjectTemplate(handle,out CadTemplate raw) || raw is not CadEntityTemplate entity ||
               entity.CadObject.Handle!=handle || entity.DwgPreviousStart==null || entity.DwgNextStart==null ||
               entity.PrevEntity==null || entity.NextEntity==null)
                throw new InvalidDataException("Missing explicit AC15 text links");
            return entity;
        }
        var text=Entity(target);
        var border=Entity(frame);
        if(text.CadObject is not MText || border.CadObject is not LwPolyline ||
           text.NextEntity!=frame || border.PrevEntity!=target)
            throw new InvalidDataException("AC15 text and frame are not adjacent");
        return (text.PrevEntity.Value,border.NextEntity.Value);
    }

    internal static ulong[] LinkChain(Dictionary<string,byte[]> original,Dictionary<string,byte[]> expected,
        string donor,ulong added,int operation,ulong textPair=0)
    {
        if(textPair!=0 && operation==1 && TextLinks(original,textPair)!=TextLinks(expected,textPair))
            throw new InvalidDataException("AC15 edit changed text pair neighbors");
        if(operation is 1 or 4)return Array.Empty<ulong>();
        using var json=JsonDocument.Parse(JobFiles.Text(donor+".ac15.json"));var p=json.RootElement;
        if(operation==2) {
            var (start,end,previous,next)=Deletion(p,added,textPair);
            if(textPair!=0 && TextLinks(original,textPair)!=(previous,next))
                throw new InvalidDataException("AC15 text pair source links mismatch");
            var patches=p.GetProperty("patches").EnumerateArray().ToArray();
            var neighbors=new[]{previous,next}.Where(h=>h!=0).ToArray();
            if(!patches.Select(v=>v.GetProperty("handle").GetUInt64()).SequenceEqual(neighbors))throw new InvalidDataException("AC15 neighbor manifest mismatch");
            foreach(var patch in patches) {
                ulong h=patch.GetProperty("handle").GetUInt64();
                ulong old=h==previous?start:end;
                ulong value=h==previous?next:previous;
                if(patch.GetProperty("old").GetUInt64()!=old || patch.GetProperty("value").GetUInt64()!=value)throw new InvalidDataException("AC15 splice mismatch");
                PatchLink(original,expected,h,patch.GetProperty("start").GetInt32(),patch.GetProperty("end").GetInt32(),old,value);
            }
            return neighbors;
        }
        ulong tail=p.GetProperty("last").GetUInt64();
        if(tail==0) return Array.Empty<ulong>();
        if(p.GetProperty("oldNext").GetUInt64()!=0)throw new InvalidDataException("Nonterminal AC15 append");
        PatchLink(original,expected,tail,p.GetProperty("nextStart").GetInt32(),p.GetProperty("nextEnd").GetInt32(),0,added);
        return new[]{tail};
    }
    internal static void PatchLink(Dictionary<string,byte[]> original,Dictionary<string,byte[]> expected,ulong tail,int a,int b,ulong oldValue,ulong added)
    {
        var map=Map(expected[Handles]);var oldMap=Map(original[Handles]);
        if(!oldMap.TryGetValue(tail,out var start) || !map.ContainsKey(tail) || (added!=0 && !map.ContainsKey(added)))throw new InvalidDataException("Invalid AC15 neighbor");
        var bytes=original[Objects];
        var r=DwgStreamReaderBase.GetStreamHandler(ACadVersion.AC1015,new MemoryStream(bytes));r.Position=start;
        int size=checked((int)r.ReadModularShort()),body=checked((int)r.Position);
        if(a<0 || b<=a || b>size*8 || b-a>72 || body+size+2>bytes.Length ||
           BitConverter.ToUInt16(bytes,body+size)!=CRC8StreamHandler.GetCRCValue(0xc0c1,bytes,start,body+size-start))
            throw new InvalidDataException("AC15 tail bounds/CRC failed");
        // Independently parse the exact source link before replacing its bits.
        var link=DwgStreamReaderBase.GetStreamHandler(ACadVersion.AC1015,new MemoryStream(bytes));
        link.SetPositionInBits(body*8L+a);
        ulong old=link.HandleReference(tail);
        if(link.PositionInBits()!=body*8L+b || old!=oldValue)
            throw new InvalidDataException("AC15 terminal link does not match source");
        int count=1;while(count<8 && added>>(count*8)!=0)count++;
        var replacement=new byte[count+1];replacement[0]=(byte)(0x40|count);
        for(int i=0;i<count;i++)replacement[i+1]=(byte)(added>>(8*(count-1-i)));
        int bits=checked(size*8-(b-a)+replacement.Length*8);
        if(bits%8!=0)throw new InvalidDataException("AC15 link alignment changed");
        var payload=new byte[bits/8];
        void Copy(byte[] from,int offset,int length,int dest) {
            for(int i=0;i<length;i++) if((from[(offset+i)/8]&(1<<(7-(offset+i)%8)))!=0)
                payload[(dest+i)/8]|=(byte)(1<<(7-(dest+i)%8));
        }
        Copy(bytes,body*8,a,0);Copy(replacement,0,replacement.Length*8,a);Copy(bytes,body*8+b,size*8-b,a+replacement.Length*8);
        using var record=new MemoryStream();
        int length=payload.Length;
        while(length>=0x8000) {ushort word=(ushort)((length&0x7fff)|0x8000);record.Write(BitConverter.GetBytes(word));length>>=15;}
        record.Write(BitConverter.GetBytes((ushort)length));record.Write(payload);
        var raw=record.ToArray();record.Write(BitConverter.GetBytes(CRC8StreamHandler.GetCRCValue(0xc0c1,raw,0,raw.Length)));
        using var objects=new MemoryStream();objects.Write(expected[Objects]);map[tail]=objects.Position;record.Position=0;record.CopyTo(objects);
        expected[Objects]=objects.ToArray();using var handles=new MemoryStream();new DwgHandleWriter(ACadVersion.AC1015,handles,map).Write();expected[Handles]=handles.ToArray();
    }
    // Keep all source payload bits except no-links, inserting explicit handles
    // into its captured handle stream. Never regenerate the neighbor entity.
    internal static void ExpandImplicitLinks(Dictionary<string,byte[]> original,Dictionary<string,byte[]> expected,
        ulong handle,int flag,int insertion,ulong previous,ulong next)
    {
        var oldMap=Map(original[Handles]);var map=Map(expected[Handles]);
        if(handle==0 || handle==ulong.MaxValue || !oldMap.TryGetValue(handle,out var start) ||
            !map.ContainsKey(handle) || previous==handle || next==handle ||
            previous!=0 && !map.ContainsKey(previous) || next!=0 && !map.ContainsKey(next))
            throw new InvalidDataException("Invalid AC15 implicit neighbor");
        var bytes=original[Objects];
        var reader=DwgStreamReaderBase.GetStreamHandler(ACadVersion.AC1015,new MemoryStream(bytes));reader.Position=start;
        int size=checked((int)reader.ReadModularShort()),body=checked((int)reader.Position);
        if(flag<0 || insertion<=flag || insertion>size*8 || body+size+2>bytes.Length ||
            BitConverter.ToUInt16(bytes,body+size)!=CRC8StreamHandler.GetCRCValue(0xc0c1,bytes,start,body+size-start) ||
            (bytes[body+flag/8]&(1<<(7-flag%8)))==0)
            throw new InvalidDataException("AC15 implicit link bounds/flag/CRC failed");
        using var links=new MemoryStream();
        foreach(ulong value in new[]{previous,next}) {
            int count=1;while(count<8 && value>>(count*8)!=0)count++;
            links.WriteByte((byte)(0x40|count));
            for(int i=count-1;i>=0;i--)links.WriteByte((byte)(value>>(8*i)));
        }
        var added=links.ToArray();var payload=new byte[checked(size+added.Length)];
        void Copy(byte[] from,int offset,int length,int destination) {
            for(int i=0;i<length;i++)if((from[(offset+i)/8]&(1<<(7-(offset+i)%8)))!=0)
                payload[(destination+i)/8]|=(byte)(1<<(7-(destination+i)%8));
        }
        Copy(bytes,body*8,insertion,0);Copy(added,0,added.Length*8,insertion);
        Copy(bytes,body*8+insertion,size*8-insertion,insertion+added.Length*8);
        payload[flag/8]&=(byte)~(1<<(7-flag%8));
        using var record=new MemoryStream();int length=payload.Length;
        while(length>=0x8000) {record.Write(BitConverter.GetBytes((ushort)((length&0x7fff)|0x8000)));length>>=15;}
        record.Write(BitConverter.GetBytes((ushort)length));record.Write(payload);
        var raw=record.ToArray();record.Write(BitConverter.GetBytes(CRC8StreamHandler.GetCRCValue(0xc0c1,raw,0,raw.Length)));
        using var objects=new MemoryStream();objects.Write(expected[Objects]);map[handle]=objects.Position;
        record.Position=0;record.CopyTo(objects);expected[Objects]=objects.ToArray();
        using var handles=new MemoryStream();new DwgHandleWriter(ACadVersion.AC1015,handles,map).Write();expected[Handles]=handles.ToArray();
    }

    static void Locator(byte[] bytes,int number,int start,int size)
    {
        int n=BitConverter.ToInt32(bytes,21);if(n<3 || n>16 || 25+n*9+18>bytes.Length)throw new InvalidDataException("Invalid AC15 locator count");
        int slot=-1;for(int i=0;i<n;i++)if(bytes[25+i*9]==number) {if(slot!=-1)throw new InvalidDataException("Duplicate AC15 locator");slot=25+i*9;}
        if(slot<0)throw new InvalidDataException("Missing AC15 locator");
        BitConverter.GetBytes(start).CopyTo(bytes,slot+1);BitConverter.GetBytes(size).CopyTo(bytes,slot+5);
    }
    static byte[] Assemble(Dictionary<string,byte[]> expected)
    {
        using var s=new MemoryStream();s.Write(expected[Objects]);int header=checked((int)s.Position);s.Write(expected[Header]);int handles=checked((int)s.Position);s.Write(expected[Handles]);
        var result=s.ToArray();Locator(result,0,header,expected[Header].Length);Locator(result,2,handles,expected[Handles].Length);
        int crcAt=25+9*BitConverter.ToInt32(result,21);
        BitConverter.GetBytes(CRC8StreamHandler.GetCRCValue(0xc0c1,result,0,crcAt)).CopyTo(result,crcAt);
        return result;
    }
    internal static void Write(string input,string output,Dictionary<string,byte[]> expected,DwgFileHeaderAC18 header)
    {
        var source=Bytes(input);int crcAt=25+9*BitConverter.ToInt32(source,21);
        if(crcAt<25 || crcAt+18>source.Length || BitConverter.ToUInt16(source,crcAt)!=CRC8StreamHandler.GetCRCValue(0xc0c1,source,0,crcAt))
            throw new InvalidDataException("AC15 original file header CRC failed");
        using var s=JobFiles.Create(output);s.Write(Assemble(expected));s.Flush(true);
    }
    internal static Dictionary<string,byte[]> VerifyOutput(string input,string output,Dictionary<string,byte[]> expected,out DwgFileHeaderAC18 header)
    {
        var actualBytes=Bytes(output);var source=Bytes(input);
        if(!actualBytes.AsSpan().SequenceEqual(Assemble(expected)))throw new InvalidDataException("AC15 final byte comparison failed");
        // Prove every original byte remains, except the two locator entries and CRC.
        var prefix=actualBytes.AsSpan(0,source.Length).ToArray();int n=BitConverter.ToInt32(source,21);
        for(int i=0;i<n;i++)if(source[25+i*9] is 0 or 2)source.AsSpan(25+i*9+1,8).CopyTo(prefix.AsSpan(25+i*9+1));
        source.AsSpan(25+n*9,2).CopyTo(prefix.AsSpan(25+n*9));
        if(!prefix.AsSpan().SequenceEqual(source))throw new InvalidDataException("AC15 original bytes changed");
        using var stream=JobFiles.Read(output);using var reader=new DwgReader(stream);var physical=reader.readFileHeader() as DwgFileHeaderAC15 ?? throw new InvalidDataException("AC15 output header missing");
        var actual=Sections(output,physical,out header);
        if(!actual[Header].SequenceEqual(expected[Header]) || !actual[Handles].SequenceEqual(expected[Handles]))throw new InvalidDataException("AC15 section read-back failed");
        actual[Objects]=expected[Objects]; // Independently verified above; absolute offsets remain unchanged.
        return actual;
    }
}
