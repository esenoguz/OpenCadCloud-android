using System;
using System.Collections.Generic;
using System.IO;
using System.Linq;
using ACadSharp;

// Immutable reference projection, not a serialized donor or publication permission.
// Never call collection.Remove on the source merely to discover resulting order.
internal static class AnnotationDeletion
{
    internal sealed record Plan(ulong Model,ulong BlockControl,IReadOnlyList<ulong> Removed,
        IReadOnlyList<ulong> BeforeModel,IReadOnlyList<ulong> AfterModel,
        IReadOnlyList<ulong> BeforeBlocks,IReadOnlyList<ulong> AfterBlocks);

    internal static Plan Prepare(CadDocument document,ulong cloudHandle)
    {
        var identity=AnnotationEditPolicy.Require(document,cloudHandle);
        var beforeModel=document.ModelSpace.Entities.Select(e=>e.Handle).ToArray();
        var beforeBlocks=document.BlockRecords.Select(b=>b.Handle).ToArray();
        var removed=identity.IsGrouped
            ? new[]{identity.Cloud.Handle,identity.Note.Handle,identity.Block.Handle,identity.Block.BlockEntity.Handle,
                identity.Block.BlockEnd.Handle,identity.Reference.Handle}
            : new[]{identity.Cloud.Handle,identity.Note.Handle};
        if(removed.Any(h=>h==0) || removed.Distinct().Count()!=removed.Length ||
            beforeModel.Distinct().Count()!=beforeModel.Length || beforeBlocks.Distinct().Count()!=beforeBlocks.Length)
            throw new InvalidDataException("Annotation deletion identities are ambiguous");
        var modelRemoved=identity.IsGrouped?new[]{identity.Reference.Handle}:removed;
        if(modelRemoved.Any(h=>beforeModel.Count(v=>v==h)!=1))
            throw new InvalidDataException("Annotation model reference changed");
        var afterModel=beforeModel.Where(h=>!modelRemoved.Contains(h)).ToArray();
        var afterBlocks=identity.IsGrouped?beforeBlocks.Where(h=>h!=identity.Block.Handle).ToArray():beforeBlocks.ToArray();
        return new(document.ModelSpace.Handle,document.BlockRecords.Handle,Array.AsReadOnly(removed),
            Array.AsReadOnly(beforeModel),Array.AsReadOnly(afterModel),Array.AsReadOnly(beforeBlocks),Array.AsReadOnly(afterBlocks));
    }
}
