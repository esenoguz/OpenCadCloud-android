using System;
using System.IO;
using System.Linq;
using ACadSharp;
using ACadSharp.Entities;
using ACadSharp.Tables;

// Geometry preparation only. A source-bound transaction must allocate the new
// display block and validate the delta before publishing any record.
internal static class DraftDimensionUpdate
{
    internal static void CheckProtectedFields(DimensionAligned source,ACadSharp.IO.Templates.CadDimensionTemplate candidate)
    {
        if(candidate.CadObject is not DimensionAligned changed || source.Handle!=changed.Handle || source.GetType()!=changed.GetType())
            throw new InvalidDataException("Dimension update identity changed");
        var saved=(DimensionAligned)changed.Clone();var block=candidate.BlockHandle;
        var data=candidate.EDataTemplate.ToArray();
        try {
            CopyGeometry(source,changed);candidate.BlockHandle=source.Block.Handle;
            candidate.EDataTemplate.Clear();
            foreach(var entry in source.ExtendedData)candidate.EDataTemplate.Add(entry.Key.Handle,entry.Value.Records);
            SelectedDonor.CheckEntityFields(source,candidate);
        } finally {
            CopyGeometry(saved,changed);candidate.BlockHandle=block;candidate.EDataTemplate.Clear();
            foreach(var entry in data)candidate.EDataTemplate.Add(entry.Key,entry.Value);
        }
    }
    internal static DimensionAligned CreateGeometry(CadDocument document,DraftRequest request,string blockName)
    {
        if(request.Operation!=4 || !document.TryGetCadObject(request.Target,out DimensionAligned source) ||
            !DraftEditPolicy.LinearDimension(document,source,out _) ||
            request.Kind!=(source is DimensionLinear?DraftKind.Linear:DraftKind.Aligned))
            throw new InvalidDataException("Dimension update target/type is not editable");
        var text=source.Block.Entities.OfType<MText>().Single();
        if(text.Style==null || !ReferenceEquals(text.Style.Document,document) ||
            source.Style==null || !ReferenceEquals(source.Style.Document,document) ||
            document.BlockRecords.Contains(blockName))
            throw new InvalidDataException("Dimension update style binding or block name changed");
        return (DimensionAligned)DraftDimension.Create(request,source.Layer,source.Style,text.Style,blockName);
    }

    // Deliberately excludes identity, owner, layer, style, line type, weight,
    // transparency, material, plot style, flags and the old display block.
    internal static void CopyGeometry(DimensionAligned prepared,DimensionAligned target)
    {
        if(prepared.GetType()!=target.GetType())throw new InvalidDataException("Dimension type changed");
        target.FirstPoint=prepared.FirstPoint;target.SecondPoint=prepared.SecondPoint;
        target.DefinitionPoint=prepared.DefinitionPoint;target.TextMiddlePoint=prepared.TextMiddlePoint;
        target.Color=prepared.Color;
        if(prepared is DimensionLinear linear && target is DimensionLinear changed)changed.Rotation=linear.Rotation;
    }
}
