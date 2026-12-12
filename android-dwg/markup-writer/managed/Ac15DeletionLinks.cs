using System;
using System.IO;
using System.Linq;
using System.Text;
using System.Collections.Generic;
using ACadSharp;
using ACadSharp.IO.DWG;
using ACadSharp.IO.DWG.DwgStreamReaders;
using ACadSharp.IO.Templates;

// Source-derived bit ranges for existing explicit model-chain links. No JSON or
// regenerated neighbor records: the container independently parses each old link.
internal sealed class Ac15DeletionLinks
{
    internal sealed record Patch(ulong Handle,int Start,int End,ulong Old,ulong Value);
    internal IReadOnlyList<Patch> Patches {get;}
    internal sealed record ImplicitPatch(ulong Handle,int Flag,int Insertion,ulong Previous,ulong Next);
    private readonly ImplicitPatch[] implicitPatches;
    private Ac15DeletionLinks(Patch[] patches,ImplicitPatch[] implicitPatches=null)
    {Patches=Array.AsReadOnly(patches);this.implicitPatches=implicitPatches??Array.Empty<ImplicitPatch>();}
    internal static Ac15DeletionLinks PrepareAddition(string input,CadDocument document,ulong added,int maximumBytes)
    {
        if(document.Header.Version!=ACadVersion.AC1015 || added==0 ||
            document.TryGetCadObject(added,out CadObject _))
            throw new InvalidDataException("Invalid AC1015 addition link identity");
        var order=document.Entities.Select(e=>e.Handle).ToArray();
        if(order.Distinct().Count()!=order.Length)throw new InvalidDataException("Ambiguous AC1015 model chain");
        if(order.Length==0)return new(Array.Empty<Patch>());
        ulong tail=order[^1];
        var sections=ContainerWriter.Sections(input,out var header,new[]{"AcDb:AcDbObjects","AcDb:Handles"});
        if(header.AcadVersion!=document.Header.Version)throw new InvalidDataException("AC1015 source version mismatch");
        using var handles=new MemoryStream(sections["AcDb:Handles"],false);
        var map=new DwgHandleReader(header.AcadVersion,DwgStreamReaderBase.GetStreamHandler(header.AcadVersion,handles)).Read();
        var raw=SelectedDonor.Select(header.AcadVersion,sections["AcDb:AcDbObjects"],map,new[]{tail},maximumBytes);
        var templates=SelectedDonor.ReadBack(document,raw,new[]{tail},Encoding.GetEncoding((int)header.DrawingCodePage),captureEncoding:true);
        var entity=(CadEntityTemplate)templates[tail];
        if(entity.DwgNextStart==null || entity.DwgNextEnd==null || entity.NextEntity!=0 ||
            entity.PrevEntity!=(order.Length>1?order[^2]:0))
            throw new InvalidDataException("AC1015 addition tail chain mismatch");
        return new(new[]{new Patch(tail,checked((int)entity.DwgNextStart.Value),checked((int)entity.DwgNextEnd.Value),0,added)});
    }
    internal ulong[] Apply(Dictionary<string,byte[]> original,Dictionary<string,byte[]> expected)
    {
        foreach(var group in Patches.GroupBy(p=>p.Handle)) {
            var source=original;
            // Higher spans first: a width change cannot shift a lower source span.
            foreach(var patch in group.OrderByDescending(p=>p.Start)) {
                Ac15Container.PatchLink(source,expected,patch.Handle,patch.Start,patch.End,patch.Old,patch.Value);
                source=new Dictionary<string,byte[]>(expected);
            }
        }
        foreach(var patch in implicitPatches)
            Ac15Container.ExpandImplicitLinks(original,expected,patch.Handle,patch.Flag,patch.Insertion,patch.Previous,patch.Next);
        return Patches.Select(p=>p.Handle).Concat(implicitPatches.Select(p=>p.Handle)).Distinct().ToArray();
    }

    internal static Ac15DeletionLinks Prepare(string input,CadDocument document,ulong cloudHandle,int maximumBytes)
    {
        if(document.Header.Version!=ACadVersion.AC1015)throw new InvalidDataException("AC1015 link plan version mismatch");
        var identity=AnnotationEditPolicy.Require(document,cloudHandle);
        var removed=(identity.IsGrouped?new[]{identity.Reference.Handle}:new[]{identity.Cloud.Handle,identity.Note.Handle}).ToHashSet();
        return PrepareRemoved(input,document,removed,maximumBytes);
    }

    internal static Ac15DeletionLinks PreparePrimitive(string input,CadDocument document,ulong target,int maximumBytes)
    {
        if(!document.TryGetCadObject(target,out ACadSharp.Entities.Entity entity) || !DraftEditPolicy.Deletable(document,entity))
            throw new InvalidDataException("Invalid primitive deletion link target");
        return PrepareRemoved(input,document,new HashSet<ulong>{target},maximumBytes);
    }

