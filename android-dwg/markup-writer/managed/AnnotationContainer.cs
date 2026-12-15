using System;
using System.IO;
using System.Collections.Generic;
using System.Text;
using ACadSharp;

internal static partial class ContainerWriter
{
    internal static void StageDraftUpdate(string input,string output,DraftCandidate candidate)
        =>StageDraftChange(input,output,candidate,4);

    internal static void StageDraftDelete(string input,string output,DraftCandidate candidate)
        =>StageDraftChange(input,output,candidate,5);

    private static void StageDraftChange(string input,string output,DraftCandidate candidate,int operation)
    {
        ArgumentNullException.ThrowIfNull(candidate);
        if(candidate.Operation!=operation || operation==5 && candidate.Version==ACadVersion.AC1015 && candidate.Links==null)
            throw new InvalidDataException("Draft operation or link plan mismatch");
        if(string.Equals(Path.GetFullPath(input),Path.GetFullPath(output),
            OperatingSystem.IsWindows()?StringComparison.OrdinalIgnoreCase:StringComparison.Ordinal))
            throw new IOException("Output must be a new file");
        candidate.VerifySource(input);
        var donor=candidate.CopyDonor();
        var sections=new Dictionary<string,byte[]> {
            ["AcDb:AcDbObjects"]=donor.Objects,["AcDb:Handles"]=donor.Handles
        };
        var block=new BlockChange(Array.Empty<ulong>(),false,false,candidate.BlockControl,
            System.Linq.Enumerable.ToArray(candidate.AddedHandles),operation==4?candidate.Target:0,candidate.Block);
        SaveCore(input,null,output,candidate.Next,operation,candidate.Target,0,0,block,candidate.Version==ACadVersion.AC1015,sections,candidate.Version,
            candidate.Links==null?(_,_)=>Array.Empty<ulong>():candidate.Links.Apply);
        candidate.VerifySource(input);
    }
    internal static void StagePrimitive(string input,string output,DraftAddition addition)
    {
        ArgumentNullException.ThrowIfNull(addition);
        if(string.Equals(Path.GetFullPath(input),Path.GetFullPath(output),
            OperatingSystem.IsWindows()?StringComparison.OrdinalIgnoreCase:StringComparison.Ordinal))
            throw new IOException("Output must be a new file");
        addition.VerifySource(input);
        var donor=addition.CopyDonor();
        var sections=new Dictionary<string,byte[]> {
            ["AcDb:AcDbObjects"]=donor.Objects,["AcDb:Handles"]=donor.Handles
        };
        var block=new BlockChange(Array.Empty<ulong>(),false,false,addition.BlockControl,
            System.Linq.Enumerable.ToArray(addition.AddedHandles),addition.Handle,addition.Block);
        SaveCore(input,null,output,addition.Next,3,0,addition.AddedLayer,addition.LayerControl,block,addition.Version==ACadVersion.AC1015,
            sections,addition.Version,addition.Links==null?null:addition.Links.Apply);
        addition.VerifySource(input);
    }
    internal static void StageAddition(string input,string output,AnnotationAddition addition)
    {
        ArgumentNullException.ThrowIfNull(addition);
        var group=addition.Group;
        if(group.Version==ACadVersion.AC1015 && addition.Links==null)
            throw new InvalidDataException("AC1015 addition requires a verified tail link plan");
        if(string.Equals(Path.GetFullPath(input),Path.GetFullPath(output),
            OperatingSystem.IsWindows()?StringComparison.OrdinalIgnoreCase:StringComparison.Ordinal))
            throw new IOException("Output must be a new file");
        addition.VerifySource(input);
        var donor=addition.CopyDonor();
        var sections=new Dictionary<string,byte[]> {
            ["AcDb:AcDbObjects"]=donor.Objects,["AcDb:Handles"]=donor.Handles
        };
        var block=new BlockChange(new[]{group.Block,group.Begin,group.End,group.Reference},
            true,false,group.Control,Array.Empty<ulong>(),0,0);
        SaveCore(input,null,output,addition.Next,0,addition.Cloud,addition.AddedLayer,addition.LayerControl,block,group.Version==ACadVersion.AC1015,sections,group.Version,
            addition.Links==null?null:addition.Links.Apply);
        addition.VerifySource(input);
    }
    // Staging only: the caller still owns atomic publication/rollback. This entry
    // accepts only an immutable candidate built from a fingerprint-bound source,
    // not arbitrary donors or fabricated legacy JSON property proofs.
    internal static void StageGroupedUpdate(string input,string output,AnnotationCandidate candidate)
        => StageGroupedChange(input,output,candidate,1);

