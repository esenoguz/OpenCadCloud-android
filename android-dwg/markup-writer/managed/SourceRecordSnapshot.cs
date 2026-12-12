using System;
using System.Collections.Generic;
using System.IO;
using System.Linq;
using System.Security.Cryptography;
using System.Text;
using ACadSharp;
using ACadSharp.IO.DWG;
using ACadSharp.IO.DWG.DwgStreamReaders;

// Binds selected original records to exact source bytes. Matching these modeled
// fields is not proof that every unknown field survives a replacement record.
internal sealed class SourceRecordSnapshot
{
    private readonly string digest;
    private readonly long length;
    private readonly SelectedDonor.Sections records;
    private readonly ulong[] capturedHandles;
    internal int CodePage {get;}
    private SourceRecordSnapshot(string digest,long length,SelectedDonor.Sections records,int codePage,ulong[] handles)
    {this.digest=digest;this.length=length;this.records=records;CodePage=codePage;capturedHandles=handles;}

    internal static SourceRecordSnapshot Capture(string path,CadDocument context,
        IReadOnlyCollection<ulong> selected,int maximumBytes)
    {
        var before=Fingerprint(path);
        using(var source=JobFiles.Read(path)) {
            Span<byte> magic=stackalloc byte[6];source.ReadExactly(magic);
            if(Encoding.ASCII.GetString(magic) is not ("AC1015" or "AC1018" or "AC1021" or "AC1024" or "AC1027" or "AC1032"))
                throw new InvalidDataException("Source must be a qualified DWG, not a donor transport");
        }
        var sections=ContainerWriter.Sections(path,out var header,new[]{"AcDb:AcDbObjects","AcDb:Handles"});
        if(header.AcadVersion!=context.Header.Version)throw new InvalidDataException("Source model version mismatch");
        using var handles=new MemoryStream(sections["AcDb:Handles"],false);
        var map=new DwgHandleReader(header.AcadVersion,DwgStreamReaderBase.GetStreamHandler(header.AcadVersion,handles)).Read();
        var records=SelectedDonor.Select(header.AcadVersion,sections["AcDb:AcDbObjects"],map,selected,maximumBytes);
        Encoding.RegisterProvider(CodePagesEncodingProvider.Instance);
        var encoding=Encoding.GetEncoding((int)header.DrawingCodePage);
        SelectedDonor.ReadBack(context,records,selected,encoding);
        if(Fingerprint(path)!=before)throw new InvalidDataException("Source changed during record capture");
        return new(before.Hash,before.Length,records,(int)header.DrawingCodePage,selected.OrderBy(h=>h).ToArray());
    }

    internal void VerifySource(string path)
    {
        var actual=Fingerprint(path);
        if(actual.Hash!=digest || actual.Length!=length)throw new InvalidDataException("Source changed after record capture");
    }

    internal SelectedDonor.Sections CopyRecords()=>new((byte[])records.Objects.Clone(),(byte[])records.Handles.Clone());

    // Necessary baseline only, not an edited-record delta or publication proof.
    // Unknown data lost by a read/write cycle must stop candidate preparation.
    internal void RequireUneditedPreservation(CadDocument context,int maximumBytes)
    {
        foreach(var difference in CompareUnedited(context,maximumBytes)) {
            if((difference.PayloadEqual && difference.HandleBitsEqual) || difference.HandlePaddingOnly)continue;
            if((difference.DataBitsEqual!=true && !difference.CoordinateEncodingOnly) ||
                !context.TryGetCadObject(difference.Handle,out CadObject item) ||
                item is not (ACadSharp.Tables.BlockRecord or ACadSharp.Blocks.Block or
                    ACadSharp.Blocks.BlockEnd or ACadSharp.Entities.LwPolyline or ACadSharp.Entities.MText) ||
                item.Owner==null)
                throw new InvalidDataException("Unedited source record data changed");
            var original=difference.OriginalReferences.Split(',');
            var rewritten=difference.RewrittenReferences.Split(',');
            string owner=item.Owner.Handle.ToString("X");
            // Only the explicit first owner reference of these record kinds is
            // eligible. Never normalize arbitrary reference types by target alone.
            if(original.Length!=rewritten.Length || original.Length==0 ||
                (original[0]!="C:"+owner && original[0]!="8:"+owner) || rewritten[0]!="4:"+owner ||
                !original.Skip(1).SequenceEqual(rewritten.Skip(1)))
                throw new InvalidDataException("Unedited source record references changed");
        }
    }

