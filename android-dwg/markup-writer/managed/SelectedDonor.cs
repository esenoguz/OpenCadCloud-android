using System;
using System.IO;
using System.Linq;
using System.Text;
using System.Collections.Generic;
using System.Buffers.Binary;
using ACadSharp;
using ACadSharp.IO;
using ACadSharp.IO.Templates;
using ACadSharp.Tables;
using ACadSharp.Tables.Collections;
using ACadSharp.XData;
using ACadSharp.Entities;
using ACadSharp.Blocks;
using ACadSharp.IO.DWG;
using ACadSharp.IO.DWG.DwgStreamReaders;
using ACadSharp.IO.DWG.DwgStreamWriters;

// Intermediate object sections only. Never a publishable drawing or preservation proof.
internal static class SelectedDonor
{
    internal sealed record Sections(byte[] Objects, byte[] Handles);

    public static Sections Build(CadDocument document, IReadOnlyCollection<ulong> selected,
        Encoding encoding, int maximumBytes) => BuildCore(document,selected,encoding,maximumBytes,null);

    internal static Sections BuildDeletion(CadDocument document,ulong cloudHandle,Encoding encoding,int maximumBytes)
    {
        var plan=AnnotationDeletion.Prepare(document,cloudHandle);
        var selected=plan.Removed.Count==6 ? new[]{plan.Model,plan.BlockControl} : new[]{plan.Model};
        return BuildCore(document,selected,encoding,maximumBytes,plan.Removed.ToHashSet());
    }

    internal static Sections BuildPrimitiveDeletion(CadDocument document,ulong target,Encoding encoding,int maximumBytes)
    {
        if(!document.TryGetCadObject(target,out Entity entity) || !DraftEditPolicy.Deletable(document,entity) ||
            document.Entities.Count(e=>e.Handle==target)!=1)
            throw new InvalidDataException("Ambiguous primitive deletion target");
        return BuildCore(document,new[]{document.ModelSpace.Handle},encoding,maximumBytes,new HashSet<ulong>{target});
    }

    private static Sections BuildCore(CadDocument document,IReadOnlyCollection<ulong> selected,
        Encoding encoding,int maximumBytes,IReadOnlySet<ulong> omitted)
    {
        ArgumentNullException.ThrowIfNull(document);
        ArgumentNullException.ThrowIfNull(encoding);
        Validate(document.Header.Version, selected, maximumBytes);
        using var serialized = new LimitedStream(maximumBytes);
        var writer = new DwgObjectWriter(serialized, document, encoding);
        writer.OnNotification += (_, e) => {
            if(e.NotificationType != NotificationType.None || e.Exception != null)
                throw new InvalidDataException("Donor serialization: " + e.Message, e.Exception);
        };
        writer.WriteSelected(selected,omitted);
        var result=Select(document.Header.Version, serialized.ToArray(), writer.Map, selected, maximumBytes);
        ReadBack(document,result,selected,encoding,omitted);
        return result;
    }

    // Decode raw templates without BuildDocument: missing references intentionally point
    // into the original drawing and must never be replaced with generated defaults.
    internal static Dictionary<ulong,CadTemplate> ReadBack(CadDocument context, Sections sections,
        IReadOnlyCollection<ulong> selected, Encoding encoding, IReadOnlySet<ulong> omitted=null,bool captureEncoding=false)
        => ReadBackCore(context,sections,selected,encoding,omitted,false,captureEncoding);

    internal static Dictionary<ulong,CadTemplate> ReadBackAnnotationUpdate(CadDocument context,Sections sections,
        ulong cloudHandle,Encoding encoding)
    {
        var match=AnnotationEditPolicy.Require(context,cloudHandle);
        if(!match.IsGrouped)throw new InvalidDataException("Grouped update proof required");
        return ReadBackCore(context,sections,new[]{context.ModelSpace.Handle,match.Cloud.Handle,match.Note.Handle},
            encoding,null,true);
    }

