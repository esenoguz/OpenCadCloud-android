using System;
using System.IO;
using System.Text;
using ACadSharp;
using ACadSharp.Entities;
using System.Linq;
using System.Collections.Generic;
using ACadSharp.Tables;
using ACadSharp.IO.Templates;

internal sealed class DraftCandidate
{
    private readonly SourceRecordSnapshot source;
    private readonly SelectedDonor.Sections donor;
    internal ulong Target {get;}
    internal ACadVersion Version {get;}
    internal ulong Next {get;private init;}
    internal int Operation {get;private init;}=4;
    internal Ac15DeletionLinks Links {get;private init;}
    internal IReadOnlyList<ulong> AddedHandles {get;private init;}=Array.Empty<ulong>();
    internal ulong Block {get;private init;}
    internal ulong BlockControl {get;private init;}
    private DraftCandidate(SourceRecordSnapshot source,SelectedDonor.Sections donor,ulong target,ACadVersion version)
    {this.source=source;this.donor=donor;Target=target;Version=version;}

    internal static DraftCandidate Update(string input,ReadOnlySpan<byte> payload,ulong target,int color,int maximumBytes)
    {
        var request=DraftRequest.Parse(payload,4,target,color);
        var fingerprint=SourceRecordSnapshot.Fingerprint(input);
        var document=ManagedAnnotationJob.ReadSource(input);
        if(request.Kind is DraftKind.Linear or DraftKind.Aligned)
            return UpdateDimension(input,document,request,maximumBytes,fingerprint);
        if(!document.TryGetCadObject(target,out Entity entity) || !DraftEditPolicy.Primitive(document,entity))
            throw new InvalidDataException("Draft target is not editable");
        var source=SourceRecordSnapshot.Capture(input,document,new[]{document.ModelSpace.Handle,target},maximumBytes);
        source.RequireUneditedPreservation(document,maximumBytes);
        var encoding=Encoding.GetEncoding(source.CodePage);
        var donor=DraftUpdate.PreparePrimitive(document,request,encoding,maximumBytes);
        SelectedDonor.ReadBackDraftUpdate(document,donor,target,encoding);
        source.VerifySource(input);
        if(SourceRecordSnapshot.Fingerprint(input)!=fingerprint)throw new InvalidDataException("Source changed during draft update");
        return new(source,donor,target,document.Header.Version) {Next=document.Header.HandleSeed};
    }
    internal void VerifySource(string input)=>source.VerifySource(input);

    private static DraftCandidate UpdateDimension(string input,CadDocument document,DraftRequest request,int maximumBytes,
        (string Hash,long Length) fingerprint)
    {
        var reservation=SourceHandleReservation.Capture(input,7);
        var prepared=DraftDimensionUpdate.CreateGeometry(document,request,"*D"+reservation.First.ToString("X"));
        var entity=(DimensionAligned)document.Entities.Single(e=>e.Handle==request.Target);
        var source=SourceRecordSnapshot.Capture(input,document,new[]{document.ModelSpace.Handle,document.BlockRecords.Handle,entity.Handle},maximumBytes);
        source.RequireUneditedPreservation(document,maximumBytes);
        var original=(DimensionAligned)entity.Clone();var oldBlock=entity.Block;
        var oldData=entity.ExtendedData.ToArray();
        var modelOrder=document.Entities.Select(e=>e.Handle).ToArray();
        var blockOrder=document.BlockRecords.Select(e=>e.Handle).ToArray();
        var picture=prepared.Block;
        var created=new List<CadObject>{picture,picture.BlockEntity};created.AddRange(picture.Entities);created.Add(picture.BlockEnd);
        if(created.Count!=7)throw new InvalidDataException("Unexpected updated dimension display size");
        for(int i=0;i<created.Count;i++)created[i].Handle=reservation.First+(ulong)i;
        SelectedDonor.Sections donor;
        CadDimensionTemplate decoded;
        try {
            DraftDimensionUpdate.CopyGeometry(prepared,entity);
            entity.ExtendedData.Clear();
            foreach(var entry in prepared.ExtendedData)entity.ExtendedData.Add(entry.Key.Name,entry.Value);
            entity.Block=picture;
            if(entity.Handle!=request.Target || document.Header.HandleSeed!=reservation.Next ||
                !document.Entities.Select(e=>e.Handle).SequenceEqual(modelOrder) ||
                !document.BlockRecords.Select(e=>e.Handle).SequenceEqual(blockOrder.Append(picture.Handle)) ||
                !created.Select(e=>e.Handle).SequenceEqual(Enumerable.Range(0,7).Select(i=>reservation.First+(ulong)i)))
                throw new InvalidDataException("Dimension replacement changed source identities");
            var selected=created.Select(e=>e.Handle).Concat(new[]{entity.Handle,document.ModelSpace.Handle,document.BlockRecords.Handle}).ToArray();
            var encoding=Encoding.GetEncoding(source.CodePage);
            donor=SelectedDonor.Build(document,selected,encoding,maximumBytes);
            decoded=(CadDimensionTemplate)SelectedDonor.ReadBack(document,donor,selected,encoding)[entity.Handle];
        } finally {
            DraftDimensionUpdate.CopyGeometry(original,entity);entity.Block=oldBlock;
            entity.ExtendedData.Clear();foreach(var entry in oldData)entity.ExtendedData.Add(entry.Key,entry.Value);
        }
        DraftDimensionUpdate.CheckProtectedFields(entity,decoded);
        source.VerifySource(input);reservation.VerifySource(input);
        if(SourceRecordSnapshot.Fingerprint(input)!=fingerprint)throw new InvalidDataException("Source changed during dimension update");
        return new(source,donor,request.Target,document.Header.Version) {
            Next=reservation.Next,AddedHandles=Array.AsReadOnly(created.Select(e=>e.Handle).ToArray()),
            Block=picture.Handle,BlockControl=document.BlockRecords.Handle};
    }
    internal static DraftCandidate Delete(string input,ulong target,int maximumBytes)
    {
        var fingerprint=SourceRecordSnapshot.Fingerprint(input);
        var document=ManagedAnnotationJob.ReadSource(input);
        if(!document.TryGetCadObject(target,out Entity entity) || !DraftEditPolicy.Deletable(document,entity))
            throw new InvalidDataException("Draft deletion target is not editable");
        var source=SourceRecordSnapshot.Capture(input,document,new[]{document.ModelSpace.Handle,target},maximumBytes);
        source.RequireUneditedPreservation(document,maximumBytes);
        var donor=SelectedDonor.BuildPrimitiveDeletion(document,target,Encoding.GetEncoding(source.CodePage),maximumBytes);
        var links=document.Header.Version==ACadVersion.AC1015?Ac15DeletionLinks.PreparePrimitive(input,document,target,maximumBytes):null;
        source.VerifySource(input);
        if(SourceRecordSnapshot.Fingerprint(input)!=fingerprint)throw new InvalidDataException("Source changed during draft deletion");
        return new(source,donor,target,document.Header.Version) {Operation=5,Links=links,Next=document.Header.HandleSeed};
    }
    internal SelectedDonor.Sections CopyDonor()=>new((byte[])donor.Objects.Clone(),(byte[])donor.Handles.Clone());
}