    internal sealed record RecordDifference(ulong Handle,int OriginalLength,int RewrittenLength,int FirstDifferentByte,
        int OriginalPrefixBytes,int RewrittenPrefixBytes,bool HandleBitsEqual,bool PayloadEqual,int FirstPayloadDifference,
        bool? DataBitsEqual,string OriginalReferences,string RewrittenReferences,
        string OriginalGeometry,string RewrittenGeometry,bool CoordinateEncodingOnly,bool HandlePaddingOnly);

    internal static bool SameExceptHandlePadding(byte[] a,byte[] b,ulong handleBits)
    {
        if(a.Length!=b.Length || handleBits>(ulong)a.Length*8 || handleBits<8)return false;
        long bit=a.Length*8L-(long)handleBits,end=a.Length*8L;
        int ReadByte(long at) {
            int value=0;
            for(int i=0;i<8;i++)value=(value<<1)|((a[(at+i)/8]>>(7-(int)((at+i)%8)))&1);
            return value;
        }
        // Each handle has an eight-bit code/length prefix, then whole value bytes.
        // Only the final incomplete byte may be padding; no whole byte is ignored.
        while(end-bit>=8) {
            int prefix=ReadByte(bit),code=prefix>>4,count=prefix&15;
            if(count>8 || !(code<=5 || code is 6 or 8 or 10 or 12) ||
                ((code is 6 or 8) && count!=0) || end-bit<8L+count*8L)return false;
            bit+=8L+count*8L;
        }
        int padding=checked((int)(end-bit));
        if(padding==0)return false;
        int mask=0xff<<padding;
        return a.AsSpan(0,a.Length-1).SequenceEqual(b.AsSpan(0,b.Length-1)) &&
            (a[^1]&mask)==(b[^1]&mask);
    }

