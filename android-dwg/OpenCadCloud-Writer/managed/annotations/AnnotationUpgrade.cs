using System;
using System.IO;
using System.Linq;
using ACadSharp;
using ACadSharp.Entities;
using ACadSharp.Tables;
using ACadSharp.IO.Templates;

// Mutates only a job-private model. Reserved identities must be source-bound by
// the caller; this graph helper cannot authorize or publish a drawing.
internal static class AnnotationUpgrade
{
    // The original template was decoded before the move. Permit only its owner
    // to differ, and restore it even on failure; every appearance/geometry field
    // must still match the promoted entity.
    internal static void CheckTransfer(Entity promoted,CadEntityTemplate original,ulong model,ulong block)
    {
        if(!(original.EntityMode==0 && original.OwnerHandle==model || original.EntityMode==2 && !original.OwnerHandle.HasValue) || promoted.Owner?.Handle!=block ||
            original.CadObject.Handle!=promoted.Handle || original.CadObject.GetType()!=promoted.GetType())
            throw new InvalidDataException("Annotation transfer identity or owner changed");
        var owner=original.OwnerHandle;var mode=original.EntityMode;
        try { original.OwnerHandle=block;original.EntityMode=0;SelectedDonor.CheckEntityFields(promoted,original); }
        finally { original.OwnerHandle=owner;original.EntityMode=mode; }
    }

    internal static AnnotationGeometry.Group Promote(CadDocument document,ulong target,ulong first)
    {
        var match=AnnotationEditPolicy.Require(document,target);
        if(match.IsGrouped || first==0 || first>long.MaxValue-4)
            throw new InvalidDataException("Invalid legacy annotation upgrade");
        var name=AnnotationGeometry.BlockName(first,0);
        if(document.BlockRecords.Contains(name) || Enumerable.Range(0,4).Any(i=>
            document.TryGetCadObject(first+(ulong)i,out CadObject _)))
            throw new InvalidDataException("Annotation upgrade identity collision");
        var originalEntities=document.Entities.ToArray();
        var before=originalEntities.Select(e=>e.Handle).ToArray();
        var blocks=document.BlockRecords.Select(b=>b.Handle).ToArray();
        var cloud=match.Cloud;var note=match.Note;
        var cloudLayer=cloud.Layer;var cloudLineType=cloud.LineType;
        var noteLayer=note.Layer;var noteLineType=note.LineType;var style=note.Style;
        var block=new BlockRecord(name) {Handle=first};
        block.BlockEntity.Handle=first+1;block.BlockEnd.Handle=first+2;
        var reference=new Insert(block) {Handle=first+3,Layer=cloudLayer,Color=cloud.Color};
        // Removing an entity clears its handle and clones table references.
        // Rebind exact existing tables before attaching to the new owner.
        document.Entities.Remove(cloud);document.Entities.Remove(note);
        cloud.Handle=target;note.Handle=target+1;
        cloud.Layer=cloudLayer;cloud.LineType=cloudLineType;
        note.Layer=noteLayer;note.LineType=noteLineType;note.Style=style;
        block.Entities.Add(cloud);block.Entities.Add(note);
        document.Entities.Add(reference);
        document.Entities.SetEnumerationOrder(originalEntities.Where(e=>e!=cloud && e!=note).Append(reference).ToArray());
        var upgraded=AnnotationEditPolicy.Require(document,target);
        if(!upgraded.IsGrouped || !ReferenceEquals(upgraded.Cloud,cloud) || !ReferenceEquals(upgraded.Note,note) ||
            !ReferenceEquals(note.Style,style) || !ReferenceEquals(cloud.Layer,cloudLayer) ||
            !ReferenceEquals(note.Layer,noteLayer) || !ReferenceEquals(cloud.LineType,cloudLineType) ||
            !ReferenceEquals(note.LineType,noteLineType) ||
            !document.Entities.Select(e=>e.Handle).SequenceEqual(before.Where(h=>h!=target && h!=target+1).Append(first+3)) ||
            !document.BlockRecords.Select(b=>b.Handle).SequenceEqual(blocks.Append(first)) ||
            block.Handle!=first || block.BlockEntity.Handle!=first+1 || block.BlockEnd.Handle!=first+2 || reference.Handle!=first+3)
            throw new InvalidDataException($"Annotation upgrade changed retained identities or order: {block.Handle}/{block.BlockEntity.Handle}/{block.BlockEnd.Handle}/{reference.Handle}; model={string.Join(",",document.Entities.Select(e=>e.Handle))}; blocks={string.Join(",",document.BlockRecords.Select(b=>b.Handle))}; layers={ReferenceEquals(cloud.Layer,cloudLayer)}/{ReferenceEquals(note.Layer,noteLayer)}; lines={ReferenceEquals(cloud.LineType,cloudLineType)}/{ReferenceEquals(note.LineType,noteLineType)}; style={ReferenceEquals(note.Style,style)}");
        return new(block,reference,cloud,note);
    }
}