    private static Dictionary<ulong,CadTemplate> ReadBackCore(CadDocument context,Sections sections,
        IReadOnlyCollection<ulong> selected,Encoding encoding,IReadOnlySet<ulong> omitted,bool annotationUpdate,bool captureEncoding=false,ulong draftTarget=0,ulong annotationTarget=0)
    {
        using var handleInput=new MemoryStream(sections.Handles,false);
        var version=context.Header.Version;
        var map=new DwgHandleReader(version,DwgStreamReaderBase.GetStreamHandler(version,handleInput)).Read();
        if(!map.Keys.OrderBy(h=>h).SequenceEqual(selected.OrderBy(h=>h)))
            throw new InvalidDataException("Donor read-back handle set changed");
        var builder=new DwgDocumentBuilder(version,new CadDocument(),new DwgReaderConfiguration {
            Failsafe=false,CaptureBlockReferenceOrder=true,CaptureEntityEncoding=captureEncoding });
        using var input=new MemoryStream(sections.Objects,false);
        var reader=new DwgObjectReader(version,builder,
            DwgStreamReaderBase.GetStreamHandler(version,input,encoding),
            new Queue<ulong>(selected),map,context.Classes);
        void Reject(object sender,NotificationEventArgs e) {
            if(e.NotificationType!=NotificationType.None || e.Exception!=null)
                throw new InvalidDataException("Donor read-back: "+e.Message,e.Exception);
        }
        reader.OnNotification+=Reject;
        builder.OnNotification+=Reject;
        reader.Read();
        var result=new Dictionary<ulong,CadTemplate>();
        foreach(var handle in selected) {
            if(!context.TryGetCadObject(handle,out CadObject expected) ||
                !builder.TryGetObjectTemplate(handle,out CadTemplate actual) ||
                actual.CadObject.Handle!=handle || actual.CadObject.GetType()!=expected.GetType())
                throw new InvalidDataException("Donor embedded identity or type changed");
            if(expected is BlockRecord block) {
                CheckBlockReferences(version,block,(CadBlockRecordTemplate)actual,omitted);
                CheckMetadata(block,actual);
            }
            if(expected is LayersTable layers) {
                CheckTableOrder(layers.Select(l=>l.Handle),(CadTableTemplate<Layer>)actual);
                CheckMetadata(layers,actual);
            }
            if(expected is BlockRecordsTable blocks) {
                CheckMetadata(blocks,actual);
                var control=(CadBlockCtrlObjectTemplate)actual;
                CheckTableOrder(blocks.Where(b=>b!=context.ModelSpace && b!=context.PaperSpace && !(omitted?.Contains(b.Handle)??false)).Select(b=>b.Handle),control);
                if(control.ModelSpaceHandle!=context.ModelSpace.Handle || control.PaperSpaceHandle!=context.PaperSpace.Handle ||
                    !control.EntryHandles.SetEquals(blocks.Where(b=>b!=context.ModelSpace && b!=context.PaperSpace && !(omitted?.Contains(b.Handle)??false)).Select(b=>b.Handle)))
                    throw new InvalidDataException("Donor block table references changed");
            }
            if(expected is Layer layer) {
                CheckMetadata(layer,actual);
                var returned=(CadLayerTemplate)actual;var value=returned.CadObject;
                if(layer.Name!=value.Name || layer.Flags!=value.Flags || layer.IsOn!=value.IsOn ||
                    layer.PlotFlag!=value.PlotFlag || layer.LineWeight!=value.LineWeight || !layer.Color.Equals(value.Color) ||
                    returned.LineTypeHandle!=layer.LineType.Handle || returned.PlotStyleHandle!=layer.PlotStyleName ||
                    returned.MaterialHandle!=layer.MaterialHandle)
                    throw new InvalidDataException("Donor layer properties changed");
            }
            if(expected is Entity entity) {
                if(handle==draftTarget)DraftUpdate.CheckProtectedFields(entity,(CadEntityTemplate)actual);
                else if(annotationUpdate && (annotationTarget==0 || handle==annotationTarget || handle==annotationTarget+1))AnnotationUpdate.CheckProtectedFields(entity,(CadEntityTemplate)actual);
                else CheckEntityFields(entity,(CadEntityTemplate)actual);
            }
            result.Add(handle,actual);
        }
        return result;
    }

    internal static void ReadBackAnnotationUpgrade(CadDocument context,Sections sections,ulong target,Encoding encoding)
    {
        var match=AnnotationEditPolicy.Require(context,target);
        if(!match.IsGrouped)throw new InvalidDataException("Upgrade group missing");
        var selected=new[]{context.ModelSpace.Handle,context.BlockRecords.Handle,match.Block.Handle,
            match.Block.BlockEntity.Handle,match.Block.BlockEnd.Handle,match.Reference.Handle,target,target+1};
        ReadBackCore(context,sections,selected,encoding,null,true,false,0,target);
    }