    // Diagnostic only: unequal bytes can be alternate encodings or lost fields.
    // Even equality does not authorize subsequent edited bytes without a delta proof.
    internal IReadOnlyList<RecordDifference> CompareUnedited(CadDocument context,int maximumBytes)
    {
        var rewritten=SelectedDonor.Build(context,capturedHandles,Encoding.GetEncoding(CodePage),maximumBytes);
        var beforeTemplates=SelectedDonor.ReadBack(context,records,capturedHandles,Encoding.GetEncoding(CodePage),captureEncoding:true);
        var afterTemplates=SelectedDonor.ReadBack(context,rewritten,capturedHandles,Encoding.GetEncoding(CodePage),captureEncoding:true);
        Dictionary<ulong,byte[]> Records(SelectedDonor.Sections sections) {
            using var input=new MemoryStream(sections.Handles,false);
            var map=new DwgHandleReader(context.Header.Version,DwgStreamReaderBase.GetStreamHandler(context.Header.Version,input)).Read();
            var ordered=map.OrderBy(p=>p.Value).ToArray();
            var result=new Dictionary<ulong,byte[]>();
            for(int i=0;i<ordered.Length;i++) {
                int start=checked((int)ordered[i].Value);
                int end=i+1<ordered.Length?checked((int)ordered[i+1].Value):sections.Objects.Length;
                result.Add(ordered[i].Key,sections.Objects.AsSpan(start,end-start).ToArray());
            }
            return result;
        }
        var before=Records(records);var after=Records(rewritten);var differences=new List<RecordDifference>();
        (int Prefix,ulong? HandleBits,byte[] Payload) Frame(byte[] bytes) {
            using var stream=new MemoryStream(bytes,false);
            var reader=DwgStreamReaderBase.GetStreamHandler(context.Header.Version,stream);
            int size=reader.ReadModularShort();
            ulong? handleBits=context.Header.Version>=ACadVersion.AC1024?reader.ReadModularChar():null;
            int prefix=checked((int)reader.Position);
            if(size<=0 || prefix+size+2!=bytes.Length)throw new InvalidDataException("Invalid diagnostic record framing");
            if(context.Header.Version>=ACadVersion.AC1015 && context.Header.Version<ACadVersion.AC1024) {
                // Pre-2010 stores the pre-handle bit count after object type,
                // inside the payload; modern records carry handle bits in prefix.
                reader.ReadObjectType();
                long dataBits=reader.ReadRawLong();
                if(dataBits<reader.PositionInBits()-prefix*8L || dataBits>size*8L)
                    throw new InvalidDataException("Invalid legacy diagnostic data boundary");
                handleBits=checked((ulong)(size*8L-dataBits));
            }
            return (prefix,handleBits,bytes.AsSpan(prefix,size).ToArray());
        }
        string References(byte[] payload,ulong handleBits,ulong identity) {
            long start=checked(payload.Length*8L-(long)handleBits);
            if(start<0)throw new InvalidDataException("Handle stream exceeds record");
            using var stream=new MemoryStream(payload,false);
            var reader=DwgStreamReaderBase.GetStreamHandler(context.Header.Version,stream);reader.SetPositionInBits(start);
            var values=new List<string>();long end=payload.Length*8L;
            while(end-reader.PositionInBits()>=8) {
                int form=reader.ReadByte(),code=form>>4,count=form&15;
                if(count>8 || count*8>end-reader.PositionInBits())throw new InvalidDataException("Invalid diagnostic handle");
                ulong value=0;for(int i=0;i<count;i++)value=(value<<8)|reader.ReadByte();
                ulong resolved=code switch {<=5=>value,6 when count==0=>checked(identity+1),
                    8 when count==0=>checked(identity-1),10=>checked(identity+value),12=>checked(identity-value),
                    _=>throw new InvalidDataException("Unknown diagnostic handle code")};
                values.Add($"{code:X}:{resolved:X}");
            }
            return string.Join(",",values);
        }
        static bool BitsEqual(byte[] a,long startA,byte[] b,long startB,long count) {
            if(startA<0 || startB<0 || count<0 || startA+count>a.Length*8L || startB+count>b.Length*8L)return false;
            for(long i=0;i<count;i++)
                if(((a[(startA+i)/8]>>(7-(int)((startA+i)%8)))&1)!=
                    ((b[(startB+i)/8]>>(7-(int)((startB+i)%8)))&1))return false;
            return true;
        }
        bool CoordinateEncodingOnly(ulong handle,byte[] a,byte[] b,long dataA,long dataB) {
            if(beforeTemplates[handle] is not ACadSharp.IO.Templates.CadEntityTemplate ta ||
                afterTemplates[handle] is not ACadSharp.IO.Templates.CadEntityTemplate tb ||
                ta.CadObject is not ACadSharp.Entities.LwPolyline pa || tb.CadObject is not ACadSharp.Entities.LwPolyline pb ||
                ta.DwgPolylineEncoding is not {} ea || tb.DwgPolylineEncoding is not {} eb)return false;
            if(ea.Flags!=eb.Flags || ea.Vertices!=eb.Vertices || ea.Bulges!=eb.Bulges || ea.Ids!=eb.Ids || ea.Widths!=eb.Widths ||
                ea.GeometryStart!=eb.GeometryStart || ea.CoordinatesStart!=eb.CoordinatesStart ||
                ea.CoordinatesStart<ea.GeometryStart || ea.CoordinatesEnd<ea.CoordinatesStart || eb.CoordinatesEnd<eb.CoordinatesStart ||
                ea.End<ea.CoordinatesEnd || eb.End<eb.CoordinatesEnd || ea.End>dataA || eb.End>dataB ||
                dataA-ea.CoordinatesEnd!=dataB-eb.CoordinatesEnd || pa.Vertices.Count!=pb.Vertices.Count)return false;
            for(int i=0;i<pa.Vertices.Count;i++) {
                var x=pa.Vertices[i].Location;var y=pb.Vertices[i].Location;
                if(BitConverter.DoubleToInt64Bits(x.X)!=BitConverter.DoubleToInt64Bits(y.X) ||
                    BitConverter.DoubleToInt64Bits(x.Y)!=BitConverter.DoubleToInt64Bits(y.Y))return false;
            }
            long prefix=0;
            if(context.Header.Version<ACadVersion.AC1024) {
                using var sa=new MemoryStream(a,false);using var sb=new MemoryStream(b,false);
                var ra=DwgStreamReaderBase.GetStreamHandler(context.Header.Version,sa);
                var rb=DwgStreamReaderBase.GetStreamHandler(context.Header.Version,sb);
                ra.ReadObjectType();rb.ReadObjectType();
                long end=ra.PositionInBits();
                if(end!=rb.PositionInBits() || !BitsEqual(a,0,b,0,end))return false;
                prefix=end+32; // Only the already-validated legacy data-size field can differ.
            }
            return BitsEqual(a,prefix,b,prefix,ea.CoordinatesStart-prefix) &&
                BitsEqual(a,ea.CoordinatesEnd,b,eb.CoordinatesEnd,dataA-ea.CoordinatesEnd);
        }
        foreach(var handle in capturedHandles) {
            var a=before[handle];var b=after[handle];int first=0;
            while(first<Math.Min(a.Length,b.Length) && a[first]==b[first])first++;
            if(first!=a.Length || first!=b.Length) {
                var fa=Frame(a);var fb=Frame(b);int payloadFirst=0;
                while(payloadFirst<Math.Min(fa.Payload.Length,fb.Payload.Length) && fa.Payload[payloadFirst]==fb.Payload[payloadFirst])payloadFirst++;
                bool payloadEqual=payloadFirst==fa.Payload.Length && payloadFirst==fb.Payload.Length;
                bool? dataEqual=null;bool coordinateEncodingOnly=false;string originalReferences=null,rewrittenReferences=null;
                if(fa.HandleBits.HasValue && fb.HandleBits.HasValue) {
                    long aBits=checked(fa.Payload.Length*8L-(long)fa.HandleBits.Value);
                    long bBits=checked(fb.Payload.Length*8L-(long)fb.HandleBits.Value);
                    if(aBits<0 || bBits<0)throw new InvalidDataException("Invalid data bit count");
                    int full=checked((int)(aBits/8)),tail=(int)(aBits%8);
                    dataEqual=aBits==bBits && fa.Payload.AsSpan(0,full).SequenceEqual(fb.Payload.AsSpan(0,full)) &&
                        (tail==0 || (fa.Payload[full]>>(8-tail))==(fb.Payload[full]>>(8-tail)));
                    if(dataEqual!=true)coordinateEncodingOnly=CoordinateEncodingOnly(handle,fa.Payload,fb.Payload,aBits,bBits);
                    originalReferences=References(fa.Payload,fa.HandleBits.Value,handle);
                    rewrittenReferences=References(fb.Payload,fb.HandleBits.Value,handle);
                }
                differences.Add(new(handle,a.Length,b.Length,first,fa.Prefix,fb.Prefix,fa.HandleBits==fb.HandleBits,payloadEqual,
                    payloadEqual?-1:payloadFirst,dataEqual,originalReferences,rewrittenReferences,
                    (beforeTemplates[handle] as ACadSharp.IO.Templates.CadEntityTemplate)?.DwgPolylineEncoding?.ToString(),
                    (afterTemplates[handle] as ACadSharp.IO.Templates.CadEntityTemplate)?.DwgPolylineEncoding?.ToString(),coordinateEncodingOnly,
                    fa.HandleBits==fb.HandleBits && fa.HandleBits.HasValue && dataEqual==true &&
                    originalReferences==rewrittenReferences && SameExceptHandlePadding(fa.Payload,fb.Payload,fa.HandleBits.Value)));
            }
        }
        return differences.AsReadOnly();
    }

    internal static (string Hash,long Length) Fingerprint(string path) => JobFiles.Fingerprint(path);
}