    internal static Ac15DeletionLinks PrepareUpgrade(string input,CadDocument document,ulong target,ulong added,int maximumBytes)
    {
        var identity=AnnotationEditPolicy.Require(document,target);
        if(identity.IsGrouped || added==0 || document.TryGetCadObject(added,out CadObject _))
            throw new InvalidDataException("Invalid AC1015 upgrade link identity");
        return PrepareRemoved(input,document,new HashSet<ulong>{target,target+1},maximumBytes,added);
    }

    private static Ac15DeletionLinks PrepareRemoved(string input,CadDocument document,HashSet<ulong> removed,int maximumBytes,ulong appended=0)
    {
        if(document.Header.Version!=ACadVersion.AC1015)throw new InvalidDataException("AC1015 link plan version mismatch");
        var order=document.Entities.Select(e=>e.Handle).ToArray();
        if(order.Distinct().Count()!=order.Length || removed.Any(h=>!order.Contains(h)))
            throw new InvalidDataException("Ambiguous model chain");
        var kept=order.Where(h=>!removed.Contains(h)).ToArray();
        var changes=new List<(ulong Handle,bool Previous,ulong Old,ulong Value)>();
        for(int at=0;at<kept.Length;at++) {
            ulong handle=kept[at];int oldAt=Array.IndexOf(order,handle);
            ulong oldPrevious=oldAt>0?order[oldAt-1]:0,oldNext=oldAt+1<order.Length?order[oldAt+1]:0;
            ulong previous=at>0?kept[at-1]:0,next=at+1<kept.Length?kept[at+1]:appended;
            if(oldPrevious!=previous)changes.Add((handle,true,oldPrevious,previous));
            if(oldNext!=next)changes.Add((handle,false,oldNext,next));
        }
        var selected=removed.Concat(changes.Select(c=>c.Handle)).Distinct().ToArray();
        var sections=ContainerWriter.Sections(input,out var header,new[]{"AcDb:AcDbObjects","AcDb:Handles"});
        if(header.AcadVersion!=ACadVersion.AC1015)throw new InvalidDataException("AC1015 source version mismatch");
        using var handles=new MemoryStream(sections["AcDb:Handles"],false);
        var map=new DwgHandleReader(header.AcadVersion,DwgStreamReaderBase.GetStreamHandler(header.AcadVersion,handles)).Read();
        var raw=SelectedDonor.Select(header.AcadVersion,sections["AcDb:AcDbObjects"],map,selected,maximumBytes);
        var templates=SelectedDonor.ReadBack(document,raw,selected,Encoding.GetEncoding((int)header.DrawingCodePage),captureEncoding:true);
        foreach(var handle in selected) {
            var entity=(CadEntityTemplate)templates[handle];int at=Array.IndexOf(order,handle);
            if(entity.DwgNoLinksBit!=null && entity.DwgImplicitLinksStart!=null && entity.DwgPreviousStart==null && entity.DwgNextStart==null &&
                at>0 && at+1<order.Length && order[at-1]==handle-1 && order[at+1]==handle+1)
                continue; // The source model order independently proves both implicit neighbors.
            if((!removed.Contains(handle) && (entity.DwgPreviousStart==null || entity.DwgNextStart==null)) ||
                entity.PrevEntity!=(at>0?order[at-1]:0) || entity.NextEntity!=(at+1<order.Length?order[at+1]:0))
                throw new InvalidDataException($"AC1015 neighbor {handle:X}: spans {entity.DwgPreviousStart}/{entity.DwgNextStart}, links {entity.PrevEntity:X}/{entity.NextEntity:X}, index {at}, order {string.Join(",",order)}");
        }
        var patches=new List<Patch>();
        var implicitChanges=new List<ImplicitPatch>();
        foreach(var change in changes) {
            var e=(CadEntityTemplate)templates[change.Handle];
            if(e.DwgImplicitLinksStart!=null) {
                if(implicitChanges.Any(p=>p.Handle==change.Handle))continue;
                int at=Array.IndexOf(kept,change.Handle);
                implicitChanges.Add(new(change.Handle,checked((int)e.DwgNoLinksBit.Value),checked((int)e.DwgImplicitLinksStart.Value),
                    at>0?kept[at-1]:0,at+1<kept.Length?kept[at+1]:appended));continue;
            }
            patches.Add(new(change.Handle,checked((int)(change.Previous?e.DwgPreviousStart:e.DwgNextStart).Value),
                checked((int)(change.Previous?e.DwgPreviousEnd:e.DwgNextEnd).Value),change.Old,change.Value));
        }
        return new(patches.ToArray(),implicitChanges.ToArray());
    }
}