    internal static Dictionary<ulong,CadTemplate> ReadBackDraftUpdate(CadDocument context,Sections sections,
        ulong target,Encoding encoding)
        =>ReadBackCore(context,sections,new[]{context.ModelSpace.Handle,target},encoding,null,false,false,target);

    internal static void CheckTableOrder<T>(IEnumerable<ulong> expected,CadTableTemplate<T> actual) where T:TableEntry
    {
        var handles=expected.ToArray();
        if(actual.EntryHandleOrder==null || !actual.EntryHandleOrder.SequenceEqual(handles) ||
            !actual.EntryHandles.SetEquals(handles))
            throw new InvalidDataException("Donor table reference order or count changed");
    }

    internal static void CheckEntityFields(Entity expected,CadEntityTemplate actual)
    {
        CheckMetadata(expected,actual);
        var decoded=actual.CadObject;
        if(actual.LayerHandle.GetValueOrDefault()!=expected.Layer.Handle ||
            !decoded.Color.Equals(expected.Color) || decoded.LineWeight!=expected.LineWeight ||
            decoded.LineTypeScale!=expected.LineTypeScale || decoded.IsInvisible!=expected.IsInvisible ||
            decoded.Transparency.Value!=expected.Transparency.Value ||
            decoded.DwgShadowFlags!=expected.DwgShadowFlags ||
            decoded.DwgPlotStyleFlags!=expected.DwgPlotStyleFlags ||
            decoded.DwgPlotStyleHandle!=expected.DwgPlotStyleHandle ||
            decoded.DwgVisualStyle1!=expected.DwgVisualStyle1 ||
            decoded.DwgVisualStyle2!=expected.DwgVisualStyle2 ||
            decoded.DwgVisualStyle3!=expected.DwgVisualStyle3 ||
            decoded.DwgMaterialFlags!=expected.DwgMaterialFlags ||
            actual.ColorHandle.GetValueOrDefault()!=(expected.BookColor?.Handle??0) ||
            actual.MaterialHandle.GetValueOrDefault()!=expected.DwgMaterialHandle)
            throw new InvalidDataException("Donor entity appearance changed");
        byte lineTypeMode=expected.LineType.Name switch {
            LineType.ByLayerName=>0,LineType.ByBlockName=>1,LineType.ContinuousName=>2,_=>3
        };
        if(actual.LtypeFlags!=lineTypeMode || (lineTypeMode==3
                ? actual.LineTypeHandle!=expected.LineType.Handle
                : actual.LineTypeHandle.GetValueOrDefault()!=0))
            throw new InvalidDataException("Donor entity line type binding changed");
        bool same=true;
        if(expected is Line line && decoded is Line readLine)
            same=line.StartPoint==readLine.StartPoint && line.EndPoint==readLine.EndPoint &&
                line.Normal==readLine.Normal && line.Thickness==readLine.Thickness;
        else if(expected is Circle circle && decoded is Circle readCircle)
            same=circle.Center==readCircle.Center && circle.Radius==readCircle.Radius &&
                circle.Normal==readCircle.Normal && circle.Thickness==readCircle.Thickness;
        else if(expected is Insert insert && decoded is Insert readInsert && actual is CadInsertTemplate reference)
            same=reference.BlockHeaderHandle==insert.Block.Handle && !insert.HasAttributes && !reference.HasAtts &&
                reference.OwnedObjectsCount==0 && reference.OwnedObjectsHandlers.Count==0 &&
                insert.InsertPoint==readInsert.InsertPoint && insert.Normal==readInsert.Normal && insert.Rotation==readInsert.Rotation &&
                insert.XScale==readInsert.XScale && insert.YScale==readInsert.YScale && insert.ZScale==readInsert.ZScale &&
                insert.RowCount==readInsert.RowCount && insert.ColumnCount==readInsert.ColumnCount &&
                insert.RowSpacing==readInsert.RowSpacing && insert.ColumnSpacing==readInsert.ColumnSpacing;
        else if(expected is LwPolyline poly && decoded is LwPolyline readPoly)
            same=poly.Flags==readPoly.Flags && poly.Elevation==readPoly.Elevation &&
                poly.Normal==readPoly.Normal && poly.Thickness==readPoly.Thickness &&
                poly.ConstantWidth==readPoly.ConstantWidth && poly.Vertices.Count==readPoly.Vertices.Count &&
                !poly.Vertices.Where((v,i)=>v.Location!=readPoly.Vertices[i].Location ||
                    v.Bulge!=readPoly.Vertices[i].Bulge || v.StartWidth!=readPoly.Vertices[i].StartWidth ||
                    v.EndWidth!=readPoly.Vertices[i].EndWidth || v.Id!=readPoly.Vertices[i].Id).Any();
        else if(expected is MText text && decoded is MText readText)
            same=text.Value==readText.Value && text.InsertPoint==readText.InsertPoint &&
                text.Normal==readText.Normal && text.AlignmentPoint==readText.AlignmentPoint &&
                text.Height==readText.Height && text.RectangleWidth==readText.RectangleWidth &&
                text.AttachmentPoint==readText.AttachmentPoint && text.DrawingDirection==readText.DrawingDirection &&
                text.LineSpacing==readText.LineSpacing && text.LineSpacingStyle==readText.LineSpacingStyle &&
                actual is CadTextEntityTemplate style && style.StyleHandle==text.Style.Handle;
        if(expected is Dimension dimension && decoded is Dimension readDimension) {
            same &= (dimension.DwgFlags1 & ~1)==(readDimension.DwgFlags1 & ~1);
            same &= dimension.DefinitionPoint==readDimension.DefinitionPoint &&
                dimension.Normal==readDimension.Normal && dimension.InsertionPoint==readDimension.InsertionPoint &&
                dimension.TextMiddlePoint==readDimension.TextMiddlePoint && (dimension.Text??"")==(readDimension.Text??"") &&
                dimension.TextRotation==readDimension.TextRotation && dimension.HorizontalDirection==readDimension.HorizontalDirection &&
                dimension.AttachmentPoint==readDimension.AttachmentPoint && dimension.LineSpacingStyle==readDimension.LineSpacingStyle &&
                dimension.LineSpacingFactor==readDimension.LineSpacingFactor &&
                actual is CadDimensionTemplate binding && binding.StyleHandle==dimension.Style.Handle &&
                binding.BlockHandle.GetValueOrDefault()==(dimension.Block?.Handle??0);
            if(dimension is DimensionLinear linear && readDimension is DimensionLinear readLinear)
                same &= linear.Rotation==readLinear.Rotation;
            if(dimension is DimensionAligned aligned && readDimension is DimensionAligned readAligned)
                same &= aligned.FirstPoint==readAligned.FirstPoint && aligned.SecondPoint==readAligned.SecondPoint &&
                    aligned.ExtLineRotation==readAligned.ExtLineRotation;
            if(dimension is DimensionDiameter diameter && readDimension is DimensionDiameter readDiameter)
                same &= diameter.AngleVertex==readDiameter.AngleVertex && diameter.LeaderLength==readDiameter.LeaderLength;
        }
        if(expected is MText original && decoded is MText returned) {
            same &= original.HorizontalWidth==returned.HorizontalWidth && original.VerticalHeight==returned.VerticalHeight &&
                original.RectangleHeight==returned.RectangleHeight && original.BackgroundFillFlags==returned.BackgroundFillFlags;
            if((original.BackgroundFillFlags & (BackgroundFillFlags.UseBackgroundFillColor|BackgroundFillFlags.TextFrame))!=0)
                same &= original.BackgroundScale==returned.BackgroundScale && original.BackgroundColor.Equals(returned.BackgroundColor) &&
                    original.BackgroundTransparency.Value==returned.BackgroundTransparency.Value;
            var a=original.ColumnData;var b=returned.ColumnData;
            same &= a.ColumnType==b.ColumnType;
            if(a.ColumnType!=ColumnType.NoColumns)
                same &= a.ColumnCount==b.ColumnCount && a.Width==b.Width && a.Gutter==b.Gutter &&
                    a.AutoHeight==b.AutoHeight && a.FlowReversed==b.FlowReversed && a.Heights.SequenceEqual(b.Heights);
        }
        if(!same)throw new InvalidDataException("Donor drafting geometry or text changed");
    }

