using System;
using System.Text;
using System.IO;
using ACadSharp.IO.Templates;
using ACadSharp;

// Source-bound intermediate candidate. Original-byte replacement proofs and the
// final container gate are still required; this class cannot publish a DWG.
internal sealed class AnnotationCandidate
{
    private readonly SourceRecordSnapshot source;
    private readonly SelectedDonor.Sections donor;
    internal int Operation {get;}
    internal bool Upgraded {get;private init;}
    internal ulong Next {get;private init;}
    internal ulong Target {get;}
    internal sealed record GroupBinding(ACadVersion Version,ulong Block,ulong Begin,ulong End,ulong Reference,ulong Control);
    internal GroupBinding Group {get;}
    internal ACadVersion UngroupedDeletionVersion {get; private init;}
    internal Ac15DeletionLinks Links {get;}
    private AnnotationCandidate(SourceRecordSnapshot source,SelectedDonor.Sections donor,int operation,ulong target,GroupBinding group=null,Ac15DeletionLinks links=null)
    {this.source=source;this.donor=donor;Operation=operation;Target=target;Group=group;Links=links;}

    internal static AnnotationCandidate Update(string input,CadDocument document,ulong target,
        double x,double y,double width,double height,string text,int color,int maximumBytes)
    {
        if(!AnnotationEditPolicy.Require(document,target).IsGrouped)
            return Upgrade(input,document,target,x,y,width,height,text,color,maximumBytes);
        var source=Capture(input,document,target,maximumBytes);
        var donor=AnnotationUpdate.PrepareGrouped(document,target,x,y,width,height,text,color,
            Encoding.GetEncoding(source.CodePage),maximumBytes);
        SelectedDonor.ReadBackAnnotationUpdate(document,donor,target,Encoding.GetEncoding(source.CodePage));
        var match=AnnotationEditPolicy.Require(document,target);
        source.VerifySource(input);
        return new(source,donor,1,target,new(document.Header.Version,match.Block.Handle,
            match.Block.BlockEntity.Handle,match.Block.BlockEnd.Handle,match.Reference.Handle,document.BlockRecords.Handle));
    }

    private static AnnotationCandidate Upgrade(string input,CadDocument document,ulong target,
        double x,double y,double width,double height,string text,int color,int maximumBytes)
    {
        var selected=new[]{document.ModelSpace.Handle,document.BlockRecords.Handle,target,target+1};
        var source=SourceRecordSnapshot.Capture(input,document,selected,maximumBytes);
        source.RequireUneditedPreservation(document,maximumBytes);
        var encoding=Encoding.GetEncoding(source.CodePage);
        var original=SelectedDonor.ReadBack(document,source.CopyRecords(),selected,encoding);
        var reservation=SourceHandleReservation.Capture(input,4);
        source.VerifySource(input);
        var links=document.Header.Version==ACadVersion.AC1015?
            Ac15DeletionLinks.PrepareUpgrade(input,document,target,reservation.First+3,maximumBytes):null;
        var group=AnnotationUpgrade.Promote(document,target,reservation.First);
        if(document.Header.HandleSeed!=reservation.Next)throw new InvalidDataException("Upgrade seed changed");
        AnnotationUpgrade.CheckTransfer(group.Cloud,(CadEntityTemplate)original[target],document.ModelSpace.Handle,group.Block.Handle);
        AnnotationUpgrade.CheckTransfer(group.Note,(CadEntityTemplate)original[target+1],document.ModelSpace.Handle,group.Block.Handle);
        var donor=AnnotationUpdate.PrepareGrouped(document,target,x,y,width,height,text,color,encoding,maximumBytes,true);
        SelectedDonor.ReadBackAnnotationUpgrade(document,donor,target,encoding);
        source.VerifySource(input);reservation.VerifySource(input);
        return new(source,donor,1,target,new(document.Header.Version,group.Block.Handle,
            group.Block.BlockEntity.Handle,group.Block.BlockEnd.Handle,group.Reference.Handle,document.BlockRecords.Handle),links)
            {Upgraded=true,Next=reservation.Next};
    }

    internal static AnnotationCandidate Delete(string input,CadDocument document,ulong target,int maximumBytes)
    {
        var source=Capture(input,document,target,maximumBytes);
        var donor=SelectedDonor.BuildDeletion(document,target,Encoding.GetEncoding(source.CodePage),maximumBytes);
        var match=AnnotationEditPolicy.Require(document,target);
        var links=document.Header.Version==ACadVersion.AC1015?Ac15DeletionLinks.Prepare(input,document,target,maximumBytes):null;
        source.VerifySource(input);
        return new(source,donor,2,target,match.IsGrouped?new(document.Header.Version,match.Block.Handle,
            match.Block.BlockEntity.Handle,match.Block.BlockEnd.Handle,match.Reference.Handle,document.BlockRecords.Handle):null,links)
            {UngroupedDeletionVersion=match.IsGrouped?ACadVersion.Unknown:document.Header.Version};
    }

    private static SourceRecordSnapshot Capture(string input,CadDocument document,ulong target,int maximumBytes)
    {
        var match=AnnotationEditPolicy.Require(document,target);
        var selected=match.IsGrouped ? new[]{document.ModelSpace.Handle,document.BlockRecords.Handle,
            match.Block.Handle,match.Block.BlockEntity.Handle,match.Block.BlockEnd.Handle,
            match.Reference.Handle,match.Cloud.Handle,match.Note.Handle}
            : new[]{document.ModelSpace.Handle,match.Cloud.Handle,match.Note.Handle};
        var snapshot=SourceRecordSnapshot.Capture(input,document,selected,maximumBytes);
        snapshot.RequireUneditedPreservation(document,maximumBytes);
        snapshot.VerifySource(input);
        return snapshot;
    }

    internal void VerifySource(string input)=>source.VerifySource(input);
    internal SelectedDonor.Sections CopyDonor()=>new((byte[])donor.Objects.Clone(),(byte[])donor.Handles.Clone());
    internal SelectedDonor.Sections CopyOriginalRecords()=>source.CopyRecords();
}
