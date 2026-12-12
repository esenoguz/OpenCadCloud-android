using System;
using System.IO;
using System.Linq;
using System.Text;
using ACadSharp;
using ACadSharp.Tables;
using ACadSharp.Entities;
using System.Collections.Generic;

internal sealed class DraftAddition
{
    private readonly SourceRecordSnapshot source;
    private readonly SourceHandleReservation reservation;
    private readonly SelectedDonor.Sections donor;
    internal ACadVersion Version {get;}
    internal ulong Handle=>reservation.First;
    internal ulong Next=>reservation.Next;
    internal Ac15DeletionLinks Links {get;}
    internal IReadOnlyList<ulong> AddedHandles {get; private init;}
    internal ulong Block {get; private init;}
    internal ulong BlockControl {get; private init;}
    private DraftAddition(SourceRecordSnapshot source,SourceHandleReservation reservation,
        SelectedDonor.Sections donor,ACadVersion version,Ac15DeletionLinks links)
    {this.source=source;this.reservation=reservation;this.donor=donor;Version=version;Links=links;}

    internal static DraftAddition PreparePrimitive(string input,ReadOnlySpan<byte> payload,int color,string layerName,int maximumBytes)
    {
        var request=DraftRequest.Parse(payload,3,0,color);
        bool dimension=request.Kind is DraftKind.Linear or DraftKind.Aligned or DraftKind.Diameter;
        var before=SourceRecordSnapshot.Fingerprint(input);
        var document=ManagedAnnotationJob.ReadSource(input);
        if(!document.Layers.TryGetValue(layerName,out var layer) || !layer.IsOn ||
            (layer.Flags&(LayerFlags.Frozen|LayerFlags.Locked|LayerFlags.XrefDependent))!=0 ||
            !document.TextStyles.TryGetValue("Standard",out var style))
            throw new InvalidDataException("Drafting requires editable layer and text style");
        var source=SourceRecordSnapshot.Capture(input,document,dimension?
            new[]{document.ModelSpace.Handle,document.BlockRecords.Handle}:new[]{document.ModelSpace.Handle},maximumBytes);
        source.RequireUneditedPreservation(document,maximumBytes);
        var reservation=SourceHandleReservation.Capture(input,dimension?8:1);
        if(SourceRecordSnapshot.Fingerprint(input)!=before)throw new InvalidDataException("Source changed during drafting decode");
        var original=document.Entities.Select(e=>e.Handle).ToArray();
        var originalBlocks=document.BlockRecords.Select(b=>b.Handle).ToArray();
        string name="*D"+reservation.First.ToString("X",System.Globalization.CultureInfo.InvariantCulture);
        DimensionStyle dimensionStyle=null;
        if(dimension && !document.AppIds.Contains(AppId.DefaultName))
            throw new InvalidDataException("Dimension overrides require the source ACAD application identity");
        if(dimension && (!document.DimensionStyles.TryGetValue(document.Header.CurrentDimensionStyleName,out dimensionStyle) ||
            document.BlockRecords.Contains(name)))
            throw new InvalidDataException("Dimension block name collision or missing style");
        var entity=DraftGeometry.Create(request,layer,style,dimensionStyle,name);
        entity.Handle=reservation.First;
        var created=new List<CadObject>{entity};
        BlockRecord picture=null;
        if(dimension) {
            picture=((Dimension)entity).Block;
            created.Add(picture);created.Add(picture.BlockEntity);
            created.AddRange(picture.Entities);created.Add(picture.BlockEnd);
            if(created.Count!=8)throw new InvalidDataException("Unexpected dimension picture size");
        }
        for(int i=0;i<created.Count;i++)created[i].Handle=reservation.First+(ulong)i;
        var links=document.Header.Version==ACadVersion.AC1015?
            Ac15DeletionLinks.PrepareAddition(input,document,entity.Handle,maximumBytes):null;
        document.Entities.Add(entity);
        if(entity.Handle!=reservation.First || document.Header.HandleSeed!=reservation.Next ||
            !created.Select(e=>e.Handle).SequenceEqual(Enumerable.Range(0,created.Count).Select(i=>reservation.First+(ulong)i)) ||
            !document.BlockRecords.Select(b=>b.Handle).SequenceEqual(dimension?originalBlocks.Append(picture.Handle):originalBlocks) ||
            !document.Entities.Select(e=>e.Handle).SequenceEqual(original.Append(entity.Handle)))
            throw new InvalidDataException("Draft insertion changed original model identities");
        var selected=created.Select(e=>e.Handle).Append(document.ModelSpace.Handle);
        if(dimension)selected=selected.Append(document.BlockRecords.Handle);
        var donor=SelectedDonor.Build(document,selected.ToArray(),
            Encoding.GetEncoding(source.CodePage),maximumBytes);
        source.VerifySource(input);reservation.VerifySource(input);
        return new(source,reservation,donor,document.Header.Version,links) {
            AddedHandles=Array.AsReadOnly(created.Select(e=>e.Handle).ToArray()),Block=picture?.Handle??0,
            BlockControl=dimension?document.BlockRecords.Handle:0};
    }
    internal void VerifySource(string input) {source.VerifySource(input);reservation.VerifySource(input);}
    internal SelectedDonor.Sections CopyDonor()=>new((byte[])donor.Objects.Clone(),(byte[])donor.Handles.Clone());
}
