using System;
using System.IO;
using System.Linq;
using System.Text;
using ACadSharp;
using ACadSharp.Tables;

// Private decoded working model only. This preparation cannot publish a file.
internal sealed class AnnotationAddition
{
    private readonly SourceRecordSnapshot source;
    private readonly SourceHandleReservation reservation;
    private readonly SelectedDonor.Sections donor;
    internal AnnotationCandidate.GroupBinding Group {get;}
    internal ulong Cloud {get;}
    internal ulong AddedLayer {get; private init;}
    internal ulong LayerControl {get; private init;}
    internal Ac15DeletionLinks Links {get; private init;}
    internal ulong Next=>reservation.Next;
    private AnnotationAddition(SourceRecordSnapshot source,SourceHandleReservation reservation,
        SelectedDonor.Sections donor,AnnotationCandidate.GroupBinding group,ulong cloud)
    {this.source=source;this.reservation=reservation;this.donor=donor;Group=group;Cloud=cloud;}

    internal const string OutputLayer = "OpenCadCloud";

    internal static Layer AddOutputLayer(CadDocument document, ulong handle)
    {
        var basis=document.Layers["0"];
        var layer=new Layer(OutputLayer) {Handle=handle,Color=new Color((short)1),
            LineWeight=LineWeightType.W100,LineType=basis.LineType,PlotStyleName=basis.PlotStyleName,
            MaterialHandle=basis.MaterialHandle};
        document.Layers.Add(layer);
        return layer;
    }

    internal static AnnotationAddition Prepare(string input,string layerName,string styleName,long createdAt,
        double x,double y,double width,double height,string text,int color,int maximumBytes)
    {
        var before=SourceRecordSnapshot.Fingerprint(input);
        var document=ManagedAnnotationJob.ReadSource(input);
        bool createLayer=!document.Layers.TryGetValue(layerName,out var layer);
        if((createLayer && layerName!="OpenCadCloud") ||
            !document.TextStyles.TryGetValue(styleName,out var style) ||
            (!createLayer && (!layer.IsOn || (layer.Flags&(LayerFlags.Frozen|LayerFlags.Locked|LayerFlags.XrefDependent))!=0)))
            throw new InvalidDataException("Addition requires existing editable layer and text style");
        var snapshot=SourceRecordSnapshot.Capture(input,document,
            createLayer?new[]{document.ModelSpace.Handle,document.BlockRecords.Handle,document.Layers.Handle}:
                new[]{document.ModelSpace.Handle,document.BlockRecords.Handle},maximumBytes);
        snapshot.RequireUneditedPreservation(document,maximumBytes);
        var reservation=SourceHandleReservation.Capture(input,createLayer?7:6);
        if(SourceRecordSnapshot.Fingerprint(input)!=before)
            throw new InvalidDataException("Source changed during addition decode");
        var beforeModel=document.Entities.Select(e=>e.Handle).ToArray();
        var beforeBlocks=document.BlockRecords.Select(b=>b.Handle).ToArray();
        var beforeLayers=document.Layers.Select(l=>l.Handle).ToArray();
        if(createLayer)layer=AddOutputLayer(document,reservation.First+6);
        var group=AnnotationGeometry.CreateReserved(input,reservation,createdAt,x,y,width,height,text,color,layer,style);
        var links=document.Header.Version==ACadVersion.AC1015?
            Ac15DeletionLinks.PrepareAddition(input,document,group.Reference.Handle,maximumBytes):null;
        document.Entities.Add(group.Reference);
        var actual=new[]{group.Block.Handle,group.Block.BlockEntity.Handle,group.Cloud.Handle,
            group.Note.Handle,group.Block.BlockEnd.Handle,group.Reference.Handle};
        if(!actual.SequenceEqual(Enumerable.Range(0,6).Select(i=>reservation.First+(ulong)i)) ||
            document.Header.HandleSeed!=reservation.Next ||
            !document.Entities.Select(e=>e.Handle).SequenceEqual(beforeModel.Append(group.Reference.Handle)) ||
            !document.BlockRecords.Select(b=>b.Handle).SequenceEqual(beforeBlocks.Append(group.Block.Handle)))
            throw new InvalidDataException("Insertion changed reserved identities or original collection order");
        if(!document.Layers.Select(l=>l.Handle).SequenceEqual(createLayer?beforeLayers.Append(layer.Handle):beforeLayers))
            throw new InvalidDataException("Addition changed original layer order");
        AnnotationEditPolicy.Require(document,group.Cloud.Handle);
        var selected=actual.Concat(new[]{document.ModelSpace.Handle,document.BlockRecords.Handle}).ToArray();
        if(createLayer)selected=selected.Concat(new[]{layer.Handle,document.Layers.Handle}).ToArray();
        var donor=SelectedDonor.Build(document,selected,Encoding.GetEncoding(snapshot.CodePage),maximumBytes);
        snapshot.VerifySource(input);reservation.VerifySource(input);
        return new(snapshot,reservation,donor,new(document.Header.Version,group.Block.Handle,
            group.Block.BlockEntity.Handle,group.Block.BlockEnd.Handle,group.Reference.Handle,document.BlockRecords.Handle),group.Cloud.Handle)
            {Links=links,AddedLayer=createLayer?layer.Handle:0,LayerControl=createLayer?document.Layers.Handle:0};
    }

    internal void VerifySource(string input) {source.VerifySource(input);reservation.VerifySource(input);}
    internal SelectedDonor.Sections CopyDonor()=>new((byte[])donor.Objects.Clone(),(byte[])donor.Handles.Clone());
}