    internal static void StageGroupedDelete(string input,string output,AnnotationCandidate candidate)
        => StageGroupedChange(input,output,candidate,2);

    internal static void StageDelete(string input,string output,AnnotationCandidate candidate)
    {
        ArgumentNullException.ThrowIfNull(candidate);
        if(candidate.Group!=null) {StageGroupedDelete(input,output,candidate);return;}
        if(candidate.Operation!=2 || candidate.UngroupedDeletionVersion is not
            (ACadVersion.AC1015 or ACadVersion.AC1018 or ACadVersion.AC1021 or ACadVersion.AC1024 or ACadVersion.AC1027 or ACadVersion.AC1032))
            throw new InvalidDataException("Unbound ungrouped deletion");
        bool ac15=candidate.UngroupedDeletionVersion==ACadVersion.AC1015;
        if(ac15 && candidate.Links==null)throw new InvalidDataException("Missing AC1015 deletion links");
        if(string.Equals(Path.GetFullPath(input),Path.GetFullPath(output),
            OperatingSystem.IsWindows()?StringComparison.OrdinalIgnoreCase:StringComparison.Ordinal))
            throw new IOException("Output must be a new file");
        candidate.VerifySource(input);
        var donor=candidate.CopyDonor();
        var sections=new Dictionary<string,byte[]> {
            ["AcDb:AcDbObjects"]=donor.Objects,["AcDb:Handles"]=donor.Handles
        };
        var block=new BlockChange(Array.Empty<ulong>(),false,false,0,Array.Empty<ulong>(),0,0);
        SaveCore(input,null,output,0,2,candidate.Target,0,0,block,ac15,sections,candidate.UngroupedDeletionVersion,
            candidate.Links==null?null:candidate.Links.Apply);
        candidate.VerifySource(input);
    }

    private static void StageGroupedChange(string input,string output,AnnotationCandidate candidate,int operation)
    {
        ArgumentNullException.ThrowIfNull(candidate);
        var group=candidate.Group;
        if(candidate.Operation!=operation || group==null)
            throw new InvalidDataException("Prepared grouped operation mismatch");
        if((operation==2 || candidate.Upgraded) && group.Version==ACadVersion.AC1015 && candidate.Links==null)
            throw new InvalidDataException("AC1015 deletion requires verified neighbor link patches");
        if(string.Equals(Path.GetFullPath(input),Path.GetFullPath(output),
            OperatingSystem.IsWindows()?StringComparison.OrdinalIgnoreCase:StringComparison.Ordinal))
            throw new IOException("Output must be a new file");
        candidate.VerifySource(input);
        var donor=candidate.CopyDonor();
        var sections=new Dictionary<string,byte[]> {
            ["AcDb:AcDbObjects"]=donor.Objects,["AcDb:Handles"]=donor.Handles
        };
        var block=new BlockChange(new[]{group.Block,group.Begin,group.End,group.Reference},
            candidate.Upgraded,!candidate.Upgraded,group.Control,Array.Empty<ulong>(),0,0);
        Encoding.RegisterProvider(CodePagesEncodingProvider.Instance);
        // Existing-group update replaces only cloud/note; upgrade additionally
        // appends four reserved group records and projects model/control refs.
        // Deletion removes the six owned mappings. AC1015 deletion/upgrade
        // require source-derived survivor link patches.
        SaveCore(input,null,output,candidate.Next,operation,candidate.Target,0,0,block,
            group.Version==ACadVersion.AC1015,sections,group.Version,candidate.Links==null?null:candidate.Links.Apply);
        candidate.VerifySource(input);
    }
}
