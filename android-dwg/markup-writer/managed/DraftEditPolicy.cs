using System;
using System.Linq;
using ACadSharp;
using ACadSharp.Entities;
using ACadSharp.Tables;
using CSMath;
using ACadSharp.XData;
using System.Collections.Generic;

// Recognition is not publication authorization. Transactions must also prove
// source identity, raw metadata preservation and retained object references.
internal static class DraftEditPolicy
{
    internal static bool Deletable(CadDocument document,Entity entity)
        =>Primitive(document,entity) || LinearDimension(document,entity,out _);
    private static bool Common(CadDocument document,Entity entity,bool allowData=false)
    {
        if(entity==null || !ReferenceEquals(entity.Owner,document.ModelSpace) ||
            entity.Handle==0 || entity.Handle>long.MaxValue || entity.XDictionary!=null ||
            entity.Reactors.Any() || (!allowData && entity.ExtendedData.Any()) || entity.IsInvisible ||
            entity.HasProxyGeometries || entity.BookColor!=null ||
            entity.Color.IsTrueColor || !AnnotationGeometry.ValidColor(entity.Color.Index) ||
            entity.DwgShadowFlags!=0 || entity.DwgVisualStyle1.HasValue ||
            entity.DwgVisualStyle2.HasValue || entity.DwgVisualStyle3.HasValue)
            return false;
        var layer=entity.Layer;
        if(layer==null || !ReferenceEquals(layer.Document,document) || !layer.IsOn ||
            (layer.Flags&(LayerFlags.Frozen|LayerFlags.Locked|LayerFlags.XrefDependent))!=0)return false;
        return true;
    }
    internal static bool Primitive(CadDocument document,Entity entity)
    {
        if(!Common(document,entity))return false;
        static bool Point(XYZ p)=>p.Z==0 && double.IsFinite(p.X) && double.IsFinite(p.Y);
        static bool Normal(XYZ p)=>p==XYZ.AxisZ || p==XYZ.Zero;
        return entity switch {
            Line line=>Point(line.StartPoint) && Point(line.EndPoint) &&
                line.StartPoint!=line.EndPoint && line.Thickness==0 && Normal(line.Normal),
            LwPolyline poly=>poly.Vertices.Count is >=2 and <=256 &&
                (!poly.IsClosed || poly.Vertices.Count>=3) && poly.ConstantWidth==0 &&
                poly.Elevation==0 && poly.Thickness==0 && Normal(poly.Normal) &&
                poly.Vertices.All(v=>v.Bulge==0 && v.StartWidth==0 && v.EndWidth==0 &&
                    v.Id==0 && double.IsFinite(v.Location.X) && double.IsFinite(v.Location.Y)) &&
                poly.Vertices.Zip(poly.Vertices.Skip(1)).All(pair=>pair.First.Location!=pair.Second.Location),
            _=>false
        };
    }

    internal static Dictionary<BlockRecord,int> BlockReferences(CadDocument document)
    {
        var counts=new Dictionary<BlockRecord,int>(ReferenceEqualityComparer.Instance);
        foreach(var entity in document.BlockRecords.SelectMany(b=>b.Entities)) {
            var block=entity switch {Dimension d=>d.Block,Insert i=>i.Block,_=>null};
            if(block!=null)counts[block]=counts.TryGetValue(block,out int count)?count+1:1;
        }
        return counts;
    }

    internal static bool LinearDimension(CadDocument document,Entity entity,out double height,
        IReadOnlyDictionary<BlockRecord,int> blockReferences=null)
    {
        height=0;
        if(entity is not DimensionAligned dimension || !Common(document,entity,true) ||
            dimension.Normal!=XYZ.AxisZ || dimension.FirstPoint.Z!=0 || dimension.SecondPoint.Z!=0 ||
            !double.IsFinite(dimension.FirstPoint.X) || !double.IsFinite(dimension.FirstPoint.Y) ||
            !double.IsFinite(dimension.SecondPoint.X) || !double.IsFinite(dimension.SecondPoint.Y) ||
            dimension.FirstPoint==dimension.SecondPoint)return false;
        var data=dimension.ExtendedData.ToArray();
        if(data.Length>0) {
            if(data.Length!=1 || data[0].Key.Name!=AppId.DefaultName)return false;
            var records=data[0].Value.Records;
            if(records.Count!=13 || records[0] is not ExtendedDataString name || name.Value!="DSTYLE" ||
                records[1] is not ExtendedDataControlString open || open.IsClosing ||
                records[12] is not ExtendedDataControlString close || !close.IsClosing)return false;
            short[] keys={75,76,142,140,40};
            for(int i=0;i<5;i++) {
                if(records[2+i*2] is not ExtendedDataInteger16 key || key.Value!=keys[i])return false;
                if(i<2 ? records[3+i*2] is not ExtendedDataInteger16 :
                    records[3+i*2] is not ExtendedDataReal real || !double.IsFinite(real.Value))return false;
            }
        }
        var block=dimension.Block;
        static bool Protected(CadObject value)=>value==null || value.XDictionary!=null ||
            value.Reactors.Any() || value.ExtendedData.Any();
        if(block==null || !ReferenceEquals(block.Document,document) || !block.IsAnonymous ||
            block.IsUnloaded || Protected(block) || Protected(block.BlockEntity) || Protected(block.BlockEnd) ||
            block.Entities.Count is <4 or >12)return false;
        // Removing/replacing a display must never affect a second dimension or INSERT.
        blockReferences??=BlockReferences(document);
        int references=blockReferences.TryGetValue(block,out int count)?count:0;
        if(references!=1)return false;
        int texts=0;
        foreach(var child in block.Entities) {
            if(Protected(child) || child.IsInvisible || child.HasProxyGeometries)return false;
            if(child is MText text) {texts++;height=text.Height;}
            else if(child is not Line)return false;
        }
        return texts==1 && double.IsFinite(height) && height>0;
    }
}
