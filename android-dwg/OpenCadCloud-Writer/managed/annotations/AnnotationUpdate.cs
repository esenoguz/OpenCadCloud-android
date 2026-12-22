using System;
using System.Linq;
using System.Text;
using System.IO;
using ACadSharp;
using ACadSharp.Entities;
using ACadSharp.IO.Templates;

// Produces a candidate donor without leaving the source model modified. No file
// writes or preservation authorization. Use only on a job-private document.
internal static class AnnotationUpdate
{
    // Compare a decoded candidate with the restored original model. Normalize only
    // the authorized editable scalar fields on the private decoded template; then
    // reuse the full entity comparison for everything else. Never mutate source.
    internal static void CheckProtectedFields(Entity source,CadEntityTemplate candidate)
    {
        if(source.Handle!=candidate.CadObject.Handle || source.GetType()!=candidate.CadObject.GetType())
            throw new InvalidDataException("Annotation delta identity changed");
        if(source is LwPolyline cloud && candidate.CadObject is LwPolyline changedCloud) {
            if(cloud.Vertices.Count!=changedCloud.Vertices.Count)
                throw new InvalidDataException("Annotation delta vertex count changed");
            var locations=changedCloud.Vertices.Select(v=>v.Location).ToArray();
            var color=changedCloud.Color;
            try {
                for(int i=0;i<locations.Length;i++)changedCloud.Vertices[i].Location=cloud.Vertices[i].Location;
                changedCloud.Color=cloud.Color;
                SelectedDonor.CheckEntityFields(source,candidate);
            } finally {
                for(int i=0;i<locations.Length;i++)changedCloud.Vertices[i].Location=locations[i];
                changedCloud.Color=color;
            }
        } else if(source is MText note && candidate.CadObject is MText changedNote) {
            var saved=(MText)changedNote.Clone();
            try {
                CopyLayout(note,changedNote);
                SelectedDonor.CheckEntityFields(source,candidate);
            } finally {CopyLayout(saved,changedNote);}
        } else throw new InvalidDataException("Unexpected annotation delta entity");
    }

    internal static SelectedDonor.Sections PrepareGrouped(CadDocument document,ulong cloudHandle,
        double x,double y,double width,double height,string text,int color,Encoding encoding,int maximumBytes,bool includeGroup=false)
    {
        ArgumentNullException.ThrowIfNull(encoding);
        var identity=AnnotationEditPolicy.Require(document,cloudHandle);
        if(!identity.IsGrouped)throw new NotSupportedException("Legacy ungrouped annotations require a group-upgrade transaction");
        var replacement=AnnotationGeometry.Create(identity.Block.Handle,0,x,y,width,height,text,color,
            identity.Cloud.Layer,identity.Note.Style);
        var cloud=identity.Cloud;var note=identity.Note;
        var vertices=cloud.Vertices.ToArray();var cloudColor=cloud.Color;
        // Clone is used only to retain scalar editable values. Its cloned style,
        // owner and dictionaries are never attached back to the source graph.
        var oldNote=(MText)note.Clone();
        try {
            cloud.Vertices.Clear();cloud.Vertices.AddRange(replacement.Cloud.Vertices);
            cloud.Color=replacement.Cloud.Color;
            CopyLayout(replacement.Note,note);
            var selected=includeGroup ? new[]{document.ModelSpace.Handle,document.BlockRecords.Handle,
                identity.Block.Handle,identity.Block.BlockEntity.Handle,identity.Block.BlockEnd.Handle,
                identity.Reference.Handle,cloud.Handle,note.Handle} : new[]{document.ModelSpace.Handle,cloud.Handle,note.Handle};
            return SelectedDonor.Build(document,selected,encoding,maximumBytes);
        } finally {
            cloud.Vertices.Clear();cloud.Vertices.AddRange(vertices);cloud.Color=cloudColor;
            CopyLayout(oldNote,note);
        }
    }

    private static void CopyLayout(MText source,MText destination)
    {
        destination.Value=source.Value;destination.InsertPoint=source.InsertPoint;
        destination.Height=source.Height;destination.RectangleWidth=source.RectangleWidth;
        destination.HorizontalWidth=source.HorizontalWidth;destination.VerticalHeight=source.VerticalHeight;
        destination.Color=source.Color;
    }
}
