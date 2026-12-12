using System;
using System.IO;
using System.Linq;
using ACadSharp;
using ACadSharp.Entities;
using ACadSharp.Tables;
using CSMath;

// Typed edit restrictions. This is necessary but not sufficient for publication:
// the raw source and protected-container transaction must also be qualified.
internal static class AnnotationEditPolicy
{
    internal static AnnotationIdentity.Match Require(CadDocument document,ulong cloudHandle)
    {
        var match=AnnotationIdentity.Find(document,cloudHandle)
            ?? throw new InvalidDataException("Annotation identity is not uniquely recognized");
        if(match.HasProtectedMetadata)throw new InvalidDataException("Annotation has protected associations or application data");
        Entity[] entities=match.IsGrouped
            ? new Entity[]{match.Cloud,match.Note,match.Reference,match.Block.BlockEntity,match.Block.BlockEnd}
            : new Entity[]{match.Cloud,match.Note};
        foreach(var entity in entities) {
            var layer=entity.Layer;
            if(layer==null || !ReferenceEquals(layer.Document,document) ||
                !layer.IsOn || (layer.Flags&(LayerFlags.Frozen|LayerFlags.Locked|LayerFlags.XrefDependent))!=0 ||
                entity.IsInvisible || entity.HasProxyGeometries)
                throw new InvalidDataException("Annotation is hidden, locked, external or has proxy geometry");
        }
        var cloud=match.Cloud;
        if(cloud.Normal!=XYZ.AxisZ || cloud.Elevation!=0 || cloud.Thickness!=0 || cloud.ConstantWidth!=0 ||
            cloud.Vertices.Any(v=>v.StartWidth!=0 || v.EndWidth!=0 || v.Id!=0 ||
                !double.IsFinite(v.Location.X) || !double.IsFinite(v.Location.Y)) ||
            match.Note.Normal!=XYZ.AxisZ || match.Note.InsertPoint.Z!=0)
            throw new InvalidDataException("Annotation requires unsupported coordinate or width preservation");
        return match;
    }
}