    internal static void CheckMetadata(CadObject expected,CadTemplate actual)
    {
        ulong owner=actual.OwnerHandle.GetValueOrDefault();
        if(actual is CadEntityTemplate entity) {
            owner=entity.EntityMode switch {
                0 => owner,
                1 when !actual.OwnerHandle.HasValue => expected.Document?.PaperSpace.Handle??0,
                2 when !actual.OwnerHandle.HasValue => expected.Document?.ModelSpace.Handle??0,
                _ => throw new InvalidDataException("Donor entity ownership mode changed")
            };
        }
        if(owner!=(expected.Owner?.Handle??0) ||
            actual.XDictHandle.GetValueOrDefault()!=(expected.XDictionary?.Handle??0) ||
            !actual.ReactorsHandles.SetEquals(expected.Reactors.Select(r=>r.Handle)))
            throw new InvalidDataException("Donor object ownership, dictionary or reactors changed");
        var expectedData=expected.ExtendedData.ToArray();
        if(!actual.EDataTemplate.Keys.SequenceEqual(expectedData.Select(e=>e.Key.Handle)) ||
            actual.EDataTemplateByAppName.Count!=0)
            throw new InvalidDataException("Donor object application data bindings changed");
        foreach(var entry in expectedData) {
            var records=actual.EDataTemplate[entry.Key.Handle];
            if(records.Count!=entry.Value.Records.Count ||
                records.Where((r,i)=>!SameRecord(r,entry.Value.Records[i])).Any())
                throw new InvalidDataException("Donor object extended data changed");
        }
    }

