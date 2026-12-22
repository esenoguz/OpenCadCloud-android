using System;
using System.Linq;
using ACadSharp;
using ACadSharp.Blocks;
using ACadSharp.Entities;
using ACadSharp.Tables;
using CSMath;

// Typed recognition of the owned annotation contract. This does not prove raw
// source completeness or authorize writes; callers must recheck at transaction time.
internal static class AnnotationIdentity
{
    internal sealed record Match(LwPolyline Cloud,MText Note,BlockRecord Block,Insert Reference)
    {
        internal bool IsGrouped=>Block!=null;
        internal bool HasProtectedMetadata=>Protected(Cloud)||Protected(Note)||
            (Block!=null && (Protected(Block)||Protected(Block.BlockEntity)||Protected(Block.BlockEnd)||Protected(Reference)));
    }

    internal static Match Find(CadDocument document,ulong cloudHandle)
    {
        ArgumentNullException.ThrowIfNull(document);
        if(cloudHandle==0 || cloudHandle==ulong.MaxValue ||
            !document.TryGetCadObject(cloudHandle,out LwPolyline cloud) ||
            !document.TryGetCadObject(cloudHandle+1,out MText note) ||
            !cloud.IsClosed || cloud.Vertices.Count!=32 ||
            cloud.Vertices.Any(v=>!double.IsFinite(v.Bulge)||Math.Abs(v.Bulge-.414213562373095)>1e-8) ||
            !(note.Value??"").StartsWith(@"{\fArial|b0|i0;\W1;\Q0;",StringComparison.Ordinal))return null;
        var model=document.ModelSpace;
        bool InModel(Entity entity)=>ReferenceEquals(entity.Owner,model) && model.Entities.Count(e=>ReferenceEquals(e,entity))==1;
        if(InModel(cloud) && InModel(note))return new(cloud,note,null,null);
        if(cloud.Owner is not BlockRecord block || !ReferenceEquals(note.Owner,block) ||
            !block.Name.StartsWith("CGMARKUP_",StringComparison.Ordinal) ||
            !ReferenceEquals(block.Owner,document.BlockRecords) ||
            document.BlockRecords.Count(b=>ReferenceEquals(b,block))!=1 ||
            block.Entities.Count!=2 || !block.Entities.SequenceEqual(new Entity[]{cloud,note}) ||
            block.BlockEntity.Handle==0 || block.BlockEnd.Handle==0 || block.BlockEntity.Handle==block.BlockEnd.Handle ||
            !ReferenceEquals(block.BlockEntity.Owner,block) || !ReferenceEquals(block.BlockEnd.Owner,block) ||
            block.BlockEntity.BasePoint!=XYZ.Zero || block.IsUnloaded ||
            (block.Flags&(BlockTypeFlags.XRef|BlockTypeFlags.XRefOverlay|BlockTypeFlags.XRefDependent))!=0)return null;
        // Count references in every loaded block, including paper space and nested blocks.
        var references=document.BlockRecords.SelectMany(b=>b.Entities).OfType<Insert>()
            .Where(i=>ReferenceEquals(i.Block,block)).Take(2).ToArray();
        if(references.Length!=1)return null;
        var reference=references[0];
        if(!InModel(reference) || reference.InsertPoint!=XYZ.Zero || reference.Normal!=XYZ.AxisZ ||
            reference.XScale!=1 || reference.YScale!=1 || reference.ZScale!=1 || reference.Rotation!=0 ||
            reference.HasAttributes || reference.RowCount!=1 || reference.ColumnCount!=1)return null;
        return new(cloud,note,block,reference);
    }

    private static bool Protected(CadObject value)=>value.XDictionary!=null || value.Reactors.Any() || value.ExtendedData.Any();
}