    private static bool SameRecord(ExtendedDataRecord a,ExtendedDataRecord b)
    {
        if(a.Code!=b.Code || a.RawValue?.GetType()!=b.RawValue?.GetType())return false;
        if(a.RawValue is byte[] bytes)return bytes.SequenceEqual((byte[])b.RawValue);
        if(a.RawValue is double number)return BitConverter.DoubleToInt64Bits(number)==BitConverter.DoubleToInt64Bits((double)b.RawValue);
        return Equals(a.RawValue,b.RawValue);
    }

    internal static void CheckBlockReferences(ACadVersion version,BlockRecord expected,CadBlockRecordTemplate actual,IReadOnlySet<ulong> omitted=null)
    {
        var decoded=actual.CadObject;
        string storedName=expected.PreservedDwgName ?? (expected.IsAnonymous?expected.Name.Substring(0,2):
            expected.Layout!=null?new string(expected.Name.Where(c=>!char.IsDigit(c)).ToArray()):expected.Name);
        const BlockTypeFlags storedFlags=BlockTypeFlags.Anonymous|BlockTypeFlags.XRef|BlockTypeFlags.XRefOverlay;
        if(actual.RawRecordName!=storedName || actual.RawHasAttributes!=expected.HasAttributes ||
            (decoded.Flags & storedFlags)!=(expected.Flags & storedFlags))
            throw new InvalidDataException($"Donor block name or flags changed at {expected.Handle:X}: name={actual.RawRecordName!=storedName}, attributes={actual.RawHasAttributes!=expected.HasAttributes}, flags={(decoded.Flags & storedFlags)!=(expected.Flags & storedFlags)}");
        if(decoded.BlockEntity.BasePoint!=expected.BlockEntity.BasePoint ||
            (decoded.BlockEntity.XRefPath??"")!=(expected.BlockEntity.XRefPath??"") ||
            (decoded.BlockEntity.Comments??"")!=(expected.BlockEntity.Comments??"") ||
            decoded.IsUnloaded!=expected.IsUnloaded ||
            !(decoded.Preview??Array.Empty<byte>()).SequenceEqual(expected.Preview??Array.Empty<byte>()))
            throw new InvalidDataException("Donor block properties changed");
        if(version>=ACadVersion.AC1021 && (decoded.Units!=expected.Units ||
            decoded.CanScale!=expected.CanScale || decoded.IsExplodable!=expected.IsExplodable))
            throw new InvalidDataException("Donor block units or options changed");
        if(actual.BeginBlockHandle.GetValueOrDefault()!=expected.BlockEntity.Handle ||
            actual.EndBlockHandle.GetValueOrDefault()!=expected.BlockEnd.Handle ||
            actual.LayoutHandle.GetValueOrDefault()!=(expected.Layout?.Handle??0))
            throw new InvalidDataException("Donor block boundary or layout reference changed");
        var entities=expected.Entities.Select(e=>e.Handle).Where(h=>!(omitted?.Contains(h)??false)).ToArray();
        if(version==ACadVersion.AC1015) {
            if(actual.FirstEntityHandle.GetValueOrDefault()!=entities.FirstOrDefault() ||
                actual.LastEntityHandle.GetValueOrDefault()!=entities.LastOrDefault())
                throw new InvalidDataException("Donor legacy block endpoints changed");
        } else if(!actual.OwnedObjectsHandlers.SetEquals(entities) ||
            actual.OwnedReferenceOrder==null || !actual.OwnedReferenceOrder.SequenceEqual(entities)) {
            throw new InvalidDataException("Donor block entity references changed");
        }
    }

    internal static Sections Select(ACadVersion version, byte[] serialized,
        IReadOnlyDictionary<ulong,long> map, IReadOnlyCollection<ulong> selected, int maximumBytes)
    {
        Validate(version, selected, maximumBytes);
        if(serialized.Length > maximumBytes) throw new InvalidDataException("Donor byte budget exceeded");
        using var objects = new LimitedStream(maximumBytes);
        if(version >= ACadVersion.AC1018) objects.Write(new byte[]{0xca,0x0d,0,0});
        var offsets = new Dictionary<ulong,long>();
        var ranges = new List<(long Start,long End)>();
        foreach(var handle in selected.OrderBy(h=>h)) {
            if(!map.TryGetValue(handle,out var start) || start < (version>=ACadVersion.AC1018?4:0) || start>=serialized.Length)
                throw new InvalidDataException("Selected donor handle missing or outside object section");
            using var input = new MemoryStream(serialized,false);
            var reader = DwgStreamReaderBase.GetStreamHandler(version,input);
            reader.Position=start;
            long size=reader.ReadModularShort();
            if(version>=ACadVersion.AC1024) reader.ReadModularChar();
            long end=checked(reader.Position+size);
            if(size<=0 || end>serialized.Length-2 || ranges.Any(r=>start<r.End && end+2>r.Start))
                throw new InvalidDataException("Invalid or overlapping donor record");
            ushort actual=BinaryPrimitives.ReadUInt16LittleEndian(serialized.AsSpan(checked((int)end),2));
            if(actual!=CRC8StreamHandler.GetCRCValue(0xc0c1,serialized,start,end-start))
                throw new InvalidDataException("Donor record CRC mismatch");
            ranges.Add((start,end+2));
            offsets.Add(handle,objects.Position);
            objects.Write(serialized.AsSpan(checked((int)start),checked((int)(end+2-start))));
        }
        using var handles = new LimitedStream(maximumBytes);
        new DwgHandleWriter(version,handles,offsets).Write();
        if(objects.Length+handles.Length>maximumBytes)throw new InvalidDataException("Donor byte budget exceeded");
        return new Sections(objects.ToArray(),handles.ToArray());
    }

    private static void Validate(ACadVersion version,IReadOnlyCollection<ulong> selected,int maximumBytes)
    {
        if(version is not (ACadVersion.AC1015 or ACadVersion.AC1018 or ACadVersion.AC1021 or
            ACadVersion.AC1024 or ACadVersion.AC1027 or ACadVersion.AC1032))
            throw new NotSupportedException("Unqualified donor version");
        if(maximumBytes<=0 || maximumBytes>256*1024*1024)throw new ArgumentOutOfRangeException(nameof(maximumBytes));
        if(selected==null || selected.Count==0 || selected.Count>128 || selected.Any(h=>h==0) ||
            selected.Distinct().Count()!=selected.Count)throw new InvalidDataException("Invalid selected donor handles");
    }

    private sealed class LimitedStream(int limit) : MemoryStream
    {
        private void Check(long end) { if(end<0 || end>limit)throw new InvalidDataException("Donor byte budget exceeded"); }
        public override void Write(byte[] bytes,int offset,int count) { Check(checked(Position+count));base.Write(bytes,offset,count); }
        public override void Write(ReadOnlySpan<byte> bytes) { Check(checked(Position+bytes.Length));base.Write(bytes); }
        public override void WriteByte(byte value) { Check(checked(Position+1));base.WriteByte(value); }
        public override void SetLength(long value) { Check(value);base.SetLength(value); }
    }
}
